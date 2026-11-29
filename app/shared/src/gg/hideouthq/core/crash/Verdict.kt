package gg.hideouthq.core.crash

import gg.hideouthq.core.data.FileStamp
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.GameStatus
import gg.hideouthq.core.library.InstalledSet
import gg.hideouthq.core.library.Leftover
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.LibraryStatus
import gg.hideouthq.core.library.ManifestRecord
import gg.hideouthq.core.library.ModLoading
import gg.hideouthq.core.library.Mount
import gg.hideouthq.core.library.Mounted
import gg.hideouthq.core.library.ReinstallFrom
import gg.hideouthq.core.library.ResourceIndex
import gg.hideouthq.core.library.Slot
import gg.hideouthq.core.library.VpkPart
import gg.hideouthq.core.library.mountedNow
import gg.hideouthq.core.library.reinstallFrom
import gg.hideouthq.core.library.relativePath

/** What a crash says about the mods, in four levels from proof to nothing. */
sealed interface Blame {
    /** 1. The game named a file it could not read, and [culprit] is what mounts at that slot. Proof. */
    data class Named(val culprit: Culprit, val file: PackedAt.Loading) : Blame

    /** 2. The game failed loading [resource], and [culprit] is the lowest slot holding it, the copy the game loads. A suspect. */
    data class Suspect(val culprit: Culprit, val resource: ResourcePath) : Blame

    /** 3. A crash the game gave no path for, and a check of the mounted sets just now found [culprit] damaged. */
    data class Damaged(val culprit: Culprit.Mod, val damage: Damage, val alsoDamaged: List<Culprit.Mod> = emptyList()) : Blame

    /** 4. Nothing supports blaming a mod. [canSearch]: some of Hideout's mods were on, so the guided search can run. */
    data class Unattributed(val why: Why, val canSearch: Boolean) : Blame
}

enum class Why { NothingNamed, GamesOwnFile, NoModHoldsIt, IndexUnreadable, FileGone, ChangedSince, NoModsOn, CustomGame, CheckIncomplete, UnreadableDump }

sealed interface Culprit {
    data class Mod(val installId: String, val title: String) : Culprit

    /** A set Hideout does not own, at [slot] of the game at [root], its directory [name] as [stamp] listed it while the game ran. */
    data class Foreign(val slot: Slot, val name: String, val root: GameRoot?, val stamp: FileStamp?) : Culprit
}

sealed interface Fix {
    sealed interface ModFix : Fix {
        val installId: String
    }

    /** The files differ from what Hideout wrote, and it has their original to put back. */
    data class Reinstall(override val installId: String) : ModFix

    /** Anything else: reinstalling a mod whose files are as Hideout wrote them changes nothing. */
    data class TurnOff(override val installId: String) : ModFix

    data class MoveOut(val leftover: Leftover) : Fix
}

/**
 * The one button for [culprit], from the library as it is now: Turn off becomes Reinstall once a check finds the files
 * changed, and the button is gone once the mod is off or uninstalled. A foreign set is moved out only while the file at
 * its slot is still the one the game ran with.
 */
fun fixFor(culprit: Culprit, library: LibraryState): Fix? {
    val ready = library.library as? LibraryStatus.Ready ?: return null
    return when (culprit) {
        is Culprit.Mod -> ready.records.firstOrNull { it.installId == culprit.installId }?.takeIf { it.enabled }?.let { record ->
            val restorable = ready.damaged[record.installId] != null && (record.reinstallFrom == ReinstallFrom.Source || record.installId in ready.stored)
            if (restorable) Fix.Reinstall(record.installId) else Fix.TurnOff(record.installId)
        }
        is Culprit.Foreign -> {
            val same = culprit.stamp != null && culprit.root == (library.game as? GameStatus.Ready)?.root &&
                ready.loading?.any { it.mounted == culprit.slot && it.entry.name == culprit.name && it.entry.stamp == culprit.stamp } == true
            ready.leftovers.firstOrNull { it.slot == culprit.slot && it.name == culprit.name }?.takeIf { same }?.let(Fix::MoveOut)
        }
    }
}

/** The library the game ran with: frozen when it was first seen running, or read after the crash when Hideout did not see it run. */
class World internal constructor(val library: LibraryState, val provenance: Provenance) {
    enum class Provenance { FrozenAtStart, ReadNow }

    val root: GameRoot? get() = (library.game as? GameStatus.Ready)?.root

    /**
     * What the game loaded from the loading folders: nothing when it started while `gameinfo.gi` did not load them, as
     * when played without mods. Read after the crash, how `gameinfo.gi` stands now says nothing of how it stood then.
     */
    val mounts: List<Mount> = if (provenance == Provenance.FrozenAtStart && library.loading is ModLoading.Off) emptyList() else library.mountedNow().orEmpty()

    /** A hosted or joined custom game stages the game's files its own way. */
    val customGame: Boolean get() = library.sessionHold != null

    internal val records: List<ManifestRecord> get() = (library.library as? LibraryStatus.Ready)?.records.orEmpty().filter { it.gameRoot == root }

    internal val hasMods: Boolean get() = mounts.any { it.by is Mounted.Managed }
}

/** One mod's set as the game mounted it. */
internal class MountedSet(val record: ManifestRecord, val set: InstalledSet)

/** [check] reads the sets where the library places them as it checks; null when one no longer holds the bytes it held as the game ran, or moved or changed during the read. */
internal class Lookups(val index: suspend (Mounted) -> ResourceIndex, val check: suspend (List<MountedSet>, Depth) -> IntegrityReport?)

/**
 * [sets] where [records] place them now, which a reorder or a mod turned off since may have moved; null once any of
 * them holds other bytes than it did, or is gone. A set without a directory has nothing to check.
 */
internal fun placedNow(sets: List<MountedSet>, records: List<ManifestRecord>): List<CheckedSet>? = sets.mapNotNull { mounted ->
    val record = records.firstOrNull { it.installId == mounted.record.installId && it.gameRoot == mounted.record.gameRoot } ?: return null
    val set = record.sets.firstOrNull { it.key == mounted.set.key && it.files == mounted.set.files } ?: return null
    val files = record.filesOf(set).associate { it.part to it.relativePath(record) }
    CheckedSet(record.installId, files[VpkPart.Directory] ?: return@mapNotNull null, files.mapNotNull { (part, path) -> (part as? VpkPart.Chunk)?.let { it.index to path } }.toMap())
}

internal suspend fun blame(dump: Dump, world: World, how: Lookups): Blame {
    fun none(why: Why) = Blame.Unattributed(why, world.hasMods)
    if (world.customGame) return none(Why.CustomGame)
    dump.mountedAtCrash?.let { seen -> if (seen != world.mounts.mapTo(HashSet()) { it.number }) return none(Why.ChangedSince) }
    val ending = dump.ending
    return when {
        ending is Ending.Fatal && ending.about is FatalAbout.Packed -> when (val at = ending.about.at) {
            is PackedAt.Loading -> named(at, dump, world) ?: none(Why.FileGone)
            is PackedAt.Elsewhere -> none(Why.GamesOwnFile)
        }
        ending is Ending.Fatal && ending.about is FatalAbout.Layout -> winner(ending.about.resource, world, how)
        ending is Ending.Fatal && ending.about == FatalAbout.ReadFailed -> checked(world, how, listOf(Depth.Tree))
        dump.startupFault -> checked(world, how, listOf(Depth.Tree, Depth.Payload))
        ending == Ending.Unreadable -> none(Why.UnreadableDump)
        !world.hasMods -> none(Why.NoModsOn)
        else -> none(Why.NothingNamed)
    }
}

private fun named(at: PackedAt.Loading, dump: Dump, world: World): Blame? {
    val mount = world.mounts.firstOrNull { it.number == at.slot } ?: return null
    if (world.provenance == World.Provenance.ReadNow && changedSince(at.slot, dump, world)) return Blame.Unattributed(Why.ChangedSince, world.hasMods)
    return Blame.Named(culprit(mount, world) ?: return null, at)
}

/** Read after the crash, the slot may hold another mod now: a file there written after the crash is not the one that crashed. */
private fun changedSince(slot: Slot, dump: Dump, world: World): Boolean {
    val loading = (world.library.library as? LibraryStatus.Ready)?.loading.orEmpty()
    val stamp = loading.firstOrNull { it.mounted == slot }?.entry?.stamp ?: return true
    return stamp.modifiedAt > dump.session.crashedAt.toEpochMilliseconds()
}

private suspend fun winner(resource: ResourcePath, world: World, how: Lookups): Blame {
    for (mount in world.mounts.sortedBy { it.number }) {
        when (val index = how.index(mount.by)) {
            is ResourceIndex.Ready -> if (resource.value in index.files) return culprit(mount, world)?.let { Blame.Suspect(it, resource) } ?: Blame.Unattributed(Why.FileGone, world.hasMods)
            ResourceIndex.Unavailable -> return Blame.Unattributed(Why.IndexUnreadable, world.hasMods)
        }
    }
    return Blame.Unattributed(Why.NoModHoldsIt, world.hasMods)
}

private suspend fun checked(world: World, how: Lookups, depths: List<Depth>): Blame {
    val sets = world.mounts.mapNotNull { mount ->
        val by = mount.by as? Mounted.Managed ?: return@mapNotNull null
        world.records.firstOrNull { it.installId == by.installId }?.let { MountedSet(it, it.set(by.set)) }
    }
    if (sets.isEmpty()) return Blame.Unattributed(Why.NoModsOn, false)
    var incomplete = false
    for (depth in depths) {
        val report = how.check(sets, depth) ?: return Blame.Unattributed(Why.ChangedSince, true)
        if (report is IntegrityReport.Partial) incomplete = true
        val damaged = sets.map { it.record.installId }.distinct().filter { it in report.damaged }.mapNotNull { id -> world.records.firstOrNull { it.installId == id } }
        if (damaged.isNotEmpty()) {
            val mods = damaged.map { Culprit.Mod(it.installId, it.title) }
            return Blame.Damaged(mods.first(), report.damaged.getValue(mods.first().installId), mods.drop(1))
        }
        if (incomplete) break
    }
    return Blame.Unattributed(if (incomplete) Why.CheckIncomplete else Why.NothingNamed, true)
}

private fun culprit(mount: Mount, world: World): Culprit? = when (val by = mount.by) {
    is Mounted.Managed -> world.records.firstOrNull { it.installId == by.installId }?.let { Culprit.Mod(it.installId, it.title) }
    is Mounted.Foreign -> Culprit.Foreign(mount.number, by.name, world.root, by.stamp)
}

/** An access violation in the resource system before the first frame: what a set whose bytes fail their CRC-32 does. */
private val Dump.startupFault: Boolean
    get() = (ending as? Ending.Fault)?.record?.let { it.accessViolation && it.module == "resourcesystem.dll" } == true && session.beforeFirstFrame

/** Blaming this dump checks the mounted sets, which takes a moment. */
internal val Dump.needsCheck: Boolean get() = (ending as? Ending.Fatal)?.about == FatalAbout.ReadFailed || startupFault
