// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import com.mrjackspade.kairo.frontend.ClickteamInstaller
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The installer programs the library lists as games of their own: a Collection Chamber installer
 * ([DosClickteam]) or a GOG setup ([DosGogSetup]). The scan, its probe cache and the installs all
 * ask the kind, so each kind's rules live with it.
 */
internal enum class DosSetupKind(val prefix: String) {
    CLICKTEAM(DosClickteam.PREFIX),
    GOG(DosGogSetup.PREFIX);

    /** The parts a program [name] has among [siblings] (by lower-case name), in order, each with its key there. */
    fun <T> parts(name: String, siblings: Map<String, T>): List<Pair<String, T>> = when (this) {
        CLICKTEAM -> generateSequence(1) { it + 1 }.takeWhile { it <= 99 }
            .map { index -> ClickteamInstaller.partName(name, index).lowercase(Locale.ROOT) }
            .map { key -> siblings[key]?.let { key to it } }.takeWhile { it != null }.map { it!! }.toList()
        GOG -> DosGogSetup.parts(name, siblings)
    }

    /** What the scan keeps of an installer: its [contentId] and the game's name its files give, if they do ([gameName]). */
    data class Inspection(val contentId: String, val gameName: String?)

    /** The installer whose program is [program] (named [name]) with its [parts]. */
    fun inspect(context: Context, name: String, program: Uri, parts: List<Pair<String, Uri>>): Inspection = when (this) {
        CLICKTEAM -> Inspection(DosClickteam.open(context, name, program, parts.map { it.second }).use(DosClickteam::contentId), null)
        GOG -> DosGogSetup.open(context, name, program, parts, null).use { installer ->
            Inspection(DosGogSetup.contentId(installer), DosGogSetup.gameName(installer))
        }
    }

    /** The game's name the installer whose program is [program] (named [name]) with its [parts] gives, as [inspect] reads it. */
    fun gameName(context: Context, name: String, program: Uri, parts: List<Pair<String, Uri>>): String? = when (this) {
        CLICKTEAM -> null
        GOG -> DosGogSetup.open(context, name, program, parts, null).use(DosGogSetup::gameName)
    }

    /**
     * Writes what the installer [contentId] (its program [program], named [name], and [parts])
     * installs to the ZIP [target], whose comment names the installer by the ID it was imported with
     * (and the game's [gameName], the scan's), so the installed game keeps its catalog record whatever
     * its files are now. Returns the launch its files declare, when the game's start must be kept
     * apart from them (an installer's shortcuts are not among its files), else null.
     */
    fun unpack(context: Context, name: String, program: Uri, parts: List<Pair<String, Uri>>, contentId: String,
               gameName: String?, target: File, cancelled: AtomicBoolean, progress: (Long) -> Unit): DosClickteamLaunch.Launch? = when (this) {
        CLICKTEAM -> DosClickteam.open(context, name, program, parts.map { it.second }).use { installer ->
            val entries = DosClickteam.entries(installer)
            val launch = DosClickteamLaunch.launch(DosClickteam.files(installer), entries)
            DosClickteam.writeZip(installer, target, DosClickteam.comment(DosClickteam.Installed(contentId, entries)),
                cancelled, progress)
            launch
        }
        // The ZIP is the device language's install. Its GOG manifest gives its launch, read as it
        // starts (DosGogInstall); a setup from before GOG's manifests gives it by its shortcut.
        GOG -> DosGogSetup.open(context, name, program, parts, DosGogSetup.deviceLanguage(context)).use { installer ->
            DosGogSetup.unpack(installer, target, contentId, gameName, cancelled, progress)
        }
    }

    companion object {
        /** The kind whose installer [contentId] names; null for any other game. */
        fun of(contentId: String?): DosSetupKind? = entries.firstOrNull { contentId?.startsWith(it.prefix) == true }

        /** What the program at [uri] (named [name]) is: an installer of a kind, or null for any other program. */
        fun probe(context: Context, name: String, uri: Uri): DosSetupKind? = when {
            DosClickteam.isInstaller(context, uri) -> CLICKTEAM
            DosGogSetup.isInstaller(context, name, uri) -> GOG
            else -> null
        }
    }
}
