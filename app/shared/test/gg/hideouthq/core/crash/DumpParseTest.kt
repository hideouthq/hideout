package gg.hideouthq.core.crash

import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.VpkPart
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class DumpParseTest {
    private val hud = ResourcePath("panorama/layout/hud.vxml_c")
    private fun pak11(part: VpkPart = VpkPart.Directory) = FatalAbout.Packed(PackedAt.Loading(Slot(11), part))

    private class Expected(val about: FatalAbout? = null, val fault: FaultRecord? = null, val corrupt: Boolean = false, val mounted: Set<Int>? = null)

    /** What the game's own dump in each real scenario says; null where the scenario left no game dump. */
    private val expected: Map<String, Expected?> = mapOf(
        "proton/close-crash-on-quit" to Expected(fault = FaultRecord(FaultRecord.AccessViolation, "client.dll")),
        "proton/close-crash-on-quit-later-lines" to Expected(fault = FaultRecord(FaultRecord.AccessViolation, "client.dll")),
        "proton/console-crash" to Expected(fault = FaultRecord(FaultRecord.AccessViolation, "engine2.dll")),
        "proton/console-crash-error" to Expected(FatalAbout.Other),
        "proton/load-order-broken-wins" to Expected(FatalAbout.Layout(hud), corrupt = true, mounted = setOf(10, 20)),
        "proton/mod-mounted-engine-crash" to Expected(fault = FaultRecord(FaultRecord.AccessViolation, "engine2.dll")),
        "proton/model-broken-no-crash" to null,
        "proton/panorama-layout-broken" to Expected(FatalAbout.Layout(hud), corrupt = true, mounted = setOf(11)),
        "proton/panorama-layout-broken-no-condebug" to Expected(FatalAbout.Layout(hud), corrupt = true, mounted = setOf(11)),
        "proton/quit-console" to null,
        "proton/sigkill" to null,
        "proton/sigsegv" to Expected(fault = FaultRecord(0xC000001DL, "tier0.dll")),
        "proton/steam-shutdown" to null,
        "proton/vpk-chunk-corrupt-access-violation" to Expected(fault = FaultRecord(FaultRecord.AccessViolation, "resourcesystem.dll"), mounted = setOf(11)),
        "proton/vpk-chunk-missing" to Expected(pak11(VpkPart.Chunk(0)), mounted = setOf(11)),
        "proton/vpk-directory-corrupt" to Expected(pak11(), corrupt = true),
        "proton/vpk-payload-short" to Expected(pak11(), mounted = setOf(11)),
        "proton/vpk-tree-truncated" to Expected(FatalAbout.ReadFailed, corrupt = true),
        "windows/close-window" to null,
        "windows/panorama-layout-broken" to Expected(FatalAbout.Layout(hud), corrupt = true, mounted = setOf(1, 2, 11)),
        "windows/terminate-process" to null,
        "windows/vpk-chunk-missing" to Expected(pak11(VpkPart.Chunk(0)), mounted = setOf(1, 2, 11)),
        "windows/vpk-directory-corrupt" to Expected(pak11(), corrupt = true),
        "windows/vpk-directory-corrupt-dialog-killed" to null,
    )

    @Test
    fun everyRealScenarioHasAnExpectation() {
        assertEquals(CrashFixtures.scenarios, expected.keys.sorted(), "a new fixture needs a line here")
    }

    @Test
    fun everyGameDumpParsesToWhatTheGameSaid() {
        for ((scenario, want) in expected) {
            val game = CrashFixtures.dumps(scenario).filter { it.name != null }
            if (want == null) {
                assertEquals(emptyList(), game.map { it.fileName }, "$scenario left no game dump")
                continue
            }
            val dump = Dump.parse(game.single().file(), game.single().parts)
            when (val ending = dump.ending) {
                is Ending.Fatal -> assertEquals(want.about, ending.about, scenario)
                is Ending.Fault -> assertEquals(want.fault, ending.record, scenario)
                Ending.Unreadable -> error("$scenario parsed as unreadable")
            }
            assertEquals(want.corrupt, dump.contentMarkedCorrupt, "$scenario marks content corrupt")
            assertEquals(want.mounted?.map(::Slot)?.toSet(), dump.mountedAtCrash, "$scenario search path")
        }
    }

    @Test
    fun steamsOwnDumpsAreNeverGameDumps() {
        val names = CrashFixtures.scenarios.flatMap { CrashFixtures.dumps(it) }.map { it.fileName }
        assertTrue("assert_20261129023304_5.dmp" in names)
        assertTrue(names.any { it.startsWith("crash_deadlock.exe_") })
        assertEquals(names.filter { it.startsWith("deadlock_") }, names.filter { DumpName.parse(it) != null })
        assertEquals(
            listOf(DumpReason.Error, DumpReason.AccessViolation, DumpReason.Crash, DumpReason.Other),
            listOf("deadlock_2026_1129_014612_0_error.mdmp", "DEADLOCK_2026_1129_020019_0_accessviolation.mdmp", "deadlock_2026_1129_011704_0_crash.mdmp", "deadlock_2027_0101_000000_3_hang.mdmp")
                .map { DumpName.parse(it)!!.reason },
        )
        assertNull(DumpName.parse("deadlock_2026_1129_014612_0_error.mdmp.tmp"))
    }

    @Test
    fun theSessionComesFromTheDumpsOwnClock() {
        val proton = CrashFixtures.gameDump("proton/vpk-directory-corrupt")
        val session = Dump.parse(proton.file(), proton.parts).session
        assertEquals(proton.writtenAt, session.crashedAt)
        assertEquals(11_237, (session.crashedAt - session.startedAt).inWholeMilliseconds)
        assertNull(session.map)
        assertTrue(session.beforeFirstFrame)
        val windows = Dump.parse(CrashFixtures.gameDump("windows/vpk-directory-corrupt").file(), CrashFixtures.gameDump("windows/vpk-directory-corrupt").parts).session
        assertEquals(1815, windows.uptime!!.inWholeSeconds, "the dialog stayed up half an hour, and the start is still right")
        val engine = Dump.parse(CrashFixtures.gameDump("proton/mod-mounted-engine-crash").file(), CrashFixtures.gameDump("proton/mod-mounted-engine-crash").parts).session
        assertEquals("new_player_basics", engine.map)
        assertFalse(engine.beforeFirstFrame)
        assertEquals(42, engine.uptime!!.inWholeSeconds)
    }

    @Test
    fun onlyTheDumpsOfAGameAskedToQuitAreOnItsWayOut() {
        val quitting = expected.filterValues { it != null }.keys.filter { scenario ->
            val dump = CrashFixtures.gameDump(scenario)
            Dump.parse(dump.file(), dump.parts).session.quitting
        }
        assertEquals(listOf("proton/close-crash-on-quit", "proton/close-crash-on-quit-later-lines"), quitting)
        val closed = CrashFixtures.gameDump("proton/close-crash-on-quit")
        assertEquals("After 2522 s on dl_hideout, while quitting", Dump.parse(closed.file(), closed.parts).summary[1])
    }

    @Test
    fun aGameIsOnItsWayOutOnlyUntilItDoesAnythingButQuit() {
        val closed = CrashFixtures.gameDump("proton/close-crash-on-quit")
        fun quitting(dump: FixtureDump) = Dump.parse(dump.file(), dump.parts).session.quitting
        assertTrue(quitting(closed.thenLogged("server acknowledged to slot 5 client only predicted into 3 slots, full repredict will occur")), "chatter after the request")
        assertFalse(
            quitting(closed.thenLogged("CHostStateMgr::QueueNewRequest( Loading (dl_hideout), 11 )", "HostStateRequest::Start(HSR_GAME):  loop(levelload) id(11) addons() desc(Loading (dl_hideout))", "Loading map \"dl_hideout\"")),
            "it loaded a map after the request",
        )
        assertFalse(quitting(closed.thenLogged("Avg Frame: 15.63ms, Avg Idle: 0.00ms - 3840 frames", after = 10.minutes)), "it ran on long after the request")
        assertFalse(quitting(CrashFixtures.gameDump("proton/console-crash").thenLogged("CHostStateMgr::QueueNewRequest( Quitting, 9 )", "SwitchToLoop game requested:  id [3] addons []")), "the quit was not its last request")
        assertFalse(quitting(CrashFixtures.gameDump("proton/console-crash").thenLogged("HostStateRequest::Start(HSR_QUIT)", after = 1.hours, then = -(1.hours))), "the request is stamped after it stopped")
    }

    @Test
    fun aPathIsMappedByItsTailAloneOnEitherSystem() {
        val windows = Dump.parse(CrashFixtures.gameDump("windows/vpk-directory-corrupt").file(), CrashFixtures.gameDump("windows/vpk-directory-corrupt").parts)
        val proton = Dump.parse(CrashFixtures.gameDump("proton/vpk-directory-corrupt").file(), CrashFixtures.gameDump("proton/vpk-directory-corrupt").parts)
        assertEquals((proton.ending as Ending.Fatal).about, (windows.ending as Ending.Fatal).about)
        assertEquals("""VPK directory for 'game\citadel\addons\pak11.vpk' corrupt""", (windows.ending as Ending.Fatal).said)
        assertEquals(PackedAt.Loading(Slot(100), VpkPart.Directory), packedAt("""D:\SteamLibrary\steamapps\common\Deadlock\game\citadel\hideout_addons2\pak01_dir.vpk"""))
        assertEquals(PackedAt.Loading(Slot(13), VpkPart.Chunk(2)), packedAt("""S:\steamapps\common\Deadlock\game\citadel\ADDONS\PAK13_002.VPK"""))
        assertEquals(PackedAt.Elsewhere("game/citadel/pak01_dir.vpk"), packedAt("""C:\Program Files (x86)\Steam\steamapps\common\Deadlock\game\citadel\pak01_dir.vpk"""))
        assertEquals(PackedAt.Elsewhere("game/citadel/addons2/pak03_dir.vpk"), packedAt("""S:\steamapps\common\Deadlock\game\citadel\addons2\pak03_dir.vpk"""))
    }

    @Test
    fun theUserReportedWordingNamesTheSlotToo() {
        val real = CrashFixtures.gameDump("windows/vpk-directory-corrupt")
        val reported = real.comment.replace(
            """VPK directory for 'C:\Program Files (x86)\Steam\steamapps\common\Deadlock\game\citadel\addons\pak11.vpk' corrupt""",
            """Content file c:\program files (x86)\steam\steamapps\common\deadlock\game\citadel\addons\pak11.vpk is corrupt (Chunk: directory). Verify integrity of game files.""",
        )
        val ending = Dump.parse(real.file(), MinidumpParts(reported, real.fault)).ending as Ending.Fatal
        assertEquals(pak11(), ending.about)
        assertFalse("program files" in ending.said.lowercase())
    }

    @Test
    fun nothingTheDetailsCarryNamesTheUsersFolders() {
        for (scenario in expected.filterValues { it != null }.keys) {
            val dump = CrashFixtures.gameDump(scenario)
            val ending = Dump.parse(dump.file(), dump.parts).ending as? Ending.Fatal ?: continue
            assertFalse(Regex("""(?<![A-Za-z])[A-Za-z]:[\\/]""").containsMatchIn(ending.said), "$scenario: ${ending.said}")
            assertFalse("Program Files" in ending.said, scenario)
        }
    }

    @Test
    fun anyPrefixOfARealCommentParsesWithoutThrowing() {
        for (scenario in expected.filterValues { it != null }.keys) {
            val dump = CrashFixtures.gameDump(scenario)
            for (end in 0..dump.comment.length step 97) {
                val parsed = Dump.parse(dump.file(), MinidumpParts(dump.comment.take(end), dump.fault))
                assertEquals(dump.file(), parsed.file)
            }
            val unread = Dump.parse(dump.file(), null).ending
            assertEquals(if (dump.name!!.reason == DumpReason.Error) Ending.Unreadable else Ending.Fault(null), unread, "$scenario with no comment")
        }
    }
}
