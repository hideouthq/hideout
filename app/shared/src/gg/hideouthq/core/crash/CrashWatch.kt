package gg.hideouthq.core.crash

import gg.hideouthq.core.data.CacheStorage
import gg.hideouthq.core.library.GameActivity
import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.GameStatus
import gg.hideouthq.core.library.LibraryState
import gg.hideouthq.core.library.ModLibrary
import gg.hideouthq.core.library.ModLoading
import gg.hideouthq.core.library.ResourceIndex
import gg.hideouthq.core.library.ResourceIndexCache
import gg.hideouthq.core.library.RewrittenBy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What the crash dialog shows; null while there is nothing to say. */
sealed interface CrashDialog {
    /** The dump named no file, so the mounted sets are being checked. */
    data class Looking(val dump: DumpName) : CrashDialog

    data class Ready(val report: CrashReport) : CrashDialog
}

/** One crash, as the player is told about it. */
class CrashReport internal constructor(
    val dump: DumpName,
    val blame: Blame,
    /** The game marked its files damaged, so Steam checks them before its next start, which turns mods off. */
    val steamChecks: Boolean,
    val repro: Repro,
    val crashedAt: Instant,
    /** For a bug report: what the game said, where and when, with no path above the game folder. */
    val details: String,
) {
    /** The buttons' fixes, from the library as it is now. */
    fun fixes(state: LibraryState): List<Fix> = culprits().mapNotNull { fixFor(it, state) }

    fun culprits(): List<Culprit> = when (blame) {
        is Blame.Named -> listOf(blame.culprit)
        is Blame.Suspect -> listOf(blame.culprit)
        is Blame.Damaged -> listOf(blame.culprit) + blame.alsoDamaged
        is Blame.Unattributed -> emptyList()
    }

    fun aftermath(state: LibraryState): Aftermath? = when {
        !steamChecks -> null
        (state.loading as? ModLoading.Off)?.alerts == true -> Aftermath.AlreadyOff
        else -> Aftermath.WillCheck
    }
}

enum class Aftermath { WillCheck, AlreadyOff }

/** Where the game stopped: what a round of the search asks the player to do again. */
data class Repro(val map: String?, val secondsIn: Int)

sealed interface CrashAction {
    data object Fix : CrashAction

    data object Dismiss : CrashAction
}

@Serializable
internal data class CrashRecord(
    /** When the watch first ran: no dump written before it is ever shown. */
    val baselineMs: Long,
    /** Every dump answered or passed over, by name; only names still on disk are kept. */
    val handled: Set<String> = emptySet(),
    /** A dialog told the player Steam would check the files; until a session ends after it, its rewrite needs no chip. */
    val aftermathSinceMs: Long? = null,
)

/**
 * Watches for the game's own crash dumps. It looks once when Deadlock is seen closed, and once at start for a crash
 * while Hideout was closed: one listing of `game/bin/win64`, and nothing more unless a dump is there that was never
 * shown. The library the game ran with is the [LibraryState] of the moment it was first seen running, kept by
 * reference, so choices applied as it closes cannot renumber the slots the dump names.
 */
class CrashWatch(
    private val library: ModLibrary,
    private val dumps: CrashDumps,
    private val integrity: IntegrityCheck,
    private val indexes: ResourceIndexCache?,
    private val data: CacheStorage,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val log: (String) -> Unit = {},
) {
    private val published = MutableStateFlow<CrashDialog?>(null)
    val dialog: StateFlow<CrashDialog?> = published.asStateFlow()

    private val mutex = Mutex()
    private var record: CrashRecord? = null
    private var seen: Seen? = null
    private var shown: DumpName? = null

    private class Seen(val state: LibraryState, val at: Instant)

    fun start() {
        scope.launch {
            library.state.map { it.deadlock to (it.game as? GameStatus.Ready)?.root }.distinctUntilChanged().collect { (activity, root) ->
                when (activity) {
                    GameActivity.Running -> if (seen == null) seen = Seen(library.state.value, clock.now())
                    GameActivity.Closed -> if (root != null) {
                        val session = seen
                        seen = null
                        safely { look(root, session) }
                    }
                    GameActivity.Unread, GameActivity.Unknown -> Unit
                }
            }
        }
        scope.launch {
            library.state.map { it.rewrite?.takeIf { rewrite -> !rewrite.seen && rewrite.by is RewrittenBy.AnotherProgram } }.distinctUntilChanged().collect { rewrite ->
                if (rewrite != null && mutex.withLock { loaded().aftermathSinceMs } != null) library.dismissRewrite()
            }
        }
    }

    /**
     * Returns once any crash of the last session has been looked at and no answer is awaited about a mod that is still
     * on, so putting mods back after Steam's check cannot re-enable the mod a crash names before the player chose.
     */
    suspend fun awaitReapplyAllowed() {
        (library.state.value.game as? GameStatus.Ready)?.root?.let { root -> safely { look(root, seen) } }
        combine(published, library.state, ::holdsReapply).first { !it }
    }

    fun act(action: CrashAction) {
        scope.launch {
            safely {
                mutex.withLock {
                    val ready = published.value as? CrashDialog.Ready ?: return@withLock
                    if (action == CrashAction.Fix) ready.report.fixes(library.state.value).forEach { apply(it) }
                    remember(ready.report.dump)
                    shown = null
                    published.value = null
                }
            }
        }
    }

    private suspend fun apply(fix: Fix) {
        when (fix) {
            is Fix.TurnOff -> library.setEnabled(fix.installId, false)
            is Fix.Reinstall -> library.reinstall(fix.installId)
            is Fix.MoveOut -> library.moveOut(listOf(fix.leftover))
        }
        log("Crash fix: $fix")
    }

    private fun holdsReapply(dialog: CrashDialog?, state: LibraryState): Boolean = when (dialog) {
        null -> false
        is CrashDialog.Looking -> true
        is CrashDialog.Ready -> dialog.report.culprits().any { it is Culprit.Mod && fixFor(it, state) != null }
    }

    private suspend fun look(root: GameRoot, session: Seen?) = mutex.withLock {
        val record = loaded()
        endAftermath(session)
        val listed = when (val listing = dumps.list(root)) {
            is DumpListing.Listed -> listing.files
            is DumpListing.Unreadable -> return@withLock log("Couldn't list Deadlock's crash dumps: ${listing.reason}")
        }
        val now = clock.now()
        val fresh = listed.filter { it.stamp.modifiedAt > record.baselineMs && it.name.value !in record.handled && it.name != shown && now - it.writtenAt < MaxAge }
        val newest = fresh.maxByOrNull { it.stamp.modifiedAt } ?: return@withLock
        val passedOver = fresh.filter { it != newest }.map { it.name.value }
        if (passedOver.isNotEmpty()) save(record.copy(handled = record.handled + passedOver))
        val (file, parts) = readSettled(root, newest)
        val dump = Dump.parse(file, parts)
        val world = session?.takeIf { it.at in dump.session.startedAt - StartSlack..dump.session.crashedAt }
            ?.let { World(it.state, World.Provenance.FrozenAtStart) } ?: World(library.state.value, World.Provenance.ReadNow)
        if (dump.needsCheck) published.value = CrashDialog.Looking(file.name)
        val blame = blame(dump, world, lookups(root, world))
        shown = file.name
        published.value = CrashDialog.Ready(CrashReport(file.name, blame, dump.contentMarkedCorrupt, Repro(dump.session.map, dump.session.uptime?.inWholeSeconds?.toInt() ?: 0), dump.session.crashedAt, details(dump, blame, world)))
        if (dump.contentMarkedCorrupt) save(loaded().copy(aftermathSinceMs = now.toEpochMilliseconds()))
        log("Deadlock crashed: ${dump.signature}, ${blame.level()}, ${file.name.value}, ${world.provenance}")
    }

    /** Re-lists until the dump has stopped growing; the handler finishes within about a second of the game ending. */
    private suspend fun readSettled(root: GameRoot, first: DumpFile): Pair<DumpFile, MinidumpParts?> {
        var file = first
        repeat(SettleTries) {
            when (val read = if (file.stamp.sizeBytes > 0) dumps.read(root, file.name) else DumpRead.StillWriting) {
                is DumpRead.Present -> return file to read.parts
                is DumpRead.Unreadable -> return file to null.also { log("Couldn't read ${file.name.value}: ${read.reason}") }
                DumpRead.StillWriting -> {
                    delay(SettleStep)
                    file = (dumps.list(root) as? DumpListing.Listed)?.files?.firstOrNull { it.name == file.name } ?: return file to null
                }
            }
        }
        return file to null
    }

    private fun lookups(root: GameRoot, world: World) = Lookups(
        index = { by -> indexes?.of(by, world.records, root) ?: ResourceIndex.Unavailable },
        check = { sets, depth -> integrity.verify(root, sets, depth) },
    )

    private suspend fun endAftermath(session: Seen?) {
        val since = loaded().aftermathSinceMs ?: return
        val over = session != null && session.at.toEpochMilliseconds() > since && library.state.value.loading is ModLoading.Loads
        if (over || clock.now() - Instant.fromEpochMilliseconds(since) > AftermathAge) save(loaded().copy(aftermathSinceMs = null))
    }

    private suspend fun remember(name: DumpName) {
        val onDisk = (library.state.value.game as? GameStatus.Ready)?.root?.let { (dumps.list(it) as? DumpListing.Listed)?.files?.mapTo(HashSet()) { it.name.value } }
        val handled = loaded().handled + name.value
        save(loaded().copy(handled = onDisk?.let { names -> handled.filterTo(HashSet()) { it in names } } ?: handled))
    }

    private suspend fun loaded(): CrashRecord = record ?: (
        try {
            data.read(FileName)?.let { Json.decodeFromString<CrashRecord>(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: CrashRecord(baselineMs = clock.now().toEpochMilliseconds()).also { save(it) }
        ).also { record = it }

    private suspend fun save(next: CrashRecord) {
        record = next
        try {
            data.write(FileName, Json.encodeToString(next))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Couldn't save the crash record: ${e.message}")
        }
    }

    private suspend fun safely(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("The crash watch failed: ${e.message ?: e::class.simpleName}")
        }
    }

    private companion object {
        const val FileName = "crash-record.json"
        val MaxAge: Duration = 72.hours
        val AftermathAge: Duration = 7.days
        val StartSlack: Duration = 60.seconds
        val SettleStep: Duration = 500.milliseconds
        const val SettleTries = 20
    }
}

private fun Blame.level(): String = when (this) {
    is Blame.Named -> "named"
    is Blame.Suspect -> "suspect"
    is Blame.Damaged -> "damaged"
    is Blame.Unattributed -> "unattributed (${why.name})"
}

private fun details(dump: Dump, blame: Blame, world: World): String = buildList {
    when (val ending = dump.ending) {
        is Ending.Fatal -> add("Deadlock said: ${ending.said}")
        is Ending.Fault -> add("Deadlock stopped on ${ending.record?.let { "0x${it.code.toString(16).uppercase()} in ${it.module ?: "an unknown module"}" } ?: "an exception"}")
        Ending.Unreadable -> add("Deadlock's crash report could not be read")
    }
    add("After ${dump.session.uptime?.inWholeSeconds ?: "?"} s${dump.session.map?.let { " on $it" } ?: if (dump.session.beforeFirstFrame) ", while starting" else ""}")
    dump.build?.let { add("Build $it") }
    add("Crash file ${dump.file.name.value}")
    add(
        "Hideout: " + when (blame) {
            is Blame.Named -> "${blame.file.slot.label()} is ${blame.culprit.label()}"
            is Blame.Suspect -> "${blame.resource.value} loads from ${blame.culprit.label()}"
            is Blame.Damaged -> "${blame.culprit.label()} is damaged (${blame.damage.label()})" + blame.alsoDamaged.joinToString("") { ", and ${it.label()}" }
            is Blame.Unattributed -> "no mod named (${blame.why.name})"
        } + ", ${world.mounts.size} mounted",
    )
}.joinToString("\n")

private fun gg.hideouthq.core.library.Slot.label(): String = "${folder.segments.last()}/${pak.stem}"

private fun Culprit.label(): String = when (this) {
    is Culprit.Mod -> "\"$title\""
    is Culprit.Foreign -> name
}

private fun Damage.label(): String = when (this) {
    Damage.TreeUnreadable -> "its file list"
    is Damage.PayloadMismatch -> resource.value
}
