# Saved data from earlier fork builds

Earlier builds of this fork had recipe tags on Processing Sets, a Tags mode and a
Distributed toggle on the Multi-Processing Handler. This build doesn't have those
features, but it keeps what they saved, so loading a world here never loses it:

- **Multi-Processing Handler `tagMode`, `recipeTag` and `distributed` keys.** They are
  read and written back unchanged.
  - A Handler saved in Tags mode stays **idle**: it handles nothing until you tick a
    recipe, and the counter in its GUI says so. Ticking a recipe leaves Tags mode, the
    old tag itself stays saved.
  - Its ticked recipes are kept. The Diagnostic Tool shows the old tag.
  - A Handler saved with Distributed off shares batches over its machines as usual.
- **Processing Sets with a `recipeTag` key.** They keep the key, also when the recipe
  is edited, and work as untagged sets.
