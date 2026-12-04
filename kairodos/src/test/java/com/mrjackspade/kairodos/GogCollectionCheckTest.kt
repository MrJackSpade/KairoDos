package com.mrjackspade.kairodos

import com.mrjackspade.kairo.frontend.InnoSetupInstaller
import java.io.File
import java.io.PrintWriter
import java.nio.channels.FileChannel
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Checks folders of real GOG offline installers the way the app takes them, for tools/gog_collection.py.
 * Runs only when KAIRO_GOG_CHECK names a request file (JSON): its `mode`, its `items` (each a `key` and
 * the `folder` its installer was extracted to), a `work` folder for installed archives, and the `report`
 * file, which gets one JSON line per item as each is done.
 *
 * - `classify` reads each Inno Setup program's headers (the folder may hold its programs alone): a
 *   setup any of whose files has "dosbox" in its path is a DOS game.
 * - `install` does what the library does with a DOS game's setup (its program and slices): the scan's
 *   probe (DosSetupKind.probe) and inspection (content ID, the game's name), the first launch's unpack
 *   (DosGogSetup.writeZip, the device language's install, every file's size and checksums checked),
 *   then the launch its installed GOG manifest gives (DosGogInstall.launch), as the game starts.
 */
class GogCollectionCheckTest {
    @Test
    fun checkRequestedGogInstallers() {
        val requestPath = System.getenv("KAIRO_GOG_CHECK")
        assumeTrue("KAIRO_GOG_CHECK is not set", !requestPath.isNullOrEmpty())
        val request = JSONObject(File(requestPath!!).readText())
        val mode = request.getString("mode")
        val work = File(request.getString("work")).apply { mkdirs() }
        val items = request.getJSONArray("items").let { array -> (0 until array.length()).map { array.getJSONObject(it) } }
        val threads = request.optInt("threads", 1)
        PrintWriter(File(request.getString("report")).bufferedWriter()).use { report ->
            val pool = Executors.newFixedThreadPool(threads)
            try {
                items.map { item ->
                    pool.submit(Callable {
                        val key = item.getString("key")
                        val folder = File(item.getString("folder"))
                        val result = try {
                            when (mode) {
                                "classify" -> classify(folder)
                                "install" -> install(folder, File(work, "$key.zip.part"))
                                "dump" -> dump(folder, File(work, "$key.dump.txt"))
                                else -> error("Unknown mode $mode")
                            }
                        } catch (failure: Throwable) {
                            JSONObject().put("status", "error").put("detail", describe(failure))
                        }
                        result.put("key", key)
                        synchronized(report) { report.println(result.toString()); report.flush() }
                    })
                }.forEach { it.get() }
            } finally { pool.shutdown() }
        }
    }

    /** The Inno Setup programs under [folder]: every .exe whose loader table names setup data. */
    private fun programs(folder: File): List<File> {
        val programs = folder.walkTopDown().filter { it.isFile && it.name.endsWith(".exe", true) }
            .filter { file -> FileChannel.open(file.toPath()).use(InnoSetupInstaller::isInstaller) }.sortedBy { it.path }.toList()
        check(programs.isNotEmpty()) { "No Inno Setup installer in the archive" }
        return programs
    }

    private fun listing(program: File) = FileChannel.open(program.toPath()).use { InnoSetupInstaller.listing(it, program.name) }

    private val DOSBOX = Regex("(?i)dosbox")

    private fun classify(folder: File): JSONObject {
        val programs = JSONArray()
        var dos = false
        for (program in programs(folder)) {
            val listing = listing(program)
            val dosbox = listing.names.filter { DOSBOX.containsMatchIn(it) }
            dos = dos || dosbox.isNotEmpty()
            programs.put(JSONObject().put("program", program.relativeTo(folder).invariantSeparatorsPath).put("gog", listing.gog)
                .put("files", listing.names.size).put("dosbox", JSONArray(dosbox.take(5))))
        }
        return JSONObject().put("status", if (dos) "dos" else "not-dos").put("programs", programs)
    }

    private fun install(folder: File, target: File): JSONObject {
        val programs = programs(folder).filter { program -> listing(program).names.any { DOSBOX.containsMatchIn(it) } }
        check(programs.isNotEmpty()) { "No installer here installs DOSBox files" }
        val results = JSONArray()
        try {
            for (program in programs) results.put(installOne(folder, program, target))
        } finally { target.delete() }
        return JSONObject().put("status", "ready").put("programs", results)
    }

    private fun installOne(folder: File, program: File, target: File): JSONObject {
        val name = program.name
        val where = program.relativeTo(folder).invariantSeparatorsPath
        // The scan's probe (DosGogSetup.isInstaller).
        val listing = listing(program)
        check(DosGogSetup.isSetup(listing)) {
            "$where: the library would not list it as a GOG setup (gog=${listing.gog}, shortcuts=${listing.shortcuts.size})"
        }
        val siblings = program.parentFile.listFiles().orEmpty().associateBy { it.name.lowercase(Locale.ROOT) }
        val parts = DosGogSetup.parts(name, siblings).toMap()
        fun open(language: String?): InnoSetupInstaller {
            fun part(file: File) = FileChannel.open(file.toPath()).let { InnoSetupInstaller.Part(it, it) }
            return InnoSetupInstaller.open(part(program), name, { slice -> parts[slice.lowercase(Locale.ROOT)]?.let(::part) },
                { offered -> language?.let { DosGogSetup.chooseLanguage(offered, it) } })
        }
        // The scan's inspection (DosSetupKind.inspect).
        val (contentId, gameName) = open(null).use { DosGogSetup.contentId(it) to DosGogSetup.gameName(it) }
        // The first launch's unpack (DosSetupKind.unpack), for an English device.
        var language: String? = null
        var files = 0
        val kept = open(DEVICE_LANGUAGE).use { installer ->
            language = installer.languages.let { DosGogSetup.chooseLanguage(it, DEVICE_LANGUAGE) }
            files = installer.members.size
            DosGogSetup.unpack(installer, target, contentId, gameName, AtomicBoolean(false)) {}
        }
        // The installed archive's name beside the setup (DosInstallers.installedName).
        val archive = gameName?.let(DosGogSetup::archiveName) ?: (name.substringBeforeLast('.') + " - Installed.zip")
        // The installed game's launch: the one its setup's shortcut gave, kept; else its own manifest's, read as it starts.
        val launch = kept ?: FileChannel.open(target.toPath()).use { channel ->
            DosZip.read(channel) { members, opener ->
                val manifests = members.filter { !it.directory && '/' !in it.name && DosGogInstall.hasManifestName(it.name) }.map { it.name }
                check(manifests.isNotEmpty()) { "$where: the installed game has no GOG manifest at its top and no shortcut starts it" }
                DosGogInstall.launch(DosArchiveLaunch.files(members, opener), manifests)
            }
        }
        checkNotNull(launch) { "$where: its GOG manifest names no game DOSBox starts" }
        return JSONObject().put("program", where).put("name", gameName).put("contentId", contentId).put("language", language)
            .put("archive", archive).put("files", files).put("slices", parts.size).put("launchFolder", launch.folder)
            .put("launchFrom", if (kept != null) "shortcut" else "manifest")
            .put("configs", JSONArray(launch.configs.keys.toList()))
    }

    /**
     * For looking into a setup: every file each program installs (every language's, after GOG's script),
     * and the text of its GOG manifests, batch files, configurations and .info/.ini files, to [target].
     */
    private fun dump(folder: File, target: File): JSONObject {
        val text = Regex("(?i)(goggame-\\d+\\.info|\\.bat|\\.cmd|\\.conf|\\.ini|\\.info|\\.script)$")
        target.printWriter().use { out ->
            for (program in programs(folder)) {
                val siblings = program.parentFile.listFiles().orEmpty().associateBy { it.name.lowercase(Locale.ROOT) }
                val parts = DosGogSetup.parts(program.name, siblings).toMap()
                fun part(file: File) = FileChannel.open(file.toPath()).let { InnoSetupInstaller.Part(it, it) }
                InnoSetupInstaller.open(part(program), program.name, { slice -> parts[slice.lowercase(Locale.ROOT)]?.let(::part) })
                    .use { installer ->
                        out.println("=== ${program.relativeTo(folder).invariantSeparatorsPath} ${installer.version} languages=${installer.languages}")
                        installer.shortcuts.forEach { out.println("  link ${it.name} -> ${it.target} [${it.arguments}] in ${it.folder}") }
                        installer.directories.forEach { out.println("  dir  $it") }
                        installer.members.forEach { out.println("  file ${it.name} ${it.size}") }
                        for (member in installer.members.filter { text.containsMatchIn(it.name) && it.size < 65536 }) {
                            out.println("--- ${member.name}")
                            out.println(installer.open(member).use { String(it.readBytes(), Charsets.ISO_8859_1) })
                        }
                    }
            }
        }
        return JSONObject().put("status", "dumped").put("detail", target.path)
    }

    private fun describe(failure: Throwable): String =
        "${failure::class.simpleName}: ${failure.message}" +
            generateSequence(failure.cause) { it.cause }.joinToString("") { " | ${it::class.simpleName}: ${it.message}" }

    private companion object {
        const val DEVICE_LANGUAGE = "en-US"
    }
}
