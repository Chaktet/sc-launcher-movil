import com.tungsten.fcl.sc.ScFabricJar;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Standalone test. Optional arguments are directories containing real Fabric jars. */
public final class ScFabricJarTest {
    private static void write(Path file, String name, String text, boolean store) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        try (var archive = new ZipOutputStream(Files.newOutputStream(file))) {
            archive.putNextEntry(new ZipEntry("assets/test/other.txt"));
            archive.write(1);
            var entry = new ZipEntry(name);
            if (store) {
                var crc = new CRC32();
                crc.update(data);
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(data.length);
                entry.setCrc(crc.getValue());
            }
            archive.putNextEntry(entry);
            archive.write(data);
        }
    }

    private static void check(Path file, String expected) {
        if (!Objects.equals(ScFabricJar.read(file), expected)) throw new AssertionError(file);
    }

    public static void main(String[] args) throws IOException {
        String manifest = "fabric.mod.json";
        String json = "{\"name\":\"Pokémon de prueba\",\"id\":\"readtest\"}";
        Path file = Files.createTempFile("sc-fabric-read-", ".jar");
        try {
            check(file, null);
            write(file, "nested/" + manifest, json, false);
            check(file, null);
            write(file, manifest, json, false);
            check(file, json);
            write(file, manifest, json + "\n", true);
            check(file, json + "\n");
            byte[] bytes = Files.readAllBytes(file);
            int offset = new String(bytes, StandardCharsets.ISO_8859_1).indexOf("readtest");
            if (offset < 0) throw new AssertionError();
            bytes[offset] ^= 1;
            Files.write(file, bytes);
            check(file, null);
            Files.write(file, Arrays.copyOf(bytes, bytes.length / 2));
            check(file, null);
            write(file, manifest, "", false);
            check(file, null);
            write(file, manifest, "a".repeat(128 * 1024 + 1), false);
            check(file, null);
            write(file, manifest, json, true);
            check(file, json);
        } finally {
            Files.deleteIfExists(file);
        }
        check(file, null);
        int count = 0;
        for (String dir : args) {
            try (var jars = Files.list(Path.of(dir))) {
                for (var jar : jars.filter(p -> p.getFileName().toString().endsWith(".jar")).toList()) {
                    try (var fs = java.nio.file.FileSystems.newFileSystem(jar, java.util.Map.of())) {
                        Path descriptor = fs.getPath(manifest);
                        check(jar, Files.exists(descriptor) ? Files.readString(descriptor) : null);
                        count++;
                    }
                }
            }
        }
        System.out.println("Descriptor tests passed, compared " + count + " real jars");
    }
}
