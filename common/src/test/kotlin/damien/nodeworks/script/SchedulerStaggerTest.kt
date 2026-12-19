package damien.nodeworks.script

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Presets started together spread across their interval instead of sharing one tick. */
class SchedulerStaggerTest {

    /** Run [scheduler] from tick [from] to [to] and count how many tasks fire on each tick. */
    private fun runsPerTick(scheduler: SchedulerImpl, counter: IntArray, from: Long, to: Long): Map<Long, Int> {
        val out = LinkedHashMap<Long, Int>()
        for (t in from..to) {
            val before = counter[0]
            scheduler.tick(t)
            out[t] = counter[0] - before
        }
        return out
    }

    @Test
    fun tasksAddedTogetherSpreadEvenly() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(1_000L)
        val counter = intArrayOf(0)
        repeat(40) { scheduler.addStaggered(20) { counter[0]++ } }
        val runs = runsPerTick(scheduler, counter, 1_001L, 1_040L)
        // Every tick of each 20-tick window runs exactly two of the forty tasks.
        assertEquals(setOf(2), runs.values.toSet(), "runs per tick: $runs")
        assertEquals(80, counter[0])
    }

    @Test
    fun handSpreadTasksKeepTheirSpread() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val counter = intArrayOf(0)
        // A script that starts one task per tick, the way a player staggers by hand.
        for (t in 1L..20L) {
            scheduler.tick(t)
            scheduler.addStaggered(20) { counter[0]++ }
        }
        val runs = runsPerTick(scheduler, counter, 21L, 60L)
        assertEquals(setOf(1), runs.values.toSet(), "runs per tick: $runs")
    }

    @Test
    fun firstRunIsWithinOneInterval() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(500L)
        repeat(3) { scheduler.addStaggered(20) {} }
        val counter = intArrayOf(0)
        scheduler.addStaggered(20) { counter[0]++ }
        for (t in 501L..520L) scheduler.tick(t)
        assertEquals(1, counter[0])
    }

    @Test
    fun everyTickTasksStartNextTick() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        val counter = intArrayOf(0)
        scheduler.addStaggered(1) { counter[0]++ }
        scheduler.tick(1L)
        assertEquals(1, counter[0])
    }

    @Test
    fun hugeIntervalStartsWithinTheLookahead() {
        val scheduler = SchedulerImpl()
        scheduler.initialize(0L)
        repeat(3) { scheduler.addStaggered(Int.MAX_VALUE) {} }
        val offset = scheduler.leastLoadedOffset(Int.MAX_VALUE)
        assertEquals(3, offset)
    }
}
