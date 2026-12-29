package com.tungsten.fcl.sc

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

/** Filter only translations from the normal 1.21.1 object index. The index and disk cache stay intact. */
internal object ScGameLanguages {
    private val translation = Regex("minecraft/lang/([a-z]{2,4})(?:_[a-z0-9_]+)?[.]json")
    private val code = Regex("[a-z]{2,4}(?:_[a-z0-9_]+)?")

    private fun playerLanguage(options: File): String? {
        val path = options.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        // A damaged or unreadable options file must not silently exclude a player's translations.
        require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= 2_097_152)
        return Files.newInputStream(path, NOFOLLOW_LINKS).bufferedReader().useLines { lines ->
            lines.lastOrNull { it.startsWith("lang:") }?.substringAfter(':')?.trim()?.lowercase(Locale.ROOT)
        }
    }

    private fun wanted(options: File, locales: List<Locale>, names: Set<String>): Set<String>? {
        val languages = mutableSetOf("en", "es")
        for (locale in locales) {
            when (val tag = locale.language.lowercase(Locale.ROOT)) {
                "iw", "he" -> languages.add("he")
                "in", "id" -> languages.add("id")
                "ji", "yi" -> languages.add("yi")
                "no", "nb", "nn" -> languages.addAll(listOf("nb", "nn", "no"))
                "fil", "tl" -> languages.addAll(listOf("fil", "tl"))
                else -> languages.add(tag)
            }
        }
        val current = playerLanguage(options) ?: return languages
        // en_us lives in the client jar. A mod-specific locale may need fallbacks we cannot infer.
        if (!code.matches(current) || (current != "en_us" && "minecraft/lang/$current.json" !in names)) return null
        languages.add(current.substringBefore('_'))
        return languages
    }

    fun <T> select(objects: Map<String, T>, options: File, locales: List<Locale>, all: Boolean,
                   hash: (T) -> String): Collection<T> {
        val languages = if (all) null else runCatching { wanted(options, locales, objects.keys) }.getOrNull()
        // Aliases with the same hash share one destination, cache entry and integrity check.
        val selected = LinkedHashMap<String, T>(objects.size)
        for ((name, asset) in objects) {
            if (languages != null && name.startsWith("minecraft/lang/")) {
                val language = translation.matchEntire(name)?.groupValues?.get(1)
                if (language != null && language !in languages) continue
            }
            selected.putIfAbsent(hash(asset), asset)
        }
        return selected.values
    }
}
