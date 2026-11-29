package gg.hideouthq.core.crash

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The oracle stands for the game: a launch crashes when every mod of [culprits] is on. */
class SearchTest {
    private fun search(all: List<String>, culprits: Set<String>, crashesAnyway: Boolean = false): Pair<Step, Int> {
        val history = mutableListOf<TrialResult>()
        while (true) {
            when (val step = nextStep(all, history)) {
                is Step.Run -> history += TrialResult(step.on, crashesAnyway || culprits.isNotEmpty() && step.on.containsAll(culprits))
                else -> return step to history.size
            }
            check(history.size < 200) { "the search does not end" }
        }
    }

    private fun mods(n: Int) = (1..n).map { "m$it" }

    @Test
    fun oneCulpritIsFoundInAboutTwoLaunchesPerHalving() {
        for (n in listOf(1, 2, 5, 16, 40)) for (culprit in mods(n)) {
            val (step, launches) = search(mods(n), setOf(culprit))
            assertEquals(Step.Found(setOf(culprit)), step, "n=$n culprit=$culprit")
            val bound = 2 * ceil(ln(n.toDouble()) / ln(2.0)).toInt() + 3
            assertTrue(launches <= bound, "n=$n culprit=$culprit took $launches launches, more than $bound")
        }
    }

    @Test
    fun twoModsThatCrashOnlyTogetherAreFoundAsAPair() {
        val all = mods(8)
        for (a in all) for (b in all) if (a < b) assertEquals(Step.Found(setOf(a, b)), search(all, setOf(a, b)).first, "$a and $b")
        assertEquals(Step.Found(setOf("m2", "m5", "m7")), search(mods(9), setOf("m2", "m5", "m7")).first)
    }

    @Test
    fun aCrashWithEveryModOffIsNotAModAfterOneLaunch() {
        assertEquals(Step.NotAMod to 1, search(mods(12), emptySet(), crashesAnyway = true))
    }

    @Test
    fun theNextLaunchDependsOnlyOnWhatWasSeen() {
        val all = mods(10)
        val history = mutableListOf<TrialResult>()
        while (true) {
            val step = nextStep(all, history) as? Step.Run ?: break
            assertEquals(step, nextStep(all, history.toList()), "asking again changes nothing")
            history += TrialResult(step.on, "m7" in step.on)
            assertEquals(nextStep(all, history), nextStep(all, history + history), "a replayed answer changes nothing")
            assertEquals(nextStep(all, history), nextStep(all, history.reversed()), "nor does the order answers were saved in")
        }
        assertEquals(Step.Found(setOf("m7")), nextStep(all, history))
    }

    @Test
    fun theEstimateGrowsWithTheLog() {
        assertEquals(listOf(3, 3, 7, 9, 13), listOf(1, 2, 5, 16, 40).map(::launchesFor))
    }
}
