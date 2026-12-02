// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.mrjackspade.kairo.frontend.GameKey
import com.mrjackspade.kairo.frontend.text
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The library's installers, each made into the game it installs on its first launch: an eXoDOS
 * source archive (its files copied to ` - Installed.zip`) or an installer program (DosSetupKind:
 * a Collection Chamber installer or a GOG setup, what it installs written to a ZIP, [installedName]).
 * The installed archive is an ordinary game of the folder; it keeps the installer's catalog record.
 */
internal class DosInstallers(private val context: Context, private val documents: DosDocuments, private val cache: File,
                             /** Keeps the launch an installer's files declare, under the installer's and its archive's IDs. */
                             private val keepLaunch: (Collection<String>, DosClickteamLaunch.Launch?) -> Unit,
                             /** DosLibrary.prepare: a game's verified copy in [cache]. */
                             private val prepare: (DosLibrary.Game, Uri?, AtomicBoolean) -> File) {

    /** Installs [game] beside it in the games folder [tree] and returns the installed game. */
    fun install(game: DosLibrary.Game, tree: Uri, cancelled: AtomicBoolean, progress: (String) -> Unit): DosLibrary.Game {
        require(game.installer && !game.folder && game.playable) { "Not an installer" }
        progress(context.getString(R.string.preparing_installer))
        val kind = DosSetupKind.of(game.contentId)
        return if (kind != null) installSetup(game, kind, tree, cancelled, progress)
            else installExodos(game, tree, cancelled, progress)
    }

    /** Materialize eXoDOS's ZIP extraction as a durable, separate archive. */
    private fun installExodos(game: DosLibrary.Game, tree: Uri, cancelled: AtomicBoolean, progress: (String) -> Unit): DosLibrary.Game {
        val source = prepare(game, tree, cancelled)
        return writeInstalled(game, tree, source, game.contentId!!, cancelled, progress)
    }

    /** What an installer program of [kind] installs, as a ZIP beside it. */
    private fun installSetup(game: DosLibrary.Game, kind: DosSetupKind, tree: Uri, cancelled: AtomicBoolean,
                             progress: (String) -> Unit): DosLibrary.Game {
        val parentId = documents.parentOf(tree, game.path, R.string.installer_folder_moved)
        val name = game.path.substringAfterLast('/')
        val parts = kind.parts(name, documents.files(tree, parentId)).map { (key, file) -> key to file.second }
        val unpacked = File.createTempFile("dos-install-", ".zip.part", cache)
        try {
            val launch = unpack(game, kind, name, parts, unpacked, cancelled, progress)
            val contentId = DosContentHash.zip({ context.text(it) }, unpacked, cancelled)
            keepLaunch(listOf(game.contentId!!, contentId), launch)
            return writeInstalled(game, tree, unpacked, contentId, cancelled, progress)
        } finally { unpacked.delete() }
    }

    /**
     * The installer [game] (its program [name] and [parts]) unpacked to the ZIP [target], whose
     * comment records the installer; it must be the installer the scan saw. Returns the launch to
     * keep apart from its files (DosSetupKind.unpack), or null.
     */
    private fun unpack(game: DosLibrary.Game, kind: DosSetupKind, name: String, parts: List<Pair<String, Uri>>, target: File,
                       cancelled: AtomicBoolean, progress: (String) -> Unit): DosClickteamLaunch.Launch? =
        kind.unpack(context, name, Uri.parse(game.uri), parts, game.contentId!!, game.ownName, target, cancelled) { percent ->
            progress(context.getString(R.string.installing_unpacked, percent.toInt()))
        }

    /**
     * The installed archive's file name for the installer [game]: the game's own name where its files
     * give one (a GOG setup's manifest, DosGogSetup.archiveName), else `<installer> - Installed.zip`.
     */
    private fun installedName(game: DosLibrary.Game) = game.ownName?.let(DosGogSetup::archiveName)
        ?: (game.path.substringAfterLast('/').substringBeforeLast('.') + " - Installed.zip")

    /**
     * Writes [source], the installed archive whose content ID is [contentId], to [installedName] beside
     * [game], or checks the one already there is it. [source] stays as the game's prepared copy.
     */
    private fun writeInstalled(game: DosLibrary.Game, tree: Uri, source: File, contentId: String, cancelled: AtomicBoolean,
                               progress: (String) -> Unit): DosLibrary.Game {
        val installedName = installedName(game)
        val parentPath = game.path.substringBeforeLast('/', "")
        val parentId = documents.parentOf(tree, game.path, R.string.installer_folder_moved)
        val path = if (parentPath.isEmpty()) installedName else "$parentPath/$installedName"
        val existing = documents.childId(tree, parentId, installedName, false)
        val created = if (existing != null) DocumentsContract.buildDocumentUriUsingTree(tree, existing)
            else DocumentsContract.createDocument(context.contentResolver,
                DocumentsContract.buildDocumentUriUsingTree(tree, parentId), "application/zip", installedName)
                ?: error("Could not create installed game archive")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getDocumentId(created))
        try {
            if (existing == null) {
                documents.writeVerified(source, uri, cancelled,
                    { mib -> progress(context.getString(R.string.installing_copied, mib)) },
                    { progress(context.getString(R.string.installed_verifying)) })
            } else {
                progress(context.getString(R.string.installed_checking))
                require(DosContentHash.zipDocument(context, uri, cancelled) == contentId) {
                    context.getString(R.string.installed_name_taken)
                }
            }
            val staged = File(cache, "${GameKey(path).hashName}-${contentId.substringAfter(':').take(16)}.zip")
            if (!staged.isFile) source.renameTo(staged)
            // The scan's fingerprint, so the next scan reuses this verified content ID.
            return DosLibrary.Game(path, uri.toString(), path, false, false,
                documents.fingerprint(uri), contentId, null, false, catalogId = game.catalogId, ownName = game.ownName)
        } catch (failure: Exception) {
            if (existing == null) runCatching {
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            }
            throw failure
        }
    }

    /** Keep the installed copy private when the launcher only grants one source file. */
    fun installExternal(game: DosLibrary.Game, cancelled: AtomicBoolean, progress: (String) -> Unit): DosLibrary.Game {
        require(game.external && game.installer && game.playable) { "Not an external installer" }
        progress(context.getString(R.string.preparing_installer))
        val folder = File(context.filesDir, "installed-dos").apply { mkdirs() }
        val installed = File(folder, "${sha256("external:${game.contentId}")}.zip")
        val kind = DosSetupKind.of(game.contentId)
        val contentId = if (installed.isFile) {
            DosContentHash.zip({ context.text(it) }, installed, cancelled).also { found ->
                // An eXoDOS installed copy is the source's files; an installer's was checked as it was written.
                require(kind != null || found == game.contentId) { context.getString(R.string.installed_changed) }
            }
        } else {
            val pending = File.createTempFile("dos-install-", ".part", folder)
            try {
                val launch = if (kind != null) {
                    // A frontend grants the program alone: an installer in parts cannot be read.
                    unpack(game, kind, game.path.substringAfterLast('/'), emptyList(), pending, cancelled, progress)
                } else null
                if (kind == null) prepare(game, null, cancelled).inputStream().use { input ->
                    pending.outputStream().use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            require(!cancelled.get()) { "Cancelled" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                val written = DosContentHash.zip({ context.text(it) }, pending, cancelled)
                require(kind != null || written == game.contentId) { context.getString(R.string.installed_verification_failed) }
                keepLaunch(listOf(game.contentId!!, written), launch)
                require(pending.renameTo(installed)) { "Could not save installed game" }
                written
            } finally { pending.delete() }
        }
        // Outside the library folder, its key is its own file's URI.
        val uri = Uri.fromFile(installed).toString()
        return DosLibrary.Game(uri, uri, installedName(game), false, false, "", contentId, null, false, true, game.catalogId,
            ownName = game.ownName)
    }

    /**
     * Removes [game], an installer of the games folder [tree], once [installed] (the game it
     * installed) is there intact: an eXoDOS archive, or an installer's program and its parts.
     */
    fun deleteInstaller(game: DosLibrary.Game, installed: DosLibrary.Game, tree: Uri) {
        require(game.installer) { "Not an installer" }
        val kind = DosSetupKind.of(game.contentId)
        require(!installed.installer && installed.catalogId == game.catalogId &&
            (kind != null || installed.contentId == game.contentId)) {
            context.getString(R.string.installed_unavailable)
        }
        val check = DosContentHash.zipDocument(context, Uri.parse(installed.uri), AtomicBoolean(false))
        require(check == installed.contentId) { context.getString(R.string.installed_unverified) }
        val parts = if (kind == null) emptyList() else {
            val parentId = documents.parentOf(tree, game.path, R.string.installer_folder_moved)
            kind.parts(game.path.substringAfterLast('/'), documents.files(tree, parentId)).map { it.second.second }
        }
        for (uri in listOf(Uri.parse(game.uri)) + parts) require(DocumentsContract.deleteDocument(context.contentResolver, uri)) {
            context.getString(R.string.installer_remove_refused)
        }
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
