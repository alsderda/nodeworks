package damien.nodeworks.script.preset

import damien.nodeworks.platform.ResourceKind
import damien.nodeworks.script.CardHandle
import net.minecraft.core.HolderLookup
import net.minecraft.world.item.ItemStack
import org.luaj.vm2.Varargs

/**
 * What a preset moves: an allow list and a deny list of resource filter rules, the
 * same rule language the Storage Card and the chests use. A resource passes when some
 * allow rule matches it, or there are none, and no deny rule matches it. The deny
 * side always wins, whatever order the script added the rules in.
 *
 * Items are matched on the real stack so component rules narrow to the variant.
 * Fluids are matched by id. A rule with a `$item:` or `$fluid:` sigil is skipped for
 * the other kind, a rule without one applies to both.
 */
internal class RuleSet {
    val allow = ArrayList<String>()
    val deny = ArrayList<String>()

    /** Replaces the allow list. Empty means everything, which is also the start state. */
    fun setAllow(rules: List<String>) {
        allow.clear()
        allow.addAll(rules)
    }

    /** Adds to the allow list, or clears it when [rules] is empty, so a script can
     *  reuse a builder. */
    fun filter(rules: List<String>) {
        if (rules.isEmpty()) allow.clear() else allow.addAll(rules)
    }

    /** Adds to the deny list, or clears it when [rules] is empty. */
    fun except(rules: List<String>) {
        if (rules.isEmpty()) deny.clear() else deny.addAll(rules)
    }

    fun matchesStack(stack: ItemStack, registries: HolderLookup.Provider): Boolean =
        (allow.isEmpty() || allow.any { CardHandle.matchesFilter(stack, it, registries) }) &&
            deny.none { CardHandle.matchesFilter(stack, it, registries) }

    fun matchesId(id: String, kind: ResourceKind): Boolean =
        (allow.isEmpty() || allow.any { CardHandle.matchesFilter(id, kind, it) }) &&
            // By id a component rule reads as its bare item, which would deny every
            // variant. Such a rule only ever denies on the stack check.
            deny.none { !hasComponents(it) && CardHandle.matchesFilter(id, kind, it) }

    private fun hasComponents(rule: String): Boolean = rule.indexOf('[') >= 0

    /** The only items [matchesStack] can accept, when every allow rule names one item
     *  (a plain id or an id with components, optionally `$item:`), else null. Counting
     *  can then look at those items alone. Deny rules don't widen it, they are still
     *  applied by [matchesStack] on each stack. */
    fun exactItems(registries: HolderLookup.Provider): Set<net.minecraft.world.item.Item>? {
        exactItemsCache?.let { (rules, items) -> if (rules == allow) return items }
        val items = computeExactItems(registries)
        exactItemsCache = ArrayList(allow) to items
        return items
    }

    /** [exactItems] for the allow list it was worked out for, so a preset running every
     *  second doesn't parse its rules again each time. Items are a static registry. */
    private var exactItemsCache: Pair<List<String>, Set<net.minecraft.world.item.Item>?>? = null

    private fun computeExactItems(registries: HolderLookup.Provider): Set<net.minecraft.world.item.Item>? {
        if (allow.isEmpty()) return null
        val out = HashSet<net.minecraft.world.item.Item>()
        for (rule in allow) {
            var parsed = damien.nodeworks.script.FilterRule.parse(rule, registries)
            if (parsed is damien.nodeworks.script.FilterRule.Kinded) {
                if (parsed.kind != ResourceKind.ITEM) continue
                parsed = parsed.inner
            }
            val itemRule = parsed as? damien.nodeworks.script.FilterRule.Item ?: return null
            // An id the registry doesn't know matches no stack, so it adds no item.
            val id = net.minecraft.resources.Identifier.tryParse(itemRule.itemId) ?: continue
            val item = net.minecraft.core.registries.BuiltInRegistries.ITEM.getOptional(id).orElse(null) ?: continue
            out.add(item)
        }
        return out
    }

    fun stackPredicate(registries: HolderLookup.Provider): (ItemStack) -> Boolean =
        { stack -> matchesStack(stack, registries) }

    /** Id-level check for one kind. For items it is a superset of [matchesStack], good
     *  for narrowing a scan before the stacks are in hand. */
    fun idPredicate(kind: ResourceKind): (String) -> Boolean =
        { id -> matchesId(id, kind) }

    /** False when every allow rule is pinned to the other kind, so a pass over this
     *  kind can be skipped without looking at a single resource. */
    fun mayMatch(kind: ResourceKind): Boolean {
        if (allow.isEmpty()) return true
        val otherSigil = if (kind == ResourceKind.FLUID) "\$item:" else "\$fluid:"
        return allow.any { !it.startsWith(otherSigil) }
    }

    companion object {
        private const val MAX_RULES = 64

        /** Rule strings from Lua call arguments starting at [startIndex]: plain strings,
         *  or tables of strings, in any mix. */
        fun rulesFromArgs(args: Varargs, startIndex: Int): List<String> {
            val out = ArrayList<String>()
            for (i in startIndex..args.narg()) {
                val v = args.arg(i)
                if (v.isnil()) continue
                if (v.istable()) {
                    val table = v.checktable()
                    var k = 1
                    while (true) {
                        val entry = table.get(k)
                        if (entry.isnil()) break
                        out.add(entry.checkjstring())
                        k++
                    }
                } else {
                    out.add(v.checkjstring())
                }
            }
            if (out.size > MAX_RULES) throw org.luaj.vm2.LuaError("at most $MAX_RULES rules per call")
            return out.map { it.trim() }.filter { it.isNotEmpty() }
        }
    }
}
