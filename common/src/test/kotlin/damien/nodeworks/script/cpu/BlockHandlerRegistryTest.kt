package damien.nodeworks.script.cpu

import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.GlobalPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.Level
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID

class BlockHandlerRegistryTest {
    private val pos = BlockPos(10, 64, -3)
    private val overworld = UUID.randomUUID()
    private val nether = UUID.randomUUID()

    @AfterEach
    fun tearDown() = BlockHandlerRegistry.reset()

    @Test
    fun `removing a handler keeps the one at the same coordinates in another dimension`() {
        BlockHandlerRegistry.register(overworld, "smelt", GlobalPos.of(Level.OVERWORLD, pos))
        BlockHandlerRegistry.register(nether, "smelt", GlobalPos.of(Level.NETHER, pos))

        BlockHandlerRegistry.unregisterByPos(GlobalPos.of(Level.NETHER, pos))

        assertNull(BlockHandlerRegistry.find(nether, "smelt"))
        assertEquals(pos, BlockHandlerRegistry.find(overworld, "smelt"))
        assertEquals(mapOf("smelt" to pos), BlockHandlerRegistry.handlersOnNetwork(overworld))
    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun bootstrap() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }
    }
}
