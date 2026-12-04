// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import java.io.File

/**
 * Where DOS is as a launch configuration's startup commands run: the drives mounted from host
 * folders, the current drive, and each drive's current folder, as `X:` and `CD` change them. It
 * finds a DOS path's host file the way DOSBox's IMGMOUNT does when no host file has that name.
 */
internal class DosLocation {
    private val roots = HashMap<Char, File>()
    private val folders = HashMap<Char, List<String>>()
    private var current: Char? = null

    /** [letter] is mounted from the host folder [root], at its top. */
    fun mounted(letter: Char, root: File) {
        roots[letter.uppercaseChar()] = root
        folders[letter.uppercaseChar()] = emptyList()
    }

    /** Follows a startup command: `X:` changes the current drive, `CD` a drive's current folder. */
    fun run(command: String) {
        val line = command.trim().removePrefix("@")
        DRIVE.matchEntire(line)?.let { current = it.groupValues[1].uppercase().single(); return }
        val folder = CD.matchEntire(line)?.groupValues?.get(1)?.trim()?.trim('"') ?: return
        if (folder.isEmpty()) return // CD alone shows the current folder.
        val (letter, path) = split(folder) ?: return
        folders[letter] = resolve(letter, path) ?: return
    }

    /** The host file [path] (a DOS path, with or without its drive) names, if its drive is a host folder and the file is there. */
    fun hostFile(path: String): File? {
        val (letter, rest) = split(path) ?: return null
        val root = roots[letter] ?: return null
        val segments = resolve(letter, rest) ?: return null
        return DosStagingStorage.path(root, root, segments.joinToString("/")).takeIf { it.isFile }
    }

    /** [path]'s drive (the current one when it names none) and the rest of it. */
    private fun split(path: String): Pair<Char, String>? {
        DRIVE_PREFIX.matchEntire(path)?.let { return it.groupValues[1].uppercase().single() to it.groupValues[2] }
        return (current ?: return null) to path
    }

    /** [path]'s folders on [letter], from its top: from the drive's current folder unless it starts at the top. */
    private fun resolve(letter: Char, path: String): List<String>? {
        val start = if (path.startsWith('\\') || path.startsWith('/')) emptyList() else folders[letter] ?: return null
        val segments = start.toMutableList()
        for (segment in path.split('\\', '/')) when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
            else -> segments += segment
        }
        return segments
    }

    private companion object {
        val DRIVE = Regex("(?i)^([a-z]):\\s*$")
        val DRIVE_PREFIX = Regex("(?i)^([a-z]):(.*)$")
        val CD = Regex("(?i)^(?:cd|chdir)(?=[\\s\\\\/.]|$)(.*)$")
    }
}
