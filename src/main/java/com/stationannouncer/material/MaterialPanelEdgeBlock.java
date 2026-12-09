package com.stationannouncer.material;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.Waterloggable;
import net.minecraft.block.enums.StairShape;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.ai.pathing.NavigationType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import net.minecraft.world.WorldView;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * A thin (2 px) full-height panel in any full block's texture, flush against one
 * side of its cell. {@link #FACING} is the side it sits on; {@link #SHAPE} turns
 * corners like stairs do:
 * <ul>
 *   <li>{@code straight}: the wall on FACING's side;</li>
 *   <li>{@code inner_left / inner_right}: that wall plus a second one on the
 *       left / right side of the cell (an L: the corner of a room, or the stub
 *       of a T);</li>
 *   <li>{@code outer_left / outer_right}: only the 2 × 2 px post in that corner
 *       of the cell (two runs that pass each other diagonally meet in it: the
 *       corner of cladding around a pillar).</li>
 * </ul>
 * Left / right are as seen looking toward FACING (north: left = west).
 *
 * <p>Placement (as the vertical slab): clicked against a wall face it sits
 * against that block; clicked on a floor / ceiling it goes to the nearest edge
 * of the cell. The shape is then taken from the edge panels around it
 * ({@link #autoShape}) and the STRAIGHT edge panels beside it are re-shaped the
 * same way. A second edge panel placed on another side of a cell that holds a
 * straight one makes the corner in that cell (it keeps the first one's
 * texture). Shapes never change by themselves afterwards, except that a corner
 * post goes back to a straight wall when the panel it turned for is removed.
 * The MTR brush steps through the five shapes (vanilla skips a block's use while
 * sneaking with an item, so there is no sneak gesture).</p>
 *
 * <p>4 facings × 5 shapes × waterlogged × 64 slots = 2,560 states.</p>
 */
public class MaterialPanelEdgeBlock extends Block implements MaterialBlock, Waterloggable {
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<StairShape> SHAPE = Properties.STAIR_SHAPE;
    public static final BooleanProperty WATERLOGGED = Properties.WATERLOGGED;
    private static final StairShape[] SHAPE_VALUES = StairShape.values();
    /** [facing.getHorizontal()][shape.ordinal()] */
    private static final VoxelShape[][] SHAPES = new VoxelShape[4][SHAPE_VALUES.length];

    static {
        for (Direction facing : Direction.Type.HORIZONTAL) {
            for (StairShape shape : SHAPE_VALUES) {
                VoxelShape union = VoxelShapes.empty();
                for (int[] b : PanelShapes.boxes(shape)) {
                    int[] r = PanelShapes.turn(b, facing);
                    union = VoxelShapes.union(union, Block.createCuboidShape(r[0], 0, r[1], r[2], 16, r[3]));
                }
                SHAPES[facing.getHorizontal()][shape.ordinal()] = union.simplify();
            }
        }
    }

    public MaterialPanelEdgeBlock(Settings settings) {
        super(settings);
        setDefaultState(MaterialPalette.withSlot(getDefaultState(), 0)
                .with(FACING, Direction.NORTH).with(SHAPE, StairShape.STRAIGHT).with(WATERLOGGED, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, SHAPE, WATERLOGGED, MaterialPalette.MAT_HI, MaterialPalette.MAT_LO);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return SHAPES[state.get(FACING).getHorizontal()][state.get(SHAPE).ordinal()];
    }

    @Override
    public boolean hasSidedTransparency(BlockState state) {
        return true;
    }

    @Override
    public boolean canPathfindThrough(BlockState state, BlockView world, BlockPos pos, NavigationType type) {
        return false;
    }

    // ------------------------------------------------------------- shapes

    private static Direction left(Direction facing) {
        return facing.rotateYCounterclockwise();
    }

    /** Whether {@code state} is an edge panel with a full wall on {@code side} of its cell. */
    public static boolean hasWall(BlockState state, Direction side) {
        if (!(state.getBlock() instanceof MaterialPanelEdgeBlock)) {
            return false;
        }
        Direction facing = state.get(FACING);
        return switch (state.get(SHAPE)) {
            case STRAIGHT -> side == facing;
            case INNER_LEFT -> side == facing || side == left(facing);
            case INNER_RIGHT -> side == facing || side == left(facing).getOpposite();
            default -> false; // a corner post is no wall
        };
    }

    /**
     * The shape a panel on {@code facing}'s side of {@code pos} takes from the
     * edge panels around it. Stairs' rule, in walls:
     * <ul>
     *   <li>the cell IN FRONT (beyond the panel) has a wall on a side square to
     *       ours, and our wall does not carry on past it the other way → we are
     *       only the corner post those two runs meet in (outer);</li>
     *   <li>the cell BEHIND has a wall on a side square to ours → that wall ends
     *       14 px short of ours; we add the return wall on that side (inner).
     *       Unlike stairs this also holds in the middle of a run: a T.</li>
     * </ul>
     */
    public static StairShape autoShape(BlockView world, BlockPos pos, Direction facing) {
        Direction left = left(facing);
        Direction right = left.getOpposite();
        BlockState front = world.getBlockState(pos.offset(facing));
        for (Direction side : new Direction[]{left, right}) {
            if (hasWall(front, side) && !hasWall(world.getBlockState(pos.offset(side.getOpposite())), facing)) {
                return side == left ? StairShape.OUTER_LEFT : StairShape.OUTER_RIGHT;
            }
        }
        BlockState behind = world.getBlockState(pos.offset(facing.getOpposite()));
        if (hasWall(behind, left)) {
            return StairShape.INNER_LEFT;
        }
        if (hasWall(behind, right)) {
            return StairShape.INNER_RIGHT;
        }
        return StairShape.STRAIGHT;
    }

    // ---------------------------------------------------------- placement

    /** The cell side a fresh panel goes to (vertical slab rule). */
    private static Direction sideFor(ItemPlacementContext context) {
        Direction side = context.getSide();
        if (side.getAxis().isHorizontal()) {
            return side.getOpposite(); // against the block that was clicked
        }
        BlockPos pos = context.getBlockPos();
        Vec3d hit = context.getHitPos();
        double dx = hit.x - pos.getX() - 0.5;
        double dz = hit.z - pos.getZ() - 0.5;
        if (Math.max(Math.abs(dx), Math.abs(dz)) < 0.15) {
            return context.getHorizontalPlayerFacing();
        }
        if (Math.abs(dx) > Math.abs(dz)) {
            return dx > 0 ? Direction.EAST : Direction.WEST;
        }
        return dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    /**
     * The corner a second panel makes in a cell that holds the straight panel
     * {@code existing}; null = it does not fit there (same or opposite side, or
     * the cell is already a corner).
     */
    @Nullable
    private static StairShape cornerFor(BlockState existing, ItemPlacementContext context) {
        if (existing.get(SHAPE) != StairShape.STRAIGHT) {
            return null;
        }
        Direction facing = existing.get(FACING);
        Direction left = left(facing);
        Direction target;
        if (context.canReplaceExisting()) {
            // The panel itself was clicked: only its inner face, within 4 px of an end, means "turn here";
            // anywhere else the click places a panel in the next cell as usual.
            if (context.getSide() != facing.getOpposite()) {
                return null;
            }
            BlockPos pos = context.getBlockPos();
            Vec3d hit = context.getHitPos();
            double along = (hit.x - pos.getX() - 0.5) * left.getOffsetX() + (hit.z - pos.getZ() - 0.5) * left.getOffsetZ();
            if (Math.abs(along) < 0.25) {
                return null;
            }
            target = along > 0 ? left : left.getOpposite();
        } else {
            target = sideFor(context);
        }
        if (target == left) {
            return StairShape.INNER_LEFT;
        }
        return target == left.getOpposite() ? StairShape.INNER_RIGHT : null;
    }

    @Override
    public boolean canReplace(BlockState state, ItemPlacementContext context) {
        return context.getStack().isOf(asItem()) && cornerFor(state, context) != null;
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        BlockState existing = world.getBlockState(pos);
        if (existing.isOf(this)) {
            StairShape corner = cornerFor(existing, context);
            return corner == null ? null : existing.with(SHAPE, corner); // keeps the first panel's texture
        }
        Direction facing = sideFor(context);
        boolean water = world.getFluidState(pos).getFluid() == Fluids.WATER;
        return MaterialBlock.withPlacedMaterial(getDefaultState().with(FACING, facing)
                .with(SHAPE, autoShape(world, pos, facing)).with(WATERLOGGED, water), context);
    }

    @Override
    public void onPlaced(World world, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack itemStack) {
        super.onPlaced(world, pos, state, placer, itemStack);
        if (world.isClient) {
            return;
        }
        // The straight panels beside the new one turn their corner / grow their T stub.
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos at = pos.offset(direction);
            BlockState neighbour = world.getBlockState(at);
            if (neighbour.isOf(this) && neighbour.get(SHAPE) == StairShape.STRAIGHT) {
                StairShape shape = autoShape(world, at, neighbour.get(FACING));
                if (shape != StairShape.STRAIGHT) {
                    world.setBlockState(at, neighbour.with(SHAPE, shape), Block.NOTIFY_ALL);
                }
            }
        }
    }

    @Override
    public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        super.onStateReplaced(state, world, pos, newState, moved);
        if (world.isClient || newState.isOf(this)) {
            return;
        }
        // A corner post beside the removed panel has nothing left to turn for: back to a straight wall.
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos at = pos.offset(direction);
            BlockState neighbour = world.getBlockState(at);
            if (!neighbour.isOf(this)) {
                continue;
            }
            StairShape shape = neighbour.get(SHAPE);
            if ((shape == StairShape.OUTER_LEFT || shape == StairShape.OUTER_RIGHT)
                    && autoShape(world, at, neighbour.get(FACING)) == StairShape.STRAIGHT) {
                world.setBlockState(at, neighbour.with(SHAPE, StairShape.STRAIGHT), Block.NOTIFY_ALL);
            }
        }
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!MaterialBlock.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (!world.isClient) {
            StairShape next = SHAPE_VALUES[(state.get(SHAPE).ordinal() + 1) % SHAPE_VALUES.length];
            world.setBlockState(pos, state.with(SHAPE, next), Block.NOTIFY_ALL);
            player.sendMessage(Text.translatable("msg.station_announcer.material.panel_shape." + next.asString()), true);
        }
        return ActionResult.success(world.isClient);
    }

    // ------------------------------------------------------------- state

    @Override
    public FluidState getFluidState(BlockState state) {
        return state.get(WATERLOGGED) ? Fluids.WATER.getStill(false) : super.getFluidState(state);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (state.get(WATERLOGGED)) {
            world.scheduleFluidTick(pos, Fluids.WATER, Fluids.WATER.getTickRate(world));
        }
        return super.getStateForNeighborUpdate(state, direction, neighborState, world, pos, neighborPos);
    }

    @Override
    public BlockState rotate(BlockState state, BlockRotation rotation) {
        return state.with(FACING, rotation.rotate(state.get(FACING)));
    }

    /** A mirror keeps the wall on its (mirrored) side and swaps left and right. */
    @Override
    public BlockState mirror(BlockState state, BlockMirror mirror) {
        if (mirror == BlockMirror.NONE) {
            return state;
        }
        StairShape swapped = switch (state.get(SHAPE)) {
            case INNER_LEFT -> StairShape.INNER_RIGHT;
            case INNER_RIGHT -> StairShape.INNER_LEFT;
            case OUTER_LEFT -> StairShape.OUTER_RIGHT;
            case OUTER_RIGHT -> StairShape.OUTER_LEFT;
            default -> StairShape.STRAIGHT;
        };
        return state.with(FACING, mirror.apply(state.get(FACING))).with(SHAPE, swapped);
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
    public BlockState onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        MaterialBlocks.clientRemesh(world, pos);
        return super.onBreak(world, pos, state, player);
    }
}
