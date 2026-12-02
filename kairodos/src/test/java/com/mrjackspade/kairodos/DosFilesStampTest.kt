package com.mrjackspade.kairodos

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** A game's content ID stays the one it was imported with; what it plays follows its files (KairoDos#158). */
class DosFilesStampTest {
    private val id = "sha256-dos-manifest-v1:" + "ab".repeat(32)

    @Test
    fun anUnchangedGamesDriveIsItsContentId() {
        val game = DosLibrary.Game("Game.zip", "", "Game.zip", false, fingerprint = "10:20", contentId = id)
        // Drives prepared before this keep their base: their marker is the content ID.
        assertEquals(id, game.filesStamp)
    }

    @Test
    fun aChangedGameKeepsItsIdAndGetsANewDrive() {
        val changed = DosLibrary.Game("Game.zip", "", "Game.zip", false, fingerprint = "11:30", contentId = id,
            idFingerprint = "10:20")
        val again = changed.copy(fingerprint = "12:40")
        assertEquals(id, changed.contentId)
        assertNotEquals(id, changed.filesStamp)
        assertNotEquals(changed.filesStamp, again.filesStamp)
    }
}
