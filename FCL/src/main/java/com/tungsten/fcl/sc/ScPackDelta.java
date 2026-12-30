package com.tungsten.fcl.sc;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

/**
 * Copy unchanged raw ZIP records (including their local headers) from the preceding
 * archive. Only metadata and gaps travel over the network. The central directory
 * is a hint, never a source of filesystem paths or proof of integrity.
 * Accept a new file only after matching the digest of the complete release.
 */
public final class ScPackDelta {
    private static final int MAX_DIRECTORY = 12 * 1024 * 1024;
    private static final int MAX_RECORDS = 120_000;
    private static final int MAX_RANGES = 18;
    private static final int MAX_NESTED_SIZE = 160 * 1024 * 1024;
    private static final int FOOTER = 98; // classic EOCD with optional fixed Zip64 footer, no comment

    private ScPackDelta() {}

    public interface Source {
        void read(int offset, int length, OutputStream sink) throws IOException;
    }

    private static void check(boolean ok) throws IOException {
        if (!ok) throw new IOException("Unsupported archive, using full download");
    }

    private static int directoryOffset(byte[] footer, int length) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN);
        int p = FOOTER - 22;
        check(b.getInt(p) == 0x06054b50 && b.getInt(p + 4) == 0 && b.getShort(p + 20) == 0);
        int pos = b.getInt(p + 16);
        check(pos > 0 && pos <= length - FOOTER && length - pos <= MAX_DIRECTORY);
        return pos;
    }

    private static final class Records {
        final int[] offsets, lengths;
        final long[] keys;
        ScMenuRecord screens;
        int menuIndex = -1, menuHeader, menuSize;
        int uiIndex = -1, uiHeader, uiSize;
        String uiName;

        Records(byte[] tail, int size, int base) throws IOException {
            ByteBuffer b = ByteBuffer.wrap(tail, 0, size).order(ByteOrder.LITTLE_ENDIAN);
            int end = size - 22;
            int n = b.getShort(end + 10) & 0xffff;
            if (n == 65535) {
                end -= 76;
                check(end > 0 && b.getInt(end) == 0x06064b50 && b.getLong(end + 4) == 44
                        && b.getLong(end + 48) == base && b.getLong(end + 32) <= MAX_RECORDS);
                n = (int) b.getLong(end + 32);
            }
            check(n > 0 && n <= MAX_RECORDS && n <= end / 46);
            offsets = new int[n];
            lengths = new int[n];
            keys = new long[n];
            int p = 0;
            for (int i = 0; i < n; i++) {
                check(p <= end - 46 && b.getInt(p) == 0x02014b50);
                int nameEnd = p + 46 + (b.getShort(p + 28) & 0xffff);
                int next = nameEnd + (b.getShort(p + 30) & 0xffff) + (b.getShort(p + 32) & 0xffff);
                check(next <= end);
                // A fast in-memory lookup on name, flags, timestamp, sizes and CRC. A collision
                // can only cause fallback: full SHA-256/512 is checked before promotion.
                long key = 1;
                for (int k = p + 8; k < p + 28; k++) key = 31 * key + tail[k];
                for (int k = p + 46; k < nameEnd; k++) key = 31 * key + tail[k];
                keys[i] = key;
                // Only small outer and interface catalogs need the legacy PNG index.
                if (n <= 16384 && ScMenuRecord.eligible(tail, p + 46, nameEnd)) {
                    if (screens == null) screens = new ScMenuRecord(n);
                    screens.index(i, tail, b, p, nameEnd);
                }
                int nameSize = nameEnd - p - 46;
                if (b.getShort(p + 10) == 0 && (b.getShort(p + 8) & 9) == 0
                        && nameSize >= 36 && nameSize <= 80 && tail[p + 46] == 'o'
                        && b.getInt(p + 20) == b.getInt(p + 24) && b.getInt(p + 24) >= 1024 * 1024) {
                    String name = new String(tail, p + 46, nameSize, java.nio.charset.StandardCharsets.US_ASCII);
                    if (name.matches("overrides/mods/sc-menus-cliente-[0-9]+[.][0-9]+[.][0-9]+[.]jar")) {
                        check(menuIndex == -1);
                        menuIndex = i;
                        menuHeader = 30 + nameSize;
                        menuSize = b.getInt(p + 24);
                    } else if (name.equals("overrides/resourcepacks/Cobblemon Interface Modded v1.9.4.zip")
                            || name.equals("overrides/resourcepacks/Cobblemon Interface v1.6.0.zip")) {
                        // PRO also has an empty placeholder for Modded, skipped by the size test.
                        check(uiIndex == -1);
                        uiIndex = i;
                        uiHeader = 30 + nameSize;
                        uiSize = b.getInt(p + 24);
                        uiName = name.substring("overrides/resourcepacks/".length());
                    }
                }
                int start = b.getInt(p + 42);
                check(start < base && (i == 0 ? start == 0 : start > offsets[i-1]));
                offsets[i] = start;
                if (i > 0) lengths[i-1] = start - offsets[i-1];
                p = next;
            }
            check(p == end);
            lengths[n-1] = base - offsets[n-1];
        }

        // Bounded open addressing, primitive arrays to avoid a per-file object graph on phones.
        int[] match(Records old) {
            int[] table = new int[Integer.highestOneBit(old.keys.length) * 4];
            int mask = table.length - 1;
            for (int i = 0; i < old.keys.length; i++) {
                int slot = Long.hashCode(old.keys[i]);
                for (int j = 0; j < 32; j++) {
                    int k = (slot+j)&mask;
                    if (table[k] == 0) {
                        table[k] = i + 1;
                        break;
                    }
                }
            }
            int[] reuse = new int[keys.length];
            Arrays.fill(reuse, -1);
            for (int i = 0; i < keys.length; i++) {
                int slot = Long.hashCode(keys[i]);
                for (int j = 0; j < 32; j++) {
                    int k = table[(slot+j)&mask] - 1;
                    if (k < 0) break;
                    if (old.keys[k] == keys[i] && old.lengths[k] == lengths[i]) {
                        reuse[i] = old.offsets[k];
                        break;
                    }
                }
            }
            if (screens != null) screens.match(old.screens, old.offsets, reuse, table);
            return reuse;
        }
    }

    private static void read(Source remote, int offset, int size, byte[] bytes) throws IOException {
        check(size <= bytes.length);
        var out = new OutputStream() {
            int position;
            @Override public void write(int value) throws IOException {
                check(position < size);
                bytes[position++] = (byte) value;
            }
            @Override public void write(byte[] data, int start, int count) throws IOException {
                check(count <= size - position);
                System.arraycopy(data, start, bytes, position, count);
                position += count;
            }
        };
        remote.read(offset, size, out);
        check(out.position == size);
    }

    // A resource pack can have 75,000 entries and a 9 MiB directory. The previous
    // directory only provides match hints. Records owns its primitive arrays and
    // never retains the input bytes, so the new directory can reuse that space.
    private static final class Update {
        final byte[] tail;
        final int tailSize;
        final Records next;
        final int[] reuse;

        Update(RandomAccessFile local, Source remote, int length, Runnable cancel,
               int maxTail, boolean crossProfile) throws IOException {
            long fileLength = local.length();
            check(fileLength > FOOTER && fileLength < Integer.MAX_VALUE && length > FOOTER);
            int oldLength = (int) fileLength;
            byte[] footer = new byte[FOOTER];
            local.seek(oldLength - FOOTER);
            local.readFully(footer);
            int previous = directoryOffset(footer, oldLength);
            cancel.run();
            read(remote, length - FOOTER, FOOTER, footer);
            int offset = directoryOffset(footer, length);
            tailSize = length - offset;
            check(tailSize <= maxTail);
            int oldSize = oldLength - previous;
            tail = new byte[Math.max(oldSize, tailSize)];
            local.seek(previous);
            local.readFully(tail, 0, oldSize);
            Records old = new Records(tail, oldSize, previous);
            cancel.run();
            read(remote, offset, tailSize, tail);
            next = new Records(tail, tailSize, offset);
            check(!crossProfile || (old.screens != null && next.screens != null));
            reuse = plan(next, old, length, offset);
        }
    }

    private static int[] plan(Records next, Records old, int length, int offset) throws IOException {
        int[] reuse = next.match(old);
        // When changed entries are scattered, keep the largest local islands and join
        // the cheaper gaps. Cap both network requests and total network bytes.
        int[] gaps = new int[reuse.length];
        int count = 0;
        int previous = -1;
        for (int i = 0; i < reuse.length; i++) {
            if (reuse[i] >= 0) continue;
            if (previous >= 0 && previous + 1 < i)
                gaps[count++] = next.offsets[i] - next.offsets[previous] - next.lengths[previous];
            previous = i;
        }
        int threshold = 32767;
        int ties = 0;
        if (count >= MAX_RANGES) {
            Arrays.sort(gaps, 0, count);
            threshold = Math.max(threshold, gaps[count - MAX_RANGES]);
            for (int i = count - MAX_RANGES; i >= 0 && gaps[i] == threshold; i--) ties++;
        }
        previous = -1;
        for (int i = 0; i < reuse.length; i++) {
            if (reuse[i] >= 0) continue;
            if (previous >= 0 && previous + 1 < i) {
                int gap = next.offsets[i] - next.offsets[previous] - next.lengths[previous];
                if (gap <= 32767 || gap < threshold || (gap == threshold && ties-- > 0))
                    Arrays.fill(reuse, previous+1, i, -1);
            }
            previous = i;
        }
        int ranges = 0, network = length - offset;
        for (int i = 0; i < reuse.length; i++) {
            if (reuse[i] >= 0) continue;
            network += next.lengths[i];
            if (i == 0 || reuse[i-1] >= 0) ranges++;
        }
        check(ranges <= MAX_RANGES && network < length * 0.78);
        return reuse;
    }

    // At most one level: a stored menu mod and an interface pack. Only files
    // supplied by the launcher are read. No archive name becomes a filesystem path.
    private static void writeRecords(RandomAccessFile source, Records next, int[] reuse, Source remote,
                                     OutputStream out, byte[] block, Runnable cancel,
                                     File installedMenu, File installedUi) throws IOException {
        int menu = installedMenu == null ? -1 : next.menuIndex;
        int ui = installedUi != null && (installedUi.getName().equals("Cobblemon Interface Modded v1.9.4.zip")
                || installedUi.getName().equals("Cobblemon Interface v1.6.0.zip")) ? next.uiIndex : -1;
        for (int i = 0; i < reuse.length;) {
            cancel.run();
            int first = i++;
            int count = next.lengths[first];
            if (reuse[first] >= 0 && next.screens != null && next.screens.converts(first)) {
                source.seek(reuse[first]);
                next.screens.expand(first, source, count, out, block, cancel);
                continue;
            }
            if ((first == menu || first == ui) && reuse[first] < 0) {
                int start = next.offsets[first];
                int length = first == menu ? next.menuSize : next.uiSize;
                int header = first == menu ? next.menuHeader : next.uiHeader;
                File installed = first == menu ? installedMenu : installedUi;
                if (count - length == header && length <= MAX_NESTED_SIZE
                        && writeNested(installed, remote, start, header, length, out, block, cancel,
                            first == ui && !installed.getName().equals(next.uiName))) continue;
            }
            while (i < reuse.length && i != menu && i != ui
                    && (reuse[first] < 0 ? reuse[i] < 0 :
                        (next.screens == null || !next.screens.converts(i)) && reuse[i] == reuse[first] + count))
                count += next.lengths[i++];
            if (reuse[first] < 0) {
                remote.read(next.offsets[first], count, out);
            } else {
                source.seek(reuse[first]);
                while (count > 0) {
                    cancel.run();
                    int n = Math.min(count, block.length);
                    source.readFully(block, 0, n);
                    out.write(block, 0, n);
                    count -= n;
                }
            }
        }
    }

    private static boolean writeNested(File file, Source remote, int start, int header, int length,
                                     OutputStream out, byte[] block, Runnable cancel,
                                     boolean crossProfile) throws IOException {
        boolean started = false;
        try (RandomAccessFile local = new RandomAccessFile(file, "r")) {
            if (local.length() > MAX_NESTED_SIZE) return false;
            Source member = (pos, n, sink) -> {
                check(pos >= 0 && n > 0 && pos <= length - n);
                remote.read(start + header + pos, n, sink);
            };
            Update update = new Update(local, member, length, cancel, 2 * 1024 * 1024, crossProfile);
            cancel.run();
            started = true;
            remote.read(start, header, out);
            writeRecords(local, update.next, update.reuse, member, out, block, cancel, null, null);
            out.write(update.tail, 0, update.tailSize);
            return true;
        } catch (IOException e) {
            cancel.run();
            // An absent or incompatible archive must not force a full pack transfer.
            if (!started) return false;
            throw e;
        }
    }

    /** Destination must be a fresh temporary sibling. Caller owns the final atomic rename. */
    public static long build(File base, File dest, long expectedSize, String expectedHex,
                             Source remote, Runnable checkCancellation) throws IOException {
        return build(base, dest, expectedSize, expectedHex, remote, checkCancellation, null);
    }

    public static long build(File base, File dest, long expectedSize, String expectedHex,
                             Source upstream, Runnable checkCancellation, File installedMenu) throws IOException {
        return build(base, dest, expectedSize, expectedHex, upstream, checkCancellation, installedMenu, null);
    }

    public static long build(File base, File dest, long expectedSize, String expectedHex,
                             Source upstream, Runnable checkCancellation, File installedMenu, File installedUi) throws IOException {
        long[] transferred = {0};
        Source remote = (offset, size, out) -> {
            upstream.read(offset, size, out);
            transferred[0] += size;
        };
        check(expectedSize > 1_048_576 && expectedSize < Integer.MAX_VALUE);
        check(expectedHex.matches("[0-9a-f]{64}|[0-9a-f]{128}"));
        int length = (int) expectedSize;
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(expectedHex.length() == 64 ? "SHA-256" : "SHA-512");
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException(ex);
        }
        try (RandomAccessFile source = new RandomAccessFile(base, "r")) {
            Update update = new Update(source, remote, length, checkCancellation, MAX_DIRECTORY, false);
            check(dest.createNewFile());
            boolean complete = false;
            try {
                try (var out = new DigestOutputStream(new BufferedOutputStream(new FileOutputStream(dest), 128 * 1024), digest)) {
                    byte[] block = new byte[128 * 1024];
                    writeRecords(source, update.next, update.reuse, remote, out, block, checkCancellation, installedMenu, installedUi);
                    out.write(update.tail, 0, update.tailSize);
                }
                checkCancellation.run();
                check(dest.length() == length);
                byte[] sum = digest.digest();
                for (int i = 0; i < sum.length; i++)
                    check((sum[i] & 255) == Integer.parseInt(expectedHex.substring(2*i, 2*i+2), 16));
                complete = true;
                return transferred[0];
            } finally {
                if (!complete) dest.delete();
            }
        }
    }
}
