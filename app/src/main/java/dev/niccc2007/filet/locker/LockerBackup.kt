package dev.niccc2007.filet.locker

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * The Locker's backup file, `.filetlocker`: the whole Locker in one file that opens on any phone.
 *
 * ```
 * a zip, nothing compressed (sealed bytes do not compress):
 *   filetlocker     "FLB1", then the file count and their bytes, one per line
 *   key             a key file (LockerKeyFile) with one password slot, never tied, plus any
 *                   recovery slot the Locker had
 *   index           the Locker's list, sealed as it is on the phone
 *   meta            its own record (LockerMeta), sealed as it is on the phone, its name in it;
 *                   absent from a backup made before Lockers had names
 *   files/<name>    every sealed file, copied as it is
 * ```
 *
 * Decision: the sealed files are copied, not opened and sealed again. The Locker's own key never
 * changes and every file is already sealed under it, so a backup of a few gigabytes takes as long
 * as copying them; only the key's way in is new. The alternative, sealing everything again under
 * a key of the backup's own, doubles the time and buys nothing: whoever opens the backup's slot
 * holds the Locker's key either way.
 *
 * Decision: the password slot is never tied to the secure chip, because the point of the file is
 * to open on a phone that does not have this one. So it can be guessed off the phone, which is
 * why export asks for its own password and shows the strength meter (LockerStrength).
 */
object LockerBackup {
    const val EXT = "filetlocker"
    const val MIME = "application/octet-stream"
    private const val MAGIC = "FLB1"
    internal const val MANIFEST = "filetlocker"
    internal const val KEY = "key"
    internal const val INDEX = "index"
    internal const val META = "meta"
    internal const val FILES = "files/"
    private const val MAX_FILES = 1_000_000
    private const val MAX_TOTAL_BYTES = 1L shl 40
    private const val MAX_MANIFEST_BYTES = 1_024
    private const val MAX_KEY_BYTES = 64 * 1_024
    private const val MAX_INDEX_BYTES = 256 * 1_024 * 1_024
    private const val MAX_META_BYTES = 1 * 1_024 * 1_024

    /** What the manifest says. */
    data class Manifest(val files: Int, val bytes: Long)

    fun manifest(m: Manifest): ByteArray = "$MAGIC\n${m.files}\n${m.bytes}\n".toByteArray(Charsets.US_ASCII)

    fun readManifest(raw: ByteArray): Manifest? {
        val lines = String(raw, Charsets.US_ASCII).split('\n')
        if (lines.size < 3 || lines[0] != MAGIC) return null
        val files = lines[1].toIntOrNull()?.takeIf { it in 0..MAX_FILES } ?: return null
        val bytes = lines[2].toLongOrNull()?.takeIf { it in 0..MAX_TOTAL_BYTES } ?: return null
        return Manifest(files, bytes)
    }

    /** A sealed file's name inside the backup, refused when it could step out of the folder. */
    fun safeName(entry: String): String? {
        if (!entry.startsWith(FILES)) return null
        val name = entry.removePrefix(FILES)
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == ".." || name.endsWith(".part")) return null
        return name
    }

    /** Writes the backup to [out]. [onFile] is told after each sealed file. */
    internal fun write(out: OutputStream, key: ByteArray, index: ByteArray, files: List<File>, meta: ByteArray? = null, onFile: (Int) -> Unit) {
        val totalBytes = files.sumOf { it.length() }
        require(key.isNotEmpty() && key.size <= MAX_KEY_BYTES) { "Locker key metadata exceeds the supported size limits" }
        require(index.isNotEmpty() && index.size <= MAX_INDEX_BYTES) { "Locker index exceeds the supported size limits" }
        require(meta == null || (meta.isNotEmpty() && meta.size <= MAX_META_BYTES)) {
            "Locker record exceeds the supported size limits"
        }
        require(files.size <= MAX_FILES && totalBytes <= MAX_TOTAL_BYTES) { "Locker backup exceeds the supported size limits" }
        ZipOutputStream(out.buffered(1 shl 16)).use { z ->
            z.setLevel(0)
            fun put(name: String, bytes: ByteArray) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
                z.closeEntry()
            }
            put(MANIFEST, manifest(Manifest(files.size, files.sumOf { it.length() })))
            put(KEY, key)
            put(INDEX, index)
            if (meta != null) put(META, meta)
            files.forEachIndexed { i, f ->
                z.putNextEntry(ZipEntry(FILES + f.name))
                f.inputStream().use { it.copyTo(z, 1 shl 16) }
                z.closeEntry()
                onFile(i + 1)
            }
        }
    }

    /** What [read] found. */
    class Unpacked(val manifest: Manifest, val key: ByteArray, val index: ByteArray, val files: Int, val meta: ByteArray? = null)

    /**
     * Unpacks [input] into [into] (its `key`, `index` and `files/`), checking the manifest
     * against what arrived. Null when it is not a Locker backup or is cut short.
     */
    internal fun read(input: InputStream, into: File, onFile: (Int) -> Unit): Unpacked? {
        var manifest: Manifest? = null
        var key: ByteArray? = null
        var index: ByteArray? = null
        var meta: ByteArray? = null
        var sawKey = false
        var sawIndex = false
        var sawMeta = false
        var count = 0
        var totalBytes = 0L
        val names = HashSet<String>()
        val folder = File(into, "files").also { it.mkdirs() }

        ZipInputStream(input.buffered(1 shl 16)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.isDirectory) continue
                if (manifest == null && e.name != MANIFEST) return null
                when (e.name) {
                    MANIFEST -> {
                        if (manifest != null) return null
                        val raw = readBounded(z, MAX_MANIFEST_BYTES) ?: return null
                        manifest = readManifest(raw) ?: return null
                        val available = into.parentFile?.usableSpace ?: 0L
                        if (available > 0L && manifest!!.bytes > available) return null
                    }
                    KEY -> {
                        if (sawKey) return null
                        sawKey = true
                        key = readBounded(z, MAX_KEY_BYTES)?.takeIf { it.isNotEmpty() } ?: return null
                    }
                    INDEX -> {
                        if (sawIndex) return null
                        sawIndex = true
                        index = readBounded(z, MAX_INDEX_BYTES)?.takeIf { it.isNotEmpty() } ?: return null
                    }
                    META -> {
                        if (sawMeta) return null
                        sawMeta = true
                        meta = readBounded(z, MAX_META_BYTES)?.takeIf { it.isNotEmpty() } ?: return null
                    }
                    else -> {
                        val name = safeName(e.name) ?: return null
                        if (!names.add(name)) return null
                        val m = manifest ?: return null
                        if (count >= m.files) return null
                        val remaining = m.bytes - totalBytes
                        if (remaining < 0L) return null
                        val dest = File(folder, name)
                        val copied = dest.outputStream().use { copyBounded(z, it, remaining) } ?: return null
                        totalBytes += copied
                        count++
                        onFile(count)
                    }
                }
            }
        }
        val m = manifest ?: return null
        if (count != m.files || totalBytes != m.bytes) return null
        val unpackedKey = key ?: return null
        val unpackedIndex = index ?: return null
        val available = into.parentFile?.usableSpace ?: 0L
        val required = m.bytes + unpackedKey.size.toLong() + unpackedIndex.size.toLong() + (meta?.size?.toLong() ?: 0L)
        if (available > 0L && required > available) return null
        return Unpacked(m, unpackedKey, unpackedIndex, count, meta)
    }

    /** Bounded metadata read; null means the entry exceeded its format limit. */
    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val remaining = maxBytes - total
            val request = minOf(buffer.size.toLong(), remaining.toLong() + 1L).toInt()
            val n = input.read(buffer, 0, request)
            if (n < 0) return out.toByteArray()
            if (n > remaining) return null
            out.write(buffer, 0, n)
            total += n
        }
    }

    /** Copy one archive member without allowing it to exceed the remaining manifest budget. */
    private fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long? {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val remaining = maxBytes - total
            val request = minOf(buffer.size.toLong(), remaining + 1L).toInt()
            val n = input.read(buffer, 0, request)
            if (n < 0) return total
            if (n.toLong() > remaining) return null
            output.write(buffer, 0, n)
            total += n
        }
    }

    /**
     * A backup's key, list and record, read from [zip] without unpacking its files: what looking
     * inside it needs before its password is asked. Null when it is not a Locker backup, or its
     * files are not all there (the manifest's count).
     */
    internal fun head(zip: java.util.zip.ZipFile): Unpacked? {
        val manifestEntry = zip.getEntry(MANIFEST) ?: return null
        if (manifestEntry.size !in 1..MAX_MANIFEST_BYTES.toLong()) return null
        val m = zip.getInputStream(manifestEntry).use { readBounded(it, MAX_MANIFEST_BYTES)?.let(::readManifest) } ?: return null
        val keyEntry = zip.getEntry(KEY) ?: return null
        val indexEntry = zip.getEntry(INDEX) ?: return null
        if (keyEntry.size !in 1..MAX_KEY_BYTES.toLong()) return null
        if (indexEntry.size !in 1..MAX_INDEX_BYTES.toLong()) return null
        val key = zip.getInputStream(keyEntry).use { readBounded(it, MAX_KEY_BYTES) } ?: return null
        val index = zip.getInputStream(indexEntry).use { readBounded(it, MAX_INDEX_BYTES) } ?: return null
        val metaEntry = zip.getEntry(META)
        val meta = if (metaEntry == null) null else {
            if (metaEntry.size !in 1..MAX_META_BYTES.toLong()) return null
            zip.getInputStream(metaEntry).use { readBounded(it, MAX_META_BYTES) } ?: return null
        }
        var count = 0
        var totalBytes = 0L
        val names = HashSet<String>()
        val specialNames = setOf(MANIFEST, KEY, INDEX, META)
        val seenSpecial = HashSet<String>()
        for (e in zip.entries()) {
            if (e.isDirectory) continue
            if (e.name in specialNames) {
                if (!seenSpecial.add(e.name)) return null
                continue
            }
            val name = safeName(e.name) ?: return null
            if (!names.add(name) || e.size < 0L) return null
            if (e.size > m.bytes - totalBytes) return null
            totalBytes += e.size
            count++
        }
        if (count != m.files || totalBytes != m.bytes) return null
        return Unpacked(m, key, index, count, meta)
    }
}
