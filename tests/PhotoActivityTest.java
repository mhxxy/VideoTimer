package cn.orca.vtimer;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowApplication;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE, qualifiers="zh-rCN-w320dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class PhotoActivityTest {
    private Context app;
    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        ShadowAlarmManager.setCanScheduleExactAlarms(true);
        Plan.store(app).edit().clear().commit();
        app.getSharedPreferences("daily-picture", 0).edit().clear().commit();
    }

    @After public void tearDown() {
        Schedule.cancel(app);
        Plan.store(app).edit().clear().commit();
        app.getSharedPreferences("daily-picture", 0).edit().clear().commit();
    }

    private static View find(View v, String label) {
        if (v instanceof TextView && label.contentEquals(((TextView)v).getText())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)v;
            for (int i = 0; i < group.getChildCount(); i++) {
                View result = find(group.getChildAt(i), label);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static void tap(View root, String label) {
        View v = find(root, label);
        assertNotNull(label, v);
        while (!v.isClickable() && v.getParent() instanceof View) v = (View)v.getParent();
        assertTrue(v.performClick());
        idle();
    }

    private static void idle() { shadowOf(Looper.getMainLooper()).idle(); }

    private static void assertDays(View root, int expected) {
        assertEquals(expected == 127, find(root, "每天").isSelected());
        assertEquals(expected == 31, find(root, "工作日").isSelected());
        assertEquals(expected == 96, find(root, "周末").isSelected());
        for (int i = 0; i < 7; i++) {
            String day = "一二三四五六日".substring(i, i + 1);
            assertEquals(day, (expected & (1 << i)) != 0, find(root, day).isSelected());
        }
    }

    private static void change(View root, String oldTime, String newTime) {
        tap(root, oldTime);
        AlertDialog time = ShadowAlertDialog.getLatestAlertDialog();
        tap(time.getWindow().getDecorView(), newTime);
        time.getButton(DialogInterface.BUTTON_POSITIVE).performClick();
        idle();
    }

    @Test public void dashboardIsReachableAndOpensAnIndependentEditor() {
        try (ActivityController<MainActivity> screen = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            tap(root, "图片投放");
            assertEquals(PhotoListActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            assertNotNull(find(root,"视频投放"));
            assertNotNull(find(root,"已预约的计划"));
            tap(root,"图片投放");
            assertEquals(PhotoListActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
        }
        try (ActivityController<PhotoListActivity> screen = Robolectric.buildActivity(PhotoListActivity.class).setup()) {
            PhotoListActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            tap(root,"展示日志");
            assertEquals(PhotoHistoryActivity.class.getName(), shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            tap(root,"＋ 新建图片计划");
            Intent open = shadowOf(a).getNextStartedActivity();
            assertEquals(PhotoActivity.class.getName(),open.getComponent().getClassName());
            assertFalse(open.hasExtra("photoId"));
        }
    }

    @Test public void imagePickerRequestsOnePictureAndWrongTimeIsVisible() {
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            PhotoActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            tap(root, "＋  从相册选择");
            Intent photos = shadowOf(a).getNextStartedActivityForResult().intent;
            assertEquals(MediaStore.ACTION_PICK_IMAGES, photos.getAction());
            assertEquals("image/*", photos.getType());
            assertFalse(photos.hasExtra(MediaStore.EXTRA_PICK_IMAGES_MAX));
            tap(root, "从文件选择");
            Intent picker = shadowOf(a).getNextStartedActivityForResult().intent;
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.getAction());
            assertEquals("image/*", picker.getType());
            assertTrue(picker.hasCategory(Intent.CATEGORY_OPENABLE));
            change(root, "08:00", "12:30");
            change(root, "19:00", "12:00");
            assertNotNull(find(root, "结束时间须晚于同一天的开始时间"));
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    @Test public void redmiUsesMiuiGalleryThenAnyGalleryOnOlderAndroid() {
        for (int sdk : new int[]{27, 28}) {
            Intent[] options = PhotoActivity.galleryOptions(sdk, "Xiaomi", "Redmi");
            assertEquals(2, options.length);
            assertEquals("com.miui.gallery", options[0].getPackage());
            assertNull(options[1].getPackage());
            for (Intent i : options) {
                assertEquals(Intent.ACTION_PICK, i.getAction());
                assertEquals(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, i.getData());
                assertEquals("image/*", i.getType());
                assertFalse(i.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
            }
        }
        Intent[] generic = PhotoActivity.galleryOptions(28, "other", "other");
        assertEquals(1, generic.length);
        assertNull(generic[0].getPackage());
        assertEquals(Intent.ACTION_PICK, generic[0].getAction());
    }

    @Test public void unavailableGalleryFallsBackToOpenDocument() {
        Intent files = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
        ResolveInfo resolve = new ResolveInfo();
        resolve.activityInfo = new ActivityInfo();
        resolve.activityInfo.name = "Documents";
        resolve.activityInfo.packageName = "example.files";
        shadowOf(app.getPackageManager()).addResolveInfoForIntent(files, resolve);
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            PhotoActivity a = screen.get();
            ShadowApplication.getInstance().checkActivities(true);
            tap(a.findViewById(android.R.id.content), "＋  从相册选择");
            Intent opened = shadowOf(a).getNextStartedActivityForResult().intent;
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, opened.getAction());
            assertEquals("image/*", opened.getType());
        } finally {
            ShadowApplication.getInstance().checkActivities(false);
        }
    }

    @Test public void selectedPicturePreviewsAndCancellingReplacementKeepsTheDraft() throws Exception {
        Uri image = Uri.parse("content://local.gallery/images/1");
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(60, 40, BufferedImage.TYPE_INT_RGB), "png", png);
        shadowOf(app.getContentResolver()).registerInputStreamSupplier(image,
            () -> new ByteArrayInputStream(png.toByteArray()));
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            PhotoActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            tap(root, "＋  从相册选择");
            int request = shadowOf(a).getNextStartedActivityForResult().requestCode;
            Intent result = new Intent();
            result.setClipData(ClipData.newRawUri("照片", image));
            a.onActivityResult(request, PhotoActivity.RESULT_OK, result);
            await(() -> find(root, "所选图片") != null);
            View preview = org.robolectric.util.ReflectionHelpers.getField(a, "preview");
            assertTrue(preview.performClick());
            assertEquals(MediaStore.ACTION_PICK_IMAGES, shadowOf(a).getNextStartedActivityForResult().intent.getAction());
            a.onActivityResult(request, PhotoActivity.RESULT_CANCELED, null);
            assertNotNull(find(root, "所选图片"));
            assertNotNull(find(root, "更换图片"));
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    @Test public void tvChooserOmitsVideoShortcutsAndKeepsTheVideoAlarmAndDraftAcrossRotation() {
        Plan video = new Plan();
        video.tv = true;
        video.tvName = "TCL 电视";
        video.tvId = "uuid:meeting-room";
        video.tvLocation = "http://192.168.5.7/description.xml";
        video.items.add(new Plan.Item("content://demo/1", "Orca.mp4"));
        video.startMinute = 522;
        video.daily = true;
        long alarm = Schedule.arm(app, video);
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            change(root, "08:00", "12:00");
            tap(root, "选择电视");
            ListView list = ShadowAlertDialog.getLatestAlertDialog().getListView();
            assertEquals(2, list.getCount());
            assertEquals("搜索同一 Wi-Fi 下的电视", list.getItemAtPosition(0));
            assertEquals("手动输入电视 IP", list.getItemAtPosition(1));
            list.performItemClick(null, 1, 1);
            idle();
            AlertDialog manual = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(find(manual.getWindow().getDecorView(), "检测连接"));
            manual.dismiss();
            screen.recreate();
            root = screen.get().findViewById(android.R.id.content);
            assertNotNull(find(root, "选择电视"));
            assertNotNull(find(root, "12:00"));
            assertNotNull(find(root, "19:00"));
            assertEquals(alarm, Schedule.next(app, video.id));
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    private static void await(java.util.function.BooleanSupplier done) throws Exception {
        for (int i=0; i<300; i++) {
            idle();
            if (done.getAsBoolean()) return;
            Thread.sleep(10);
        }
        fail("Timed out waiting for editor");
    }

    @Test public void dayPresetsAllowCustomDaysButNeverAnEmptyWeekAndRestoreTheDraft() {
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertDays(root, 127);
            tap(root, "工作日");
            assertDays(root, 31);
            tap(root, "周末");
            assertDays(root, 96);
            tap(root, "每天");
            assertDays(root, 127);
            tap(root, "周末");
            tap(root, "六");
            tap(root, "日");
            assertDays(root, 64);
            tap(root, "一");
            tap(root, "三");
            assertDays(root, 69);
            screen.recreate();
            root = screen.get().findViewById(android.R.id.content);
            assertDays(root, 69);
            assertNotNull(find(root, "08:00"));
            assertNotNull(find(root, "19:00"));
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    @Test public void editedWeekIsSavedOnlyOnUpdateAndShownInEditorAndList() throws Exception {
        ShadowApplication.getInstance().grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        PhotoPlan original = new PhotoPlan(app, "first", UUID.randomUUID().toString(), "入口.png",
            "uuid:entrance", "入口电视", "", 480, 1140, true, "original", true);
        app.getSharedPreferences("daily-picture", 0).edit().putString(original.id, original.json()).commit();
        original.image.getParentFile().mkdirs();
        ImageIO.write(new BufferedImage(40, 60, BufferedImage.TYPE_INT_RGB), "png", original.image);
        assertTrue(original.movie.createNewFile());
        Intent edit = new Intent(app, PhotoActivity.class).putExtra("photoId", original.id);
        try {
            try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class, edit).setup()) {
                PhotoActivity a = screen.get();
                View root = a.findViewById(android.R.id.content);
                await(() -> org.robolectric.util.ReflectionHelpers.getField(a, "loading") == null);
                assertDays(root, 127);
                tap(root, "工作日");
                tap(root, "二");
                tap(root, "四");
                assertDays(root, 21);
                assertEquals(127, PhotoSchedule.get(app, original.id).days);
                tap(root, "更新计划");
                await(a::isFinishing);
            }
            PhotoPlan changed = PhotoSchedule.get(app, original.id);
            assertEquals(21, changed.days);
            assertEquals(original.mediaId, changed.mediaId);
            assertTrue(changed.direct);
            try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class, edit).setup()) {
                View root = screen.get().findViewById(android.R.id.content);
                assertDays(root, 21);
                tap(root, "周末");
                tap(root, "‹ 返回");
                assertEquals(21, PhotoSchedule.get(app, original.id).days);
            }
            try (ActivityController<PhotoListActivity> screen = Robolectric.buildActivity(PhotoListActivity.class).setup()) {
                View root = screen.get().findViewById(android.R.id.content);
                assertNotNull(find(root, "周一、周三、周五"));
            }
        } finally {
            original.removeMedia();
        }
    }

    @Test public void directPictureDefaultsOffAndKeepsTheDraftAcrossRotation() {
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertFalse(((Switch)find(root, "图片直投")).isChecked());
            change(root, "08:00", "12:00");
            View start = find(root, "12:00");
            find(root, "图片直投").performClick();
            assertTrue(((Switch)find(root,"图片直投")).isChecked());
            assertSame(start, find(root, "12:00"));
            screen.recreate();
            root = screen.get().findViewById(android.R.id.content);
            assertTrue(((Switch)find(root, "图片直投")).isChecked());
            assertNotNull(find(root, "12:00"));
            assertTrue(PhotoSchedule.list(app).isEmpty());
        }
    }

    @Test public void directPictureIsSavedOnlyForTheEditedTvAndCanBeDisabled() throws Exception {
        ShadowApplication.getInstance().grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        PhotoPlan first = new PhotoPlan(app, "first", UUID.randomUUID().toString(), "入口.png",
            "uuid:entrance", "入口电视", "", 480, 1140, true, "original");
        PhotoPlan other = new PhotoPlan(app, "other", UUID.randomUUID().toString(), "大厅.png",
            "uuid:hall", "大厅电视", "", 480, 1140, false, "other-revision");
        app.getSharedPreferences("daily-picture", 0).edit()
            .putString(first.id, first.json()).putString(other.id, other.json()).commit();
        first.image.getParentFile().mkdirs();
        ImageIO.write(new BufferedImage(40, 60, BufferedImage.TYPE_INT_RGB), "png", first.image);
        assertTrue(first.movie.createNewFile());
        try {
            for (boolean enable : new boolean[]{true, false}) {
                Intent edit = new Intent(app, PhotoActivity.class).putExtra("photoId", first.id);
                try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class, edit).setup()) {
                    PhotoActivity a = screen.get();
                    View root = a.findViewById(android.R.id.content);
                    await(() -> org.robolectric.util.ReflectionHelpers.getField(a, "loading") == null);
                    assertEquals(!enable, ((Switch)find(root, "图片直投")).isChecked());
                    find(root, "图片直投").performClick();
                    assertEquals(enable, ((Switch)find(root,"图片直投")).isChecked());
                    assertEquals(!enable, PhotoSchedule.get(app, first.id).direct);
                    tap(root, "更新计划");
                    await(a::isFinishing);
                    assertEquals(enable, PhotoSchedule.get(app, first.id).direct);
                    assertEquals(first.mediaId, PhotoSchedule.get(app, first.id).mediaId);
                    assertFalse(PhotoSchedule.get(app, other.id).direct);
                    assertEquals(other.revision, PhotoSchedule.get(app, other.id).revision);
                }
            }
        } finally {
            first.removeMedia();
        }
    }

    @Test public void saveAndDeleteTargetOnlyTheSelectedPicturePlan() throws Exception {
        ShadowApplication.getInstance().grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        SharedPreferences store = app.getSharedPreferences("daily-picture", 0);
        PhotoPlan first = new PhotoPlan(app, "first", UUID.randomUUID().toString(), "入口.png",
            "uuid:entrance", "入口电视", "", 480, 1140, false, "original");
        PhotoPlan other = new PhotoPlan(app, "other", UUID.randomUUID().toString(), "大厅.png",
            "uuid:hall", "大厅电视", "", 480, 1140, false, "other-revision");
        store.edit().putString(first.id, first.json()).putString(other.id, other.json()).commit();
        first.image.getParentFile().mkdirs();
        ImageIO.write(new BufferedImage(40, 60, BufferedImage.TYPE_INT_RGB), "png", first.image);
        assertTrue(first.movie.createNewFile());
        Intent edit = new Intent(app, PhotoActivity.class).putExtra("photoId", first.id);
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class, edit).setup()) {
            PhotoActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            await(() -> find(root, "入口.png") != null &&
                org.robolectric.util.ReflectionHelpers.getField(a, "loading") == null);
            assertNotNull(find(root, "入口电视"));
            tap(root, "更换图片");
            assertEquals(MediaStore.ACTION_PICK_IMAGES, shadowOf(a).getNextStartedActivityForResult().intent.getAction());
            tap(root, "从文件选择");
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(a).getNextStartedActivityForResult().intent.getAction());
            tap(root, "保存并启用");
            await(a::isFinishing);
            assertTrue(PhotoSchedule.get(app, first.id).enabled);
            assertEquals(2, PhotoSchedule.list(app).size());
        }
        try (ActivityController<PhotoActivity> screen = Robolectric.buildActivity(PhotoActivity.class, edit).setup()) {
            PhotoActivity a = screen.get();
            View root = a.findViewById(android.R.id.content);
            assertNotNull(find(root, "更新计划"));
            tap(root, "删除");
            assertNotNull(PhotoSchedule.get(app, first.id));
            ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick();
            await(a::isFinishing);
            assertNull(PhotoSchedule.get(app, first.id));
            assertEquals(other.revision, PhotoSchedule.get(app, other.id).revision);
        } finally {
            first.removeMedia();
        }
    }
}
