package com.tungsten.fcl.sc;

import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * One-time bridge from previously deflated screens to the stored PNG records shared by all
 * profiles. Offset hints and names never become disk paths. The final archive digest is mandatory.
 */
final class ScMenuRecord {
    private static final int MAX = 4 * 1024 * 1024;
    private static final byte[] MENU = "overrides/config/fancymenu/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ASSETS = "assets/".getBytes(StandardCharsets.US_ASCII);
    private final long[] keys;
    private final int[] packed, crc, time;
    private final short[] headers;
    private boolean hasSource, hasTarget;

    ScMenuRecord(int count) {
        keys = new long[count];
        packed = new int[count];
        crc = new int[count];
        time = new int[count];
        headers = new short[count];
    }

    static boolean eligible(byte[] tail, int start, int end) {
        int length = end - start;
        if (length < ASSETS.length + 5 || length > 512 || tail[end - 4] != '.' ||
                tail[end - 3] != 'p' || tail[end - 2] != 'n' || tail[end - 1] != 'g') return false;
        byte[] prefix = tail[start] == 'a' ? ASSETS : MENU;
        if (length < prefix.length + 5) return false;
        for (int i = 0; i < prefix.length; i++) if (tail[start+i] != prefix[i]) return false;
        return true;
    }

    void index(int i, byte[] tail, ByteBuffer b, int p, int end) {
        int method = b.getShort(p + 10), flags = b.getShort(p + 8);
        int size = b.getInt(p + 20), raw = b.getInt(p + 24);
        if (raw <= 0 || raw > MAX || size <= 0 || size > MAX) return;
        if (method == 8 && (flags & ~0x808) == 0) {
            packed[i] = size;
            hasSource = true;
        } else if (method == 0 && raw == size && flags == 0x800 &&
                b.getShort(p + 6) == 20 && b.getShort(p + 30) == 0) {
            headers[i] = (short) (30 + end - (p + 46));
            time[i] = b.getInt(p + 12);
            hasTarget = true;
        } else return;
        crc[i] = b.getInt(p + 16);
        long key = 31L * raw + crc[i];
        for (int n = p + 46; n < end; n++) key = key * 31 + tail[n];
        keys[i] = key;
    }

    // Reuse the normal lookup table only for records we could not already copy byte-for-byte.
    void match(ScMenuRecord old, int[] offsets, int[] reuse, int[] table) {
        if (!hasTarget || old == null || !old.hasSource) return;
        Arrays.fill(table, 0);
        int mask = table.length - 1;
        for (int i = 0; i < old.keys.length; i++) {
            if (old.packed[i] == 0) continue;
            int slot = Long.hashCode(old.keys[i]);
            for (int j = 0; j < 32; j++) {
                int k = (slot + j) & mask;
                if (table[k] == 0) {
                    table[k] = i + 1;
                    break;
                }
            }
        }
        for (int i = 0; i < keys.length; i++) {
            if (reuse[i] >= 0 || headers[i] == 0) continue;
            int slot = Long.hashCode(keys[i]);
            for (int j = 0; j < 32; j++) {
                int k = table[(slot + j) & mask] - 1;
                if (k < 0) break;
                if (old.keys[k] == keys[i] && old.crc[k] == crc[i]) {
                    packed[i] = old.packed[k];
                    reuse[i] = offsets[k];
                    break;
                }
            }
        }
    }

    boolean converts(int i) {
        return headers[i] > 0 && packed[i] > 0;
    }

    void expand(int i, RandomAccessFile old, int length, OutputStream out,
                byte[] buffer, Runnable cancel) throws IOException {
        int header = headers[i], raw = length - header, left = packed[i];
        if (raw <= 0 || raw > MAX) throw new IOException("Invalid screen size");
        old.readFully(buffer, 0, header);
        ByteBuffer b = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN);
        int flags = b.getShort(6), extra = b.getShort(28) & 65535;
        if (b.getInt(0) != 0x04034b50 || (flags & ~0x808) != 0 || b.getShort(8) != 8
                || b.getShort(26) != header - 30 || extra > 4096 || old.skipBytes(extra) != extra
                || ((flags & 8) == 0 && (b.getInt(18) != left || b.getInt(22) != raw || b.getInt(14) != crc[i])))
            throw new IOException("Unexpected local screen header");
        // zipio's canonical stored record has no extra fields or data descriptor.
        b.putShort(4, (short) 20).putShort(6, (short) 0x800).putShort(8, (short) 0);
        b.putInt(10, time[i]).putInt(14, crc[i]).putInt(18, raw).putInt(22, raw).putShort(28, (short) 0);
        out.write(buffer, 0, header);

        // Reuse the caller's bounded buffer, half for input and half for output.
        int half = buffer.length / 2;
        Inflater inflater = new Inflater(true);
        boolean padded = false;
        try {
            while (!inflater.finished()) {
                cancel.run();
                if (inflater.needsInput()) {
                    if (left > 0) {
                        int n = Math.min(half, left);
                        old.readFully(buffer, 0, n);
                        inflater.setInput(buffer, 0, n);
                        left -= n;
                    } else {
                        if (padded) throw new IOException("Truncated screen");
                        padded = true;
                        buffer[0] = 0; // raw zlib may need one extra byte
                        inflater.setInput(buffer, 0, 1);
                    }
                }
                int n = inflater.inflate(buffer, half, half);
                if (n > raw || (n == 0 && !inflater.finished() && !inflater.needsInput()))
                    throw new IOException("Invalid deflated screen");
                out.write(buffer, half, n);
                raw -= n;
            }
            if (raw != 0 || left != 0 || (!padded && inflater.getRemaining() != 0))
                throw new IOException("Incomplete screen record");
        } catch (DataFormatException e) {
            throw new IOException("Damaged cached screen", e);
        } finally {
            inflater.end();
        }
    }
}
