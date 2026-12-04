// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import com.mrjackspade.kairo.frontend.InnoSetupInstaller
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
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
     * Whether the program at [uri] (named [name]) is a GOG setup ([isSetup]). Read from its headers alone.
     */
    fun isInstaller(context: Context, name: String, uri: Uri): Boolean =
        (context.contentResolver.openFileDescriptor(uri, "r") ?: error("Unable to open $uri")).use { document ->
            FileInputStream(document.fileDescriptor).channel.use { channel ->
                InnoSetupInstaller.isInstaller(channel) && isSetup(InnoSetupInstaller.listing(channel, name))
            }
        }

    private val DOSBOX = Regex("(?i)dosbox")

    /** Whether [path], a file's path from the game's folder, is a GOG manifest at its top. */
    private fun isTopManifest(path: String) = '/' !in path && DosGogInstall.hasManifestName(path)

    /**
     * Whether the installer [listing] is of is a GOG setup the library lists: GOG made it, and it
     * installs a GOG manifest at the top of the game's folder, or, from before GOG's manifests
     * (Darklands' setup 2.0.0.6), installs DOSBox and makes shortcuts that start it ([launchEntries]).
     */
    fun isSetup(listing: InnoSetupInstaller.Companion.Listing): Boolean = listing.gog &&
        (listing.names.any(::isTopManifest) || (listing.shortcuts.isNotEmpty() && listing.names.any { DOSBOX.containsMatchIn(it) }))

    /**
     * The shortcut that starts the game a setup from before GOG's manifests installs: its first, the
     * game's own (the others are tools: graphics setup, settings, multiplayer), as GOG's manifests
     * mark the game's task primary. Empty for a setup that installs a manifest, which gives its launch.
     */
    fun launchEntries(installer: InnoSetupInstaller): List<DosClickteamLaunch.Entry> =
        if (installer.members.any { isTopManifest(it.name) }) emptyList()
        else installer.shortcuts.take(1).map { DosClickteamLaunch.Entry(it.target, it.arguments, it.folder) }

    /**
     * Writes what [installer] installs to the ZIP [target] (writeZip), its comment recording the
     * setup ([contentId]), the game's [gameName] and its [launchEntries]. Returns the launch those
     * entries give, read from the ZIP, or null when its manifest gives it, read as it starts (DosGogInstall).
     */
    fun unpack(installer: InnoSetupInstaller, target: File, contentId: String, gameName: String?, cancelled: AtomicBoolean,
               progress: (Long) -> Unit): DosClickteamLaunch.Launch? {
        val entries = launchEntries(installer)
        writeZip(installer, target, comment(Installed(contentId, gameName, entries)), cancelled, progress)
        if (entries.isEmpty()) return null
        return FileChannel.open(target.toPath()).use { DosArchiveLaunch.launch(it, entries, firstIsStandard = true) }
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

    /**
     * The game's name, as the GOG manifests [installer] installs at the top of its folder name it
     * (DosGogInstall.name), else as the installer names it ([InnoSetupInstaller.title]): GOG's setups
     * from before its manifests (2.0.0.x) install none.
     */
    fun gameName(installer: InnoSetupInstaller): String? = DosGogInstall.name(installer.members
        .filter { '/' !in it.name && DosGogInstall.hasManifestName(it.name) }.sortedBy { it.name.lowercase(Locale.ROOT) }
        .map { member -> installer.open(member).use { String(it.readBytes(), Charsets.UTF_8) } }) ?: installer.title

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

    /**
     * What an installed archive's comment records: the setup it came from ([installer], its content
     * ID), the game's [name], and the shortcut that starts it when no manifest does ([entries], launchEntries).
     */
    data class Installed(val installer: String, val name: String?, val entries: List<DosClickteamLaunch.Entry> = emptyList())

    /**
     * The installed archive's comment: the setup it came from, so it keeps the setup's catalog record,
     * the game's name, and the shortcuts that start it, so its launch is derived from the archive alone.
     */
    fun comment(installed: Installed): String = JSONObject().put("format", COMMENT_FORMAT).put("installer", installed.installer)
        .apply { installed.name?.let { put("name", it) } }
        .apply {
            if (installed.entries.isNotEmpty()) put("shortcuts", JSONArray().apply {
                installed.entries.forEach { entry ->
                    put(JSONObject().put("target", entry.target).put("arguments", entry.arguments)
                        .apply { entry.folder?.let { put("folder", it) } })
                }
            })
        }.toString()

    /**
     * What [comment] records, when it is an installed archive's; null for any other comment (an
     * archive's comment is whatever its maker wrote: text that is not JSON is not ours).
     */
    fun installed(comment: String?): Installed? {
        val json = comment?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        if (json.optString("format") != COMMENT_FORMAT) return null
        val shortcuts = json.optJSONArray("shortcuts")
        val entries = if (shortcuts == null) emptyList() else (0 until shortcuts.length()).map { index ->
            shortcuts.getJSONObject(index).let { entry ->
                DosClickteamLaunch.Entry(entry.getString("target"), entry.getString("arguments"),
                    if (entry.has("folder")) entry.getString("folder") else null)
            }
        }
        return Installed(json.getString("installer"), if (json.has("name")) json.getString("name") else null, entries)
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
