package cn.orca.vtimer;

import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

/** Uses actual files and content providers. The Android media parser is simulated. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, shadows={VideoImportTest.Extractor.class, VideoImportTest.Metadata.class,
        VideoImportTest.Grants.class})
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class VideoImportTest {
    private static boolean hasVideo, permitsGrant, singlePass;
    private final Uri URI = Uri.parse("content://test.downloads/123");
    private Context context;
    private Source source;
    private VideoImport imports;
    private File dir;

    @Implements(ContentResolver.class)
    public static class Grants extends ShadowContentResolver {
        @RealObject ContentResolver resolver;
        @Implementation protected AssetFileDescriptor openAssetFileDescriptor(Uri uri, String mode)
                throws FileNotFoundException {
            AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri, mode, null);
            if (!singlePass || !"test.downloads".equals(uri.getAuthority())) return asset;
            return new AssetFileDescriptor(asset.getParcelFileDescriptor(), 0, AssetFileDescriptor.UNKNOWN_LENGTH) {
                @Override public FileInputStream createInputStream() {
                    return new ParcelFileDescriptor.AutoCloseInputStream(getParcelFileDescriptor()) {
                        @Override public java.nio.channels.FileChannel getChannel() {
                            throw new UnsupportedOperationException("No seeking");
                        }
                    };
                }
            };
        }
        @Implementation @Override protected void takePersistableUriPermission(Uri uri, int flags) {
            if (!permitsGrant) throw new SecurityException("Temporary permission");
            super.takePersistableUriPermission(uri, flags);
        }
    }

    @Implements(MediaExtractor.class)
    public static class Extractor {
        @Implementation protected void __constructor__() {}
        @Implementation protected void setDataSource(FileDescriptor fd, long start, long length) {
            assertTrue(fd.valid() && start >= 0 && length > 0);
        }
        @Implementation protected int getTrackCount() { return 1; }
        @Implementation protected MediaFormat getTrackFormat(int index) {
            return hasVideo ? MediaFormat.createVideoFormat("video/avc", 1920, 1080)
                    : MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 1);
        }
        @Implementation protected void release() {}
    }
    @Implements(MediaMetadataRetriever.class)
    public static class Metadata {
        @Implementation protected void __constructor__() {}
        @Implementation protected void setDataSource(FileDescriptor fd, long start, long length) {}
        @Implementation protected String extractMetadata(int key) { return null; }
        @Implementation protected void release() {}
    }

    public static class Source extends ContentProvider {
        String name = "课程.mp4", type = "video/mp4";
        File file;
        int opens;
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return type; }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            opens++;
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public Cursor query(Uri uri, String[] projection, String where, String[] args, String order) {
            MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
            c.addRow(new Object[]{name});
            return c;
        }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    }

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        source = Robolectric.setupContentProvider(Source.class, URI.getAuthority());
        imports = Robolectric.setupContentProvider(VideoImport.class, "cn.orca.vtimer.imports");
        source.file = new File(context.getCacheDir(), "fixture");
        dir = new File(context.getFilesDir(), "video-imports");
        hasVideo = permitsGrant = true;
        singlePass = false;
        write("xxxxftypisom");
    }
    private void write(String signature) throws IOException {
        byte[] data = new byte[333333];
        new Random(1234).nextBytes(data);
        byte[] head = signature.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(head, 0, data, 0, head.length);
        Files.write(source.file.toPath(), data);
    }
    private Plan.Item copied(String expectedMime) throws IOException {
        Plan.Item item = VideoImport.read(context, URI);
        assertTrue(item.uri, VideoImport.isCopy(item.uri));
        Uri imported = Uri.parse(item.uri);
        assertEquals(expectedMime, context.getContentResolver().getType(imported));
        try (InputStream in = context.getContentResolver().openInputStream(imported)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) != -1; ) out.write(buffer, 0, n);
            assertArrayEquals(Files.readAllBytes(source.file.toPath()), out.toByteArray());
        }
        return item;
    }

    @Test public void regularFileKeepsGrant() throws Exception {
        Plan.Item item = VideoImport.read(context, URI);
        assertEquals(URI.toString(), item.uri);
        assertEquals("课程.mp4", item.name);
        assertEquals(URI, context.getContentResolver().getPersistedUriPermissions().get(0).getUri());
        assertFalse(dir.exists());
    }

    @Test public void temporaryGrantCopiesOnceAndSupportsTv() throws Exception {
        permitsGrant = false;
        Plan.Item item = copied("video/mp4");
        assertEquals(1, source.opens);
        assertTrue(source.file.delete());
        Inet4Address ip = (Inet4Address) InetAddress.getByName("127.0.0.1");
        try (TvFile tv = TvFile.open(context, ip, ip, item.uri)) {
            assertEquals("video/mp4", tv.mime());
        }
    }

    @Test public void nonSeekableInputCanOnlyBeReadOnce() throws Exception {
        singlePass = true;
        copied("video/mp4");
        assertEquals(1, source.opens);
        assertTrue(context.getContentResolver().getPersistedUriPermissions().isEmpty());
    }

    @Test public void fixesGenericOrWrongMime() throws Exception {
        source.type = "application/octet-stream";
        source.name = null;
        write("xxxxftypqt  ");
        assertEquals("123", copied("video/quicktime").name);
        source.type = "video/mp4";
        source.name = "错误扩展名.mp4";
        write("\u001aE\u00df\u00a3matroska");
        copied("video/x-matroska");
        source.type = "text/plain";
        write("xxxxftypisom");
        copied("video/mp4");
    }

    private void rejects(String message) throws IOException {
        try {
            VideoImport.read(context, URI);
            fail("Accepted a non-video document");
        } catch (IOException expected) { assertTrue(expected.toString(), expected.getMessage().contains(message)); }
        assertTrue(!dir.exists() || dir.list().length == 0);
    }

    @Test public void rejectsDisguisedApkAndNonVideoWithoutResidue() throws Exception {
        source.name = "游戏.APK";
        rejects("安装包");
        source.name = "伪装.mp4";
        write("PK\u0003\u0004");
        rejects("安装包");
        hasVideo = false;
        write("xxxxftypisom");
        rejects("视频轨道");
        assertTrue(context.getContentResolver().getPersistedUriPermissions().isEmpty());
        source.type = "application/octet-stream";
        rejects("视频轨道");
        Files.write(source.file.toPath(), new byte[0]);
        rejects("为空");
    }

    @Test public void providerConfinedAndCleanupPreservesReferences() throws Exception {
        source.type = "application/octet-stream";
        Plan saved = new Plan(), draft = new Plan();
        saved.items.add(copied("video/mp4"));
        saved.save(context);
        draft.items.add(copied("video/mp4"));
        Uri current = Uri.parse(saved.items.get(0).uri);
        Uri pending = Uri.parse(draft.items.get(0).uri);
        Uri unused = Uri.parse(copied("video/mp4").uri);
        File unrelated = new File(dir, "notes.txt");
        assertTrue(unrelated.createNewFile());
        try { imports.openFile(current, "w"); fail("Writable import"); }
        catch (FileNotFoundException expected) {}
        assertNull(imports.getType(Uri.parse(current + "?override")));
        assertNull(imports.getType(Uri.parse("content://cn.orca.vtimer.imports/../notes.txt")));
        VideoImport.cleanup(context, draft);
        assertNotNull(imports.getType(current));
        assertNotNull(imports.getType(pending));
        assertNull(imports.getType(unused));
        new Plan().save(context);
        VideoImport.cleanup(context);
        assertNull(imports.getType(current));
        assertNull(imports.getType(pending));
        assertTrue(unrelated.isFile());
    }
}
