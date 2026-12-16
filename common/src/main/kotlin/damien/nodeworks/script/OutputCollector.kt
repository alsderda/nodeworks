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

/** How long after a job rebuilt from a save joins that only guaranteed copies leave the
 *  block, see [OutputCollector.collect]. Long enough for the other CPUs near it to load. */
private const val RESUME_GRACE_TICKS = 200L

/** Shortest quiet spell that ends a drain, see [OutputCollector]. */
private const val MIN_QUIET_TICKS = 20L

/** Bounds of a drain after a job: its hard lifetime, how often it looks, and the most
 *  of each output type it may take, so a drain against a storage-backed "machine" can
 *  never move more than the tail a real machine could still owe. */
private const val DRAIN_MAX_TICKS = 300L
private const val DRAIN_POLL_INTERVAL = 2L
private const val DRAIN_MAX_PER_TYPE = 256L

/**
 * The only thing that takes outputs out of one output block: the block a job's output
 * cards (or `job:pull` cards) read, keyed by its dimension and position. That is where
 * the outputs come out, which is not necessarily where the inputs went in: in a chain of
 * machines it is the last one, or a chest at the end. "Machine" below means that block.
 *
 * Every [ProcessingJob] waiting on the block joins its collector, from any CPU, through a
 * Processing Handler block, a scripted handler or a resumed save, and the collector shares
 * what it finds between them with [OutputAllocation]. Jobs reading one block therefore
 * never race each other for its outputs, and no job has to guess which copies were bonus.
 * A job reading several blocks (a furnace bank) joins each one's collector.
 *
 * Each job only ever gets copies from the readers it joined with (its faces and slot
 * limits), and a reader is dropped once no job or drain uses it.
 *
 * It costs nothing while idle. A collector polls through one pending job on the
 * [SchedulerImpl] that exists only while jobs wait on the machine or a drain runs. A
 * drain follows each job that completed normally: a bonus copy counted toward a job's
 * guaranteed count leaves the copy of its last operation behind, so for a bounded time
 * the collector moves late copies of that job's output types into that job's network,
 * until the machine has been quiet for its own measured pace. Then the collector
 * removes itself.
 */
internal class OutputCollector(
    private val key: Any,
    private val scheduler: SchedulerImpl,
    private val machines: Set<GlobalPos>,
) {
    /** One way to read the machine (a face and slot limit), with whoever uses it. */
    private class Reader(var getter: CardHandle.StorageGetter) {
        val users: MutableSet<Any> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())
    }

    /** A job waiting on the machine and the readers it joined with. [resumed] marks a job
     *  rebuilt from a save, [cautiousUntil] ends the grace after its join. */
    private class Member(val job: ProcessingJob, val readers: MutableSet<Any>, var resumed: Boolean, var cautiousUntil: Long)

    /** Late copies one finished job may still be owed, routed through its CPU's network. */
    private class Drain(
        var router: ProcessingJob,
        val types: Map<BufferKey.Key, ItemStack>,
        val readers: Set<Any>,
        var since: Long,
    ) {
        var lastFind: Long = since
        val taken = HashMap<BufferKey.Key, Long>()
    }

    private val readers = LinkedHashMap<Any, Reader>()
    private val members = ArrayList<Member>()
    private val drains = ArrayList<Drain>()

    private var driver: SchedulerImpl.PendingJob? = null

    /** Last tick anything came out, and the longest gap between two finds, the wait
     *  for the first one included. Twice the gap is how long the machine must be quiet
     *  before a drain ends, whatever its speed. */
    private var lastFindTick = 0L
    private var maxGapTicks = 0L
    private val quietTicks: Long get() = maxOf(MIN_QUIET_TICKS, 2L * maxGapTicks)

    /** When the last job left, drains only act from then on. */
    private var idleSince = 0L
    private var lastDrainPoll = Long.MIN_VALUE / 2

    /** Add [job] (again: a job pulling from several machines, or calling `job:pull`
     *  twice, joins each time) and take what is already waiting. */
    fun join(job: ProcessingJob, newReaders: List<Pair<Any, CardHandle.StorageGetter>>, resumed: Boolean) {
        val now = scheduler.currentTick
        if (members.isEmpty() && drains.isEmpty()) {
            // Starting from idle: the wait for the first output counts as the first gap.
            lastFindTick = now
            maxGapTicks = 0L
        }
        val member = members.firstOrNull { it.job === job }
            ?: Member(job, java.util.Collections.newSetFromMap(java.util.IdentityHashMap()), resumed, Long.MIN_VALUE).also { members += it }
        if (resumed) member.cautiousUntil = now + RESUME_GRACE_TICKS else member.resumed = false
        for ((k, getter) in newReaders) {
            val reader = readers.getOrPut(k) { Reader(getter) }
            reader.getter = getter
            reader.users += member
            member.readers += k
        }
        ensureDriver()
        collect(now)
    }

    /** Take [job] out. Only a job that [completed] normally, live and not resumed from a
     *  save, leaves a drain behind: a failed or withdrawn call may never have started the
     *  machine, and a resumed one can't tell its copies from those of jobs not loaded yet. */
    fun leave(job: ProcessingJob, completed: Boolean) {
        val member = members.firstOrNull { it.job === job } ?: return
        members.remove(member)
        if (completed && !member.resumed) addDrain(member)
        release(member, member.readers)
        if (members.isEmpty()) idleSince = scheduler.currentTick
    }

    private fun addDrain(member: Member) {
        val now = scheduler.currentTick
        val types = member.job.outputTypes()
        // Back-to-back jobs of one recipe from one CPU share one drain, refreshed.
        val same = drains.firstOrNull {
            it.router.sameCpu(member.job) && it.types.keys == types.keys && it.readers == member.readers
        }
        if (same != null) {
            same.router = member.job
            same.since = now
            same.lastFind = now
            return
        }
        val drain = Drain(member.job, types, member.readers.toSet(), now)
        for (k in drain.readers) readers[k]?.users?.add(drain)
        drains += drain
    }

    private fun release(user: Any, keys: Collection<Any>) {
        for (k in keys) {
            val reader = readers[k] ?: continue
            reader.users.remove(user)
            if (reader.users.isEmpty()) readers.remove(k)
        }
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
        if (members.isEmpty() && drains.isEmpty()) OutputCollectors.remove(key, this)
        else ensureDriver()
    }

    /** One scheduler poll. True ends the driver, once no job is left and no drain runs. */
    private fun poll(): Boolean {
        val now = scheduler.currentTick
        // A job whose CPU is gone, or that finished without leaving (it always leaves,
        // this is the backstop), takes nothing more.
        for (member in members.filter { it.job.allocationMode() == null }) {
            members.remove(member)
            release(member, member.readers)
            if (members.isEmpty()) idleSince = now
        }
        expireDrains(now)
        if (members.isNotEmpty()) {
            collect(now)
            return false
        }
        if (drains.isEmpty()) return true
        drain(now)
        return members.isEmpty() && drains.isEmpty()
    }

    private fun collect(now: Long) {
        // Just after a save loads, jobs of other CPUs on this block may not have rejoined
        // yet and their copies are in it too. Until the grace ends only guaranteed copies
        // leave: no optional ones (a bonus copy of the main output is the same item) and
        // no headroom.
        val cautious = members.any { it.cautiousUntil > now }
        val headroom = if (cautious) 0L else SURPLUS_HEADROOM
        var foundAny = false
        for ((readerKey, reader) in readers) {
            val eligible = ArrayList<ProcessingJob>()
            val modes = ArrayList<OutputAllocation.Mode>()
            for (member in members) {
                if (readerKey !in member.readers) continue
                val mode = member.job.allocationMode() ?: continue
                eligible += member.job
                modes += mode
            }
            if (eligible.isEmpty()) continue
            val types = LinkedHashSet<BufferKey.Key>()
            for (job in eligible) types += job.outputTypes().keys
            var storage: ItemStorageHandle? = null
            for (type in types) {
                // Demands are read fresh for each type and reader, after what earlier
                // readers handed over this poll.
                val demands = eligible.mapIndexed { i, job ->
                    OutputAllocation.Demand(modes[i], job.requiredLeft(type), if (cautious) 0L else job.optionalLeft(type))
                }
                // Only types some job is still owed or may still take, the headroom rides on those.
                if (demands.none { it.required > 0L || (it.mode == OutputAllocation.Mode.LIVE && it.optional > 0L) }) continue
                val want = OutputAllocation.want(demands, headroom)
                if (want <= 0L) continue
                val source = storage ?: reader.getter.getStorage() ?: break
                storage = source
                val found = extract(source, type, want)
                val total = found.sumOf { it.count.toLong() }
                if (total <= 0L) continue
                foundAny = true
                distribute(found, source, OutputAllocation.allocate(total, demands), eligible, demands)
            }
        }
        if (foundAny) {
            maxGapTicks = maxOf(maxGapTicks, now - lastFindTick)
            lastFindTick = now
        }
    }

    private fun extract(storage: ItemStorageHandle, type: BufferKey.Key, want: Long): List<ItemStack> =
        try {
            PlatformServices.storage.extractStacksByPredicate(storage, filterFor(type), want).filter { !it.isEmpty }
        } catch (e: Exception) {
            logger.debug("collector {}: extract failed", key, e)
            emptyList()
        }

    /** Hand the haul out by [plan]: each job's guaranteed share into its buffer, optional
     *  shares and the surplus to network storage. */
    private fun distribute(
        found: List<ItemStack>,
        source: ItemStorageHandle,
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
        for (stack in found) {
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

    /** Drop drains past their lifetime or whose CPU is gone. Their clocks run while jobs
     *  wait too, those jobs take the machine's outputs in the meantime. */
    private fun expireDrains(now: Long) {
        val it = drains.iterator()
        while (it.hasNext()) {
            val d = it.next()
            if (now - d.since >= DRAIN_MAX_TICKS || d.router.cpuRemoved) {
                it.remove()
                release(d, d.readers)
            }
        }
    }

    private fun endDrain(d: Drain) {
        drains.remove(d)
        release(d, d.readers)
    }

    /** With no job waiting: move late copies of each drain's output types into its
     *  network until the machine has been quiet for its own pace. Nothing leaves the
     *  machine before storage has shown room for it, and a full network ends that drain
     *  with the tail still in the machine. */
    private fun drain(now: Long) {
        for (d in drains.filter { now - maxOf(it.lastFind, idleSince) >= quietTicks }) endDrain(d)
        if (drains.isEmpty() || now - lastDrainPoll < DRAIN_POLL_INTERVAL) return
        lastDrainPoll = now
        for (d in drains.toList()) {
            if (!drainOnce(d, now)) endDrain(d)
        }
    }

    /** One look for [d]. False ends it. */
    private fun drainOnce(d: Drain, now: Long): Boolean {
        for (type in d.types.keys) {
            val filter = filterFor(type)
            for (readerKey in d.readers) {
                val budget = DRAIN_MAX_PER_TYPE - (d.taken[type] ?: 0L)
                if (budget <= 0L) break
                val storage = readers[readerKey]?.getter?.getStorage() ?: continue
                val probe = try {
                    PlatformServices.storage.peekStack(storage, filter, null)
                } catch (_: Exception) { null } ?: continue
                val room = d.router.roomInStorage(probe, budget)
                if (room <= 0L) return false
                val stacks = try {
                    PlatformServices.storage.extractStacksByPredicate(storage, filter, room)
                } catch (_: Exception) { emptyList() }
                for (stack in stacks) {
                    if (stack.isEmpty) continue
                    d.lastFind = now
                    d.taken.merge(type, stack.count.toLong(), Long::plus)
                    val left = stack.count - d.router.insertIntoNetwork(stack)
                    if (left > 0) {
                        // The room seen a moment ago is gone. Back into the machine, and only a
                        // machine that refuses its own output leaves the rest in the buffer,
                        // which the idle CPU drains once storage has room again.
                        val back = stack.copyWithCount(left)
                        val returned = try {
                            PlatformServices.storage.insertItemStack(storage, back)
                        } catch (_: Exception) { 0 }
                        if (returned < left) d.router.forceIntoBuffer(back.copyWithCount(left - returned))
                        return false
                    }
                }
            }
        }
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
    fun join(job: ProcessingJob, scheduler: SchedulerImpl, readers: List<Reader>, resumed: Boolean): List<OutputCollector> {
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
            collector.join(job, list, resumed)
            collector
        }
    }

    fun remove(key: Any, collector: OutputCollector) {
        if (byMachine[key] === collector) byMachine.remove(key)
    }

    /** Forget every collector, with the scheduler their drivers ran on. */
    fun clear() = byMachine.clear()
}
