// SPDX-License-Identifier: GPL-2.0-or-later
package com.mrjackspade.kairodos

import android.content.Context
import android.util.AtomicFile
import java.io.File

/** Translate catalog launch profiles to ordinary Staging mounts. Catalog
 * commands run in DOS; only MOUNT/IMGMOUNT receive native Android paths. */
internal object DosStagingLaunchConfig {
    // A drive letter, with or without its colon ("mount d: CD"), as DOSBox takes it.
    private val mount = Regex("(?i)^(\\s*@?mount\\s+)([a-z]):?(\\s+)(\"[^\"]*\"|\\S+)(.*)$")
    private val mountC = Regex("(?i)^@?mount\\s+c:?\\s+.+$")
    private val imgC = Regex("(?i)^@?imgmount\\s+c:?\\s+.+$")
    private val WRITABLE_IMAGES = setOf("img", "ima")
    /** IMGMOUNT's options that take a value (Staging's and DOSBox-X's, which Collection Chamber setups use). */
    private val IMGMOUNT_VALUE_OPTIONS = setOf("-t", "-fs", "-size", "-chs", "-o", "-el-torito", "-bootcd", "-label", "-ide")

    /**
     * DOSBox 0.74-3's behaviour where Staging differs, for the eXoDOS and Collection Chamber
     * configurations written for it and tested on it. File locking: 0.74-3 has no SHARE emulation;
     * Staging's 'auto' emulates SHARE while Windows 3.1 runs, and refuses a Director projector
     * opening its own EXE (deny-none) while Windows holds it open (compatibility mode), so the
     * projector reports "Invalid projector file" (Grossology).
     */
    private val SOURCE_DEFAULTS = listOf("dos" to listOf("file_locking" to "off"))

    /** Whether [source] is a DOSBox-X configuration with an IDE controller enabled (an `[ide, ...]` section's `enable`). */
    private fun dosboxXIde(source: String?): Boolean {
        var inIde = false
        for (original in source.orEmpty().lineSequence()) {
            val line = original.substringBefore('#').trim()
            if (line.startsWith('[')) inIde = Regex("(?i)^\\[ide,\\s*\\w+]$").matches(line)
            else if (inIde && '=' in line && line.substringBefore('=').trim().equals("enable", true) &&
                line.substringAfter('=').trim().lowercase() in setOf("true", "1", "on")) return true
        }
        return false
    }

    private fun cpuCore(source: String?): String {
        var inCpu = false
        var core = "auto"
        var type = "auto"
        for (original in source.orEmpty().lineSequence()) {
            val line = original.substringBefore('#').substringBefore(';').trim()
            if (line.startsWith('[')) inCpu = line.equals("[cpu]", true)
            else if (inCpu && '=' in line) {
                val key = line.substringBefore('=').trim().lowercase()
                val value = line.substringAfter('=').trim().lowercase()
                if (key == "core") core = value
                if (key == "cputype") type = value
            }
        }
        // Prefetch CPU types require their interpreter. Explicit compatibility
        // cores stay intact; ordinary profiles use ARM64 dynarec in real mode
        // as well as protected mode. ARM dynarec already uses software x87.
        if (type.endsWith("_prefetch") && core in setOf("", "auto", "dynamic", "dynamic_nodhfpu")) return "auto"
        return if (core in setOf("", "auto", "dynamic_nodhfpu")) "dynamic" else core
    }

    /**
     * A game's machine settings (DosCatalog.options and its touch): CPU speed as fast as the device
     * runs it, 3dfx rendering on one thread, the mouse following direct touch, the video card's
     * DOSBox machine (DosVideoHardware), null for the configuration's own, and whether DOS sees a joystick.
     */
    /** [cycles]: DOSBox's cycles setting, "auto", "max" or "fixed <n>". */
    data class Machine(val cycles: String, val singleVoodooThread: Boolean, val directTouch: Boolean, val video: String?,
                       val joystick: Boolean, val midiPort: Boolean, val soundFont: String)

    /**
     * The settings the app gives every game over its catalog config, by section in the order
     * written; a game's own DOSBox settings follow them.
     */
    fun hostSettings(source: String?, machine: Machine): List<Pair<String, List<Pair<String, String>>>> = listOfNotNull(
        // Product-owned host settings override desktop settings in the source
        // profile. They do not change the emulated VGA refresh rate.
        // Disable CPU pixel/scan doubling: Android scales the native-size surface.
        // Plain texture enables a redundant 320x200 -> 640x400 CPU expansion.
        "sdl" to listOf("output" to "texturenb", "vsync" to "off", "presentation_mode" to "dos-rate",
            "window_size" to "800x600", "fullscreen" to "false", "pause_when_inactive" to "false"),
        "mixer" to listOf("rate" to "48000", "blocksize" to "512", "prebuffer" to "30", "negotiate" to "false"),
        "mouse" to listOf("mouse_capture" to if (machine.directTouch) "seamless" else "onstart", "mouse_raw_input" to "false"),
        "joystick" to listOf("joysticktype" to if (machine.joystick) "2axis" else "none"),
        // Desktop catalog cycle counts can exceed the handheld's capacity and
        // slow the DOS clock itself. Auto keeps real-mode compatibility and
        // adapts protected-mode cycles to the host instead of inheriting those
        // fixed desktop budgets. Keep this after the imported CPU settings. Maximum runs the
        // CPU as fast as the device can.
        "cpu" to listOf("core" to cpuCore(source), "cycles" to machine.cycles),
        "voodoo" to listOf("voodoo_threads" to if (machine.singleVoodooThread) "1" else "auto"),
        // Automatic preserves the catalog's machine (Staging defaults to S3).
        // Explicit user choices follow imported settings so they take precedence.
        machine.video?.let { "dosbox" to listOf("machine" to it) },
        // The MIDI port (KairoDos#150): KairoDos's own MIDI device (kairo_midi_port.h) sends the guest's MIDI to
        // the port picked under Configurations; otherwise the game's own MIDI device stays.
        if (machine.midiPort) "midi" to listOf("mididevice" to "kairo") else null,
        // FluidSynth's SoundFont, for a game whose MIDI device is FluidSynth (KairoDos#151): the shipped
        // GeneralUser GS, or the player's own the game picked.
        "fluidsynth" to listOf("soundfont" to machine.soundFont))

    /**
     * A launch configuration and the host paths it names: AUTOEXEC.BAT is read in the DOS code
     * page, so it names each host path by reference (`kairo-host:<n>` is [hostPaths]`[n]`), which
     * DOSBox's MOUNT, IMGMOUNT and BOOT resolve (KairoStagingHostPath) with every character intact.
     */
    class Written(val config: File, val hostPaths: List<String>)

    /** The reference prefix, KAIRO_HOST_PATH_PREFIX in staging_bridge.h. */
    private const val HOST_PATH_PREFIX = "kairo-host:"

    /** A launch configuration's lines and the host paths they name by reference ([Written]). */
    class Composed(val lines: List<String>, val hostPaths: List<String>)

    /** Writes [compose]'s configuration to [config]; [context] puts a failure the player reads in their language. */
    fun write(context: Context, config: File, drive: DosStagingStorage.Drive, launch: DosLaunch?,
              name: String, dependencies: Map<String, File>, overlays: Map<File, File>, player: String?,
              machine: Machine, target: DosLaunchTarget = DosLaunchTarget.Normal, settings: Map<String, String> = emptyMap(),
              autoexec: String? = null, drives: List<File?> = emptyList()): Written {
        val composed = compose({ id, args -> context.getString(id, *args) }, config, drive, launch, name, dependencies,
            overlays, player, machine, target, settings, autoexec, drives)
        val atomic = AtomicFile(config)
        val output = atomic.startWrite()
        try {
            output.write((composed.lines.joinToString("\r\n") + "\r\n").toByteArray(Charsets.UTF_8))
            atomic.finishWrite(output)
        } catch (failure: Exception) { atomic.failWrite(output); throw failure }
        return Written(config, composed.hostPaths)
    }

    /**
     * The launch configuration of [drive]'s game: [launch]'s config [name] (or the player's own
     * [autoexec]) with its drives' host paths, and the app's settings ([hostSettings]) and the
     * player's [settings] after its own. [config] is where it goes; a scratch drive goes beside it.
     * [message] puts a failure the player reads in their language (a string resource and its arguments).
     */
    fun compose(message: (Int, Array<out Any>) -> String, config: File, drive: DosStagingStorage.Drive, launch: DosLaunch?,
                name: String, dependencies: Map<String, File>, overlays: Map<File, File>, player: String?,
                machine: Machine, target: DosLaunchTarget = DosLaunchTarget.Normal, settings: Map<String, String> = emptyMap(),
                autoexec: String? = null, drives: List<File?> = emptyList()): Composed {
        val hostPaths = ArrayList<String>()
        // A mount operand: a host path by reference, quoted; a DOS path as it is.
        fun operand(path: String): String {
            if (!File(path).isAbsolute) return "\"$path\""
            hostPaths += path
            return "\"$HOST_PATH_PREFIX${hostPaths.size - 1}\""
        }
        val manualProgram = target == DosLaunchTarget.Browse || target is DosLaunchTarget.Program
        val source = launch?.configs?.get(name)
        val folder = launch?.folder.orEmpty()
        val parentMount = launch?.let { DosLaunchConfig.mountsParent(it, name) } == true
        val wrapped = drive.directory.listFiles().orEmpty().firstOrNull {
            it.isDirectory && it.name.equals(folder, true)
        }
        val onlyChild = drive.directory.listFiles().orEmpty().singleOrNull()
        val gameRoot = wrapped ?: if (folder.isEmpty() && onlyChild?.isDirectory == true)
            onlyChild else drive.directory
        val mountedRoot = if (parentMount) drive.directory else gameRoot
        val marker = Regex("(?im)^\\s*\\[autoexec]\\s*$").find(source.orEmpty())
        // The game's own startup commands replace its config's.
        val commands = autoexec ?: marker?.let { source!!.substring(it.range.last + 1).let { tail ->
            Regex("(?m)^\\s*\\[").find(tail)?.let { tail.substring(0, it.range.first) } ?: tail
        } }.orEmpty()
        val contentDrive = if (!commands.lineSequence().any { mountC.matches(it.trim()) } &&
            commands.lineSequence().any { imgC.matches(it.trim()) }) "X" else "C"
        val dosPrefix = if (parentMount) "$contentDrive:\\$folder\\" else "$contentDrive:\\"
        val sourceGame = Regex("(?i)\\.[\\\\/]eXoDOS[\\\\/]${Regex.escape(folder)}(?:[\\\\/]|(?=\\s|\"|$))")
        val sourceDiscs = Regex("(?i)\\.[\\\\/]discs[\\\\/]")
        val sourceFloppy = Regex("(?i)\\.[\\\\/]floppy[\\\\/]")
        fun nativePath(path: String): String {
            val normalized = path.replace('\\', '/').trimEnd('/')
            val exodos = Regex("(?i)^\\./eXoDOS(?:/(.*))?$").matchEntire(normalized)
            if (exodos != null) {
                val inside = exodos.groupValues[1]
                if (inside.isEmpty()) return drive.directory.absolutePath
                val game = inside.substringBefore('/')
                val root = if (game.equals(folder, true)) gameRoot else
                    dependencies[game.lowercase()] ?: error(message(R.string.exodos_dependency_missing, arrayOf(game)))
                return DosStagingStorage.path(root, inside.substringAfter('/', "")).absolutePath
            }
            if (normalized.startsWith("./discs/", true))
                return DosStagingStorage.path(gameRoot, "discs/" + normalized.substring(8)).absolutePath
            if (normalized.startsWith("./floppy/", true))
                return DosStagingStorage.path(gameRoot, "floppy/" + normalized.substring(9)).absolutePath
            if (normalized == ".") return mountedRoot.absolutePath
            // Any other relative path is from the folder the game's DOSBox ran in, its launch folder:
            // a Collection Chamber setup mounts "HDD" and "CD\GAME.CUE" beside its configuration.
            // eXoDOS configurations name only the paths above.
            // A GOG install's DOSBox runs in its DOSBOX folder and names the game "..".
            if (normalized.isNotEmpty() && !normalized.startsWith('/') && !Regex("^[A-Za-z]:").containsMatchIn(normalized))
                return (if (normalized.split('/').contains("..")) DosStagingStorage.path(drive.directory, gameRoot, normalized)
                    else DosStagingStorage.path(gameRoot, normalized.removePrefix("./"))).absolutePath
            return path
        }
        val layers = overlays.map { (base, layer) -> base.canonicalFile to layer }
        // A path inside a game's base drive, mapped to the same place in its overlay.
        fun layerOf(path: String): File? {
            val file = File(path).canonicalFile
            return layers.firstNotNullOfOrNull { (base, layer) ->
                when {
                    file == base -> layer
                    file.path.startsWith(base.path + File.separator) ->
                        File(layer, file.path.substring(base.path.length + 1))
                    else -> null
                }
            }
        }
        // Staging sends every write to a mounted game folder into its overlay.
        fun overlayMount(letter: String, path: String, options: String): String? {
            if (!File(path).isDirectory) return null
            val layer = layerOf(path) ?: return null
            val type = Regex("(?i)-t\\s+(\\S+)").find(options)?.groupValues?.get(1)?.lowercase()
            if (type != null && type !in setOf("dir", "floppy")) return null // CD-ROM folders are read-only.
            require(layer.isDirectory || layer.mkdirs()) { "Could not create the game's save folder" }
            return "mount $letter ${operand(layer.absolutePath)} -t overlay" + options.replace(Regex("(?i)\\s*-t\\s+\\S+"), "")
        }
        // A configuration's own overlay [source] over the drive mounted at [root]: its files start that drive's
        // overlay, as they are what the game saw there. Only an overlay holding nothing yet starts with them,
        // so what the game wrote since is never replaced.
        fun seedOverlay(source: File, root: String) {
            val layer = layerOf(root) ?: return
            // An overlay folder the game does not have holds nothing: its DOSBox mounts none.
            if (!source.isDirectory || layer.list().orEmpty().isNotEmpty()) return
            source.walkTopDown().filter { it.isFile }.forEach { file ->
                val copy = File(layer, file.relativeTo(source).path)
                require(copy.parentFile!!.isDirectory || copy.parentFile!!.mkdirs()) { "Could not create the game's save folder" }
                file.copyTo(copy)
                copy.setLastModified(file.lastModified())
            }
        }
        // Disk images are written in place, so the game uses its overlay's copy of each one.
        fun writableImage(path: String): String {
            if (File(path).extension.lowercase() !in WRITABLE_IMAGES) return path
            val layer = layerOf(path) ?: return path
            if (!layer.isFile) {
                require(layer.parentFile!!.isDirectory || layer.parentFile!!.mkdirs()) { "Could not create the game's save folder" }
                File(path).copyTo(layer)
                layer.setLastModified(File(path).lastModified())
            }
            return layer.absolutePath
        }
        val dos = DosLocation()
        // An image IMGMOUNT names: as DOSBox opens it, the host path from the launch folder, else the DOS
        // path from where DOS is (a GOG install's DOSBox runs in its DOSBOX folder and names "RotP.iso" on C:).
        fun imagePath(written: String): String {
            val host = nativePath(written)
            return if (File(host).isFile) host else dos.hostFile(written)?.absolutePath ?: host
        }
        val lines = ArrayList<String>()
        // What the DOSBox the configurations are written for does where Staging does otherwise, before
        // the game's own settings, so a configuration that sets it still does.
        SOURCE_DEFAULTS.forEach { (section, values) ->
            lines += "[$section]"
            values.forEach { (key, value) -> lines += "$key = $value" }
        }
        if (marker != null) lines += source!!.substring(0, marker.range.first).trimEnd()
        lines += "[autoexec]"
        lines += "@echo off"
        // The game's own drives ([drives]: A:, B:, D:) go in before anything runs.
        drives.getOrNull(0)?.let { lines += "imgmount A ${operand(it.absolutePath)} -t floppy" }
        drives.getOrNull(1)?.let { lines += "imgmount B ${operand(it.absolutePath)} -t floppy" }
        drives.getOrNull(2)?.let { lines += "imgmount D ${operand(it.absolutePath)} -t iso" }
        // This is a one-session launch choice, not a saved startup variant.
        // Do not execute catalog setup scripts, BOOT, or a lone executable.
        if (target == DosLaunchTarget.Prompt) {
            lines += "mount C ${operand(gameRoot.absolutePath)}"
            overlayMount("C", gameRoot.absolutePath, "")?.let(lines::add)
            lines += "C:"
            lines += "dir /w"
        } else {
            val initialMount = commands.lineSequence().mapNotNull { mount.matchEntire(it) }
                .firstOrNull { it.groupValues[2].equals("C", true) }
            val initialRoot = initialMount?.let { nativePath(it.groupValues[4].trim('"')) }
                ?: mountedRoot.absolutePath
            val initialOptions = initialMount?.groupValues?.get(5) ?: ""
            lines += "mount $contentDrive ${operand(initialRoot)}" + initialOptions
            overlayMount(contentDrive, initialRoot, initialOptions)?.let(lines::add)
            lines += "$contentDrive:"
            dos.mounted(contentDrive.single(), File(initialRoot))
            dos.run("$contentDrive:")
            if (!manualProgram) lines += DosLaunchConfig.setupLines(folder, player)
            if (source == null && autoexec == null) {
                if (drive.media != null) {
                    when (drive.media.extension.lowercase()) {
                        "iso", "cue" -> lines += "imgmount D ${operand(drive.media.absolutePath)} -t iso"
                        "img", "ima" -> if (manualProgram) {
                            val floppy = drive.media.length() <= 2_949_120
                            lines += "imgmount ${if (floppy) "A" else "D"} ${operand(writableImage(drive.media.absolutePath))} -t ${if (floppy) "floppy" else "hdd"}"
                        } else lines += "boot ${operand(writableImage(drive.media.absolutePath))}"
                        else -> error(message(R.string.media_type_unsupported, arrayOf("DOSBox Staging", drive.media.extension)))
                    }
                } else {
                    val executables = mountedRoot.listFiles().orEmpty().filter {
                        it.isFile && it.extension.lowercase() in setOf("exe", "com", "bat")
                    }
                    if (executables.size == 1 && !manualProgram) lines += executables.single().name
                    else lines += "dir /w"
                }
            } else for (original in commands.lineSequence()) {
                val line = original.trimEnd('\r')
                val trimmed = line.trim()
                dos.run(trimmed)
                // The content drive's mount went in above. A later C: stays: a game's menu switches
                // to its CD (D:) and back to C: before starting the next program.
                if (mountC.matches(trimmed)) {
                    // The configuration's own overlay over C: (a GOG install's cloud_saves) is where its DOSBox
                    // keeps what the game writes. The game's overlay takes its place, so it starts with those files.
                    mount.matchEntire(line)?.takeIf { Regex("(?i)-t\\s+overlay\\b").containsMatchIn(it.groupValues[5]) }
                        ?.let { seedOverlay(File(nativePath(it.groupValues[4].trim('"'))), initialRoot) }
                    continue
                }
                val mounted = mount.matchEntire(line)
                if (mounted != null) {
                    val originalPath = mounted.groupValues[4].trim('"')
                    val path = nativePath(originalPath)
                    val image = File(path).isFile && File(path).extension.lowercase() in setOf("iso", "cue", "img", "ima")
                    val prefix = if (image) mounted.groupValues[1].replace("mount", "imgmount", true)
                        else mounted.groupValues[1]
                    lines += "$prefix${mounted.groupValues[2]} ${operand(if (image) writableImage(path) else path)}${mounted.groupValues[5]}"
                    if (!image) overlayMount(mounted.groupValues[2], path, mounted.groupValues[5])?.let(lines::add)
                    if (!image && File(path).isDirectory) dos.mounted(mounted.groupValues[2].uppercase().single(), File(path))
                    continue
                }
                if (trimmed.startsWith("imgmount ", true) || trimmed.startsWith("@imgmount ", true)) {
                    // Image mounting accepts host paths. Quoted paths can contain
                    // spaces; retain the source quoting and convert only operands.
                    val written = Regex("\"[^\"]*\"|\\S+").findAll(line).map { it.value }.toList()
                    // A CD image goes on the IDE bus where the DOSBox the configuration is written for puts
                    // it: its "-ide" ("-ide 2m"), or, for DOSBox-X with an IDE controller enabled, the next
                    // free slot, which DOSBox-X picks for every CD image (a booted DOS's IDE CD driver
                    // finds the disc there: Jump Raven).
                    val cdImage = written.withIndex().any { (index, token) ->
                        index > 0 && written[index - 1].equals("-t", true) && token.lowercase() in setOf("iso", "cdrom")
                    }
                    val tokens = if (cdImage && written.none { it.equals("-ide", true) } && dosboxXIde(source)) written + "-ide"
                        else written
                    lines += tokens.mapIndexed { index, token ->
                        // An option's value ("-t iso") is not a path, though it reads as a relative one.
                        val optionValue = index > 0 && tokens[index - 1].lowercase() in IMGMOUNT_VALUE_OPTIONS
                        if (index < 2 || token.startsWith('-') || optionValue) token else {
                            val path = writableImage(imagePath(token.trim('"')))
                            if (path != token.trim('"')) operand(path) else token
                        }
                    }.joinToString(" ")
                    continue
                }
                if (manualProgram) continue // Mounts only; never execute the game's startup script.
                if (trimmed.startsWith("boot ", true) || trimmed.startsWith("@boot ", true)) {
                    // BOOT opens an image as a DOS path, else as a host path from the folder DOSBox runs
                    // in: an image named from there (".\FLOPPY\GB1.IMG", ".\eXoDOS\Game\DISK.IMG") is a
                    // host path, passed by reference as IMGMOUNT's are, and booted from its overlay copy.
                    // Other operands (a DOS path, "-l c") stay as written.
                    lines += Regex("\"[^\"]*\"|\\S+").findAll(line).map { it.value }.toList().mapIndexed { index, token ->
                        val path = token.trim('"')
                        if (index > 0 && (path.startsWith(".\\") || path.startsWith("./")))
                            operand(writableImage(nativePath(path))) else token
                    }.joinToString(" ")
                    continue
                }
                var adapted = if (folder.isEmpty()) line else sourceGame.replace(line) { dosPrefix }
                adapted = sourceDiscs.replace(adapted) { dosPrefix + "discs\\" }
                adapted = sourceFloppy.replace(adapted) { dosPrefix + "floppy\\" }
                lines += adapted
            }
        }
        if (target is DosLaunchTarget.Program) {
            val program = target.path
            val directory = program.substringBeforeLast('\\').ifEmpty { "\\" }
                .let { if (it.length == 2) "$it\\" else it }
            lines += program.take(2)
            // These are short paths returned by DOS, not host filenames. The
            // DOS CD handler treats quotes literally (unlike MOUNT/COPY).
            lines += "cd ${directory.replace("%", "%%")}"
            if (program.endsWith(".cmd", true)) {
                // DOS-compatible CMD text is run as a batch file on an app-owned
                // scratch drive. Never rename/overwrite a file in the game drive.
                require(target.occupiedDrives.isNotEmpty()) { message(R.string.command_script_needs_drives, emptyArray()) }
                val used = target.occupiedDrives + lines.mapNotNull { Regex("(?i)^\\s*@?(?:img)?mount\\s+([a-z]):?\\s+").find(it)
                    ?.groupValues?.get(1)?.uppercase()?.single() }.toSet()
                val letter = ('Y' downTo 'A').firstOrNull { it !in used }
                    ?: error(message(R.string.command_script_no_drive, emptyArray()))
                val scratch = File(config.parentFile, "command-script").apply {
                    require(isDirectory || mkdirs()) { "Could not prepare command script drive" }
                }
                File(scratch, "KAIRO.BAT").writeText("@echo Could not read command script.\r\n")
                lines += "mount $letter ${operand(scratch.absolutePath)}"
                lines += "copy ${DosLaunchTarget.batchQuote(program)} $letter:\\KAIRO.BAT >NUL"
                lines += "call $letter:\\KAIRO.BAT"
            } else lines += program.replace("%", "%%")
        }
        hostSettings(source, machine).forEach { (section, values) ->
            lines += "[$section]"
            values.forEach { (key, value) -> lines += "$key = $value" }
        }
        // The game's own DOSBox settings come last, over the catalog's and the app's.
        settings.entries.groupBy({ it.key.substringBefore('.') }, { it.key.substringAfter('.') to it.value })
            .forEach { (section, values) ->
                lines += "[$section]"
                values.forEach { (key, value) -> lines += "$key = $value" }
            }
        return Composed(lines, hostPaths)
    }
}
