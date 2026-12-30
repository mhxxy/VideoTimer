package cn.orca.vtimer;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** Alarms and UI callbacks run in one process. Keep an occurrence ID in the
 * PendingIntent identity so a queued, replaced broadcast cannot act on a new plan. */
public final class Schedule {
    static final String START = "cn.orca.vtimer.START";
    static final String STOP = "cn.orca.vtimer.STOP";
    private static final String NEXT = "next", DAY = "day", START_ID = "startId";
    private static final String STOP_ID = "stopId", TOKEN = "token", END = "end";

    private Schedule() {}

    private static AlarmManager alarms(Context context) {
        return context.getSystemService(AlarmManager.class);
    }

    public static boolean exact(Context context) {
        return Build.VERSION.SDK_INT < 31 || alarms(context).canScheduleExactAlarms();
    }

    public static Intent exactSettings(Context context) {
        Uri app = Uri.fromParts("package", context.getPackageName(), null);
        Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, app);
        if (Build.VERSION.SDK_INT < 31 || intent.resolveActivity(context.getPackageManager()) == null) {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app);
        }
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static PendingIntent alarmIntent(Context c, String action, String id, int flags) {
        Intent intent = new Intent(c, AlarmReceiver.class).setAction(action)
                .setData(Uri.parse("videotimer://alarm/" + id));
        return PendingIntent.getBroadcast(c, 0, intent, flags | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void discard(Context c, String action, String id) {
        if (id == null || id.isEmpty()) return;
        try {
            PendingIntent pending = alarmIntent(c, action, id, PendingIntent.FLAG_NO_CREATE);
            if (pending != null) {
                alarms(c).cancel(pending);
                pending.cancel();
            }
        } catch (RuntimeException unavailable) {
            // The occurrence ID has already been invalidated in preferences.
            Log.w("VideoTimer", "Old alarm could not be removed");
        }
    }

    // One key group per plan. A stable ID identifies the editor's target; the
    // short-lived startId identifies just one occurrence of that plan.
    private static final String TASK = "task:", AT = "next:", DATE = "day:", OCCURRENCE = "startId:";

    private static void put(SharedPreferences.Editor edit, Plan plan, long at, long day, String occurrence) {
        edit.putString(TASK + plan.id, plan.toJson()).putLong(AT + plan.id, at)
                .putLong(DATE + plan.id, day).putString(OCCURRENCE + plan.id, occurrence);
    }

    /** v1.7 used the local playback snapshot as the only scheduled plan. Keep
     * its pending alarm valid until the package-replaced handler re-arms it. */
    private static SharedPreferences records(Context c) {
        SharedPreferences prefs = Plan.store(c);
        if (!prefs.contains(NEXT)) return prefs;
        long at = prefs.getLong(NEXT, 0);
        String occurrence = prefs.getString(START_ID, "");
        Plan old = Plan.load(c);
        SharedPreferences.Editor edit = prefs.edit().remove(NEXT).remove(DAY).remove(START_ID);
        if (at > 0 && old.startMinute >= 0 && old.startMinute < 1440) {
            old.id = UUID.randomUUID().toString();
            put(edit, old, at, prefs.getLong(DAY, ClockLogic.day(at, ZoneId.systemDefault())), occurrence);
            edit.remove("plan");
        } else {
            discard(c, START, occurrence);
        }
        edit.apply();
        return prefs;
    }

    public static synchronized List<Plan> list(Context c) {
        SharedPreferences prefs = records(c);
        ArrayList<Plan> result = new ArrayList<>();
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith(TASK)) continue;
            String id = key.substring(TASK.length());
            if (prefs.getLong(AT + id, 0) <= 0) continue;
            Plan plan = Plan.fromJson(prefs.getString(key, null));
            if (id.equals(plan.id) && plan.startMinute >= 0 && plan.startMinute < 1440) result.add(plan);
        }
        result.sort(Comparator.comparingLong((Plan p) -> prefs.getLong(AT + p.id, 0))
                .thenComparing(p -> p.id));
        return result;
    }

    public static synchronized long next(Context c, String id) {
        return id == null || id.isEmpty() ? 0 : records(c).getLong(AT + id, 0);
    }

    public static synchronized long next(Context c) {
        long first = 0;
        SharedPreferences prefs = records(c);
        for (String key : prefs.getAll().keySet()) {
            if (!key.startsWith(AT)) continue;
            long at = prefs.getLong(key, 0);
            if (at > 0 && (first == 0 || at < first)) first = at;
        }
        return first;
    }

    public static synchronized Plan localPlan(Context c) {
        for (Plan p : list(c)) if (!p.cast() && !p.external) return p;
        return null;
    }

    public static synchronized long nextLocal(Context c) {
        Plan p = localPlan(c);
        return p == null ? 0 : next(c, p.id);
    }

    public static synchronized long arm(Context c, Plan plan) {
        return armAt(c, plan, System.currentTimeMillis());
    }

    static synchronized long armAt(Context c, Plan plan, long now) {
        if (plan.startMinute < -1 || plan.startMinute >= 1440 ||
                plan.endMinute < -1 || plan.endMinute >= 1440 ||
                plan.minutes < 0 || plan.count < 0) {
            throw new IllegalArgumentException("请检查播放时间和数量");
        }
        records(c);
        if (plan.startMinute < 0) {
            // Playing immediately never changes any reservation, even from the editor.
            if (!plan.cast()) {
                if (PlaybackService.busy()) throw new IllegalStateException("手机正在播放，请先结束本次放映");
                Plan snapshot = Plan.fromJson(plan.toJson());
                snapshot.id = "";
                snapshot.save(c);
            }
            return 0;
        }
        if (!exact(c)) throw new IllegalStateException("请先允许“闹钟和提醒”权限");
        long start = plan.firstSlot(now, ZoneId.systemDefault());
        if (start == 0) throw new IllegalArgumentException("请选择重复日期");
        Plan snapshot = Plan.fromJson(plan.toJson());
        if (snapshot.id.isEmpty()) snapshot.id = UUID.randomUUID().toString();
        install(c, snapshot, start);
        plan.id = snapshot.id;
        return start;
    }

    private static void install(Context c, Plan plan, long start) {
        SharedPreferences prefs = Plan.store(c);
        String previous = prefs.getString(OCCURRENCE + plan.id, null);
        String id = UUID.randomUUID().toString();
        SharedPreferences.Editor edit = prefs.edit();
        put(edit, plan, start, ClockLogic.day(start, ZoneId.systemDefault()), id);
        try {
            PendingIntent pending = alarmIntent(c, START, id, 0);
            alarms(c).setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, start, pending);
        } catch (RuntimeException error) {
            discard(c, START, id);
            throw new IllegalStateException("无法设置开始时间，请检查“闹钟和提醒”权限", error);
        }
        // Do not invalidate a previous reservation until the replacement is installed.
        edit.apply();
        discard(c, START, previous);
    }

    public static synchronized void cancel(Context c, String id) {
        if (id == null || id.isEmpty()) return;
        SharedPreferences prefs = records(c);
        String occurrence = prefs.getString(OCCURRENCE + id, null);
        prefs.edit().remove(AT + id).remove(DATE + id).remove(OCCURRENCE + id).remove(TASK + id).apply();
        discard(c, START, occurrence);
    }

    public static synchronized void cancel(Context c) {
        for (Plan p : list(c)) cancel(c, p.id);
    }

    public static void restore(Context c) {
        restore(c, false);
    }

    static synchronized void restore(Context c, boolean systemEvent) {
        long now = System.currentTimeMillis();
        ZoneId zone = ZoneId.systemDefault();
        for (Plan plan : list(c)) {
            long start = next(c, plan.id);
            long day = Plan.store(c).getLong(DATE + plan.id, ClockLogic.day(start, zone));
            boolean due = false;
            for (int minute : plan.slots()) {
                if (ClockLogic.at(day, minute, zone) == start && ClockLogic.inWindow(now, start, plan.deadline(start))) {
                    due = true;
                    break;
                }
            }
            // The UI may resume just before the alarm broadcast arrives. System
            // events, unlike UI resumes, can erase alarms, including one just due.
            if (due && !systemEvent) continue;
            long local = due ? start : plan.nextSlot(now, day, zone);
            if (!due && start > 0 && now - start >= 60000L) {
                Plan missed=plan.mixedCounts()?Plan.fromJson(plan.toJson()):plan;
                missed.useSlotCount(start,day,zone);
                ExecutionLog.skipped(c,missed,start,"恢复预约时已错过开始时间，未收到该场的启动记录");
            }
            if (local == 0) {
                cancel(c, plan.id);
                continue;
            }
            // Keep the saved plan if the exact alarm permission needs restoring.
            if (!exact(c)) continue;
            try {
                install(c, plan, local);
            } catch (IllegalStateException unavailable) {
                PlaybackService.missed(c, unavailable.getMessage());
            }
        }
    }

    static synchronized void onStart(Context c, String id) {
        onStartAt(c, id, System.currentTimeMillis());
    }

    static synchronized void onStartAt(Context c, String id, long now) {
        if (id == null || id.isEmpty()) return;
        SharedPreferences prefs = records(c);
        List<Plan> plans = list(c);
        long trigger = 0;
        for (Plan p : plans) {
            if (id.equals(prefs.getString(OCCURRENCE + p.id, null))) {
                trigger = next(c, p.id);
                break;
            }
        }
        if (trigger == 0) return; // stale, replaced or duplicate broadcast
        if (now < trigger) {
            restore(c, true);
            return;
        }
        // One alarm wakeup handles every plan already due, including different
        // TVs sharing a time. A later broadcast for a consumed ID is ignored.
        for (Plan p : plans) {
            long start = next(c, p.id);
            if (start > 0 && start <= now) {
                try {
                    fire(c, p, start, now);
                } catch (RuntimeException error) {
                    ExecutionLog.failed(c,p,start,"本次播放启动失败，请检查应用的后台运行权限");
                    PlaybackService.missed(c, "本次播放启动失败，请检查应用的后台运行权限");
                }
            }
        }
    }

    private static void fire(Context c, Plan plan, long start, long now) {
        SharedPreferences prefs = Plan.store(c);
        ZoneId zone = ZoneId.systemDefault();
        long day = prefs.getLong(DATE + plan.id, ClockLogic.day(start, zone));
        long following = !plan.daily && plan.additional.isEmpty() ? 0 : plan.nextSlot(now, day, zone);
        if (following == 0) {
            cancel(c, plan.id);
        } else {
            try {
                install(c, plan, following);
            } catch (IllegalStateException unavailable) {
                // Retain the next occurrence for restoration, never replay the current one.
                String old = prefs.getString(OCCURRENCE + plan.id, null);
                SharedPreferences.Editor edit = prefs.edit();
                put(edit, plan, following, ClockLogic.day(following, zone), "");
                edit.apply();
                discard(c, START, old);
                PlaybackService.missed(c, "下一次播放未能预约，请检查闹钟权限");
            }
        }
        // Only this occurrence gets its own repeat count. The next alarm
        // above keeps every slot, including after a skip or an overlapping run.
        plan.useSlotCount(start,day,zone);
        if (!ClockLogic.inWindow(now, start, plan.deadline(start))) {
            ExecutionLog.skipped(c,plan,start,"闹钟触发时已错过本次播放时间");
            PlaybackService.missed(c, "已错过本次开始时刻，未自动播放");
        } else if (TvCastService.runningPlan(plan.id)) {
            // The next occurrence is already armed. Consume this one without
            // changing the old worker, its media, volume or deadline, even if
            // the edit targets a different TV or switches to local playback.
            ExecutionLog.skipped(c,plan,start,"这条计划的上一场仍在投放，重叠时段不补播");
            PlaybackService.missed(c, "这条计划的上一场仍在投放，已跳过重叠时段，不补播");
        } else if (plan.cast()) {
            // The next alarm was persisted above with all its time slots.
            // Only the current run gets the volume of this specific slot.
            plan.setVolume(plan.scheduledVolume(start,day,zone));
            TvCastService.start(c, plan, start);
        } else if (PlaybackService.busy()) {
            ExecutionLog.skipped(c,plan,start,"手机仍在播放上一场，重叠时段不补播");
            PlaybackService.missed(c, "手机仍在播放上一场，本次已跳过");
        } else {
            plan.save(c);
            PlaybackService.start(c, start);
        }
    }

    /** The service timer is primary. This alarm is an independent fallback. */
    public static synchronized void armStop(Context c, long token, long deadline) {
        cancelStop(c);
        if (deadline <= 0) return;
        String id = UUID.randomUUID().toString();
        try {
            PendingIntent pending = alarmIntent(c, STOP, id, 0);
            AlarmManager manager = alarms(c);
            try {
                if (exact(c)) manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, pending);
                else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, pending);
            } catch (SecurityException revoked) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, deadline, pending);
            }
            Plan.store(c).edit().putString(STOP_ID, id).putLong(TOKEN, token).putLong(END, deadline).apply();
        } catch (RuntimeException unavailable) {
            // Do not abort the foreground service's own timer when an OEM denies alarms.
            Log.w("VideoTimer", "Stop alarm unavailable; relying on playback timer");
        }
    }

    public static synchronized void cancelStop(Context c) {
        SharedPreferences prefs = Plan.store(c);
        String id = prefs.getString(STOP_ID, null);
        prefs.edit().remove(STOP_ID).remove(TOKEN).remove(END).apply();
        discard(c, STOP, id);
    }

    static synchronized long onStop(Context c, String id) {
        SharedPreferences prefs = Plan.store(c);
        if (!id.equals(prefs.getString(STOP_ID, null))) return 0;
        long token = prefs.getLong(TOKEN, 0L);
        long deadline = prefs.getLong(END, 0L);
        if (System.currentTimeMillis() < deadline) {
            armStop(c, token, deadline);
            return 0;
        }
        cancelStop(c);
        if (!PlaybackService.active() && prefs.getLong("tvRun",0)==token) return token;
        PlaybackService.expire(c, token);
        return 0;
    }
}
