package com.mrjackspade.kairodos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A GOG setup's slices, the language whose files it installs, and its installed archive's comment. */
class DosGogSetupTest {
    @Test
    fun slicesAreTheProgramsNumberedBinsInOrder() {
        val siblings = listOf(
            "setup_game_1.0-10.bin", "setup_game_1.0-2.bin", "setup_game_1.0-1.bin", "setup_game_1.0.exe",
            "setup_game_1.0-1.txt", "setup_other-1.bin", "setup_game_1.0-x.bin"
        ).associateWith { it }
        assertEquals(listOf("setup_game_1.0-1.bin", "setup_game_1.0-2.bin", "setup_game_1.0-10.bin"),
            DosGogSetup.parts("Setup_Game_1.0.exe", siblings).map { it.first })
    }

    @Test
    fun severalSlicesOnADiskAreInDiskThenLetterOrder() {
        val siblings = listOf("setup-2a.bin", "setup-1b.bin", "setup-1a.bin").associateWith { it }
        assertEquals(listOf("setup-1a.bin", "setup-1b.bin", "setup-2a.bin"), DosGogSetup.parts("setup.exe", siblings).map { it.first })
    }

    @Test
    fun aSetupWithNoSlicesHasNone() {
        assertEquals(emptyList<Pair<String, String>>(), DosGogSetup.parts("setup_arena.exe", mapOf("setup_arena.exe" to "x")))
    }

    @Test
    fun theDevicesLanguageIsChosenElseItsLanguageElseTheFirstOffered() {
        val offered = listOf("de-DE", "en-US", "fr-FR")
        assertEquals("fr-FR", DosGogSetup.chooseLanguage(offered, "fr-FR"))
        assertEquals("en-US", DosGogSetup.chooseLanguage(offered, "en-GB"))
        assertEquals("de-DE", DosGogSetup.chooseLanguage(offered, "ja-JP"))
        assertNull(DosGogSetup.chooseLanguage(emptyList(), "en-US"))
    }

    @Test
    fun theInstalledArchivesCommentNamesItsSetupAndTheGame() {
        val id = DosGogSetup.PREFIX + "ab".repeat(32)
        val named = DosGogSetup.Installed(id, "The Elder Scrolls: Arena")
        assertEquals(named, DosGogSetup.installed(DosGogSetup.comment(named)))
        assertEquals(DosGogSetup.Installed(id, null), DosGogSetup.installed(DosGogSetup.comment(DosGogSetup.Installed(id, null))))
        assertNull(DosGogSetup.installed("Made by some archiver"))
        assertNull(DosGogSetup.installed("{not json"))
        assertNull(DosGogSetup.installed("""{"format":"kairo-clickteam-v1","installer":"x","shortcuts":[]}"""))
    }

    @Test
    fun theInstalledArchiveIsNamedAfterTheGame() {
        assertEquals("The Elder Scrolls - Arena.zip", DosGogSetup.archiveName("The Elder Scrolls: Arena"))
        assertEquals("AC - DC - Live.zip", DosGogSetup.archiveName("AC/DC: Live"))
        assertEquals("Why Not.zip", DosGogSetup.archiveName("Why Not?"))
        assertEquals("Ultima VII - Part Two.zip", DosGogSetup.archiveName("  Ultima VII \\ Part Two. "))
    }

    @Test
    fun theGamesNameIsItsOwnManifestsElseTheFirstNamed() {
        val dlc = """{"gameId":"2","rootGameId":"1","name":"Arena Soundtrack"}"""
        val game = """{"gameId":"1","name":"The Elder Scrolls: Arena"}"""
        assertEquals("The Elder Scrolls: Arena", DosGogInstall.name(listOf(dlc, game)))
        assertEquals("Arena Soundtrack", DosGogInstall.name(listOf("""{"gameId":"1"}""", dlc)))
        assertNull(DosGogInstall.name(listOf("""{"gameId":"1"}""")))
        assertEquals("The Elder Scrolls: Arena", DosGogInstall.name(listOf("﻿" + game)))
    }
}
