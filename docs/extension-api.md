# Extension API (fork only)

This fork exposes a small set of extension points for add-ons such as Advanced Nodes.
Upstream Nodeworks may ship the same version number, so add-ons check for
`damien.nodeworks.api.NodeworksExtensionApi` and its `VERSION`, not the mod version.

## Version 1

- **Rule-picked sets.** A `ProcessingHandlerBlockEntity` can return extra recipe ids from
  `derivedSetNames()`, with a reason from `derivedClaimNote()` that the bind GUI shows.
  `BlockHandlerRegistry` keeps them apart from name bindings:
  - A name binding always wins.
  - Among rules, the first Handler to pick a set keeps it.
  - A Lua handler still wins over both at dispatch.
  - Call `BlockHandlerRegistry.syncFromBE(handler)` whenever the set list changes.
- **Machine dispatch.** `ProcessingHandlerBlockEntity.machineDispatch` returns a
  `MachineDispatch`:
  - `DEFAULT` spreads a craft over every machine.
  - `FILL_IDLE_FIRST` fills one machine first and prefers idle ones.
- **CPU order.** `CpuSelection.setOrder(comparator)` changes the order eligible CPUs are
  tried in. Pass `null` to restore the default: largest buffer first. Nodeworks still
  decides which CPUs are eligible.
- **Open classes.** Add-ons can subclass these and register their own blocks:
  - `ProcessingStorageBlockEntity` and `MultiProcessingHandlerBlockEntity`, both with
    type-taking constructors
  - `ProcessingStorageBlock` and `MultiProcessingHandlerBlock`
  - the `ProcessingSet` item

  Every fork check uses `is`, so subclasses are discovered, clustered and broadcast like
  the originals.
- **Foreign set data.** Editing a Processing Set's recipe keeps custom-data keys the
  recipe doesn't own, such as an add-on's `recipeTag`.

## Settings from earlier fork builds

Earlier builds of this fork had recipe tags, a Tags mode and a Distributed toggle on the
Multi-Processing Handler. Those features moved to the Advanced Nodes add-on. This build
keeps their saved data:

- **Multi-Processing Handler `tagMode`, `recipeTag` and `distributed` keys.** They are
  read and written back unchanged.
  - A Handler saved in Tags mode stays **idle**: it handles nothing until you tick a
    recipe, and the counter in its GUI says so.
  - Its ticked recipes are kept. The Diagnostic Tool shows the old tag.
  - A Distributed-off Handler spreads batches as usual until it is upgraded.
- **Processing Sets with a `recipeTag` key.** They keep the key and work as untagged
  sets. Their tooltip shows the old tag when Advanced Nodes is installed.

With Advanced Nodes installed, its Advanced Upgrade Kit turns such blocks into the
Advanced versions with these settings restored.

## Publishing the fork artifact

```
sh ./gradlew :neoforge:publishToMavenLocal
```

This publishes `damien.nodeworks:nodeworks-fork:<version>` (the shadow jar) to
`~/.m2/repository`, where Advanced Nodes builds against it.
