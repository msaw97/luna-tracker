package pl.lunatracker.app.maps

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

// File names are always generated locally, never taken from the ZIP or the document provider.
internal val File.region: Region?
    get() = Region.entries.firstOrNull { name.startsWith("region-${it.slug}-") }

/** First line selects a map. Further lines keep previously checked packs available offline.
 * The old single-file pointer is already a valid index. The APK entry follows app updates. */
internal class MapLibrary(private val directory: File) {
    private val index = File(directory, "active")
    private val bundled = "@apk"

    private fun names(): List<String> = if (!index.exists()) listOf(bundled) else index.readLines().also { lines ->
        require(lines.isNotEmpty() && lines.all { it == bundled || it.matches(Regex("region-[A-Za-z0-9-]+\\.pmtiles")) })
    }

    fun active(): File? = names().first().takeUnless { it == bundled }?.let { File(directory, it) }

    fun saved(): List<File> = names().filterNot { it == bundled }.map { File(directory, it) }.filter { it.isFile }

    fun stage(region: Region?): File {
        val prefix = region?.let { "region-${it.slug}-" } ?: "region-"
        return File.createTempFile(prefix, ".pmtiles", directory)
    }

    private fun commit(names: List<String>) {
        val next = File(directory, "active.new")
        next.outputStream().use {
            it.write(names.joinToString("\n").toByteArray())
            it.fd.sync()
        }
        Files.move(next.toPath(), index.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    // Called only after native preview. Keep one slot per region and one for the local picker.
    fun activate(file: File?) {
        if (file != null) require(file.parentFile == directory && file.isFile)
        val (retired, keep) = saved().partition { file != null && it.region == file.region }
        commit(listOf(file?.name ?: bundled) + keep.map { it.name })
        retired.filterNot { it == file }.forEach { it.delete() }
    }

    fun remove(file: File) {
        require(file != active() && file in saved())
        commit(names() - file.name)
        file.delete()
    }

    fun clean(apkFile: File?) {
        val keep = saved().toSet() + apkFile
        directory.listFiles()?.filter { it.extension == "pmtiles" && it !in keep }?.forEach { it.delete() }
    }
}
