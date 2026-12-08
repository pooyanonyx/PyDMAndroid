package com.pydm.app;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Writes title / artist / album / cover into a finished audio file: ID3v2.3 for MP3, iTunes atoms for
 * MP4 / M4A. Done by the app itself so the result does not depend on ffmpeg options.
 * Plain Java (no Android classes). Large files are streamed, never loaded whole.
 */
public final class AudioTagger {
    private AudioTagger() { }

    public static final class Tags {
        public String title = "", artist = "", albumArtist = "", album = "", year = "", genre = "";
        public int track, trackTotal, disc;
        public byte[] coverJpeg;
    }

    /** @return false when this container cannot be tagged (webm, opus …); the file is then left untouched. */
    public static boolean write(File file, Tags t) throws IOException {
        byte[] head = new byte[12];
        try (RandomAccessFile in = new RandomAccessFile(file, "r")) {
            if (in.length() < 12) return false;
            in.readFully(head);
        }
        File tmp = new File(file.getPath() + ".tagging");
        try {
            if (ascii(head, 4, 4).equals("ftyp")) writeMp4(file, tmp, t);
            else if (ascii(head, 0, 3).equals("ID3") || ((head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0 && (head[1] & 0x06) == 0x02)) writeMp3(file, tmp, t);
            else return false;
            if (!tmp.renameTo(file)) throw new IOException("cannot replace " + file.getName());
            return true;
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static String ascii(byte[] b, int off, int len) { return new String(b, off, len, StandardCharsets.ISO_8859_1); }

    private static boolean has(String s) { return s != null && !s.trim().isEmpty(); }

    private static void copy(RandomAccessFile in, OutputStream out, long from, long count) throws IOException {
        byte[] buf = new byte[1 << 16];
        in.seek(from);
        while (count > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, count));
            if (n < 0) throw new EOFException();
            out.write(buf, 0, n);
            count -= n;
        }
    }

    // ---------------------------------------------------------------- MP3

    private static void writeMp3(File src, File dst, Tags t) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(src, "r");
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
            long start = 0, end = in.length();
            byte[] h = new byte[10];
            while (end - start > 10) {                       // skip every existing ID3v2 tag
                in.seek(start);
                in.readFully(h);
                if (!ascii(h, 0, 3).equals("ID3")) break;
                long size = ((h[6] & 0x7F) << 21) | ((h[7] & 0x7F) << 14) | ((h[8] & 0x7F) << 7) | (h[9] & 0x7F);
                start += 10 + size + ((h[5] & 0x10) != 0 ? 10 : 0);
            }
            if (end - start > 128) {                          // old ID3v1 tag at the end
                byte[] v1 = new byte[3];
                in.seek(end - 128);
                in.readFully(v1);
                if (ascii(v1, 0, 3).equals("TAG")) end -= 128;
            }
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            textFrame(f, "TIT2", t.title);
            textFrame(f, "TPE1", t.artist);
            textFrame(f, "TPE2", t.albumArtist);
            textFrame(f, "TALB", t.album);
            textFrame(f, "TYER", t.year);
            textFrame(f, "TCON", t.genre);
            if (t.track > 0) textFrame(f, "TRCK", t.trackTotal >= t.track ? t.track + "/" + t.trackTotal : String.valueOf(t.track));
            if (t.disc > 0) textFrame(f, "TPOS", String.valueOf(t.disc));
            if (t.coverJpeg != null && t.coverJpeg.length > 0) {
                ByteArrayOutputStream a = new ByteArrayOutputStream();
                a.write(0);
                a.write("image/jpeg".getBytes(StandardCharsets.ISO_8859_1));
                a.write(0);
                a.write(3);                                   // front cover
                a.write(0);                                   // empty description
                a.write(t.coverJpeg);
                frame(f, "APIC", a.toByteArray());
            }
            int n = f.size();
            out.write(new byte[]{'I', 'D', '3', 3, 0, 0,
                    (byte) ((n >> 21) & 0x7F), (byte) ((n >> 14) & 0x7F), (byte) ((n >> 7) & 0x7F), (byte) (n & 0x7F)});
            f.writeTo(out);
            copy(in, out, start, Math.max(0, end - start));
        }
    }

    private static void textFrame(ByteArrayOutputStream f, String id, String value) throws IOException {
        if (!has(value)) return;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(1);                                           // UTF-16 with BOM (Persian safe)
        b.write(0xFF);
        b.write(0xFE);
        b.write(value.trim().getBytes(StandardCharsets.UTF_16LE));
        b.write(0);
        b.write(0);
        frame(f, id, b.toByteArray());
    }

    private static void frame(ByteArrayOutputStream f, String id, byte[] body) throws IOException {
        f.write(id.getBytes(StandardCharsets.ISO_8859_1));
        f.write(u32(body.length));
        f.write(0);
        f.write(0);
        f.write(body);
    }

    // ---------------------------------------------------------------- MP4

    private static final class Top {
        final String type;
        final long pos, size;
        Top(String type, long pos, long size) { this.type = type; this.pos = pos; this.size = size; }
    }

    private static byte[] u32(long v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    private static long r32(byte[] b, int o) {
        return ((long) (b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long r64(byte[] b, int o) { return (r32(b, o) << 32) | r32(b, o + 4); }

    private static void put32(byte[] b, int o, long v) { System.arraycopy(u32(v), 0, b, o, 4); }

    private static void put64(byte[] b, int o, long v) { put32(b, o, v >>> 32); put32(b, o + 4, v & 0xFFFFFFFFL); }

    private static byte[] box(String type, byte[]... parts) throws IOException {
        long n = 8;
        for (byte[] p : parts) n += p.length;
        ByteArrayOutputStream o = new ByteArrayOutputStream((int) n);
        o.write(u32(n));
        o.write(type.getBytes(StandardCharsets.ISO_8859_1));
        for (byte[] p : parts) o.write(p);
        return o.toByteArray();
    }

    /** Children of the box content in b[from, to): {start, headerSize, totalSize}. */
    private static List<int[]> children(byte[] b, int from, int to) throws IOException {
        List<int[]> out = new ArrayList<>();
        int p = from;
        while (p + 8 <= to) {
            long size = r32(b, p);
            int hdr = 8;
            if (size == 1) { size = r64(b, p + 8); hdr = 16; }
            else if (size == 0) size = to - p;
            if (size < hdr || p + size > to) {
                if (size == 0 || r32(b, p) == 0) break;       // udta may end with a zero terminator
                throw new IOException("damaged MP4 box");
            }
            out.add(new int[]{p, hdr, (int) size});
            p += (int) size;
        }
        return out;
    }

    private static String type(byte[] b, int[] c) { return ascii(b, c[0] + 4, 4); }

    private static void writeMp4(File src, File dst, Tags t) throws IOException {
        try (RandomAccessFile in = new RandomAccessFile(src, "r")) {
            List<Top> tops = new ArrayList<>();
            long p = 0, len = in.length();
            byte[] h = new byte[16];
            while (p + 8 <= len) {
                in.seek(p);
                in.readFully(h, 0, 8);
                long size = r32(h, 0);
                if (size == 1) { in.readFully(h, 8, 8); size = r64(h, 8); }
                else if (size == 0) size = len - p;
                if (size < 8 || p + size > len) throw new IOException("damaged MP4 file");
                tops.add(new Top(ascii(h, 4, 4), p, size));
                p += size;
            }
            Top moov = null;
            for (Top b : tops) if (b.type.equals("moov")) { moov = b; break; }
            if (moov == null || moov.size > 64L * 1024 * 1024) throw new IOException("no usable moov box");
            byte[] old = new byte[(int) moov.size];
            in.seek(moov.pos);
            in.readFully(old);
            int hdr = r32(old, 0) == 1 ? 16 : 8;

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            ByteArrayOutputStream udtaKeep = new ByteArrayOutputStream();
            for (int[] c : children(old, hdr, old.length)) {
                if (type(old, c).equals("udta")) {
                    for (int[] u : children(old, c[0] + c[1], c[0] + c[2]))
                        if (!type(old, u).equals("meta")) udtaKeep.write(old, u[0], u[2]);
                } else body.write(old, c[0], c[2]);
            }
            body.write(box("udta", udtaKeep.toByteArray(), meta(t)));
            byte[] fresh = box("moov", body.toByteArray());
            long delta = fresh.length - moov.size;
            long boundary = moov.pos + moov.size;             // data at / after this point moves by delta
            shiftOffsets(fresh, 8, fresh.length, boundary, delta);

            try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dst))) {
                for (Top b : tops) {
                    if (b == moov) out.write(fresh);
                    else if (b.type.equals("mfra")) continue; // optional random-access index, would be stale
                    else if (b.type.equals("moof") && b.size < 16 * 1024 * 1024) {
                        byte[] m = new byte[(int) b.size];
                        in.seek(b.pos);
                        in.readFully(m);
                        shiftOffsets(m, 8, m.length, boundary, delta);
                        out.write(m);
                    } else copy(in, out, b.pos, b.size);
                }
            }
        }
    }

    /** Fixes absolute file offsets (stco, co64, tfhd) after the moov box changed its size. */
    private static void shiftOffsets(byte[] b, int from, int to, long boundary, long delta) throws IOException {
        for (int[] c : children(b, from, to)) {
            String ty = type(b, c);
            int s = c[0] + c[1], e = c[0] + c[2];
            if (ty.equals("trak") || ty.equals("mdia") || ty.equals("minf") || ty.equals("stbl") || ty.equals("traf")) {
                shiftOffsets(b, s, e, boundary, delta);
            } else if (ty.equals("stco")) {
                long n = r32(b, s + 4);
                for (int i = 0; i < n; i++) {
                    long v = r32(b, s + 8 + i * 4);
                    if (v >= boundary) put32(b, s + 8 + i * 4, v + delta);
                }
            } else if (ty.equals("co64")) {
                long n = r32(b, s + 4);
                for (int i = 0; i < n; i++) {
                    long v = r64(b, s + 8 + i * 8);
                    if (v >= boundary) put64(b, s + 8 + i * 8, v + delta);
                }
            } else if (ty.equals("tfhd") && (r32(b, s) & 1) != 0) {
                long v = r64(b, s + 8);
                if (v >= boundary) put64(b, s + 8, v + delta);
            }
        }
    }

    private static byte[] data(int kind, byte[] payload) throws IOException {
        return box("data", u32(kind), u32(0), payload);
    }

    private static void item(ByteArrayOutputStream ilst, String name, String value) throws IOException {
        if (has(value)) ilst.write(box(name, data(1, value.trim().getBytes(StandardCharsets.UTF_8))));
    }

    private static byte[] meta(Tags t) throws IOException {
        ByteArrayOutputStream l = new ByteArrayOutputStream();
        item(l, "\u00a9nam", t.title);
        item(l, "\u00a9ART", t.artist);
        item(l, "aART", t.albumArtist);
        item(l, "\u00a9alb", t.album);
        item(l, "\u00a9day", t.year);
        item(l, "\u00a9gen", t.genre);
        if (t.track > 0)
            l.write(box("trkn", data(0, new byte[]{0, 0, (byte) (t.track >> 8), (byte) t.track,
                    (byte) (t.trackTotal >> 8), (byte) t.trackTotal, 0, 0})));
        if (t.disc > 0) l.write(box("disk", data(0, new byte[]{0, 0, (byte) (t.disc >> 8), (byte) t.disc, 0, 0})));
        if (t.coverJpeg != null && t.coverJpeg.length > 0) l.write(box("covr", data(13, t.coverJpeg)));
        byte[] hdlr = box("hdlr", new byte[8], "mdirappl".getBytes(StandardCharsets.ISO_8859_1), new byte[9]);
        return box("meta", new byte[4], hdlr, box("ilst", l.toByteArray()));
    }
}
