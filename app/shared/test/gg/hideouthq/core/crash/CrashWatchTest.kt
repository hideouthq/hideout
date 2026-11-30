package gg.hideouthq.core.crash

import gg.hideouthq.core.data.CacheStorage
import gg.hideouthq.core.data.ProcessScan
import gg.hideouthq.core.data.fake.FakeGameLauncher
import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.library.GameActivity
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.LibraryProblem
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.LoadingOwner
import gg.hideouthq.core.library.ModLibrary
import gg.hideouthq.core.library.ModLoading
import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.VpkPart
import gg.hideouthq.core.library.relativePath
import gg.hideouthq.core.library.withoutHideoutBlock
import gg.hideouthq.feature.shell.ShellViewModel
import gg.hideouthq.feature.withViewModels
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal class CountingStorage(private val inner: CacheStorage = MemoryStorage()) : CacheStorage {
    var reads = 0
    var writes = 0
    override suspend fun read(name: String): String? = inner.read(name).also { reads++ }
    override suspend fun write(name: String, text: String) = inner.write(name, text).also { writes++ }
}

/** Hideout's real library and the watch over one game, with the game's process and its dump folder driven by the test. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Watched(
    val test: TestScope,
    mods: List<TestMod>,
    val storage: CountingStorage = CountingStorage(),
    val dumps: FixtureDumps = FixtureDumps(),
    val world: CrashLibrary = CrashLibrary(mods),
    integrity: IntegrityCheck = world.files.integrity,
) {
    val clock = object : Clock {
        override fun now(): Instant = Base + test.testScheduler.currentTime.milliseconds
    }
    val library: ModLibrary = world.open(test.backgroundScope)
    val log = mutableListOf<String>()
    val watch = CrashWatch(library, world.files, dumps, integrity, world.indexes, storage, test.backgroundScope, clock, log = { log += it })

    fun start() {
        library.start()
        watch.start()
        settle()
        assertIs<LibraryStatus.Ready>(library.state.value.library)
    }

    fun settle(time: Duration = 3.seconds) {
        test.advanceTimeBy(time)
        test.runCurrent()
    }

    fun play() {
        world.processes.scan = ProcessScan.Seen(game = true)
        settle()
    }

    /** The game ends; with [dump], its handler wrote that real dump as it went. Returns how long until the dialog had something to show. */
    fun end(dump: FixtureDump? = null): Duration? {
        dump?.let { dumps.write(it, clock.now()) }
        world.processes.scan = ProcessScan.Seen()
        val gone = test.testScheduler.currentTime
        repeat(50) {
            test.advanceTimeBy(100.milliseconds)
            test.runCurrent()
            if (watch.dialog.value is CrashDialog.Ready) return (test.testScheduler.currentTime - gone).milliseconds
        }
        return null
    }

    val report: CrashReport get() = (watch.dialog.value as CrashDialog.Ready).report

    companion object {
        val Base: Instant = Instant.parse("2026-11-29T01:00:00Z")
    }
}

/** An integrity check that waits to read until its [gate] opens: what the files' owner does meanwhile happens during the read. */
internal class HeldCheck(private val inner: IntegrityCheck) : IntegrityCheck {
    val gate = CompletableDeferred<Unit>()
    var waiting = false
        private set

    override suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget): IntegrityReport {
        waiting = true
        gate.await()
        return inner.verify(root, sets, depth, budget).also { waiting = false }
    }
}

/** [mods] after a crash whose check of their sets is held, still reading, until [release]. */
internal class Held(test: TestScope, mods: List<TestMod>) {
    private val world = CrashLibrary(mods)
    val integrity = HeldCheck(world.files.integrity)
    val watched = Watched(test, mods, world = world, integrity = integrity)

    fun crash() {
        watched.start()
        watched.play()
        watched.end(CrashFixtures.gameDump("proton/vpk-tree-truncated"))
        assertTrue(integrity.waiting, "the check has begun")
    }

    fun release() {
        integrity.gate.complete(Unit)
        watched.settle()
    }

    fun reorder() {
        val view = watched.library.state.value.orderView!!
        watched.library.reorder(view, view.sets.reversed())
        watched.settle()
    }

    fun slots(): Map<String, Int> = (watched.library.state.value.library as LibraryStatus.Ready).records.filter { it.enabled }
        .associate { record -> record.installId to record.sets.mapNotNull(record::numberOf).single().value }
}

private val truncated = FakeVpk.of(mapOf("scripts/heroes.vdata_c" to ByteArray(64))).copyOf(40)

@OptIn(ExperimentalCoroutinesApi::class)
class CrashWatchTest {
    private val neon = TestMod("neon", "Neon Skins", 11)
    private val directory = CrashFixtures.gameDump("proton/vpk-directory-corrupt")

    @Test
    fun aNormalEndCostsOneListingAndNothingElse() = runTest {
        val quiet = CrashFixtures.scenarios.filter { scenario -> CrashFixtures.dumps(scenario).none { it.name != null } }
        assertEquals(
            listOf("proton/model-broken-no-crash", "proton/quit-console", "proton/sigkill", "proton/steam-shutdown", "windows/close-window", "windows/terminate-process", "windows/vpk-directory-corrupt-dialog-killed"),
            quiet,
        )
        val old = CrashFixtures.gameDump("proton/console-crash")
        val watched = Watched(this, listOf(neon), dumps = FixtureDumps().apply { write(old, Watched.Base - 1.hours) })
        watched.start()
        assertEquals(1, watched.dumps.lists, "one listing at start")
        for (scenario in quiet) {
            watched.play()
            val lists = watched.dumps.lists
            val stored = watched.storage.reads + watched.storage.writes
            watched.world.processes.scan = ProcessScan.Seen()
            while (watched.library.state.value.deadlock != GameActivity.Closed) watched.settle(100.milliseconds)
            assertEquals(lists + 1, watched.dumps.lists, "$scenario: one listing the moment Deadlock is seen closed")
            watched.settle(30.seconds)
            assertEquals(lists + 1, watched.dumps.lists, "$scenario: nothing more after it")
            assertEquals(0, watched.dumps.reads, "$scenario: no dump is read")
            assertEquals(stored, watched.storage.reads + watched.storage.writes, "$scenario: nothing is read or saved")
            assertNull(watched.watch.dialog.value, scenario)
        }
    }

    @Test
    fun aCrashShowsOneDialogNamingTheModWithinThePollOfTheGameEnding() = runTest {
        val watched = Watched(this, listOf(neon, TestMod("other", "Other", 12)))
        watched.start()
        watched.play()
        val took = watched.end(directory)
        println("game exit to dialog: $took, with Deadlock's process read every 2 s")
        assertTrue(took != null && took <= 2.seconds, "shown $took after the game ended")
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), PackedAt.Loading(Slot(11), VpkPart.Directory)), watched.report.blame)
        assertEquals(listOf<Fix>(Fix.TurnOff("neon")), watched.report.fixes(watched.library.state.value))
        assertEquals(1, watched.dumps.reads)
        assertTrue(watched.report.steamChecks)
        assertFalse("/" in watched.report.details.substringBefore("Hideout:").replace("game\\", ""), watched.report.details)
        assertTrue(watched.log.single { it.startsWith("Deadlock crashed") }.contains("FrozenAtStart"))
    }

    @Test
    fun turningTheModOffSavesTheChoiceAndRemembersTheCrash() = runTest {
        val storage = CountingStorage()
        val watched = Watched(this, listOf(neon), storage)
        watched.start()
        watched.play()
        watched.end(directory)
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        assertNull(watched.watch.dialog.value)
        assertFalse((watched.library.state.value.library as LibraryStatus.Ready).records.single().enabled, "the mod is off once Deadlock is closed")
        val again = Watched(this, listOf(neon), storage, watched.dumps)
        again.start()
        assertNull(again.watch.dialog.value, "a restart does not show an answered crash again")
        again.play()
        again.end(CrashFixtures.gameDump("proton/console-crash"))
        assertIs<Blame.Unattributed>(again.report.blame, "a newer crash is shown")
    }

    @Test
    fun notNowRemembersTheCrashAndLeavesTheModOn() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        watched.play()
        watched.end(directory)
        watched.watch.act(CrashAction.Dismiss)
        watched.settle()
        assertNull(watched.watch.dialog.value)
        assertTrue((watched.library.state.value.library as LibraryStatus.Ready).records.single().enabled)
        watched.play()
        watched.end()
        assertNull(watched.watch.dialog.value)
        assertEquals(1, watched.dumps.reads)
    }

    @Test
    fun aGameThatStopsOnItsWayOutShowsNothingAndARealCrashLaterStillShows() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        watched.play()
        assertNull(watched.end(CrashFixtures.gameDump("proton/close-crash-on-quit")), "closing the game shows no dialog")
        watched.settle(30.seconds)
        assertNull(watched.watch.dialog.value)
        assertTrue("fault:c0000005:client.dll" in watched.log.single { it.startsWith("Deadlock stopped while quitting") })
        val again = Watched(this, listOf(neon), watched.storage, watched.dumps)
        again.start()
        assertNull(again.watch.dialog.value, "nor at the next start")
        again.play()
        again.end(directory)
        assertIs<Blame.Named>(again.report.blame, "a real crash after it is shown")
    }

    @Test
    fun aGameThatStopsOnEveryCloseKeepsNoNamesOfDumpsSinceDeleted() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        repeat(3) {
            watched.play()
            watched.end(CrashFixtures.gameDump("proton/close-crash-on-quit"))
            watched.settle(10.seconds)
        }
        val listed = watched.dumps.list(watched.world.root) as DumpListing.Listed
        listed.files.dropLast(1).forEach { watched.dumps.delete(it.name) }
        watched.play()
        watched.end(CrashFixtures.gameDump("proton/close-crash-on-quit"))
        val record = Json.decodeFromString<CrashRecord>(watched.storage.read("crash-record.json")!!)
        val onDisk = (watched.dumps.list(watched.world.root) as DumpListing.Listed).files.map { it.name.value }.toSet()
        assertEquals(2, onDisk.size)
        assertEquals(onDisk, record.handled)
        assertNull(watched.watch.dialog.value)
    }

    @Test
    fun aGameThatSaysWhatBrokeAsItQuitsIsACrash() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        watched.play()
        val quitting = directory.askedToQuit()
        assertTrue(Dump.parse(quitting.file(), quitting.parts).session.quitting)
        watched.end(quitting)
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), PackedAt.Loading(Slot(11), VpkPart.Directory)), watched.report.blame)
        assertEquals(listOf<Fix>(Fix.TurnOff("neon")), watched.report.fixes(watched.library.state.value))
        assertEquals(Aftermath.WillCheck, watched.report.aftermath(watched.library.state.value))
    }

    @Test
    fun aCrashWhileHideoutWasClosedIsFoundAtStart() = runTest {
        val storage = CountingStorage()
        Watched(this, listOf(neon), storage).start()
        val later = Watched(this, listOf(neon), storage, FixtureDumps().apply { write(directory, Watched.Base + 10.seconds) })
        later.settle(20.seconds)
        later.start()
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), PackedAt.Loading(Slot(11), VpkPart.Directory)), later.report.blame)
        assertTrue(later.log.single { it.startsWith("Deadlock crashed") }.contains("ReadNow"))
    }

    @Test
    fun aCrashFoundAtStartIsShownThoughALaterGameStoppedOnItsWayOut() = runTest {
        val storage = CountingStorage()
        Watched(this, listOf(neon), storage).start()
        val dumps = FixtureDumps().apply {
            write(directory, Watched.Base + 10.seconds)
            write(CrashFixtures.gameDump("proton/close-crash-on-quit"), Watched.Base + 15.seconds)
        }
        val later = Watched(this, listOf(neon), storage, dumps)
        later.settle(20.seconds)
        later.start()
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), PackedAt.Loading(Slot(11), VpkPart.Directory)), later.report.blame)
        later.watch.act(CrashAction.Dismiss)
        later.settle()
        val again = Watched(this, listOf(neon), storage, dumps)
        again.start()
        assertNull(again.watch.dialog.value, "both were answered")
    }

    @Test
    fun dumpsFromBeforeTheFirstRunOrOlderThanThreeDaysStaySilent() = runTest {
        val old = Watched(this, listOf(neon), dumps = FixtureDumps().apply { write(directory, Watched.Base - 1.seconds) })
        old.start()
        assertNull(old.watch.dialog.value, "older than the first run")
        val storage = CountingStorage(MemoryStorage(mapOf("crash-record.json" to """{"baselineMs":${(Watched.Base - 100.hours).toEpochMilliseconds()}}""")))
        val stale = Watched(this, listOf(neon), storage, FixtureDumps().apply { write(directory, Watched.Base - 73.hours) })
        stale.start()
        assertNull(stale.watch.dialog.value, "three days old")
        assertEquals(0, old.dumps.reads + stale.dumps.reads)
    }

    @Test
    fun ofSeveralUnseenCrashesOnlyTheNewestIsShown() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        watched.play()
        watched.dumps.write(CrashFixtures.gameDump("proton/console-crash"), watched.clock.now())
        watched.settle(1.seconds)
        watched.end(directory)
        assertIs<Blame.Named>(watched.report.blame)
        watched.watch.act(CrashAction.Dismiss)
        watched.settle()
        watched.play()
        watched.end()
        assertNull(watched.watch.dialog.value, "the older crash was passed over, not queued")
    }

    @Test
    fun theLibraryTheGameRanWithIsBlamedEvenWhenItChangesAsTheGameCloses() = runTest {
        val watched = Watched(this, listOf(neon, TestMod("other", "Other", 12)))
        watched.start()
        watched.play()
        watched.library.reorder(watched.library.state.value.orderView!!, listOf("other", "neon"))
        watched.settle()
        watched.end(directory)
        watched.settle()
        val records = (watched.library.state.value.library as LibraryStatus.Ready).records
        val slots = records.associate { record -> record.installId to record.sets.mapNotNull(record::numberOf).single().value }
        assertTrue(slots.getValue("other") < slots.getValue("neon") && slots.getValue("neon") != 11, "the reorder renumbered the sets once Deadlock closed: $slots")
        assertEquals(Culprit.Mod("neon", "Neon Skins"), (watched.report.blame as Blame.Named).culprit, "pak11 held Neon Skins while the game ran")
    }

    @Test
    fun aCheckAfterAReorderReadsEachModWhereItIsNow() = runTest {
        val watched = Watched(this, listOf(TestMod("fine", "Fine", 11), TestMod("moved", "Moved", 12), TestMod("cut", "Cut Short", 13, installed = truncated)))
        watched.start()
        watched.play()
        watched.library.reorder(watched.library.state.value.orderView!!, listOf("moved", "fine", "cut"))
        watched.settle()
        val dump = CrashFixtures.gameDump("proton/vpk-tree-truncated")
        var reads = 0
        watched.dumps.reading = { if (reads++ < 2) DumpRead.StillWriting else DumpRead.Present(dump.parts) }
        watched.end(dump)
        watched.settle()
        val records = (watched.library.state.value.library as LibraryStatus.Ready).records
        val slots = records.associate { record -> record.installId to record.sets.mapNotNull(record::numberOf).single().value }
        assertTrue(slots.getValue("moved") != 12, "the reorder moved the sets once Deadlock closed: $slots")
        assertEquals(Blame.Damaged(Culprit.Mod("cut", "Cut Short"), Damage.TreeUnreadable), watched.report.blame, "Moved is whole wherever it is now")
    }

    @Test
    fun aReorderDuringTheCheckBlamesNoMod() = runTest {
        val held = Held(this, listOf(TestMod("fine", "Fine", 11), TestMod("cut", "Cut Short", 12, installed = truncated)))
        held.crash()
        held.reorder()
        assertTrue(held.slots().getValue("fine") != 11, "the reorder moved Fine's file during the check: ${held.slots()}")
        held.release()
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), held.watched.report.blame, "Fine's file moved from where the check read it")
    }

    @Test
    fun aFileRewrittenDuringTheCheckBlamesNoMod() = runTest {
        val held = Held(this, listOf(TestMod("fine", "Fine", 11), TestMod("other", "Other", 12)))
        held.crash()
        val record = held.watched.world.records.first()
        held.watched.world.files.putBytes(held.watched.world.root, record.files.single().relativePath(record), truncated)
        held.release()
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), held.watched.report.blame, "Fine's file was cut short after the crash")
    }

    @Test
    fun theLibraryChangesItsFilesWhileACheckReads() = runTest {
        val held = Held(this, listOf(TestMod("a", "A", 11), TestMod("b", "B", 12), TestMod("c", "C", 13)))
        held.crash()
        held.watched.library.setEnabled("c", false)
        held.watched.settle()
        val slots = held.slots()
        held.reorder()
        assertTrue(held.integrity.waiting, "the check is still reading")
        val records = (held.watched.library.state.value.library as LibraryStatus.Ready).records
        assertFalse(records.single { it.installId == "c" }.enabled, "C turned off during the check")
        assertTrue(held.slots() != slots, "the reorder moved files during the check: $slots, then ${held.slots()}")
        held.release()
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), held.watched.report.blame)
    }

    @Test
    fun aCrashThatNamesAModHoldsTheAutomaticPutBackUntilThePlayerAnswers() = withViewModels { viewModels ->
        val watched = Watched(this, listOf(neon, TestMod("other", "Other", 12)))
        val shell = viewModels.keep(ShellViewModel(watched.library, FakeGameLauncher(), crashes = watched.watch))
        backgroundScope.launch { shell.uiState.collect {} }
        watched.start()
        watched.play()
        watched.end(directory)
        assertEquals(Aftermath.WillCheck, watched.report.aftermath(watched.library.state.value))
        steamChecksTheFiles(watched)
        assertEquals(Aftermath.AlreadyOff, watched.report.aftermath(watched.library.state.value), "the dialog now says Steam turned mods off")
        watched.settle(10.seconds)
        assertIs<ModLoading.Off>(watched.library.state.value.loading, "nothing put the broken mod back while the player has not answered")
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        assertEquals(ModLoading.Loads(LoadingOwner.Hideout), watched.library.state.value.loading, "put back once it was turned off")
        val records = (watched.library.state.value.library as LibraryStatus.Ready).records
        assertEquals(listOf("other"), records.filter { it.enabled }.map { it.installId })
        assertNull(shell.uiState.value.rewrite, "the crash dialog already said what Steam did: no chip says it again")
    }

    @Test
    fun aGamePlayedSinceTheCheckLetsAnotherProgramsRewriteShowThoughADumpWasDeleted() = withViewModels { viewModels ->
        val watched = Watched(this, listOf(neon))
        val shell = viewModels.keep(ShellViewModel(watched.library, FakeGameLauncher(), crashes = watched.watch))
        backgroundScope.launch { shell.uiState.collect {} }
        watched.start()
        watched.play()
        watched.end(directory)
        assertEquals(Aftermath.WillCheck, watched.report.aftermath(watched.library.state.value))
        val shown = watched.report.dump
        watched.watch.act(CrashAction.Dismiss)
        watched.settle()
        watched.dumps.delete(shown)
        watched.play()
        watched.end()
        steamChecksTheFiles(watched)
        assertEquals(ModLoading.Loads(LoadingOwner.Hideout), watched.library.state.value.loading)
        assertNotNull(shell.uiState.value.rewrite, "no crash dialog spoke for this rewrite, so its chip says it")
    }

    @Test
    fun aCrashThatNamesNoModNeverHoldsThePutBack() = withViewModels { viewModels ->
        val watched = Watched(this, listOf(neon))
        val shell = viewModels.keep(ShellViewModel(watched.library, FakeGameLauncher(), crashes = watched.watch))
        backgroundScope.launch { shell.uiState.collect {} }
        watched.start()
        watched.play()
        watched.end(CrashFixtures.gameDump("proton/panorama-layout-broken"))
        assertEquals(Blame.Unattributed(Why.NoModHoldsIt, canSearch = true), watched.report.blame)
        steamChecksTheFiles(watched)
        assertEquals(ModLoading.Loads(LoadingOwner.Hideout), watched.library.state.value.loading)
    }

    @Test
    fun aCheckThatCannotReadTheFilesStillAnswers() = runTest {
        val unreadable = object : IntegrityCheck {
            override suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget): IntegrityReport = throw IOException("Input/output error")
        }
        val watched = Watched(this, listOf(TestMod("fine", "Fine", 11), TestMod("cut", "Cut Short", 12), TestMod("later", "Later", 13)), integrity = unreadable)
        watched.start()
        watched.play()
        assertTrue(watched.end(CrashFixtures.gameDump("proton/vpk-tree-truncated")) != null, "the dialog moved past checking: ${watched.watch.dialog.value}")
        assertEquals(Blame.Unattributed(Why.CheckIncomplete, canSearch = true), watched.report.blame)
        watched.watch.act(CrashAction.Dismiss)
        watched.settle()
        assertNull(watched.watch.dialog.value)
    }

    private val pak11 = "game/citadel/addons/pak11_dir.vpk"

    private fun TestScope.withForeignPak11(): Watched {
        val mine = TestMod("mine", "Mine", 12)
        val watched = Watched(this, listOf(mine), world = CrashLibrary(listOf(mine), mapOf("pak11_dir.vpk" to FakeVpk.of(mapOf("materials/x.vtex_c" to byteArrayOf(1))))))
        watched.start()
        watched.play()
        watched.end(directory)
        assertIs<Fix.MoveOut>(watched.report.fixes(watched.library.state.value).single())
        return watched
    }

    @Test
    fun moveItOutLeavesAFileThatReplacedTheOneThatCrashed() = runTest {
        val watched = withForeignPak11()
        val healthy = FakeVpk.of(mapOf("materials/y.vtex_c" to byteArrayOf(2)))
        watched.world.files.putBytes(watched.world.root, pak11, healthy)
        watched.settle(15.seconds)
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        assertContentEquals(healthy, watched.world.files.bytes(watched.world.root, pak11), "the file there now is not the one that crashed")
    }

    @Test
    fun aRefusedMoveItOutStaysOfferedToTryAgain() = runTest {
        val watched = withForeignPak11()
        watched.world.processes.scan = ProcessScan.Seen(game = true)
        watched.settle()
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        val refused = assertIs<CrashDialog.Ready>(watched.watch.dialog.value, "Deadlock started again before it could move")
        assertEquals(LibraryProblem.GameRunning, refused.problem)
        assertTrue(watched.world.files.bytes(watched.world.root, pak11) != null)

        watched.world.processes.scan = ProcessScan.Seen()
        watched.settle()
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        assertNull(watched.watch.dialog.value)
        assertNull(watched.world.files.bytes(watched.world.root, pak11), "moved out once the game closed")
    }

    @Test
    fun aGamePlayedWithoutModsBlamesNoMod() = runTest {
        val hud = TestMod("hud", "HUDlock", 11, mapOf("panorama/layout/hud.vxml_c" to "hud".encodeToByteArray()))
        val watched = Watched(this, listOf(hud))
        watched.start()
        assertNull(watched.library.launch(modded = false) {})
        watched.settle()
        assertEquals(ModLoading.Off(1, vanilla = true), watched.library.state.value.loading)
        watched.play()
        val real = CrashFixtures.gameDump("proton/panorama-layout-broken")
        val unlisted = FixtureDump(real.fileName, real.comment.lines().filterNot { Regex("""\d+\([0-9.]+\):\s+GAME\s+""").containsMatchIn(it) }.joinToString("\n"), real.fault, real.sizeBytes, real.writtenAt)
        watched.end(unlisted)
        assertEquals(Blame.Unattributed(Why.NoModHoldsIt, canSearch = false), watched.report.blame, "the game loaded none of the mods")
    }

    @Test
    fun aChunkTheGameCouldNotReadLeavesSteamAlone() = runTest {
        val watched = Watched(this, listOf(neon))
        watched.start()
        watched.play()
        watched.end(CrashFixtures.gameDump("proton/vpk-chunk-missing"))
        assertNull(watched.report.aftermath(watched.library.state.value), "the game marked nothing corrupt: Steam will not check")
    }

    private fun steamChecksTheFiles(watched: Watched) {
        val gameInfo = watched.world.files.gameInfo(watched.world.root)!!
        watched.world.files.writeGameInfo(watched.world.root, withoutHideoutBlock(gameInfo))
        watched.settle()
    }
}
