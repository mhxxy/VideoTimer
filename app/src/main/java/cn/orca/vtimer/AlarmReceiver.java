package cn.orca.vtimer;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Private receiver. Only an explicit scheduled alarm may start playback. */
public final class AlarmReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        try {
            if (TvCastService.EXPIRE.equals(action) || TvCastService.STOP.equals(action)) {
                long token = intent.getLongExtra("token", 0);
                if (token <= 0) return;
                if (TvCastService.STOP.equals(action)) TvCastService.stop(token);
                else if (TvCastService.expire(c, token)) recover(c, token, true);
            } else if (Schedule.START.equals(action) || Schedule.STOP.equals(action)) {
                if (intent.getData() == null) return;
                String id = intent.getData().getLastPathSegment();
                if (id == null) return;
                if (Schedule.START.equals(action)) Schedule.onStart(c, id);
                else {
                    long recovery = Schedule.onStop(c, id);
                    if (recovery != 0) recover(c, recovery, false);
                }
            } else if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                    || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                    || Intent.ACTION_TIME_CHANGED.equals(action)
                    || Intent.ACTION_TIMEZONE_CHANGED.equals(action)
                    || AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)) {
                if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
                    Schedule.cancelStop(c);
                    if (TvCastService.runs().isEmpty()) TvCastService.records(c).edit().clear().apply();
                }
                Schedule.restore(c, true);
            }
        } catch (RuntimeException failure) {
            Log.w("VideoTimer", "Alarm handling failed: " + failure.getClass().getSimpleName());
            try {
                PlaybackService.missed(c, "定时操作未能执行，请检查后台运行和闹钟权限");
            } catch (RuntimeException ignored) {
                // The system may also disallow a notification.
            }
        }
    }

    private void recover(Context c, long token, boolean isolated) {
        PendingResult pending = goAsync();
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try { TvSession.recover(app, token, isolated); }
            finally { if (pending != null) pending.finish(); }
        }, "TV-stop-recovery").start();
    }
}
