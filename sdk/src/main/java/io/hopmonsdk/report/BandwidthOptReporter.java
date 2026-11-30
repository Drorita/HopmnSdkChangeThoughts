package io.hopmonsdk.report;

import android.content.Context;
import android.provider.Settings;
import android.util.Base64;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

import io.hopmonsdk.util.LogUtils;

/**
 * Reports the device's current public IP to the publisher's opt-in / opt-out routing list.
 *
 * <p>Enabled via {@code Hopmn.Builder.withBandwidthOptReporting(key)}. When enabled, the SDK fires
 * opt-in on consent-agree/start (refreshing the IP each launch, since mobile IPs change) and opt-out
 * on consent-decline — so the publisher writes no reporting code.
 *
 * <p>Auth is HTTP Basic {@code <publisher>:<key>}, where {@code key} is the publisher's opt-api
 * credential. Fire-and-forget on a background thread; silent on failure.
 */
public final class BandwidthOptReporter {

    private static final String TAG = "BandwidthOptReporter";

    /** Default opt API base; overridable via the builder. */
    public static final String DEFAULT_ENDPOINT_BASE = "https://pubs.abnetworks.io/api";

    private static final String IP_RESOLVER = "https://api.ipify.org";
    private static final int TIMEOUT_MS = 10_000;

    private BandwidthOptReporter() {}

    /** This device's connection is AVAILABLE for routing. */
    public static void reportOptIn(Context ctx, String endpointBase, String publisher, String key) {
        postIp(ctx, endpointBase + "/optin", publisher, key);
    }

    /** This device's connection must be EXCLUDED from routing. */
    public static void reportOptOut(Context ctx, String endpointBase, String publisher, String key) {
        postIp(ctx, endpointBase + "/optout", publisher, key);
    }

    private static void postIp(Context context, String endpoint, String publisher, String key) {
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                // 1. Resolve this device's current public IP.
                HttpURLConnection ipConn = (HttpURLConnection) new URL(IP_RESOLVER).openConnection();
                ipConn.setConnectTimeout(TIMEOUT_MS);
                ipConn.setReadTimeout(TIMEOUT_MS);
                String publicIp;
                try (BufferedReader r = new BufferedReader(new InputStreamReader(ipConn.getInputStream()))) {
                    publicIp = r.readLine();
                }
                ipConn.disconnect();
                if (publicIp == null || publicIp.trim().isEmpty()) {
                    LogUtils.e(TAG, "could not resolve public IP");
                    return;
                }
                publicIp = publicIp.trim();

                // 2. POST { ips, device_id } with Basic auth (publisher:key).
                String deviceId = Settings.Secure.getString(
                        app.getContentResolver(), Settings.Secure.ANDROID_ID);
                HttpURLConnection conn = (HttpURLConnection) new URL(endpoint).openConnection();
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setConnectTimeout(TIMEOUT_MS);
                conn.setReadTimeout(TIMEOUT_MS);
                conn.setRequestProperty("Content-Type", "application/json");
                // The endpoint identifies the publisher from the Basic-auth username; the password
                // is optional and not verified on send. So a null/empty key is fine (send-only).
                String pass = (key == null) ? "" : key;
                String creds = Base64.encodeToString(
                        (publisher + ":" + pass).getBytes("UTF-8"), Base64.NO_WRAP);
                conn.setRequestProperty("Authorization", "Basic " + creds);

                byte[] body = ("{\"ips\":[\"" + publicIp + "\"],\"device_id\":\"" + deviceId + "\"}")
                        .getBytes("UTF-8");
                conn.getOutputStream().write(body);
                conn.getOutputStream().close();
                int status = conn.getResponseCode();
                LogUtils.d(TAG, "POST %s ip=%s HTTP %d", endpoint, publicIp, status);
                conn.disconnect();
            } catch (Exception e) {
                LogUtils.e(TAG, "opt report failed: %s", e.getMessage());
            }
        }).start();
    }
}
