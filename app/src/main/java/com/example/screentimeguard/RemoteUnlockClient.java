package com.example.screentimeguard;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.atomic.AtomicBoolean;

public final class RemoteUnlockClient {
    public interface Callback {
        void onResult(boolean ok, String message);
    }

    private static final AtomicBoolean POLL_IN_FLIGHT = new AtomicBoolean(false);
    private static final long ACTIVE_POLL_MS = 30_000L;
    // The relay expires commands after 120 seconds; leave a margin for delivery.
    private static final long IDLE_POLL_MS = 60_000L;
    private static final long MAX_BACKOFF_MS = 300_000L;
    private static Network lastNetwork;
    private static long lastPollMs = -1L;
    private static volatile long retryAfterMs = 0L;
    private static volatile long failureBackoffMs = 0L;
    private static final String PIN_PROOF_PREFIX = "stg-remote-pin-v1|";

    private RemoteUnlockClient() {}

    public static void poll(Context context) {
        Context app = context.getApplicationContext();
        if (!RemoteUnlockConfig.isEnabled(app)) {
            lastNetwork = null;
            lastPollMs = -1L;
            return;
        }
        // Do not open a socket when there is no usable default network. Wi-Fi can
        // still be enabled in airplane mode, so use connectivity rather than its toggle.
        ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
        Network network = cm == null ? null : cm.getActiveNetwork();
        NetworkCapabilities caps = network == null ? null : cm.getNetworkCapabilities(network);
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            lastNetwork = null;
            lastPollMs = -1L;
            return;
        }
        if (POLL_IN_FLIGHT.get()) return;
        if (!network.equals(lastNetwork)) {
            lastNetwork = network;
            lastPollMs = -1L;
            retryAfterMs = 0L;
            failureBackoffMs = 0L;
        }
        PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
        long now = SystemClock.elapsedRealtime();
        long interval = pm != null && pm.isInteractive() ? ACTIVE_POLL_MS : IDLE_POLL_MS;
        if (now < retryAfterMs || (lastPollMs >= 0L && now - lastPollMs < interval)) return;
        if (!POLL_IN_FLIGHT.compareAndSet(false, true)) return;
        lastPollMs = now;

        new Thread(() -> {
            HttpURLConnection c = null;
            boolean responseOk = false;
            try {
                String base = RemoteUnlockConfig.getBaseUrl(app);
                String deviceId = RemoteUnlockConfig.getDeviceId(app);
                c = connection(
                        base + "/v1/command?deviceId=" + java.net.URLEncoder.encode(deviceId, "UTF-8"),
                        "GET", RemoteUnlockConfig.getSecret(app), null);
                int code = c.getResponseCode();
                if (code == 204) {
                    responseOk = true;
                    return;
                }
                if (code != 200) return;

                JSONObject command = new JSONObject(readBody(c));
                responseOk = true;
                String id = command.optString("id", "");
                if (id.isEmpty()) return;

                if (id.equals(RemoteUnlockConfig.getLastCommandId(app))) {
                    acknowledge(app, id);
                    return;
                }

                long expiresAt = command.optLong("expiresAt", 0L);
                if (expiresAt > 0L && System.currentTimeMillis() >= expiresAt) return;

                String action = command.optString("action", "");
                String toast;
                boolean clearRestrictedMode = false;

                if ("unlock_for_minutes".equals(action)) {
                    int minutes = command.optInt("minutes", 0);
                    if (minutes != 15 && minutes != 30 && minutes != 60) return;
                    Prefs.unlockForMinutes(app, minutes);
                    clearRestrictedMode = true;
                    toast = "Parent remotely unlocked for " + minutes + " minutes";
                } else if ("unlock_until_midnight".equals(action)) {
                    Prefs.unlockUntilMidnight(app);
                    clearRestrictedMode = true;
                    toast = "Parent remotely unlocked until midnight";
                } else if ("allow_app_installs_15".equals(action)) {
                    Prefs.allowAppInstallsForMinutes(app, 15);
                    PolicyUtils.applyInstallProtection(app);
                    toast = "Parent allowed app installations for 15 minutes";
                } else {
                    return;
                }

                RemoteUnlockConfig.setLastCommandId(app, id);
                if (clearRestrictedMode) {
                    if (Prefs.isEnabled(app) && Prefs.isNightLockActive()) {
                        toast = "Parent unlock received; night lock remains active until 06:00";
                    } else {
                        PolicyUtils.clearRestrictedMode(app);
                    }
                }
                acknowledge(app, id);

                String finalToast = toast;
                new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(app, finalToast, Toast.LENGTH_LONG).show());
            } catch (Exception ignored) {
                // Remote control is fail-closed: a network error never unlocks the device.
            } finally {
                if (c != null) c.disconnect();
                if (responseOk) {
                    failureBackoffMs = 0L;
                    retryAfterMs = 0L;
                } else {
                    failureBackoffMs = Math.min(MAX_BACKOFF_MS,
                            Math.max(interval, failureBackoffMs * 2L));
                    retryAfterMs = SystemClock.elapsedRealtime() + failureBackoffMs;
                }
                POLL_IN_FLIGHT.set(false);
            }
        }, "remote-unlock-poll").start();
    }

    public static void registerAsync(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            boolean ok = false;
            String message;
            try {
                if (!PinStore.hasPin(app)) {
                    throw new IllegalStateException("guardian_pin_missing");
                }
                RemoteUnlockConfig.ensureCredentials(app);

                RegistrationResult result = registerOnce(app);
                if (!result.ok && result.code == 409
                        && "legacy_admin_migration_required".equals(result.error)) {
                    if (revokeBlocking(app)) {
                        result = registerOnce(app);
                        if (result.ok) {
                            ok = true;
                            message = "Remote pairing refreshed";
                        } else {
                            message = registrationMessage(result);
                        }
                    } else {
                        message = "Could not refresh the old remote pairing";
                    }
                } else {
                    ok = result.ok;
                    message = registrationMessage(result);
                }
            } catch (IllegalStateException e) {
                message = "Set a guardian PIN before enabling parent remote";
            } catch (Exception e) {
                message = "Could not reach the remote unlock relay";
            }

            boolean resultOk = ok;
            String resultMessage = message;
            new Handler(Looper.getMainLooper()).post(() -> callback.onResult(resultOk, resultMessage));
        }, "remote-unlock-register").start();
    }

    public static void revokeAsync(Context context, Callback callback) {
        Context app = context.getApplicationContext();
        new Thread(() -> {
            boolean ok;
            String message;
            try {
                ok = revokeBlocking(app);
                message = ok ? "Remote pairing revoked" : "Local remote access disabled; relay revoke failed";
            } catch (Exception e) {
                ok = false;
                message = "Local remote access disabled; relay could not be reached";
            }
            boolean result = ok;
            String resultMessage = message;
            new Handler(Looper.getMainLooper()).post(() -> callback.onResult(result, resultMessage));
        }, "remote-unlock-revoke").start();
    }

    private static RegistrationResult registerOnce(Context app) throws Exception {
        String secret = RemoteUnlockConfig.getSecret(app);
        String verifier = PinStore.remotePinVerifier(app);
        String salt = PinStore.remotePinSalt(app);
        if (verifier.isEmpty() || salt.isEmpty()) {
            throw new IllegalStateException("guardian_pin_missing");
        }

        JSONObject body = new JSONObject();
        body.put("deviceId", RemoteUnlockConfig.getDeviceId(app));
        body.put("guardianProof", guardianProof(secret, verifier));
        body.put("pinSalt", salt);
        body.put("pinIterations", PinStore.remotePinIterations());

        HttpURLConnection c = connection(
                RemoteUnlockConfig.getBaseUrl(app) + "/v1/register",
                "POST", secret, RemoteUnlockConfig.getAdminSecret(app));
        writeJson(c, body);
        int code = c.getResponseCode();
        String error = "";
        if (code < 200 || code >= 300) {
            try {
                String response = readAnyBody(c);
                if (!response.isEmpty()) error = new JSONObject(response).optString("error", "");
            } catch (Exception ignored) {}
        }
        return new RegistrationResult(code == 200 || code == 201, code, error);
    }

    private static String registrationMessage(RegistrationResult result) {
        if (result.ok) return "Remote unlock is ready";
        if (result.code == 401) return "Remote pairing authorization failed";
        if (result.code == 409) return "Remote pairing needs to be refreshed";
        return "Relay rejected registration (" + result.code + ")";
    }

    private static boolean revokeBlocking(Context app) throws Exception {
        JSONObject body = new JSONObject();
        body.put("deviceId", RemoteUnlockConfig.getDeviceId(app));
        HttpURLConnection c = connection(
                RemoteUnlockConfig.getBaseUrl(app) + "/v1/revoke",
                "POST", RemoteUnlockConfig.getSecret(app), RemoteUnlockConfig.getAdminSecret(app));
        writeJson(c, body);
        return c.getResponseCode() == 200;
    }

    private static String guardianProof(String secret, String verifier) throws Exception {
        String input = PIN_PROOF_PREFIX + secret + "|" + verifier;
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte b : digest) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }

    private static void acknowledge(Context context, String commandId) {
        try {
            JSONObject body = new JSONObject();
            body.put("deviceId", RemoteUnlockConfig.getDeviceId(context));
            body.put("id", commandId);
            HttpURLConnection c = connection(
                    RemoteUnlockConfig.getBaseUrl(context) + "/v1/ack",
                    "POST", RemoteUnlockConfig.getSecret(context), null);
            writeJson(c, body);
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {}
    }

    private static HttpURLConnection connection(
            String url, String method, String secret, String adminSecret) throws Exception {
        HttpURLConnection c = (HttpURLConnection)new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        c.setUseCaches(false);
        c.setRequestProperty("Authorization", "Bearer " + secret);
        if (adminSecret != null && !adminSecret.isEmpty()) {
            c.setRequestProperty("X-Device-Admin", adminSecret);
        }
        c.setRequestProperty("Accept", "application/json");
        if ("POST".equals(method)) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        }
        return c;
    }

    private static void writeJson(HttpURLConnection c, JSONObject body) throws Exception {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream out = c.getOutputStream()) {
            out.write(bytes);
        }
    }

    private static String readBody(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        return readStream(in);
    }

    private static String readAnyBody(HttpURLConnection c) throws Exception {
        InputStream in = c.getErrorStream();
        if (in == null) in = c.getInputStream();
        return in == null ? "" : readStream(in);
    }

    private static String readStream(InputStream in) throws Exception {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            StringBuilder b = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) b.append(line);
            return b.toString();
        }
    }

    private static final class RegistrationResult {
        final boolean ok;
        final int code;
        final String error;

        RegistrationResult(boolean ok, int code, String error) {
            this.ok = ok;
            this.code = code;
            this.error = error;
        }
    }
}
