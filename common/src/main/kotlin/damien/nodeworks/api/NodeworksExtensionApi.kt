package damien.nodeworks.api

/**
 * Marks a Nodeworks build that carries the extension points add-ons such as Advanced
 * Nodes build on. Upstream Nodeworks can share this build's version number, so an
 * add-on checks for this class and [VERSION] rather than the mod version.
 *
 * Version 1:
 *  - [damien.nodeworks.block.entity.ProcessingHandlerBlockEntity.derivedSetNames] and
 *    [damien.nodeworks.block.entity.ProcessingHandlerBlockEntity.derivedClaimNote], rule-picked
 *    sets that a name binding outranks, indexed by
 *    [damien.nodeworks.script.cpu.BlockHandlerRegistry].
 *  - [damien.nodeworks.block.entity.ProcessingHandlerBlockEntity.machineDispatch], the
 *    [damien.nodeworks.script.cpu.MachineDispatch] policy of a Handler's calls.
 *  - [damien.nodeworks.script.cpu.CpuSelection.setOrder], the order eligible CPUs are tried in.
 *  - Open, type-taking constructors on Processing Storage, the Multi-Processing Handler
 *    and their blocks, and an open Processing Set item whose editor keeps custom data
 *    keys it doesn't own.
 *  - [damien.nodeworks.block.entity.MultiProcessingHandlerBlockEntity] keeps the legacy
 *    `tagMode`, `recipeTag` and `distributed` keys of earlier fork builds untouched.
 */
object NodeworksExtensionApi {
    const val VERSION: Int = 1
}
