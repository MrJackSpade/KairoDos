// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.channels.FileChannel
import java.util.Locale

/**
 * An installed archive's launch, from its own files and the shortcuts its installer made, which its
 * comment records (a Collection Chamber installer's, DosClickteam; a GOG setup's from before GOG's
 * manifests, DosGogSetup), so it is derived from the archive alone wherever it is copied.
 */
internal object DosArchiveLaunch {
    /** The files of the archive whose [members] [opener] opens, by path in any case, for DosClickteamLaunch. */
    fun files(members: List<DosZip.Member>, opener: DosZip.Opener): DosClickteamLaunch.Files {
        val byPath = members.filterNot { it.directory }.associateBy { it.name.replace('\\', '/').lowercase(Locale.ROOT) }
        return object : DosClickteamLaunch.Files {
            override fun exists(path: String) = path.lowercase(Locale.ROOT) in byPath
            override fun read(path: String) = open(path)?.use { input -> input.readBytes() }
            override fun open(path: String) = byPath[path.lowercase(Locale.ROOT)]?.let(opener::open)
        }
    }

    /** The launch [entries] give in the ZIP open on [channel] (DosClickteamLaunch.launch, with [firstIsStandard]). */
    fun launch(channel: FileChannel, entries: List<DosClickteamLaunch.Entry>, firstIsStandard: Boolean): DosClickteamLaunch.Launch? =
        DosZip.read(channel) { members, opener -> DosClickteamLaunch.launch(files(members, opener), entries, firstIsStandard) }

    /** The launch [entries] give in the installed archive at [uri]. */
    fun launch(context: Context, uri: Uri, entries: List<DosClickteamLaunch.Entry>, firstIsStandard: Boolean): DosClickteamLaunch.Launch? =
        (context.contentResolver.openFileDescriptor(uri, "r") ?: error("Unable to open $uri")).use { document ->
            FileInputStream(document.fileDescriptor).channel.use { channel -> launch(channel, entries, firstIsStandard) }
        }
}
