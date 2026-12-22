package com.example.screentimeguard;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;

import java.time.LocalDate;

public final class ScreenTimeTracker {
    private static final String PREFS = "local_screen_time_tracker";
    private static final String KEY_DATE = "date";
    private static final String KEY_TOTAL = "total_ms";
    private static final String KEY_LAST_SAMPLE = "last_sample_ms";
    private static final long MAX_SAMPLE_GAP_MS = 60_000L;
    // Keep idle sample timestamps in memory, but checkpoint active usage as before.
    private static long lastObservedSampleMs;
    private static boolean lastWasActive;

    private ScreenTimeTracker() {}

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String todayKey() {
        return LocalDate.now().toString();
    }

    private static boolean isActivelyUsed(Context c) {
        PowerManager pm = (PowerManager)c.getSystemService(Context.POWER_SERVICE);
        KeyguardManager km = (KeyguardManager)c.getSystemService(Context.KEYGUARD_SERVICE);
        boolean interactive = pm != null && pm.isInteractive();
        boolean locked = km != null && km.isKeyguardLocked();
        return interactive && !locked;
    }

    public static synchronized long sample(Context c) {
        SharedPreferences p = prefs(c);
        String today = todayKey();
        String storedDate = p.getString(KEY_DATE, "");
        long now = System.currentTimeMillis();

        boolean active = isActivelyUsed(c);
        if (!today.equals(storedDate)) {
            lastObservedSampleMs = now;
            lastWasActive = active;
            p.edit()
                    .putString(KEY_DATE, today)
                    .putLong(KEY_TOTAL, 0L)
                    .putLong(KEY_LAST_SAMPLE, now)
                    .apply();
            return 0L;
        }

        long total = Math.max(0L, p.getLong(KEY_TOTAL, 0L));
        long last = lastObservedSampleMs != 0L ? lastObservedSampleMs : p.getLong(KEY_LAST_SAMPLE, 0L);
        long delta = last > 0L ? now - last : 0L;

        // Only count short, continuously observed intervals while the phone is both
        // interactive and unlocked. A long gap (service stopped/rebooted) is never guessed.
        if (delta > 0L && delta <= MAX_SAMPLE_GAP_MS && active) {
            total += delta;
        }

        // Preserve the five-second durable checkpoint whenever screen time can
        // increase. On idle entry checkpoint once, then skip redundant disk writes.
        if (active || lastWasActive || lastObservedSampleMs == 0L) {
            p.edit()
                    .putString(KEY_DATE, today)
                    .putLong(KEY_TOTAL, total)
                    .putLong(KEY_LAST_SAMPLE, now)
                    .apply();
        }
        lastObservedSampleMs = now;
        lastWasActive = active;
        return total;
    }

    public static long getTodayInteractiveMillis(Context c) {
        return sample(c);
    }

    public static synchronized void resetToday(Context c) {
        long now = System.currentTimeMillis();
        lastObservedSampleMs = now;
        lastWasActive = isActivelyUsed(c);
        prefs(c).edit()
                .putString(KEY_DATE, todayKey())
                .putLong(KEY_TOTAL, 0L)
                .putLong(KEY_LAST_SAMPLE, now)
                .apply();
    }

    public static String formatDuration(long millis) {
        if (millis < 0L) return "unknown";
        long totalMinutes = millis / 60_000L;
        return (totalMinutes / 60L) + "h " + (totalMinutes % 60L) + "m";
    }
}
