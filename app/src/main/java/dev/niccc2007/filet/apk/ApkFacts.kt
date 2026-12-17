package dev.niccc2007.filet.apk

import dev.niccc2007.filet.index.FactExtractor
import dev.niccc2007.filet.vfs.VNode
import dev.niccc2007.filet.vfs.Vfs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Read at most [maxBytes] from an entry. An oversized or unknown-size entry returns null.
 */
internal fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
    require(maxBytes >= 0)
    val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
    val buffer = ByteArray(16 * 1024)
    var total = 0
    while (true) {
        // Read no more than the remaining allowance plus one sentinel byte.
        val remaining = maxBytes - total
        val request = minOf(buffer.size.toLong(), remaining.toLong() + 1L).toInt()
        val count = input.read(buffer, 0, request)
        if (count < 0) return output.toByteArray()
        if (count == 0) {
            val one = input.read()
            if (one < 0) return output.toByteArray()
            if (total == maxBytes) return null
            output.write(one)
            total++
            continue
        }
        if (count > remaining) return null
        output.write(buffer, 0, count)
        total += count
    }
}

/**
 * What is inside an APK, as searchable facts.
 *
 * > `pkg:` `label:` `perm:` via ARSCLib; `class:` as deduped package prefixes via dexlib2
 * > (~2 KB per APK, not 2 MB). **Nothing else on Android does this.**
 *
 * The size discipline is the whole design. A large app has a hundred thousand classes, and
 * storing them all would make the index bigger than the apps it describes. Class names are
 * reduced to their **package prefixes** (`com.squareup.okhttp3`), deduped and capped - which
 * is what anyone actually searches for. Nobody types a full descriptor.
 *
 * Package, label and permissions come from [ApkTools.inspect], not a second parser, so a file
 * that inspects one way cannot search another.
 */
class ApkFacts(private val vfs: Vfs, private val tools: ApkTools) : FactExtractor {

    override val extensions: Set<String> = setOf("apk")
    override val factKinds: Set<String> = setOf("pkg", "label", "perm", "class")

    override suspend fun facts(node: VNode): Map<String, List<String>> = withContext(Dispatchers.IO) {
        val os = vfs.osPath(node.path) ?: return@withContext emptyMap()
        val out = LinkedHashMap<String, List<String>>()

        val info = tools.inspect(node.path)
        if (info.packageName.isNotEmpty()) out["pkg"] = listOf(info.packageName)
        if (info.label.isNotEmpty()) out["label"] = listOf(info.label)
        if (info.permissions.isNotEmpty()) {
            // Stored short ("CAMERA") as well as fully qualified, because both are how
            // people search for one.
            out["perm"] = (info.permissions + info.permissions.map { it.substringAfterLast('.') })
                .distinct()
                .take(MAX_PERMISSIONS)
        }

        out["class"] = classPrefixes(File(os))

        out.filterValues { it.isNotEmpty() }
    }

    private fun classPrefixes(file: File): List<String> {
        val prefixes = LinkedHashSet<String>()
        var totalDexBytes = 0L
        ZipFile(file).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (!name.endsWith(".dex") || name.contains('/')) continue
                if (entry.size > MAX_DEX_ENTRY_BYTES || entry.size > MAX_TOTAL_DEX_BYTES - totalDexBytes) continue
                val remaining = minOf(MAX_DEX_ENTRY_BYTES, MAX_TOTAL_DEX_BYTES - totalDexBytes).toInt()
                if (remaining <= 0) break
                val bytes = zip.getInputStream(entry).use { readBounded(it, remaining) } ?: continue
                if (bytes.isEmpty()) continue
                totalDexBytes += bytes.size
                // A malformed DEX must not prevent other entries in the APK being indexed.
                try {
                    val dex = DexBackedDexFile(Opcodes.forApi(ApkTools.READ_API_LEVEL), bytes)
                    for (classDef in dex.classes) {
                        val type = classDef.type
                        if (!type.startsWith("L") || !type.endsWith(";")) continue
                        prefixes += packagePrefixOf(type.substring(1, type.length - 1).replace('/', '.'))
                        if (prefixes.size >= MAX_PREFIXES) return prefixes.toList()
                    }
                } catch (_: Exception) {
                    continue
                }
            }
        }
        return prefixes.toList()
    }

    /**
     * `com.squareup.okhttp3.internal.Util` becomes `com.squareup.okhttp3`.
     *
     * Three segments is the level a library is named at. Deeper and the set explodes;
     * shallower and every app on the device collapses into `com`.
     */
    private fun packagePrefixOf(fqn: String): String {
        val parts = fqn.split('.')
        return when {
            parts.size <= 1 -> fqn
            parts.size <= 3 -> parts.dropLast(1).joinToString(".")
            else -> parts.take(3).joinToString(".")
        }
    }

    private companion object {
        const val MAX_PREFIXES = 400
        const val MAX_PERMISSIONS = 120
        const val MAX_DEX_ENTRY_BYTES = 32L * 1024 * 1024
        const val MAX_TOTAL_DEX_BYTES = 64L * 1024 * 1024
    }
}
