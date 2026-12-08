package io.saltosdk.service;

import android.app.AlarmManager;
import android.app.IntentService;
import android.content.Intent;

import io.saltosdk.Salto;
import io.saltosdk.receiver.ConfigSyncAlarmTrigger;
import io.saltosdk.util.LogUtils;

public class ConfigSyncService extends IntentService {

    public static final String TAG = ConfigSyncService.class.getSimpleName();

    /**
     * Creates an IntentService.  Invoked by your subclass's constructor.
     */
    public ConfigSyncService() {
        super(TAG);
    }

    @Override
    protected void onHandleIntent(Intent intent) {
        LogUtils.d(TAG, "scheduleExactAlarm");
        // Can be null if this alarm outlived the publisher key (never registered, or app data
        // cleared). Unguarded, that would be an uncaught NPE on a system-triggered entry point.
        Salto acp = Salto.getInstance(this);
        if (acp == null) {
            LogUtils.e(TAG, "no Salto instance - skipping alarm scheduling");
            return;
        }
        ConfigSyncAlarmTrigger.scheduleExactAlarm(ConfigSyncService.this, (AlarmManager) getSystemService(ALARM_SERVICE), acp.getDelayMillis());
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        LogUtils.d(TAG, "cancelAlarm");
        ConfigSyncAlarmTrigger.cancelAlarm(this, (AlarmManager) getSystemService(ALARM_SERVICE));
    }

}