package com.mrjackspade.kairodos

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The launch configuration a game's catalog config becomes. */
class DosStagingLaunchConfigTest {
    private val root: File = Files.createTempDirectory("dos-launch").toFile()
    private val base = File(root, "base")
    private val overlay = File(root, "overlay")

    @After fun cleanUp() { root.deleteRecursively() }

    private val machine = DosStagingLaunchConfig.Machine("auto", false, false, null, false, false, "sf.sf2")

    private fun file(path: String, text: String = "") = File(base, path).apply { parentFile!!.mkdirs(); writeText(text) }

    private fun compose(launch: DosLaunch) = DosStagingLaunchConfig.compose({ id, _ -> "message $id" }, File(root, "launch.conf"),
        DosStagingStorage.Drive(base, null, overlay), launch, "dosbox.conf", emptyMap(), mapOf(base to overlay), null, machine)

    /** A line's host path references (`"kairo-host:<n>"`) spelled as the paths they name, relative to the base drive. */
    private fun resolved(composed: DosStagingLaunchConfig.Composed) = composed.lines.filter { it.isNotBlank() }.map { line ->
        Regex("\"kairo-host:(\\d+)\"").replace(line) { match ->
            val path = File(composed.hostPaths[match.groupValues[1].toInt()])
            "<" + (if (path.startsWith(overlay)) "overlay/" + path.relativeTo(overlay).invariantSeparatorsPath
                else path.relativeTo(base).invariantSeparatorsPath) + ">"
        }
    }

    @Test fun aCollectionChamberSetupMountsItsFoldersFromItsLaunchFolder() {
        file("DD1/HDD/GAME/GAME.EXE")
        file("DD1/CD/track01.cue", "FILE \"track01.bin\" BINARY")
        file("AMIGA/game.adf")
        val config = """
            [cpu]
            core=auto
            cycles=max

            [autoexec]
            mount C "HDD"
            #imgmount D "CD\ .iso" -t iso
            :MAIN
            CHOICE /N /C:12 /M "Enter your choice:"
            IF ERRORLEVEL 2 GOTO CDGAME
            C:
            cd GAME
            GAME.EXE
            GOTO End
            :CDGAME
            imgmount D "CD\track01.CUE" -t iso
            D:
            SETUP
            C:
            cd \
            :End
            exit
        """.trimIndent()
        val lines = resolved(compose(DosLaunch("DD1", mapOf("dosbox.conf" to config), false)))
        val autoexec = lines.subList(lines.indexOf("[autoexec]"), lines.indexOfFirst { it.startsWith("[sdl]") })
        assertEquals(listOf("[autoexec]", "@echo off",
            "mount C <DD1/HDD>", "mount C <overlay/DD1/HDD> -t overlay", "C:",
            "#imgmount D \"CD\\ .iso\" -t iso",
            ":MAIN", "CHOICE /N /C:12 /M \"Enter your choice:\"", "IF ERRORLEVEL 2 GOTO CDGAME",
            "C:", "cd GAME", "GAME.EXE", "GOTO End", ":CDGAME",
            "imgmount D <DD1/CD/track01.cue> -t iso", "D:", "SETUP", "C:", "cd \\", ":End", "exit"), autoexec)
        assertTrue(lines.takeWhile { it != "[autoexec]" }.joinToString("\n").contains("cycles=max"))
    }

    @Test fun bootOpensAnImageNamedFromTheLaunchFolderAsAHostPath() {
        file("GB2/HDD/GB2/GB2.BAT")
        file("GB2/FLOPPY/GB1.img")
        val config = "[autoexec]\nmount C \"HDD\"\n@boot .\\FLOPPY\\gb1.img\nexit\n"
        val lines = resolved(compose(DosLaunch("GB2", mapOf("dosbox.conf" to config), false)))
        val autoexec = lines.subList(lines.indexOf("[autoexec]"), lines.indexOfFirst { it.startsWith("[sdl]") })
        // Booted from its overlay copy, as a disk image the game writes to.
        assertEquals(listOf("[autoexec]", "@echo off", "mount C <GB2/HDD>", "mount C <overlay/GB2/HDD> -t overlay", "C:",
            "@boot <overlay/GB2/FLOPPY/GB1.img>", "exit"), autoexec)
    }

    @Test fun aCdImageGoesOnTheIdeBusWhereItsDosboxPutsIt() {
        file("JRA/CD/JRV.cue", "FILE \"JRV.bin\" BINARY")
        file("JRA/HDD/50.img")
        val dosboxX = "[ide, secondary]\nenable = true\n[autoexec]\nimgmount D \"CD\\JRV.CUE\" -t iso\nimgmount c HDD\\50.img -size 512,63,16,101\nboot c:\n"
        val lines = resolved(compose(DosLaunch("JRA", mapOf("dosbox.conf" to dosboxX), false)))
        assertTrue(lines.contains("imgmount D <JRA/CD/JRV.cue> -t iso -ide"))
        assertTrue(lines.contains("imgmount c <overlay/JRA/HDD/50.img> -size 512,63,16,101"))
        // An eXoDOS configuration's own "-ide 2m" stays, its value not read as a path.
        file("Pilgrim/cd/PILGRIM.ISO")
        val exodos = "[autoexec]\nmount C \".\\eXoDOS\\Pilgrim\"\nimgmount d .\\eXoDOS\\Pilgrim\\cd\\PILGRIM.ISO -t iso -fs iso -ide 2m\n"
        assertTrue(resolved(compose(DosLaunch("Pilgrim", mapOf("dosbox.conf" to exodos), false)))
            .contains("imgmount d <Pilgrim/cd/PILGRIM.ISO> -t iso -fs iso -ide 2m"))
        // Without DOSBox-X's controller, a CD image stays off the bus.
        val plain = "[autoexec]\nimgmount D \"CD\\JRV.CUE\" -t iso\n"
        assertTrue(resolved(compose(DosLaunch("JRA", mapOf("dosbox.conf" to plain), false))).contains("imgmount D <JRA/CD/JRV.cue> -t iso"))
    }

    @Test fun aDriveLetterWithItsColonMountsTheSame() {
        file("DOS/CD/QUIK/QUIK.BAT")
        file("DOS/HDD/GAME.EXE")
        val config = "[autoexec]\nmount c: HDD\nmount d: \"CD/QUIK\" -t cdrom\nD:\ncall QUIK.BAT\n"
        val lines = resolved(compose(DosLaunch("DOS", mapOf("dosbox.conf" to config), false)))
        assertTrue(lines.contains("mount C <DOS/HDD>"))
        assertTrue(lines.contains("mount d <DOS/CD/QUIK> -t cdrom"))
    }

    @Test fun bootKeepsADosPathAndItsOptions() {
        file("Cap/CAP.IMG")
        val config = "[autoexec]\nmount C \".\\eXoDOS\\Cap\"\nc:\nboot CAP.IMG -l a\nexit\n"
        val lines = resolved(compose(DosLaunch("Cap", mapOf("dosbox.conf" to config), false)))
        assertTrue(lines.contains("boot CAP.IMG -l a"))
    }

    @Test fun launchesStartWithoutSharingEmulationUnlessTheConfigurationAsks() {
        val own = "[dos]\nfile_locking = on\n[autoexec]\nexit\n"
        val lines = resolved(compose(DosLaunch("", mapOf("dosbox.conf" to own), false)))
        // The app's default comes first, so the configuration's own setting is read after it.
        assertTrue(lines.joinToString("\n").startsWith("[dos]\nfile_locking = off\n[dos]\nfile_locking = on\n"))
    }

    @Test fun anExodosConfigStillMountsItsGameFolder() {
        file("Creature/CRSHOCK.EXE")
        file("Creature/cd/CRSHOCK_1.cue")
        val config = "[autoexec]\nmount C \".\\eXoDOS\\Creature\"\nimgmount D \".\\eXoDOS\\Creature\\cd\\CRSHOCK_1.cue\" -t cdrom\nc:\nCRSHOCK.EXE\nexit\n"
        val lines = resolved(compose(DosLaunch("Creature", mapOf("dosbox.conf" to config), false)))
        val autoexec = lines.subList(lines.indexOf("[autoexec]"), lines.indexOfFirst { it.startsWith("[sdl]") })
        assertEquals(listOf("[autoexec]", "@echo off", "mount C <Creature>", "mount C <overlay/Creature> -t overlay", "C:",
            "imgmount D <Creature/cd/CRSHOCK_1.cue> -t cdrom", "c:", "CRSHOCK.EXE", "exit"), autoexec)
    }

    /** The Elder Scrolls: Arena's GOG launch (DosGogInstallTest): its DOSBox runs in DOSBOX and names the game "..". */
    private val gogArena = "[autoexec]\n# Lines in this section will be run at startup.\n@ECHO OFF\nmount c \"..\"\n" +
        "mount C \"..\\cloud_saves\" -t overlay\nmount d \"..\" -t cdrom\nc:\n@SET ARENADATA=C:\n@d:\n@ACD -Ssbpdig.adv\nexit\n"

    @Test fun aGogInstallMountsTheGameFromItsDosboxFolderAndItsCdAsWell() {
        file("ACD.EXE")
        file("DOSBOX/dosbox.exe")
        file("cloud_saves/STATES.64", "GOG's save")
        val lines = resolved(compose(DosLaunch("DOSBOX", mapOf("dosbox.conf" to gogArena), false)))
        val autoexec = lines.subList(lines.indexOf("[autoexec]"), lines.indexOfFirst { it.startsWith("[sdl]") })
        // GOG's own overlay is not mounted: the game's overlay is where it writes, and starts with GOG's files.
        assertEquals(listOf("[autoexec]", "@echo off", "mount C <>", "mount C <overlay/> -t overlay", "C:",
            "# Lines in this section will be run at startup.", "@ECHO OFF", "mount d <> -t cdrom",
            "c:", "@SET ARENADATA=C:", "@d:", "@ACD -Ssbpdig.adv", "exit"), autoexec)
        assertEquals("GOG's save", File(overlay, "STATES.64").readText())
    }

    @Test fun aGogOverlayNeverReplacesWhatTheGameWroteSince() {
        file("DOSBOX/dosbox.exe")
        file("cloud_saves/STATES.64", "GOG's save")
        File(overlay, "SAVEGAME.00").apply { parentFile!!.mkdirs(); writeText("played in KairoDos") }
        compose(DosLaunch("DOSBOX", mapOf("dosbox.conf" to gogArena), false))
        assertEquals(listOf("SAVEGAME.00"), overlay.list()!!.toList())
    }

    /**
     * Return of the Phantom's GOG launch: its DOSBox runs in dosbox_windows, where no RotP.iso is, so
     * IMGMOUNT finds the image as DOSBox does then, as a DOS path from where DOS is: C:\RotP.iso.
     */
    @Test fun anImageTheLaunchFolderHasNotIsFoundAsADosPathFromWhereDosIs() {
        file("RotP.iso")
        file("MPS/PHANTOM/PHANTOM.BAT")
        file("MPS/PHANTOM/CD.ISO")
        file("dosbox_windows/DOSBox.exe")
        val phantom = "[autoexec]\nmount C \"..\"\nC:\nimgmount D RotP.iso -t iso\nCD MPS\nCD PHANTOM\n" +
            "imgmount E cd.iso -t iso\ncd ..\\..\nimgmount F \"C:\\MPS\\PHANTOM\\CD.ISO\" -t iso\nPHANTOM.BAT\nEXIT\n"
        val lines = resolved(compose(DosLaunch("dosbox_windows", mapOf("dosbox.conf" to phantom), false)))
        val autoexec = lines.subList(lines.indexOf("[autoexec]"), lines.indexOfFirst { it.startsWith("[sdl]") })
        assertEquals(listOf("[autoexec]", "@echo off", "mount C <>", "mount C <overlay/> -t overlay", "C:",
            "C:", "imgmount D <RotP.iso> -t iso", "CD MPS", "CD PHANTOM",
            "imgmount E <MPS/PHANTOM/CD.ISO> -t iso", "cd ..\\..", "imgmount F <MPS/PHANTOM/CD.ISO> -t iso",
            "PHANTOM.BAT", "EXIT"), autoexec)
    }

    @Test fun anImageInTheLaunchFolderIsTheOneMountedThoughDosHasOneByTheSameName() {
        file("RotP.iso", "the game's")
        file("dosbox_windows/RotP.iso", "beside DOSBox")
        val config = "[autoexec]\nmount C \"..\"\nC:\nimgmount D RotP.iso -t iso\n"
        val lines = resolved(compose(DosLaunch("dosbox_windows", mapOf("dosbox.conf" to config), false)))
        assertTrue(lines.contains("imgmount D <dosbox_windows/RotP.iso> -t iso"))
    }

    @Test fun aPathOutOfTheGamesDriveIsRefused() {
        file("DOSBOX/dosbox.exe")
        val config = "[autoexec]\nmount c \"..\"\nmount d \"..\\..\\..\" -t cdrom\n"
        val failure = runCatching { compose(DosLaunch("DOSBOX", mapOf("dosbox.conf" to config), false)) }.exceptionOrNull()
        assertEquals("Unsafe DOS archive path", failure?.message)
    }
}
