package gg.hideouthq.core.crash

import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.SessionHold
import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.VpkPart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.zip.CRC32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class BlameTest {
    private val hud = "panorama/layout/hud.vxml_c"
    private val pak11 = PackedAt.Loading(Slot(11), VpkPart.Directory)

    private fun dumpOf(scenario: String, at: Instant? = null): Dump {
        val fixture = CrashFixtures.gameDump(scenario)
        return Dump.parse(fixture.file(at ?: fixture.writtenAt), fixture.parts)
    }

    private class Seen(val world: CrashLibrary, val state: LibraryState)

    private fun TestScope.installed(vararg mods: TestMod, foreign: Map<String, ByteArray> = emptyMap()): Seen {
        val world = CrashLibrary(mods.toList(), foreign)
        val library = world.open(backgroundScope)
        library.start()
        runCurrent()
        assertIs<LibraryStatus.Ready>(library.state.value.library)
        return Seen(world, library.state.value)
    }

    private suspend fun Seen.blame(scenario: String, provenance: World.Provenance = World.Provenance.FrozenAtStart, at: Instant? = null, budget: Budget = Budget()): Blame =
        blame(dumpOf(scenario, at), World(state, provenance), world.lookups(state, budget))

    @Test
    fun aNamedDirectoryBlamesTheModAtItsSlotOnBothSystems() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11), TestMod("other", "Other", 12))
        for (scenario in listOf("proton/vpk-directory-corrupt", "windows/vpk-directory-corrupt")) {
            val blame = seen.blame(scenario)
            assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), pak11), blame, scenario)
            assertEquals(Fix.TurnOff("neon"), fixFor((blame as Blame.Named).culprit, seen.state), "intact as Hideout wrote it: a reinstall would change nothing")
        }
    }

    @Test
    fun aModDamagedSinceInstallIsReinstalledOnlyWhenThereIsASourceToReinstallFrom() = runTest {
        val damaged = { gameBanana: Boolean -> TestMod("neon", "Neon Skins", 11, fromGameBanana = gameBanana, onDisk = "VPK garbage".encodeToByteArray()) }
        val remote = installed(damaged(true))
        assertEquals(Fix.Reinstall("neon"), fixFor((remote.blame("proton/vpk-directory-corrupt") as Blame.Named).culprit, remote.state))
        val local = installed(damaged(false))
        assertEquals(Fix.TurnOff("neon"), fixFor((local.blame("proton/vpk-directory-corrupt") as Blame.Named).culprit, local.state), "a local file would have to be picked again")
    }

    @Test
    fun aChunkTheGameCouldNotReadNamesItsSetToo() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11))
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), PackedAt.Loading(Slot(11), VpkPart.Chunk(0))), seen.blame("proton/vpk-chunk-missing"))
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), pak11), seen.blame("proton/vpk-payload-short"))
    }

    @Test
    fun aFileHideoutDoesNotOwnIsNamedAndMovedOut() = runTest {
        val seen = installed(TestMod("mine", "Mine", 12), foreign = mapOf("pak11_dir.vpk" to FakeVpk.of(mapOf("materials/x.vtex_c" to byteArrayOf(1)))))
        val blame = assertIs<Blame.Named>(seen.blame("proton/vpk-directory-corrupt"))
        val culprit = assertIs<Culprit.Foreign>(blame.culprit)
        assertEquals(Slot(11) to "pak11_dir.vpk", culprit.slot to culprit.name)
        assertEquals(Slot(11), assertIs<Fix.MoveOut>(fixFor(blame.culprit, seen.state)).leftover.slot)
    }

    @Test
    fun aSlotNothingMountsNamesNoMod() = runTest {
        val seen = installed(TestMod("mine", "Mine", 12))
        assertEquals(Blame.Unattributed(Why.FileGone, canSearch = true), seen.blame("proton/vpk-directory-corrupt"))
    }

    @Test
    fun theGamesOwnPackNamesNoMod() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11))
        val real = CrashFixtures.gameDump("windows/vpk-directory-corrupt")
        val own = real.comment.replace("""citadel\addons\pak11.vpk""", """citadel\pak01.vpk""")
        val dump = Dump.parse(real.file(), MinidumpParts(own, real.fault))
        assertEquals(Blame.Unattributed(Why.GamesOwnFile, canSearch = true), blame(dump, World(seen.state, World.Provenance.FrozenAtStart), seen.world.lookups(seen.state)))
    }

    @Test
    fun aBrokenLayoutBlamesTheModTheGameLoadsItFromByLoadOrder() = runTest {
        val layout = { tag: String -> mapOf(hud to tag.encodeToByteArray(), "models/$tag.vmdl_c" to byteArrayOf(2)) }
        val first = installed(TestMod("a", "HUD A", 10, layout("a")), TestMod("b", "HUD B", 20, layout("b")))
        assertEquals(Blame.Suspect(Culprit.Mod("a", "HUD A"), ResourcePath(hud)), first.blame("proton/load-order-broken-wins"))
        val swapped = installed(TestMod("a", "HUD A", 20, layout("a")), TestMod("b", "HUD B", 10, layout("b")))
        assertEquals(Blame.Suspect(Culprit.Mod("b", "HUD B"), ResourcePath(hud)), swapped.blame("proton/load-order-broken-wins"), "the slot decides, not install order or title")
        val onlyLater = installed(TestMod("a", "Skin A", 10), TestMod("b", "HUD B", 20, layout("b")))
        assertEquals(Blame.Suspect(Culprit.Mod("b", "HUD B"), ResourcePath(hud)), onlyLater.blame("proton/load-order-broken-wins"), "a losing mod's other files still apply")
        val neither = installed(TestMod("a", "Skin A", 10), TestMod("b", "Skin B", 20))
        assertEquals(Blame.Unattributed(Why.NoModHoldsIt, canSearch = true), neither.blame("proton/load-order-broken-wins"))
        val single = installed(TestMod("hud", "HUDlock", 11, layout("hud")))
        assertEquals(Blame.Suspect(Culprit.Mod("hud", "HUDlock"), ResourcePath(hud)), single.blame("proton/panorama-layout-broken"))
        assertEquals(Blame.Suspect(Culprit.Mod("hud", "HUDlock"), ResourcePath(hud)), single.blame("proton/panorama-layout-broken-no-condebug"))
    }

    @Test
    fun anUnreadableEarlierTreeMakesNoClaim() = runTest {
        val layout = { tag: String -> mapOf(hud to tag.encodeToByteArray()) }
        val seen = installed(TestMod("a", "HUD A", 10, layout("a"), onDisk = FakeVpk.of(layout("changed"))), TestMod("b", "HUD B", 20, layout("b")))
        assertEquals(Blame.Unattributed(Why.IndexUnreadable, canSearch = true), seen.blame("proton/load-order-broken-wins"))
    }

    @Test
    fun aLibraryThatIsNotWhatTheGameMountedBlamesNoOne() = runTest {
        val layout = mapOf(hud to byteArrayOf(9))
        val moved = installed(TestMod("a", "HUD A", 10, layout), TestMod("b", "HUD B", 30, layout))
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), moved.blame("proton/load-order-broken-wins"), "the game listed pak10 and pak20")
        val windows = installed(TestMod("hud", "HUDlock", 11, layout))
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), windows.blame("windows/panorama-layout-broken"), "that game also mounted pak01 and pak02")
        val withThem = installed(TestMod("hud", "HUDlock", 11, layout), foreign = mapOf("pak01_dir.vpk" to FakeVpk.of(mapOf("a.txt" to byteArrayOf(1))), "pak02_dir.vpk" to FakeVpk.of(mapOf("b.txt" to byteArrayOf(1)))))
        assertEquals(Blame.Suspect(Culprit.Mod("hud", "HUDlock"), ResourcePath(hud)), withThem.blame("windows/panorama-layout-broken"))
    }

    @Test
    fun aStartupFaultInTheResourceSystemChecksTheMountedSets() = runTest {
        val heroes = mapOf("scripts/heroes.vdata_c" to ByteArray(64) { it.toByte() })
        val broken = installed(TestMod("neon", "Neon Skins", 11, heroes, installed = flippedPayload(heroes)))
        val blame = assertIs<Blame.Damaged>(broken.blame("proton/vpk-chunk-corrupt-access-violation"))
        assertEquals(Blame.Damaged(Culprit.Mod("neon", "Neon Skins"), Damage.PayloadMismatch(ResourcePath("scripts/heroes.vdata_c"))), blame)
        assertEquals(Fix.TurnOff("neon"), fixFor(blame.culprit, broken.state), "it is as Hideout installed it: broken at the source")
        val intact = installed(TestMod("neon", "Neon Skins", 11, heroes))
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), intact.blame("proton/vpk-chunk-corrupt-access-violation"))
        assertEquals(Blame.Unattributed(Why.CheckIncomplete, canSearch = true), broken.blame("proton/vpk-chunk-corrupt-access-violation", budget = Budget(bytes = 10)))
    }

    @Test
    fun aFileKeptWhollyInTheTreeNeedsNoChunk() = runTest {
        val heroes = ByteArray(64) { it.toByte() }
        val seen = installed(TestMod("neon", "Neon Skins", 11, installed = preloadedInto(unusedChunk = 3, heroes)))
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), seen.blame("proton/vpk-chunk-corrupt-access-violation"))
    }

    /** One file, all of it preloaded in the tree, its entry naming chunk [unusedChunk] it reads no byte from. */
    private fun preloadedInto(unusedChunk: Int, contents: ByteArray): ByteArray {
        val tree = buildList {
            listOf("vdata_c", "scripts", "heroes").forEach { addAll(it.encodeToByteArray().toList()); add(0) }
            fun u16(value: Int) = repeat(2) { add((value shr (8 * it)).toByte()) }
            fun u32(value: Long) = repeat(4) { add((value shr (8 * it)).toByte()) }
            u32(CRC32().apply { update(contents) }.value); u16(contents.size); u16(unusedChunk); u32(0); u32(0); u16(0xFFFF)
            addAll(contents.toList())
            repeat(3) { add(0) }
        }
        val header = listOf(0x55AA1234L, 2L, tree.size.toLong(), 0L, 0L, 0L, 0L).flatMap { value -> List(4) { (value shr (8 * it)).toByte() } }
        return (header + tree).toByteArray()
    }

    @Test
    fun aTreeTheGameCouldNotReadIsFoundAmongTheOthers() = runTest {
        val truncated = FakeVpk.of(mapOf("scripts/heroes.vdata_c" to ByteArray(64))).let { it.copyOf(40) }
        val seen = installed(TestMod("fine", "Fine", 11), TestMod("cut", "Cut Short", 12, installed = truncated), TestMod("later", "Later", 13))
        assertEquals(Blame.Damaged(Culprit.Mod("cut", "Cut Short"), Damage.TreeUnreadable), seen.blame("proton/vpk-tree-truncated"))
        assertEquals(3, seen.world.files.checkedSets, "the tree check opened the three sets once each")
    }

    @Test
    fun anEngineCrashWithAWorkingModOnBlamesNoMod() = runTest {
        val lash = installed(TestMod("lash", "Lash Skin", 11, mapOf("models/heroes_wip/lash/lash.vmdl_c" to byteArrayOf(1))))
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), lash.blame("proton/mod-mounted-engine-crash"))
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), lash.blame("proton/console-crash-error"))
        assertEquals(Blame.Unattributed(Why.NothingNamed, canSearch = true), lash.blame("proton/sigsegv"))
        val vanilla = installed(TestMod("lash", "Lash Skin", null))
        assertEquals(Blame.Unattributed(Why.NoModsOn, canSearch = false), vanilla.blame("proton/console-crash"))
    }

    @Test
    fun aDumpWithoutItsCommentBlamesNoMod() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11))
        val real = CrashFixtures.gameDump("proton/vpk-directory-corrupt")
        assertEquals(Blame.Unattributed(Why.UnreadableDump, canSearch = true), blame(Dump.parse(real.file(), null), World(seen.state, World.Provenance.FrozenAtStart), seen.world.lookups(seen.state)))
    }

    @Test
    fun aLibraryReadAfterTheCrashIsTrustedOnlyForFilesOlderThanIt() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11))
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), pak11), seen.blame("proton/vpk-directory-corrupt", World.Provenance.ReadNow))
        assertEquals(Blame.Unattributed(Why.ChangedSince, canSearch = true), seen.blame("proton/vpk-directory-corrupt", World.Provenance.ReadNow, at = Instant.fromEpochMilliseconds(0)), "pak11 was written after this crash")
        assertEquals(Blame.Named(Culprit.Mod("neon", "Neon Skins"), pak11), seen.blame("proton/vpk-directory-corrupt", World.Provenance.FrozenAtStart, at = Instant.fromEpochMilliseconds(0)))
    }

    @Test
    fun aCustomGameIsNeverBlamedOnMods() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", 11))
        val hosting = seen.state.copy(sessionHold = SessionHold(seen.world.root))
        assertEquals(Blame.Unattributed(Why.CustomGame, canSearch = true), blame(dumpOf("proton/vpk-directory-corrupt"), World(hosting, World.Provenance.FrozenAtStart), seen.world.lookups(hosting)))
    }

    @Test
    fun noButtonIsOfferedForAModAlreadyOff() = runTest {
        val seen = installed(TestMod("neon", "Neon Skins", null))
        assertNull(fixFor(Culprit.Mod("neon", "Neon Skins"), seen.state))
        assertNull(fixFor(Culprit.Mod("gone", "Uninstalled"), seen.state))
    }
}
