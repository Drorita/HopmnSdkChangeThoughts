package io.hopmonsdk.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.graphics.Color;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.core.app.NotificationCompat;

import com.android.volley.DefaultRetryPolicy;
import com.android.volley.Request;
import com.android.volley.toolbox.StringRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import io.hopmon.BuildConfig;
import io.hopmon.R;
import io.hopmonsdk.Hopmn;
import io.hopmonsdk.data.DataStore;
import io.hopmonsdk.event.NetworkStateChanged;
import io.hopmonsdk.job.ConfigSyncJob;
import io.hopmonsdk.seed.SeedDiscovery;
import io.hopmonsdk.util.LogUtils;

public class MoneytiserService extends Service{

    public static final String CHANNEL_ID = "ForegroundServiceChannel";

    private static final String TAG = MoneytiserService.class.getSimpleName();

    private ConfigSyncJob configSyncJob;

    private HttpManager httpManager;

    private final IBinder binder = new ProxyServiceBinder();

    public class ProxyServiceBinder extends Binder {
        public MoneytiserService getService() {
            return MoneytiserService.this;
        }
    }


    @Override
    public void onCreate() {
        // Promote to foreground FIRST. startForegroundService() gives us ~5s to call
        // startForeground() or the system kills us with RemoteServiceException; anything
        // below (getInstance, DataStore reads, SDK self-revive) is main-thread work that
        // can eat that budget on slow devices.
        ensureForeground();

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);

        try {
            Hopmn instance = Hopmn.getInstance(this);
            if (instance != null) {
                httpManager = instance.getHttpManager();
                configSyncJob = new ConfigSyncJob(this, pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG));
                LogUtils.d(TAG, "Service was created");
            }
        }
        catch(Exception ex){
            LogUtils.e(TAG, "Failed to getInstance on MoneytiserService onCreate: ", ex);
        }
    }


    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        LogUtils.d(TAG, "onStartCommand called");
        super.onStartCommand(intent, flags, startId);
        // Re-assert foreground before anything that can throw. Idempotent: a second
        // startForeground() just refreshes the notification.
        if (!ensureForeground()) {
            // Could not promote at all — stop cleanly rather than leave a service the
            // system will kill with RemoteServiceException.
            LogUtils.e(TAG, "could not enter foreground, stopping service");
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            Hopmn hopmn = Hopmn.getInstance(this);
            if (hopmn == null) {
                // No instance and nothing to revive from. START_STICKY here would have the
                // system restart a service that cannot work, forever — stop instead and let
                // the app start us again once it has built the SDK.
                LogUtils.e(TAG, "Hopmn instance is null, cannot start service logic - stopping");
                stopSelf();
                return START_NOT_STICKY;
            }
            if (configSyncJob == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                configSyncJob = new ConfigSyncJob(
                        this,
                        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
                );
            }
        //    boolean useJobScheduler = intent.getBooleanExtra(Hopmn.ASYNC_JOB_SCHEDULER_KEY, false);
            DataStore ds = hopmn.getDataStore();
            String uid = ds.get(getString(R.string.hopmon_uid_key));
            String cc  = ds.get(getString(R.string.hopmon_country_key));

            long firstInstallTime = 0;
            try {
                firstInstallTime = getPackageManager()
                        .getPackageInfo(getPackageName(), 0).firstInstallTime;
            } catch (Exception ignored) {}

            long   registeredAt      = ds.getLong("hopmon.registered_at", 0);
            String registeredVersion = ds.get("hopmon.registered_version");
            String currentVersion    = BuildConfig.VERSION_NAME;

            boolean freshInstall   = firstInstallTime > registeredAt;
            boolean versionChanged = !currentVersion.equals(registeredVersion);

            if (uid == null || cc == null || freshInstall || versionChanged) {
                LogUtils.d(TAG, "Registering device — uid=%s freshInstall=%s versionChanged=%s",
                        uid, freshInstall, versionChanged);
                register();
            } else {
                LogUtils.d(TAG, "Device already registered, uid=%s cc=%s", uid, cc);
                configSyncJob.schedule(uid, cc);
            }
        }
        catch(Exception ex)
        {
            LogUtils.e(TAG, "OnStartCommand failed! Error = %s ", ex.getMessage());
        }

        return Service.START_STICKY;
    }


    @RequiresApi(api = Build.VERSION_CODES.O)
    private void showNotification() {
        final DataStore ds = DataStore.getInstance(this);
        final String appName = ds.get("APPNAME", "Hopmn");
        final String notifyMessage = ds.get("MESSAGE", "Background service is running");

        // 1) Create/ensure channel
        final String channelId = ensureChannel("hopmn_service_chan", appName);

        // 2) Resolve a valid small icon (don’t trust persisted raw IDs)
        final int smallIcon = resolveSmallIcon(ds, R.drawable.ic_android_notify);

        // 3) PendingIntent for your service action
        Intent stopSelf = new Intent(this, MoneytiserService.class)
                .setAction("ACTION_NOTIFY_CLICKED");
        PendingIntent pStopSelf = PendingIntent.getService(
                this, 0, stopSelf,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_CANCEL_CURRENT
        );

        // 4) Build the notification (use Compat to be safe across versions)
        NotificationCompat.Builder nb = new NotificationCompat.Builder(this, channelId)
                .setContentTitle(appName)
                .setContentText(notifyMessage)
                .setSmallIcon(smallIcon)
                .setContentIntent(pStopSelf)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW);

        // Action icon must NOT be 0
        nb.addAction(new NotificationCompat.Action(
                android.R.drawable.ic_menu_close_clear_cancel, "Close", pStopSelf));

        Notification notification = nb.build();

        LogUtils.d(TAG, "foreground Service - REGULAR FOREGROUND");
        startForegroundCompat(notification);
    }

    /**
     * Promotes the service to the foreground, and never lets a failure go unanswered.
     *
     * <p>Order: the normal notification, then a bare-bones fallback that reads nothing from
     * storage. Returns {@code false} only if even the fallback could not be posted, in which
     * case the caller must stop the service — leaving it running guarantees a
     * {@code RemoteServiceException} five seconds later.
     *
     * @return {@code true} if the service is now in the foreground (or predates the requirement).
     */
    private boolean ensureForeground() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true; // no foreground-service requirement before O
        }
        try {
            LogUtils.d(TAG, "foreground Service - create notification");
            showNotification();
            return true;
        } catch (Throwable t) {
            // Persisted icon id gone stale after an app update, channel creation refused,
            // missing FGS-type permission... none of it is worth dying for.
            LogUtils.e(TAG, "showNotification failed, using fallback: %s", t.getMessage());
        }
        try {
            startForegroundCompat(buildFallbackNotification());
            LogUtils.w(TAG, "entered foreground with fallback notification");
            return true;
        } catch (Throwable t) {
            LogUtils.e(TAG, "startForeground failed entirely: %s", t.getMessage());
            return false;
        }
    }

    /**
     * {@code startForeground} with the right type per API level, falling back to the untyped
     * call if the typed one is refused (e.g. the host app's manifest dropped the matching
     * FOREGROUND_SERVICE_* permission).
     */
    private void startForegroundCompat(Notification notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) { // API 34+
            // specialUse: not subject to the Android 15 dataSync 6h/24h time limit,
            // for a legitimately continuous, user-consented background service.
            try {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } catch (Throwable t) {
                LogUtils.w(TAG, "typed startForeground(SPECIAL_USE) refused, retrying untyped: %s",
                        t.getMessage());
                startForeground(1, notification);
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } catch (Throwable t) {
                LogUtils.w(TAG, "typed startForeground(DATA_SYNC) refused, retrying untyped: %s",
                        t.getMessage());
                startForeground(1, notification);
            }
        } else {
            startForeground(1, notification);
        }
    }

    /**
     * The simplest notification the platform can post: a framework icon, literal strings, its
     * own channel, no PendingIntent and no DataStore reads — so it has nothing left to fail on.
     */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private Notification buildFallbackNotification() {
        final String channelId = "hopmn_service_chan_fallback";
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.getNotificationChannel(channelId) == null) {
            nm.createNotificationChannel(new NotificationChannel(
                    channelId, "Background service", NotificationManager.IMPORTANCE_LOW));
        }
        return new NotificationCompat.Builder(this, channelId)
                .setContentTitle("Background service is running")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    /** Create channel if needed (O+) with quiet importance suitable for foreground services. */
    @RequiresApi(api = Build.VERSION_CODES.O)
    private String ensureChannel(String id, String name) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel existing = nm.getNotificationChannel(id);
        if (existing == null) {
            NotificationChannel ch = new NotificationChannel(
                    id, name, NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ch.enableLights(false);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        return id;
    }

    /** Safely resolve small icon: prefer a stored name, then a stored int (validated), then fallback. */
    private int resolveSmallIcon(DataStore ds, int fallback) {
        // Best: store a resource *name* (stable across builds)
        String iconName = ds.get("ICON_NAME", null);
        if (iconName != null) {
            int byName = getResources().getIdentifier(iconName, "drawable", getPackageName());
            if (byName != 0) return byName;
        }
        // Legacy: stored raw int (may be stale). Validate it.
        int persisted = ds.getInt("ICON", fallback);
        try {
            getResources().getResourceName(persisted); // throws if invalid
            return persisted;
        } catch (Resources.NotFoundException ignore) {
            return fallback;
        }
    }


    /**
     * Method that will be called when someone posts an event NetworkStateChanged.
     *
     * @param event the intercepted event
     */
    public void onNetworkStateChanged(NetworkStateChanged event) {
        if (!event.isInternetConnected()) {
            LogUtils.d(TAG, "Connected to network!");
        }
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
         return binder;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        LogUtils.d(TAG, "Task removed");
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        LogUtils.d(TAG, "Detected low memory");
    }

    /**
     * Android 14 (API 34) time-limited FGS timeout (e.g. shortService). Stop promptly to
     * avoid RemoteServiceException$ForegroundServiceDidNotStopInTimeException.
     */
    @Override
    public void onTimeout(int startId) {
        LogUtils.w(TAG, "FGS onTimeout(startId=%d) — stopping to comply with platform limit", startId);
        stopSelfSafely();
    }

    /**
     * Android 15 (API 35) time-limited FGS timeout. The dataSync type has a cumulative
     * 6h / 24h budget; once it is exhausted the system calls this and the service MUST
     * stop itself, otherwise Android throws ForegroundServiceDidNotStopInTimeException.
     * We stop cleanly here. The service resumes on the next normal start trigger
     * (app launch / boot / scheduled sync) once the 24h rolling window frees budget.
     */
    @RequiresApi(api = 35)
    @Override
    public void onTimeout(int startId, int fgsType) {
        LogUtils.w(TAG, "FGS onTimeout(startId=%d, type=%d) — stopping to comply with Android 15 dataSync limit", startId, fgsType);
        stopSelfSafely();
    }

    /** Detach from foreground and stop; resource cleanup happens in onDestroy(). */
    private void stopSelfSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Exception ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {

        super.onDestroy();
        if (httpManager != null) {
            httpManager.stop();
        }
        if (configSyncJob != null) {
            configSyncJob.shutdown();
        }
        LogUtils.w(TAG, "Service was stopped");

   /*     if(!Hopmn.userStopRequest) {
            Intent restartService = new Intent(Hopmn.class.getCanonicalName());
            restartService.putExtra(Hopmn.NEED_RESTART_KEY, true);
            LocalBroadcastManager.getInstance(this).sendBroadcast(restartService);
            LogUtils.w(TAG, "Service was restarted");
        }*/
    }

    public int getRequestsCounts() {
        return configSyncJob != null ? configSyncJob.getRequestsCounts() : 1;
    }

    public List<Throwable> getErrors() {
        return configSyncJob != null ? configSyncJob.getErrors() : new ArrayList<Throwable>();
    }

    public boolean isRunning() {
        return configSyncJob != null && configSyncJob.isRunning();
    }

    public long getProxyUpTime(TimeUnit unit) {
        return configSyncJob != null ? configSyncJob.getUpTime(unit) : 0;
    }
    private static final int MAX_REGISTER_RETRIES = 5;
    private static final long RETRY_DELAY_MS = 3000;

    private final Handler retryHandler = new Handler(Looper.getMainLooper());

    private void register() {
        final String usr = UUID.randomUUID().toString();
        registerWithSeedMode(usr, 0);
    }

    // -------------------------------------------------------------------------
    // Seed-mode registration
    // -------------------------------------------------------------------------

    private void registerWithSeedMode(final String usr, final int attempt) {
        try {
            final Hopmn acp = Hopmn.getInstance(this);
            final String ver        = BuildConfig.VERSION_NAME;
            final String pub        = acp.getPublisher();
            final String cat        = acp.getCategory();
            final String domain     = acp.getDomain();
            final String foreground = String.valueOf(acp.isForegroundRunning());

            final String path = "/?domain=" + domain
                    + "&uid="        + usr
                    + "&pub="        + pub
                    + "&foreground=" + foreground
                    + "&ver="        + ver
                    + "&regcc=1"
                    + "&cid="        + cat;

            LogUtils.d(TAG, "Seed-mode registration attempt %d/%d, path: %s",
                    attempt + 1, MAX_REGISTER_RETRIES + 1, path);

            acp.getSeedDiscovery().executePost(path, new SeedDiscovery.StringCallback() {
                @Override
                public void onSuccess(String response) {
                    LogUtils.d(TAG, "Seed-mode device %s registered, response: %s", usr, response);
                    if (response != null && response.matches("[a-zA-Z]*")) {
                        acp.getDataStore().set(getString(R.string.hopmon_country_key), response);
                        acp.setCountry(response);
                    }
                    acp.getDataStore().set(getString(R.string.hopmon_uid_key), usr);
                    acp.setUid(usr);
                    acp.getDataStore().set("hopmon.registered_at", System.currentTimeMillis());
                    acp.getDataStore().set("hopmon.registered_version", BuildConfig.VERSION_NAME);
                    configSyncJob.schedule(usr, response);
                }

                @Override
                public void onFailure(String reason) {
                    LogUtils.e(TAG, "Seed-mode registration failed on attempt %d: %s",
                            attempt + 1, reason);
                    if (attempt < MAX_REGISTER_RETRIES) {
                        long delay = RETRY_DELAY_MS * (attempt + 1);
                        retryHandler.postDelayed(
                                () -> registerWithSeedMode(usr, attempt + 1), delay);
                    } else {
                        LogUtils.e(TAG, "Seed-mode registration failed after max retries");
                    }
                }
            });

        } catch (Exception ex) {
            LogUtils.e(TAG, "registerWithSeedMode exception: ", ex);
        }
    }




}
