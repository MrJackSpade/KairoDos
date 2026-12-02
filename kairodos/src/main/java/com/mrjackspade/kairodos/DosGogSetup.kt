// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import com.mrjackspade.kairo.frontend.InnoSetupInstaller
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/**
 * GOG's offline installers (shared InnoSetupInstaller): a Windows program, and for a large game its
 * `-1.bin`, `-2.bin`… slices, that installs a GOG install ([DosGogInstall]) into the game's folder.
 * The library lists a GOG setup by its program, named as its GOG manifest names the game; its first
 * launch writes what it installs to a ZIP named after the game ([archiveName]), whose GOG manifest
 * gives its launch each time it starts. Nothing of the installer runs.
 */
internal object DosGogSetup {
    /** A setup's content ID: the SHA-256 of its file list (every language's files, their sizes, checksums and places). */
    const val PREFIX = "sha256-dos-gog-setup-v1:"

    /**
     * Whether the program at [uri] (named [name]) is a GOG setup: an Inno Setup installer GOG made
     * that installs a GOG manifest at the top of the game's folder. Read from its headers alone.
     */
    fun isInstaller(context: Context, name: String, uri: Uri): Boolean =
        (context.contentResolver.openFileDescriptor(uri, "r") ?: error("Unable to open $uri")).use { document ->
            FileInputStream(document.fileDescriptor).channel.use { channel ->
                if (!InnoSetupInstaller.isInstaller(channel)) return false
                val listing = InnoSetupInstaller.listing(channel, name)
                listing.gog && listing.names.any { '/' !in it && DosGogInstall.hasManifestName(it) }
            }
        }

    /**
     * The slices a setup's program [name] has among [siblings] (by lower-case name): `<name>-<n>.bin`,
     * or `<name>-<n><letter>.bin` with several on a disk, in order, each with its key in [siblings].
     */
    fun <T> parts(name: String, siblings: Map<String, T>): List<Pair<String, T>> {
        val slice = Regex("^" + Regex.escape(name.substringBeforeLast('.').lowercase(Locale.ROOT)) + "-(\\d+)([a-z]?)\\.bin$")
        return siblings.entries.mapNotNull { (key, value) ->
            slice.matchEntire(key)?.let { match -> Triple(match.groupValues[1].toInt(), match.groupValues[2], key to value) }
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }
    }

    /**
     * Opens the setup whose program is [program] (named [name]) with its slices [parts] (by lower-case
     * name), installing [language]'s files (every language's, for null). A slice its files need that
     * is not there fails, naming it.
     */
    fun open(context: Context, name: String, program: Uri, parts: List<Pair<String, Uri>>, language: String?): InnoSetupInstaller {
        val byName = parts.toMap()
        fun part(uri: Uri): InnoSetupInstaller.Part {
            val document = context.contentResolver.openFileDescriptor(uri, "r") ?: error("Unable to open $uri")
            return InnoSetupInstaller.Part(FileInputStream(document.fileDescriptor).channel, document)
        }
        return try {
            InnoSetupInstaller.open(part(program), name, { slice -> byName[slice.lowercase(Locale.ROOT)]?.let(::part) },
                { offered -> language?.let { chooseLanguage(offered, it) } })
        } catch (missing: InnoSetupInstaller.MissingPart) {
            error(context.getString(R.string.installer_part_missing, missing.names.first()))
        }
    }

    /**
     * The language of [offered] (GOG's tags, such as `en-US`) whose files are installed for the
     * device's [locale] (a language tag): that tag, else its language's first, else the first
     * offered, as Inno Setup starts in its first language when none is the user's.
     */
    fun chooseLanguage(offered: List<String>, locale: String): String? {
        if (offered.isEmpty()) return null
        offered.firstOrNull { it.equals(locale, true) }?.let { return it }
        val language = locale.substringBefore('-')
        return offered.firstOrNull { it.substringBefore('-').equals(language, true) } ?: offered.first()
    }

    /** The device's language, as a tag, for [chooseLanguage]. */
    fun deviceLanguage(context: Context): String = context.resources.configuration.locales[0].toLanguageTag()

    fun contentId(installer: InnoSetupInstaller) = PREFIX + installer.contentDigest().joinToString("") { "%02x".format(it) }

    /** The game's name, as the GOG manifests [installer] installs at the top of its folder name it (DosGogInstall.name). */
    fun gameName(installer: InnoSetupInstaller): String? = DosGogInstall.name(installer.members
        .filter { '/' !in it.name && DosGogInstall.hasManifestName(it.name) }.sortedBy { it.name.lowercase(Locale.ROOT) }
        .map { member -> installer.open(member).use { String(it.readBytes(), Charsets.UTF_8) } })

    /**
     * The installed archive's file name for the game [name]: as it is, but for the characters a file
     * name cannot hold (a colon, as in "The Elder Scrolls: Arena", or a slash becomes " - ").
     */
    fun archiveName(name: String): String {
        val file = name.replace(Regex("\\s*[:/\\\\|]\\s*"), " - ").replace(Regex("[*?\"<>\\x00-\\x1F]"), "")
            .replace(Regex("\\s+"), " ").trim().trimEnd('.', ' ')
        require(file.isNotEmpty()) { "\"$name\" holds no character a file name can" }
        return "$file.zip"
    }

    private const val COMMENT_FORMAT = "kairo-gog-setup-v1"

    /** What an installed archive's comment records: the setup it came from ([installer], its content ID) and the game's [name]. */
    data class Installed(val installer: String, val name: String?)

    /** The installed archive's comment: the setup it came from, so it keeps the setup's catalog record, and the game's name. */
    fun comment(installed: Installed): String = JSONObject().put("format", COMMENT_FORMAT).put("installer", installed.installer)
        .apply { installed.name?.let { put("name", it) } }.toString()

    /**
     * What [comment] records, when it is an installed archive's; null for any other comment (an
     * archive's comment is whatever its maker wrote: text that is not JSON is not ours).
     */
    fun installed(comment: String?): Installed? {
        val json = comment?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (json.optString("format") != COMMENT_FORMAT) return null
        return Installed(json.getString("installer"), if (json.has("name")) json.getString("name") else null)
    }

    /**
     * Writes every file and folder [installer] installs to the ZIP [target], with [comment] as its
     * comment, in the order the installer stores them (so each chunk is read once). Each file is
     * checked as it is read: its size and the installer's checksums.
     */
    fun writeZip(installer: InnoSetupInstaller, target: File, comment: String, cancelled: AtomicBoolean, progress: (Long) -> Unit) {
        target.outputStream().buffered(1 shl 16).use { file -> writeZip(installer, file, comment, cancelled, progress) }
    }

    private fun writeZip(installer: InnoSetupInstaller, output: OutputStream, comment: String, cancelled: AtomicBoolean,
                         progress: (Long) -> Unit) {
        val total = installer.members.sumOf { it.size }
        var written = 0L
        var reported = 0L
        ZipOutputStream(output).use { zip ->
            zip.setComment(comment)
            // The quickest level: the installer's files are unpacked once, on the device, at first launch.
            zip.setLevel(Deflater.BEST_SPEED)
            for (folder in installer.directories) {
                zip.putNextEntry(ZipEntry("$folder/"))
                zip.closeEntry()
            }
            val buffer = ByteArray(1 shl 16)
            installer.read { member, input ->
                zip.putNextEntry(ZipEntry(member.name))
                while (true) {
                    if (cancelled.get()) throw CancellationException("Cancelled")
                    val read = input.read(buffer)
                    if (read < 0) break
                    zip.write(buffer, 0, read)
                    written += read
                    if (written - reported >= PROGRESS_STEP) {
                        reported = written
                        progress(written * 100 / maxOf(total, 1))
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private const val PROGRESS_STEP = 32L * 1024 * 1024
}
