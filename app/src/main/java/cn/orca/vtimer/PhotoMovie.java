package cn.orca.vtimer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.media.ExifInterface;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/** A private silent clip. The preview and the actual frame use the same layout. */
final class PhotoMovie {
    private PhotoMovie() {}

    static void create(Context c, Uri source, File output, long durationMs) throws IOException {
        if (output.exists() && output.length() != 0)
            throw new IOException("请为图片选择新的缓存文件");
        boolean complete = false;
        try {
            try {
                encode(c, source, output, durationMs, 1920);
            } catch (OutOfMemoryError lowMemory) {
                encode(c, source, output, durationMs, 1280);
            }
            complete = true;
        } catch (OutOfMemoryError lowMemory) {
            throw new IOException("手机内存不足，请选择较小的图片", lowMemory);
        } catch (SecurityException denied) {
            throw new IOException("无法读取图片，请重新选择", denied);
        } finally {
            if (!complete) output.delete();
        }
    }

    private static void encode(Context c, Uri source, File output, long durationMs, int width)
            throws IOException {
        Bitmap frame = render(c, source, width);
        try {
            PhotoAvc.write(output, durationMs, width, frame.getHeight(),
                (row, count, pixels) -> frame.getPixels(pixels, 0, width, 0, row, width, count));
        } catch (InterruptedIOException cancelled) {
            throw cancelled;
        } catch (IOException failure) {
            throw new IOException("无法保存投放画面，请检查手机存储空间", failure);
        } finally {
            frame.recycle();
        }
    }

    static Bitmap preview(Context c, Uri source, int maxEdge) throws IOException {
        try {
            return render(c, source, Math.max(1, Math.min(maxEdge, 1920)));
        } catch (RuntimeException | OutOfMemoryError failure) {
            throw new IOException("无法预览，请重新选择图片", failure);
        }
    }

    private static InputStream open(Context c, Uri source) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消准备图片");
        InputStream in = c.getContentResolver().openInputStream(source);
        if (in == null) throw new IOException("无法打开图片，请重新选择");
        return in;
    }

    private static Bitmap render(Context c, Uri source, int width) throws IOException {
        final int height = Math.max(1, Math.round(width * 9 / 16f));
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (InputStream in = open(c, source)) { BitmapFactory.decodeStream(in, null, opts); }
        int w = opts.outWidth, h = opts.outHeight;
        if (w <= 0 || h <= 0) throw new IOException("无法识别图片，请选择 JPG 或 PNG 图片");
        int orientation = ExifInterface.ORIENTATION_NORMAL;
        try (InputStream in = open(c, source)) {
            orientation = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1);
        } catch (IOException | RuntimeException noExif) {
            // Some decodable image formats do not carry EXIF.
        }
        // Decode near the required resolution even for tall panoramas or large camera originals.
        opts.inSampleSize = 1;
        while (Math.max(w, h) > width * 2 || (long) w * h > 2L * width * height) {
            if (opts.inSampleSize >= (1 << 29)) throw new IOException("图片尺寸过大");
            opts.inSampleSize *= 2;
            w = (w + 1) >>> 1;
            h = (h + 1) >>> 1;
        }
        opts.inJustDecodeBounds = false;
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap image;
        try (InputStream in = open(c, source)) { image = BitmapFactory.decodeStream(in, null, opts); }
        if (image == null) throw new IOException("图片读取失败，请重新选择");
        try {
            Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(frame);
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(image, fit(image.getWidth(), image.getHeight(), width, height, orientation),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            return frame;
        } finally {
            image.recycle();
        }
    }

    static Matrix fit(int w, int h, int width, int height, int orientation) {
        Matrix matrix = new Matrix();
        matrix.setTranslate(-w / 2f, -h / 2f);
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.postRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.postScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE:
                matrix.postRotate(90); matrix.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.postRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE:
                matrix.postRotate(90); matrix.postScale(1, -1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.postRotate(-90); break;
        }
        boolean swap = orientation >= 5 && orientation <= 8;
        float scale = Math.min(width / (float) (swap ? h : w), height / (float) (swap ? w : h));
        matrix.postScale(scale, scale);
        matrix.postTranslate(width / 2f, height / 2f);
        return matrix;
    }
}
