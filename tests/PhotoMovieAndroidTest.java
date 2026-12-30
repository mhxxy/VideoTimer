package cn.orca.vtimer;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.net.Uri;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public final class PhotoMovieAndroidTest {
    @Test public void exifOrientationsCenterTheWholeImage() {
        for (int orientation = 1; orientation <= 8; orientation++) {
            RectF bounds = new RectF(0, 0, 300, 400);
            PhotoMovie.fit(300, 400, 1920, 1080, orientation).mapRect(bounds);
            assertEquals(960, bounds.centerX(), 0.01);
            assertEquals(540, bounds.centerY(), 0.01);
            assertEquals(1080, bounds.height(), 0.01);
            assertEquals(orientation >= 5 ? 1440 : 810, bounds.width(), 0.01);
        }
    }

    @Test public void privatePngPreviewAndSilentMovie() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        File source = File.createTempFile("still", ".png", c.getFilesDir());
        File clip = new File(c.getFilesDir(), "photo-test.mp4");
        try {
            ImageIO.write(new BufferedImage(40, 80, BufferedImage.TYPE_INT_RGB), "png", source);
            Bitmap preview = PhotoMovie.preview(c, Uri.fromFile(source), 640);
            assertEquals(640, preview.getWidth());
            assertEquals(360, preview.getHeight());
            preview.recycle();
            PhotoMovie.create(c, Uri.fromFile(source), clip, 39600000L);
            try (FileInputStream in = new FileInputStream(clip)) {
                RepeatedMovie movie = RepeatedMovie.tryOpen(in.getChannel(), 0, clip.length(), 2);
                assertNotNull(movie);
                assertEquals(39600000L, movie.passMillis);
            }
            long bytes = clip.length();
            try {
                PhotoMovie.create(c, Uri.fromFile(source), clip, 1000);
                fail("overwrote an existing file");
            } catch (IOException expected) {
                assertEquals(bytes, clip.length());
            }
        } finally {
            source.delete();
            clip.delete();
        }
    }
}
