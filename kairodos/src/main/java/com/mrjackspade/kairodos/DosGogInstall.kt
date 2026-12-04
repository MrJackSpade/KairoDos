// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * A GOG install: a folder holding GOG's manifest, `goggame-<product id>.info`, one for the game and
 * one for each of its DLCs. Its play tasks are what GOG Galaxy and the installer's shortcuts start;
 * a DOS game's primary one starts GOG's DOSBox with the install's configurations. The library takes
 * a folder holding a manifest as one game ([installFolders]); its launch is read from the manifest
 * each time the game starts ([launch]), as a Collection Chamber setup's is from its shortcuts
 * (DosClickteamLaunch), when no catalog record gives the game one.
 */
internal object DosGogInstall {
    /** GOG's manifest name. */
    private val MANIFEST = Regex("(?i)^goggame-\\d+\\.info$")

    /**
     * A play task: the file it starts ([path], from the install folder), its arguments and the folder
     * it starts in ([workingDir], from the install folder; a task naming none starts in the install
     * folder, as Spelljammer's `-conf spelljam-eng-base.conf` beside its manifest shows).
     */
    data class Task(val path: String, val arguments: String, val workingDir: String)

    /** A manifest's product, the product it belongs to, and its game play tasks, the primary one first. */
    data class Manifest(val gameId: String, val rootGameId: String, val tasks: List<Task>)

    /** Whether [path]'s file has a GOG manifest's name. */
    fun hasManifestName(path: String) = MANIFEST.matches(path.substringAfterLast('/'))

    /**
     * [text] as a manifest: null when it names no game play task. A game task is one of category
     * "game"; a manifest from before tasks had categories (BioForge's, Aladdin's) marks its game's
     * only by `isPrimary`, its others being tools and documents. Text that is not JSON fails.
     */
    fun manifest(text: String): Manifest? {
        val json = JSONObject(text.removePrefix("\uFEFF"))
        val tasks = json.optJSONArray("playTasks") ?: return null
        val games = (0 until tasks.length()).map { tasks.getJSONObject(it) }.filter { task ->
            val game = if (task.has("category")) task.getString("category") == "game" else task.optBoolean("isPrimary")
            game && task.optString("type") == "FileTask" && task.optString("path").isNotEmpty()
        }
        if (games.isEmpty()) return null
        val ordered = games.sortedByDescending { it.optBoolean("isPrimary") }.map { task ->
            Task(task.getString("path").replace('\\', '/'), task.optString("arguments"), task.optString("workingDir").replace('\\', '/'))
        }
        val gameId = json.optString("gameId")
        return Manifest(gameId, json.optString("rootGameId").ifEmpty { gameId }, ordered)
    }

    /**
     * The game's name, from the texts of an install's [manifests] (in path order): the game's own
     * manifest's (its product is the root product), else the first that names one; null when none does.
     * Text that is not JSON fails.
     */
    fun name(manifests: List<String>): String? {
        val read = manifests.map { JSONObject(it.removePrefix("﻿")) }
        fun named(json: JSONObject) = json.optString("name").trim().takeIf { it.isNotEmpty() }
        fun isGame(json: JSONObject) = json.optString("gameId").let { id -> id == json.optString("rootGameId").ifEmpty { id } }
        return read.firstOrNull { isGame(it) && named(it) != null }?.let(::named) ?: read.firstNotNullOfOrNull(::named)
    }

    /**
     * The install folders among [paths] (files relative to the games folder, forward slashes): each
     * folder holding a file with a manifest's name; "" is the games folder itself. A folder inside
     * another install belongs to that install, so only the outermost are given.
     */
    fun installFolders(paths: Collection<String>): List<String> {
        val folders = paths.filter(::hasManifestName).map { it.substringBeforeLast('/', "") }.toSet()
        return folders.filter { folder ->
            folders.none { other -> other != folder && (other.isEmpty() || folder.startsWith("$other/")) }
        }
    }

    /**
     * The launch of the install whose files are [files] (paths from the install folder), from its
     * manifests at [manifests]: the game's own (its product is the root product), else the first
     * with play tasks. Its primary task's DOSBox is the standard version; its other game tasks are versions too.
     */
    fun launch(files: DosClickteamLaunch.Files, manifests: List<String>): DosClickteamLaunch.Launch? {
        val read = manifests.sortedBy { it.lowercase(Locale.ROOT) }.mapNotNull { path ->
            manifest(String(checkNotNull(files.read(path)) { "$path is not installed" }, Charsets.UTF_8))
        }
        val game = read.firstOrNull { it.gameId == it.rootGameId } ?: read.firstOrNull() ?: return null
        return DosClickteamLaunch.launch(files, game.tasks.map { DosClickteamLaunch.Entry(it.path, it.arguments, it.workingDir) },
            firstIsStandard = true)
    }

    /**
     * The launch of the game whose files are in [directory] (its prepared drive), read from them now:
     * null when no GOG manifest at its top names a game DOSBox starts.
     */
    fun launch(directory: File): DosClickteamLaunch.Launch? {
        val manifests = directory.listFiles().orEmpty().filter { it.isFile && hasManifestName(it.name) }.map { it.name }
        if (manifests.isEmpty()) return null
        val byPath = directory.walkTopDown().filter { it.isFile }
            .associateBy { it.relativeTo(directory).invariantSeparatorsPath.lowercase(Locale.ROOT) }
        return launch(object : DosClickteamLaunch.Files {
            override fun read(path: String) = byPath[path.lowercase(Locale.ROOT)]?.readBytes()
            override fun exists(path: String) = path.lowercase(Locale.ROOT) in byPath
            override fun open(path: String) = byPath[path.lowercase(Locale.ROOT)]?.inputStream()
        }, manifests)
    }
}
