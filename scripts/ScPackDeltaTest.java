import com.tungsten.fcl.sc.ScPackDelta;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Standalone JVM exercise of the range assembler. Optional arguments are two real pack paths. */
public final class ScPackDeltaTest {
    static void write(File file, int n) throws IOException {
        try(var z = new ZipOutputStream(new FileOutputStream(file))) {
            var random = new java.util.Random(55);
            for (int i=0; i<30; i++) {
                byte[] block = new byte[120000];
                random.nextBytes(block);
                if (i % 10 == 0) block[0] = (byte)n;
                var entry = new ZipEntry("overrides/test" + i);
                entry.setTime(1700000000000L);
                z.putNextEntry(entry);
                z.write(block);
                z.closeEntry();
            }
            if (n == 9) {
                var extra = new ZipEntry("overrides/extra-only-in-the-larger-directory");
                extra.setTime(1700000000000L);
                z.putNextEntry(extra);
                z.closeEntry();
            }
        }
    }

    static void scattered(File file, int marker) throws IOException {
        try (var zip = new ZipOutputStream(new FileOutputStream(file))) {
            var rand = new java.util.Random(101);
            for (int i = 0; i < 78; i++) {
                byte[] block = new byte[i % 2 == 0 ? 500 : 65536];
                rand.nextBytes(block);
                if (i % 2 == 0) block[0] = (byte) marker;
                var e = new ZipEntry("images/entry" + (i + 100));
                e.setTime(1700000000000L);
                zip.putNextEntry(e);
                zip.write(block);
                zip.closeEntry();
            }
        }
    }

    static void withJar(File file, File jar, int version, String... assets) throws IOException {
        try (var z = new ZipOutputStream(new FileOutputStream(file))) {
            // Keep the outer transfer within the 78% ceiling even if both archives
            // need replacement and neither nested optimization is available.
            var data = new byte[1200000 * (1 + assets.length)];
            new java.util.Random(46).nextBytes(data);
            var entry = new ZipEntry("overrides/shared.bin");
            entry.setTime(1700000000000L);
            z.putNextEntry(entry);
            z.write(data);
            z.closeEntry();
            data = Files.readAllBytes(jar.toPath());
            entry = new ZipEntry("overrides/mods/sc-menus-cliente-2." + version + ".0.jar");
            entry.setTime(1700000000000L);
            var crc = new java.util.zip.CRC32();
            crc.update(data);
            entry.setCrc(crc.getValue());
            entry.setMethod(ZipEntry.STORED);
            entry.setSize(data.length);
            z.putNextEntry(entry);
            z.write(data);
            z.closeEntry();
            for (String name : assets) {
                var ui = new ZipEntry("overrides/resourcepacks/" + name);
                ui.setTime(1700000000000L);
                ui.setCrc(crc.getValue());
                ui.setMethod(ZipEntry.STORED);
                ui.setSize(data.length);
                z.putNextEntry(ui);
                z.write(data);
                z.closeEntry();
            }
        }
    }

    static void exercise(File old, File next, Path root, String test, File... menu) throws Exception {
        File tmp = root.resolve(test + ".tmp").toFile();
        var digest = MessageDigest.getInstance(test.equals("sha512") ? "SHA-512" : "SHA-256");
        try(var stream = new java.security.DigestInputStream(new FileInputStream(next),digest)) {
            stream.transferTo(OutputStream.nullOutputStream());
        }
        String hash = HexFormat.of().formatHex(digest.digest());
        int[] calls = {0};
        long[] bytes = {0};
        boolean fail = test.startsWith("error");
        try(var data = new RandomAccessFile(next,"r")) {
            long size = ScPackDelta.build(old,tmp,next.length(),hash,(start,count,out) -> {
                calls[0]++;
                data.seek(start);
                if(test.equals("error-cut") || (test.equals("error-short-directory") && calls[0] == 2)) count--;
                byte[] buf=new byte[65536];
                while(count>0) {
                    int n=Math.min(count,buf.length);
                    data.readFully(buf,0,n);
                    if(test.equals("error-corrupt") && calls[0]>=3) buf[0]^=1;
                    out.write(buf,0,n);
                    bytes[0]+=n;
                    count-=n;
                }
                if (test.equals("error-long-directory") && calls[0] == 2) out.write(0);
            }, () -> { if (test.equals("error-cancel") && calls[0]>=3) throw new CancellationException(); },
                    menu.length == 0 ? null : menu[0], menu.length < 2 ? null : menu[1]);
            if(calls[0] > 20 + menu.length * 22 || fail || size!=bytes[0] || size>=next.length() || Files.mismatch(tmp.toPath(),next.toPath())!=-1)
                throw new AssertionError(test);
            if (test.startsWith("stored-") && size > 1024) throw new AssertionError("Fetched a cached screen");
            if (test.equals("menu") && size >= 600000) throw new AssertionError("Menu downloaded in full");
            if (test.startsWith("interface") && size >= 1200000) throw new AssertionError("Interface downloaded in full");
            if (test.startsWith("ignore") && size < 3000000) throw new AssertionError("Unexpected interface reuse");
            Files.delete(tmp.toPath());
            System.out.println(test+" bytes="+size+" full="+next.length()+" calls="+calls[0]);
        } catch(IOException | CancellationException e) {
            if(!fail) throw e;
            if(tmp.exists()) throw new AssertionError("Left unfinished file");
            System.out.println(test+" OK");
        }
    }

    // Same canonical headers as the server ZIP writer, first deflated and then stored.
    static void screen(File file, boolean stored) throws Exception {
        screen(file, stored, false);
    }

    static void screen(File file, boolean stored, boolean fromInterface) throws Exception {
        String name = fromInterface ? "assets/sc_menus/textures/gui/example_frame.png" : "overrides/config/fancymenu/nav3/example.png";
        byte[] payload = new byte[1240000];
        new java.util.Random(4).nextBytes(payload);
        var crc = new java.util.zip.CRC32();
        crc.update(payload);
        var compressed = new java.util.zip.Deflater(-1, true);
        compressed.setInput(payload);
        compressed.finish();
        int packed = compressed.deflate(new byte[payload.length + 1024]);
        compressed.end();
        try (var z = new ZipOutputStream(new FileOutputStream(file))) {
            var entry = new ZipEntry(name);
            entry.setTime(fromInterface && !stored ? 1580000000000L : 1700000000000L);
            entry.setMethod(stored ? ZipEntry.STORED : ZipEntry.DEFLATED);
            entry.setCrc(crc.getValue());
            entry.setSize(payload.length);
            if (fromInterface && !stored) {
                // Java ZIPs in the old phone interface use extra fields and a data descriptor.
                entry.setExtra(new byte[]{0x34,0x12,4,0,1,2,3,4});
            } else entry.setCompressedSize(stored ? payload.length : packed);
            z.putNextEntry(entry);
            z.write(payload);
            z.closeEntry();
        }
        // zipio.js writes 2.0 even for stored entries. The JDK defaults to 1.0 here.
        if (stored) try (RandomAccessFile zip = new RandomAccessFile(file, "rw")) {
            zip.seek(4);
            zip.write(20);
            zip.seek(30L + name.length() + payload.length + 6);
            zip.write(20);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("sc-range");
        if(args.length==3) {
            exercise(new File(args[0]),new File(args[1]),root,"sha256",new File(args[2]));
        } else if(args.length==2) {
            exercise(new File(args[0]),new File(args[1]),root,"sha512");
        } else {
            File a=root.resolve("a.zip").toFile(), b=root.resolve("b.zip").toFile();
            write(a,1);write(b,2);
            for (String s : new String[]{"sha256","sha512","error-cut","error-corrupt","error-cancel"}) exercise(a,b,root,s);
            File bigger = root.resolve("extra.zip").toFile();
            write(bigger, 9);
            exercise(a, bigger, root, "growing-directory");
            exercise(bigger, a, root, "shrinking-directory");
            exercise(bigger, a, root, "error-short-directory");
            exercise(bigger, a, root, "error-long-directory");
            Files.delete(bigger.toPath());
            File outerA = root.resolve("old.mrpack").toFile(), outerB = root.resolve("new.mrpack").toFile();
            withJar(outerA, a, 34); withJar(outerB, b, 35);
            exercise(outerA, outerB, root, "menu", a);
            exercise(outerA, outerB, root, "missing", root.resolve("gone.jar").toFile());
            exercise(outerA, outerB, root, "error-corrupt", a);
            exercise(outerA, outerB, root, "error-cancel", a);
            String normal = "Cobblemon Interface Modded v1.9.4.zip", pro = "Cobblemon Interface v1.6.0.zip";
            File ui = root.resolve(normal).toFile(), uiPro = root.resolve(pro).toFile();
            Files.copy(a.toPath(), ui.toPath());
            Files.copy(a.toPath(), uiPro.toPath());
            withJar(outerA, a, 34, normal); withJar(outerB, b, 35, normal);
            exercise(outerA, outerB, root, "interface", a, ui);
            exercise(outerA, outerB, root, "ignore-mismatch", a, uiPro);
            exercise(outerA, outerB, root, "error-corrupt", a, ui);
            exercise(outerA, outerB, root, "error-cancel", a, ui);
            withJar(outerB, b, 35, pro);
            exercise(outerA, outerB, root, "interface-pro", a, uiPro);
            Files.delete(uiPro.toPath());
            exercise(outerA, outerB, root, "ignore-missing", a, uiPro);
            withJar(outerB, b, 35, "../" + normal);
            exercise(outerA, outerB, root, "ignore-unknown", a, ui);
            if (Files.mismatch(a.toPath(), ui.toPath()) != -1) throw new AssertionError("Modified installed UI");
            Files.delete(ui.toPath());
            Files.delete(outerA.toPath()); Files.delete(outerB.toPath());
            scattered(a, 3); scattered(b, 4);
            exercise(a, b, root, "scattered");
            screen(a, false); screen(b, true);
            exercise(a, b, root, "stored-screen");
            try (RandomAccessFile old = new RandomAccessFile(a, "rw")) {
                old.seek(18); old.writeInt(0);
            }
            exercise(a, b, root, "error-screen-size");
            screen(a, false);
            try (RandomAccessFile old = new RandomAccessFile(a, "rw")) {
                old.seek(10500); int v = old.read(); old.seek(10500); old.write(v ^ 1);
            }
            exercise(a, b, root, "error-screen-content");
            screen(a, false, true); screen(b, true, true);
            exercise(a, b, root, "stored-descriptor");
            try (RandomAccessFile old = new RandomAccessFile(a, "rw")) {
                old.seek(28); old.writeShort(65535);
            }
            exercise(a, b, root, "error-screen-extra");
            Files.delete(a.toPath()); Files.delete(b.toPath());
        }
        Files.delete(root);
    }
}
