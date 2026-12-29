package com.tungsten.fcl.util;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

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
}
