package dev.xantha.vss.networking.server.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import java.util.List;
import net.minecraft.core.IdMapper;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ColumnRegistryIdentityTest {
    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }

    @Test void theSameBlocksInTheSameOrderAreTheSame() {
        assertEquals(identity(Blocks.STONE, Blocks.OAK_LOG), identity(Blocks.STONE, Blocks.OAK_LOG));
        assertEquals(ColumnRegistryIdentity.of(ColumnFilterFixtures.registries()),
                ColumnRegistryIdentity.of(ColumnFilterFixtures.registries()));
    }

    @Test void anAddedRemovedOrMovedBlockChangesIt() {
        long original = identity(Blocks.STONE, Blocks.OAK_LOG);
        assertNotEquals(original, identity(Blocks.OAK_LOG, Blocks.STONE));
        assertNotEquals(original, identity(Blocks.STONE));
        assertNotEquals(original, identity(Blocks.STONE, Blocks.OAK_LOG, Blocks.DIRT));
        assertNotEquals(original, identity(Blocks.STONE, Blocks.BIRCH_LOG));
    }

    @Test void anotherPropertyOrValueChangesItWithTheSameNumberOfStates() {
        long original = identity(block(BlockStateProperties.LIT));
        assertEquals(original, identity(block(BlockStateProperties.LIT)));
        assertNotEquals(original, identity(block(BlockStateProperties.POWERED)));
        assertNotEquals(identity(block(IntegerProperty.create("age", 0, 1))),
                identity(block(IntegerProperty.create("age", 1, 2))));
    }

    private static long identity(Block... blocks) {
        var ids = new IdMapper<BlockState>();
        for (Block block : blocks) block.getStateDefinition().getPossibleStates().forEach(ids::add);
        return ColumnRegistryIdentity.of(List.of(blocks), ids, ColumnFilterFixtures.biomes());
    }

    private static Block block(Property<?> property) {
        Block block = mock(Block.class);
        var definition = new StateDefinition.Builder<Block, BlockState>(Blocks.STONE).add(property)
                .create(Block::defaultBlockState, BlockState::new);
        when(block.getStateDefinition()).thenReturn(definition);
        return block;
    }
}
