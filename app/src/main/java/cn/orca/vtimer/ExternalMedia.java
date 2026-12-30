package cn.orca.vtimer;

import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Main-thread companion for one explicitly selected external video player. */
public final class ExternalMedia {
    public interface Listener {
        void status(String text);
        void completed();
    }

    private static final String[] COMMON = {
        "com.ss.android.ugc.aweme", "tv.danmaku.bili", "com.smile.gifmaker",
        "com.tencent.qqlive", "com.qiyi.video", "com.youku.phone",
        "com.google.android.youtube", "com.ss.android.ugc.aweme.lite", "com.ss.android.article.video"
    };

    private static ComponentName component(Context c) {
        return new ComponentName(c, SessionAccess.class);
    }

    public static boolean granted(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                return c.getSystemService(NotificationManager.class)
                        .isNotificationListenerAccessGranted(component(c));
            }
            String enabled = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
            if (enabled != null) {
                for (String entry : enabled.split(":")) {
                    if (component(c).equals(ComponentName.unflattenFromString(entry))) return true;
                }
            }
        } catch (RuntimeException unavailable) { /* Permission or service unavailable. */ }
        return false;
    }

    public static Intent accessSettings() {
        return new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
    }

    /** A shared URL must be handled by exactly the chosen app, never another app. */
    public static Intent launch(Context c, String packageName, String url) {
        if (packageName == null || packageName.isEmpty() || c.getPackageName().equals(packageName)) return null;
        PackageManager pm = c.getPackageManager();
        try {
            if (url == null || url.trim().isEmpty()) return pm.getLaunchIntentForPackage(packageName);
            Uri uri = Uri.parse(url.trim()).normalizeScheme();
            if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getHost().isEmpty() || uri.getUserInfo() != null) return null;
            Intent view = new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                    .setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ResolveInfo match = pm.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY);
            if (match == null || match.activityInfo == null || !match.activityInfo.exported
                    || !packageName.equals(match.activityInfo.packageName)) return null;
            return view;
        } catch (RuntimeException unavailable) { return null; }
    }

    public static List<String[]> targets(Context c) {
        LinkedHashSet<String> packages = new LinkedHashSet<>();
        PackageManager pm = c.getPackageManager();
        for (String pkg : COMMON) if (launch(c, pkg, null) != null) packages.add(pkg);
        if (granted(c)) {
            try {
                for (MediaController mc : c.getSystemService(MediaSessionManager.class)
                        .getActiveSessions(component(c))) packages.add(mc.getPackageName());
            } catch (RuntimeException ignored) { /* The user may have revoked access. */ }
        }
        Intent video = new Intent(Intent.ACTION_VIEW).setType("video/*");
        for (ResolveInfo info : pm.queryIntentActivities(video, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (info.activityInfo != null && info.activityInfo.exported) packages.add(info.activityInfo.packageName);
        }
        packages.remove(c.getPackageName());
        List<String[]> result = new ArrayList<>();
        for (String pkg : packages) {
            String label = pkg;
            try { label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString(); }
            catch (PackageManager.NameNotFoundException | RuntimeException ignored) {}
            result.add(new String[]{pkg, label});
        }
        return result;
    }

    private final Context context;
    private final String pkg;
    private final Listener listener;
    private final MediaSessionManager sessions;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final EpisodeCounter counter = new EpisodeCounter();
    private final MediaSessionManager.OnActiveSessionsChangedListener changes = ignored -> sync();
    private boolean started, closed, registered, readPending;
    private MediaController current;
    private MediaController.Callback callback;
    private String lastStatus = "", finalStatus = "";

    public ExternalMedia(Context context, String packageName, Listener listener) {
        this.context = context.getApplicationContext();
        this.pkg = packageName;
        this.listener = listener;
        sessions = this.context.getSystemService(MediaSessionManager.class);
    }

    public void start() { start(true); }

    public void start(boolean resumeExisting) {
        if (closed || started) return;
        started = true;
        sync();
        if (resumeExisting && current != null) resume();
        if (!closed) handler.postDelayed(this::check, 5000);
    }

    private void check() {
        if (closed) return;
        if (!registered || current == null || !granted(context)) sync();
        if (!closed) handler.postDelayed(this::check, 5000);
    }

    private MediaController selected() {
        if (!granted(context) || sessions == null || pkg == null || pkg.equals(context.getPackageName())) return null;
        MediaController first = null;
        for (MediaController mc : sessions.getActiveSessions(component(context))) {
            if (!pkg.equals(mc.getPackageName())) continue;
            PlaybackState state = mc.getPlaybackState();
            if (state != null && state.getState() == PlaybackState.STATE_PLAYING) return mc;
            if (first == null) first = mc;
        }
        return first;
    }

    private void sync() {
        if (closed) return;
        if (!granted(context) || sessions == null) {
            release();
            status("未开启通知使用权，无法控制外部播放，请手动暂停");
            return;
        }
        try {
            if (!registered) {
                sessions.addOnActiveSessionsChangedListener(changes, component(context), handler);
                registered = true;
            }
            MediaController next = selected();
            if (next != null && current != null && current.getSessionToken().equals(next.getSessionToken())) return;
            detach();
            if (next == null) {
                status("等待目标应用的播放会话，请先播放视频。无会话时需手动暂停");
                return;
            }
            current = next;
            callback = new MediaController.Callback() {
                @Override public void onMetadataChanged(MediaMetadata metadata) { changed(); }
                @Override public void onPlaybackStateChanged(PlaybackState state) { changed(); }
                private void changed() {
                    if (closed || current != next) return;
                    scheduleRead();
                }
                @Override public void onSessionDestroyed() {
                    if (closed || current != next) return;
                    detach();
                    status("播放会话已断开，等待目标应用重新播放");
                    handler.postDelayed(ExternalMedia.this::sync, 500);
                }
            };
            current.registerCallback(callback, handler);
            scheduleRead();
        } catch (RuntimeException unavailable) {
            release();
            status("暂时无法连接目标应用，请检查通知使用权");
        }
    }

    private final Runnable readState = this::observe;

    private void scheduleRead() {
        // Let the title and playback callbacks settle. Do not keep postponing
        // indefinitely when a player sends very frequent position updates.
        if (readPending) return;
        readPending = true;
        handler.postDelayed(readState, 200);
    }

    private void observe() {
        readPending = false;
        if (closed || current == null) return;
        if (!granted(context)) { sync(); return; }
        PlaybackState state;
        MediaMetadata metadata;
        try {
            state = current.getPlaybackState();
            metadata = current.getMetadata();
        } catch (RuntimeException disconnected) {
            detach();
            status("无法读取播放状态，请手动核对");
            return;
        }
        if (state == null) { status("目标应用未提供播放状态，需手动核对"); return; }
        int code = state.getState();
        boolean playing = code == PlaybackState.STATE_PLAYING;
        boolean stopped = code == PlaybackState.STATE_STOPPED || code == PlaybackState.STATE_PAUSED;
        String id = field(metadata, MediaMetadata.METADATA_KEY_MEDIA_ID);
        String title = field(metadata, MediaMetadata.METADATA_KEY_TITLE);
        if (title.isEmpty()) title = field(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        long duration = metadata == null ? 0 : metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (counter.observe(id, title, playing, stopped, duration, state.getPosition())) listener.completed();
        if (closed) return;
        if (!canPause(state)) status("目标应用未声明暂停支持，到点请核对是否停止");
        else if (!playing) status(stopped ? "目标应用已暂停或停止" : "等待目标应用开始播放");
        else if (id.isEmpty() && title.isEmpty()) status("未提供换集信息，按条数停止时请手动补计");
        else status("已连接，按换集估算条数，跳过也可能计入");
    }

    private static String field(MediaMetadata metadata, String key) {
        CharSequence text = metadata == null ? null : metadata.getText(key);
        return text == null ? "" : text.toString().trim();
    }

    private static boolean canPause(PlaybackState state) {
        return state != null && (state.getActions() &
                (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)) != 0;
    }

    private void status(String text) {
        if (closed || lastStatus.equals(text)) return;
        lastStatus = text;
        listener.status(text);
    }

    public void manualComplete() {
        if (started && !closed && counter.manual()) listener.completed();
    }

    public boolean hasSession() { return !closed && current != null; }
    public void resume() { command(true); }
    public void pause() { command(false); }

    private void command(boolean play) {
        if (!started || closed) return;
        sync();
        if (current == null) return;
        try {
            PlaybackState state = current.getPlaybackState();
            if (play) {
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) return;
                current.getTransportControls().play();
                status("已请求播放，请在目标应用确认");
            } else {
                current.getTransportControls().pause();
                status("已请求暂停，请在目标应用确认");
            }
        } catch (RuntimeException ignored) { status("目标应用未接受操作，请手动控制"); }
    }

    public String closeStatus() { return finalStatus; }

    public void close(boolean pause) {
        if (closed) return;
        closed = true;
        if (pause) {
            finalStatus = "未找到可控的播放会话，请手动确认已停止";
            try {
                MediaController target = selected();
                if (target != null) {
                    PlaybackState state = target.getPlaybackState();
                    if (state != null && (state.getState() == PlaybackState.STATE_PAUSED
                            || state.getState() == PlaybackState.STATE_STOPPED)) {
                        finalStatus = "目标应用已暂停或停止";
                    } else {
                        target.getTransportControls().pause();
                        finalStatus = canPause(state) ? "已请求目标应用暂停，请核对"
                                : "已请求暂停，目标应用可能不支持，请手动核对";
                    }
                }
            } catch (RuntimeException ignored) { finalStatus = "无法控制目标应用，请手动暂停"; }
        }
        release();
        handler.removeCallbacksAndMessages(null);
        if (pause) listener.status(finalStatus);
    }

    private void detach() {
        handler.removeCallbacks(readState);
        readPending = false;
        if (current != null && callback != null) {
            try { current.unregisterCallback(callback); } catch (RuntimeException ignored) {}
        }
        callback = null;
        current = null;
    }

    private void release() {
        detach();
        if (registered) {
            try { sessions.removeOnActiveSessionsChangedListener(changes); } catch (RuntimeException ignored) {}
            registered = false;
        }
    }
}
