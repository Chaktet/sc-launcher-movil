package com.tungsten.fcl.sc

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/**
 * FCL writes modpack.cfg in parallel with extraction. A cancelled parent may never remove the
 * previous index's files. Keep the small union of managed names across retries and target changes,
 * independently of the changing cfg. No scanning or copying the player's mods directory.
 */
internal class ScInstallFiles(dir: File, private val record: File) {
    private val root = dir.canonicalFile
    private var retired: Set<String> = emptySet()
    private var wanted: Set<String> = emptySet()
    private val receipt = File(record.parentFile, "personal-" + record.name)
    private val originals = linkedMapOf<String, String>()
    private var vault = File(root, "sc-backup-personal-" + UUID.randomUUID())
    private val retiredDir = File(root, "sc-backup-retired-" + UUID.randomUUID())
    // Committed in the same SharedPreferences transaction as the installed archive digest.
    // The key is scoped to the canonical instance directory, like the pending journal.
    val inventoryKey = "installed-" + record.name
    var inventory: Set<String> = emptySet()
        private set
    private var recoverMods: Set<String>? = null
    private var unknownPacks: Set<String> = emptySet()
    private var armed = false
    val pending get() = record.isFile

    companion object {
        private val managed = Regex("""(?:mods/[^/\\:\p{Cntrl}]+\.jar|resourcepacks/[^/\\:\p{Cntrl}]+\.zip)""",
            RegexOption.IGNORE_CASE)

        private fun indexed(index: JsonObject): MutableSet<String> {
            val names = linkedSetOf<String>()
            for (entry in index.getAsJsonArray("files")) {
                val file = entry.asJsonObject
                val env = file["env"]?.takeIf { it.isJsonObject }?.asJsonObject
                if (env?.get("client")?.takeIf { it.isJsonPrimitive }?.asString != "unsupported")
                    names.add(file["path"].asString)
            }
            return names
        }

        /** Also replaces the previous configuration read used to check runtime reuse. */
        fun installed(cfg: File): Set<String>? = runCatching {
            cfg.bufferedReader().use { input ->
                val json = JsonParser.parseReader(input).asJsonObject
                val names = indexed(json.getAsJsonObject("manifest"))
                json.getAsJsonArray("overrides")?.forEach {
                    val path = it.asJsonObject["path"].asString
                    if (managed.matches(path)) names.add(path)
                }
                names.filterTo(linkedSetOf(), managed::matches)
            }
        }.getOrNull()

        private fun incoming(archive: File): Set<String> = ZipFile(archive).use { zip ->
            val index = zip.getEntry("modrinth.index.json") ?: throw ScError("Modpack no válido", "Falta el índice.")
            val names = zip.getInputStream(index).bufferedReader().use { indexed(JsonParser.parseReader(it).asJsonObject) }
            for (entry in zip.entries()) {
                if (!entry.isDirectory && (entry.name.startsWith("overrides/") || entry.name.startsWith("client-overrides/"))) {
                    val path = entry.name.substringAfter('/')
                    if (managed.matches(path)) names.add(path)
                }
            }
            names.filterTo(linkedSetOf(), managed::matches)
        }
    }

    /** Plan the update without changing the live instance. On retry a valid cfg can belong
     * to the interrupted target. Only the private journal describes what we actually own. */
    fun begin(previous: Set<String>?, archive: File, resuming: Boolean, moveOldMods: Boolean) {
        val seen = if (resuming) record.readLines().filterTo(linkedSetOf(), managed::matches)
            else previous.orEmpty().filterTo(linkedSetOf(), managed::matches)
        val target = incoming(archive)
        inventory = target
        wanted = target.mapTo(hashSetOf()) { it.lowercase() }
        readOriginals()
        val unidentified = moveOldMods && previous == null
        if (moveOldMods) recoverMods = seen.toSet()
        if (unidentified) {
            // Legacy install with neither a cfg nor a private inventory. Old jars and
            // colliding packs may be retired launcher files. Back them up separately,
            // never register them as user additions to re-enable on a later switch.
            unknownPacks = target.filterTo(linkedSetOf()) { it.startsWith("resourcepacks/") }
        }
        // Both ModrinthInstallTask and ModpackInstallTask can delete names from an
        // intermediate cfg. Protect those names too, even if the retry no longer wants them.
        val atRisk = if (resuming) target + previous.orEmpty().filter(managed::matches) else target
        for (path in atRisk) {
            if (unidentified || path in seen || path in originals) continue
            val file = File(root, path)
            if (file.exists()) originals[path] = digest(file)
        }
        seen.removeAll(originals.keys)
        retired = seen.filterTo(linkedSetOf()) { it.lowercase() !in wanted }
        target.filterTo(seen) { it !in originals && (moveOldMods || !File(root, it).exists()) }
        write(record, seen.joinToString("\n"))
    }

    private fun write(file: File, text: String) = replaceOptions(file) { tmp ->
        tmp.outputStream().use {
            it.write(text.toByteArray())
            it.fd.sync()
        }
    }

    private fun readOriginals() {
        if (!receipt.exists()) return
        val lines = receipt.readLines()
        val id = lines.firstOrNull()
        if (id == null || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) failed()
        vault = File(root, "sc-backup-personal-$id")
        for (line in lines.drop(1)) {
            val path = line.substringAfter('\t')
            val hash = line.substringBefore('\t')
            if (!managed.matches(path) || !hash.matches(Regex("[0-9a-f]{64}"))) failed()
            // An already restored file can be claimed again only by a later collision.
            if (File(vault, path).exists()) originals[path] = hash
        }
    }

    /** Called only after the installed-version marker is cleared. A same-volume move costs
     * no second copy of a large resource pack. Common installations never need this receipt. */
    fun protect() {
        if (originals.isEmpty()) {
            recoverWithoutConfig()
            return
        }
        write(receipt, vault.name.removePrefix("sc-backup-personal-") + "\n" +
            originals.entries.joinToString("\n") { (path, hash) -> "$hash\t$path" })
        armed = true
        for (path in originals.keys) {
            val saved = File(vault, path)
            if (!saved.exists()) move(File(root, path), saved)
        }
        recoverWithoutConfig()
    }

    /** Without a cfg FCL performs a clean install. Keep known files available for
     * verification and reuse. Isolate unknown files instead of loading a mixed set. */
    private fun recoverWithoutConfig() {
        val known = recoverMods ?: return
        val mods = File(root, "mods")
        if (mods.exists()) {
            val backup = File(root, "sc-backup-mods-" + UUID.randomUUID())
            if (!mods.isDirectory || mods.canonicalFile != mods || backup.exists()) failed()
            if (known.isEmpty()) {
                if (!mods.renameTo(backup)) failed()
            } else {
                for (item in mods.listFiles() ?: failed()) {
                    if ("mods/" + item.name in known) continue
                    val dest = File(backup, item.name)
                    if (item.canonicalFile != item || (!backup.isDirectory && !backup.mkdir()) ||
                        dest.exists() || !item.renameTo(dest)) failed()
                }
            }
        }
        for (path in unknownPacks) {
            val pack = File(root, path)
            if (pack.exists()) move(pack, File(retiredDir, path))
        }
    }

    private fun failed(): Nothing = throw ScError("No se pudo guardar",
        "No pudimos conservar un archivo personal. Revisa los archivos y el espacio libre.")

    private fun digest(file: File): String {
        if (!file.isFile || file.canonicalFile != file) failed()
        val sha = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val data = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(data)
                if (n == -1) break
                sha.update(data, 0, n)
            }
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }

    private fun move(source: File, dest: File) {
        val parent = dest.parentFile!!
        if (!source.isFile || source.canonicalFile != source || dest.canonicalFile != dest ||
            (!parent.isDirectory && !parent.mkdirs()) || dest.exists() ||
            runCatching { Files.move(source.toPath(), dest.toPath()) }.isFailure) failed()
    }

    /** On cancellation return the player's bytes immediately. If a successful profile needs
     * the name, keep the original until it is free again. Never overwrite a displaced file. */
    fun restore() = restore(emptySet())

    private fun restore(keep: Set<String>) {
        if (!armed) return
        for ((path, hash) in originals) {
            if (path.lowercase() in keep) continue
            val saved = File(vault, path)
            if (!saved.exists()) continue
            if (digest(saved) != hash) failed()
            val dest = File(root, path)
            if (dest.exists()) move(dest, File(retiredDir, path))
            move(saved, dest)
        }
        if (originals.keys.none { it.lowercase() in keep }) receipt.delete()
    }

    fun reconcile() {
        for (path in retired) {
            val source = File(root, path)
            if (source.exists()) move(source, File(retiredDir, path))
        }
        restore(wanted)
    }

    fun finish() {
        record.delete()
    }
}
