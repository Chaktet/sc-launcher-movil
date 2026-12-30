package com.tungsten.fcl.sc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Avoid building a directory tree for every entry in a large mod just to read its descriptor. */
public final class ScFabricJar {
    private static final String MANIFEST = "fabric.mod.json";
    private static final int LIMIT = 128 * 1024;

    private ScFabricJar() {}

    /** No extraction or cache. Unsupported jars go back to the original loader. */
    public static String read(Path file) {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            ZipEntry entry = zip.getEntry(MANIFEST);
            if (entry == null || !MANIFEST.equals(entry.getName()) || entry.isDirectory()
                    || entry.getSize() <= 0 || entry.getSize() > LIMIT
                    || entry.getCompressedSize() < 0 || entry.getCompressedSize() > LIMIT * 2L) {
                return null;
            }
            byte[] data = new byte[(int) entry.getSize()];
            try (InputStream stream = zip.getInputStream(entry)) {
                int offset = 0;
                while (offset < data.length) {
                    int n = stream.read(data, offset, data.length - offset);
                    if (n <= 0) return null;
                    offset += n;
                }
                if (stream.read() != -1) return null;
            }
            CRC32 crc = new CRC32();
            crc.update(data);
            if (crc.getValue() != entry.getCrc()) return null;
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
