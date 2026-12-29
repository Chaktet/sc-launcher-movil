package com.tungsten.fcl.util;

import android.content.Context;
import android.system.Os;

import com.tungsten.fcl.R;
import com.tungsten.fclauncher.FCLauncher;
import com.tungsten.fclauncher.utils.Architecture;
import com.tungsten.fclcore.util.Logging;
import com.tungsten.fclcore.util.Pack200Utils;
import com.tungsten.fclcore.util.io.FileUtils;
import com.tungsten.fclcore.util.io.IOUtils;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

public class RuntimeUtils {

    /**
     * 安装进度回调，回调运行在后台线程，实现方需自行切换到主线程刷新 UI。
     */
    public interface InstallListener {

        /**
         * 正在处理的文件（相对路径、压缩包内条目名等）。
         */
        void onUpdate(String detail);

        /**
         * 进入某个阶段，参数为 R.string 资源 id。
         */
        void onStage(int resId);
    }

    // The activity alias for a pack import can open a second splash while the first
    // is unpacking. Only the fixed app-private component paths ever enter this map.
    private static final ConcurrentHashMap<String, Object> COMPONENTS = new ConcurrentHashMap<>();

    interface Extract { void run() throws IOException; }

    static void installOnce(String target, String source, Extract work) throws IOException {
        synchronized (COMPONENTS.computeIfAbsent(target, ignored -> new Object())) {
            // A previous activity may have finished while this worker was waiting.
            if (isComponentCurrent(target, source)) return;
            File marker = beginInstall(target);
            work.run();
            finishInstall(marker);
        }
    }

    public static boolean isComponentCurrent(String target, String source) throws IOException {
        if (source.equals("/assets/app_runtime/lwjgl")) {
            return isLatest(target + "/3.3.3", source + "/3.3.3")
                    && isLatest(target + "/3.4.1", source + "/3.4.1");
        }
        return isLatest(target, source);
    }

    public static boolean isLatest(String targetDir, String srcDir) throws IOException {
        File dir = new File(targetDir);
        File targetFile = new File(dir, "version");
        try (InputStream stream = RuntimeUtils.class.getResourceAsStream(srcDir + "/version")) {
            if (stream == null) return true;
            if (!targetFile.isFile() || pending(dir).exists()) return false;
            // LWJGL has two versioned children, replaced in a single installation.
            if (dir.getParentFile() != null && "lwjgl".equals(dir.getParentFile().getName()) &&
                    pending(dir.getParentFile()).exists()) return false;
            long version = Long.parseLong(IOUtils.readFullyAsString(stream).trim());
            try {
                return Long.parseLong(FileUtils.readText(targetFile).trim()) == version;
            } catch (NumberFormatException incompleteVersion) {
                return false;
            }
        }
    }

    // Some components copy their version before their last file. Keep the marker outside
    // the directory replaced by the installer, including across a process interruption.
    static File pending(File dir) {
        return new File(dir.getParentFile(), ".sc-installing-" + dir.getName());
    }

    static File beginInstall(String targetDir) throws IOException {
        File dir = new File(targetDir);
        File parent = dir.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())) {
            throw new IOException("Cannot prepare the runtime folder");
        }
        File marker = pending(dir);
        if (!marker.createNewFile() && !marker.isFile()) throw new IOException("Cannot mark runtime installation");
        FileUtils.deleteDirectory(dir);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("Cannot create the runtime folder");
        return marker;
    }

    static void finishInstall(File marker) throws IOException {
        if (!marker.delete()) throw new IOException("Cannot confirm runtime installation");
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void install(Context context, String targetDir, String srcDir) throws IOException {
        install(context, targetDir, srcDir, null);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void install(Context context, String targetDir, String srcDir, InstallListener listener) throws IOException {
        installOnce(targetDir, "/assets/" + srcDir, () -> {
            copyAssets(context, srcDir, targetDir, listener);
        });
    }

    public static void installJna(Context context, String targetDir, String srcDir) throws IOException {
        installJna(context, targetDir, srcDir, null);
    }

    public static void installJna(Context context, String targetDir, String srcDir, InstallListener listener) throws IOException {
        installOnce(targetDir, "/assets/" + srcDir, () -> {
            // assets 按 <版本>/natives/<abi>/libjnidispatch.so 分架构存放，
            // 将当前架构的 so 复制到 <版本>/ 下，得到运行时加载所需的 libjnidispatch.so 结构
            String abi = Architecture.archAsStringAndroid(Architecture.getDeviceArchitecture());
            for (String version : context.getAssets().list(srcDir)) {
                String nativesDir = srcDir + "/" + version + "/natives/" + abi;
                if (context.getAssets().list(nativesDir).length > 0) {
                    copyAssets(context, nativesDir, targetDir + "/" + version, listener);
                }
            }
            copyAssets(context, srcDir + "/version", targetDir + "/version", listener);
        });
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void installJava(Context context, String targetDir, String srcDir) throws IOException {
        installJava(context, targetDir, srcDir, null);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void installJava(Context context, String targetDir, String srcDir, InstallListener listener) throws IOException {
        installOnce(targetDir, "/assets/" + srcDir, () -> {
            String universalPath = srcDir + "/universal.tar.xz";
            String archName = "bin-" + Architecture.archAsString(Architecture.getDeviceArchitecture()) + ".tar.xz";
            String archPath = srcDir + "/" + archName;
            String version;
            try (InputStream in = RuntimeUtils.class.getResourceAsStream("/assets/" + srcDir + "/version")) {
                if (in == null) throw new IOException("Missing Java version");
                version = IOUtils.readFullyAsString(in);
            }
            if (listener != null) {
                listener.onUpdate("universal.tar.xz");
            }
            uncompressTarXZ(context.getAssets().open(universalPath), new File(targetDir), listener);
            if (listener != null) {
                listener.onUpdate(archName);
            }
            uncompressTarXZ(context.getAssets().open(archPath), new File(targetDir), listener);
            if (listener != null) {
                listener.onStage(R.string.splash_runtime_patching);
            }
            patchJava(context, targetDir);
            FileUtils.writeText(new File(targetDir + "/version"), version);
        });
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void copyAssets(Context context, String src, String dest) throws IOException {
        copyAssets(context, src, dest, null);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void copyAssets(Context context, String src, String dest, InstallListener listener) throws IOException {
        int total = countAssetFiles(context, src);
        AtomicInteger done = new AtomicInteger();
        copyAssetsInternal(context, src, dest, src, total, done, listener);
    }

    private static int countAssetFiles(Context context, String path) throws IOException {
        String[] fileNames = context.getAssets().list(path);
        if (fileNames == null || fileNames.length == 0) {
            return 1;
        }
        int count = 0;
        for (String fileName : fileNames) {
            count += countAssetFiles(context, path.isEmpty() ? fileName : path + "/" + fileName);
        }
        return count;
    }

    private static void copyAssetsInternal(Context context, String src, String dest, String root, int total, AtomicInteger done, InstallListener listener) throws IOException {
        String[] fileNames = context.getAssets().list(src);
        if (fileNames != null && fileNames.length > 0) {
            File file = new File(dest);
            if (!file.exists())
                file.mkdirs();
            for (String fileName : fileNames) {
                copyAssetsInternal(context,
                        src.isEmpty() ? fileName : src + "/" + fileName,
                        dest + File.separator + fileName, root, total, done, listener);
            }
        } else {
            if (listener != null) {
                // 单文件直接复制时（src == root），相对路径取文件名
                String relative = src.equals(root) ? new File(src).getName() : src.substring(root.length() + 1);
                listener.onUpdate(relative + " (" + done.incrementAndGet() + "/" + total + ")");
            }
            String shared = ".sc-shared";
            if (src.endsWith(shared)) {
                // Only resolve the two aliases emitted by the split-APK builder. Never
                // interpret asset contents as a destination or a filesystem path.
                if (!dest.endsWith(shared)) throw new IOException("Unexpected shared asset target");
                if (src.matches("app_runtime/lwjgl/3\\.4\\.1/natives/[a-zA-Z0-9_-]+/libshaderc\\.so\\.sc-shared")) {
                    src = src.replace("/3.4.1/", "/3.3.3/");
                } else if (src.matches("app_runtime/jna/5\\.18\\.0/natives/[a-zA-Z0-9_-]+/libjnidispatch\\.so\\.sc-shared")) {
                    src = src.replace("/5.18.0/", "/5.17.0/");
                } else {
                    throw new IOException("Unknown shared native");
                }
                src = src.substring(0, src.length() - shared.length());
                dest = dest.substring(0, dest.length() - shared.length());
            }
            try (InputStream is = context.getAssets().open(src); FileOutputStream fos = new FileOutputStream(dest)) {
                byte[] buffer = new byte[32768];
                int byteCount;
                while ((byteCount = is.read(buffer)) != -1) {
                    fos.write(buffer, 0, byteCount);
                }
            }
        }
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void uncompressTarXZ(final InputStream tarFileInputStream, final File dest) throws IOException {
        uncompressTarXZ(tarFileInputStream, dest, null);
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void uncompressTarXZ(final InputStream tarFileInputStream, final File dest, final InstallListener listener) throws IOException {
        dest.mkdirs();
        // The caller is on Dispatchers.IO. Throttle notifications, never extraction.
        try (InputStream source = tarFileInputStream;
             TarArchiveInputStream tarIn = new TarArchiveInputStream(new XZCompressorInputStream(source))) {
            byte[] buffer = new byte[32768];
            TarArchiveEntry tarEntry;
            while ((tarEntry = tarIn.getNextTarEntry()) != null) {
                if (listener != null && !tarEntry.isDirectory()) listener.onUpdate(tarEntry.getName());
                File destPath = new File(dest, tarEntry.getName());
                if (tarEntry.isSymbolicLink()) {
                    Objects.requireNonNull(destPath.getParentFile()).mkdirs();
                    try {
                        Os.symlink(tarEntry.getLinkName().replace("..", dest.getAbsolutePath()), new File(dest, tarEntry.getName()).getAbsolutePath());
                    } catch (Throwable e) {
                        Logging.LOG.log(Level.WARNING, e.getMessage());
                    }
                } else if (tarEntry.isDirectory()) {
                    destPath.mkdirs();
                    destPath.setExecutable(true);
                } else if (!destPath.exists() || destPath.length() != tarEntry.getSize()) {
                    Objects.requireNonNull(destPath.getParentFile()).mkdirs();
                    try (FileOutputStream os = new FileOutputStream(destPath)) {
                        int byteCount;
                        while ((byteCount = tarIn.read(buffer)) != -1) {
                            os.write(buffer, 0, byteCount);
                        }
                    }
                }
            }
        }
    }

    @SuppressWarnings("ResultOfMethodCallIgnored")
    public static void patchJava(Context context, String javaPath) throws IOException {
        Pack200Utils.unpack(context.getApplicationInfo().nativeLibraryDir, javaPath);
        File dest = new File(javaPath);
        if (!dest.exists())
            return;
        String libFolder = FCLauncher.getJavaLibDir(javaPath);
        if (FCLauncher.isJDK8(javaPath)) {
            libFolder = "/jre" + libFolder;
        }
        File ftIn = new File(dest, libFolder + "/libfreetype.so.6");
        File ftOut = new File(dest, libFolder + "/libfreetype.so");
        if (ftIn.exists() && (!ftOut.exists() || ftIn.length() != ftOut.length())) {
            ftIn.renameTo(ftOut);
        }
        ftIn = new File(dest, FCLauncher.getJavaLibDir(javaPath) + "/libfreetype.so");
        if (FCLauncher.isJDK8(javaPath) && ftIn.exists()) {
            ftIn.renameTo(ftOut);
        }
        File fileLib = new File(dest, libFolder + "/libawt_xawt.so");
        fileLib.delete();
        FileUtils.copyFile(new File(context.getApplicationInfo().nativeLibraryDir, "libawt_xawt.so"), fileLib);
        // 补装 libjsound.so：jre17/21/25 资产原生缺失该库，jre8 自带的 ALSA 版在
        // Android 上无后端，统一替换为 OpenAL 后端的原生 Java Sound 实现
        File jsound = new File(context.getApplicationInfo().nativeLibraryDir, "libjsound.so");
        if (jsound.exists()) {
            File jsoundDest = new File(dest, libFolder + "/libjsound.so");
            jsoundDest.delete();
            FileUtils.copyFile(jsound, jsoundDest);
        }
    }

}
