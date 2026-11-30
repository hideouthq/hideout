package gg.hideouthq.core.crash

import gg.hideouthq.core.data.Preferences
import gg.hideouthq.core.data.ProcessScan
import gg.hideouthq.core.data.fake.FakeGameLocator
import gg.hideouthq.core.data.fake.FakeProcesses
import gg.hideouthq.core.data.fake.FakeVpk
import gg.hideouthq.core.data.fake.InMemoryGameFiles
import gg.hideouthq.core.data.fake.InMemoryLibraryStore
import gg.hideouthq.core.data.fake.MemoryStorage
import gg.hideouthq.core.data.fake.ports
import gg.hideouthq.core.library.GameConfigReceipt
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.HideoutGameInfo
import gg.hideouthq.core.library.HideoutLines
import gg.hideouthq.core.library.InstalledSet
import gg.hideouthq.core.library.InstalledSource
import gg.hideouthq.core.library.LibraryManifest
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.ManifestRecord
import gg.hideouthq.core.library.ModLibrary
import gg.hideouthq.core.library.ResourceIndexCache
import gg.hideouthq.core.library.SetFile
import gg.hideouthq.core.library.SetOrigin
import gg.hideouthq.core.library.Sha256
import gg.hideouthq.core.library.SubmissionIdentity
import gg.hideouthq.core.library.SubmissionKind
import gg.hideouthq.core.library.VpkPart
import gg.hideouthq.core.library.WatchTiming
import gg.hideouthq.core.library.placedAt
import gg.hideouthq.core.library.relativePath
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A mod as a test installs it: real VPK bytes holding [files], placed at [slot] or off. [onDisk] stands for bytes that
 * differ from what Hideout wrote, a file damaged after install; [fromGameBanana] says where a reinstall could come from.
 */
internal class TestMod(
    val id: String,
    val title: String,
    val slot: Int?,
    val files: Map<String, ByteArray> = mapOf("materials/$id.vtex_c" to id.encodeToByteArray()),
    val fromGameBanana: Boolean = true,
    val installed: ByteArray = FakeVpk.of(files),
    val onDisk: ByteArray = installed,
) {
    fun record(root: GameRoot, number: Long): ManifestRecord {
        val source = if (fromGameBanana) InstalledSource.Remote(SubmissionIdentity(SubmissionKind.Mod, number, number * 10, null)) else InstalledSource.Local(id, "$id.zip")
        val image = Sha256.image(installed)
        return ManifestRecord(id, root, title, placedAt(slot), listOf(InstalledSet(source, null, null, SetOrigin.Imported(image), null, "pak01_dir.vpk", listOf(SetFile(VpkPart.Directory, image)))))
    }
}

/**
 * A found game with [mods] installed through Hideout's real library, over in-memory files, and [foreign] files in `addons`.
 * Hideout wrote its `gameinfo.gi`, so a rewrite by another program is told apart.
 */
internal class CrashLibrary(val mods: List<TestMod>, foreign: Map<String, ByteArray> = emptyMap(), scan: ProcessScan = ProcessScan.Seen()) {
    val root = GameRoot("/games/Deadlock")
    val records = mods.mapIndexed { index, mod -> mod.record(root, index + 1L) }
    val processes = FakeProcesses(scan)
    val files = InMemoryGameFiles().apply {
        putBytes(root, InMemoryGameFiles.GameInfo, HideoutGameInfo)
        records.zip(mods).forEach { (record, mod) -> record.files.forEach { putBytes(root, it.relativePath(record), mod.onDisk) } }
        foreign.forEach { (name, bytes) -> putBytes(root, "game/citadel/addons/$name", bytes) }
    }
    val store = InMemoryLibraryStore(LibraryManifest(records = records, gameConfigs = listOf(GameConfigReceipt(root, Sha256.image(HideoutGameInfo), HideoutLines(mods = true, customGames = false)))))
    val indexes = ResourceIndexCache(MemoryStorage(), files.resourceIndexes)

    fun open(scope: CoroutineScope): ModLibrary = ModLibrary(
        FakeGameLocator(listOf(root.path), mapOf(root.path to null)), Preferences(MemoryStorage()), store, files, files.ports(processes = processes), scope,
        watch = WatchTiming(debounce = 100.milliseconds, period = 10.seconds, processPoll = 2.seconds), resourceIndexes = indexes,
    )

    fun lookups(state: LibraryState, budget: Budget = Budget()): Lookups {
        val records = World(state, World.Provenance.ReadNow).records
        return Lookups({ indexes.of(it, records, root) }, { sets, depth -> placedNow(sets, records)?.let { files.integrity.verify(root, it, depth, budget) } })
    }
}

/** A VPK whose embedded payload has one byte flipped after its tree recorded the CRC-32: it installs, and crashes the game. */
internal fun flippedPayload(files: Map<String, ByteArray>): ByteArray = FakeVpk.of(files).also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x5A).toByte() }
