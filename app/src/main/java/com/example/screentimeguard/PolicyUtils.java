package com.example.screentimeguard;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.UserManager;
import android.telecom.TelecomManager;
import android.view.accessibility.AccessibilityManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

public final class PolicyUtils {
    private PolicyUtils() {}

    public static final String ADGUARD_PACKAGE = "com.adguard.android";
    public static final String MESSENGER_PACKAGE = "com.facebook.orca";

    private static final Set<String> ALWAYS_BLOCKED = new HashSet<>(Arrays.asList(
            "com.android.chrome", "com.sec.android.app.sbrowser", "org.mozilla.firefox",
            "org.mozilla.fenix", "com.microsoft.emmx", "com.opera.browser", "com.brave.browser",
            "com.vivaldi.browser", "com.duckduckgo.mobile.android", "com.android.vending",
            "com.sec.android.app.samsungapps", "com.huawei.appmarket", "com.xiaomi.mipicks",
            "com.amazon.venezia", "com.oppo.market", "com.heytap.market", "com.bbk.appstore",
            "com.vivo.appstore"));

    private static final Set<String> BUILT_IN_ALLOWED_AFTER_LIMIT = new HashSet<>(Arrays.asList(
            "com.google.android.apps.maps",
            "hu.webvalto.bkkfutar"
    ));

    public static ComponentName admin(Context c) {
        return new ComponentName(c, GuardDeviceAdminReceiver.class);
    }

    public static DevicePolicyManager dpm(Context c) {
        return (DevicePolicyManager)c.getSystemService(Context.DEVICE_POLICY_SERVICE);
    }

    public static boolean isDeviceOwner(Context c) {
        DevicePolicyManager d = dpm(c);
        return d != null && d.isDeviceOwnerApp(c.getPackageName());
    }

    public static boolean isGuardianLockTaskPermitted(Context c) {
        if (!isDeviceOwner(c)) return false;
        try {
            DevicePolicyManager d = dpm(c);
            return d != null && d.isLockTaskPermitted(c.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isAlwaysBlockedPackage(String packageName) {
        return ALWAYS_BLOCKED.contains(packageName);
    }

    public static boolean isBuiltInAllowedPackage(String packageName) {
        return BUILT_IN_ALLOWED_AFTER_LIMIT.contains(packageName);
    }

    public static boolean isMessengerLinkGuardEnabled(Context c) {
        try {
            AccessibilityManager manager =
                    (AccessibilityManager)c.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (manager == null) return false;

            List<AccessibilityServiceInfo> enabled =
                    manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);

            ComponentName expected = new ComponentName(c, MessengerLinkGuardService.class);
            for (AccessibilityServiceInfo info : enabled) {
                if (info == null || info.getResolveInfo() == null
                        || info.getResolveInfo().serviceInfo == null) continue;

                ComponentName actual = new ComponentName(
                        info.getResolveInfo().serviceInfo.packageName,
                        info.getResolveInfo().serviceInfo.name);
                if (expected.equals(actual)) return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static boolean isAdGuardInstalled(Context c) {
        try {
            c.getPackageManager().getPackageInfo(ADGUARD_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static boolean isAdGuardUninstallBlocked(Context c) {
        if (!isDeviceOwner(c)) return false;
        try {
            return dpm(c).isUninstallBlocked(admin(c), ADGUARD_PACKAGE);
        } catch (Exception e) {
            return false;
        }
    }

    // On Android 11+ this protects AdGuard from both Settings > Force stop
    // and the Android 13 Active apps foreground-service Task Manager Stop.
    // It does not enable VPN lockdown or prevent Android's own emergency stops.
    public static boolean isAdGuardStopProtected(Context c) {
        if (!isDeviceOwner(c) || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        try {
            return dpm(c).getUserControlDisabledPackages(admin(c)).contains(ADGUARD_PACKAGE);
        } catch (Exception e) {
            return false;
        }
    }

    private static void protectAdGuardFromUserStop(DevicePolicyManager d, ComponentName a) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        try {
            // Never discard other packages already protected by the admin.
            LinkedHashSet<String> blocked = new LinkedHashSet<>(d.getUserControlDisabledPackages(a));
            if (blocked.add(ADGUARD_PACKAGE)) {
                d.setUserControlDisabledPackages(a, new ArrayList<>(blocked));
            }
        } catch (Exception ignored) {
            // VPN always-on and uninstall protection remain active independently.
        }
    }

    public static boolean isFactoryResetBlocked(Context c) {
        if (!isDeviceOwner(c)) return false;
        try {
            Bundle restrictions = dpm(c).getUserRestrictions(admin(c));
            return restrictions != null
                    && restrictions.getBoolean(UserManager.DISALLOW_FACTORY_RESET, false);
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean isAppInstallBlocked(Context c) {
        if (!isDeviceOwner(c)) return false;
        try {
            Bundle restrictions = dpm(c).getUserRestrictions(admin(c));
            return restrictions != null
                    && restrictions.getBoolean(UserManager.DISALLOW_INSTALL_APPS, false);
        } catch (Exception e) {
            return false;
        }
    }

    private static void setRestrictionIfChanged(DevicePolicyManager d, ComponentName a,
            Bundle current, String key, boolean required) {
        if (current != null && current.getBoolean(key, false) == required) return;
        if (required) d.addUserRestriction(a, key);
        else d.clearUserRestriction(a, key);
    }

    // App installation is a master guardian-controlled gate independent of screen time.
    // When disabled, installs are blocked from every source, including Play Store and APK files.
    // When enabled, both store installs and unknown-source installs are permitted.
    public static void applyInstallProtection(Context c) {
        if (!isDeviceOwner(c)) return;
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try {
            Bundle current = d.getUserRestrictions(a);
            boolean guardianWindow = Prefs.isInstallWindowActive(c);
            boolean automaticUpdates = Prefs.isUpdateOnlyModeEnabled(c);
            if (guardianWindow) {
                // PIN-authorized installation window retains its original behavior.
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_APPS, false);
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, false);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, false);
                }
            } else if (automaticUpdates) {
                // Play Store may now update installed apps without the guardian PIN.
                // All newly installed packages must be quarantined by our Device Owner.
                // Unknown-source APK installations remain restricted by Android.
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_APPS, false);
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, true);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, true);
                }
            } else {
                Prefs.clearInstallWindow(c);
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_APPS, true);
                setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES, true);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY, true);
                }
            }
        } catch (Exception ignored) {}
    }

    public static boolean enableAutomaticUpdates(Context c) {
        if (!isDeviceOwner(c)) return false;
        Set<String> installed = new HashSet<>();
        try {
            for (ApplicationInfo app : c.getPackageManager()
                    .getInstalledApplications(PackageManager.MATCH_ALL)) {
                if (app != null && app.packageName != null) installed.add(app.packageName);
            }
        } catch (Exception e) {
            return false; // Never open installation policy without a full baseline.
        }
        if (installed.isEmpty() || !Prefs.enableUpdateOnlyMode(c, installed)) return false;
        applyInstallProtection(c);
        return Prefs.isUpdateOnlyModeEnabled(c);
    }

    public static boolean disableAutomaticUpdates(Context c) {
        if (!isDeviceOwner(c) || !Prefs.disableUpdateOnlyMode(c)) return false;
        // Restoring the original strict PIN-controlled install policy never
        // automatically unhides quarantined apps.
        applyInstallProtection(c);
        return true;
    }

    // This runs on a background executor from the always-on monitor. New apps
    // are hidden with Device Owner policy, while updates of baseline packages
    // are left untouched. A new app may briefly exist before we detect it:
    // this is a quarantine, not a pre-install rejection.
    public static void quarantineUnapprovedApps(Context c) {
        if (!isDeviceOwner(c) || !Prefs.isUpdateOnlyModeEnabled(c)) return;
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        Set<String> approved = Prefs.getApprovedPackages(c);
        Set<String> pending = Prefs.getQuarantinedPackages(c);
        List<ApplicationInfo> apps;
        try {
            apps = c.getPackageManager().getInstalledApplications(PackageManager.MATCH_ALL);
        } catch (Exception e) {
            return;
        }
        for (ApplicationInfo app : apps) {
            if (!Prefs.isUpdateOnlyModeEnabled(c)) return;
            if (app == null || app.packageName == null) continue;
            String pkg = app.packageName;
            if (pkg.equals(c.getPackageName()) || system(app) || approved.contains(pkg)) continue;
            try {
                if (!d.isApplicationHidden(a, pkg)) d.setApplicationHidden(a, pkg, true);
                if (d.isApplicationHidden(a, pkg)) {
                    Prefs.recordQuarantinedPackage(c, pkg);
                } else {
                    // When Android cannot hide a package, fail closed to prevent
                    // further installs rather than claim it is quarantined.
                    Prefs.disableUpdateOnlyMode(c);
                    applyInstallProtection(c);
                    return;
                }
            } catch (Exception ignored) {
                Prefs.disableUpdateOnlyMode(c);
                applyInstallProtection(c);
                return;
            }
        }

        // Keep persisted quarantines hidden after package updates or reboot.
        for (String pkg : pending) {
            if (!Prefs.isUpdateOnlyModeEnabled(c)) return;
            if (approved.contains(pkg) || pkg.equals(c.getPackageName())) continue;
            try {
                if (!d.isApplicationHidden(a, pkg)) d.setApplicationHidden(a, pkg, true);
            } catch (Exception ignored) {}
        }
    }

    // Called only after guardian PIN authentication in InstallControlActivity.
    public static boolean approveInstalledApp(Context c, String pkg) {
        if (!isDeviceOwner(c) || pkg == null
                || !Prefs.getQuarantinedPackages(c).contains(pkg)) return false;
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try {
            if (!d.setApplicationHidden(a, pkg, false)
                    || d.isApplicationHidden(a, pkg)) return false;
            if (Prefs.approveQuarantinedPackage(c, pkg)) return true;
            // Failed to persist approval: restore quarantine.
            d.setApplicationHidden(a, pkg, true);
        } catch (Exception ignored) {}
        return false;
    }

    // Adult-content protection, app-install protection, anti-reset and anti-safe-mode policies
    // are independent of screen time. They stay active whenever this package remains Device Owner.
    public static void applyAdGuardProtection(Context c) {
        if (!isDeviceOwner(c)) return;
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);

        Bundle current = null;
        try { current = d.getUserRestrictions(a); } catch (Exception ignored) {}
        try { setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_APPS_CONTROL, false); } catch (Exception ignored) {}

        try {
            if (!d.isUninstallBlocked(a, c.getPackageName())) d.setUninstallBlocked(a, c.getPackageName(), true);
        } catch (Exception ignored) {}
        if (isAdGuardInstalled(c)) {
            try {
                if (!d.isUninstallBlocked(a, ADGUARD_PACKAGE)) d.setUninstallBlocked(a, ADGUARD_PACKAGE, true);
            } catch (Exception ignored) {}

            // Block both Active apps > Stop and Settings > Force stop.
            // This is separate from the VPN lockdown setting.
            protectAdGuardFromUserStop(d, a);

            // Original v12 behavior: reapply the always-on AdGuard policy every
            // five-second service tick. Older v12 had lockdown=false here.
            // A migration from newer versions must first preserve any existing
            // guardian-enabled lockdown until a guardian approves v12 mode locally.
            boolean alwaysOnApplied = false;
            try {
                boolean existingLockdown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        && d.isAlwaysOnVpnLockdownEnabled(a);
                boolean lockdown = !Prefs.isV12RestoreAuthorized(c)
                        && (Prefs.hadGuardianVpnLockdown(c) || existingLockdown);
                d.setAlwaysOnVpnPackage(a, ADGUARD_PACKAGE, lockdown);
                alwaysOnApplied = ADGUARD_PACKAGE.equals(d.getAlwaysOnVpnPackage(a));
            } catch (Exception ignored) {}

            if (alwaysOnApplied) {
                try { setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_CONFIG_VPN, true); } catch (Exception ignored) {}
            }
        }
        try { setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_FACTORY_RESET, true); } catch (Exception ignored) {}

        // Safe Mode disables ordinary third-party apps, which would otherwise bypass both
        // Screen Time Guard and AdGuard. Keep safe boot disabled for the entire lifetime of
        // Device Owner, independent of the daily limit or the screen-time protection toggle.
        try { setRestrictionIfChanged(d, a, current, UserManager.DISALLOW_SAFE_BOOT, true); } catch (Exception ignored) {}

        applyInstallProtection(c);
    }

    public static boolean isVpnLockdownActive(Context c) {
        if (!isDeviceOwner(c) || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
        try {
            DevicePolicyManager d = dpm(c);
            return ADGUARD_PACKAGE.equals(d.getAlwaysOnVpnPackage(admin(c)))
                    && d.isAlwaysOnVpnLockdownEnabled(admin(c));
        } catch (Exception e) {
            return false;
        }
    }

    public static void applyPersistentPolicies(Context c) {
        if (!isDeviceOwner(c)) return;
        applyAdGuardProtection(c);
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try { setRestrictionIfChanged(d, a, d.getUserRestrictions(a),
                UserManager.DISALLOW_CONFIG_DATE_TIME, true); } catch (Exception ignored) {}
    }

    public static void removeScreenTimePolicies(Context c) {
        if (!isDeviceOwner(c)) return;
        clearRestrictedMode(c);
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try { d.clearUserRestriction(a, UserManager.DISALLOW_CONFIG_DATE_TIME); } catch (Exception ignored) {}
        try { d.clearUserRestriction(a, UserManager.DISALLOW_APPS_CONTROL); } catch (Exception ignored) {}
        applyAdGuardProtection(c);
    }

    private static boolean system(ApplicationInfo i) {
        int flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP;
        return i != null && (i.flags & flags) != 0;
    }

    private static String homePackage(Context c) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = c.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String dialerPackage(Context c) {
        try {
            TelecomManager tm = (TelecomManager)c.getSystemService(Context.TELECOM_SERVICE);
            return tm == null ? null : tm.getDefaultDialerPackage();
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean isAutomaticallyAllowedVisiblePackage(Context c, String packageName) {
        if (packageName == null) return false;
        if (packageName.equals(c.getPackageName())) return true;
        if (BUILT_IN_ALLOWED_AFTER_LIMIT.contains(packageName)) return true;
        String home = homePackage(c);
        if (packageName.equals(home)) return true;
        String dialer = dialerPackage(c);
        return packageName.equals(dialer);
    }

    public static Set<String> getUserAllowedPackages(Context c) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        PackageManager pm = c.getPackageManager();
        for (String pkg : BUILT_IN_ALLOWED_AFTER_LIMIT) {
            if (!ALWAYS_BLOCKED.contains(pkg) && pm.getLaunchIntentForPackage(pkg) != null) result.add(pkg);
        }
        for (String pkg : Prefs.getExtraAllowedPackages(c)) {
            if (ALWAYS_BLOCKED.contains(pkg) || pm.getLaunchIntentForPackage(pkg) == null) continue;

            // Messenger's in-app browser is hosted inside com.facebook.orca, so package-level
            // browser blocking cannot distinguish it from chat. Fail closed: if our dedicated
            // Accessibility guard is off, Messenger is not permitted in restricted mode.
            if (MESSENGER_PACKAGE.equals(pkg) && !isMessengerLinkGuardEnabled(c)) continue;

            result.add(pkg);
        }
        return result;
    }

    public static void prepareRestrictedLockTask(Context c) {
        if (!isDeviceOwner(c)) return;

        PackageManager pm = c.getPackageManager();
        LinkedHashSet<String> allowed = new LinkedHashSet<>();
        allowed.add(c.getPackageName());

        List<ApplicationInfo> apps = pm.getInstalledApplications(PackageManager.MATCH_ALL);
        for (ApplicationInfo app : apps) {
            if (system(app)
                    && !ALWAYS_BLOCKED.contains(app.packageName)
                    && pm.getLaunchIntentForPackage(app.packageName) == null) {
                allowed.add(app.packageName);
            }
        }

        allowed.addAll(getUserAllowedPackages(c));

        String home = homePackage(c);
        if (home != null) allowed.add(home);

        String dialer = dialerPackage(c);
        if (dialer != null) allowed.add(dialer);

        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        if (!allowed.equals(new HashSet<>(Arrays.asList(d.getLockTaskPackages(a))))) {
            d.setLockTaskPackages(a, allowed.toArray(new String[0]));
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            int features = DevicePolicyManager.LOCK_TASK_FEATURE_HOME
                    | DevicePolicyManager.LOCK_TASK_FEATURE_NOTIFICATIONS
                    | DevicePolicyManager.LOCK_TASK_FEATURE_SYSTEM_INFO
                    | DevicePolicyManager.LOCK_TASK_FEATURE_OVERVIEW
                    | DevicePolicyManager.LOCK_TASK_FEATURE_GLOBAL_ACTIONS
                    | DevicePolicyManager.LOCK_TASK_FEATURE_KEYGUARD;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                features |= DevicePolicyManager.LOCK_TASK_FEATURE_BLOCK_ACTIVITY_START_IN_TASK;
            }
            if (d.getLockTaskFeatures(a) != features) d.setLockTaskFeatures(a, features);
        }
    }

    public static boolean isRestrictedModeActive(Context c) {
        try {
            ActivityManager am = (ActivityManager)c.getSystemService(Context.ACTIVITY_SERVICE);
            return am != null && am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE;
        } catch (Exception e) {
            return false;
        }
    }

    public static void enterRestrictedMode(Context c) {
        if (!isDeviceOwner(c) || isRestrictedModeActive(c)) return;

        try {
            prepareRestrictedLockTask(c);
        } catch (Exception ignored) {
            return;
        }

        if (!isGuardianLockTaskPermitted(c)) {
            clearRestrictedMode(c);
            return;
        }

        Intent i = new Intent(c, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ActivityOptions options = ActivityOptions.makeBasic();
                options.setLockTaskEnabled(true);
                c.startActivity(i, options.toBundle());
            } else {
                c.startActivity(i);
            }

            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { openHome(c); } catch (Exception ignored) {}
            }, 350L);
        } catch (Exception e) {
            clearRestrictedMode(c);
        }
    }

    public static void clearRestrictedMode(Context c) {
        if (!isDeviceOwner(c)) return;
        DevicePolicyManager d = dpm(c);
        ComponentName a = admin(c);
        try { d.setLockTaskPackages(a, new String[0]); } catch (Exception ignored) {}
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { d.setLockTaskFeatures(a, DevicePolicyManager.LOCK_TASK_FEATURE_NONE); } catch (Exception ignored) {}
        }
    }

    public static void guardianExitRestrictedMode(Activity activity) {
        try { activity.stopLockTask(); } catch (Exception ignored) {}
        clearRestrictedMode(activity);
    }

    public static void openHome(Context c) {
        Intent home = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        c.startActivity(home);
    }

    @SuppressWarnings("deprecation")
    public static boolean releaseDeviceOwnerForUninstall(Context c) {
        if (!isDeviceOwner(c)) return true;
        try {
            DevicePolicyManager d = dpm(c);
            ComponentName a = admin(c);
            removeScreenTimePolicies(c);
            Prefs.clearInstallWindow(c);
            try { d.clearUserRestriction(a, UserManager.DISALLOW_FACTORY_RESET); } catch (Exception ignored) {}
            try { d.clearUserRestriction(a, UserManager.DISALLOW_SAFE_BOOT); } catch (Exception ignored) {}
            try { d.clearUserRestriction(a, UserManager.DISALLOW_CONFIG_VPN); } catch (Exception ignored) {}
            try { d.setAlwaysOnVpnPackage(a, null, false); } catch (Exception ignored) {}
            try { d.clearUserRestriction(a, UserManager.DISALLOW_INSTALL_APPS); } catch (Exception ignored) {}
            try { d.clearUserRestriction(a, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES); } catch (Exception ignored) {}
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try { d.clearUserRestriction(a, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES_GLOBALLY); } catch (Exception ignored) {}
            }
            try { d.setUninstallBlocked(a, ADGUARD_PACKAGE, false); } catch (Exception ignored) {}
            try { d.setUninstallBlocked(a, c.getPackageName(), false); } catch (Exception ignored) {}
            d.clearDeviceOwnerApp(c.getPackageName());
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
