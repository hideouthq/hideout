package gg.hideouthq.core.crash

import gg.hideouthq.core.library.GameRoot
import gg.hideouthq.core.library.VpkFormat
import gg.hideouthq.core.library.VpkHead
import gg.hideouthq.core.library.VpkRead
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.zip.CRC32
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Whether the sets the game mounted are whole, for a crash the game gives no path for. Install checks read a set's
 * tree but never its payload, so a set whose bytes no longer match their CRC-32 passes them and crashes the game.
 */
interface IntegrityCheck {
    /** [Depth.Tree] reads each set's header and tree; [Depth.Payload] also checks every entry's bytes, until [budget] runs out. */
    suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget = Budget()): IntegrityReport

    object None : IntegrityCheck {
        override suspend fun verify(root: GameRoot, sets: List<CheckedSet>, depth: Depth, budget: Budget): IntegrityReport = IntegrityReport.Partial(emptyMap(), 0, sets.size)
    }
}

enum class Depth { Tree, Payload }

/** One mounted set of a mod, by its files' paths below the game root: the directory, and each chunk by index. */
data class CheckedSet(val installId: String, val directory: String, val chunks: Map<Int, String>)

data class Budget(val bytes: Long = 4L shl 30, val time: Duration = 40.seconds)

sealed interface IntegrityReport {
    val damaged: Map<String, Damage>

    data class Done(override val damaged: Map<String, Damage>) : IntegrityReport

    /** The budget ran out after [checked] of [of] sets. */
    data class Partial(override val damaged: Map<String, Damage>, val checked: Int, val of: Int) : IntegrityReport
}

sealed interface Damage {
    /** The header or tree cannot be read, or a chunk it names is missing or short. */
    data object TreeUnreadable : Damage

    /** [resource]'s bytes do not match the CRC-32 its tree records. */
    data class PayloadMismatch(val resource: ResourcePath) : Damage
}

/** A file's bytes by position and its size. */
class Sized(val ranges: Ranges, val size: Long)

/** How much a check has read, against its budget. */
class Meter(private val budget: Budget, time: TimeSource = TimeSource.Monotonic) {
    private val started = time.markNow()
    var bytes: Long = 0L
        private set

    fun take(count: Long): Boolean {
        bytes += count
        return bytes <= budget.bytes && started.elapsedNow() <= budget.time
    }
}

sealed interface SetCheck {
    data object Intact : SetCheck

    data class Damaged(val damage: Damage) : SetCheck

    data object OverBudget : SetCheck
}

/** Checks [sets] in order with [check], which opens each set's files; stops at the budget and says how far it got. */
suspend fun verifySets(sets: List<CheckedSet>, budget: Budget, time: TimeSource = TimeSource.Monotonic, check: suspend (CheckedSet, Meter) -> SetCheck): IntegrityReport {
    val meter = Meter(budget, time)
    val damaged = LinkedHashMap<String, Damage>()
    sets.forEachIndexed { index, set ->
        when (val result = check(set, meter)) {
            SetCheck.Intact -> Unit
            is SetCheck.Damaged -> damaged.putIfAbsent(set.installId, result.damage)
            SetCheck.OverBudget -> return IntegrityReport.Partial(damaged, index, sets.size)
        }
    }
    return IntegrityReport.Done(damaged)
}

/** One set: its tree, the chunks the tree reads from, and at [Depth.Payload] every entry's CRC-32. */
suspend fun checkSet(directory: Sized, chunk: (Int) -> Sized?, depth: Depth, meter: Meter): SetCheck {
    val prefix = directory.ranges.read(0, minOf(VpkFormat.PrefixBytes.toLong(), directory.size).toInt()) ?: return SetCheck.Damaged(Damage.TreeUnreadable)
    val length = VpkFormat.headLength(prefix, directory.size) as? VpkHead.Length ?: return SetCheck.Damaged(Damage.TreeUnreadable)
    val head = directory.ranges.read(0, length.bytes) ?: return SetCheck.Damaged(Damage.TreeUnreadable)
    if (!meter.take(length.bytes.toLong())) return SetCheck.OverBudget
    val tree = VpkFormat.read(head, directory.size) as? VpkRead.Parsed ?: return SetCheck.Damaged(Damage.TreeUnreadable)
    if (tree.chunkExtents.any { (index, extent) -> (chunk(index)?.size ?: -1) < extent }) return SetCheck.Damaged(Damage.TreeUnreadable)
    if (depth == Depth.Tree) return SetCheck.Intact
    val entries = VpkFormat.entries(head, directory.size) ?: return SetCheck.Damaged(Damage.TreeUnreadable)
    for (entry in entries) {
        if (entry.crc == 0L) continue
        val file = if (entry.chunk == null) directory else chunk(entry.chunk) ?: return SetCheck.Damaged(Damage.TreeUnreadable)
        val crc = CRC32().apply { update(entry.preload) }
        var at = 0L
        while (at < entry.length) {
            currentCoroutineContext().ensureActive()
            val slice = minOf(Slice, entry.length - at).toInt()
            if (!meter.take(slice.toLong())) return SetCheck.OverBudget
            crc.update(file.ranges.read(entry.offset + at, slice) ?: return SetCheck.Damaged(Damage.PayloadMismatch(ResourcePath(entry.path))))
            at += slice
        }
        if (crc.value != entry.crc) return SetCheck.Damaged(Damage.PayloadMismatch(ResourcePath(entry.path)))
    }
    return SetCheck.Intact
}

private const val Slice = 1L shl 20
