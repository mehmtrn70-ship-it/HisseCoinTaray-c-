package com.hissecointarayici.app;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.TimeUnit;

public final class EarlyOpportunityValidationScheduler {
    private static final String PERIODIC_NAME = "early-opportunity-validation-periodic";
    private static final String IMMEDIATE_NAME = "early-opportunity-validation-now";
    private static final String PREFS = "early_opportunity_v2";
    private static final String HISTORY_KEY = "validated_signals_v1";
    private static final long[] TARGETS = {
        60L*60L*1000L, 4L*60L*60L*1000L, 24L*60L*60L*1000L,
        3L*24L*60L*60L*1000L, 7L*24L*60L*60L*1000L
    };
    private static final String[] KEYS = {"m1h","m4h","m24h","m3d","m7d"};

    private EarlyOpportunityValidationScheduler() { }

    public static void ensureScheduled(Context context) {
        Context app = context.getApplicationContext();
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();

        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                EarlyOpportunityValidationWorker.class, 15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build();
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, periodic);

        OneTimeWorkRequest immediate = new OneTimeWorkRequest.Builder(EarlyOpportunityValidationWorker.class)
                .setConstraints(constraints)
                .build();
        WorkManager.getInstance(app).enqueueUniqueWork(
                IMMEDIATE_NAME, ExistingWorkPolicy.KEEP, immediate);

        scheduleNext(app, 0L);
    }

    // One unique delayed worker tracks the earliest outstanding checkpoint.
    // Periodic work remains a fallback if Android delays background execution.
    public static void scheduleNext(Context context, long minimumDelayMs) {
        Context app = context.getApplicationContext();
        long now = System.currentTimeMillis();
        long earliestDue = Long.MAX_VALUE;
        try {
            SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray records = new JSONArray(prefs.getString(HISTORY_KEY, "[]"));
            for (int i = 0; i < records.length(); i++) {
                JSONObject record = records.optJSONObject(i);
                if (record == null) continue;
                long entryAt = record.optLong("entryAt", 0L);
                if (entryAt <= 0 || record.optDouble("entryPrice", 0.0) <= 0) continue;
                for (int j = 0; j < TARGETS.length; j++) {
                    if (record.has(KEYS[j])) continue;
                    long dueAt = entryAt + TARGETS[j];
                    if (dueAt < earliestDue) earliestDue = dueAt;
                }
            }
        } catch (Exception ignored) {
            return;
        }
        if (earliestDue == Long.MAX_VALUE) return;

        long runAt = Math.max(earliestDue, now + Math.max(0L, minimumDelayMs));
        long delay = Math.max(0L, runAt - now);
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build();
        OneTimeWorkRequest next = new OneTimeWorkRequest.Builder(EarlyOpportunityValidationWorker.class)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build();
        String uniqueName = "early-opportunity-validation-due-" + runAt;
        WorkManager.getInstance(app).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, next);
    }
}
