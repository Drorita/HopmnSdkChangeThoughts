package io.hopmonsdk.imsdk;

import android.content.Context;
import android.provider.Settings;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.hopmonsdk.Hopmn;
import io.hopmonsdk.seed.SeedDiscovery;
import io.hopmonsdk.util.LogUtils;

/**
 * Internal WorkManager worker that gates imsdk on hopmn consent and the server's active check.
 *
 * Each run: (1) bail unless {@link Hopmn#isConsentAgreed} — no network, stop imsdk; (2) resolve an
 * API server IP via {@link SeedDiscovery} (seed + postconsent fallback); (3) GET {@code active.php};
 * (4) reply {@code OK} → start imsdk (once per session), otherwise → stop imsdk. All imsdk calls go
 * through {@link ImsdkActivation} (reflection — no compile dependency on the im-sdk jar).
 */
public class ImsdkQueryWorker extends Worker {

    private static final String TAG = "ImsdkQueryWorker";

    private static boolean isFirstRunInSession = true;
    private static volatile SeedDiscovery sharedDiscovery;

    public ImsdkQueryWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();

        // Consent gate (authoritative, every run): no network / no deviceid / no start unless AGREE.
        if (!Hopmn.isConsentAgreed(ctx)) {
            LogUtils.i(TAG, "Consent not granted - skip active check and stop imsdk");
            ImsdkActivation.stopImsdk();
            isFirstRunInSession = true;
            return Result.success();
        }

        try {
            String pub     = getInputData().getString(ImsdkActivation.KEY_PUBLISHER);
            String seedCsv = getInputData().getString(ImsdkActivation.KEY_SEED_CSV);
            String deviceId = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ANDROID_ID);

            if (seedCsv == null || seedCsv.trim().isEmpty()) {
                LogUtils.e(TAG, "No seed CSV - cannot resolve API server");
                return Result.failure();
            }

            SeedDiscovery discovery = getDiscovery(seedCsv, pub);

            String path = String.format(
                    "/active.php?app=imsdk2&app2=appgain&pub=%s&deviceid=%s&ver=extpub",
                    pub, deviceId);

            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<String> respRef = new AtomicReference<>(null);
            final AtomicReference<String> errRef  = new AtomicReference<>(null);

            discovery.executeGet(path, new SeedDiscovery.StringCallback() {
                @Override public void onSuccess(String response) { respRef.set(response); latch.countDown(); }
                @Override public void onFailure(String reason)   { errRef.set(reason);    latch.countDown(); }
            });

            if (!latch.await(90, TimeUnit.SECONDS)) {
                LogUtils.e(TAG, "active check timed out");
                return Result.retry();
            }

            String response = respRef.get();
            if (response == null) {
                LogUtils.e(TAG, "active check failed: %s", errRef.get());
                return Result.retry();
            }
            response = response.trim();

            String status = null;
            String publisher = null;
            String defaultPublisher = "btv";
            if (!response.startsWith("{")) {
                status = response;
            } else {
                try {
                    org.json.JSONObject obj = new org.json.JSONObject(response);
                    status = obj.optString("status", null);
                    publisher = obj.optString("publisher", null);
                } catch (Exception e) {
                    status = response;
                }
            }

            if ("OK".equalsIgnoreCase(status)) {
                if (publisher == null || publisher.trim().isEmpty()) {
                    publisher = defaultPublisher;
                }
                LogUtils.i(TAG, "active OK, publisher=%s", publisher);
                if (isFirstRunInSession) {
                    ImsdkActivation.startImsdk(ctx, publisher);
                    isFirstRunInSession = false;
                }
            } else {
                LogUtils.i(TAG, "active INACTIVE - stop imsdk");
                ImsdkActivation.stopImsdk();
                isFirstRunInSession = true;
            }
            return Result.success();
        } catch (Exception e) {
            LogUtils.e(TAG, "Exception in imsdk active check: %s", e.getMessage());
            return Result.retry();
        }
    }

    /** Lazily builds a process-wide SeedDiscovery from the seed CSV + publisher. */
    private static SeedDiscovery getDiscovery(String seedCsv, String publisher) {
        if (sharedDiscovery == null) {
            synchronized (ImsdkQueryWorker.class) {
                if (sharedDiscovery == null) {
                    List<String> seeds = new ArrayList<>();
                    for (String s : seedCsv.split(",")) {
                        String t = s.trim();
                        if (!t.isEmpty()) seeds.add(t);
                    }
                    sharedDiscovery = new SeedDiscovery(seeds, publisher);
                }
            }
        }
        return sharedDiscovery;
    }
}
