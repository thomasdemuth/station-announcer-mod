package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * A run of thin panels AT THE FAR EDGE of the block, facing the placer (el
 * windscreen walls, el platform railings). FACING is the placer's look
 * reversed. Runs merge along {@code facing.rotateYClockwise()} with
 * LEFT/RIGHT (left post always, closing right post at run ends); a run built
 * from the far side flips to match an existing run in the same plane
 * ({@link #planeFacing}); CORNER_LEFT/RIGHT draw a return along a side edge
 * when the block in front belongs to a perpendicular run of the same family.
 */
public abstract class EdgeRunBlock extends FacingDecorBlock {
    public static final BooleanProperty LEFT = BooleanProperty.of("left");
    public static final BooleanProperty RIGHT = BooleanProperty.of("right");
    /**
     * Convex corners. Panels sit on the NEAR side of the cell outside the
     * platform, so two perpendicular runs meet at the platform's corner
     * point with no corner cell: CORNER_RIGHT means the perpendicular run's
     * end cell is diagonally ahead-right, and this cell drops its right post
     * (the other run's left post stands there). (The mirror case drew nothing,
     * so it has no property: a {@code corner_left} in an old save is ignored.)
     */
    public static final BooleanProperty CORNER_RIGHT = BooleanProperty.of("corner_right");
    /**
     * The bottom course of a run that stands against a PLATFORM SLAB: nothing of
     * this family below, and the block under the platform-side cell shows us a
     * full face. Only then do the posts continue down and bolt to the slab's
     * edge - a wall on a mezzanine floor, a stair house or the street has no
     * slab to bolt to and draws no bracket.
     */
    public static final BooleanProperty BOTTOM = BooleanProperty.of("bottom");
    /**
     * A block placed IN the diagonal cell outside a convex platform corner:
     * the perpendicular run stands in FRONT of it (toward facing). Such a cell
     * draws nothing but a corner post at the corner point (right or left side
     * per the perpendicular run's facing) - its panel would otherwise sit a
     * whole block off the platform edge line.
     */
    public enum Corner implements net.minecraft.util.StringIdentifiable {
        NONE("none"), LEFT("left"), RIGHT("right");

        private final String name;

        Corner(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    public static final net.minecraft.state.property.EnumProperty<Corner> CORNER_CELL =
            net.minecraft.state.property.EnumProperty.of("corner_cell", Corner.class);
    /**
     * Concave (inner) platform corner: the cell BEHIND this one holds a
     * perpendicular run whose panel line meets ours here, so this cell draws
     * a second panel along that side edge (a return) to close the corner -
     * on the left or the right (never both: the run behind faces one way).
     * Saves from before 2026-10-29 had two booleans {@code inner_left} /
     * {@code inner_right}; {@link com.stationannouncer.LegacyStates} converts them.
     */
    public static final net.minecraft.state.property.EnumProperty<Corner> INNER =
            net.minecraft.state.property.EnumProperty.of("inner", Corner.class);

    public EdgeRunBlock(Settings settings, net.minecraft.util.shape.VoxelShape northShape) {
        super(settings, northShape);
        BlockState state = with(getDefaultState(), LEFT, false);
        setDefaultState((state.contains(INNER) ? state.with(INNER, Corner.NONE) : state)
                .with(RIGHT, false).with(CORNER_RIGHT, false).with(BOTTOM, true).with(CORNER_CELL, Corner.NONE));
    }

    /**
     * Only properties a model draws are block-state properties: every state
     * costs memory and boot time whether it ever occurs or not. LEFT is drawn
     * by the sign courses only (the board's run end; every course draws its
     * left post regardless), INNER by every course but the doorway.
     * Called from the Block constructor (before any field is set): answer
     * with constants. A property dropped here is ignored when an old save
     * names it.
     */
    protected boolean drawsLeft() {
        return false;
    }

    protected boolean drawsInnerCorners() {
        return true;
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(RIGHT, CORNER_RIGHT, BOTTOM, CORNER_CELL);
        if (drawsLeft()) {
            builder.add(LEFT);
        }
        if (drawsInnerCorners()) {
            builder.add(INNER);
        }
    }

    /** {@code state.with} for a property this block may not have. */
    private static BlockState with(BlockState state, BooleanProperty property, boolean value) {
        return state.contains(property) ? state.with(property, value) : state;
    }

    /** Same family (any course/kind of this run type) - the only thing a run joins. */
    protected abstract boolean sameFamily(BlockState state);

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        BlockState state = super.getPlacementState(context);
        if (state == null) {
            return null;
        }
        state = state.with(FACING, planeFacing(state.get(FACING), context.getWorld(), context.getBlockPos()));
        return withConnections(state, context.getWorld(), context.getBlockPos());
    }

    private Direction planeFacing(Direction facing, WorldAccess world, BlockPos pos) {
        Direction reverse = facing.getOpposite();
        Direction right = facing.rotateYClockwise();
        for (BlockPos neighbor : new BlockPos[]{pos.offset(right), pos.offset(right.getOpposite()),
                                                pos.up(), pos.down()}) {
            BlockState state = world.getBlockState(neighbor);
            if (sameFamily(state) && state.get(FACING) == reverse) {
                return reverse;
            }
        }
        return facing;
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return withConnections(state, world, pos);
    }

    /**
     * A run continues into ANY edge-run block with the same facing (a wall
     * course into a railing and back), so the junction shows one post - the
     * neighbour's left post - rather than two side by side.
     */
    private static boolean joins(WorldAccess world, BlockPos pos, Direction facing) {
        BlockState neighbor = world.getBlockState(pos);
        return neighbor.getBlock() instanceof EdgeRunBlock && neighbor.get(FACING) == facing;
    }

    /** Extra per-family properties (e.g. the railing's lamp post); called from withConnections. */
    protected BlockState withExtras(BlockState state, WorldAccess world, BlockPos pos) {
        return state;
    }

    protected BlockState withConnections(BlockState state, WorldAccess world, BlockPos pos) {
        Direction facing = state.get(FACING);
        Direction right = facing.rotateYClockwise();
        Direction left = right.getOpposite();
        // Convex platform corner: the perpendicular run's last cell sits
        // diagonally ahead of our run end; the two panels meet at a point.
        BlockState atRight = world.getBlockState(pos.offset(right).offset(facing));
        // CORNER_RIGHT now means "extend the right post across the corner
        // square"; with a family block in the diagonal cell that cell's own
        // corner post fills the square instead
        boolean cornerRight = sameFamily(atRight) && atRight.get(FACING) == left
                && !sameFamily(world.getBlockState(pos.offset(right)));
        BlockState behind = world.getBlockState(pos.offset(facing.getOpposite()));
        boolean innerLeft = sameFamily(behind) && behind.get(FACING) == left;
        boolean innerRight = sameFamily(behind) && behind.get(FACING) == right;
        BlockState front = world.getBlockState(pos.offset(facing));
        Corner cornerCell = Corner.NONE;
        if (sameFamily(front)) {
            if (front.get(FACING) == right) {
                cornerCell = Corner.RIGHT;
            } else if (front.get(FACING) == left) {
                cornerCell = Corner.LEFT;
            }
        }
        BlockState sides = with(state, LEFT, joins(world, pos.offset(left), facing));
        if (sides.contains(INNER)) {
            sides = sides.with(INNER, innerLeft ? Corner.LEFT : innerRight ? Corner.RIGHT : Corner.NONE);
        }
        return withExtras(sides.with(RIGHT, joins(world, pos.offset(right), facing))
                .with(CORNER_RIGHT, cornerRight)
                .with(CORNER_CELL, cornerCell)
                .with(BOTTOM, boltsToSlab(world, pos, facing)), world, pos);
    }

    /**
     * The bracket depends on the slab DIAGONALLY below (one toward the platform,
     * one down), which is not a vanilla neighbour of the course - so floor blocks
     * call this when they appear or go (a stair well dug through a finished
     * platform would otherwise leave brackets bolted to nothing).
     */
    public static void refreshBrackets(net.minecraft.world.World world, BlockPos slab) {
        if (world.isClient) {
            return;
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos at = slab.up().offset(d);
            BlockState state = world.getBlockState(at);
            if (state.getBlock() instanceof EdgeRunBlock block && state.get(FACING) == d.getOpposite()) {
                BlockState fresh = block.withConnections(state, world, at);
                if (fresh != state) {
                    world.setBlockState(at, fresh, net.minecraft.block.Block.NOTIFY_LISTENERS);
                }
            }
        }
    }

    /** FACING points at the platform; the slab whose edge face the bracket bolts to is one down from there. */
    private boolean boltsToSlab(WorldAccess world, BlockPos pos, Direction facing) {
        if (sameFamily(world.getBlockState(pos.down()))) {
            return false;
        }
        BlockPos slab = pos.offset(facing).down();
        return world.getBlockState(slab).isSideSolidFullSquare(world, slab, facing.getOpposite());
    }

    /** /fill, pastes and creator tools never call getPlacementState: settle from the neighbours. */
    @Override
    public void onBlockAdded(BlockState state, net.minecraft.world.World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        com.stationannouncer.block.SelfSettle.settle(state, world, pos, Direction.DOWN);
    }
}
