package cn.orca.vtimer;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.time.LocalTime;

/** Editing a photo plan never modifies the active plan until saved. */
public final class PhotoActivity extends Panel {
    private static final int IMAGE = 31, NOTIFY = 32;
    private final Handler main = new Handler(Looper.getMainLooper());
    private PhotoPicker picker;
    private PhotoPlan saved;
    private boolean resumeAction, askedNotify, direct;
    private String tvId, tvName, location, name;
    private int start, end, days;
    private Uri replacement;
    private Thread loading;
    private Save saving;
    private AlertDialog progress;
    private LinearLayout header, body, footer;
    private ScrollView scroll;
    private ImageView preview;
    private TextView filename, television, startButton, endButton, warning;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        picker = new PhotoPicker(this, (id, title, url) -> {
            for (PhotoPlan other : PhotoSchedule.list(this)) {
                if (id.equalsIgnoreCase(other.tvId) && (saved == null || !saved.id.equals(other.id))) {
                    notifyUser("这台电视已有图片计划，请返回修改原计划或选择另一台电视");
                    return;
                }
            }
            tvId = id;
            tvName = title;
            location = url;
            television.setText(title);
        });
        saving = (Save) getLastNonConfigurationInstance();
        String planId = getIntent().getStringExtra("photoId");
        saved = PhotoSchedule.get(this, planId);
        if (planId != null && saved == null) { finish(); return; }
        tvId = saved == null ? "" : saved.tvId;
        tvName = saved == null ? "" : saved.tvName;
        location = saved == null ? "" : saved.tvLocation;
        start = saved == null ? 480 : saved.start;
        end = saved == null ? 1140 : saved.end;
        days = saved == null ? PhotoPlan.EVERY_DAY : saved.days;
        direct = saved != null && saved.direct;
        name = saved == null ? "" : saved.name;
        if (state != null) {
            askedNotify = state.getBoolean("notify");
            resumeAction = state.getBoolean("resume");
            if (TextUtils.equals(state.getString("revision"), saved == null ? null : saved.revision)) {
                tvId = state.getString("id", "");
                tvName = state.getString("tv", "");
                location = state.getString("location", "");
                name = state.getString("name", "");
                start = state.getInt("start");
                end = state.getInt("end");
                days = state.getInt("days", days);
                direct = state.getBoolean("direct", direct);
                replacement = state.getParcelable("uri");
            }
        }
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(BG);
        if (Build.VERSION.SDK_INT >= 29) frame.setForceDarkAllowed(false);
        if (Build.VERSION.SDK_INT >= 35) frame.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        LinearLayout page = box(false);
        int width = Math.min(getResources().getDisplayMetrics().widthPixels, d(600));
        frame.addView(page, new FrameLayout.LayoutParams(width, MATCH, Gravity.CENTER_HORIZONTAL));
        header = box(true);
        header.setPadding(d(8), d(4), d(8), d(4));
        page.addView(header, lp(MATCH, WRAP));
        scroll = new ScrollView(this);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        body = box(false);
        body.setPadding(d(15), 0, d(15), d(16));
        scroll.addView(body, new ScrollView.LayoutParams(MATCH, WRAP));
        page.addView(scroll, new LinearLayout.LayoutParams(MATCH, 0, 1));
        line(page);
        footer = box(true);
        footer.setBackgroundColor(PAPER);
        footer.setPadding(d(15), d(10), d(15), d(12));
        page.addView(footer, lp(MATCH, WRAP));
        setContentView(frame);
        render();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (saved != null) state.putString("revision", saved.revision);
        state.putBoolean("notify", askedNotify);
        state.putBoolean("resume", resumeAction);
        state.putString("id", tvId);
        state.putString("tv", tvName);
        state.putString("location", location);
        state.putString("name", name);
        state.putInt("start", start);
        state.putInt("end", end);
        state.putInt("days", days);
        state.putBoolean("direct", direct);
        state.putParcelable("uri", replacement);
    }

    private void render() {
        cancelPreview();
        header.removeAllViews();
        body.removeAllViews();
        footer.removeAllViews();
        scroll.scrollTo(0, 0);
        header.addView(button("‹ 返回", GREEN, 0, 15, this::onBackPressed), lp(d(80), WRAP));
        TextView title = text(saved == null ? "新建图片计划" : "修改图片计划", 19, INK, true);
        title.setGravity(Gravity.CENTER);
        header.addView(title, flex());
        if (saved == null) header.addView(new View(this), lp(d(80), 0));
        else header.addView(button("删除", RED, 0, 15, this::delete), lp(d(80), WRAP));

        LinearLayout photo = card(body, "");
        boolean empty = replacement == null && saved == null;
        preview = new ImageView(this);
        filename = text(name, 15, INK, true);
        filename.setMaxLines(2);
        filename.setEllipsize(TextUtils.TruncateAt.END);
        if (!empty) {
            LinearLayout sample = box(true);
            preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
            preview.setBackground(color(0xff000000, 10));
            preview.setClipToOutline(true);
            preview.setContentDescription("从相册更换图片");
            preview.setOnClickListener(v -> choose());
            sample.addView(preview, lp(d(100), d(60)));
            gap(sample, 12);
            sample.addView(filename, flex());
            add(photo, sample, 0);
        }
        LinearLayout sources = box(true);
        sources.addView(button(empty ? "＋  从相册选择" : "更换图片", GREEN, SOFT, 15, this::choose), flex());
        gap(sources, 8);
        sources.addView(button("从文件选择", INK, BG, 15, this::chooseFile), flex());
        add(photo, sources, empty ? 0 : 8);

        gap(photo, 12);
        line(photo);
        LinearLayout row = box(true);
        row.addView(new Symbol(1), lp(d(43), d(43)));
        gap(row, 12);
        LinearLayout label = box(false);
        label.addView(text("投放电视", 14, SUB, false));
        television = text(tvId.isEmpty() ? "选择电视" : tvName, 16, GREEN, true);
        television.setMaxLines(2);
        television.setEllipsize(TextUtils.TruncateAt.END);
        add(label, television, 4);
        row.addView(label, flex());
        row.addView(text("  ›", 23, GREEN, false));
        clickable(row, 0, 10, picker::show);
        row.setMinimumHeight(d(48));
        add(photo, row, 10);

        LinearLayout times = card(body, "投放时段");
        LinearLayout pair = box(true);
        startButton = time(pair, true);
        TextView to = text("至", 15, SUB, false);
        to.setGravity(Gravity.CENTER);
        pair.addView(to, lp(d(34), WRAP));
        endButton = time(pair, false);
        add(times, pair, 6);
        warning = text("", 14, RED, false);
        add(times, warning, 8);
        updateTimes();
        add(times, text("重复日期", 16, INK, true), 15);
        LinearLayout repeat = box(false);
        add(times, repeat, 0);
        showDays(repeat);

        LinearLayout options = card(body, "");
        Switch directSwitch = new Switch(this);
        directSwitch.setText("图片直投");
        directSwitch.setTextSize(15);
        directSwitch.setTextColor(INK);
        directSwitch.setMinHeight(d(48));
        directSwitch.setChecked(direct);
        directSwitch.setOnCheckedChangeListener((button, checked) -> direct = checked);
        add(options, directSwitch, 0);
        add(options, text("尝试隐藏进度条，不兼容时自动切回。", 14, SUB, false), 0);

        String action = saved != null && saved.enabled ? "更新计划" : "保存并启用";
        footer.addView(button(action, PAPER, GREEN, 17, this::submit), flex());
        if (!empty && saving == null) loadPreview(replacement == null ? Uri.fromFile(saved.image) : replacement);
    }

    private void showDays(LinearLayout repeat) {
        repeat.removeAllViews();
        int selected = days == PhotoPlan.EVERY_DAY ? 0 : days == 31 ? 1 : days == 96 ? 2 : -1;
        tabs(repeat, new String[]{"每天", "工作日", "周末"}, selected, n -> {
            days = n == 0 ? PhotoPlan.EVERY_DAY : n == 1 ? 31 : 96;
            showDays(repeat);
        });
        LinearLayout week = box(true);
        for (int i = 0; i < 7; i++) {
            int bit = 1 << i;
            boolean on = (days & bit) != 0;
            String name = "一二三四五六日".substring(i, i + 1);
            TextView day = button(name, on ? PAPER : GREEN, on ? GREEN : BG, 15, () -> {
                if (days == bit) { notifyUser("请至少选择一天"); return; }
                days ^= bit;
                showDays(repeat);
            });
            day.setPadding(0, 0, 0, 0);
            day.setSelected(on);
            day.setContentDescription("周" + name + (on ? " 已选" : " 未选"));
            if (i > 0) gap(week, 3);
            week.addView(day, flex());
        }
        add(repeat, week, 4);
    }

    private TextView time(LinearLayout parent, boolean first) {
        TextView field = text("", 22, GREEN, true);
        field.setGravity(Gravity.CENTER);
        field.setMinHeight(d(54));
        clickable(field, SOFT, 12, () -> {
            int now = LocalTime.now().toSecondOfDay() / 60;
            new TimeEntry(this, first, first ? now : start, value -> {
                if (first) start = value;
                else end = value;
                updateTimes();
            }).withSchedule().show(first ? start : end < 0 ? 1140 : end);
        });
        parent.addView(field, flex());
        return field;
    }

    private void updateTimes() {
        startButton.setText(clock(start));
        endButton.setText(end < 0 ? "请选择" : clock(end));
        startButton.setContentDescription("开始时间 " + startButton.getText());
        endButton.setContentDescription("结束时间 " + endButton.getText());
        warning.setVisibility(start >= end ? View.VISIBLE : View.GONE);
        warning.setText(end < 0 ? "请设置结束时间" : start >= end ? "结束时间须晚于同一天的开始时间" : "");
    }

    private void choose() {
        for (Intent option : galleryOptions(Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.BRAND)) {
            try {
                startActivityForResult(option, IMAGE);
                return;
            } catch (ActivityNotFoundException | SecurityException unavailable) {
                // A vendor gallery can be disabled or unavailable on this phone.
            }
        }
        chooseFile();
    }

    static Intent[] galleryOptions(int sdk, String manufacturer, String brand) {
        Intent gallery = new Intent(Intent.ACTION_PICK)
            .setDataAndType(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
        if (sdk >= 33) {
            return new Intent[]{new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), gallery};
        }
        if ("Xiaomi".equalsIgnoreCase(manufacturer) || "Redmi".equalsIgnoreCase(brand) ||
                "Xiaomi".equalsIgnoreCase(brand)) {
            return new Intent[]{new Intent(gallery).setPackage("com.miui.gallery"), gallery};
        }
        return new Intent[]{gallery};
    }

    private void chooseFile() {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(picker, IMAGE); }
        catch (RuntimeException unavailable) { notifyUser("无法打开文件选择器，请检查系统文件管理应用"); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMAGE || result != RESULT_OK) return;
        Uri photo = data == null ? null : data.getData();
        if (photo == null && data != null && data.getClipData() != null && data.getClipData().getItemCount() == 1) {
            photo = data.getClipData().getItemAt(0).getUri();
        }
        if (photo == null || !"content".equals(photo.getScheme())) {
            notifyUser("未获取到图片，请点「从文件选择」重试");
            return;
        }
        replacement = photo;
        name = "";
        render();
    }

    private void cancelPreview() {
        if (loading != null) loading.interrupt();
        loading = null;
    }

    private void loadPreview(Uri source) {
        Context app = getApplicationContext();
        int width = Math.min(960, getResources().getDisplayMetrics().widthPixels);
        filename.setText(name.isEmpty() ? "正在读取图片…" : name);
        Thread worker = new Thread(() -> {
            Thread current = Thread.currentThread();
            try {
                Bitmap photo = PhotoMovie.preview(app, source, width);
                String label = "content".equals(source.getScheme()) ? PhotoPicker.displayName(app, source) : null;
                main.post(() -> {
                    if (loading != current) { photo.recycle(); return; }
                    loading = null;
                    if (label != null) name = label;
                    filename.setText(name);
                    preview.setImageBitmap(photo);
                });
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                main.post(() -> {
                    if (loading != current) return;
                    loading = null;
                    if (replacement != null) {
                        replacement = null;
                        name = saved == null ? "" : saved.name;
                        render();
                        notifyUser("图片无法读取，请点「从文件选择」重选 JPG 或 PNG 图片");
                    } else filename.setText("预览不可用，请修改计划并更换图片");
                });
            }
        }, "Photo-preview");
        loading = worker;
        worker.start();
    }

    private void submit() {
        if (saving != null || isFinishing()) return;
        if (saved == null && replacement == null) { choose(); return; }
        if (loading != null) { notifyUser("正在读取图片，请稍候"); return; }
        if (tvId.isEmpty()) { picker.show(); return; }
        if (start >= end) { notifyUser(warning.getText().toString()); return; }
        if (!Schedule.exact(this)) {
            new AlertDialog.Builder(this).setTitle("允许定时投放")
                .setMessage("请允许「闹钟和提醒」，返回后继续保存。")
                .setPositiveButton("去设置", (di,n) -> {
                    try { resumeAction = true; startActivity(Schedule.exactSettings(this)); }
                    catch (RuntimeException e) { resumeAction = false; notifyUser("请在系统设置中允许闹钟和提醒"); }
                }).setNegativeButton("取消", null).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 && !askedNotify &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            askedNotify = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
            return;
        }
        Context app = getApplicationContext();
        PhotoPlan previous = saved;
        Uri source = replacement;
        String title = name, id = tvId, tv = tvName, url = location;
        int from = start, to = end, repeatDays = days;
        boolean useDirect = direct;
        begin("正在准备图片并保存计划…", () -> PhotoSchedule.save(app, previous, source, title, id, tv, url, from, to, useDirect, repeatDays));
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == NOTIFY) { askedNotify = true; submit(); }
    }

    private void delete() {
        Context app = getApplicationContext();
        String id = saved.id;
        new AlertDialog.Builder(this).setTitle("删除图片计划？")
            .setMessage("将停止「" + saved.tvName + "」的图片投放并移除计划。手机原图和视频预约均会保留。")
            .setNegativeButton("取消", null).setPositiveButton("删除", (d,n) ->
                begin("正在删除图片计划", () -> PhotoSchedule.delete(app, id))).show();
    }

    private void notifyUser(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private interface Action { void run() throws IOException; }

    /** Retain an in-flight write across configuration changes without holding the old screen. */
    private static final class Save {
        final String label;
        PhotoActivity owner;
        boolean done;
        String error;
        Save(String label) { this.label = label; }
        void run(Action action) {
            try { action.run(); }
            catch (IOException | RuntimeException e) {
                error = e instanceof IOException && !TextUtils.isEmpty(e.getMessage()) ?
                    e.getMessage() : "操作未完成，请检查图片和闹钟权限后重试。";
            }
            new Handler(Looper.getMainLooper()).post(() -> {
                done = true;
                if (owner != null) owner.updateSave();
            });
        }
    }

    private void begin(String label, Action action) {
        if (saving != null) return;
        Save task = new Save(label);
        saving = task;
        updateSave();
        new Thread(() -> task.run(action), "Photo-save").start();
    }

    private void updateSave() {
        if (saving == null || isFinishing() || isDestroyed()) return;
        saving.owner = this;
        if (!saving.done) {
            if (progress == null) progress = new AlertDialog.Builder(this).setMessage(saving.label)
                .setCancelable(false).show();
            return;
        }
        if (progress != null) progress.dismiss();
        progress = null;
        String failure = saving.error;
        saving = null;
        if (failure == null) { setResult(RESULT_OK); finish(); return; }
        render();
        new AlertDialog.Builder(this).setTitle("未完成操作")
            .setMessage(failure).setPositiveButton("知道了", null).show();
    }

    @Override public Object onRetainNonConfigurationInstance() { return saving; }

    @Override protected void onResume() {
        super.onResume();
        updateSave();
        if (resumeAction) { resumeAction = false; if (Schedule.exact(this)) submit(); }
    }

    @Override protected void onPause() {
        if (saving != null) saving.owner = null;
        super.onPause();
    }

    @Override protected void onDestroy() {
        picker.cancel();
        cancelPreview();
        if (progress != null) progress.dismiss();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (saving != null) return;
        finish();
    }
}
