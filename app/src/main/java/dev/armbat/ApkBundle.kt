package dev.armbat

import java.io.File
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * An application delivered as several APKs (APKS, APKM, XAPK).
 *
 * The usual splits carry only libraries or resources. Those are installed as a
 * device would: the base stays byte for byte what was delivered, and the splits
 * lie beside it, where the native loader and the asset path pick them up. A
 * split with code or assets of its own cannot be read that way yet, so such a
 * bundle is merged into one archive, and the untouched base is kept to answer
 * certificate questions.
 */
object ApkBundle {
    private const val SIGNED_BASE = "original.apk"
    private const val SPLIT_PREFIX = "split-"
    private const val TABLE = "resources.arsc"
    private val DEX = Regex("classes([0-9]*)\\.dex")

    fun sidecar(apk: String): File = File(apk.removeSuffix(".apk") + ".splits")

    private fun splits(apk: String, kind: String): List<String> =
        sidecar(apk).listFiles { file ->
            file.name.startsWith(SPLIT_PREFIX) && kind in file.name
        }?.map { it.absolutePath }?.sorted().orEmpty()

    /** The splits whose resources belong to [apk]. */
    fun resourceSplits(apk: String): List<String> = splits(apk, "-res")

    /** [apk] and the splits that carry native libraries for it. */
    fun libraryArchives(apk: String): List<String> = listOf(apk) + splits(apk, "-lib")

    /** The file [apk]'s certificates are read from. */
    @JvmStatic
    fun signedArchive(apk: String): String =
        File(sidecar(apk), SIGNED_BASE).takeIf { it.isFile }?.absolutePath ?: apk

    @JvmStatic
    fun splitPaths(apk: String): Array<String>? =
        splits(apk, "").takeIf { it.isNotEmpty() }?.toTypedArray()

    /** A zip that holds APKs and is not one itself. */
    fun isBundle(file: File): Boolean = runCatching {
        ZipFile(file).use { zip ->
            zip.getEntry(ApkManifest.FILE) == null && zip.entries().asSequence().any(::isPart)
        }
    }.getOrDefault(false)

    /**
     * Packs [parts] into [target] when they are one base APK and its splits,
     * picked as separate files. False when they are anything else.
     */
    fun join(parts: List<File>, target: File): Boolean {
        val bases = parts.count { part ->
            runCatching { splitName(part) == null }.getOrElse { return false }
        }
        if (parts.size < 2 || bases != 1) return false
        ZipOutputStream(target.outputStream().buffered(1 shl 16)).use { out ->
            out.setLevel(Deflater.NO_COMPRESSION)
            for (part in parts) {
                out.putNextEntry(ZipEntry(part.name))
                part.inputStream().use { it.copyTo(out, 1 shl 16) }
                out.closeEntry()
            }
        }
        return true
    }

    /** The names of the expansion files an XAPK carries, as entries of it. */
    fun expansions(bundle: File): List<String> = ZipFile(bundle).use { zip ->
        zip.entries().asSequence()
            .map { it.name }
            .filter { it.startsWith("Android/obb/") && it.endsWith(".obb") }
            .toList()
    }

    fun extract(bundle: File, entry: String, target: File) {
        ZipFile(bundle).use { zip ->
            zip.getInputStream(zip.getEntry(entry)).use { input -> write(input, target) }
        }
    }

    /**
     * Turns [bundle] into the single archive [target] and its [sidecar].
     * [work] is a scratch directory. Throws when there is no base APK.
     */
    fun merge(bundle: File, target: File, work: File) {
        val parts = ArrayList<File>()
        ZipFile(bundle).use { zip ->
            for (entry in zip.entries().asSequence().filter(::isPart)) {
                val part = File(work, "part-${parts.size}.apk")
                zip.getInputStream(entry).use { input -> write(input, part) }
                parts += part
            }
        }
        val base = parts.singleOrNull { splitName(it) == null }
            ?: error("the bundle needs exactly one base APK")
        val splits = parts - base

        val side = sidecar(target.absolutePath)
        side.deleteRecursively()
        check(side.mkdirs()) { "cannot create $side" }

        if (splits.isEmpty()) {
            move(base, target)
            return
        }

        if (splits.all(::isPlain)) {
            keep(splits, side)
            move(base, target)
            return
        }

        ZipOutputStream(target.outputStream().buffered(1 shl 16)).use { out ->
            out.setLevel(Deflater.BEST_SPEED)
            val written = HashSet<String>()
            var dex = 1
            ZipFile(base).use { zip ->
                for (entry in zip.entries()) {
                    if (written.add(entry.name)) {
                        copy(zip, entry, entry.name, out)
                        val number = DEX.matchEntire(entry.name)?.groupValues?.get(1)
                        if (number != null) dex = maxOf(dex, number.toIntOrNull() ?: 1)
                    }
                }
            }
            for (split in splits) {
                ZipFile(split).use { zip ->
                    val code = zip.entries().asSequence()
                        .filter { DEX.matches(it.name) }
                        .sortedBy { DEX.matchEntire(it.name)?.groupValues?.get(1)?.toIntOrNull() ?: 1 }
                    for (entry in code) {
                        val name = "classes${++dex}.dex"
                        written.add(name)
                        copy(zip, entry, name, out)
                    }
                    for (entry in zip.entries()) {
                        val name = entry.name
                        if (name == ApkManifest.FILE || name == TABLE || DEX.matches(name) ||
                            name.startsWith("res/") || name.startsWith("META-INF/")
                        ) {
                            continue
                        }
                        if (written.add(name)) copy(zip, entry, name, out)
                    }
                }
            }
        }
        // The merged archive already holds the libraries.
        keep(splits.filter { hasTable(it) }, side, libraries = false)
        move(base, File(side, SIGNED_BASE))
    }

    /** Whether a split holds nothing but libraries and resources. */
    private fun isPlain(split: File): Boolean = ZipFile(split).use { zip ->
        zip.entries().asSequence().map { it.name }.all { name ->
            name == ApkManifest.FILE || name == TABLE || name == "stamp-cert-sha256" ||
                name.startsWith("res/") || name.startsWith("lib/") || name.startsWith("META-INF/")
        }
    }

    private fun hasTable(split: File): Boolean = ZipFile(split).use { it.getEntry(TABLE) != null }

    /** Moves [splits] beside the archive, named by what each one carries. */
    private fun keep(splits: List<File>, side: File, libraries: Boolean = true) {
        splits.forEachIndexed { index, split ->
            val native = libraries &&
                ZipFile(split).use { zip -> zip.entries().asSequence().any { it.name.startsWith("lib/") } }
            val kind = (if (native) "-lib" else "") + (if (hasTable(split)) "-res" else "")
            move(split, File(side, "$SPLIT_PREFIX$index$kind.apk"))
        }
    }

    private fun isPart(entry: ZipEntry): Boolean =
        !entry.isDirectory && entry.name.endsWith(".apk", true) &&
            !entry.name.startsWith("standalones/")

    private fun splitName(apk: File): String? = ZipFile(apk).use { zip ->
        val entry = zip.getEntry(ApkManifest.FILE) ?: error("part without a manifest")
        ApkManifest.splitName(zip.getInputStream(entry).use { it.readBytes() })
    }

    private fun copy(zip: ZipFile, source: ZipEntry, name: String, out: ZipOutputStream) {
        val entry = ZipEntry(name)
        entry.time = source.time
        if (source.method == ZipEntry.STORED) {
            entry.method = ZipEntry.STORED
            entry.size = source.size
            entry.compressedSize = source.size
            entry.crc = source.crc.takeIf { it >= 0 } ?: checksum(zip, source)
        }
        out.putNextEntry(entry)
        zip.getInputStream(source).use { it.copyTo(out, 1 shl 16) }
        out.closeEntry()
    }

    private fun checksum(zip: ZipFile, entry: ZipEntry): Long {
        val crc = CRC32()
        val buffer = ByteArray(1 shl 16)
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
            }
        }
        return crc.value
    }

    private fun write(input: InputStream, target: File) {
        target.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
    }

    private fun move(from: File, to: File) {
        if (!from.renameTo(to)) {
            from.copyTo(to, overwrite = true)
            from.delete()
        }
    }
}
