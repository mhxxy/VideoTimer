package cn.orca.vtimer;

import java.io.*;
import java.nio.channels.FileChannel;
import java.util.Arrays;

/** Run with a temporary output directory. The resulting clips can also be decoded with FFmpeg. */
public class PhotoMovieTest {
    private static void fixture(File dir, int width, int height, int millis) throws Exception {
        File target = new File(dir, "still-" + width + "-" + millis + ".mp4");
        int[] colors = {0xffff0000, 0xff00ff00, 0xff0000ff, 0xffffffff};
        PhotoAvc.write(target, millis, width, height, (top, count, pixels) -> {
            for (int y = 0; y < count; y++) {
                int area = top + y < height / 2 ? 0 : 2;
                Arrays.fill(pixels, y * width, y * width + width / 2, colors[area]);
                Arrays.fill(pixels, y * width + width / 2, (y + 1) * width, colors[area + 1]);
            }
        });
        try (FileInputStream in = new FileInputStream(target)) {
            FileChannel ch = in.getChannel();
            RepeatedMovie clip = RepeatedMovie.tryOpen(ch, 0, ch.size(), 2);
            if (clip == null || clip.passMillis != millis || ch.size() > 26_000_000)
                throw new AssertionError("invalid MP4 " + target);
            System.out.println(target.getName() + ": " + clip.passMillis + " ms, " + ch.size() + " bytes");
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        fixture(dir, 1920, 1080, 24 * 3600_000);
        fixture(dir, 1280, 720, 11 * 3600_000);
        fixture(dir, 1920, 1080, 10345);
        fixture(dir, 1280, 720, 499);
        fixture(dir, 16, 16, 24 * 3600_000);
        Thread.currentThread().interrupt();
        try {
            PhotoAvc.write(new File(dir, "cancelled.mp4"), 1000, 16, 16, (top,count,pixels) -> {});
            throw new AssertionError("cancellation ignored");
        } catch (InterruptedIOException expected) {
            if (!Thread.interrupted()) throw new AssertionError("interrupt status cleared");
        }
    }
}
