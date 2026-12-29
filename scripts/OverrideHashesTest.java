package com.tungsten.fclcore.mod;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Standalone host test, using a real SC mrpack. */
public final class OverrideHashesTest {
    public static void main(String[] args) throws Exception {
        OverrideHashes hashes = new OverrideHashes();
        if (!hashes.read("/overrides", "same", () -> "a").equals("a") ||
                !hashes.read("/client-overrides", "same", () -> "b").equals("b"))
            throw new AssertionError("Different roots");
        for (int i = 0; i < 2; i++) {
            try {
                hashes.read("/overrides", "failed", () -> { throw new IOException("stop"); });
                throw new AssertionError("I/O failure must reach both callers");
            } catch (IOException e) {
                if (!"stop".equals(e.getMessage())) throw e;
            }
        }
        if (!new OverrideHashes().read("/overrides", "failed", () -> "ok").equals("ok"))
            throw new AssertionError("Leaked across retries");

        AtomicInteger reads = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(4);
        try (ZipFile zip = new ZipFile(args[0])) {
            var files = zip.stream().filter(e -> !e.isDirectory() && e.getName().startsWith("overrides/")).toList();
            var results = new ArrayList<Future<String>>();
            for (ZipEntry entry : files) {
                String relative = entry.getName().substring("overrides/".length());
                for (int i = 0; i < 2; i++) {
                    results.add(workers.submit(() -> hashes.read("/overrides", relative, () -> {
                        reads.incrementAndGet();
                        try (InputStream in = zip.getInputStream(entry)) {
                            var digest = MessageDigest.getInstance("SHA-1");
                            byte[] buffer = new byte[8192];
                            for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
                            return HexFormat.of().formatHex(digest.digest());
                        }
                    })));
                }
            }
            for (int i = 0; i < results.size(); i += 2) {
                String a = results.get(i).get();
                if (a.length() != 40 || !a.equals(results.get(i + 1).get())) throw new AssertionError("result");
            }
            if (reads.get() != files.size()) throw new AssertionError("duplicate read");
            System.out.println(results.size() + " requests, " + reads + " inflations, scopes and error forwarding OK");
        } finally {
            workers.shutdownNow();
        }
    }
}
