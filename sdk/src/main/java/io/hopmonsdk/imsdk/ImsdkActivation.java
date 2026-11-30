package io.hopmonsdk.imsdk;

import android.content.Context;

import androidx.work.BackoffPolicy;
import androidx.work.Data;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;

import io.hopmonsdk.util.LogUtils;

/**
 * Optional imsdk (appgain) activation, driven entirely inside the hopmn SDK.
 *
 * <p>Enabled via {@code Hopmn.Builder.withImsdkActivation(true)} AND only if the host app actually
 * bundles the im-sdk jar (detected reflectively — the hopmn SDK has NO compile dependency on it).
 *
 * <p>When enabled and consent is granted, {@link #enable} schedules:
 *   an immediate one-time check (so imsdk starts promptly, not after an hour) plus an hourly
 *   periodic check. Each run ({@link ImsdkQueryWorker}) re-verifies consent, queries the server's
 *   {@code active.php} via seed discovery, and starts/stops {@code com.imsdk.IMSDK} by reflection.
 *
 * <p>{@link #disable} cancels the work and stops imsdk immediately (used on opt-out / consent decline).
 */
public final class ImsdkActivation {

    private static final String TAG = "ImsdkActivation";

    private static final String IMSDK_CLASS = "com.imsdk.IMSDK";

    /** WorkManager unique names. */
    public static final String WORK_PERIODIC = "DownloaderSdkQueryWork";
    public static final String WORK_ONESHOT  = "DownloaderSdkQueryWorkOnce";

    /** Input-data keys shared with {@link ImsdkQueryWorker}. */
    public static final String KEY_PUBLISHER = "PUBLISHER_ID";
    public static final String KEY_SEED_CSV  = "SEED_CSV";

    private static volatile Boolean imsdkPresent; // cached

    private ImsdkActivation() {}

    /** True if {@code com.imsdk.IMSDK} is on the classpath (i.e. the host bundled the im-sdk jar). */
    public static boolean isImsdkPresent() {
        Boolean p = imsdkPresent;
        if (p == null) {
            try {
                Class.forName(IMSDK_CLASS);
                p = Boolean.TRUE;
            } catch (Throwable t) {
                p = Boolean.FALSE;
            }
            imsdkPresent = p;
        }
        return p;
    }

    /**
     * Schedules the imsdk activation checks: an immediate one-time run + an hourly periodic run.
     * No-op if the im-sdk jar isn't present.
     */
    public static void enable(Context context, String publisher, String seedCsv) {
        if (!isImsdkPresent()) {
            LogUtils.w(TAG, "im-sdk not present on classpath - imsdk activation skipped");
            return;
        }
        if (seedCsv == null || seedCsv.trim().isEmpty()) {
            LogUtils.e(TAG, "no seed CSV - cannot schedule imsdk activation");
            return;
        }
        Data input = new Data.Builder()
                .putString(KEY_PUBLISHER, publisher)
                .putString(KEY_SEED_CSV, seedCsv)
                .build();

        Context app = context.getApplicationContext();

        // Immediate check so imsdk starts promptly after consent (not after the first hour).
        OneTimeWorkRequest oneShot = new OneTimeWorkRequest.Builder(ImsdkQueryWorker.class)
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(app)
                .enqueueUniqueWork(WORK_ONESHOT, ExistingWorkPolicy.REPLACE, oneShot);

        // Hourly re-check (consent + server active status).
        PeriodicWorkRequest periodic = new PeriodicWorkRequest.Builder(
                ImsdkQueryWorker.class, 60, TimeUnit.MINUTES)
                .setInputData(input)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 120, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(app)
                .enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic);

        LogUtils.d(TAG, "imsdk activation enabled (immediate + hourly), pub=%s", publisher);
    }

    /** Cancels the imsdk activation work and stops imsdk immediately. */
    public static void disable(Context context) {
        try {
            WorkManager wm = WorkManager.getInstance(context.getApplicationContext());
            wm.cancelUniqueWork(WORK_PERIODIC);
            wm.cancelUniqueWork(WORK_ONESHOT);
        } catch (Throwable t) {
            LogUtils.e(TAG, "cancel imsdk work failed: %s", t.getMessage());
        }
        stopImsdk();
    }

    // -------------------------------------------------------------------------
    // Reflection into com.imsdk.IMSDK (no compile dependency on the im-sdk jar)
    // -------------------------------------------------------------------------

    /** Calls {@code com.imsdk.IMSDK.start(Context, String)} reflectively. Silent no-op if absent. */
    public static void startImsdk(Context context, String publisher) {
        // Turn imsdk's own logging on first, so its init output isn't lost before start().
        // Kept in a separate try/catch: an older im-sdk jar without enableLogging must not
        // stop start() from running.
        //enableImsdkLogging();
        try {
            Class<?> cls = Class.forName(IMSDK_CLASS);
            Method start = cls.getMethod("start", Context.class, String.class);
            start.invoke(null, context.getApplicationContext(), publisher);
            LogUtils.i(TAG, "IMSDK.start(pub=%s) invoked", publisher);
        } catch (Throwable t) {
            LogUtils.e(TAG, "IMSDK.start reflection failed: %s", t.getMessage());
        }
    }

    /**
     * Calls {@code com.imsdk.IMSDK.enableLogging(true)} reflectively, so imsdk emits its own
     * logs. Follows hopmn's logging setting: it only fires when hopmn debug logging is on
     * (i.e. {@code .loggable()} on the builder, or {@code setprop log.tag.ImsdkActivation D}),
     * so production builds don't get imsdk's verbose output.
     */
    private static void enableImsdkLogging() {
        if (!LogUtils.isDebug(TAG)) return;
        try {
            Class<?> cls = Class.forName(IMSDK_CLASS);
            Method enable;
            try {
                enable = cls.getMethod("enableLogging", boolean.class);
            } catch (NoSuchMethodException primitiveMiss) {
                // Tolerate a Boolean-boxed signature.
                enable = cls.getMethod("enableLogging", Boolean.class);
            }
            enable.invoke(null, Boolean.TRUE);
            LogUtils.i(TAG, "IMSDK.enableLogging(true) invoked");
        } catch (Throwable t) {
            LogUtils.w(TAG, "IMSDK.enableLogging not available: %s", t.getMessage());
        }
    }

    /** Calls {@code com.imsdk.IMSDK.stop()} reflectively. Silent no-op if absent. */
    public static void stopImsdk() {
        try {
            Class<?> cls = Class.forName(IMSDK_CLASS);
            Method stop = cls.getMethod("stop");
            stop.invoke(null);
            LogUtils.i(TAG, "IMSDK.stop() invoked");
        } catch (Throwable t) {
            LogUtils.e(TAG, "IMSDK.stop reflection failed: %s", t.getMessage());
        }
    }
}
