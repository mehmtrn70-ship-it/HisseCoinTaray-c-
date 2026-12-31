package com.hissecointarayici.app;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class EarlyOpportunityValidationWorker extends Worker {
    private static final String PREFS = "early_opportunity_v2";
    private static final String HISTORY_KEY = "validated_signals_v1";
    private static final String LAST_ATTEMPT = "validation_bg_last_attempt";
    private static final String LAST_SUCCESS = "validation_bg_last_success";
    private static final String LAST_UPDATED = "validation_bg_last_updated";
    private static final String LAST_FAILED = "validation_bg_last_failed";
    private static final String LAST_FAILED_RECORDS = "validation_bg_last_failed_records";
    private static final String LAST_STALE = "validation_bg_last_stale";
    private static final String LAST_STALE_RECORDS = "validation_bg_last_stale_records";
    private static final String RATE_LIMIT_UNTIL = "validation_bg_rate_limit_until";
    private static final String RATE_LIMIT_REASON = "validation_bg_rate_limit_reason";
    private static final String LAST_ERROR = "validation_bg_last_error";
    private static final long[] TARGETS = {
        60L*60L*1000L, 4L*60L*60L*1000L, 24L*60L*60L*1000L,
        3L*24L*60L*60L*1000L, 7L*24L*60L*60L*1000L
    };
    private static final long[] GRACE = {
        20L*60L*1000L, 30L*60L*1000L, 2L*60L*60L*1000L,
        6L*60L*60L*1000L, 12L*60L*60L*1000L
    };
    private static final String[] KEYS = {"m1h","m4h","m24h","m3d","m7d"};
    private static final long MAX_QUOTE_AGE_MS = 15L * 60L * 1000L;
    private static final long MAX_FUTURE_SKEW_MS = 5L * 60L * 1000L;
    private static final int MAX_FALLBACK_SYMBOLS = 30;

    public EarlyOpportunityValidationWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull @Override public Result doWork() {
        Context context = getApplicationContext();
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long attemptAt = System.currentTimeMillis();
        prefs.edit().putLong(LAST_ATTEMPT, attemptAt).commit();

        JSONArray initial;
        try {
            initial = new JSONArray(prefs.getString(HISTORY_KEY, "[]"));
        } catch (Exception e) {
            saveFailure(prefs, 0, 0, "Doğrulama kayıtları okunamadı");
            return Result.failure();
        }

        List<String> dueSymbols = collectDueSymbols(initial, attemptAt);
        if (dueSymbols.isEmpty()) {
            int pending = countOutstanding(initial);
            prefs.edit().putLong(LAST_SUCCESS, attemptAt)
                    .putInt(LAST_UPDATED, 0).putInt(LAST_FAILED, 0)
                    .putString(LAST_ERROR, "Ölçüm zamanı gelen kontrol yok • Bekleyen: " + pending)
                    .commit();
            EarlyOpportunityValidationScheduler.scheduleNext(context, 0L);
            return Result.success();
        }

        long blockedUntil = prefs.getLong(RATE_LIMIT_UNTIL, 0L);
        if (blockedUntil > System.currentTimeMillis()) {
            long remaining = blockedUntil - System.currentTimeMillis();
            String reason = prefs.getString(RATE_LIMIT_REASON, "Binance geçici istek sınırı");
            prefs.edit().putInt(LAST_UPDATED, 0).putInt(LAST_FAILED, 0)
                    .putInt(LAST_FAILED_RECORDS, 0)
                    .putString(LAST_ERROR, reason + " • Yeniden deneme: "
                            + new java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                                    .format(new java.util.Date(blockedUntil)))
                    .commit();
            EarlyOpportunityValidationScheduler.scheduleNext(context, remaining);
            return Result.success();
        }

        Map<String, Quote> quotes = new HashMap<>();
        Map<String, String> quoteErrors = new HashMap<>();
        String bulkError = "";
        boolean rateLimited = false;
        long rateLimitDelay = 0L;
        try {
            quotes.putAll(fetchAllBinanceQuotes());
            prefs.edit().remove(RATE_LIMIT_UNTIL).remove(RATE_LIMIT_REASON).commit();
        } catch (RateLimitException e) {
            bulkError = safeMessage(e);
            rateLimited = true;
            rateLimitDelay = e.retryAfterMs;
            long until = System.currentTimeMillis() + rateLimitDelay;
            prefs.edit().putLong(RATE_LIMIT_UNTIL, until)
                    .putString(RATE_LIMIT_REASON, "Binance istek sınırı (HTTP " + e.httpCode
                            + "); istekler geçici olarak durduruldu").commit();
        } catch (Exception e) {
            bulkError = safeMessage(e);
        }

        // One bulk ticker request only. Never fan out per-symbol ticker/aggTrades
        // requests when the bulk response is stale or incomplete.
        for (String symbol : dueSymbols) {
            if (!symbol.matches("[A-Z0-9]{1,30}USDT")) {
                quoteErrors.put(symbol, "Binance sembol kodu geçersiz; eski kayıt korundu");
                continue;
            }
            Quote quote = quotes.get(symbol);
            if (rateLimited) {
                quoteErrors.put(symbol, "Binance istek sınırı; güvenli bekleme etkin");
            } else if (!isFresh(quote, System.currentTimeMillis())) {
                quoteErrors.put(symbol, quote == null
                        ? "Toplu fiyat yanıtında sembol bulunamadı"
                        : describeQuoteFreshness(quote, System.currentTimeMillis()));
            }
        }

        long completedAt = System.currentTimeMillis();
        int measured = 0;
        int missingPrice = 0;
        int pending = 0;
        int missed = 0;
        boolean saved;

        synchronized (EarlyOpportunityActivity.class) {
            try {
                // Re-read after network calls so foreground additions are never overwritten.
                JSONArray records = new JSONArray(prefs.getString(HISTORY_KEY, "[]"));
                Set<String> missingDetails = new java.util.LinkedHashSet<>();
                Set<String> missingSymbols = new HashSet<>();
                Set<String> staleSymbols = new HashSet<>();
                int staleRecords = 0;

                for (int i = 0; i < records.length(); i++) {
                    JSONObject record = records.optJSONObject(i);
                    if (record == null) continue;
                    long entryAt = record.optLong("entryAt", 0L);
                    double entry = record.optDouble("entryPrice", 0.0);
                    if (entryAt <= 0 || entry <= 0) continue;

                    long age = completedAt - entryAt;
                    if (age < 0) continue;
                    String symbol = record.optString("symbol", "");
                    Quote quote = quotes.get(symbol);
                    long quoteAgeMs = quote == null || quote.closeTime <= 0
                            ? Long.MAX_VALUE : completedAt - quote.closeTime;
                    boolean hasPrice = isFresh(quote, completedAt);
                    boolean priceNeededNow = false;
                    for (int j = 0; j < TARGETS.length; j++) {
                        if (!record.has(KEYS[j]) && age >= TARGETS[j]) priceNeededNow = true;
                    }

                    if (priceNeededNow && !hasPrice) {
                        missingPrice++;
                        missingSymbols.add(symbol);
                        String reason = quoteErrors.get(symbol);
                        if (reason == null || reason.isEmpty()) {
                            reason = quote == null ? "Binance sembolü döndürmedi"
                                    : describeQuoteFreshness(quote, completedAt);
                        }
                        if (!rateLimited && reason.contains("Son işlem") && reason.contains("önce")) {
                            staleSymbols.add(symbol);
                            staleRecords++;
                        }
                        if (missingDetails.size() < 8) missingDetails.add(symbol + ": " + reason);
                    }

                    for (int j = 0; j < TARGETS.length; j++) {
                        String key = KEYS[j];
                        if (record.has(key)) continue;
                        if (age >= TARGETS[j] && hasPrice) {
                            // A missed checkpoint is recoverable: clear its flag only after a valid quote arrives.
                            record.remove(key + "_missed");
                            record.remove(key + "_missedAt");
                            JSONObject checkpoint = new JSONObject();
                            checkpoint.put("price", quote.price);
                            checkpoint.put("returnPct", (quote.price / entry - 1.0) * 100.0);
                            checkpoint.put("measuredAt", completedAt);
                            checkpoint.put("elapsedMs", age);
                            checkpoint.put("targetMs", TARGETS[j]);
                            checkpoint.put("delayMs", Math.max(0L, age - TARGETS[j]));
                            checkpoint.put("late", age > TARGETS[j] + GRACE[j]);
                            checkpoint.put("exchangeCloseTime", quote.closeTime);
                            checkpoint.put("quoteAgeMs", Math.max(0L, quoteAgeMs));
                            checkpoint.put("source", "Binance latest trade; timestamp freshness verified; app capture time");
                            record.put(key, checkpoint);
                            measured++;
                        } else if (age > TARGETS[j] + GRACE[j]) {
                            // Do not silently leave overdue measurements pending forever.
                            record.put(key + "_missed", true);
                            if (!record.has(key + "_missedAt")) record.put(key + "_missedAt", completedAt);
                        }
                    }
                }

                for (int i = 0; i < records.length(); i++) {
                    JSONObject record = records.optJSONObject(i);
                    if (record == null || record.optLong("entryAt", 0L) <= 0
                            || record.optDouble("entryPrice", 0.0) <= 0) continue;
                    for (String key : KEYS) {
                        if (record.has(key)) continue;
                        if (record.optBoolean(key + "_missed", false)) missed++;
                        else pending++;
                    }
                }

                StringBuilder error = new StringBuilder();
                if (missingPrice > 0) {
                    error.append("Ölçüm fiyatı bulunamayan: ").append(missingPrice);
                    if (staleRecords > 0) error.append(" • Eski işlemli: ").append(staleSymbols.size()).append(" parite / ").append(staleRecords).append(" kayıt");
                    if (!missingDetails.isEmpty()) {
                        error.append(" • ");
                        int i = 0;
                        for (String detail : missingDetails) {
                            if (i++ > 0) error.append(" | ");
                            error.append(detail);
                        }
                    }
                    if (!bulkError.isEmpty() && missingDetails.isEmpty())
                        error.append(" • Toplu fiyat listesi: ").append(bulkError);
                } else {
                    error.append("Fiyat hatası yok");
                }
                error.append(" • Bekleyen: ").append(pending).append(" • Kaçırılan: ").append(missed);

                saved = prefs.edit().putString(HISTORY_KEY, records.toString())
                        .putLong(LAST_SUCCESS, completedAt)
                        .putInt(LAST_UPDATED, measured)
                        .putInt(LAST_FAILED, rateLimited ? 0 : Math.max(0, missingSymbols.size() - staleSymbols.size()))
                        .putInt(LAST_FAILED_RECORDS, rateLimited ? 0 : Math.max(0, missingPrice - staleRecords))
                        .putInt(LAST_STALE, staleSymbols.size())
                        .putInt(LAST_STALE_RECORDS, staleRecords)
                        .putString(LAST_ERROR, rateLimited
                                ? "Binance istek sınırı (HTTP 418/429); fiyat ölçümleri bu turda atlandı • "
                                        + "Güvenli bekleme: " + Math.max(1L, rateLimitDelay / 60000L) + " dk"
                                : error.toString())
                        .commit();
            } catch (Exception e) {
                saveFailure(prefs, measured, missingPrice, "Ölçüm kaydı hazırlanamadı: " + safeMessage(e));
                return Result.retry();
            }
        }

        if (!saved) return Result.retry();

        // A missing quote gets its own short retry window; healthy symbols were already saved.
        EarlyOpportunityValidationScheduler.scheduleNext(context,
                rateLimited ? rateLimitDelay : (missingPrice > 0 ? 15L * 60L * 1000L : 0L));
        return Result.success();
    }

    private List<String> collectDueSymbols(JSONArray records, long now) {
        Set<String> symbols = new HashSet<>();
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null) continue;
            long entryAt = record.optLong("entryAt", 0L);
            if (entryAt <= 0 || record.optDouble("entryPrice", 0.0) <= 0) continue;
            long age = now - entryAt;
            if (age < 0) continue;
            boolean due = false;
            for (int j = 0; j < TARGETS.length; j++) {
                if (!record.has(KEYS[j]) && age >= TARGETS[j]) {
                    due = true;
                    break;
                }
            }
            if (due) {
                String symbol = record.optString("symbol", "");
                if (!symbol.isEmpty()) symbols.add(symbol);
            }
        }
        return new ArrayList<>(symbols);
    }

    private int countOutstanding(JSONArray records) {
        int count = 0;
        for (int i = 0; i < records.length(); i++) {
            JSONObject record = records.optJSONObject(i);
            if (record == null || record.optLong("entryAt", 0L) <= 0
                    || record.optDouble("entryPrice", 0.0) <= 0) continue;
            for (String key : KEYS) {
                if (!record.has(key) && !record.optBoolean(key + "_missed", false)) count++;
            }
        }
        return count;
    }

    private boolean isFresh(Quote quote, long now) {
        if (quote == null || quote.price <= 0 || Double.isNaN(quote.price)
                || Double.isInfinite(quote.price) || quote.closeTime <= 0) return false;
        long age = now - quote.closeTime;
        return age >= -MAX_FUTURE_SKEW_MS && age <= MAX_QUOTE_AGE_MS;
    }

    private void fetchFallbackQuotes(List<String> symbols, Map<String, Quote> quotes,
            Map<String, String> errors, String bulkError) {
        if (symbols.isEmpty()) return;
        ArrayList<String> validSymbols = new ArrayList<>();
        for (String symbol : symbols) {
            if (symbol.matches("[A-Z0-9]{1,30}USDT")) validSymbols.add(symbol);
            else errors.put(symbol, "Binance sembol kodu geçersiz; eski kayıt korundu");
        }
        if (validSymbols.isEmpty()) return;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        Map<String, Future<Quote>> futures = new HashMap<>();
        int attempted = Math.min(validSymbols.size(), MAX_FALLBACK_SYMBOLS);
        for (int i = 0; i < attempted; i++) {
            final String symbol = validSymbols.get(i);
            futures.put(symbol, pool.submit(new Callable<Quote>() {
                @Override public Quote call() throws Exception { return fetchSingleQuote(symbol); }
            }));
        }
        for (int i = 0; i < attempted; i++) {
            String symbol = validSymbols.get(i);
            try {
                Quote quote = futures.get(symbol).get(15, TimeUnit.SECONDS);
                if (isFresh(quote, System.currentTimeMillis())) quotes.put(symbol, quote);
                else errors.put(symbol, "Tekil sorgu da güncel işlem fiyatı döndürmedi");
            } catch (TimeoutException e) {
                futures.get(symbol).cancel(true);
                errors.put(symbol, "Tekil fiyat sorgusu zaman aşımına uğradı");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                errors.put(symbol, shortText(cause == null ? "Tekil fiyat sorgusu başarısız" : safeMessage(cause)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                errors.put(symbol, "Fiyat sorgusu kesildi");
                break;
            } catch (Exception e) {
                errors.put(symbol, shortText(safeMessage(e)));
            }
        }
        for (int i = attempted; i < validSymbols.size(); i++)
            errors.put(validSymbols.get(i), "Sonraki kontrolde yeniden denenecek");
        pool.shutdownNow();
    }

    private Map<String, Quote> fetchAllBinanceQuotes() throws Exception {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("https://api.binance.com/api/v3/ticker/24hr");
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(12000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("User-Agent", "HisseCoinTarayici/3.0");
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                InputStream errorStream = connection.getErrorStream();
                StringBuilder errorBody = new StringBuilder();
                if (errorStream != null) {
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(errorStream, StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) errorBody.append(line);
                    }
                }
                if (code == 418 || code == 429 || errorBody.toString().contains("-1003")) {
                    long retryMs = retryAfterMs(connection, code);
                    throw new RateLimitException(code, retryMs,
                            "Binance HTTP " + code + ": " + shortText(errorBody.toString()));
                }
                throw new Exception("Binance HTTP " + code + ": " + shortText(errorBody.toString()));
            }
            try (InputStream input = connection.getInputStream();
                 BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                StringBuilder body = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) body.append(line);
                JSONArray array = new JSONArray(body.toString());
                Map<String, Quote> result = new HashMap<>();
                for (int i = 0; i < array.length(); i++) {
                    JSONObject ticker = array.optJSONObject(i);
                    if (ticker == null) continue;
                    String symbol = ticker.optString("symbol", "");
                    if (!symbol.matches("[A-Z0-9]{1,30}USDT")) continue;
                    double price = ticker.optDouble("lastPrice", 0.0);
                    long closeTime = ticker.optLong("closeTime", 0L);
                    if (price > 0 && !Double.isNaN(price) && !Double.isInfinite(price))
                        result.put(symbol, new Quote(price, closeTime));
                }
                return result;
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private long retryAfterMs(HttpURLConnection connection, int code) {
        String header = connection.getHeaderField("Retry-After");
        if (header != null) {
            try {
                long seconds = Long.parseLong(header.trim());
                if (seconds > 0) return Math.max(60_000L, Math.min(seconds * 1000L, 24L * 60L * 60L * 1000L));
            } catch (NumberFormatException ignored) { }
        }
        return code == 418 ? 60L * 60L * 1000L : 15L * 60L * 1000L;
    }

    private static final class RateLimitException extends Exception {
        final int httpCode;
        final long retryAfterMs;
        RateLimitException(int httpCode, long retryAfterMs, String message) {
            super(message);
            this.httpCode = httpCode;
            this.retryAfterMs = retryAfterMs;
        }
    }

    private Quote fetchSingleQuote(String symbol) throws Exception {
        // The 24h ticker may be missing or cached for an inactive pair. Ask the
        // recent aggregate-trades endpoint for an independently timestamped last trade.
        Quote tickerQuote = null;
        Exception tickerFailure = null;
        HttpURLConnection connection = null;
        try {
            String encoded = URLEncoder.encode(symbol, "UTF-8");
            URL url = new URL("https://api.binance.com/api/v3/ticker/24hr?symbol=" + encoded);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(6000);
            connection.setReadTimeout(9000);
            connection.setRequestProperty("User-Agent", "HisseCoinTarayici/3.2");
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder body = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) body.append(line);
                }
            }
            if (code < 200 || code >= 300)
                throw new Exception("Binance ticker HTTP " + code + ": " + shortText(body.toString()));
            JSONObject ticker = new JSONObject(body.toString());
            tickerQuote = new Quote(ticker.optDouble("lastPrice", 0.0), ticker.optLong("closeTime", 0L));
            if (isFresh(tickerQuote, System.currentTimeMillis())) return tickerQuote;
        } catch (Exception e) {
            tickerFailure = e;
        } finally {
            if (connection != null) connection.disconnect();
        }

        HttpURLConnection tradeConnection = null;
        try {
            String encoded = URLEncoder.encode(symbol, "UTF-8");
            URL url = new URL("https://api.binance.com/api/v3/aggTrades?symbol=" + encoded + "&limit=1");
            tradeConnection = (HttpURLConnection) url.openConnection();
            tradeConnection.setConnectTimeout(6000);
            tradeConnection.setReadTimeout(9000);
            tradeConnection.setRequestProperty("User-Agent", "HisseCoinTarayici/3.2");
            int code = tradeConnection.getResponseCode();
            InputStream stream = code >= 200 && code < 300
                    ? tradeConnection.getInputStream() : tradeConnection.getErrorStream();
            StringBuilder body = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) body.append(line);
                }
            }
            if (code < 200 || code >= 300)
                throw new Exception("Binance aggTrades HTTP " + code + ": " + shortText(body.toString()));
            JSONArray trades = new JSONArray(body.toString());
            if (trades.length() == 0) throw new Exception("Binance son işlem kaydı boş");
            JSONObject trade = trades.getJSONObject(trades.length() - 1);
            Quote latestTrade = new Quote(trade.optDouble("p", 0.0), trade.optLong("T", 0L));
            long checkedAt = System.currentTimeMillis();
            if (isFresh(latestTrade, checkedAt)) return latestTrade;
            throw new Exception(describeQuoteFreshness(latestTrade, checkedAt));
        } catch (Exception tradeFailure) {
            String tickerReason = tickerFailure != null ? safeMessage(tickerFailure)
                    : describeQuoteFreshness(tickerQuote, System.currentTimeMillis());
            String tradeReason = safeMessage(tradeFailure);
            throw new Exception(shortText("Ticker: " + tickerReason + " • aggTrades: " + tradeReason));
        } finally {
            if (tradeConnection != null) tradeConnection.disconnect();
        }
    }

    private String describeQuoteFreshness(Quote quote, long now) {
        if (quote == null) return "Fiyat verisi yok";
        if (quote.price <= 0 || Double.isNaN(quote.price) || Double.isInfinite(quote.price))
            return "Geçersiz fiyat";
        if (quote.closeTime <= 0) return "İşlem zaman damgası yok";
        long age = now - quote.closeTime;
        if (age < -MAX_FUTURE_SKEW_MS) return "İşlem zamanı gelecekte görünüyor";
        if (age > MAX_QUOTE_AGE_MS)
            return "Son işlem " + formatAge(age) + " önce (>15 dk)";
        return "Fiyat güncellik kontrolünü geçemedi";
    }

    private String formatAge(long ageMs) {
        long minutes = Math.max(0L, ageMs / 60000L);
        if (minutes >= 1440L) return (minutes / 1440L) + " gün";
        if (minutes >= 60L) return (minutes / 60L) + " sa";
        return minutes + " dk";
    }

    private String shortText(String value) {
        if (value == null) return "Bilinmeyen hata";
        String text = value.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 100 ? text.substring(0, 100) : text;
    }

    private void saveFailure(SharedPreferences prefs, int updated, int failed, String message) {
        prefs.edit().putInt(LAST_UPDATED, updated).putInt(LAST_FAILED, failed)
                .putString(LAST_ERROR, message == null ? "Bilinmeyen hata" : message).commit();
    }

    private String safeMessage(Throwable e) {
        String message = e.getMessage();
        return message == null || message.trim().isEmpty() ? e.getClass().getSimpleName() : message;
    }

    private static final class Quote {
        final double price;
        final long closeTime;
        Quote(double price, long closeTime) { this.price = price; this.closeTime = closeTime; }
    }
}
