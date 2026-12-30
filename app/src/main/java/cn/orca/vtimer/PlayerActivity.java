package cn.orca.vtimer;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Foreground video surface only. Leaving this screen never starts or cancels a job. */
public final class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final int INK = 0xff0b1519, MINT = 0xff7fe1bb, MUTED = 0xffb3c5c6;
    private static final int FILL = -1, WRAP = -2, WHITE = Color.WHITE;
    private FrameLayout root, safe;
    private SurfaceView video;
    private Surface attached;
    private LinearLayout top, panel, notice;
    private ScrollView waiting;
    private TextView title, summary, elapsed, total, message, clock, when, rules, waitTitle;
    private Glyph play;
    private SeekBar seek;
    private ProgressBar spinner;
    private AccessibilityManager access;
    private boolean visible, dragging, wasActive, waitMode, ended;
    private long hideAt, scheduled, startingAt;
    private int padLeft, padRight, padTop, padBottom;
    private final Runnable updater = this::tick;
    private final Runnable leave = this::finish;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams attrs = w.getAttributes();
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(attrs);
        }
        access = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new SurfaceView(this);
        video.getHolder().addCallback(this);
        root.addView(video, frame(FILL, FILL, Gravity.CENTER));
        safe = new FrameLayout(this);
        root.addView(safe, frame(FILL, FILL, Gravity.CENTER));
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getStableInsetLeft(); t = insets.getStableInsetTop();
                r = insets.getStableInsetRight(); b = insets.getStableInsetBottom();
                if (Build.VERSION.SDK_INT >= 28) {
                    DisplayCutout cut = insets.getDisplayCutout();
                    if (cut != null) {
                        l = Math.max(l, cut.getSafeInsetLeft()); r = Math.max(r, cut.getSafeInsetRight());
                        t = Math.max(t, cut.getSafeInsetTop()); b = Math.max(b, cut.getSafeInsetBottom());
                    }
                }
            }
            padLeft = l; padTop = t; padRight = r; padBottom = b;
            safe.setPadding(l, t, r, b);
            return insets;
        });
        buildNotice();
        buildWaiting();
        buildControls();
        root.setOnClickListener(v -> {
            if (!wasActive || ended || dragging) return;
            if (panel.getVisibility() == View.VISIBLE && PlaybackService.playing()) hideControls();
            else showControls();
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitVideo());
        setContentView(root);
        resetIntent();
    }

    private void buildControls() {
        top = row();
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[] {0xe4070e11, 0x00070e11}));
        top.setPadding(dp(8), dp(4), dp(8), dp(18));
        top.addView(icon(Glyph.BACK, "返回，继续后台播放", v -> finish()), cell(48, 48));
        LinearLayout text = column();
        text.setPadding(dp(7), 0, dp(7), 0);
        title = label("", 16, WHITE, true);
        summary = label("", 13, MINT, false);
        for (TextView view : new TextView[] {title, summary}) {
            view.setSingleLine(true);
            view.setEllipsize(TextUtils.TruncateAt.END);
            text.addView(view, new LinearLayout.LayoutParams(FILL, WRAP));
        }
        top.addView(text, new LinearLayout.LayoutParams(0, WRAP, 1f));
        top.addView(icon(Glyph.ROTATE, "切换横竖屏", v -> {
            boolean landscape = getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
            setRequestedOrientation(landscape ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT :
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            showControls();
        }), cell(48, 48));
        safe.addView(top, frame(FILL, WRAP, Gravity.TOP));

        panel = column();
        panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            new int[] {0xfa070d10, 0xc0070d10, 0x00070d10}));
        panel.setPadding(dp(14), dp(10), dp(14), dp(9));
        LinearLayout timeline = row();
        elapsed = timeLabel();
        total = timeLabel();
        timeline.addView(elapsed);
        seek = new SeekBar(this);
        seek.setThumbTintList(ColorStateList.valueOf(MINT));
        seek.setProgressTintList(ColorStateList.valueOf(MINT));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x66ffffff));
        seek.setContentDescription("播放进度");
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            public void onProgressChanged(SeekBar bar, int value, boolean user) {
                if (!user) return;
                elapsed.setText(duration(value / 1000));
                if (!dragging) PlaybackService.seek(value);
            }
            public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                PlaybackService.seek(bar.getProgress());
                showControls();
            }
        });
        timeline.addView(seek, new LinearLayout.LayoutParams(0, dp(48), 1f));
        timeline.addView(total);
        panel.addView(timeline, new LinearLayout.LayoutParams(FILL, WRAP));
        LinearLayout actions = row();
        actions.addView(button("结束播放", v -> {
            PlaybackService.stopPlayback();
            finish();
        }), new LinearLayout.LayoutParams(0, dp(48), 1f));
        play = icon(Glyph.PLAY, "播放", v -> {
            PlaybackService.toggle();
            showControls();
            refreshSoon();
        });
        play.setBackground(pill(MINT));
        LinearLayout.LayoutParams center = cell(56, 56);
        center.setMargins(dp(15), 0, dp(15), 0);
        actions.addView(play, center);
        actions.addView(button("下一条", v -> {
            PlaybackService.next();
            showControls();
            refreshSoon();
        }), new LinearLayout.LayoutParams(0, dp(48), 1f));
        panel.addView(actions, new LinearLayout.LayoutParams(FILL, WRAP));
        safe.addView(panel, frame(FILL, WRAP, Gravity.BOTTOM));
        hideControls();
    }

    private void buildNotice() {
        notice = column();
        notice.setGravity(Gravity.CENTER);
        notice.setBackground(round(0xe8203035, 16));
        notice.setPadding(dp(16),dp(12),dp(16),dp(12));
        spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(MINT));
        notice.addView(spinner, cell(26, 26));
        message = label("", 14, WHITE, false);
        message.setGravity(Gravity.CENTER);
        message.setPadding(0, dp(5), 0, 0);
        message.setMaxLines(3);
        notice.addView(message);
        safe.addView(notice, frame(WRAP, WRAP, Gravity.CENTER));
        notice.setVisibility(View.GONE);
    }

    private void buildWaiting() {
        waiting = new ScrollView(this);
        waiting.setFillViewport(true);
        waiting.setBackgroundColor(INK);
        LinearLayout center = column();
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(22), dp(12), dp(22), dp(12));
        when = label("", 16, MINT, true);
        center.addView(when);
        clock = label("", 54, WHITE, false);
        clock.setTypeface(Typeface.MONOSPACE);
        clock.setGravity(Gravity.CENTER);
        clock.setSingleLine(true);
        clock.setAutoSizeTextTypeUniformWithConfiguration(22, 56, 1, TypedValue.COMPLEX_UNIT_SP);
        center.addView(clock, new LinearLayout.LayoutParams(FILL, dp(86)));
        waitTitle = label("", 16, WHITE, true);
        waitTitle.setSingleLine(true);
        waitTitle.setEllipsize(TextUtils.TruncateAt.END);
        center.addView(waitTitle);
        rules = label("", 14, MUTED, false);
        rules.setGravity(Gravity.CENTER);
        rules.setPadding(0, dp(6), 0, dp(21));
        center.addView(rules);
        TextView back = button("返回计划", v -> finish());
        center.addView(back, cell(144,48));
        TextView tip = label("保留此页，到点自动显示视频。返回后仍保留计划。", 12, MUTED, false);
        tip.setPadding(0, dp(12), 0, 0);
        tip.setGravity(Gravity.CENTER);
        center.addView(tip);
        waiting.addView(center, new ScrollView.LayoutParams(FILL, WRAP));
        safe.addView(waiting, frame(FILL, FILL, Gravity.CENTER));
        waiting.setVisibility(View.GONE);
    }

    private void resetIntent() {
        root.removeCallbacks(leave);
        disconnect();
        video.setVisibility(View.VISIBLE);
        wasActive = ended = dragging = false;
        waitMode = getIntent().getBooleanExtra("wait", false);
        startingAt = SystemClock.elapsedRealtime();
        scheduled = 0;
        waiting.setVisibility(View.GONE);
        hideControls();
        refreshSoon();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        resetIntent();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        showControls();
        refreshSoon();
    }

    @Override protected void onStop() {
        visible = false;
        root.removeCallbacks(updater);
        root.removeCallbacks(leave);
        disconnect();
        super.onStop();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                controller.hide(WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private void refreshSoon() {
        root.removeCallbacks(updater);
        if (visible) root.post(updater);
    }

    private void tick() {
        if (!visible || isFinishing()) return;
        if (ended) { finish(); return; }
        long elapsedNow = SystemClock.elapsedRealtime();
        if (PlaybackService.active()) {
            if (PlaybackService.external()) { finish(); return; }
            if (!wasActive) {
                wasActive = true;
                waiting.setVisibility(View.GONE);
                showControls();
            }
            connect();
            fitVideo();
            updatePlayback(elapsedNow);
        } else if (wasActive) {
            String last = PlaybackService.status();
            end(TextUtils.isEmpty(last) ? "本次播放已结束" : last);
        } else {
            hideControls();
            if (waitMode) updateWaiting();
            if (waiting.getVisibility() != View.VISIBLE && !ended) {
                if (elapsedNow - startingAt > 12000) {
                    String reason = PlaybackService.status();
                    end(TextUtils.isEmpty(reason) ? "未能启动播放，请返回检查计划" : reason);
                } else showNotice("正在准备视频…", true);
            }
        }
        if (!ended && !isFinishing()) root.postDelayed(updater, wasActive ? 300 : 500);
    }

    private void updateWaiting() {
        long now = System.currentTimeMillis();
        long next = Schedule.nextLocal(this);
        if (scheduled != 0 && now >= scheduled - 300 && scheduled != next) {
            // A daily alarm can schedule tomorrow before today's service is ready.
            waiting.setVisibility(View.GONE);
            waitMode = false;
            return;
        }
        if (next <= 0) {
            if (scheduled != 0) end("已无待播放计划");
            else waitMode = false; // The first render can race a one-shot alarm.
            return;
        }
        if (scheduled != next) {
            scheduled = next;
            Plan p = Schedule.localPlan(this);
            if (p==null || p.external || p.cast()) { finish(); return; }
            if(p.mixedCounts()){
                java.time.ZoneId zone=java.time.ZoneId.systemDefault();
                p.useSlotCount(next,ClockLogic.day(next,zone),zone);
            }
            when.setText(new SimpleDateFormat("MM月dd日 HH:mm", Locale.CHINA).format(new Date(next)) + " 开播");
            waitTitle.setText(p.items.isEmpty() ? "等待播放" : p.items.get(0).name);
            java.util.ArrayList<String> parts = new java.util.ArrayList<>();
            if (p.endMinute >= 0) parts.add(String.format(Locale.CHINA, "%02d:%02d 结束", p.endMinute / 60, p.endMinute % 60));
            if (p.minutes > 0) parts.add(p.minutes + " 分钟后结束");
            if (p.count > 0) parts.add("播完 " + p.count + p.unit()+"结束");
            if (parts.isEmpty()) parts.add(p.loop ? "循环播放" : "播完列表结束");
            rules.setText(TextUtils.join("  ·  ", parts) + (parts.size() > 1 ? "\n满足任一条件即可结束" : ""));
        }
        long left = next - now;
        if (left <= 0) {
            waiting.setVisibility(View.GONE);
            waitMode = false;
            return;
        }
        startingAt = SystemClock.elapsedRealtime();
        notice.setVisibility(View.GONE);
        waiting.setVisibility(View.VISIBLE);
        clock.setText(duration((left + 999) / 1000));
    }

    private void updatePlayback(long now) {
        boolean playing = PlaybackService.playing();
        int length = Math.max(0, PlaybackService.duration());
        int position = Math.max(0, PlaybackService.position());
        String state = PlaybackService.status();
        if (TextUtils.isEmpty(state)) state = "";
        boolean busy = state.contains("缓冲") || state.contains("加载") || state.contains("准备") || state.contains("连接");
        boolean problem = state.contains("失败") || state.contains("错误") || state.contains("无法");
        if (busy || problem) showNotice(state, busy && !problem);
        else notice.setVisibility(View.GONE);
        if (!playing || problem) {
            if (panel.getVisibility() != View.VISIBLE) showControls();
            hideAt = now + 3800;
        } else if (!dragging && now >= hideAt && !access.isTouchExplorationEnabled()) hideControls();
        if (panel.getVisibility() != View.VISIBLE) return;
        String name = PlaybackService.title();
        String progress = PlaybackService.progressText();
        title.setText(TextUtils.isEmpty(name) ? "视频播放" : name);
        summary.setText(TextUtils.isEmpty(progress) ? state : progress);
        play.setKind(playing ? Glyph.PAUSE : Glyph.PLAY, playing ? "暂停" : "继续播放");
        if (!dragging) {
            seek.setEnabled(length > 0);
            seek.setMax(Math.max(1, length));
            seek.setProgress(position);
            elapsed.setText(duration(position / 1000));
            total.setText(length > 0 ? duration(length / 1000) : "--:--");
        }
    }

    private void showNotice(String status, boolean busy) {
        message.setText(status);
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
        notice.setVisibility(View.VISIBLE);
    }

    private void end(String status) {
        ended = true;
        disconnect();
        video.setVisibility(View.INVISIBLE);
        waiting.setVisibility(View.GONE);
        hideControls();
        showNotice(status, false);
        root.postDelayed(leave, 2600);
    }

    private void showControls() {
        hideAt = SystemClock.elapsedRealtime() + 3800;
        top.setVisibility(View.VISIBLE);
        panel.setVisibility(View.VISIBLE);
    }

    private void hideControls() {
        top.setVisibility(View.GONE);
        panel.setVisibility(View.GONE);
    }

    private void fitVideo() {
        if (!wasActive || ended || !visible || !PlaybackService.active()) return;
        int width = PlaybackService.width(), height = PlaybackService.height();
        int availableW = root.getWidth(), availableH = root.getHeight();
        if (width <= 0 || height <= 0 || availableW <= 0 || availableH <= 0) return;
        // Most films already have letterboxing. Only reserve insets where the picture touches a screen edge.
        int side = availableW > availableH ? Math.max(padLeft, padRight) : 0;
        int vertical = availableW <= availableH ? Math.max(padTop, padBottom) : 0;
        double factor = Math.min((double) (availableW - 2 * side) / width, (double) (availableH - 2 * vertical) / height);
        int w = Math.max(1, (int) Math.round(width * factor));
        int h = Math.max(1, (int) Math.round(height * factor));
        if (video.getLayoutParams().width != w || video.getLayoutParams().height != h)
            video.setLayoutParams(frame(w, h, Gravity.CENTER));
    }

    private void connect() {
        if (!visible || !wasActive || ended || !PlaybackService.active() || PlaybackService.external()) return;
        Surface candidate = video.getHolder().getSurface();
        if (candidate == null || !candidate.isValid() || attached == candidate) return;
        disconnect();
        PlaybackService.attach(candidate);
        attached = candidate;
    }

    private void disconnect() {
        if (attached != null) PlaybackService.detach(attached);
        attached = null;
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { connect(); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) { connect(); }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { disconnect(); }

    private static String duration(long seconds) {
        if (seconds >= 3600) return String.format(Locale.US, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private FrameLayout.LayoutParams frame(int width, int height, int gravity) {
        return new FrameLayout.LayoutParams(width, height, gravity);
    }
    private LinearLayout.LayoutParams cell(int w, int h) { return new LinearLayout.LayoutParams(dp(w),dp(h)); }
    private LinearLayout column() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }
    private LinearLayout row() {
        LinearLayout v = new LinearLayout(this);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }
    private GradientDrawable round(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }
    private RippleDrawable pill(int color) {
        return new RippleDrawable(ColorStateList.valueOf(0x335f8d80), round(color, 28), null);
    }
    private TextView label(String s, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(size);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }
    private TextView timeLabel() {
        TextView v = label("00:00", 12, WHITE, false);
        v.setTypeface(Typeface.MONOSPACE);
        return v;
    }
    private TextView button(String s, View.OnClickListener action) {
        TextView v = label(s, 14, WHITE, true);
        v.setGravity(Gravity.CENTER);
        v.setBackground(pill(0xe4243339));
        v.setOnClickListener(action);
        v.setFocusable(true);
        return v;
    }
    private Glyph icon(int kind, String desc, View.OnClickListener action) {
        Glyph v = new Glyph(this);
        v.setKind(kind, desc);
        v.setOnClickListener(action);
        v.setFocusable(true);
        v.setBackground(pill(0x99243339));
        return v;
    }
    private static final class Glyph extends View {
        static final int PLAY = 1, PAUSE = 2, BACK = 3, ROTATE = 4;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int kind;
        Glyph(Context context) { super(context); }
        void setKind(int k, String title) {
            if (k == kind) return;
            kind = k;
            setContentDescription(title);
            invalidate();
        }
        @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }
        @Override protected void onDraw(Canvas canvas) {
            float unit = getResources().getDisplayMetrics().density;
            canvas.translate(getWidth()/2f, getHeight()/2f);
            canvas.scale(unit, unit);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(kind <= PAUSE ? INK : WHITE);
            path.reset();
            if (kind == PAUSE) {
                paint.setStrokeWidth(4f);
                canvas.drawLine(-4,-7,-4,7,paint);
                canvas.drawLine(4,-7,4,7,paint);
            } else if (kind == PLAY) {
                paint.setStyle(Paint.Style.FILL_AND_STROKE);
                path.moveTo(-5,-8); path.lineTo(8,0); path.lineTo(-5,8); path.close();
            } else if (kind == BACK) {
                path.moveTo(3,-8); path.lineTo(-5,0); path.lineTo(3,8);
            } else {
                canvas.drawRoundRect(-8,-5,8,5,1.3f,1.3f,paint);
                path.moveTo(-9,-9); path.lineTo(1,-9); path.lineTo(-2,-12);
                path.moveTo(9,9); path.lineTo(-1,9); path.lineTo(2,12);
            }
            canvas.drawPath(path, paint);
        }
    }
}
