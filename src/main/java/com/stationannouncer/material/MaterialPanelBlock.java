package com.stationannouncer.material;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.PaneBlock;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.state.StateManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;

import java.util.List;

/**
 * A thin panel in any full block's texture, standing on the cell's centre line:
 * vanilla {@link PaneBlock} for every behaviour (2 px thick, joins other panes,
 * iron bars, walls and solid faces on its four sides; alone it is a post;
 * waterloggable) plus a {@link MaterialPalette} slot. Being a {@code PaneBlock},
 * vanilla panes, bars and walls join it too.
 *
 * <p>16 connection combinations × waterlogged × 64 slots = 2,048 states. The
 * shape tables of {@code HorizontalConnectingBlock} are indexed from the four
 * connection properties of ANY state (not built from the default state like
 * {@code WallBlock}'s), so the extra slot properties need no twin lookup.</p>
 *
 * <p>Unlike a glass pane it is opaque material by default, so faces are culled by
 * shape (vanilla's rule for opaque neighbours) instead of pane-against-pane by
 * block id: a post under a long panel keeps its top drawn only where needed.</p>
 */
public class MaterialPanelBlock extends PaneBlock implements MaterialBlock {
    public MaterialPanelBlock(Settings settings) {
        super(settings);
        setDefaultState(MaterialPalette.withSlot(getDefaultState(), 0));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(MaterialPalette.MAT_HI, MaterialPalette.MAT_LO);
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        return MaterialBlock.withPlacedMaterial(super.getPlacementState(context), context);
    }

    /** No id-based hiding (PaneBlock hides every face between two panes of one block): shapes decide. */
    @Override
    public boolean isSideInvisible(BlockState state, BlockState stateFrom, Direction direction) {
        return false;
    }

    @Override
    public boolean hasSidedTransparency(BlockState state) {
        return true;
    }

    @Override
    public List<ItemStack> getDroppedStacks(BlockState state, LootContextParameterSet.Builder builder) {
        return List.of(stackFor(this, state, builder.getWorld()));
    }

    @Override
    public ItemStack getPickStack(WorldView world, BlockPos pos, BlockState state) {
        return stackFor(this, state, world instanceof World w ? w : null);
    }

    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, net.minecraft.entity.player.PlayerEntity player) {
        MaterialBlocks.clientRemesh(world, pos);
        return super.onBreak(world, pos, state, player);
    }
}
