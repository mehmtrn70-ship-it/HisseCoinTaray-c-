package com.hissecointarayici.app;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.content.SharedPreferences;
import org.json.*;
import java.net.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

public class EarlyOpportunityActivity extends Activity {
    private LinearLayout results;
    private TextView status, historyStatus;
    private ProgressBar scanProgress;
    private final ExecutorService workers = Executors.newFixedThreadPool(6);
    private volatile boolean running = false;
    private static final String PREFS = "early_opportunity_v2";
    private static final String HISTORY = "signals";
    private static final long DUPLICATE_WINDOW = 12L * 60L * 60L * 1000L;
    private static final long MAX_TICKER_AGE_MS = 15L * 60L * 1000L;
    private static final long MAX_FUTURE_SKEW_MS = 5L * 60L * 1000L;
    // One shared gate spaces foreground Binance requests across all analysis workers.
    private static final Object BINANCE_REQUEST_LOCK = new Object();
    private static long nextBinanceRequestAt = 0L;
    private static final long BINANCE_MIN_REQUEST_GAP_MS = 400L;
    private static final String RATE_LIMIT_UNTIL = "foreground_binance_rate_limit_until";
    private static final String RATE_LIMIT_REASON = "foreground_binance_rate_limit_reason";
    private static final String ANALYSIS_DIAGNOSTICS = "analysis_error_diagnostics_v1";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        EarlyOpportunityValidationScheduler.ensureScheduled(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int pagePadding = dp(18);
        root.setPadding(pagePadding,pagePadding,pagePadding,pagePadding);
        root.setBackgroundColor(Color.rgb(247,248,250));
        // Android sistem cubuklarinin icerikle cakismasini onle.
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int topInset = insets.getSystemWindowInsetTop();
            int bottomInset = insets.getSystemWindowInsetBottom();
            root.setPadding(pagePadding, pagePadding + topInset,
                    pagePadding, pagePadding + bottomInset);
            return insets;
        });
        TextView title = new TextView(this);
        title.setText("ERKEN FIRSAT AVCISI");
        title.setTextSize(23); title.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        title.setTextColor(Color.rgb(25,35,50)); title.setGravity(Gravity.CENTER);
        root.addView(title);
        TextView info = new TextView(this);
        info.setText("Binance USDT • 15 dk + 1 saat • İlk 300 yüksek hacimli parite");
        info.setTextColor(Color.DKGRAY); info.setPadding(0,8,0,8);
        root.addView(info);
        historyStatus = new TextView(this);
        historyStatus.setTextColor(Color.rgb(35,95,75));
        historyStatus.setPadding(0,4,0,8);
        root.addView(historyStatus);
        updateHistoryLabel();
        Button scan = new Button(this); scan.setText("ADAYLARI TARA");
        status = new TextView(this); status.setText("Tarama başlatılmaya hazır.");
        status.setPadding(4,12,4,12); root.addView(status);
        scanProgress = new ProgressBar(this);
        scanProgress.setIndeterminate(true);
        scanProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams progressParams = new LinearLayout.LayoutParams(dp(36),dp(36));
        progressParams.gravity = Gravity.CENTER_HORIZONTAL;
        progressParams.bottomMargin = dp(6);
        root.addView(scanProgress,progressParams);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(true);
        // Tarama butonu adaylarla ayni kaydirma alaninda, listenin en basinda yer alir.
        // Kullanici asagi indikce buton da yukari kaybolur; kartlarin ustune binmez.
        scroll.setPadding(0,0,0,dp(8));
        LinearLayout listContent = new LinearLayout(this);
        listContent.setOrientation(LinearLayout.VERTICAL);
        listContent.setPadding(0,0,0,dp(12));
        results = new LinearLayout(this); results.setOrientation(LinearLayout.VERTICAL);
        results.setPadding(0,0,0,dp(12));
        results.setClipToPadding(false);
        results.setClipChildren(false);
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(-1,-2);
        scanParams.topMargin = dp(4);
        scanParams.bottomMargin = dp(8);
        listContent.addView(scan,scanParams);
        listContent.addView(results,new LinearLayout.LayoutParams(-1,-2));
        scroll.addView(listContent);
        root.setClipToPadding(false);
        root.setClipChildren(false);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root);
        scan.setOnClickListener(v -> startScan());
        startScan();
    }

    private void startScan() {
        if(running) return;
        running=true; results.removeAllViews();
        scanProgress.setVisibility(View.VISIBLE);
        status.setText("Piyasa verileri alınıyor...");
        workers.execute(() -> {
            try {
                JSONArray tickers = getArray("https://api.binance.com/api/v3/ticker/24hr");
                runOnUiThread(() -> status.setText("Geçmiş sinyal kayıtları güncelleniyor..."));
                long tickerSnapshotAt = System.currentTimeMillis();
                HashMap<String,Double> livePrices = new HashMap<>();
                ArrayList<JSONObject> ranked = new ArrayList<>();
                for(int i=0;i<tickers.length();i++) {
                    JSONObject t=tickers.getJSONObject(i);
                    String symbol=t.optString("symbol");
                    double change=t.optDouble("priceChangePercent",0);
                    double tickerPrice=t.optDouble("lastPrice",0);
                    long tickerTime=t.optLong("closeTime",0L);
                    long tickerAge=tickerTime>0 ? tickerSnapshotAt-tickerTime : Long.MAX_VALUE;
                    boolean freshTicker = tickerPrice>0
                            && !Double.isNaN(tickerPrice) && !Double.isInfinite(tickerPrice)
                            && tickerTime>0 && tickerAge>=-MAX_FUTURE_SKEW_MS
                            && tickerAge<=MAX_TICKER_AGE_MS;
                    if(isValidUsdtSymbol(symbol) && freshTicker)
                        livePrices.put(symbol,tickerPrice);
                    double quoteVol=t.optDouble("quoteVolume",0);
                    String base = symbol.endsWith("USDT") ? symbol.substring(0, symbol.length()-4) : "";
                    // Aday evrenine yalnızca güncel ve geçerli işlem fiyatı olan pariteleri al.
                    // Böylece eski ticker fiyatı kartta aday fiyatı veya teyit girdisi olamaz.
                    if(isValidUsdtSymbol(symbol) && freshTicker && !base.isEmpty()
                        && !isStableBase(base) && !isMetalBase(base) && !isLeveragedToken(base)
                        && quoteVol>0 && !Double.isNaN(quoteVol) && !Double.isInfinite(quoteVol)
                        && !Double.isNaN(change) && !Double.isInfinite(change)
                        && change<=10.0 && change>=-20.0) {
                        ranked.add(t);
                    }
                }
                long marketSnapshotAt = System.currentTimeMillis();
                updateTrackedRecords(livePrices, marketSnapshotAt);
                runOnUiThread(() -> status.setText("İlk 300 yüksek hacimli parite analiz ediliyor..."));
                ranked.sort((a,b)->Double.compare(b.optDouble("quoteVolume",0),a.optDouble("quoteVolume",0)));
                int count=Math.min(300,ranked.size());
                ArrayList<Future<Candidate>> futures=new ArrayList<>();
                for(int i=0;i<count;i++) {
                    final JSONObject t=ranked.get(i);
                    futures.add(workers.submit(() -> analyze(t)));
                }
                ArrayList<Candidate> found=new ArrayList<>();
                ArrayList<JSONObject> scanErrors=new ArrayList<>();
                int failed=0;
                // Use one overall scan deadline. Per-future 40s waits could otherwise
                // add up hundreds of times and leave queued HTTP tasks running after UI completion.
                long scanDeadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(360);
                boolean rateLimited=false;
                int rateLimitedTasks=0;
                for(int taskIndex=0;taskIndex<futures.size();taskIndex++) {
                    Future<Candidate> future=futures.get(taskIndex);
                    String failedSymbol=ranked.get(taskIndex).optString("symbol","UNKNOWN");
                    long remaining=scanDeadline-System.nanoTime();
                    if(remaining<=0) {
                        failed++;
                        addScanError(scanErrors,failedSymbol,"TARAMA ZAMAN SINIRI","TIMEOUT",
                                "Genel tarama süresi doldu; görev tamamlanamadı.");
                        future.cancel(true);
                        continue;
                    }
                    try {
                        Candidate c=future.get(remaining,TimeUnit.NANOSECONDS);
                        if(c!=null) found.add(c);
                    } catch(TimeoutException e) {
                        failed++;
                        addScanError(scanErrors,failedSymbol,"ANALİZ ZAMAN AŞIMI","TIMEOUT",safe(e.getMessage()));
                        future.cancel(true);
                    } catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        failed++;
                        addScanError(scanErrors,failedSymbol,"TARAMA KESİLDİ","INTERRUPTED",safe(e.getMessage()));
                        break;
                    } catch(CancellationException e) {
                        // Cancelled tasks after a rate-limit response are not analysis errors.
                    } catch(ExecutionException e) {
                        Throwable cause=e.getCause();
                        if(cause instanceof RateLimitException) {
                            rateLimited=true;
                            rateLimitedTasks++;
                            addScanError(scanErrors,failedSymbol,"BINANCE İSTEK SINIRI","BINANCE_RATE_LIMIT",safe(cause.getMessage()));
                            for(Future<Candidate> pendingFuture:futures) {
                                if(!pendingFuture.isDone()) pendingFuture.cancel(true);
                            }
                            break;
                        }
                        failed++;
                        Throwable root=cause==null?e:cause;
                        addScanError(scanErrors,failedSymbol,
                                root instanceof AnalysisException?((AnalysisException)root).stage:"ANALİZ",
                                classifyError(root),safe(root.getMessage()));
                    } catch(Exception e) {
                        failed++;
                        addScanError(scanErrors,failedSymbol,"ANALİZ","UNEXPECTED",safe(e.getMessage()));
                    }
                }
                for(Future<Candidate> future:futures) {
                    if(!future.isDone()) future.cancel(true);
                }
                found.sort((a,b)->Double.compare(b.score,a.score));
                // Do not display or save an alım teyidi when the Binance ticker quote is stale.
                for(Candidate candidate:found) {
                    if(candidate.confirmed && !livePrices.containsKey(candidate.symbol)) {
                        candidate.confirmed=false;
                        candidate.category=candidate.score>=60
                                ? "ERKEN FIRSAT • TEYİT BEKLİYOR"
                                : candidate.score>=40 ? "İZLEME LİSTESİ" : "ZAYIF ADAY";
                        candidate.reasons += "\nGüncel Binance fiyatı zaman sınırında doğrulanamadı • Alım teyidi bekleniyor";
                    }
                }
                // A rate-limited partial scan must not create new signal records or virtual-test entries.
                if(!rateLimited) {
                    recordAndMeasureConfirmedSignals(found, livePrices, marketSnapshotAt);
                    saveNewSignals(found, livePrices, marketSnapshotAt);
                }
                // Schedule the next checkpoint close to its target time; periodic work remains the fallback.
                EarlyOpportunityValidationScheduler.scheduleNext(this, 0L);
                saveAnalysisDiagnostics(scanErrors, marketSnapshotAt, rateLimited);
                final int failures=failed, scanned=count;
                final boolean wasRateLimited=rateLimited;
                final String diagnosticText=diagnosticsSummary(scanErrors);
                runOnUiThread(() -> {
                    scanProgress.setVisibility(View.GONE);
                    status.setText("İncelenen: "+scanned+" • Analiz hatası: "+failures+" • Aday: "+found.size()
                        +(wasRateLimited?"\nBinance HTTP 418/429 sınırı: tarama güvenli biçimde durduruldu; tamamlanmamış görevler iptal edildi.":"")
                        +diagnosticText
                        +"\nGünlük değişimi -%20 ile +%10 arasındaki pariteler incelendi; yatay hareket edenler de dahil. Skor tahmin garantisi değildir.");
                    int shown=Math.min(15,found.size());
                    if(shown==0) addMessage("Şu an filtreleri geçen aday bulunamadı. Daha sonra tekrar dene.");
                    for(int i=0;i<shown;i++) addCandidate(found.get(i),i+1);
                    updateHistoryLabel();
                    running=false;
                });
            } catch(RateLimitException e) {
                runOnUiThread(() -> { scanProgress.setVisibility(View.GONE); status.setText("Binance HTTP "+e.httpCode+" istek sınırı. Tarama durduruldu; güvenli bekleme süresi kaydedildi."); running=false; updateHistoryLabel(); });
            } catch(Exception e) {
                runOnUiThread(() -> { scanProgress.setVisibility(View.GONE); status.setText("Veri alınamadı: "+safe(e.getMessage())); running=false; });
            }
        });
    }

    private boolean isValidUsdtSymbol(String symbol) {
        return symbol != null && symbol.matches("[A-Z0-9]{1,30}USDT");
    }
    private String displayPair(String symbol) {
        if (!isValidUsdtSymbol(symbol)) {
            StringBuilder codePoints = new StringBuilder("GEÇERSİZ SEMBOL [");
            if (symbol != null) {
                for (int i = 0; i < symbol.length();) {
                    int cp = symbol.codePointAt(i);
                    if (codePoints.charAt(codePoints.length()-1) != '[') codePoints.append(" ");
                    codePoints.append(String.format(Locale.US, "U+%04X", cp));
                    i += Character.charCount(cp);
                }
            }
            return codePoints.append("]").toString();
        }
        return symbol.substring(0, symbol.length()-4) + "/USDT";
    }

    private boolean isStableBase(String b) {
        return Arrays.asList("USDT","USDC","BUSD","FDUSD","TUSD","USDP","DAI","USDE","U",
            "USDS","USDD","USTC","FRAX","PYUSD","BFUSD","EUR","EURI","AEUR","RLUSD","USD1",
            "USDJ","USDX","GUSD","LUSD","SUSD","USDG","RWUSD").contains(b);
    }
    private boolean isMetalBase(String b) { return Arrays.asList("XAUT","PAXG").contains(b); }
    private boolean isLeveragedToken(String base) {
        // Filter Binance leveraged-token suffixes only; substring matching wrongly
        // excluded ordinary assets whose names merely contain UP/DOWN/BULL/BEAR.
        return base.endsWith("UP") || base.endsWith("DOWN")
                || base.endsWith("BULL") || base.endsWith("BEAR");
    }

    private Candidate analyze(JSONObject ticker) throws Exception {
        String symbol=ticker.getString("symbol");
        JSONArray k15;
        try {
            k15=getArray("https://api.binance.com/api/v3/klines?symbol="+symbol+"&interval=15m&limit=100");
        } catch(Exception e) {
            throw new AnalysisException(symbol,"15 DK MUM VERİSİ",classifyError(e),safe(e.getMessage()),e);
        }
        JSONArray k1h;
        try {
            k1h=getArray("https://api.binance.com/api/v3/klines?symbol="+symbol+"&interval=1h&limit=60");
        } catch(Exception e) {
            throw new AnalysisException(symbol,"1 SAAT MUM VERİSİ",classifyError(e),safe(e.getMessage()),e);
        }
        Series a,b;
        try {
            a=parse(k15); b=parse(k1h);
        } catch(Exception e) {
            throw new AnalysisException(symbol,"MUM VERİSİ OKUMA", "INVALID_DATA",safe(e.getMessage()),e);
        }
        if(a.close.size()<45 || b.close.size()<30)
            throw new AnalysisException(symbol,"YETERSİZ MUM VERİSİ","INSUFFICIENT_DATA",
                    "15dk kapanmış mum: "+a.close.size()+" (min 45), 1s kapanmış mum: "+b.close.size()+" (min 30)",null);
        int n=a.close.size();
        double last=a.close.get(n-1);
        double displayPrice=ticker.optDouble("lastPrice",last);
        if(displayPrice<=0 || Double.isNaN(displayPrice) || Double.isInfinite(displayPrice))
            displayPrice=last;
        double rsi15=rsi(a.close), rsi1h=rsi(b.close);
        double vol15=ratio(a.volume), vol1h=ratio(b.volume);
        double low=recentLow(a.low,40);
        // Kartta gösterilen canlı ticker fiyatı ile destek/direnç mesafelerini aynı referansa bağla.
        double supportDistance=low>0?(displayPrice/low-1)*100:999;
        boolean nearSupport=supportDistance>=0 && supportDistance<=2.5;
        boolean hammer=isHammer(a,n-1);
        boolean engulf=isBullishEngulfing(a,n-1);
        boolean morning=isMorningStar(a,n-1);
        boolean divergence=positiveRsiDivergence(a.close);
        double resistance=highest(a.high,Math.max(0,n-21),n-1);
        double resistanceDistance=resistance>0?(resistance/displayPrice-1)*100:999;
        // Avoid chasing overheated moves; RSI 75 or higher blocks entry confirmation.
        boolean rsiNotOverheated=rsi15<75.0 && rsi1h<75.0;
        // A live tick above resistance is not enough: require the last completed 15m
        // candle and the live price to hold at least 0.20% above prior resistance.
        boolean closedBreakout=resistance>0 && last>=resistance*1.002;
        boolean breakoutCandidate=resistanceDistance<=-0.20 && closedBreakout
                && vol15>=1.2 && vol1h>=1.2 && rsi15>=50 && rsi1h>=50
                && rsiNotOverheated;
        // Compare the latest closed 1h RSI with the immediately preceding closed 1h candle.
        double rsi1hPrevious=rsiAt(b.close,b.close.size()-1);
        boolean hourlyRsiRising=rsi1h>=rsi1hPrevious+1.0;
        double last1h=b.close.get(b.close.size()-1);
        double sma20=sma(b.close,20), sma50=sma(b.close,50);

        // Şeffaf 100 puan: saatlik momentum 20, hacim uyumu 20, seviye 20,
        // trend 15, dönüş teyidi 15, risk/ödül 10.
        int hourlyPoints = rsi1h>=55 && hourlyRsiRising ? 20
                : rsi1h>=50 && hourlyRsiRising ? 17
                : rsi1h>=50 ? 13
                : rsi1h>=45 && hourlyRsiRising ? 10
                : rsi1h>=40 ? 5 : 0;

        int volumePoints = vol15>=1.5 && vol1h>=1.5 ? 20
                : vol15>=1.2 && vol1h>=1.2 ? 16
                : vol1h>=1.2 ? 12
                : vol15>=1.5 ? 7
                : vol15>=1.2 ? 4 : 0;

        int levelPoints = supportDistance>=0 && supportDistance<=1.0 ? 10
                : nearSupport ? 6 : 0;
        if(resistanceDistance>=2.0) levelPoints+=10;
        else if(resistanceDistance>=1.0) levelPoints+=7;
        else if(resistanceDistance>=0.5) levelPoints+=4;
        else if(resistanceDistance<0 && breakoutCandidate) levelPoints+=6;
        else if(resistanceDistance<0) levelPoints+=2;
        levelPoints=Math.min(20,levelPoints);

        int trendPoints = last1h>sma20 && sma20>sma50 ? 15
                : last1h>sma20 ? 10
                : sma20>sma50 ? 8 : 0;

        int patternPoints = (divergence?8:0) + ((hammer||engulf||morning)?7:0);
        // Estimate risk to a protective stop 0.5% below the recent support.
        // This is deliberately more conservative than dividing target distance by
        // support distance alone, which overstated reward/risk on tight support levels.
        double estimatedStopRiskPct = supportDistance>0 ? supportDistance+0.50 : 0;
        double rewardRisk = estimatedStopRiskPct>0 && resistanceDistance>0
                ? resistanceDistance/estimatedStopRiskPct : 0;
        int riskRewardPoints = breakoutCandidate ? 8
                : resistanceDistance<0 ? 0
                : rewardRisk>=2.0?10:rewardRisk>=1.5?7:rewardRisk>=1.0?4:0;

        double score=hourlyPoints+volumePoints+levelPoints+trendPoints+patternPoints+riskRewardPoints;
        score=Math.max(0,Math.min(100,score));
        // A breakout bypasses the normal reward/risk calculation only after a
        // completed 15m close confirms it; a live-price poke cannot.
        boolean acceptableRiskReward = breakoutCandidate || rewardRisk>=1.0;
        // Confirmation requires non-overheated RSI and volume on both timeframes.
        boolean confirmed = score>=60 && rsi1h>=50 && rsi15>=50 && rsiNotOverheated
                && hourlyRsiRising && vol15>=1.2 && vol1h>=1.2 && acceptableRiskReward
                && (last1h>sma20 || breakoutCandidate);

        StringBuilder reasons=new StringBuilder();
        if(nearSupport) reasons.append("Desteğe yakın • ");
        if(hammer) reasons.append("Çekiç • ");
        if(engulf) reasons.append("Boğa yutan • ");
        if(morning) reasons.append("Sabah yıldızı • ");
        if(divergence) reasons.append("Pozitif RSI uyumsuzluğu • ");
        if(vol15>=1.2) reasons.append("15dk hacim artışı • ");
        if(vol1h>=1.2) reasons.append("1s hacim artışı • ");
        if(hourlyRsiRising) reasons.append("Saatlik RSI yükseliyor • ");
        if(!confirmed) {
            if(score<60) reasons.append("Toplam puan 60 altında • ");
            if(rsi1h<50) reasons.append("Saatlik RSI 50 altında • ");
            if(rsi15<50) reasons.append("15dk RSI 50 altında • ");
            if(rsi1h>=75) reasons.append("Saatlik RSI aşırı yüksek (75+) • ");
            if(rsi15>=75) reasons.append("15dk RSI aşırı yüksek (75+) • ");
            if(resistanceDistance<0 && !closedBreakout) reasons.append("Direnç üstü 15dk kapanış teyidi yok • ");
            else if(resistanceDistance<0 && !breakoutCandidate) reasons.append("Kırılım teyidi yetersiz • ");
            if(vol15<1.2) reasons.append("15dk hacim teyidi yok • ");
            if(vol1h<1.2) reasons.append("1s hacim teyidi yok • ");
            if(!hourlyRsiRising) reasons.append("Saatlik RSI yükselişi yok • ");
            if(!acceptableRiskReward) reasons.append("Teknik risk/ödül oranı 1:1 altında • ");
            if(last1h<=sma20 && !breakoutCandidate) reasons.append("Fiyat saatlik SMA20 üzerinde değil • ");
            reasons.append("Alım teyidi bekleniyor • ");
        }
        reasons.append("\nPuan katkısı: Saatlik RSI "+hourlyPoints+"/20 • Hacim "+volumePoints+"/20 • Seviye "+levelPoints+"/20")
                .append(" • Trend "+trendPoints+"/15 • Dönüş "+patternPoints+"/15 • Risk/ödül "+riskRewardPoints+"/10");
        String category=confirmed?"ALIM TEYİDİ • KOŞULLAR SAĞLANDI"
                :score>=60?"ERKEN FIRSAT • TEYİT BEKLİYOR"
                :score>=40?"İZLEME LİSTESİ":"ZAYIF ADAY";
        return new Candidate(symbol,displayPrice,ticker.optDouble("priceChangePercent",0),vol15,vol1h,
            rsi15,rsi1h,supportDistance,resistanceDistance,score,category,confirmed,reasons.toString());
    }

    private Series parse(JSONArray rows) throws Exception {
        Series s=new Series();
        // Binance'in son mumunu (henüz kapanmamış olabilir) analiz dışı bırak.
        int end=Math.max(0,rows.length()-1);
        for(int i=0;i<end;i++) {
            JSONArray r=rows.getJSONArray(i);
            s.open.add(r.getDouble(1)); s.high.add(r.getDouble(2)); s.low.add(r.getDouble(3));
            s.close.add(r.getDouble(4)); s.volume.add(r.getDouble(5));
        }
        return s;
    }
    private JSONArray getArray(String address) throws Exception {
        awaitBinanceRequestSlot();
        HttpURLConnection c=(HttpURLConnection)new URL(address).openConnection();
        c.setConnectTimeout(10000); c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent","HisseCoinTarayici/3.0");
        try {
            int code=c.getResponseCode();
            InputStream in=code>=200&&code<300?c.getInputStream():c.getErrorStream();
            StringBuilder sb=new StringBuilder();
            if(in!=null) {
                try(BufferedReader br=new BufferedReader(new InputStreamReader(in,"UTF-8"))) {
                    String line;
                    while((line=br.readLine())!=null) sb.append(line);
                }
            }
            String body=sb.toString();
            if(code<200||code>=300) {
                if(code==418||code==429||body.contains("-1003")) {
                    long retryMs=foregroundRetryAfterMs(c,code);
                    String weight=c.getHeaderField("X-MBX-USED-WEIGHT-1M");
                    SharedPreferences prefs=getSharedPreferences(PREFS,MODE_PRIVATE);
                    long until=System.currentTimeMillis()+retryMs;
                    prefs.edit().putLong(RATE_LIMIT_UNTIL,until)
                            .putString(RATE_LIMIT_REASON,"HTTP "+code
                                    +(weight==null?"":" • kullanılan ağırlık/1dk: "+weight))
                            .commit();
                    throw new RateLimitException(code,retryMs,
                            "Binance HTTP "+code+" • Retry-After: "+Math.max(1L,retryMs/1000L)+" sn");
                }
                throw new IOException("HTTP "+code+" • "+shortError(body));
            }
            return new JSONArray(body);
        } finally { c.disconnect(); }
    }

    private void awaitBinanceRequestSlot() throws Exception {
        synchronized(BINANCE_REQUEST_LOCK) {
            SharedPreferences prefs=getSharedPreferences(PREFS,MODE_PRIVATE);
            long now=System.currentTimeMillis();
            long cooldownUntil=prefs.getLong(RATE_LIMIT_UNTIL,0L);
            if(cooldownUntil>now)
                throw new RateLimitException(429,cooldownUntil-now,
                        prefs.getString(RATE_LIMIT_REASON,"Binance geçici istek sınırı"));
            long wait=Math.max(0L,nextBinanceRequestAt-now);
            if(wait>0) Thread.sleep(wait);
            now=System.currentTimeMillis();
            cooldownUntil=prefs.getLong(RATE_LIMIT_UNTIL,0L);
            if(cooldownUntil>now)
                throw new RateLimitException(429,cooldownUntil-now,
                        prefs.getString(RATE_LIMIT_REASON,"Binance geçici istek sınırı"));
            nextBinanceRequestAt=now+BINANCE_MIN_REQUEST_GAP_MS;
        }
    }

    private long foregroundRetryAfterMs(HttpURLConnection connection,int code) {
        String header=connection.getHeaderField("Retry-After");
        if(header!=null) {
            try {
                long seconds=Long.parseLong(header.trim());
                if(seconds>0) return Math.max(60000L,Math.min(seconds*1000L,24L*60L*60L*1000L));
            } catch(NumberFormatException ignored) { }
        }
        return code==418?60L*60L*1000L:15L*60L*1000L;
    }

    private String classifyError(Throwable error) {
        String message=error==null?"":String.valueOf(error.getMessage()).toLowerCase(Locale.ROOT);
        if(error instanceof RateLimitException || message.contains("http 429") || message.contains("http 418")
                || message.contains("-1003")) return "BINANCE_RATE_LIMIT";
        if(message.contains("http 5")) return "BINANCE_SERVER";
        if(message.contains("http 4")) return "BINANCE_HTTP";
        if(error instanceof SocketTimeoutException || message.contains("timeout") || message.contains("timed out"))
            return "NETWORK_TIMEOUT";
        if(error instanceof UnknownHostException || message.contains("unable to resolve host"))
            return "NETWORK_DNS";
        if(error instanceof JSONException || message.contains("json")) return "INVALID_JSON";
        if(error instanceof InterruptedException) return "INTERRUPTED";
        return "ANALYSIS_EXCEPTION";
    }

    private void addScanError(List<JSONObject> errors,String symbol,String stage,String type,String detail) {
        try {
            JSONObject item=new JSONObject();
            item.put("symbol",symbol);
            item.put("stage",stage);
            item.put("type",type);
            item.put("detail",detail==null?"Bilinmeyen hata":detail);
            item.put("time",System.currentTimeMillis());
            errors.add(item);
        } catch(Exception ignored) { }
    }

    private void saveAnalysisDiagnostics(List<JSONObject> errors,long scanAt,boolean rateLimited) {
        try {
            JSONArray saved=new JSONArray();
            for(JSONObject error:errors) saved.put(error);
            getSharedPreferences(PREFS,MODE_PRIVATE).edit()
                    .putString(ANALYSIS_DIAGNOSTICS,saved.toString())
                    .putLong("analysis_diagnostics_last_scan",scanAt)
                    .putBoolean("analysis_diagnostics_rate_limited",rateLimited)
                    .commit();
        } catch(Exception ignored) { }
    }

    private String diagnosticsSummary(List<JSONObject> errors) {
        if(errors==null || errors.isEmpty()) return "\nHata ayrıntısı: Bu taramada kaydedilmiş analiz hatası yok.";
        LinkedHashMap<String,Integer> groups=new LinkedHashMap<>();
        for(JSONObject error:errors) {
            String key=error.optString("stage","ANALİZ")+" / "+error.optString("type","UNKNOWN");
            groups.put(key,groups.containsKey(key)?groups.get(key)+1:1);
        }
        StringBuilder out=new StringBuilder("\nHata dağılımı: ");
        boolean first=true;
        for(Map.Entry<String,Integer> entry:groups.entrySet()) {
            if(!first) out.append(" • ");
            out.append(entry.getKey()).append(": ").append(entry.getValue());
            first=false;
        }
        out.append("\nSon hata örnekleri: ");
        int limit=Math.min(8,errors.size());
        for(int i=0;i<limit;i++) {
            if(i>0) out.append(" | ");
            JSONObject error=errors.get(i);
            out.append(error.optString("symbol","?")).append(" — ")
                    .append(error.optString("stage","?")).append(" — ")
                    .append(error.optString("type","?"));
        }
        return out.toString();
    }

    private static final class AnalysisException extends Exception {
        final String symbol,stage,type;
        AnalysisException(String symbol,String stage,String type,String detail,Throwable cause) {
            super(detail,cause);
            this.symbol=symbol; this.stage=stage; this.type=type;
        }
    }

    private String shortError(String body) {
        if(body==null||body.isEmpty()) return "yanıt gövdesi boş";
        String clean=body.replace('\n',' ').replace('\r',' ').trim();
        return clean.length()>120?clean.substring(0,120):clean;
    }

    private static final class RateLimitException extends IOException {
        final int httpCode;
        final long retryAfterMs;
        RateLimitException(int httpCode,long retryAfterMs,String message) {
            super(message);
            this.httpCode=httpCode;
            this.retryAfterMs=retryAfterMs;
        }
    }
    private double ratio(ArrayList<Double> v) {
        int n=v.size(); if(n<22)return 1;
        double avg=0; for(int i=n-21;i<n-1;i++)avg+=v.get(i);
        avg/=20; return avg>0?v.get(n-1)/avg:1;
    }
    private double rsi(List<Double> c) {
        return rsiAt(c,c.size());
    }
    // Standard 14-period Wilder RSI (RMA smoothing), matching common charting platforms.
    // endExclusive lets the previous-hour comparison use the same price-series seed.
    private double rsiAt(List<Double> c,int endExclusive) {
        int end=Math.min(c.size(),endExclusive);
        if(end<15)return 50;
        double avgGain=0,avgLoss=0;
        for(int i=1;i<=14;i++) {
            double change=c.get(i)-c.get(i-1);
            if(change>0)avgGain+=change;
            else avgLoss-=change;
        }
        avgGain/=14.0;
        avgLoss/=14.0;
        for(int i=15;i<end;i++) {
            double change=c.get(i)-c.get(i-1);
            double gain=Math.max(0,change);
            double loss=Math.max(0,-change);
            avgGain=(avgGain*13.0+gain)/14.0;
            avgLoss=(avgLoss*13.0+loss)/14.0;
        }
        if(avgLoss==0) return avgGain==0 ? 50 : 100;
        double rs=avgGain/avgLoss;
        return 100.0-100.0/(1.0+rs);
    }
    private double sma(List<Double> values,int period) {
        if(values.size()<period)return 0;
        double total=0;
        for(int i=values.size()-period;i<values.size();i++)total+=values.get(i);
        return total/period;
    }
    private boolean isHammer(Series s,int i) {
        double o=s.open.get(i),c=s.close.get(i),h=s.high.get(i),l=s.low.get(i);
        double body=Math.max(Math.abs(c-o),Math.max(c,h)*0.00001);
        double lower=Math.min(o,c)-l, upper=h-Math.max(o,c);
        return lower>=body*2.0 && upper<=body*0.8 && c>=l+(h-l)*0.55;
    }
    private boolean isBullishEngulfing(Series s,int i) {
        if(i<1)return false;
        double po=s.open.get(i-1),pc=s.close.get(i-1),o=s.open.get(i),c=s.close.get(i);
        return pc<po && c>o && o<=pc && c>=po;
    }
    private boolean isMorningStar(Series s,int i) {
        if(i<2)return false;
        double o1=s.open.get(i-2),c1=s.close.get(i-2),o2=s.open.get(i-1),c2=s.close.get(i-1);
        double o3=s.open.get(i),c3=s.close.get(i);
        double body1=Math.abs(o1-c1),body2=Math.abs(o2-c2);
        return c1<o1 && body2<body1*0.45 && c3>o3 && c3>(o1+c1)/2;
    }
    private boolean positiveRsiDivergence(ArrayList<Double> c) {
        int n=c.size(); if(n<40)return false;
        int split=n-18;
        double oldLow=Double.MAX_VALUE,newLow=Double.MAX_VALUE;
        int oldIdx=-1,newIdx=-1;
        for(int i=n-36;i<split;i++) if(c.get(i)<oldLow){oldLow=c.get(i);oldIdx=i;}
        for(int i=split;i<n-2;i++) if(c.get(i)<newLow){newLow=c.get(i);newIdx=i;}
        if(oldIdx<0||newIdx<0||newLow>=oldLow*0.998)return false;
        double oldRsi=rsiAt(c,oldIdx+1),newRsi=rsiAt(c,newIdx+1);
        return newRsi>=oldRsi+3.0;
    }
    private double highest(ArrayList<Double> a,int from,int to) {
        double h=0; for(int i=Math.max(0,from);i<Math.max(0,to);i++)h=Math.max(h,a.get(i)); return h;
    }
    private double recentLow(ArrayList<Double> a,int lookback) {
        int end=a.size()-1,start=Math.max(0,end-lookback); double low=Double.MAX_VALUE;
        for(int i=start;i<end;i++) if(a.get(i)>0)low=Math.min(low,a.get(i));
        return low==Double.MAX_VALUE?0:low;
    }
    private void saveNewSignals(List<Candidate> found, Map<String,Double> live, long snapshotAt) {
        try {
            SharedPreferences p=getSharedPreferences(PREFS,MODE_PRIVATE);
            JSONArray old=new JSONArray(p.getString(HISTORY,"[]"));
            long now=snapshotAt;
            JSONArray out=new JSONArray();
            for(int i=0;i<old.length();i++) out.put(old.getJSONObject(i));
            for(Candidate c:found) {
                if(c.score<40) continue;
                boolean recent=false;
                for(int i=0;i<out.length();i++) {
                    JSONObject r=out.getJSONObject(i);
                    if(c.symbol.equals(r.optString("symbol")) && now-r.optLong("time")<DUPLICATE_WINDOW) {recent=true;break;}
                }
                if(!recent) {
                    Double entryPrice=live.get(c.symbol);
                    if(entryPrice==null || entryPrice<=0 || Double.isNaN(entryPrice) || Double.isInfinite(entryPrice))
                        continue;
                    JSONObject r=new JSONObject();
                    r.put("symbol",c.symbol); r.put("price",entryPrice); r.put("time",snapshotAt);
                    r.put("score",c.score); r.put("category",c.category);
                    out.put(r);
                }
            }
            JSONArray trimmed=new JSONArray();
            int start=Math.max(0,out.length()-300);
            for(int i=start;i<out.length();i++) trimmed.put(out.getJSONObject(i));
            p.edit().putString(HISTORY,trimmed.toString()).apply();
        } catch(Exception ignored) {}
    }
    private void updateTrackedRecords(Map<String,Double> live, long snapshotAt) {
        try {
            SharedPreferences p=getSharedPreferences(PREFS,MODE_PRIVATE);
            JSONArray old=new JSONArray(p.getString(HISTORY,"[]"));
            long now=snapshotAt;
            int one=p.getInt("measured_1d_total",0);
            int three=p.getInt("measured_3d_total",0);
            int seven=p.getInt("measured_7d_total",0);
            boolean initialized=p.getBoolean("measurement_totals_initialized",false);
            // İlk açılışta eldeki ölçümleri sayaçlara aktar; sonraki kayıt silinmeleri toplamı azaltmaz.
            if(!initialized) {
                for(int i=0;i<old.length();i++) {
                    JSONObject r=old.optJSONObject(i);
                    if(r==null)continue;
                    if(r.has("p1"))one++;
                    if(r.has("p3"))three++;
                    if(r.has("p7"))seven++;
                }
                initialized=true;
            }
            for(int i=0;i<old.length();i++) {
                JSONObject r=old.getJSONObject(i);
                Double price=live.get(r.optString("symbol"));
                if(price==null || price<=0) continue;
                long age=now-r.optLong("time");
                double base=r.optDouble("price",0);
                if(base<=0) continue;
                if(age>=86400000L && !r.has("p1")) {
                    r.put("p1",(price/base-1)*100); r.put("p1At",now); one++;
                }
                if(age>=259200000L && !r.has("p3")) {
                    r.put("p3",(price/base-1)*100); r.put("p3At",now); three++;
                }
                if(age>=604800000L && !r.has("p7")) {
                    r.put("p7",(price/base-1)*100); r.put("p7At",now); seven++;
                }
            }
            p.edit().putString(HISTORY,old.toString())
                    .putInt("measured_1d_total",one).putInt("measured_3d_total",three)
                    .putInt("measured_7d_total",seven)
                    .putBoolean("measurement_totals_initialized",initialized).commit();
        } catch(Exception ignored) {}
    }
    // Yeni doğrulama kayıtları eski sinyal geçmişinden tamamen ayrı tutulur.
    private static final String VALIDATION_HISTORY = "validated_signals_v1";
    private static final long[] VALIDATION_TARGETS = {
        60L*60L*1000L, 4L*60L*60L*1000L, 24L*60L*60L*1000L,
        3L*24L*60L*60L*1000L, 7L*24L*60L*60L*1000L
    };
    private static final String[] VALIDATION_KEYS = {"m1h","m4h","m24h","m3d","m7d"};
    private static final String[] VALIDATION_LABELS = {"1s","4s","24s","3g","7g"};
    private static final long[] VALIDATION_GRACE = {
        20L*60L*1000L, 30L*60L*1000L, 2L*60L*60L*1000L,
        6L*60L*60L*1000L, 12L*60L*60L*1000L
    };

    private void recordAndMeasureConfirmedSignals(List<Candidate> found,
            Map<String,Double> live, long snapshotAt) {
        synchronized (EarlyOpportunityActivity.class) {
            try {
                SharedPreferences p=getSharedPreferences(PREFS,MODE_PRIVATE);
                JSONArray records=new JSONArray(p.getString(VALIDATION_HISTORY,"[]"));
                for(int i=0;i<records.length();i++) {
                    JSONObject r=records.optJSONObject(i);
                    if(r==null) continue;
                    Double current=live.get(r.optString("symbol"));
                    if(current==null || current<=0 || Double.isNaN(current) || Double.isInfinite(current)) continue;
                    long entryAt=r.optLong("entryAt",0L);
                    double entry=r.optDouble("entryPrice",0);
                    if(entryAt<=0 || entry<=0) continue;
                    long age=snapshotAt-entryAt;
                    if(age<0) continue;
                    for(int j=0;j<VALIDATION_TARGETS.length;j++) {
                        String key=VALIDATION_KEYS[j];
                        if(r.has(key)) continue;
                        // Re-open old missed checkpoints; the actual elapsed time is retained.
                        r.remove(key+"_missed");
                        r.remove(key+"_missedAt");
                        if(age>=VALIDATION_TARGETS[j]) {
                            JSONObject m=new JSONObject();
                            m.put("price",current);
                            m.put("returnPct",(current/entry-1.0)*100.0);
                            m.put("measuredAt",snapshotAt);
                            m.put("elapsedMs",age);
                            m.put("targetMs",VALIDATION_TARGETS[j]);
                            m.put("delayMs",Math.max(0L,age-VALIDATION_TARGETS[j]));
                            m.put("late",age>VALIDATION_TARGETS[j]+VALIDATION_GRACE[j]);
                            m.put("source","Binance ticker lastPrice; app capture time");
                            r.put(key,m);
                        }
                    }
                }
                for(Candidate candidate:found) {
                    if(!candidate.confirmed) continue;
                    Double entryPrice=live.get(candidate.symbol);
                    if(entryPrice==null || entryPrice<=0) continue;
                    boolean duplicate=false;
                    for(int i=records.length()-1;i>=0;i--) {
                        JSONObject prior=records.optJSONObject(i);
                        if(prior==null || !candidate.symbol.equals(prior.optString("symbol"))) continue;
                        long priorAt=prior.optLong("entryAt",0L);
                        if(snapshotAt>=priorAt && snapshotAt-priorAt<DUPLICATE_WINDOW) {
                            duplicate=true; break;
                        }
                    }
                    if(duplicate) continue;
                    JSONObject r=new JSONObject();
                    r.put("schema","signal-validation-v1");
                    r.put("symbol",candidate.symbol);
                    r.put("entryPrice",entryPrice);
                    r.put("entryAt",snapshotAt);
                    r.put("score",candidate.score);
                    r.put("rsi15",candidate.rsi15);
                    r.put("rsi1h",candidate.rsi1h);
                    r.put("vol15",candidate.vol15);
                    r.put("vol1h",candidate.vol1h);
                    r.put("supportDistance",candidate.supportDistance);
                    r.put("resistanceDistance",candidate.resistanceDistance);
                    r.put("confirmation",true);
                    r.put("entryPriceSource","Binance 24hr ticker lastPrice");
                    records.put(r);
                }
                JSONArray kept=new JSONArray();
                int keepStart=Math.max(0,records.length()-1000);
                for(int i=keepStart;i<records.length();i++) kept.put(records.getJSONObject(i));
                p.edit().putString(VALIDATION_HISTORY,kept.toString()).commit();
            } catch(Exception ignored) { }
        }
    }

    private void updateHistoryLabel() {
        try {
            SharedPreferences p=getSharedPreferences(PREFS,MODE_PRIVATE);
            JSONArray legacy=new JSONArray(p.getString(HISTORY,"[]"));
            JSONArray validated=new JSONArray(p.getString(VALIDATION_HISTORY,"[]"));
            int[] measured=new int[VALIDATION_KEYS.length];
            int[] onTime=new int[VALIDATION_KEYS.length];
            int[] lateByHorizon=new int[VALIDATION_KEYS.length];
            int[] pending=new int[VALIDATION_KEYS.length];
            int[] missed=new int[VALIDATION_KEYS.length];
            int lateMeasurements=0;
            for(int i=0;i<validated.length();i++) {
                JSONObject r=validated.optJSONObject(i);
                if(r==null) continue;
                for(int j=0;j<VALIDATION_KEYS.length;j++) {
                    JSONObject checkpoint=r.optJSONObject(VALIDATION_KEYS[j]);
                    if(checkpoint!=null) {
                        measured[j]++;
                        if(checkpoint.optBoolean("late",false)) {
                            lateMeasurements++;
                            lateByHorizon[j]++;
                        } else {
                            onTime[j]++;
                        }
                    } else if(r.optBoolean(VALIDATION_KEYS[j]+"_missed",false)) {
                        missed[j]++;
                    } else {
                        pending[j]++;
                    }
                }
            }
            StringBuilder counts=new StringBuilder();
            StringBuilder onTimeCounts=new StringBuilder();
            StringBuilder lateCounts=new StringBuilder();
            StringBuilder pendingCounts=new StringBuilder();
            StringBuilder missedCounts=new StringBuilder();
            for(int j=0;j<measured.length;j++) {
                if(j>0) {
                    counts.append("/");
                    onTimeCounts.append("/");
                    lateCounts.append("/");
                    pendingCounts.append("/");
                    missedCounts.append("/");
                }
                counts.append(measured[j]);
                onTimeCounts.append(onTime[j]);
                lateCounts.append(lateByHorizon[j]);
                pendingCounts.append(pending[j]);
                missedCounts.append(missed[j]);
            }
            long bgAt=p.getLong("validation_bg_last_success",0L);
            String bgText=bgAt>0
                ? new java.text.SimpleDateFormat("dd.MM HH:mm",Locale.getDefault()).format(new java.util.Date(bgAt))
                : "henüz çalışmadı";
            int bgUpdated=p.getInt("validation_bg_last_updated",0);
            int bgFailed=p.getInt("validation_bg_last_failed",0);
            int bgFailedRecords=p.getInt("validation_bg_last_failed_records",0);
            int bgStale=p.getInt("validation_bg_last_stale",0);
            int bgStaleRecords=p.getInt("validation_bg_last_stale_records",0);
            String bgError=p.getString("validation_bg_last_error","");
            long foregroundUntil=p.getLong(RATE_LIMIT_UNTIL,0L);
            String foregroundError=p.getString(RATE_LIMIT_REASON,"");
            String foregroundWait=foregroundUntil>System.currentTimeMillis()
                    ? "\nÖn plan Binance beklemesi: "+foregroundError+" • kalan "+Math.max(1L,(foregroundUntil-System.currentTimeMillis())/60000L)+" dk"
                    : "";
            historyStatus.setText("Eski kayıt: "+legacy.length()
                +" • Yeni teyitli sinyal: "+validated.length()
                +"\nÖlçülen 1s/4s/24s/3g/7g: "+counts
                +"\nZamanında: "+onTimeCounts+" • Gecikmeli: "+lateCounts+" (toplam "+lateMeasurements+")"
                +"\nBekleyen: "+pendingCounts+" • Kaçırılan: "+missedCounts
                +"\nArka plan son kontrol: "+bgText+" • Yeni ölçüm: "+bgUpdated+" • Fiyat hatası: "+bgFailed+" parite / "+bgFailedRecords+" kayıt"
                +" • Eski işlemli: "+bgStale+" parite / "+bgStaleRecords+" kayıt"
                +(bgError.isEmpty()?"":"\nDurum: "+bgError)
                +foregroundWait);
        } catch(Exception e) { historyStatus.setText("Sinyal ölçüm kayıtları hazırlanıyor."); }
    }
    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
    private String safe(String s){return s==null?"Bilinmeyen hata":s;}
    private void addMessage(String msg){TextView t=new TextView(this);t.setText(msg);t.setPadding(12,18,12,18);results.addView(t);}
    private void addCandidate(Candidate c,int rank) {
        LinearLayout card=new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(14,12,14,12);
        GradientDrawable bg=new GradientDrawable();bg.setColor(Color.WHITE);bg.setCornerRadius(18);card.setBackground(bg);
        LinearLayout.LayoutParams cp=new LinearLayout.LayoutParams(-1,-2);cp.setMargins(0,0,0,10);results.addView(card,cp);
        TextView head=new TextView(this);
        head.setText(rank+". "+displayPair(c.symbol)+"   •   "+String.format(Locale.US,"%.0f/100",c.score));
        head.setTextSize(18);head.setTypeface(Typeface.DEFAULT,Typeface.BOLD);head.setTextColor(Color.rgb(25,65,105));card.addView(head);
        TextView category=new TextView(this);category.setText(c.category);category.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        category.setTextColor(c.confirmed?Color.rgb(20,125,75):Color.rgb(175,105,25));card.addView(category);
        TextView detail=new TextView(this);
        detail.setText("Fiyat: "+String.format(Locale.US,"%.8f",c.price)+" USDT"
            +"\n24s değişim: "+String.format(Locale.US,"%+.2f%%",c.dayChange)
            +"\nHacim oranı: 15dk "+String.format(Locale.US,"%.2fx",c.vol15)+" • 1s "+String.format(Locale.US,"%.2fx",c.vol1h)
            +"\nRSI: 15dk "+String.format(Locale.US,"%.1f",c.rsi15)+" • 1s "+String.format(Locale.US,"%.1f",c.rsi1h)
            +"\nSon dip desteğine mesafe: "+String.format(Locale.US,"%.2f%%",c.supportDistance)
            +"\nYakın dirence mesafe: "+String.format(Locale.US,"%.2f%%",c.resistanceDistance)
            +"\nAlım teyidi: "+(c.confirmed?"EVET":"BEKLENİYOR")
            +"\nNedenler ve puan dağılımı: "+c.reasons);
        detail.setTextColor(Color.rgb(65,72,82));detail.setPadding(0,6,0,0);card.addView(detail);
    }
    @Override protected void onDestroy(){workers.shutdownNow();super.onDestroy();}

    static class Series {
        ArrayList<Double> open=new ArrayList<>(),high=new ArrayList<>(),low=new ArrayList<>(),close=new ArrayList<>(),volume=new ArrayList<>();
    }
    static class Candidate {
        String symbol,category,reasons;
        double price,dayChange,vol15,vol1h,rsi15,rsi1h,supportDistance,resistanceDistance,score;
        boolean confirmed;
        Candidate(String s,double p,double d,double v15,double v1,double r15,double r1,double sup,double res,double sc,String cat,boolean isConfirmed,String why){
            symbol=s;price=p;dayChange=d;vol15=v15;vol1h=v1;rsi15=r15;rsi1h=r1;supportDistance=sup;resistanceDistance=res;score=sc;category=cat;confirmed=isConfirmed;reasons=why;
        }
    }
}