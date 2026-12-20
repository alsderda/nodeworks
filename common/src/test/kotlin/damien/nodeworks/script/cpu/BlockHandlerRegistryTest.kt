package damien.nodeworks.script.cpu

import net.minecraft.core.BlockPos
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.UUID

/** Name bindings and rule-picked (derived) claims, the split add-ons build on. */
class BlockHandlerRegistryTest {
    private val net = UUID(0, 1)
    private val other = UUID(0, 2)
    private val a = BlockPos(1, 0, 0)
    private val b = BlockPos(2, 0, 0)

    @AfterEach
    fun reset() = BlockHandlerRegistry.reset()

    @Test
    fun `a name binding wins over a rule-picked claim`() {
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), a)
        BlockHandlerRegistry.register(net, "smelt", b)
        assertEquals(b, BlockHandlerRegistry.find(net, "smelt"))
        assertEquals(b, BlockHandlerRegistry.findBound(net, "smelt"))
        assertEquals(a, BlockHandlerRegistry.findDerived(net, "smelt"))
        assertEquals(mapOf("smelt" to b), BlockHandlerRegistry.handlersOnNetwork(net))
    }

    @Test
    fun `the first rule to pick a set keeps it`() {
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), a)
        BlockHandlerRegistry.registerDerived(net, listOf("smelt", "blast"), b)
        assertEquals(a, BlockHandlerRegistry.find(net, "smelt"))
        assertEquals(b, BlockHandlerRegistry.find(net, "blast"))
    }

    @Test
    fun `removing a handler frees both kinds of claim`() {
        BlockHandlerRegistry.register(net, "press", a)
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), a)
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), b)
        BlockHandlerRegistry.unregisterByPos(a)
        assertNull(BlockHandlerRegistry.find(net, "press"))
        assertNull(BlockHandlerRegistry.find(net, "smelt"))
        // b's claim was refused while a held it, it comes back on b's next sync.
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), b)
        assertEquals(b, BlockHandlerRegistry.find(net, "smelt"))
    }

    @Test
    fun `claims stay on their own network`() {
        BlockHandlerRegistry.registerDerived(net, listOf("smelt"), a)
        assertNull(BlockHandlerRegistry.find(other, "smelt"))
        assertNull(BlockHandlerRegistry.find(null, "smelt"))
        BlockHandlerRegistry.registerDerived(net, listOf(""), b)
        assertEquals(mapOf("smelt" to a), BlockHandlerRegistry.handlersOnNetwork(net))
    }
}
