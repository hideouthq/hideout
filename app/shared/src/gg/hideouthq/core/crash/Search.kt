package gg.hideouthq.core.crash

import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * A search for the mods behind a crash, as far as it got. It holds only what was tried and what happened, so the next
 * launch is recomputed from it: a restart, a replayed answer or a double click cannot lead it astray.
 */
@Serializable
internal data class SearchJournal(
    val dump: String,
    val signature: String,
    /** The mods that were on when the game crashed, in load order. */
    val all: List<String>,
    val original: String,
    val scratch: String,
    /** About how far into the game it stopped. */
    val secondsIn: Int,
    val history: List<TrialResult> = emptyList(),
    /** The mods on for the launch being set up or played; null between launches. */
    val pending: Set<String>? = null,
    /** Launches that crashed some other way, which are tried again. */
    val strays: Int = 0,
    /** The player stopped it, or another crash ended it: putting their profile back is all that is left, and nothing is announced. */
    val stopped: Boolean = false,
) {
    /** A launch that runs this long without a dump ran fine. */
    val playFor: Duration get() = (secondsIn + 30).seconds
}

@Serializable
internal data class TrialResult(val on: Set<String>, val crashed: Boolean)

internal sealed interface Step {
    data class Run(val on: Set<String>) : Step

    data class Found(val mods: Set<String>) : Step

    data object NotAMod : Step
}

/**
 * Delta debugging over [all]: every mod off first, which answers "not a mod" in one launch; then halves, so one culprit
 * takes about two launches per halving, and complements, so two mods that crash only together are found as a pair.
 */
internal fun nextStep(all: List<String>, history: List<TrialResult>): Step {
    val known = HashMap<Set<String>, Boolean>()
    history.forEach { known.putIfAbsent(it.on, it.crashed) }
    val withoutAny = known[emptySet()] ?: return Step.Run(emptySet())
    if (withoutAny) return Step.NotAMod
    var c = all
    var n = 2
    outer@ while (c.size >= 2) {
        val parts = c.chunked(ceil(c.size / n.toDouble()).toInt())
        for (part in parts) {
            val crashed = known[part.toSet()] ?: return Step.Run(part.toSet())
            if (crashed) {
                c = part
                n = 2
                continue@outer
            }
        }
        if (parts.size > 2) for (part in parts) {
            val rest = (c - part.toSet()).toSet()
            val crashed = known[rest] ?: return Step.Run(rest)
            if (crashed) {
                c = c - part.toSet()
                n = max(n - 1, 2)
                continue@outer
            }
        }
        if (n >= c.size) break
        n = min(c.size, 2 * n)
    }
    return Step.Found(c.toSet())
}

/** About how many launches a search over [mods] mods takes for one culprit. */
internal fun launchesFor(mods: Int): Int = 1 + 2 * ceil(ln(max(mods, 2).toDouble()) / ln(2.0)).toInt()
