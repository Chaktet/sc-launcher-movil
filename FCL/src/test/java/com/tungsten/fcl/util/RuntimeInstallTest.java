package com.tungsten.fcl.util;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class RuntimeInstallTest {
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    private static boolean current(File dir) throws IOException {
        return RuntimeUtils.isLatest(dir.getPath(), "/sc-runtime-test");
    }

    private static void version(File dir, String value) throws IOException {
        Files.write(new File(dir, "version").toPath(), value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test public void interruptedInstallIsNotCurrentEvenWithVersionFile() throws IOException {
        for (String name : new String[]{"jna", "java/jre21", "caciocavallo", "caciocavallo17"}) {
            File dir = new File(temp.getRoot(), name);
            assertFalse(current(dir));
            File marker = RuntimeUtils.beginInstall(dir.getPath());
            assertEquals(dir.getParentFile(), marker.getParentFile());
            version(dir, "100");
            assertFalse(current(dir));
            RuntimeUtils.finishInstall(marker);
            assertTrue(current(dir));
            for (String partial : new String[]{"", "0", "10", "100x", "101"}) {
                version(dir, partial);
                assertFalse(current(dir));
            }
        }
    }

    @Test public void lwjglChildrenShareOneCommitPoint() throws IOException {
        File parent = new File(temp.getRoot(), "lwjgl");
        File marker = RuntimeUtils.beginInstall(parent.getPath());
        File first = new File(parent, "3.3.3"), second = new File(parent, "3.4.1");
        for (File dir : new File[]{first, second}) {
            assertTrue(dir.mkdir());
            version(dir, "100");
            assertFalse(current(dir));
        }
        RuntimeUtils.finishInstall(marker);
        assertTrue(current(first));
        assertTrue(current(second));
    }

    @Test public void markerFailureLeavesThePreviousFolderInPlace() throws IOException {
        File dir = temp.newFolder("jna");
        version(dir, "100");
        assertTrue(RuntimeUtils.pending(dir).mkdir());
        try {
            RuntimeUtils.beginInstall(dir.getPath());
            fail("The marker was unavailable");
        } catch (IOException expected) {
            assertTrue(new File(dir, "version").isFile());
            assertFalse(current(dir));
        }
    }
    @Test public void importJoinsTheRunningInstallAndSkipsFinishedWork() throws Exception {
        File target = new File(temp.getRoot(), "jna");
        File other = new File(temp.getRoot(), "java/jre21");
        CountDownLatch opened = new CountDownLatch(1), importStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<?> first = pool.submit(() -> {
                RuntimeUtils.installOnce(target.getPath(), "/sc-runtime-test", () -> {
                    writes.incrementAndGet();
                    version(target, "100");
                    opened.countDown();
                    await(release);
                });
                return null;
            });
            assertTrue(opened.await(10, TimeUnit.SECONDS));
            Future<?> second = pool.submit(() -> {
                importStarted.countDown();
                RuntimeUtils.installOnce(target.getPath(), "/sc-runtime-test", () -> {
                    writes.incrementAndGet();
                    fail("second writer");
                });
                return null;
            });
            assertTrue(importStarted.await(10, TimeUnit.SECONDS));
            pool.submit(() -> {
                RuntimeUtils.installOnce(other.getPath(), "/sc-runtime-test", () -> version(other, "100"));
                return null;
            }).get(5, TimeUnit.SECONDS);
            assertTrue(current(other));
            assertFalse(current(target));
            assertFalse(second.isDone());
            release.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertEquals(1, writes.get());
            assertTrue(current(target));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(12, TimeUnit.SECONDS)) throw new IOException("timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @Test public void failedOwnerReleasesItsTurnAndMarkerCanBeReused() throws Exception {
        File dir = new File(temp.getRoot(), "caciocavallo");
        try {
            RuntimeUtils.installOnce(dir.getPath(), "/sc-runtime-test", () -> {
                version(dir, "100");
                throw new IOException("interrupted");
            });
            fail("interruption not propagated");
        } catch (IOException e) {
            assertEquals("interrupted", e.getMessage());
        }
        assertFalse(current(dir));
        assertTrue(RuntimeUtils.pending(dir).isFile());
        RuntimeUtils.installOnce(dir.getPath(), "/sc-runtime-test", () -> {
            assertFalse(new File(dir, "version").exists());
            version(dir, "100");
        });
        assertTrue(current(dir));
        assertFalse(RuntimeUtils.pending(dir).exists());
    }
}
