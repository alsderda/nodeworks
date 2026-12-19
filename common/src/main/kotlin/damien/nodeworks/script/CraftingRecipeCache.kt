package damien.nodeworks.script

import net.minecraft.core.component.DataComponentPatch
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.crafting.CraftingInput
import net.minecraft.world.item.crafting.CraftingRecipe
import net.minecraft.world.item.crafting.RecipeHolder
import net.minecraft.world.item.crafting.RecipeType
import net.minecraft.world.level.Level
import java.lang.ref.WeakReference
import java.util.Optional

/**
 * Remembers which crafting recipe a 3x3 grid matches, for craft planning.
 *
 * `RecipeManager.getRecipeFor` tests the grid against every crafting recipe in the game,
 * thousands in a big modpack, and a craft tree asks it at least once for every Instruction
 * Set step on every plan. An Instruction Set's grid never changes, so the answer only
 * changes when recipes or tags reload. The cache keys on the grid's items, counts and
 * components plus the dimension, and empties itself when the server's recipe manager is
 * replaced (a datapack reload builds a new one), when tags reload and when the server stops.
 */
object CraftingRecipeCache {

    private const val MAX_ENTRIES = 4096

    private data class Slot(val item: Item, val count: Int, val patch: DataComponentPatch)
    private data class Key(val dimension: ResourceKey<Level>, val slots: List<Slot?>)

    /** The recipe manager the entries came from. A different instance means a reload. */
    private var owner: WeakReference<Any>? = null

    private val entries = object : LinkedHashMap<Key, Optional<RecipeHolder<CraftingRecipe>>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Optional<RecipeHolder<CraftingRecipe>>>?): Boolean =
            size > MAX_ENTRIES
    }

    /** The crafting recipe the nine-slot [grid] matches, or null if none does. */
    @Synchronized
    fun find(level: ServerLevel, grid: List<ItemStack>): RecipeHolder<CraftingRecipe>? {
        val rm = level.recipeAccess() ?: return null
        if (owner?.get() !== rm) {
            entries.clear()
            owner = WeakReference(rm)
        }
        val key = Key(level.dimension(), grid.map { if (it.isEmpty) null else Slot(it.item, it.count, it.componentsPatch) })
        entries[key]?.let { return it.orElse(null) }
        val found = rm.getRecipeFor(RecipeType.CRAFTING, CraftingInput.of(3, 3, grid), level)
        entries[key] = found
        return found.orElse(null)
    }

    /** Forget every entry. Called when tags reload and when the server stops. */
    @Synchronized
    fun clear() {
        entries.clear()
        owner = null
    }
}
