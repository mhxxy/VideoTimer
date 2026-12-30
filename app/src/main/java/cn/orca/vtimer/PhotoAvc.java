package cn.orca.vtimer;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * Small, deterministic still-picture encoder. One AVC I_PCM picture is enough
 * for hours of identical P-skip frames. Both storage and CPU work stay small
 * without a device-specific hardware encoder, transcoding loop or audio track.
 * One ordinary fast-start MP4 keeps the same DLNA item active across the day.
 */
final class PhotoAvc {
    interface Rows { void read(int top, int count, int[] pixels); }

    private static final int STEP_MS = 500;
    private static final int GOP = 4 * 3600 * 1000 / STEP_MS;
    private final int width, height, blocks, duration, frames;
    private final byte[][] skipped = new byte[16][];
    private final byte[] picture;

    static void write(File target, long durationMs, int width, int height, Rows rows) throws IOException {
        if (durationMs <= 0 || durationMs > 26 * 3600_000L)
            throw new IOException("请检查图片投放时段");
        if (width <= 0 || height <= 0 || width > 1920 || height > 1080 ||
                width % 16 != 0 || height % 2 != 0) throw new IOException("图片画幅不受支持");
        new PhotoAvc((int)durationMs, width, height, rows).save(target);
    }

    private PhotoAvc(int ms, int w, int h, Rows rows) throws IOException {
        width = w;
        height = h;
        blocks = (w / 16) * ((h + 15) / 16);
        duration = ms;
        frames = (ms + STEP_MS - 1) / STEP_MS;
        picture = keyFrame(rows);
        for (int n = 0; n < skipped.length; n++)
            skipped[n] = slice(false, n).ue(blocks).finish();
    }

    private static void check() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("已取消准备图片");
    }

    private byte[] sps() {
        // Constrained Baseline, level 4.1. Progressive, one reference, POC type 2.
        Bits b = new Bits(0x67).put(66, 8).put(0xc0, 8).put(41, 8);
        b.ue(0).ue(0).ue(2).ue(1).put(0, 1).ue(width / 16 - 1).ue((height - 1) / 16);
        b.put(3, 2); // frame_mbs_only_flag, direct_8x8_inference_flag
        int crop = (16 - height % 16) % 16;
        if (crop != 0) b.put(1, 1).ue(0).ue(0).ue(0).ue(crop / 2);
        else b.put(0, 1);
        // VUI: square pixels, limited-range BT.709, fixed frame rate.
        b.put(3, 2).put(1, 8).put(0, 1).put(1, 1).put(5, 3).put(0, 1).put(1, 1);
        b.put(0x010101, 24).put(0, 1).put(1, 1).put(1, 32).put(2000 / STEP_MS, 32);
        return b.put(1, 1).put(0, 4).finish();
    }

    private static byte[] pps() {
        // CAVLC, one slice group, no weighting, default QP, per-slice deblock flag.
        return new Bits(0x68).ue(0).ue(0).put(0, 2).ue(0).ue(0).ue(0).put(0, 3)
                .ue(0).ue(0).ue(0).put(1, 1).put(0, 2).finish();
    }

    private static Bits slice(boolean idr, int n) {
        Bits b = new Bits(idr ? 0x65 : 0x41).ue(0).ue(idr ? 2 : 0).ue(0).put(n, 4);
        if (idr) b.ue(0).put(0, 2);
        else b.put(0, 3); // no ref count override, list changes or adaptive marking
        return b.ue(0).ue(1); // QP delta 0, disable deblocking to preserve the source
    }

    private byte[] keyFrame(Rows rows) throws IOException {
        byte[] start = slice(true, 0).ue(25).aligned();
        // I_PCM consists of mb_type (ue(25), byte aligned), Y, Cb and Cr.
        // Limited-range colour planes contain no zeroes. Only the NAL prefix
        // needs emulation prevention, handled by Bits.
        byte[] frame = new byte[start.length + blocks * 386 - 2 + 1];
        System.arraycopy(start, 0, frame, 0, start.length);
        int at = start.length;
        int[] pixels = new int[width * 16];
        for (int y = 0; y < height; y += 16) {
            check();
            int available = Math.min(16, height - y);
            rows.read(y, available, pixels);
            for (int i = available; i < 16; i++)
                System.arraycopy(pixels, (available - 1) * width, pixels, i * width, width);
            for (int x = 0; x < width; x += 16) {
                if (x != 0 || y != 0) { frame[at++] = 13; frame[at++] = 0; }
                for (int dy = 0; dy < 16; dy += 2) {
                    for (int dx = 0; dx < 16; dx += 2) {
                        int r = 0, g = 0, b = 0;
                        for (int p = 0; p < 4; p++) {
                            int row = dy + (p >> 1), col = dx + (p & 1);
                            int rgb = pixels[row * width + x + col];
                            int rr = rgb >> 16 & 255, gg = rgb >> 8 & 255, bb = rgb & 255;
                            frame[at + 16 * row + col] = (byte)(16 + ((47 * rr + 157 * gg + 16 * bb + 128) >> 8));
                            r += rr; g += gg; b += bb;
                        }
                        int uv = at + 256 + (dy / 2) * 8 + dx / 2;
                        frame[uv] = (byte)(128 + ((-26 * r - 86 * g + 112 * b + 512) >> 10));
                        frame[uv + 64] = (byte)(128 + ((112 * r - 102 * g - 10 * b + 512) >> 10));
                    }
                }
                at += 384;
            }
        }
        frame[at] = (byte)0x80;
        return frame;
    }

    private static final class Bits {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int word, size, zeros;
        Bits(int nal) { buffer.write(nal); }
        Bits put(int value, int count) {
            for (int bit = count - 1; bit >= 0; bit--) {
                word = (word << 1) | ((value >>> bit) & 1);
                if (++size < 8) continue;
                if (zeros == 2 && word < 4) { buffer.write(3); zeros = 0; }
                buffer.write(word);
                zeros = word == 0 ? zeros + 1 : 0;
                size = word = 0;
            }
            return this;
        }
        Bits ue(int value) {
            int length = 32 - Integer.numberOfLeadingZeros(value + 1);
            return put(value + 1, 2 * length - 1);
        }
        byte[] aligned() { put(0, (8 - size) % 8); return buffer.toByteArray(); }
        byte[] finish() { return put(1, 1).aligned(); }
    }

    private byte[] sample(int index) {
        return index % GOP == 0 ? picture : skipped[index % 16];
    }

    private void save(File target) throws IOException {
        check();
        Box b = new Box(2048 + 4 * frames);
        int file = b.start("ftyp");
        b.text("isom"); b.out.putInt(512); b.text("isomiso2avc1mp41"); b.end(file);
        int moov = b.start("moov");
        int movie = b.full("mvhd", 0);
        b.out.putLong(0).putInt(1000).putInt(duration).putInt(65536).putShort((short)256);
        b.blank(10); b.matrix(); b.blank(24); b.out.putInt(2); b.end(movie);
        int track = b.start("trak");
        int tkhd = b.full("tkhd", 7);
        b.out.putLong(0).putInt(1).putInt(0).putInt(duration);
        b.blank(16); b.matrix(); b.out.putInt(width << 16).putInt(height << 16); b.end(tkhd);
        int media = b.start("mdia");
        int mdhd = b.full("mdhd", 0);
        b.out.putLong(0).putInt(1000).putInt(duration).putInt(0x55c40000); b.end(mdhd);
        int handler = b.full("hdlr", 0);
        b.out.putInt(0); b.text("vide"); b.blank(12); b.text("VideoHandler\0"); b.end(handler);
        int minf = b.start("minf");
        int vmhd = b.full("vmhd", 1); b.blank(8); b.end(vmhd);
        int dinf = b.start("dinf"), dref = b.full("dref", 0);
        b.out.putInt(1); b.end(b.full("url ", 1)); b.end(dref); b.end(dinf);
        int table = b.start("stbl");
        format(b);
        int stts = b.full("stts", 0);
        b.out.putInt(frames == 1 ? 1 : 2);
        if (frames > 1) b.out.putInt(frames - 1).putInt(STEP_MS);
        b.out.putInt(1).putInt(duration - (frames - 1) * STEP_MS); b.end(stts);
        int stss = b.full("stss", 0);
        b.out.putInt((frames + GOP - 1) / GOP);
        for (int i = 0; i < frames; i += GOP) b.out.putInt(i + 1);
        b.end(stss);
        int stsc = b.full("stsc", 0);
        b.out.putInt(1).putInt(1).putInt(frames).putInt(1); b.end(stsc);
        int stsz = b.full("stsz", 0), bytes = 0;
        b.out.putInt(0).putInt(frames);
        for (int i = 0; i < frames; i++) {
            int length = 4 + sample(i).length;
            b.out.putInt(length); bytes += length;
        }
        b.end(stsz);
        int stco = b.full("stco", 0);
        b.out.putInt(1).putInt(stco + 20 + 8); b.end(stco);
        b.end(table); b.end(minf); b.end(media); b.end(track); b.end(moov);
        b.out.putInt(8 + bytes); b.text("mdat");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new FileOutputStream(target), 65536))) {
            out.write(b.out.array(), 0, b.out.position());
            for (int i = 0; i < frames; i++) {
                if (i % 256 == 0) check();
                byte[] nal = sample(i);
                out.writeInt(nal.length);
                out.write(nal);
            }
        }
        check();
        if (target.length() != b.out.position() + bytes) throw new IOException("图片缓存写入不完整");
    }

    private void format(Box b) {
        int stsd = b.full("stsd", 0); b.out.putInt(1);
        int avc1 = b.start("avc1");
        b.blank(6); b.out.putShort((short)1); b.blank(16);
        b.out.putShort((short)width).putShort((short)height).putInt(72 << 16).putInt(72 << 16)
                .putInt(0).putShort((short)1);
        b.blank(32); b.out.putShort((short)24).putShort((short)-1);
        byte[] sps = sps(), pps = pps();
        int avcC = b.start("avcC");
        b.out.put((byte)1).put(sps, 1, 3).put((byte)0xff).put((byte)0xe1)
                .putShort((short)sps.length).put(sps).put((byte)1).putShort((short)pps.length).put(pps);
        b.end(avcC); b.end(avc1); b.end(stsd);
    }

    private static final class Box {
        final ByteBuffer out;
        Box(int capacity) { out = ByteBuffer.allocate(capacity); }
        int start(String tag) { int at = out.position(); out.putInt(0); text(tag); return at; }
        int full(String tag, int flags) { int at = start(tag); out.putInt(flags); return at; }
        void end(int at) { out.putInt(at, out.position() - at); }
        void text(String value) { out.put(value.getBytes(StandardCharsets.US_ASCII)); }
        void blank(int n) { out.position(out.position() + n); }
        void matrix() {
            out.putInt(65536); blank(12); out.putInt(65536); blank(12); out.putInt(0x40000000);
        }
    }
}
