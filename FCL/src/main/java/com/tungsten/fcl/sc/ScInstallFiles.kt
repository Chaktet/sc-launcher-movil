package com.tungsten.fcl.sc

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.util.zip.ZipFile

/**
 * FCL writes modpack.cfg in parallel with extraction. A cancelled parent may never remove the
 * previous index's files. Keep the small union of managed names across retries and target changes,
 * independently of the changing cfg. No scanning or copying the player's mods directory.
 */
internal class ScInstallFiles(dir: File, private val record: File) {
    private val root = dir.canonicalFile
    private var retired: Set<String> = emptySet()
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

    /** Called before clearing the installed version or letting any FCL task change the instance. */
    fun begin(previous: Set<String>?, archive: File, resuming: Boolean, moveOldMods: Boolean) {
        val seen = if (resuming) record.readLines().filterTo(linkedSetOf(), managed::matches)
            else previous.orEmpty().filterTo(linkedSetOf(), managed::matches)
        val target = incoming(archive)
        val wanted = target.mapTo(hashSetOf()) { it.lowercase() }
        retired = seen.filterTo(linkedSetOf()) { it.lowercase() !in wanted }
        // A manually installed file already present at an incoming path was never ours
        // to withdraw if the player changes their mind before that install completes.
        target.filterTo(seen) { (moveOldMods && it.startsWith("mods/")) || !File(root, it).exists() }
        replaceOptions(record) { tmp ->
            tmp.outputStream().use { out ->
                out.write(seen.joinToString("\n").toByteArray())
                out.fd.sync()
            }
        }
    }

    /** FCL normally already removed these files. Keep any leftovers recoverable, never delete them. */
    fun reconcile() {
        val backup = File(root, "sc-backup-retired-" + java.util.UUID.randomUUID())
        for (path in retired) {
            val source = File(root, path)
            if (!source.exists()) continue
            val dest = File(backup, path)
            val parent = dest.parentFile!!
            if (!source.isFile || source.canonicalFile != source || dest.canonicalFile != dest ||
                (!parent.isDirectory && !parent.mkdirs()) || dest.exists() || !source.renameTo(dest))
                throw ScError("No se pudo guardar", "No pudimos apartar un archivo del perfil anterior. Revisa el almacenamiento.")
        }
    }

    fun finish() {
        record.delete()
    }
}
