package cn.orca.vtimer;

import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Imports one user-selected document. The non-exported provider only serves completed copies. */
public final class VideoImport extends ContentProvider {
    private static final String PREFIX = "content://cn.orca.vtimer.imports/";
    private static final Pattern NAME = Pattern.compile(
            "[a-f0-9]{32}\\.(mp4|mov|mkv|webm|avi|3gp|mpg|ts|wmv|ogv|flv)");
    private static final Pattern TEMP = Pattern.compile("[a-f0-9]{32}\\.part");
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private static final long RESERVE = 8L << 20;
    private static final String NOT_VIDEO = "未发现可播放的视频轨道，请选择完整的 MP4、MOV 或 MKV 等视频";

    private static final class Problem extends IOException {
        Problem(String message) { super(message); }
    }

    static Plan.Item read(Context context, Uri uri) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null)
            throw new Problem("未收到可读取的文件，请从系统文件选择器重新选择");
        ContentResolver resolver = context.getContentResolver();
        String name = displayName(resolver, uri);
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".apk") || lower.endsWith(".apks") || lower.endsWith(".xapk"))
            throw new Problem("这是应用安装包，请选择视频文件");
        String type = "";
        try {
            String reported = resolver.getType(uri);
            if (reported != null) type = reported.trim().toLowerCase(Locale.ROOT);
        } catch (RuntimeException ignored) { /* Some document providers do not implement getType. */ }

        try (AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri, "r")) {
            if (asset == null) throw new Problem("文件暂不可读，请确认视频已下载完成");
            // Read once: a temporary grant may point at a one-shot pipe.
            try (FileInputStream in = asset.createInputStream()) {
                byte[] head = new byte[1024];
                int count = 0;
                while (count < head.length) {
                    int n = in.read(head, count, head.length - count);
                    if (n <= 0) break;
                    count += n;
                }
                if (count == 0) throw new Problem("视频文件为空，请确认已下载完成");
                String ext = detect(head, count, lower, type);
                long length = asset.getDeclaredLength();
                long size = -1;
                try { size = asset.getParcelFileDescriptor().getStatSize(); }
                catch (RuntimeException ignored) { /* Unknown length: stream until EOF. */ }
                long start = asset.getStartOffset();
                if (length < 0 && size > start) length = size - start;

                long resumeAt = (type.equals(mime(ext)) && start >= 0 && length > 0 && size - start >= length)
                        ? position(in) : -1;
                if (resumeAt >= 0) {
                    if (!video(asset.getFileDescriptor(), start, length)) throw new Problem(NOT_VIDEO);
                    if (isCopy(uri.toString()) || persist(resolver, uri))
                        return new Plan.Item(uri.toString(), name);
                    // A metadata reader may move the file pointer before a temporary grant is copied.
                    in.getChannel().position(resumeAt);
                }
                return copy(context, name, ext, head, count, in, length);
            }
        } catch (Problem expected) {
            throw expected;
        } catch (SecurityException denied) {
            throw new IOException("没有文件读取权限，请从系统文件选择器重新选择视频", denied);
        } catch (IOException | RuntimeException unavailable) {
            throw new IOException("读取或保存视频失败，请检查文件是否已下载以及手机剩余空间", unavailable);
        }
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        String name = null;
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) name = cursor.getString(column);
            }
        } catch (RuntimeException ignored) {}
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) return "本地视频";
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "").trim();
        return name.isEmpty() ? "本地视频" : name;
    }

    private static long position(FileInputStream in) {
        try { return in.getChannel().position(); }
        catch (IOException | RuntimeException ignored) { return -1; }
    }

    private static boolean persist(ContentResolver resolver, Uri uri) {
        try {
            for (UriPermission p : resolver.getPersistedUriPermissions())
                if (p.isReadPermission() && uri.equals(p.getUri())) return true;
            resolver.takePersistableUriPermission(uri, READ);
            for (UriPermission p : resolver.getPersistedUriPermissions())
                if (p.isReadPermission() && uri.equals(p.getUri())) return true;
        } catch (RuntimeException ignored) { /* Temporary read permission is still enough to copy. */ }
        return false;
    }

    private static boolean video(FileDescriptor fd, long start, long length) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(fd, start, length);
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat track = extractor.getTrackFormat(i);
                String mime = track.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) return true;
            }
        } catch (IOException | RuntimeException ignored) {
            // Try the system metadata reader for vendor-specific formats.
        } finally { extractor.release(); }
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(fd, start, length);
            return "yes".equalsIgnoreCase(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO));
        } catch (RuntimeException ignored) {
            return false;
        } finally {
            try { retriever.release(); } catch (Exception ignored) {}
        }
    }

    private static String detect(byte[] bytes, int n, String name, String type) throws IOException {
        String header = new String(bytes, 0, n, StandardCharsets.ISO_8859_1);
        if (header.startsWith("PK\u0003\u0004") || header.startsWith("PK\u0005\u0006") ||
                header.startsWith("PK\u0007\b"))
            throw new Problem("这是安装包或压缩文件，请选择视频文件");
        if (header.startsWith("ftyp", 4)) {
            if (header.startsWith("qt  ", 8)) return "mov";
            if (header.startsWith("3g", 8)) return "3gp";
            return "mp4";
        }
        if (header.startsWith("\u001aE\u00df\u00a3"))
            return header.contains("webm") || name.endsWith(".webm") ? "webm" : "mkv";
        if (header.startsWith("RIFF") && header.startsWith("AVI ", 8)) return "avi";
        if (header.startsWith("OggS")) return "ogv";
        if (header.startsWith("FLV")) return "flv";
        if (n > 376 && bytes[0] == 0x47 && bytes[188] == 0x47 && bytes[376] == 0x47) return "ts";
        String[] formats = {"mp4","mov","mkv","webm","avi","3gp","mpg","ts","wmv","ogv","flv"};
        for (String ext : formats) if (name.endsWith("." + ext)) return ext;
        if (name.endsWith(".mpeg")) return "mpg";
        if (name.endsWith(".m4v")) return "mp4";
        for (String ext : formats) if (type.equals(mime(ext))) return ext;
        return "mp4"; // Only a name hint. A real video track is still mandatory.
    }

    private static String mime(String extension) {
        switch (extension) {
            case "mov": return "video/quicktime";
            case "mkv": return "video/x-matroska";
            case "webm": return "video/webm";
            case "avi": return "video/x-msvideo";
            case "3gp": return "video/3gpp";
            case "mpg": return "video/mpeg";
            case "ts": return "video/mp2t";
            case "wmv": return "video/x-ms-wmv";
            case "ogv": return "video/ogg";
            case "flv": return "video/x-flv";
            default: return "video/mp4";
        }
    }

    private static File directory(Context c) { return new File(c.getFilesDir(), "video-imports"); }

    private static Plan.Item copy(Context c, String name, String ext, byte[] head, int count,
                                  FileInputStream in, long length) throws IOException {
        File dir = directory(c);
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new Problem("无法创建视频目录，请检查手机存储空间");
        checkSpace(dir, Math.max(0, length));
        String token = UUID.randomUUID().toString().replace("-", "");
        File partial = new File(dir, token + ".part");
        File target = new File(dir, token + "." + ext);
        if (!partial.createNewFile()) throw new Problem("无法保存视频，请重新选择");
        try {
            long written = count;
            try (FileOutputStream out = new FileOutputStream(partial)) {
                out.write(head, 0, count);
                byte[] buffer = new byte[128 * 1024];
                int chunks = 0;
                for (int n; (n = in.read(buffer)) != -1; ) {
                    if (Thread.currentThread().isInterrupted()) throw new Problem("已取消添加视频");
                    if ((chunks++ & 63) == 0) checkSpace(dir, n);
                    out.write(buffer, 0, n);
                    written += n;
                }
            }
            if (length > 0 && written != length) throw new Problem("视频读取不完整，请先下载到手机再添加");
            try (FileInputStream saved = new FileInputStream(partial)) {
                if (!video(saved.getFD(), 0, written)) throw new Problem(NOT_VIDEO);
            }
            if (!partial.renameTo(target)) throw new Problem("无法保存视频，请检查手机剩余空间");
            return new Plan.Item(PREFIX + target.getName(), name);
        } finally {
            if (partial.exists()) partial.delete();
        }
    }

    private static void checkSpace(File dir, long bytes) throws Problem {
        long free = dir.getUsableSpace();
        if (free > 0 && bytes > free - RESERVE) throw new Problem("手机存储空间不足，无法保存视频副本");
    }

    static boolean isCopy(String uri) {
        return uri != null && uri.startsWith(PREFIX) && NAME.matcher(uri.substring(PREFIX.length())).matches();
    }

    /** Call from the import worker when idle. Include drafts and any active playlist. */
    static void cleanup(Context context, Plan... keep) {
        Set<String> used = new HashSet<>();
        // A copy may be shared by many schedules, including an active one-shot
        // whose alarm has just been consumed. Never delete a live stream's file.
        for (Plan plan : Schedule.list(context)) retain(used, plan);
        for (Plan plan : TvCastService.retained(context)) retain(used, plan);
        retain(used, Plan.load(context));
        if (keep != null) for (Plan plan : keep) retain(used, plan);
        File[] files = directory(context).listFiles();
        if (files == null) return;
        long yesterday = System.currentTimeMillis() - 86400000L;
        for (File file : files) {
            String name = file.getName();
            if (file.isFile() && ((NAME.matcher(name).matches() && !used.contains(PREFIX + name)) ||
                    (TEMP.matcher(name).matches() && file.lastModified() < yesterday))) file.delete();
        }
    }

    private static void retain(Set<String> used, Plan plan) {
        if (plan != null) for (Plan.Item item : plan.items) if (isCopy(item.uri)) used.add(item.uri);
    }

    @Override public boolean onCreate() { return true; }

    private File resolve(Uri uri) {
        if (uri == null || !isCopy(uri.toString())) return null;
        File dir = directory(getContext());
        File file = new File(dir, uri.getLastPathSegment());
        try {
            if (file.isFile() && file.getCanonicalFile().equals(new File(dir.getCanonicalFile(), file.getName())))
                return file;
        } catch (IOException ignored) {}
        return null;
    }

    @Override public String getType(Uri uri) {
        File file = resolve(uri);
        if (file == null) return null;
        return mime(extension(file));
    }

    private static String extension(File file) {
        String name = file.getName();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = resolve(uri);
        if (file == null || !"r".equals(mode)) throw new FileNotFoundException("找不到本地视频副本");
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] columns = projection != null ? projection :
                new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor result = new MatrixCursor(columns);
        File file = resolve(uri);
        if (file == null) return result;
        MatrixCursor.RowBuilder row = result.newRow();
        for (String column : columns) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) row.add("视频副本." + extension(file));
            else if (OpenableColumns.SIZE.equals(column)) row.add(file.length());
            else row.add(null);
        }
        return result;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
}
