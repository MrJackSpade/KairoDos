package com.mrjackspade.kairodos

import java.io.File
import java.nio.file.Files
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A GOG install: its manifest, where installs are in a games folder, and the launch its play tasks give. */
class DosGogInstallTest {
    private class Installed(vararg files: Pair<String, Any>) : DosClickteamLaunch.Files {
        private val byPath = files.associate { (path, content) ->
            path.lowercase(Locale.ROOT) to (content as? ByteArray ?: (content as String).toByteArray(Charsets.ISO_8859_1))
        }
        override fun read(path: String) = byPath[path.lowercase(Locale.ROOT)]
        override fun exists(path: String) = path.lowercase(Locale.ROOT) in byPath
    }

    private val dosbox = "MZ ... DOSBox version 0.74-2 ... IMGMOUNT ...".toByteArray()

    /** The Elder Scrolls: Arena's manifest, as GOG installs it (its document tasks left out). */
    private val arenaManifest = """
        {
            "buildId": "52095366602486432",
            "gameId": "1435828982",
            "name": "The Elder Scrolls: Arena",
            "playTasks": [
                {
                    "arguments": "-conf \"..\\dosbox_arena.conf\" -conf \"..\\dosbox_arena_single.conf\" -noconsole -c \"exit\"",
                    "category": "game",
                    "isPrimary": true,
                    "name": "The Elder Scrolls: Arena",
                    "path": "DOSBOX\\dosbox.exe",
                    "type": "FileTask",
                    "workingDir": "DOSBOX"
                },
                {
                    "arguments": "1435828982",
                    "category": "tool",
                    "name": "Graphic Mode Setup",
                    "path": "DOSBOX\\GOGDOSConfig.exe",
                    "type": "FileTask",
                    "workingDir": "DOSBOX"
                },
                {
                    "category": "document",
                    "link": "http://www.gog.com/support/the_elder_scrolls_arena",
                    "name": "Support",
                    "type": "URLTask"
                }
            ],
            "rootGameId": "1435828982",
            "version": 1
        }
    """.trimIndent()

    private val arenaSingle = "[ipx]\r\nipx=false\r\n\r\n[autoexec]\r\n# Lines in this section will be run at startup.\r\n" +
        "@ECHO OFF\r\ncls\r\nmount c \"..\"\r\nmount C \"..\\cloud_saves\" -t overlay\r\nmount d \"..\" -t cdrom\r\nc:\r\ncls\r\n" +
        "@SET ARENADATA=C:\r\n@d:\r\n@ACD -Ssbpdig.adv -IOS220 -IRQS7 -DMAS1 -Mgenmidi.adv -IOM330 -IRQM2 -DMAM1\r\nexit"

    @Test fun aManifestGivesItsGameTasksPrimaryFirstAndNotItsTools() {
        val manifest = DosGogInstall.manifest("\uFEFF" + arenaManifest)!!
        assertEquals("1435828982", manifest.gameId)
        assertEquals("1435828982", manifest.rootGameId)
        assertEquals(listOf(DosGogInstall.Task("DOSBOX/dosbox.exe",
            "-conf \"..\\dosbox_arena.conf\" -conf \"..\\dosbox_arena_single.conf\" -noconsole -c \"exit\"", "DOSBOX")),
            manifest.tasks)
    }

    /** BioForge's manifest (setup 2.1.0.14), from before play tasks had categories: its primary task is the game. */
    @Test fun aManifestWithoutCategoriesGivesItsPrimaryTaskAndNotItsTools() {
        val manifest = DosGogInstall.manifest("""{"gameId": "1207659125", "rootGameId": "1207659125", "name": "Bioforge", "playTasks": [
            {"isPrimary": true, "type": "FileTask", "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\dosboxBIO.conf\" -conf \"..\\dosboxBIO_single.conf\" -noconsole -c \"exit\""},
            {"name": "Graphic Mode Setup", "type": "FileTask", "path": "DOSBOX\\GOGDOSConfig.exe", "workingDir": "DOSBOX", "arguments": "1207659125"},
            {"name": "Launch Settings", "type": "FileTask", "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\dosboxBIO.conf\" -conf \"..\\dosboxBIO_settings.conf\" -noconsole -c \"exit\""},
            {"name": "Reference Card", "type": "FileTask", "path": "BioForge - Reference Card.pdf", "workingDir": ""}]}""")!!
        assertEquals(listOf(DosGogInstall.Task("DOSBOX/dosbox.exe",
            "-conf \"..\\dosboxBIO.conf\" -conf \"..\\dosboxBIO_single.conf\" -noconsole -c \"exit\"", "DOSBOX")), manifest.tasks)
    }

    /** Spelljammer's play task (setup 2.3) names no working folder: it starts in the install folder, where its configurations are. */
    @Test fun aTaskNamingNoWorkingFolderStartsInTheInstallFolder() {
        val manifest = """{"gameId": "1582445378", "rootGameId": "1582445378", "playTasks": [
            {"category": "game", "isPrimary": true, "type": "FileTask", "path": "DOSBOX/DOSBox.exe",
             "arguments": "-noconsole -conf spelljam-eng-base.conf -conf spelljam-eng-graphics.conf -conf spelljam-eng-game.conf"}]}"""
        val launch = DosGogInstall.launch(Installed("goggame-1582445378.info" to manifest, "DOSBOX/DOSBox.exe" to dosbox,
            "spelljam-eng-base.conf" to "[cpu]\ncycles=fixed 15000\n", "spelljam-eng-graphics.conf" to "[render]\naspect=true\n",
            "spelljam-eng-game.conf" to "[autoexec]\nSPACE\n"), listOf("goggame-1582445378.info"))!!
        assertEquals("", launch.folder)
        assertEquals(mapOf("dosbox.conf" to "[cpu]\ncycles = fixed 15000\n[render]\naspect = true\n[autoexec]\nSPACE\n"), launch.configs)
    }

    @Test fun anInstalledArchivesCommentKeepsTheShortcutThatStartsIt() {
        val entry = DosClickteamLaunch.Entry("DOSBOX/dosbox.exe",
            "-conf \"..\\dosboxDarklands.conf\" -conf \"..\\dosboxDarklands_single.conf\" -noconsole -c exit", "DOSBOX")
        val installed = DosGogSetup.Installed("sha256-dos-gog-setup-v1:ab", null, listOf(entry))
        assertEquals(installed, DosGogSetup.installed(DosGogSetup.comment(installed)))
        val manifestOnly = DosGogSetup.Installed("sha256-dos-gog-setup-v1:cd", "The Elder Scrolls: Arena")
        assertEquals(manifestOnly, DosGogSetup.installed(DosGogSetup.comment(manifestOnly)))
    }

    @Test fun aManifestWithNoGameToPlayIsNotOne() {
        assertNull(DosGogInstall.manifest("{\"gameId\": \"2\", \"rootGameId\": \"1\", \"name\": \"Soundtrack\"}"))
        assertNull(DosGogInstall.manifest("{\"gameId\": \"2\", \"playTasks\": [{\"category\": \"document\", \"type\": \"FileTask\", \"path\": \"Manual.pdf\"}]}"))
    }

    @Test fun installsAreTheOutermostFoldersHoldingAManifest() {
        val paths = listOf("GOG/Arena/goggame-1435828982.info", "GOG/Arena/DOSBOX/dosbox.exe", "GOG/Arena/ACD.EXE",
            "GOG/Arena/Extra/goggame-7.info", "GOG/Daggerfall/goggame-1.info", "GOG/Daggerfall/FALL.EXE",
            "Keen/GOGGAME-5.INFO", "Keen/KEEN1.EXE", "Doom/goggame.info", "Doom/DOOM.EXE", "Alley Cat.zip")
        assertEquals(setOf("GOG/Arena", "GOG/Daggerfall", "Keen"), DosGogInstall.installFolders(paths).toSet())
    }

    @Test fun aGamesFolderThatIsAnInstallIsOne() {
        assertEquals(listOf(""), DosGogInstall.installFolders(listOf("goggame-1.info", "GAME.EXE", "Sub/goggame-2.info")))
    }

    @Test fun arenaStartsGogsDosboxInItsDosboxFolderWithBothConfigurations() {
        val launch = DosGogInstall.launch(Installed(
            "goggame-1435828982.info" to arenaManifest,
            "DOSBOX/dosbox.exe" to dosbox,
            "DOSBOX/GOGDOSConfig.exe" to "MZ config".toByteArray(),
            "dosbox_arena.conf" to "[dosbox]\r\nmachine=svga_s3\r\nmemsize=32\r\n\r\n[cpu]\r\ncycles=fixed 20000\r\n",
            "dosbox_arena_single.conf" to arenaSingle,
            "ACD.EXE" to "MZ game".toByteArray()), listOf("goggame-1435828982.info"))!!
        assertEquals("DOSBOX", launch.folder)
        assertEquals(mapOf("dosbox.conf" to "[dosbox]\nmachine = svga_s3\nmemsize = 32\n[cpu]\ncycles = fixed 20000\n" +
            "[ipx]\nipx = false\n[autoexec]\n# Lines in this section will be run at startup.\n@ECHO OFF\ncls\nmount c \"..\"\n" +
            "mount C \"..\\cloud_saves\" -t overlay\nmount d \"..\" -t cdrom\nc:\ncls\n@SET ARENADATA=C:\n@d:\n" +
            "@ACD -Ssbpdig.adv -IOS220 -IRQS7 -DMAS1 -Mgenmidi.adv -IOM330 -IRQM2 -DMAM1\nexit\nexit\n"), launch.configs)
    }

    @Test fun thePrimaryTaskIsTheStandardVersionAndOtherGameTasksAreVersionsToo() {
        val manifest = """{"gameId": "9", "rootGameId": "9", "playTasks": [
            {"category": "game", "type": "FileTask", "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\dosboxU2.conf\" -conf \"..\\dosboxU2_single.conf\""},
            {"category": "game", "type": "FileTask", "isPrimary": true, "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\dosboxU1.conf\" -conf \"..\\dosboxU1_single.conf\""}]}"""
        val launch = DosGogInstall.launch(Installed("goggame-9.info" to manifest, "DOSBOX/dosbox.exe" to dosbox,
            "dosboxU1.conf" to "[cpu]\ncycles=1000\n", "dosboxU1_single.conf" to "[autoexec]\nULTIMA1\n",
            "dosboxU2.conf" to "[cpu]\ncycles=2000\n", "dosboxU2_single.conf" to "[autoexec]\nULTIMA2\n"),
            listOf("goggame-9.info"))!!
        assertEquals(mapOf("dosbox.conf" to "[cpu]\ncycles = 1000\n[autoexec]\nULTIMA1\n",
            "dosboxU2_single.conf" to "[cpu]\ncycles = 2000\n[autoexec]\nULTIMA2\n"), launch.configs)
    }

    @Test fun theGamesOwnManifestIsReadNotADlcs() {
        val dlc = """{"gameId": "8", "rootGameId": "9", "playTasks": [
            {"category": "game", "type": "FileTask", "isPrimary": true, "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\dlc.conf\""}]}"""
        val game = """{"gameId": "9", "rootGameId": "9", "playTasks": [
            {"category": "game", "type": "FileTask", "isPrimary": true, "path": "DOSBOX\\dosbox.exe", "workingDir": "DOSBOX",
             "arguments": "-conf \"..\\game.conf\""}]}"""
        val launch = DosGogInstall.launch(Installed("goggame-8.info" to dlc, "goggame-9.info" to game, "DOSBOX/dosbox.exe" to dosbox,
            "dlc.conf" to "[autoexec]\nDLC\n", "game.conf" to "[autoexec]\nGAME\n"), listOf("goggame-8.info", "goggame-9.info"))!!
        assertEquals(mapOf("dosbox.conf" to "[autoexec]\nGAME\n"), launch.configs)
    }

    @Test fun anInstallWhosePrimaryTaskIsNotDosboxHasNoLaunch() {
        val manifest = """{"gameId": "3", "rootGameId": "3", "playTasks": [
            {"category": "game", "type": "FileTask", "isPrimary": true, "path": "scummvm\\scummvm.exe", "workingDir": "scummvm",
             "arguments": "-c \"..\\comi.ini\" comi"}]}"""
        assertNull(DosGogInstall.launch(Installed("goggame-3.info" to manifest, "scummvm/scummvm.exe" to "MZ ScummVM".toByteArray()),
            listOf("goggame-3.info")))
    }

    @Test fun aPreparedDriveIsReadForItsLaunchWhenItStarts() {
        val drive = Files.createTempDirectory("gog-drive").toFile()
        try {
            fun put(path: String, bytes: ByteArray) = File(drive, path).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            put("goggame-1435828982.info", arenaManifest.toByteArray())
            put("DOSBOX/DOSBox.exe", dosbox)
            put("dosbox_arena.conf", "[cpu]\r\ncycles=fixed 20000\r\n".toByteArray())
            put("DOSBOX_ARENA_SINGLE.CONF", arenaSingle.toByteArray())
            val launch = DosGogInstall.launch(drive)!!
            assertEquals("DOSBOX", launch.folder)
            assertEquals(listOf("dosbox.conf"), launch.configs.keys.toList())
            assertEquals(true, launch.configs.getValue("dosbox.conf").contains("@ACD -Ssbpdig.adv"))
        } finally { drive.deleteRecursively() }
    }

    @Test fun aDriveWithNoManifestHasNoLaunchOfItsOwn() {
        val drive = Files.createTempDirectory("plain-drive").toFile()
        try {
            File(drive, "GAME/goggame-1.info").apply { parentFile!!.mkdirs(); writeText(arenaManifest) }
            File(drive, "GAME.EXE").writeText("MZ")
            assertNull(DosGogInstall.launch(drive))
        } finally { drive.deleteRecursively() }
    }
}
