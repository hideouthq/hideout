package gg.hideouthq.feature.customgames

import gg.hideouthq.core.customgames.MenusBlock
import gg.hideouthq.core.customgames.MenusBlocker
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getSystemResourceEnvironment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PartsTest {
    @Test
    fun megabytesKeepOneDecimalUnderTen() {
        assertEquals("7.7", megabytes(7_700_000))
        assertEquals("12", megabytes(12_048_000))
        assertEquals("0", megabytes(0))
        assertEquals("2", megabytes(2_000_000))
    }

    @Test
    fun tryAgainIsOfferedOnlyWhereItCanHelp() {
        assertTrue(tryAgainHelps(Problem.TookTooLong))
        assertFalse(tryAgainHelps(Problem.InviteNotWorking), "a dead invite has nothing to try again")
    }

    @Test
    fun menusInTheWayAreNamedWithWhatToTurnOff() = runBlocking {
        val environment = getSystemResourceEnvironment()
        fun words(by: MenusBlocker) = problemWords(Problem.MenusBlocked(by), host = true, hostName = null, mode = Phrase.Plain("Pillars"))
        suspend fun said(by: MenusBlocker) = words(by).let { (title, body) -> title.load(environment) to body.load(environment) }
        val addons = MenusBlock("citadel/addons", "pak03_dir.vpk")

        assertEquals(
            "Old UI is in the way" to "Old UI replaces Deadlock’s main menu, so Hideout’s menus can’t load. Turn it off while you play Hideout games, then try again.",
            said(MenusBlocker.LibraryMod(addons, "Old UI")),
        )
        assertEquals(
            "Another mod’s menus are in the way" to "pak03_dir.vpk in citadel/addons replaces Deadlock’s main menu, so Hideout’s menus can’t load. Turn that mod off in the tool that installed it, then try again.",
            said(MenusBlocker.Foreign(addons)),
        )
        assertEquals(
            "A Modlock dev session is in the way" to "Its menus load ahead of Hideout’s, so Deadlock can’t play a mode. Stop the Modlock dev session and close Deadlock, then try again.",
            said(MenusBlocker.DevSession(MenusBlock("citadel/modlock_dev/31bb65da30bd1ed1", "pak01_dir.vpk"))),
        )
    }

    @Test
    fun aLongPathKeepsItsEndsAroundAnEllipsis() {
        val path = "/home" + "a".repeat(200) + "XYZ"
        assertEquals("/homeaaaaa…aaaaaaaXYZ", middleTruncate(path))
        assertEquals("/mode", middleTruncate("/mode"))
    }
}
