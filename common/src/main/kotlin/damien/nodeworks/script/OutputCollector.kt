package damien.nodeworks.script

import damien.nodeworks.platform.ItemStorageHandle
import damien.nodeworks.platform.PlatformServices
import net.minecraft.core.GlobalPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.world.item.ItemStack
import org.slf4j.LoggerFactory

/** Extra copies past what the waiting jobs are owed that one poll may take out of a
 *  machine, so bonus-multiplied outputs (a SAG mill with grinding balls) keep its
 *  output slots clear. A cap, not a target, see [OutputAllocation.want]. */
private const val SURPLUS_HEADROOM = 64L

/** Shortest quiet spell that ends the drain after the last job, see [OutputCollector]. */
private const val MIN_QUIET_TICKS = 20L

/** Bounds of the drain after the last job: its hard lifetime, how often it looks, and
 *  the most of each output type it may take, so a drain against a storage-backed
 *  "machine" can never move more than the tail a real machine could still owe. */
private const val DRAIN_MAX_TICKS = 300L
private const val DRAIN_POLL_INTERVAL = 2L
private const val DRAIN_MAX_PER_TYPE = 256L

/**
 * The only thing that takes outputs out of one machine. Every [ProcessingJob] waiting on
 * the machine joins its collector, from any CPU, through a Processing Handler block, a
 * scripted handler or a resumed save, and the collector shares what it finds between
 * them with [OutputAllocation]. Jobs on one machine therefore never race each other for
 * its outputs, and no job has to guess which copies were bonus.
 *
 * It costs nothing while idle. A collector polls through one pending job on the
 * [SchedulerImpl] that exists only while jobs wait on the machine, plus a short drain
 * once the last one finishes. The drain takes the late copies a machine finishes after
 * its jobs completed (a bonus copy counted toward a job's guaranteed count leaves the
 * copy of its last operation behind) into network storage, until the machine has been
 * quiet for its own measured pace. Then the collector removes itself.
 */
internal class OutputCollector(
    private val key: Any,
    private val scheduler: SchedulerImpl,
    private val machines: Set<GlobalPos>,
) {
    /** Readers for the machine's faces (and slot limits) the jobs pull from, keyed by
     *  face and slots so two jobs on one face read it once. The latest reader wins. */
    private val sources = LinkedHashMap<Any, CardHandle.StorageGetter>()

    /** Jobs waiting on the machine, in the order they joined. */
    private val jobs = ArrayList<ProcessingJob>()

    private var driver: SchedulerImpl.PendingJob? = null

    /** Last tick anything came out, and the longest gap between two finds, the wait
     *  for the first one included. Twice the gap is how long the machine must be quiet
     *  before the drain after the last job ends, whatever its speed. */
    private var lastFindTick = 0L
    private var maxGapTicks = 0L
    private val quietTicks: Long get() = maxOf(MIN_QUIET_TICKS, 2L * maxGapTicks)

    /** Output types of the jobs that left, for the drain after the last one, and the job
     *  whose CPU's network takes what the drain finds. */
    private val leftTypes = LinkedHashMap<BufferKey.Key, ItemStack>()
    private var lastJob: ProcessingJob? = null
    private var drainSince: Long? = null
    private var lastDrainFind = 0L
    private var lastDrainPoll = Long.MIN_VALUE / 2
    private val drainTaken = HashMap<BufferKey.Key, Long>()

    val isEmpty: Boolean get() = jobs.isEmpty()

    /** Add [job] (again: a job pulling from several machines, or calling `job:pull`
     *  twice, joins each time) and take what is already waiting. */
    fun join(job: ProcessingJob, readers: List<Pair<Any, CardHandle.StorageGetter>>) {
        val now = scheduler.currentTick
        if (jobs.isEmpty() && drainSince == null) {
            // Starting from idle: the wait for the first output counts as the first gap.
            lastFindTick = now
            maxGapTicks = 0L
        }
        if (jobs.none { it === job }) jobs += job
        for ((k, reader) in readers) sources[k] = reader
        drainSince = null
        drainTaken.clear()
        ensureDriver()
        collect(now)
    }

    /** Take [job] out, its craft finished, failed or was withdrawn. */
    fun leave(job: ProcessingJob) {
        if (jobs.removeIf { it === job }) noteLeft(job)
    }

    private fun noteLeft(job: ProcessingJob) {
        for ((k, template) in job.outputTypes()) leftTypes.putIfAbsent(k, template)
        lastJob = job
    }

    private fun ensureDriver() {
        if (driver != null) return
        // Not passive and naming the machine, so while the collector still drains it the
        // machine reads as busy and an op waiting for room there doesn't use up retries.
        val d = SchedulerImpl.PendingJob(
            pollFn = { poll() },
            label = "collect:$key",
            machines = machines,
        )
        d.onComplete = { _ -> if (driver === d) { driver = null; retireIfIdle() } }
        driver = d
        scheduler.addPendingJob(d)
    }

    private fun retireIfIdle() {
        if (jobs.isEmpty()) OutputCollectors.remove(key, this)
        else ensureDriver()
    }

    /** One scheduler poll. True ends the driver, once no job is left and the drain is over. */
    private fun poll(): Boolean {
        val now = scheduler.currentTick
        prune(now)
        if (jobs.isNotEmpty()) {
            collect(now)
            return false
        }
        return drain(now)
    }

    /** Drop jobs that are done or gone. A job whose polls all left the scheduler without
     *  it noticing (an unwound handler call) is dropped too, but not in the tick it
     *  joined, before its poll is registered. */
    private fun prune(now: Long) {
        val it = jobs.iterator()
        while (it.hasNext()) {
            val job = it.next()
            if (job.allocationMode() == null || (job.joinedTick < now && !job.hasLivePull())) {
                it.remove()
                noteLeft(job)
            }
        }
    }

    private fun collect(now: Long) {
        val modes = jobs.map { it.allocationMode() }
        val types = LinkedHashMap<BufferKey.Key, ItemStack>()
        for ((i, job) in jobs.withIndex()) {
            if (modes[i] == null) continue
            for ((k, template) in job.outputTypes()) types.putIfAbsent(k, template)
        }
        var foundAny = false
        for (type in types.keys) {
            val parts = ArrayList<ProcessingJob>(jobs.size)
            val demands = ArrayList<OutputAllocation.Demand>(jobs.size)
            for ((i, job) in jobs.withIndex()) {
                val mode = modes[i] ?: continue
                parts += job
                demands += OutputAllocation.Demand(mode, job.requiredLeft(type), job.optionalLeft(type))
            }
            // Only types some job is still owed or may still take, the headroom rides on those.
            if (demands.none { it.required > 0L || (it.mode == OutputAllocation.Mode.LIVE && it.optional > 0L) }) continue
            val want = OutputAllocation.want(demands, SURPLUS_HEADROOM)
            if (want <= 0L) continue
            val found = extract(type, want)
            val total = found.sumOf { it.first.count.toLong() }
            if (total <= 0L) continue
            foundAny = true
            distribute(found, OutputAllocation.allocate(total, demands), parts, demands)
        }
        if (foundAny) {
            maxGapTicks = maxOf(maxGapTicks, now - lastFindTick)
            lastFindTick = now
        }
    }

    private fun extract(type: BufferKey.Key, want: Long): List<Pair<ItemStack, ItemStorageHandle>> {
        val filter = filterFor(type)
        var left = want
        val found = ArrayList<Pair<ItemStack, ItemStorageHandle>>()
        for (reader in sources.values) {
            if (left <= 0L) break
            val storage = reader.getStorage() ?: continue
            val stacks = try {
                PlatformServices.storage.extractStacksByPredicate(storage, filter, left)
            } catch (e: Exception) {
                logger.debug("collector {}: extract failed", key, e)
                emptyList()
            }
            for (stack in stacks) {
                if (stack.isEmpty) continue
                left -= stack.count.toLong()
                found += stack to storage
            }
        }
        return found
    }

    /** Hand the haul out by [plan]: each job's guaranteed share into its buffer, optional
     *  shares and the surplus to network storage. */
    private fun distribute(
        found: List<Pair<ItemStack, ItemStorageHandle>>,
        plan: OutputAllocation.Plan,
        parts: List<ProcessingJob>,
        demands: List<OutputAllocation.Demand>,
    ) {
        // Surplus goes through a live job's network when there is one, it has a buffer to
        // fall back on if storage is full.
        val router = parts.indices.firstOrNull { demands[it].mode == OutputAllocation.Mode.LIVE }?.let { parts[it] }
            ?: parts.first()
        val portions = ArrayList<Triple<ProcessingJob, Int, Long>>()
        for ((i, share) in plan.shares.withIndex()) if (share.required > 0L) portions += Triple(parts[i], REQUIRED, share.required)
        for ((i, share) in plan.shares.withIndex()) if (share.optional > 0L) portions += Triple(parts[i], OPTIONAL, share.optional)
        if (plan.surplus > 0L) portions += Triple(router, SURPLUS, plan.surplus)

        var p = 0
        var portionLeft = portions.firstOrNull()?.third ?: 0L
        for ((stack, source) in found) {
            var stackLeft = stack.count.toLong()
            while (stackLeft > 0L && p < portions.size) {
                val n = minOf(stackLeft, portionLeft)
                val (job, kind, _) = portions[p]
                val slice = stack.copyWithCount(n.toInt())
                when (kind) {
                    REQUIRED -> job.takeRequired(slice, source)
                    OPTIONAL -> job.takeOptional(slice)
                    else -> job.takeSurplus(slice)
                }
                stackLeft -= n
                portionLeft -= n
                if (portionLeft <= 0L) {
                    p++
                    portionLeft = portions.getOrNull(p)?.third ?: 0L
                }
            }
        }
    }

    /** After the last job: move late copies of its output types into network storage
     *  until the machine has been quiet for its own pace, or the bounds run out. Nothing
     *  leaves the machine before storage has shown room for it, and a full network ends
     *  the drain with the tail still in the machine. True when the drain is over. */
    private fun drain(now: Long): Boolean {
        val router = lastJob
        if (leftTypes.isEmpty() || router == null || router.cpuRemoved) return endDrain()
        val since = drainSince ?: now.also {
            drainSince = it
            lastDrainFind = it
        }
        if (now - since >= DRAIN_MAX_TICKS || now - lastDrainFind >= quietTicks) return endDrain()
        if (now - lastDrainPoll < DRAIN_POLL_INTERVAL) return false
        lastDrainPoll = now
        var foundAny = false
        for (type in leftTypes.keys) {
            val budget = DRAIN_MAX_PER_TYPE - (drainTaken[type] ?: 0L)
            if (budget <= 0L) continue
            val filter = filterFor(type)
            for (reader in sources.values) {
                val storage = reader.getStorage() ?: continue
                val probe = try {
                    PlatformServices.storage.peekStack(storage, filter, null)
                } catch (_: Exception) { null } ?: continue
                val room = router.roomInStorage(probe, budget - (drainTaken[type] ?: 0L))
                if (room <= 0L) return endDrain()
                val stacks = try {
                    PlatformServices.storage.extractStacksByPredicate(storage, filter, room)
                } catch (_: Exception) { emptyList() }
                for (stack in stacks) {
                    if (stack.isEmpty) continue
                    foundAny = true
                    drainTaken.merge(type, stack.count.toLong(), Long::plus)
                    val left = stack.count - router.insertIntoNetwork(stack)
                    if (left > 0) {
                        // The room seen a moment ago is gone. Back into the machine, and only a
                        // machine that refuses its own output leaves the rest in the buffer,
                        // which the idle CPU drains once storage has room again.
                        val back = stack.copyWithCount(left)
                        val returned = try {
                            PlatformServices.storage.insertItemStack(storage, back)
                        } catch (_: Exception) { 0 }
                        if (returned < left) router.forceIntoBuffer(back.copyWithCount(left - returned))
                        return endDrain()
                    }
                }
            }
        }
        if (foundAny) lastDrainFind = now
        return false
    }

    private fun endDrain(): Boolean {
        leftTypes.clear()
        drainTaken.clear()
        drainSince = null
        lastJob = null
        return true
    }

    private companion object {
        val logger = LoggerFactory.getLogger("nodeworks-output-collector")
        const val REQUIRED = 0
        const val OPTIONAL = 1
        const val SURPLUS = 2

        /** Only stacks of exactly this variant, so a poison potion never stands in for a
         *  strength potion sharing `minecraft:potion`. */
        fun filterFor(type: BufferKey.Key): (ItemStack) -> Boolean = { stack ->
            BuiltInRegistries.ITEM.getKey(stack.item).toString() == type.itemId &&
                BufferKey.componentsHash(stack) == type.componentsHash
        }
    }
}

/** The collectors of every machine some job waits on, see [OutputCollector]. */
internal object OutputCollectors {
    private val byMachine = HashMap<Any, OutputCollector>()

    /** One reader for [job]: [machine] identifies what it reads, null for a reader whose
     *  machine is unknown (it then gets a collector of its own). [source] tells two
     *  readers of one machine apart, its face and slot limit. */
    data class Reader(val machine: GlobalPos?, val source: Any, val getter: CardHandle.StorageGetter)

    /** Join [job] to the collector of each machine its [readers] read. Returns them. */
    fun join(job: ProcessingJob, scheduler: SchedulerImpl, readers: List<Reader>): List<OutputCollector> {
        val byKey = LinkedHashMap<Any, MutableList<Pair<Any, CardHandle.StorageGetter>>>()
        val machineOf = HashMap<Any, GlobalPos?>()
        for (r in readers) {
            val key: Any = r.machine ?: Any()
            machineOf[key] = r.machine
            byKey.getOrPut(key) { ArrayList() } += r.source to r.getter
        }
        return byKey.map { (key, list) ->
            val collector = byMachine.getOrPut(key) {
                OutputCollector(key, scheduler, setOfNotNull(machineOf[key]))
            }
            collector.join(job, list)
            collector
        }
    }

    fun remove(key: Any, collector: OutputCollector) {
        if (byMachine[key] === collector) byMachine.remove(key)
    }

    /** Forget every collector, with the scheduler their drivers ran on. */
    fun clear() = byMachine.clear()
}
