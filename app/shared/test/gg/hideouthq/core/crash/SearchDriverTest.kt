package gg.hideouthq.core.crash

import gg.hideouthq.core.data.CacheStorage
import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.relativePath
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The search, driven through Hideout's real library: each launch either crashes the way the first did, by writing the
 * same real dump, or plays long enough and quits.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchDriverTest {
    private val engine = CrashFixtures.gameDump("proton/mod-mounted-engine-crash")
    private val mods = listOf(TestMod("a", "Skin A", 10), TestMod("b", "Skin B", 11), TestMod("c", "Skin C", 12), TestMod("d", "Skin D", 13))

    private fun TestScope.crashedOnce(watched: Watched = Watched(this, mods)): Watched {
        watched.start()
        watched.play()
        watched.end(engine)
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), watched.report.blame)
        return watched
    }

    private val Watched.profiles get() = library.state.value.shownProfiles!!

    private val Watched.on get() = (library.state.value.library as LibraryStatus.Ready).records.filter { it.enabled }.map { it.installId }.toSet()

    /** One launch of the search: Start, then the game crashes when every one of [culprits] is on, or runs and quits. */
    private fun Watched.launch(culprits: Set<String>) {
        val round = assertIs<CrashDialog.Round>(watch.dialog.value)
        assertEquals(RoundStep.ReadyToStart, round.step)
        assertEquals(round.modsOn, on.size, "the files are set up before Start is offered")
        play()
        assertEquals(RoundStep.GameRunning, (watch.dialog.value as CrashDialog.Round).step)
        if (on.containsAll(culprits)) end(engine) else {
            settle(75.seconds)
            end()
        }
        settle()
    }

    @Test
    fun oneModIsFoundAndTheProfileComesBackUntouched() = runTest {
        val watched = crashedOnce()
        val original = watched.profiles.active
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        assertTrue(watched.profiles.active != original, "the search runs in its own profile")
        assertEquals(setOf("a", "b", "c", "d"), watched.profiles.profiles.single { it.id == original }.enabled)
        assertEquals(0, (watched.watch.dialog.value as CrashDialog.Round).modsOn, "the first launch has every mod off")
        var launches = 0
        while (watched.watch.dialog.value is CrashDialog.Round) {
            watched.launch(setOf("c"))
            launches++
            assertEquals(setOf("a", "b", "c", "d"), watched.profiles.profiles.single { it.id == original }.enabled, "the player's profile is never edited")
        }
        assertEquals(CrashDialog.Found(listOf(Culprit.Mod("c", "Skin C"))), watched.watch.dialog.value)
        println("one culprit among 4 mods: $launches launches")
        assertNull(watched.library.state.value.undo, "no Undo offers the scratch profile back")
        assertEquals(original, watched.profiles.active)
        assertEquals(1, watched.profiles.profiles.size, "the scratch profile is gone")
        assertEquals(setOf("a", "b", "c", "d"), watched.on)
        watched.watch.act(CrashAction.Fix)
        watched.settle()
        assertNull(watched.watch.dialog.value)
        assertEquals(setOf("a", "b", "d"), watched.on)
    }

    /** The crash dialog passes over a dump the game left as it quit; a launch of the search counts it like any other. */
    @Test
    fun aLaunchThatStopsOnItsWayOutJustAsTheSearchedCrashDidCrashed() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        val quitting = engine.askedToQuit()
        assertTrue(Dump.parse(quitting.file(), quitting.parts).closedByPlayer)
        watched.play()
        watched.settle(75.seconds)
        watched.end(quitting)
        watched.settle()
        assertEquals(CrashDialog.NotAMod(), watched.watch.dialog.value, "it crashed with every mod off")
    }

    @Test
    fun aLaunchThatStopsOnItsWayOutWithAnotherSignatureIsTriedAgain() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        val closing = CrashFixtures.gameDump("proton/close-crash-on-quit")
        assertTrue(Dump.parse(closing.file(), closing.parts).closedByPlayer)
        watched.play()
        watched.settle(75.seconds)
        watched.end(closing)
        watched.settle()
        val again = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(1, again.number)
        assertEquals(RoundStep.ReadyToStart, again.step)
        assertTrue(watched.log.any { it.startsWith("A search launch crashed differently (fault:c0000005:client.dll)") })
    }

    @Test
    fun aSearchStoppedByLaunchesThatKeepStoppingOnTheirWayOutShowsTheLastOnesDump() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.launch(setOf("c"))
        repeat(3) {
            watched.play()
            watched.settle(75.seconds)
            watched.end(CrashFixtures.gameDump("proton/close-crash-on-quit"))
            watched.settle()
        }
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), watched.report.blame, "the search stopped and says why")
        assertEquals("fault:c0000005:client.dll", watched.report.signature)
        assertEquals(setOf("a", "b", "c", "d"), watched.on, "the player's mods are back")
    }

    /** The put-back's check can look before the watch sees the game closed; the second launch has a and b on. */
    private fun TestScope.secondLaunchPlayed(): Watched {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.launch(setOf("c"))
        assertEquals(setOf("a", "b"), watched.on)
        watched.play()
        watched.settle(82.seconds)
        return watched
    }

    @Test
    fun aLaunchLookedAtByThePutBackAndThenTheWatchIsAnsweredOnce() = runTest {
        val watched = secondLaunchPlayed()
        watched.dumps.write(engine.askedToQuit(), watched.clock.now())
        watched.watch.awaitReapplyAllowed()
        watched.end()
        watched.settle()
        val next = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(3, next.number, "its dump is the crash searched for, and it answered one launch")
        assertEquals(RoundStep.ReadyToStart, next.step)
        assertEquals(setOf("a"), watched.on, "the search goes on among the mods of the launch that crashed")
    }

    @Test
    fun aDumpWrittenBetweenThePutBacksLookAndTheWatchsAnswersNothingMore() = runTest {
        val watched = secondLaunchPlayed()
        watched.watch.awaitReapplyAllowed()
        assertEquals(3, assertIs<CrashDialog.Round>(watched.watch.dialog.value).number, "it played long enough without a dump")
        watched.end(engine.askedToQuit())
        watched.settle()
        val next = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(3, next.number, "the launch was answered already, and the next one never ran")
        assertEquals(RoundStep.ReadyToStart, next.step)
        assertEquals(setOf("c", "d"), watched.on, "a and b ran fine, so the search goes on among the others")
    }

    @Test
    fun aLaunchThePutBackCouldNotListIsAnsweredByTheWatchsListing() = runTest {
        val watched = secondLaunchPlayed()
        watched.dumps.write(engine.askedToQuit(), watched.clock.now())
        watched.dumps.listing = DumpListing.Unreadable("Permission denied")
        watched.watch.awaitReapplyAllowed()
        val asked = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(2, asked.number)
        assertEquals(RoundStep.AskDidItCrash, asked.step, "with no listing to say it did not crash, the player is asked")
        watched.dumps.listing = null
        watched.end()
        watched.settle()
        val next = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(3, next.number, "its dump answered the question once")
        assertEquals(setOf("a"), watched.on)
    }

    @Test
    fun twoModsThatCrashOnlyTogetherAreFoundTogether() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        while (watched.watch.dialog.value is CrashDialog.Round) watched.launch(setOf("a", "d"))
        assertEquals(CrashDialog.Found(listOf(Culprit.Mod("a", "Skin A"), Culprit.Mod("d", "Skin D"))), watched.watch.dialog.value)
    }

    @Test
    fun aCrashWithEveryModOffIsNotAMod() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.launch(emptySet())
        assertEquals(CrashDialog.NotAMod(), watched.watch.dialog.value)
        assertEquals(1, watched.profiles.profiles.size)
        assertEquals(setOf("a", "b", "c", "d"), watched.on)
    }

    @Test
    fun aCrashWithEveryModOffNamesTheFilesHideoutDidNotInstall() = runTest {
        val foreign = mapOf("pak05_dir.vpk" to FakeVpk.of(mapOf("materials/z.vtex_c" to byteArrayOf(3))))
        val watched = crashedOnce(Watched(this, mods, world = CrashLibrary(mods, foreign)))
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.launch(emptySet())
        assertEquals(CrashDialog.NotAMod(foreign = listOf("pak05_dir.vpk")), watched.watch.dialog.value, "it stayed on for every launch")
    }

    @Test
    fun aShortLaunchWithoutADumpIsAsked() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.play()
        watched.end()
        val asked = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.AskDidItCrash, asked.step)
        watched.watch.act(CrashAction.DidItCrash(false))
        watched.settle()
        assertEquals(2, (watched.watch.dialog.value as CrashDialog.Round).number, "answered, it moves on")
    }

    @Test
    fun aCheckBeforeModsGoBackLeavesAnUnansweredLaunchAlone() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.play()
        watched.end()
        assertEquals(RoundStep.AskDidItCrash, assertIs<CrashDialog.Round>(watched.watch.dialog.value).step)
        watched.watch.awaitReapplyAllowed()
        watched.settle()
        val still = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.AskDidItCrash, still.step, "nothing answered the question")
        assertEquals(1, still.number)
    }

    @Test
    fun aLaunchWhoseDumpsCannotBeListedIsAsked() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.play()
        watched.settle(75.seconds)
        watched.dumps.listing = DumpListing.Unreadable("Permission denied")
        watched.end()
        val asked = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.AskDidItCrash, asked.step, "with no listing to say it did not crash, the player is asked")
        assertEquals(1, asked.number)
    }

    @Test
    fun aLaunchItCannotSetUpSaysWhyAndTriesAgain() = runTest {
        val watched = crashedOnce()
        val record = watched.world.records.first()
        val file = record.files.single().relativePath(record)
        val bytes = watched.world.files.bytes(watched.world.root, file)!!
        watched.world.files.remove(watched.world.root, file)
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        val stuck = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.Preparing, stuck.step)
        assertNotNull(stuck.problem, "a launch whose mods could not be set up says why instead of waiting forever")

        watched.world.files.putBytes(watched.world.root, file, bytes)
        watched.watch.act(CrashAction.TryAgain)
        watched.settle()
        val ready = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.ReadyToStart, ready.step)
        assertNull(ready.problem)
        assertEquals(0, watched.on.size)
    }

    @Test
    fun aModTurnedOnAfterTheCrashStaysOffForTheSearch() = runTest {
        val watched = Watched(this, mods + TestMod("e", "Skin E", null))
        watched.start()
        watched.play()
        watched.library.setEnabled("e", true)
        watched.settle()
        watched.end(engine)
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        assertEquals(RoundStep.ReadyToStart, assertIs<CrashDialog.Round>(watched.watch.dialog.value).step)
        assertEquals(emptySet(), watched.on, "the first launch has every mod off, the one turned on since the crash too")
    }

    @Test
    fun aLaunchWhoseModsCouldNotBeSavedSaysSoAndTriesAgain() = runTest {
        val watched = crashedOnce()
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.play()
        watched.world.store.refuse = { "the disk is full" }
        watched.settle(75.seconds)
        watched.end()
        watched.settle()
        val stuck = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(2, stuck.number)
        assertEquals(RoundStep.Preparing, stuck.step, "Start is not offered with the last launch's mods")
        assertNotNull(stuck.problem)

        watched.world.store.refuse = { null }
        watched.watch.act(CrashAction.TryAgain)
        watched.settle()
        val ready = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(RoundStep.ReadyToStart, ready.step)
        assertEquals(ready.modsOn, watched.on.size)
    }

    @Test
    fun aGameStartedBeforeItsModsAreSetUpIsNoLaunchOfTheSearch() = runTest {
        val watched = crashedOnce()
        val record = watched.world.records.first()
        val file = record.files.single().relativePath(record)
        val bytes = watched.world.files.bytes(watched.world.root, file)!!
        watched.world.files.remove(watched.world.root, file)
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        assertEquals(RoundStep.Preparing, assertIs<CrashDialog.Round>(watched.watch.dialog.value).step)
        watched.play()
        assertEquals(RoundStep.Preparing, assertIs<CrashDialog.Round>(watched.watch.dialog.value).step, "the game runs with mods this launch turns off")
        watched.settle(75.seconds)
        watched.end()
        watched.settle()
        assertEquals(1, assertIs<CrashDialog.Round>(watched.watch.dialog.value).number, "it answered nothing")

        watched.world.files.putBytes(watched.world.root, file, bytes)
        watched.watch.act(CrashAction.TryAgain)
        watched.settle()
        val ready = assertIs<CrashDialog.Round>(watched.watch.dialog.value)
        assertEquals(1, ready.number)
        assertEquals(RoundStep.ReadyToStart, ready.step)
    }

    @Test
    fun theAnswerWaitsUntilTheProfileIsBack() = runTest {
        val watched = crashedOnce()
        val original = watched.profiles.active
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.world.store.refuse = { "the disk is full" }
        watched.launch(emptySet())
        assertIs<CrashDialog.ProfileNotBack>(watched.watch.dialog.value)
        assertTrue(watched.profiles.active != original)

        watched.world.store.refuse = { null }
        watched.watch.act(CrashAction.TryAgain)
        watched.settle()
        assertEquals(CrashDialog.NotAMod(), watched.watch.dialog.value)
        assertEquals(original, watched.profiles.active)
        assertEquals(1, watched.profiles.profiles.size)
    }

    @Test
    fun aRestartPutsBackAProfileTheSearchCouldNot() = runTest {
        val storage = CountingStorage()
        val first = crashedOnce(Watched(this, mods, storage))
        val original = first.profiles.active
        first.watch.act(CrashAction.FindTheMod)
        first.settle()
        first.world.store.refuse = { "the disk is full" }
        first.launch(emptySet())
        assertIs<CrashDialog.ProfileNotBack>(first.watch.dialog.value)

        first.world.store.refuse = { null }
        val again = Watched(this, mods, storage, first.dumps, first.world)
        again.start()
        assertEquals(CrashDialog.NotAMod(), again.watch.dialog.value)
        assertEquals(original, again.profiles.active)
        assertEquals(1, again.profiles.profiles.size)
    }

    @Test
    fun aSearchThatCannotBeWrittenDownNeverLeavesTheProfile() = runTest {
        val disk = object : CacheStorage {
            val inner = MemoryStorage()
            var full = false
            override suspend fun read(name: String): String? = inner.read(name)
            override suspend fun write(name: String, text: String) = if (full) throw IOException("the disk is full") else inner.write(name, text)
        }
        val watched = crashedOnce(Watched(this, mods, CountingStorage(disk)))
        val original = watched.profiles.active
        disk.full = true
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        assertEquals(original, watched.profiles.active, "a restart would not know to put it back")
        assertEquals(1, watched.profiles.profiles.size)
        assertIs<CrashDialog.Ready>(watched.watch.dialog.value)
    }

    @Test
    fun stoppingPutsTheProfileBackAndSoDoesARestart() = runTest {
        val watched = crashedOnce()
        val original = watched.profiles.active
        watched.watch.act(CrashAction.FindTheMod)
        watched.settle()
        watched.watch.act(CrashAction.StopSearching)
        watched.settle()
        assertNull(watched.watch.dialog.value)
        assertEquals(original, watched.profiles.active)
        assertEquals(1, watched.profiles.profiles.size)

        val storage = CountingStorage()
        val first = crashedOnce(Watched(this, mods, storage))
        first.watch.act(CrashAction.FindTheMod)
        first.settle()
        first.launch(setOf("b"))
        val again = Watched(this, mods, storage, first.dumps, first.world)
        again.start()
        assertIs<CrashDialog.Round>(again.watch.dialog.value, "a restart picks the search up where it was")
    }
}
