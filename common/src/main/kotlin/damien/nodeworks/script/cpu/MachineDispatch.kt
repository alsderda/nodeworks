package damien.nodeworks.script.cpu

/**
 * The policy a Processing Handler call follows to share its batches over the machines
 * behind its input cards. Nodeworks owns the dispatch itself (whole batches, room
 * probes, card priorities, rollback and recovery), a policy only picks between the
 * orders it supports. Every Nodeworks Handler uses [DEFAULT], an add-on Handler can
 * answer with another through
 * [damien.nodeworks.block.entity.ProcessingHandlerBlockEntity.machineDispatch].
 *
 * [spread]: share a call's batches out so every machine's total levels (40 batches
 * on eight furnaces, five apiece). False fills one machine before the next gets any,
 * and never waits for busy peers.
 *
 * [idleFirst]: within one card priority, machines no job is running in come first,
 * so two recipes run in two machines instead of queueing in one.
 */
data class MachineDispatch(val spread: Boolean, val idleFirst: Boolean) {
    companion object {
        /** Even spread in card order, the safe default for every bank. */
        @JvmField val DEFAULT = MachineDispatch(spread = true, idleFirst = false)
        /** One machine at a time, idle machines first, for machines that run a large batch at once. */
        @JvmField val FILL_IDLE_FIRST = MachineDispatch(spread = false, idleFirst = true)
    }
}
