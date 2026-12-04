package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.mrjackspade.kairo.frontend.ChdImage
import com.mrjackspade.kairo.frontend.DiscDescriptors
import com.mrjackspade.kairo.frontend.DocumentTreeWalker
import com.mrjackspade.kairo.frontend.DurableFiles
import com.mrjackspade.kairo.frontend.R as FrontendR
import com.mrjackspade.kairo.frontend.ExternalGameFile
import com.mrjackspade.kairo.frontend.GameKey
import com.mrjackspade.kairo.frontend.LibraryScanPipeline
import com.mrjackspade.kairo.frontend.LibraryItem
import com.mrjackspade.kairo.frontend.text
import com.mrjackspade.kairo.frontend.VersionedLibraryCache
import com.mrjackspade.kairo.frontend.readOptionalText
import com.mrjackspade.kairo.frontend.readText
import com.mrjackspade.kairo.frontend.writeOptionalText
import com.mrjackspade.kairo.frontend.writeText
import org.json.JSONObject
import com.mrjackspade.kairo.frontend.FolderListings
import com.mrjackspade.kairo.frontend.ScanDepth
import com.mrjackspade.kairo.frontend.UiText
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** User selected DOS files and folders; no game data is packaged with the app. */
class DosLibrary(private val context: Context,
                 /** What games' own files give them: a Collection Chamber game's launch (DosFilesRecords). */
                 private val filesRecords: DosFilesRecords,
                 /** A record was added to [filesRecords]: the catalog resolves games again. */
                 private val filesChanged: () -> Unit) {
    val hashCount: Int get() = scanPipeline.hashCount
    companion object {
        /** A new game's path in the games folder: the zip its drive is saved to (saveBlank). */
        fun blankPath(name: String) = "$name.zip"

        private val installedSuffix = Regex(" - Installed(?:\\.zip)?$", RegexOption.IGNORE_CASE)

        private fun archiveStem(name: String) = name.substringBeforeLast('.')

        private fun isInstalledArchive(name: String) =
            installedSuffix.containsMatchIn(archiveStem(name))
    }

    data class Game(
        override val id: String,
        override val uri: String,
        override val path: String,
        val folder: Boolean,
        val rootFolder: Boolean = false,
        val fingerprint: String,
        override val contentId: String?,
        override val error: String? = null,
        val installer: Boolean = false,
        val external: Boolean = false,
        override val catalogId: String? = contentId,
        /** The game picked from a collection; never cached, a launch picks it. */
        override val member: String? = null,
        /** A new game on an empty C: drive (MainActivity.startBlankGame), not in the games folder until it holds a file. */
        val blank: Boolean = false,
        /** The game's name as its own files give it (a GOG setup's manifest), shown in place of its file's. */
        val ownName: String? = null,
        /**
         * The fingerprint its files had when its content ID was read, once they have changed since; null
         * while they are those files. The ID stays the one the game was imported with (its catalog
         * record); a change to its files changes only what it plays ([filesStamp]).
         */
        val idFingerprint: String? = null,
        /**
         * A GOG setup a scan found no name for before a setup without GOG's manifest was named by its
         * installer (cache layout 6): the next scan reads its name again, its content ID kept. Never cached.
         */
        val nameUnread: Boolean = false
    ) : LibraryItem {
        /** What its files are now, for its drive (DosStagingStorage): its content ID while unchanged, else their fingerprint. */
        val filesStamp: String get() = if (idFingerprint == null) contentId!! else "dos-files-v1:$fingerprint"

        override val zipEntry: String? = null
        // Rows, search and comparisons read the name constantly; it is derived once.
        override val displayName: String by lazy {
            path.substringAfterLast('/').let {
                val stem = if (folder) it else archiveStem(it)
                if (installer && !isInstalledArchive(it)) "${ownName ?: stem} - Installer"
                else ownName ?: stem.replace(installedSuffix, "")
            }
        }
        // The name has no extension to drop: a dot in it is the game's ("Dr. Sulfur's Night Lab").
        override val nameTitle: String get() = displayName
        val title: String get() = displayName
        override val playable: Boolean get() = contentId != null && error == null
        override val mediaLabel: UiText get() = UiText.res(R.string.dos_game)
    }

    private val storeCache = VersionedLibraryCache(File(context.filesDir, "dos-library-v2.bin"), 7,
        64 * 1024 * 1024, 50_000, ::writeCacheRecord, ::readCacheRecord,
        VersionedLibraryCache.Legacy(File(context.filesDir, "dos-library-v1.json"), 2, "games",
            ::decodeLegacyEntry), mapOf(3 to ::readCacheRecordV3, 4 to ::readCacheRecordV4, 5 to ::readCacheRecordV5,
            6 to ::readCacheRecordV6))
    private val walker = DocumentTreeWalker(context)
    /** The games folder's listings, so a launch lists only the folders that changed (ScanDepth). */
    private val folderListings = FolderListings(File(context.filesDir, "folder-listings-v1.json"))
    private val scanPipeline by lazy {
        LibraryScanPipeline(context, storeCache, Game::id, ::planScan, ::inspectScanWork,
            ::failedScanWork, ::describe, ::known, Game::path, cacheOrder = { entries -> entries.sortedWith(
                compareBy(String.CASE_INSENSITIVE_ORDER) { it.path }) })
    }
    private val cache = File(context.cacheDir, "dos-archives").apply { mkdirs() }
    private val documents = DosDocuments(context)
    private val installers = DosInstallers(context, documents, cache, ::keepFilesRecord,
        { game, tree, cancelled -> prepare(game, tree, cancelled) }, ::stage)

    /** Keeps [launch], what a game's files declare, under each of [contentIds]. */
    private fun keepFilesRecord(contentIds: Collection<String>, launch: DosClickteamLaunch.Launch?) {
        if (launch == null) return
        filesRecords.put(contentIds, DosFilesRecords.record(launch))
        filesChanged()
    }
    /** Which installer each program of the folder is, by path, size and time (planScan). */
    private val installerProbes = DosInstallerProbes(File(context.filesDir, "installer-probes-v2.json"))
        // v1 kept only whether a program was a Collection Chamber installer, from before GOG setups were found.
        .also { File(context.filesDir, "installer-probes-v1.json").delete() }
    // The Disks page's drives (prepareMedia), beside the game's own prepared copy: kept, as other
    // apps keep a disk's working copy, so a disk keeps what a game writes to it.
    private val mediaCache = File(context.filesDir, "dos-media")
    // A 7z archive is listed as a ZIP is, and runs from a ZIP made from it (prepare).
    private val archiveExtensions = setOf("zip", "dosz", "7z")
    /** A [blank] game's content: none. */
    private val BLANK_CONTENT = "sha256-dos-manifest-v1:" + "0".repeat(64)
    private val executableExtensions = setOf("exe", "com", "bat")
    private val otherExtensions = setOf("iso", "cue", "chd", "img", "ima", "vhd", "jrc")
    /** A CUE sheet's track data is the BIN beside it under its name; the sheet's content ID hashes it. */
    private val discs = DiscDescriptors(mapOf("cue" to listOf("bin")))

    fun cached(tree: Uri): List<Game> = scanPipeline.cached(tree)

    /** Saves a library edited without a scan, such as after an install. */
    fun store(tree: Uri, entries: List<Game>) = scanPipeline.store(tree, entries)

    /** [entries] with [game] added or replaced, in scan order. */
    fun withGame(entries: List<Game>, game: Game): List<Game> =
        scanPipeline.inScanOrder(entries.filter { it.id != game.id } + game)

    /** Inspect a launcher-provided file using the same content IDs as a library scan. */
    fun inspectExternal(file: ExternalGameFile, cancelled: AtomicBoolean): Game {
        val type = extension(file.name)
        require(type in archiveExtensions + executableExtensions + otherExtensions) {
            context.getString(R.string.unsupported_file, file.name)
        }
        require(!discs.isDescriptor(file.name)) {
            context.getString(FrontendR.string.kairo_disk_needs_track_data, file.name)
        }
        val source = DocumentTreeWalker.FileEntry(file.uri, file.name, file.size, file.modified)
        val inspection = if (type in archiveExtensions) {
            DosContentHash.inspectZipDocument(context, file.uri, cancelled, sevenZ = type == "7z")
        } else null
        // An installer granted alone: its parts, if it has any, are not readable here.
        val setup = if (type == "exe") DosSetupKind.probe(context, file.name, file.uri) else null
        val inspected = setup?.inspect(context, file.name, file.uri, emptyList())
        val contentId = inspection?.contentId ?: inspected?.contentId ?: hashSource(source, cancelled)
        val installer = setup != null || inspection?.exodosSource == true &&
            !isInstalledArchive(file.name)
        val installed = inspection?.comment?.let { installedArchive(it, file.uri, contentId) }
        // Keyed by its path relative to the library folder, or its URI where it has none (Kairo#56).
        return Game(file.key, file.uri.toString(), file.name,
            false, false, "${file.size}:${file.modified}", contentId, null, installer, true,
            catalogId = installed?.installer ?: contentId, ownName = inspected?.gameName ?: installed?.name)
    }

    /** What an installed archive's comment records: the installer it came from, and the game's name a GOG setup's gives. */
    private class InstalledFrom(val installer: String, val name: String?)

    /**
     * The installer the archive at [uri] (its content ID [contentId]) was installed from, as its
     * [comment] records it; null for any other archive. It keeps the installer's catalog record, and
     * the launch its installer's shortcuts give (a Collection Chamber installer's; a GOG setup's from
     * before GOG's manifests), read from its own files when no record has it yet. A GOG setup's
     * manifest gives its launch as it starts.
     */
    private fun installedArchive(comment: String, uri: Uri, contentId: String): InstalledFrom? {
        DosClickteam.installed(comment)?.let { installed ->
            if (!filesRecords.has(contentId))
                keepFilesRecord(listOf(installed.installer, contentId), DosArchiveLaunch.launch(context, uri, installed.entries, false))
            return InstalledFrom(installed.installer, null)
        }
        DosGogSetup.installed(comment)?.let { installed ->
            if (installed.entries.isNotEmpty() && !filesRecords.has(contentId))
                keepFilesRecord(listOf(installed.installer, contentId), DosArchiveLaunch.launch(context, uri, installed.entries, true))
            return InstalledFrom(installed.installer, installed.name)
        }
        return null
    }

    /** A new game [name] on an empty C: drive, which [saveBlank] writes to the games folder as `<name>.zip`. */
    fun blank(name: String) = Game(blankPath(name), "", blankPath(name), folder = false, fingerprint = "",
        contentId = BLANK_CONTENT, blank = true)

    /**
     * Writes the files a [blank] game's C: drive holds ([drive], its overlay) to the games folder
     * as its `<name>.zip`, the game the library lists from now on; null when the drive holds none.
     */
    fun saveBlank(game: Game, drive: File, tree: Uri, cancelled: AtomicBoolean): Game? {
        require(game.blank) { "${game.path} is not a new game" }
        val files = drive.walkTopDown().filter { it.isFile && !it.name.startsWith("DBOVERLAY", true) }.toList()
        if (files.isEmpty()) return null
        val root = DocumentsContract.getTreeDocumentId(tree)
        check(childId(tree, root, game.path, false) == null) { context.getString(R.string.blank_game_exists, game.path) }
        val created = DocumentsContract.createDocument(context.contentResolver,
            DocumentsContract.buildDocumentUriUsingTree(tree, root), "application/zip", game.path)
            ?: error(context.getString(R.string.blank_game_not_saved, game.path))
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(created))
        context.contentResolver.openOutputStream(uri, "wt")?.use { output ->
            ZipOutputStream(output).use { zip ->
                files.sortedBy { it.path }.forEach { file ->
                    zip.putNextEntry(ZipEntry(file.relativeTo(drive).invariantSeparatorsPath))
                    file.inputStream().use { copyChecked(it, zip, cancelled) }
                    zip.closeEntry()
                }
            }
        } ?: error(context.getString(R.string.blank_game_not_saved, game.path))
        return Game(game.path, uri.toString(), game.path, folder = false, fingerprint = "",
            contentId = DosContentHash.zipDocument(context, uri, cancelled))
    }

    /** A folder the player picked for a Disks drive (MainActivity.mediaSlots), read as a folder game is. */
    fun inspectExternalFolder(tree: Uri, cancelled: AtomicBoolean): Game {
        val files = walker.scan(tree, cancelled, { true }, {}).files
        val name = DocumentsContract.getTreeDocumentId(tree).substringAfterLast(':').substringAfterLast('/')
            .ifEmpty { DocumentsContract.getTreeDocumentId(tree) }
        return Game(tree.toString(), tree.toString(), name, folder = true, fingerprint = "",
            contentId = DosContentHash.documents(context, files, cancelled), external = true)
    }

    /**
     * What a Disks drive opens for [game], kept apart from the running game's copy (prepare): an
     * image as itself, an archive or a folder as a folder of its files. Made again when its source changed.
     */
    fun prepareMedia(game: Game, tree: Uri?, cancelled: AtomicBoolean): File {
        require(game.playable) { "Game is not ready" }
        val type = extension(game.path)
        val image = !game.folder && type in otherExtensions
        if (image && isDisc(game.path)) return prepareDisc(game, tree, File(mediaCache, "${preparedStem(game)}-disc"), cancelled)
        val target = File(mediaCache, preparedStem(game) + if (image) ".$type" else "")
        if (target.exists()) return target
        target.parentFile!!.mkdirs()
        if (image) {
            val copied = copySource(DocumentTreeWalker.FileEntry(Uri.parse(game.uri), game.path, -1, 0), cancelled)
            try {
                require(copied.renameTo(target)) { "Could not prepare ${game.path}" }
            } finally { copied.delete() }
            return target
        }
        val pending = File(mediaCache, target.name + ".part")
        pending.deleteRecursively()
        try {
            if (game.folder) {
                val files = if (game.external) walker.scan(Uri.parse(game.uri), cancelled, { true }, {}).files
                    else walker.scan(tree ?: error(context.getString(R.string.choose_dos_folder_for_game)),
                        cancelled, { true }, {}).files.filter { game.rootFolder || it.path.startsWith("${game.path}/") }
                        .let { if (game.rootFolder) it else folderMembers(game.path, it) }
                val prefix = files.map { it.path.substringBefore('/') }.distinct().singleOrNull()
                    ?.takeIf { root -> files.all { it.path.startsWith("$root/") } }?.plus("/") ?: ""
                files.forEach { item ->
                    val file = File(pending, item.path.removePrefix(prefix))
                    require(file.canonicalPath.startsWith(pending.canonicalPath + File.separator)) {
                        context.getString(R.string.game_archive_unsafe)
                    }
                    file.parentFile!!.mkdirs()
                    context.contentResolver.openInputStream(item.uri)?.use { input ->
                        file.outputStream().use { copyChecked(input, it, cancelled) }
                    } ?: error("Unable to read ${item.path}")
                }
            } else {
                // Not through prepare, which keeps only one prepared copy: the running game's.
                val copied = copySource(DocumentTreeWalker.FileEntry(Uri.parse(game.uri), game.path, -1, 0), cancelled)
                val archive = if (type != "7z") copied else File.createTempFile("dos-", ".zip.part", mediaCache).also { zip ->
                    try { DosZip.sevenZToZip(copied, zip, cancelled) } finally { copied.delete() }
                }
                try {
                    DosZip.open(archive).use { zip ->
                        zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                            val file = File(pending, entry.name.replace('\\', '/'))
                            require(file.canonicalPath.startsWith(pending.canonicalPath + File.separator)) {
                                context.getString(R.string.game_archive_unsafe)
                            }
                            file.parentFile!!.mkdirs()
                            zip.getInputStream(entry).use { input -> file.outputStream().use { copyChecked(input, it, cancelled) } }
                        }
                    }
                } finally { archive.delete() }
            }
            require(pending.renameTo(target)) { "Could not prepare ${game.path}" }
        } finally { pending.deleteRecursively() }
        return target
    }

    private sealed interface ScanWork {
        /** A file game; a CUE sheet's [data] is its track data in order, empty when it is not there. */
        data class Archive(val file: DocumentTreeWalker.FileEntry,
                           val data: List<DocumentTreeWalker.FileEntry> = emptyList()) : ScanWork
        /** A folder game: [root] is its path in the games folder ("@root" for the games folder itself). */
        data class Folder(val tree: Uri, val root: String,
                          val members: List<DocumentTreeWalker.FileEntry>) : ScanWork
        /**
         * An installer of [kind]: its [program] and its [parts] in order (DosSetupKind.parts). A
         * program whose probe failed has no [kind]: its inspection probes it again, to fail with why.
         */
        data class Installer(val program: DocumentTreeWalker.FileEntry,
                             val parts: List<DocumentTreeWalker.FileEntry>, val kind: DosSetupKind?) : ScanWork
    }

    fun scan(tree: Uri, depth: ScanDepth, cancelled: AtomicBoolean,
             progress: (String) -> Unit): List<Game> =
        scanPipeline.scan(tree, depth, cancelled, progress)

    private fun planScan(tree: Uri, depth: ScanDepth, cancelled: AtomicBoolean,
                         progress: (String) -> Unit): LibraryScanPipeline.Plan<ScanWork, Game> {
        val source = walker.scan(tree, cancelled, { true }, progress, folderListings, depth)
        // Installers, with their parts, are games of their own; the rest of the folder is laid out as before.
        val installerWork = installers(source.files, cancelled)
        val claimed = installerWork.flatMap { listOf(it.program) + it.parts }.mapTo(HashSet()) { it.path }
        // GOG installs, wherever they are, are folder games of their own with everything in them.
        val gogWork = gogInstalls(tree, source.files.filter { it.path !in claimed })
        gogWork.flatMap { it.members }.mapTo(claimed) { it.path }
        val all = source.files.filter { it.path !in claimed }
        val rootFiles = all.filter { !it.path.contains('/') }
        val containsArchives = all.any { extension(it.path) in archiveExtensions }
        val rootGame = (rootFiles.size > 1 || all.any { it.path.contains('/') }) &&
            rootFiles.any { extension(it.path) in executableExtensions } &&
            !containsArchives &&
            rootFiles.none { extension(it.path) in otherExtensions }
        val nested = all.filter { it.path.contains('/') }.groupBy { it.path.substringBefore('/') }
        val folderGroups = if (rootGame) mapOf("@root" to all) else nested.filterValues {
            members -> members.any { extension(it.path) in executableExtensions } &&
                members.none { extension(it.path) in archiveExtensions } &&
                members.asSequence().map { it.path.substringAfter('/').substringBefore('/') }
                    .distinct().take(513).count() <= 512
        }
        val archives = if (rootGame) emptyList() else all.filter { item ->
            val type = extension(item.path)
            (type in archiveExtensions ||
                (type in otherExtensions + executableExtensions &&
                 (!containsArchives || !item.path.contains('/')))) &&
                (!item.path.contains('/') || item.path.substringBefore('/') !in folderGroups)
        }
        val work = ArrayList<ScanWork>(installerWork + gogWork)
        val byPath = all.associateBy { it.path.lowercase(Locale.ROOT) }
        work.addAll(archives.map { item ->
            ScanWork.Archive(item, if (discs.isDescriptor(item.path)) trackData(item, byPath) else emptyList())
        })
        folderGroups.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (root, members) ->
            work.add(ScanWork.Folder(tree, root, members))
        }
        val folderErrors = source.folders.map { folder ->
            Game(folder.path, folder.uri.toString(), folder.path,
                true, false, "", null, context.getString(R.string.unreadable_folder, folder.message))
        }
        return LibraryScanPipeline.Plan(work, finalEntries = folderErrors)
    }

    /**
     * The installers among [files] (DosSetupKind), with their parts beside them. Every program's
     * bytes decide, read from its headers ([installerProbes] keeps the answer, so a later scan
     * reads only new or changed programs): a folder may hold several installers.
     */
    private fun installers(files: List<DocumentTreeWalker.FileEntry>, cancelled: AtomicBoolean): List<ScanWork.Installer> {
        val found = ArrayList<ScanWork.Installer>()
        for (members in files.groupBy { it.path.substringBeforeLast('/', "") }.values) {
            val siblings = members.associateBy { it.path.substringAfterLast('/').lowercase(Locale.ROOT) }
            for (program in members) {
                if (extension(program.path) != "exe") continue
                val name = program.path.substringAfterLast('/')
                require(!cancelled.get()) { "Cancelled" }
                // A program that cannot be read is listed as an installer, whose inspection then
                // fails with why, on its own entry; it is not kept, so the next scan reads it again.
                val probed = runCatching { installerProbes.kind(program) { DosSetupKind.probe(context, name, program.uri) } }
                if (probed.isFailure) { found += ScanWork.Installer(program, emptyList(), null); continue }
                val kind = probed.getOrThrow() ?: continue
                found += ScanWork.Installer(program, kind.parts(name, siblings).map { it.second }, kind)
            }
        }
        installerProbes.save()
        return found
    }

    /**
     * The GOG installs among [files]: each folder holding a file named as GOG's manifest
     * ([DosGogInstall]), with every file in it. Nothing is read here: the manifest is read when the
     * game starts (MainActivity.startGame).
     */
    private fun gogInstalls(tree: Uri, files: List<DocumentTreeWalker.FileEntry>): List<ScanWork.Folder> =
        DosGogInstall.installFolders(files.map { it.path }).map { folder ->
            ScanWork.Folder(tree, folder.ifEmpty { "@root" }, files.filter { folder.isEmpty() || it.path.startsWith("$folder/") })
        }

    private fun installerFingerprint(work: ScanWork.Installer) =
        (listOf(work.program) + work.parts).joinToString(":") { "${it.size}:${it.modified}" }

    /** An installer, named by its file list; one missing a part its files need fails with that part's name. */
    private fun inspectInstaller(work: ScanWork.Installer, scan: LibraryScanPipeline.ScanContext<Game>): List<Game> {
        val item = work.program
        val name = item.path.substringAfterLast('/')
        // A program the scan could not probe: probed again here, so its failure is its entry's error.
        val kind = work.kind ?: DosSetupKind.probe(context, name, item.uri) ?: return emptyList()
        val fingerprint = installerFingerprint(work)
        val old = scan.prior[item.path]
        val known = knownContent(old, fingerprint, kind.prefix)
        val parts = work.parts.map { it.path.substringAfterLast('/').lowercase(Locale.ROOT) to it.uri }
        val inspection = known?.let {
            // Its ID stays the one it was imported with; only a name an earlier rule could not find is read again.
            DosSetupKind.Inspection(it.contentId, if (old!!.nameUnread) kind.gameName(context, name, item.uri, parts) else old.ownName)
        } ?: run {
            scan.hashStarted(item.path)
            kind.inspect(context, name, item.uri, parts)
        }
        return listOf(Game(item.path, item.uri.toString(), item.path, false, false, fingerprint, inspection.contentId, null,
            installer = true, catalogId = catalogId(scan, item.path, inspection.contentId), ownName = inspection.gameName,
            idFingerprint = known?.idFingerprint))
    }

    private fun describe(work: ScanWork): String = when (work) {
        is ScanWork.Archive -> work.file.path
        is ScanWork.Folder -> folderDisplay(work)
        is ScanWork.Installer -> work.program.path
    }

    /** A game the library has scanned before keeps its identity; only Recheck all files hashes it again. */
    private fun known(work: ScanWork, scan: LibraryScanPipeline.ScanContext<Game>): Boolean = when (work) {
        is ScanWork.Archive -> scan.prior[work.file.path] != null
        is ScanWork.Folder -> scan.prior[folderId(work)] != null
        is ScanWork.Installer -> scan.prior[work.program.path] != null
    }

    /** A known game's [contentId], the one it was imported with, and its [idFingerprint] (Game.idFingerprint). */
    private class Known(val contentId: String, val idFingerprint: String?)

    /** [old]'s content ID, when it is a game this scan need not read again: never, once imported (Kairo#46). */
    private fun knownContent(old: Game?, fingerprint: String, prefix: String): Known? {
        if (old == null || old.contentId == null || old.error != null || !old.contentId.startsWith(prefix)) return null
        return Known(old.contentId, (old.idFingerprint ?: old.fingerprint).takeIf { it != fingerprint })
    }

    private fun inspectScanWork(work: ScanWork,
                                scan: LibraryScanPipeline.ScanContext<Game>): List<Game> =
        when (work) {
            is ScanWork.Archive -> if (discs.isDescriptor(work.file.path)) inspectDisc(work, scan)
                else inspectArchive(work.file, scan)
            is ScanWork.Folder -> inspectFolder(work, scan)
            is ScanWork.Installer -> inspectInstaller(work, scan)
        }

    private fun inspectArchive(item: DocumentTreeWalker.FileEntry,
                               scan: LibraryScanPipeline.ScanContext<Game>): List<Game> {
        val id = item.path
        val fingerprint = "${item.size}:${item.modified}"
        val old = scan.prior[id]
        var installer = old?.installer == true &&
            !isInstalledArchive(item.path.substringAfterLast('/'))
        // What a Collection Chamber installer installed: it keeps the installer's catalog record.
        var installedFrom: String? = null
        // The game's name an installed GOG setup's comment records; kept with the content ID.
        var ownName: String? = null
        val known = knownContent(old, fingerprint, if (extension(item.path) in archiveExtensions)
                "sha256-dos-manifest-v1:" else "sha256-dos-file-v1:")
        val contentId = known?.contentId?.also { ownName = old!!.ownName } ?: run {
            scan.hashStarted(item.path)
            if (extension(item.path) in archiveExtensions) {
                val inspection = DosContentHash.inspectZipDocument(
                    context, item.uri, scan.cancelled, sevenZ = extension(item.path) == "7z")
                installer = inspection.exodosSource &&
                    !isInstalledArchive(item.path.substringAfterLast('/'))
                inspection.comment?.let { installedArchive(it, item.uri, inspection.contentId) }?.let { installed ->
                    installedFrom = installed.installer
                    ownName = installed.name
                }
                inspection.contentId
            } else hashSource(item, scan.cancelled)
        }
        return listOf(Game(id, item.uri.toString(), item.path, false, false,
            fingerprint, contentId, null, installer,
            catalogId = scan.earlier[id]?.catalogId ?: installedFrom ?: contentId, ownName = ownName,
            idFingerprint = known?.idFingerprint))
    }

    /** A CUE sheet, named by its track data's content; an error entry when the data is not beside it. */
    private fun inspectDisc(work: ScanWork.Archive, scan: LibraryScanPipeline.ScanContext<Game>): List<Game> {
        val item = work.file
        if (work.data.isEmpty()) return listOf(Game(item.path, item.uri.toString(), item.path, false, false, "", null,
            context.getString(FrontendR.string.kairo_disk_needs_track_data, item.path.substringAfterLast('/'))))
        val fingerprint = "${item.size}:${item.modified}" + work.data.joinToString("") { ":${it.size}:${it.modified}" }
        val known = knownContent(scan.prior[item.path], fingerprint, "sha256-dos-file-v1:")
        val contentId = known?.contentId ?: run {
            scan.hashStarted(item.path)
            hashDocuments(work.data, scan.cancelled)
        }
        return listOf(Game(item.path, item.uri.toString(), item.path, false, false,
            fingerprint, contentId, null, catalogId = catalogId(scan, item.path, contentId), idFingerprint = known?.idFingerprint))
    }

    /**
     * [game]'s CUE sheet and its track data, copied into [target] under their own names, where the
     * sheet's FILE lines find the data; returns the sheet. The data is verified against the content ID.
     */
    private fun prepareDisc(game: Game, tree: Uri?, target: File, cancelled: AtomicBoolean): File {
        if (isChd(game.path)) return prepareChd(game, target, cancelled)
        val sheetName = game.path.substringAfterLast('/')
        if (target.isDirectory) return File(target, sheetName)
        val data = trackData(tree ?: error(context.getString(R.string.choose_dos_folder_for_game)), game.path)
        val pending = File(target.parentFile, target.name + ".part")
        pending.deleteRecursively()
        try {
            pending.mkdirs()
            data.forEach { (dataPath, dataUri) ->
                context.contentResolver.openInputStream(dataUri)?.use { input ->
                    File(pending, dataPath.substringAfterLast('/')).outputStream().use { copyChecked(input, it, cancelled) }
                } ?: error("Unable to read $dataPath")
            }
            val sheet = copySource(DocumentTreeWalker.FileEntry(Uri.parse(game.uri), game.path, -1, 0), cancelled)
            try {
                require(sheet.renameTo(File(pending, sheetName))) { "Could not prepare ${game.path}" }
            } finally { sheet.delete() }
            DurableFiles.sync(pending)
            require(pending.renameTo(target)) { "Could not prepare ${game.path}" }
        } finally { pending.deleteRecursively() }
        return File(target, sheetName)
    }

    /** A disc: a CUE sheet with its track data, or a CD kept as a CHD (KairoDos#146). */
    private fun isDisc(path: String) = discs.isDescriptor(path) || isChd(path)

    private fun isChd(path: String) = extension(path) == "chd"

    /** The cue sheet a disc's prepared folder holds: its own, or the one written for a CHD. */
    private fun sheetName(path: String) = path.substringAfterLast('/').let { name ->
        if (isChd(name)) name.substringBeforeLast('.') + ".cue" else name
    }

    /**
     * [game], a CHD, as the disc image it was made from (the BIN its content ID hashes, shared
     * ChdImage) and that image's cue sheet in [target], which DOSBox mounts as it mounts a BIN/CUE;
     * returns the sheet.
     */
    private fun prepareChd(game: Game, target: File, cancelled: AtomicBoolean): File {
        val sheet = File(target, sheetName(game.path))
        if (target.isDirectory) return sheet
        val binName = sheet.name.substringBeforeLast('.') + ".bin"
        val pending = File(target.parentFile, target.name + ".part")
        pending.deleteRecursively()
        try {
            pending.mkdirs()
            openChd(Uri.parse(game.uri), game.path) { chd ->
                File(pending, binName).outputStream().use { output -> chd.inputStream().use { copyChecked(it, output, cancelled) } }
                File(pending, sheet.name).writeText(chd.cue(binName))
            }
            DurableFiles.sync(pending)
            require(pending.renameTo(target)) { "Could not prepare ${game.path}" }
        } finally { pending.deleteRecursively() }
        return sheet
    }

    private fun <T> openChd(uri: Uri, path: String, read: (ChdImage) -> T): T =
        (context.contentResolver.openFileDescriptor(uri, "r") ?: error("Unable to read $path")).use { document ->
            ChdImage.open(document).use(read)
        }

    /** A source's content ID: its bytes, or a CHD's disc image, which its BIN/CUE has too. */
    private fun hashSource(source: DocumentTreeWalker.FileEntry, cancelled: AtomicBoolean): String =
        if (isChd(source.path)) openChd(source.uri, source.path) { fileId(it.inputStream(), cancelled).first }
        else hashDocument(source, cancelled)

    /**
     * A CUE sheet's track data among the scanned files [byPath] (lower-case paths): the BIN under its
     * own name, else the files its FILE lines name, in order; empty when it has none, which fails its entry alone.
     */
    private fun trackData(sheet: DocumentTreeWalker.FileEntry,
                          byPath: Map<String, DocumentTreeWalker.FileEntry>): List<DocumentTreeWalker.FileEntry> {
        discs.dataOf(sheet.path, byPath)?.let { return listOf(it) }
        if (!discs.isCue(sheet.path)) return emptyList()
        val text = context.contentResolver.openInputStream(sheet.uri)?.use { String(it.readBytes()) } ?: return emptyList()
        return discs.filesOf(sheet.path, text, byPath).orEmpty()
    }

    /** The track data of the CUE sheet at [sheet] in the games folder [tree], in order: each one's path and document. */
    private fun trackData(tree: Uri, sheet: String): List<Pair<String, Uri>> {
        val folder = sheet.substringBeforeLast('/', "")
        var parent = DocumentsContract.getTreeDocumentId(tree)
        if (folder.isNotEmpty()) folder.split('/').forEach { name ->
            parent = childId(tree, parent, name, true) ?: error(context.getString(R.string.game_folder_moved))
        }
        val children = HashMap<String, Pair<String, String>>()
        context.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent),
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) children[cursor.getString(1).lowercase(Locale.ROOT)] = cursor.getString(1) to cursor.getString(0)
        } ?: error(context.getString(R.string.game_folder_moved))
        val sheetName = sheet.substringAfterLast('/')
        val files = discs.dataOf(sheetName, children)?.let { listOf(it) } ?: if (!discs.isCue(sheetName)) null else {
            val (_, sheetId) = children[sheetName.lowercase(Locale.ROOT)] ?: error(context.getString(R.string.game_folder_moved))
            val text = context.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, sheetId))
                ?.use { String(it.readBytes()) } ?: error(context.getString(R.string.game_folder_moved))
            discs.filesOf(sheetName, text, children)
        } ?: error(context.getString(FrontendR.string.kairo_disk_needs_track_data, sheetName))
        return files.map { (name, id) ->
            (if (folder.isEmpty()) name else "$folder/$name") to DocumentsContract.buildDocumentUriUsingTree(tree, id)
        }
    }

    /** A folder game's key is its folder; a game that is the whole library folder has the empty path. */
    private fun folderId(work: ScanWork.Folder) = if (work.root == "@root") "" else work.root

    /** The content this key was first scanned with, kept through later edits for its catalog record. */
    private fun catalogId(scan: LibraryScanPipeline.ScanContext<Game>, id: String, contentId: String?) =
        scan.earlier[id]?.catalogId ?: contentId

    private fun folderFingerprint(work: ScanWork.Folder) =
        sha256(work.members.sortedBy { it.path }.joinToString("\u0000") {
            "${it.path}:${it.size}:${it.modified}"
        })

    private fun folderDisplay(work: ScanWork.Folder) = if (work.root == "@root")
        work.tree.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "DOS game"
        else work.root

    private fun folderUri(work: ScanWork.Folder): Uri = if (work.root == "@root") work.tree else {
        // A GOG install may be in a folder of its own: each step is looked up.
        val child = work.root.split('/').fold(DocumentsContract.getTreeDocumentId(work.tree)) { parent, name ->
            childId(work.tree, parent, name, true) ?: error(context.getString(R.string.game_folder_moved))
        }
        DocumentsContract.buildDocumentUriUsingTree(work.tree, child)
    }

    /**
     * A folder game's files as its content ID reads them: from the folder holding it, so a game in a
     * folder of its own (a GOG install, `GOG/Arena`) has the ID it has at the top of the games folder.
     */
    private fun folderMembers(path: String, files: List<DocumentTreeWalker.FileEntry>): List<DocumentTreeWalker.FileEntry> {
        val parent = path.substringBeforeLast('/', "")
        return if (parent.isEmpty()) files else files.map { it.copy(path = it.path.removePrefix("$parent/")) }
    }

    private fun inspectFolder(work: ScanWork.Folder,
                              scan: LibraryScanPipeline.ScanContext<Game>): List<Game> {
        val id = folderId(work)
        val fingerprint = folderFingerprint(work)
        val old = scan.prior[id]
        val known = knownContent(old, fingerprint, "sha256-dos-manifest-v1:")
        val contentId = known?.contentId ?: run {
            scan.hashStarted(folderDisplay(work))
            DosContentHash.documents(context, if (work.root == "@root") work.members else folderMembers(work.root, work.members),
                scan.cancelled)
        }
        return listOf(Game(id, folderUri(work).toString(), folderDisplay(work), true,
            work.root == "@root", fingerprint, contentId, catalogId = catalogId(scan, id, contentId),
            idFingerprint = known?.idFingerprint))
    }

    private fun failedScanWork(work: ScanWork, scan: LibraryScanPipeline.ScanContext<Game>,
                               error: Exception): List<Game> = when (work) {
        is ScanWork.Archive -> {
            val item = work.file
            val installer = scan.prior[item.path]?.installer == true &&
                !isInstalledArchive(item.path.substringAfterLast('/'))
            listOf(Game(item.path, item.uri.toString(), item.path,
                false, false, "${item.size}:${item.modified}", null,
                error.message ?: context.getString(R.string.unreadable_game), installer,
                catalogId = scan.earlier[item.path]?.catalogId))
        }
        is ScanWork.Folder -> listOf(Game(folderId(work),
            runCatching { folderUri(work) }.getOrDefault(work.tree).toString(),
            folderDisplay(work), true, work.root == "@root", folderFingerprint(work),
            null, error.message ?: context.getString(R.string.unreadable_game_folder),
            catalogId = scan.earlier[folderId(work)]?.catalogId))
        is ScanWork.Installer -> listOf(Game(work.program.path, work.program.uri.toString(), work.program.path,
            false, false, installerFingerprint(work), null, error.message ?: context.getString(R.string.unreadable_game),
            installer = true, catalogId = scan.earlier[work.program.path]?.catalogId))
    }

    /** Installs [game], an installer of the games folder [tree], beside it (DosInstallers). */
    fun install(game: Game, tree: Uri, cancelled: AtomicBoolean,
                progress: (String) -> Unit = {}): Game = installers.install(game, tree, cancelled, progress)

    /** Keep the installed copy private when the launcher only grants one source file. */
    fun installExternal(game: Game, cancelled: AtomicBoolean,
                        progress: (String) -> Unit = {}): Game = installers.installExternal(game, cancelled, progress)

    /** Removes the installer [game] of the games folder [tree], once [installed] is there intact. */
    fun deleteInstaller(game: Game, installed: Game, tree: Uri) = installers.deleteInstaller(game, installed, tree)

    /** Remove the selected source document, rather than only hiding its catalog entry. */
    fun deleteSource(game: Game) {
        require(!game.external && !game.rootFolder) {
            context.getString(R.string.game_not_removable)
        }
        val uri = Uri.parse(game.uri)
        require(DocumentsContract.isDocumentUri(context, uri)) {
            context.getString(R.string.game_not_removable)
        }
        require(DocumentsContract.deleteDocument(context.contentResolver, uri)) {
            context.getString(R.string.game_delete_refused)
        }
        cache.listFiles()?.filter { it.name.startsWith("${game.key.hashName}-") }?.forEach { it.delete() }
    }

    private fun childId(tree: Uri, parentId: String, name: String, directory: Boolean): String? =
        documents.childId(tree, parentId, name, directory)

    /**
     * The name a prepared copy of [game] starts with: its key and its files as they are now
     * ([Game.filesStamp]), so a copy is made again once they change.
     */
    private fun preparedStem(game: Game) = "${game.key.hashName}-${sha256(game.filesStamp).take(16)}"

    /** Puts [source], an installed game's archive, where [prepare] finds [game]'s copy, so its first launch does not copy it again. */
    fun stage(game: Game, source: File) {
        val target = File(cache, "${preparedStem(game)}.zip")
        if (!target.isFile) require(source.renameTo(target)) { "Could not prepare ${game.path}" }
    }

    /**
     * A copy of [game]'s files to start from, as they are now. Nothing is read twice or checked: the
     * scan's fingerprint tells whether they changed (Game.filesStamp), and changed files are played.
     */
    fun prepare(game: Game, tree: Uri?, cancelled: AtomicBoolean,
                wrapFolder: String? = null): File {
        require(game.playable) { "Game is not ready" }
        val type = extension(game.path)
        val outputType = if (game.folder || type in archiveExtensions + executableExtensions)
            "zip" else type
        if (wrapFolder != null) require(wrapFolder.isNotEmpty() &&
            wrapFolder.none { it == '/' || it == '\\' || it == ':' } &&
            wrapFolder != "." && wrapFolder != "..") { "Invalid game folder" }
        val wrapping = if (wrapFolder != null) "-parent" else ""
        val target = File(cache, "${preparedStem(game)}$wrapping.$outputType")
        val disc = !game.folder && isDisc(game.path)
        val discTarget = File(cache, target.name.substringBeforeLast('.') + "-disc")
        if (target.isFile) return target
        if (disc && discTarget.isDirectory) return File(discTarget, sheetName(game.path))
        // Only the game being started keeps a prepared copy; every other one is made again when played.
        cache.listFiles()?.filter { it.name != target.name && it.name != discTarget.name && !it.name.endsWith(".part") }
            ?.forEach { it.deleteRecursively() }
        if (disc) return prepareDisc(game, tree, discTarget, cancelled)
        fun keep(file: File): File {
            require(file.renameTo(target)) { "Could not prepare game" }
            return target
        }
        try { if (!game.folder) {
            val source = DocumentTreeWalker.FileEntry(Uri.parse(game.uri), game.path, -1, 0)
            val copied = copySource(source, cancelled).let { copy ->
                if (type != "7z") copy else {
                    val zip = File.createTempFile("dos-", ".zip.part", cache)
                    try {
                        DosZip.sevenZToZip(copy, zip, cancelled)
                    } catch (failure: Throwable) {
                        zip.delete()
                        throw failure
                    } finally { copy.delete() }
                    zip
                }
            }
            try {
                if (type in archiveExtensions + otherExtensions) {
                    if (type in archiveExtensions && wrapFolder != null &&
                        !hasOuterFolder(copied, wrapFolder)) {
                        val pending = File.createTempFile("dos-", ".zip.part", cache)
                        try {
                            DosZip.open(copied).use { input ->
                                ZipOutputStream(pending.outputStream()).use { output ->
                                    input.entries().asSequence().filterNot { it.isDirectory }
                                        .forEach { entry ->
                                            val name = entry.name.replace('\\', '/')
                                            require(!name.startsWith('/') &&
                                                name.split('/').all { it.isNotEmpty() &&
                                                    it != "." && it != ".." }) {
                                                context.getString(R.string.game_archive_unsafe)
                                            }
                                            output.putNextEntry(ZipEntry("$wrapFolder/$name"))
                                            input.getInputStream(entry).use {
                                                copyChecked(it, output, cancelled)
                                            }
                                            output.closeEntry()
                                        }
                                }
                            }
                            return keep(pending)
                        } finally { pending.delete() }
                    }
                    return keep(copied)
                }
                val pending = File.createTempFile("dos-", ".zip.part", cache)
                try {
                    ZipOutputStream(pending.outputStream()).use { zip ->
                        zip.putNextEntry(ZipEntry(game.path.substringAfterLast('/')))
                        copied.inputStream().use { copyChecked(it, zip, cancelled) }
                        zip.closeEntry()
                    }
                    return keep(pending)
                } finally { pending.delete() }
            } finally { copied.delete() }
        } else {
            val files = walker.scan(tree ?: error(context.getString(R.string.choose_dos_folder_for_game)),
                cancelled, { true }, {}).files.filter {
                if (game.rootFolder) true
                else it.path.startsWith("${game.path}/")
            }
            val pending = File.createTempFile("dos-", ".zip.part", cache)
            try {
                ZipOutputStream(pending.outputStream()).use { zip ->
                    files.sortedBy { it.path }.forEach { item ->
                        require(!cancelled.get()) { "Cancelled" }
                        val name = if (game.rootFolder) item.path else
                            item.path.removePrefix("${game.path}/")
                        if (!name.endsWith(".exo", true)) {
                            val packaged = if (wrapFolder == null) name else "$wrapFolder/$name"
                            zip.putNextEntry(ZipEntry(packaged))
                            context.contentResolver.openInputStream(item.uri)?.use {
                                copyChecked(it, zip, cancelled)
                            } ?: error("Unable to read $name")
                            zip.closeEntry()
                        }
                    }
                }
                return keep(pending)
            } finally { pending.delete() }
        }
        } catch (failure: Exception) {
            target.delete()
            throw failure
        }
    }

    fun hasOuterFolder(file: File, folder: String): Boolean = DosZip.open(file).use { archive ->
        val names = archive.entries().asSequence().filterNot { it.isDirectory }
            .map { it.name.replace('\\', '/') }.toList()
        names.isNotEmpty() && names.all { it.startsWith("$folder/", true) }
    }

    private fun copySource(source: DocumentTreeWalker.FileEntry,
                           cancelled: AtomicBoolean): File {
        require(source.size <= MAX_ARCHIVE_BYTES) { context.getString(R.string.game_too_large) }
        val temp = File.createTempFile("dos-", ".part", cache)
        try {
            context.contentResolver.openInputStream(source.uri)?.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        require(!cancelled.get()) { "Cancelled" }
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_ARCHIVE_BYTES) { context.getString(R.string.game_too_large) }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: error("Unable to read ${source.path}")
            if (source.size >= 0) require(temp.length() == source.size) { context.getString(R.string.game_changed_while_copying) }
            return temp
        } catch (failure: Exception) { temp.delete(); throw failure }
    }

    private fun copyChecked(input: java.io.InputStream, output: java.io.OutputStream,
                            cancelled: AtomicBoolean) {
        val buffer = ByteArray(65536)
        while (true) {
            require(!cancelled.get()) { "Cancelled" }
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
    }

    private fun hashDocument(source: DocumentTreeWalker.FileEntry,
                             cancelled: AtomicBoolean): String = hashDocuments(listOf(source), cancelled)

    /** The content ID of [sources]' bytes joined in order: a CUE's track files (KairoTowns#100). */
    private fun hashDocuments(sources: List<DocumentTreeWalker.FileEntry>, cancelled: AtomicBoolean): String {
        require(sources.sumOf { it.size } <= MAX_ARCHIVE_BYTES) { context.getString(R.string.game_too_large) }
        val hash = FileHash(cancelled)
        sources.forEach { source ->
            val read = context.contentResolver.openInputStream(source.uri)?.use { hash.add(it) }
                ?: error("Unable to read ${source.path}")
            if (source.size >= 0) require(read == source.size) { context.getString(R.string.game_changed_while_hashing) }
        }
        return hash.id()
    }

    /** The `sha256-dos-file-v1` ID of [input]'s bytes and their count, written to [output] as they are read. */
    private fun fileId(input: java.io.InputStream, cancelled: AtomicBoolean,
                       output: java.io.OutputStream? = null): Pair<String, Long> {
        val hash = FileHash(cancelled)
        val total = hash.add(input, output)
        return hash.id() to total
    }

    /** A `sha256-dos-file-v1` ID over the streams [add]ed, read one after another as one file. */
    private inner class FileHash(private val cancelled: AtomicBoolean) {
        private val digest = MessageDigest.getInstance("SHA-256")
        private val buffer = ByteArray(65536)
        private var total = 0L

        /** Reads [input] into the ID, writing it to [output] as it is read; returns its byte count. */
        fun add(input: java.io.InputStream, output: java.io.OutputStream? = null): Long {
            var read = 0L
            while (true) {
                require(!cancelled.get()) { "Cancelled" }
                val count = input.read(buffer)
                if (count < 0) break
                read += count
                total += count
                require(total <= MAX_ARCHIVE_BYTES) { context.getString(R.string.game_too_large) }
                digest.update(buffer, 0, count)
                output?.write(buffer, 0, count)
            }
            return read
        }

        fun id() = "sha256-dos-file-v1:${digest.digest().joinToString("") { "%02x".format(it) }}"
    }

    private fun writeCacheRecord(output: java.io.DataOutputStream, game: Game) = with(output) {
        writeText(game.id); writeText(game.uri); writeText(game.path)
        writeBoolean(game.folder); writeBoolean(game.rootFolder); writeText(game.fingerprint)
        writeOptionalText(game.contentId); writeOptionalText(game.error); writeBoolean(game.installer)
        writeOptionalText(game.catalogId); writeOptionalText(game.ownName); writeOptionalText(game.idFingerprint)
    }

    private fun readCacheRecord(input: java.io.DataInputStream) = with(input) {
        Game(readText(), readText(), readText(), readBoolean(), readBoolean(), readText(),
            readOptionalText(), readOptionalText(), readBoolean(), catalogId = readOptionalText(), ownName = readOptionalText(),
            idFingerprint = readOptionalText())
    }
    /** Version 6 named a GOG setup only by GOG's manifest: one it found none for has its name read again. */
    private fun readCacheRecordV6(input: java.io.DataInputStream) = readCacheRecord(input).let { game ->
        if (game.installer && game.ownName == null && DosSetupKind.of(game.contentId) == DosSetupKind.GOG)
            game.copy(nameUnread = true) else game
    }
    /** Version 5 did not record files changed since their ID was read. */
    private fun readCacheRecordV5(input: java.io.DataInputStream) = with(input) {
        Game(readText(), readText(), readText(), readBoolean(), readBoolean(), readText(),
            readOptionalText(), readOptionalText(), readBoolean(), catalogId = readOptionalText(), ownName = readOptionalText())
    }
    /** Version 4 kept no names: only GOG setups, which version 5 brought, have them. */
    private fun readCacheRecordV4(input: java.io.DataInputStream) = with(input) {
        Game(readText(), readText(), readText(), readBoolean(), readBoolean(), readText(),
            readOptionalText(), readOptionalText(), readBoolean(), catalogId = readOptionalText())
    }

    /**
     * Layout 3, from before games had keys: its ID hashed the entry's document. The key is the
     * path, and the content it was scanned with names its catalog record.
     */
    private fun readCacheRecordV3(input: java.io.DataInputStream) = with(input) {
        readText()
        keyed(Game("", readText(), readText(), readBoolean(), readBoolean(), readText(),
            readOptionalText(), readOptionalText(), readBoolean()))
    }

    /** The JSON cache that version 1.0.3 and earlier wrote. */
    private fun decodeLegacyEntry(item: JSONObject) = keyed(Game("", item.getString("uri"),
        item.getString("path"), item.optBoolean("folder"), item.optBoolean("rootFolder"),
        item.optString("fingerprint"), item.optString("contentId").takeIf { it.isNotEmpty() },
        item.optString("error").takeIf { it.isNotEmpty() }, item.optBoolean("installer")))

    private fun keyed(game: Game) = game.copy(id = if (game.rootFolder) "" else game.path)

    /** The ID [game]'s entry had before games had keys, which named its local save folder. */
    fun legacyEntryId(game: Game, tree: Uri?): String = when {
        game.folder -> sha256("$tree\u0000${if (game.rootFolder) "@root" else game.path}")
        // An external installed copy's file was named by that ID.
        game.external && game.uri.startsWith("file:") -> File(Uri.parse(game.uri).path!!).nameWithoutExtension
        else -> sha256(game.uri)
    }

    private fun extension(path: String) = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
    private val MAX_ARCHIVE_BYTES = 8L * 1024 * 1024 * 1024
    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
