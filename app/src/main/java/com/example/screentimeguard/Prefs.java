package com.example.screentimeguard;

import android.content.Context;
import android.content.SharedPreferences;

import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class Prefs {
    private static final String NAME = "screen_time_guard";
    private static final String KEY_ENABLED = "enabled";
    // This key is persisted by v13-v19. Do not silently weaken the guardian's
    // existing lockdown when installing older v12-based code.
    private static final String KEY_PRIOR_VPN_LOCKDOWN = "vpn_lockdown_enabled";
    private static final String KEY_V12_RESTORE_AUTHORIZED = "guardian_v12_restore_authorized";
    private static final String KEY_LIMIT_MINUTES = "limit_minutes";
    private static final String KEY_OVERRIDE_UNTIL = "override_until";
    private static final String KEY_EXTRA_ALLOWED_PACKAGES = "extra_allowed_packages";

    private static final String KEY_UPDATE_MODE = "automatic_updates_quarantine_mode";
    private static final String KEY_APPROVED_APPS = "approved_install_packages";
    private static final String KEY_QUARANTINED_APPS = "quarantined_install_packages";
    private static final String KEY_INSTALL_ALLOWED_UNTIL = "install_allowed_until";
    // Legacy key from the temporary manual-toggle implementation.
    private static final String KEY_INSTALL_ALLOWED = "install_allowed";
    private static final int DEFAULT_INSTALL_WINDOW_MINUTES = 15;

    private Prefs() {}

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static boolean hadGuardianVpnLockdown(Context context) {
        return prefs(context).getBoolean(KEY_PRIOR_VPN_LOCKDOWN, false);
    }

    // Only call setV12RestoreAuthorized(true) after local Guardian PIN verification.
    public static boolean isV12RestoreAuthorized(Context context) {
        return prefs(context).getBoolean(KEY_V12_RESTORE_AUTHORIZED, false);
    }

    public static boolean setV12RestoreAuthorized(Context context, boolean authorized) {
        return prefs(context).edit().putBoolean(KEY_V12_RESTORE_AUTHORIZED, authorized).commit();
    }

    public static int getLimitMinutes(Context context) {
        return prefs(context).getInt(KEY_LIMIT_MINUTES, 120);
    }

    public static void setLimitMinutes(Context context, int minutes) {
        prefs(context).edit().putInt(KEY_LIMIT_MINUTES, minutes).apply();
    }

    public static Set<String> getExtraAllowedPackages(Context context) {
        Set<String> stored = prefs(context).getStringSet(KEY_EXTRA_ALLOWED_PACKAGES, Collections.emptySet());
        return new HashSet<>(stored == null ? Collections.emptySet() : stored);
    }

    public static void setExtraAllowedPackages(Context context, Set<String> packages) {
        prefs(context).edit().putStringSet(KEY_EXTRA_ALLOWED_PACKAGES, new HashSet<>(packages)).apply();
    }

    public static long getOverrideUntil(Context context) {
        return prefs(context).getLong(KEY_OVERRIDE_UNTIL, 0L);
    }

    // Local bedtime crosses midnight: 23:00 inclusive, 06:00 exclusive.
    public static boolean isNightLockActive() {
        int hour = ZonedDateTime.now().getHour();
        return hour >= 23 || hour < 6;
    }

    public static boolean isOverrideActive(Context context) {
        return !isNightLockActive() && System.currentTimeMillis() < getOverrideUntil(context);
    }

    public static void clearOverride(Context context) {
        prefs(context).edit().remove(KEY_OVERRIDE_UNTIL).apply();
    }

    public static void unlockForMinutes(Context context, int minutes) {
        long duration = Math.max(1, minutes) * 60_000L;
        prefs(context).edit().putLong(KEY_OVERRIDE_UNTIL,
                System.currentTimeMillis() + duration).apply();
    }

    public static void unlockUntilMidnight(Context context) {
        ZonedDateTime now = ZonedDateTime.now();
        ZonedDateTime nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay(now.getZone());
        prefs(context).edit().putLong(KEY_OVERRIDE_UNTIL, nextMidnight.toInstant().toEpochMilli()).apply();
    }

    // This mode is enabled only after guardian PIN authentication in the UI.
    // The initial approved set captures apps that were already installed.
    public static boolean isUpdateOnlyModeEnabled(Context c) {
        return prefs(c).getBoolean(KEY_UPDATE_MODE, false);
    }

    public static synchronized boolean enableUpdateOnlyMode(Context c, Set<String> installedPackages) {
        Set<String> approved = new HashSet<>(installedPackages);
        approved.removeAll(getQuarantinedPackages(c));
        approved.add(c.getPackageName());
        return prefs(c).edit()
                .putStringSet(KEY_APPROVED_APPS, approved)
                .putBoolean(KEY_UPDATE_MODE, true)
                .commit();
    }

    public static synchronized boolean disableUpdateOnlyMode(Context c) {
        return prefs(c).edit().putBoolean(KEY_UPDATE_MODE, false).commit();
    }

    public static synchronized Set<String> getApprovedPackages(Context c) {
        return new HashSet<>(prefs(c).getStringSet(KEY_APPROVED_APPS, Collections.emptySet()));
    }

    public static synchronized Set<String> getQuarantinedPackages(Context c) {
        return new HashSet<>(prefs(c).getStringSet(KEY_QUARANTINED_APPS, Collections.emptySet()));
    }

    public static synchronized boolean recordQuarantinedPackage(Context c, String pkg) {
        if (getApprovedPackages(c).contains(pkg)) return false;
        Set<String> pending = getQuarantinedPackages(c);
        if (pending.contains(pkg)) return true;
        pending.add(pkg);
        return prefs(c).edit().putStringSet(KEY_QUARANTINED_APPS, pending).commit();
    }

    public static synchronized boolean approveQuarantinedPackage(Context c, String pkg) {
        Set<String> pending = getQuarantinedPackages(c);
        if (!pending.contains(pkg)) return false;
        Set<String> approved = getApprovedPackages(c);
        approved.add(pkg);
        pending.remove(pkg);
        return prefs(c).edit()
                .putStringSet(KEY_APPROVED_APPS, approved)
                .putStringSet(KEY_QUARANTINED_APPS, pending)
                .commit();
    }

    public static long getInstallAllowedUntil(Context context) {
        return prefs(context).getLong(KEY_INSTALL_ALLOWED_UNTIL, 0L);
    }

    public static boolean isInstallWindowActive(Context context) {
        return System.currentTimeMillis() < getInstallAllowedUntil(context);
    }

    public static void allowAppInstalls(Context context) {
        allowAppInstallsForMinutes(context, DEFAULT_INSTALL_WINDOW_MINUTES);
    }

    public static void allowAppInstallsForMinutes(Context context, int minutes) {
        long duration = Math.max(1, minutes) * 60_000L;
        prefs(context).edit()
                .putLong(KEY_INSTALL_ALLOWED_UNTIL, System.currentTimeMillis() + duration)
                .remove(KEY_INSTALL_ALLOWED)
                .apply();
    }

    public static void clearInstallWindow(Context context) {
        SharedPreferences p = prefs(context);
        if (!p.contains(KEY_INSTALL_ALLOWED_UNTIL) && !p.contains(KEY_INSTALL_ALLOWED)) return;
        p.edit()
                .remove(KEY_INSTALL_ALLOWED_UNTIL)
                .remove(KEY_INSTALL_ALLOWED)
                .apply();
    }
}
