package com.mrjackspade.kairodos

import org.junit.Assert.assertEquals
import org.junit.Test

/** The name a game no catalog names shows: its file's, or the one its own files give it. */
class DosGameNameTest {
    private fun game(path: String, installer: Boolean = false, ownName: String? = null) =
        DosLibrary.Game(path, "", path, false, fingerprint = "", contentId = "x", installer = installer, ownName = ownName)

    @Test
    fun aFilesNameKeepsItsDots() {
        val setup = game("GOG/setup_the_elder_scrolls_arena_1.07_(28043).exe", installer = true)
        assertEquals("setup_the_elder_scrolls_arena_1.07_(28043) - Installer", setup.nameTitle)
        assertEquals("Dr. Sulfur's Night Lab", game("Dr. Sulfur's Night Lab.zip").nameTitle)
    }

    @Test
    fun theGamesOwnNameIsShownForTheSetupAndItsInstall() {
        assertEquals("The Elder Scrolls: Arena - Installer",
            game("GOG/setup_arena.exe", installer = true, ownName = "The Elder Scrolls: Arena").nameTitle)
        assertEquals("The Elder Scrolls: Arena", game("GOG/The Elder Scrolls - Arena.zip", ownName = "The Elder Scrolls: Arena").nameTitle)
    }
}
