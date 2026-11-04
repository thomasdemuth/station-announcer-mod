package com.stationannouncer.mtr;

import com.stationannouncer.block.FacingDecorBlock;
import com.stationannouncer.mtr.ElSignPoleBlock.Side;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * Pole for the MTA subway signs ({@link MtaSignBlock}), one block for both
 * mounts (Thomas, 2026-10-31): stacked on top of a HANGING sign it is the drop
 * rod up to the ceiling, stacked under a STANDING sign it is the post down to
 * the floor. The shaft is the sign's own 1 px end rod (model x 1.5..2.5 on the
 * left, 13.5..14.5 on the right), so the half sign's rods / posts continue
 * into it without a step, and a full plate simply meets it.
 *
 * <p>SIDE (shared with {@link ElSignPoleBlock}) says which rod(s) this cell
 * carries; a lone sign block has both. FACING and SIDE are ADOPTED from the
 * sign's free run ends or from the pole next to it in the stack, re-read on
 * every vertical neighbour update, so a stack follows its sign when the run
 * grows or shrinks. With nothing to adopt, facing is the sign's own floor /
 * ceiling rule (toward the player) and the side comes from the clicked third.
 * UP / DOWN = a pole or a sign continues the shaft that way; a free top end
 * draws a ceiling flange, a free bottom end a foot plate
 * ({@code tools/gen_sign_assets.py}, "pole").</p>
 */
public class MtaSignPoleBlock extends FacingDecorBlock {
    private static final VoxelShape[][] SHAPES = new VoxelShape[Side.values().length][];

    static {
        VoxelShape left = Block.createCuboidShape(0.5, 0.0, 6.5, 3.5, 16.0, 9.5);
        VoxelShape right = Block.createCuboidShape(12.5, 0.0, 6.5, 15.5, 16.0, 9.5);
        SHAPES[Side.LEFT.ordinal()] = FacingDecorBlock.rotations(left);
        SHAPES[Side.RIGHT.ordinal()] = FacingDecorBlock.rotations(right);
        SHAPES[Side.BOTH.ordinal()] = FacingDecorBlock.rotations(VoxelShapes.union(left, right));
    }

    public MtaSignPoleBlock(Settings settings) {
        super(settings, VoxelShapes.fullCube());
        setDefaultState(getDefaultState().with(ElSignPoleBlock.SIDE, Side.BOTH)
                .with(ElSignPoleBlock.UP, false).with(ElSignPoleBlock.DOWN, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(ElSignPoleBlock.SIDE, ElSignPoleBlock.UP, ElSignPoleBlock.DOWN);
    }

    /** The sign's mount a pole on this side of it continues: above a hanging sign, below a standing one. */
    private static MtaSignBlock.Mount mountFor(Direction towardSign) {
        return towardSign == Direction.UP ? MtaSignBlock.Mount.STANDING : MtaSignBlock.Mount.HANGING;
    }

    /** The sign's rod(s) at its free run ends, or null when {@code state} is no sign of the right mount / a mid-run cell. */
    @Nullable
    private static Side signRods(BlockState state, Direction towardSign) {
        if (!(state.getBlock() instanceof MtaSignBlock) || state.get(MtaSignBlock.MOUNT) != mountFor(towardSign)) {
            return null;
        }
        boolean left = !state.get(MtaSignBlock.LEFT);
        boolean right = !state.get(MtaSignBlock.RIGHT);
        return left && right ? Side.BOTH : left ? Side.LEFT : right ? Side.RIGHT : null;
    }

    /** True when the shaft runs on into {@code neighbor} (the cell in {@code dir}). */
    private static boolean continues(BlockState neighbor, Direction dir) {
        if (neighbor.getBlock() instanceof MtaSignPoleBlock) {
            return true;
        }
        if (dir == Direction.UP && neighbor.getBlock() instanceof MtaSignArmBlock) {
            return true; // the shaft ends under a wall arm: no ceiling flange
        }
        if (!(neighbor.getBlock() instanceof MtaSignBlock sign) || neighbor.get(MtaSignBlock.MOUNT) != mountFor(dir)) {
            return false;
        }
        // a full plate meets the shaft anywhere along the run; a half sign only where its rods are
        return sign.full || signRods(neighbor, dir) != null;
    }

    /** Facing + side taken from the neighbour in {@code dir}, or null when it has nothing to line up with. */
    @Nullable
    private BlockState adopt(BlockState state, BlockState neighbor, Direction dir) {
        if (neighbor.getBlock() instanceof MtaSignPoleBlock) {
            return state.with(FACING, neighbor.get(FACING)).with(ElSignPoleBlock.SIDE, neighbor.get(ElSignPoleBlock.SIDE));
        }
        Side rods = signRods(neighbor, dir);
        return rods == null ? null : state.with(FACING, neighbor.get(FACING)).with(ElSignPoleBlock.SIDE, rods);
    }

    @Nullable
    private BlockState adoptEither(BlockState state, BlockView world, BlockPos pos) {
        BlockState adopted = adopt(state, world.getBlockState(pos.up()), Direction.UP);
        return adopted != null ? adopted : adopt(state, world.getBlockState(pos.down()), Direction.DOWN);
    }

    private static BlockState withConnections(BlockState state, BlockView world, BlockPos pos) {
        return state
                .with(ElSignPoleBlock.UP, continues(world.getBlockState(pos.up()), Direction.UP))
                .with(ElSignPoleBlock.DOWN, continues(world.getBlockState(pos.down()), Direction.DOWN));
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        BlockState state = adoptEither(getDefaultState(), world, pos);
        if (state == null) {
            Direction facing = context.getHorizontalPlayerFacing().getOpposite();
            // model +x is facing.rotateYClockwise() (the sign's RIGHT neighbour)
            Direction right = facing.rotateYClockwise();
            Vec3d hit = context.getHitPos().subtract(Vec3d.ofBottomCenter(pos));
            double along = hit.x * right.getOffsetX() + hit.z * right.getOffsetZ();
            Side side = along < -1.0 / 6 ? Side.LEFT : along > 1.0 / 6 ? Side.RIGHT : Side.BOTH;
            state = getDefaultState().with(FACING, facing).with(ElSignPoleBlock.SIDE, side);
        }
        return withConnections(state, world, pos);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (direction.getAxis() != Direction.Axis.Y) {
            return state;
        }
        BlockState adopted = adopt(state, neighborState, direction);
        return withConnections(adopted != null ? adopted : state, world, pos);
    }

    /** /fill, /setblock and pastes never call getPlacementState: line up with the sign or pole beside us. */
    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        if (world.isClient || oldState.isOf(this)) {
            return; // our own state changes (adoption) come through here too: only settle fresh blocks
        }
        BlockState adopted = adoptEither(state, world, pos);
        BlockState wanted = withConnections(adopted != null ? adopted : state, world, pos);
        if (wanted != state) {
            world.setBlockState(pos, wanted, Block.NOTIFY_LISTENERS);
        }
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return SHAPES[state.get(ElSignPoleBlock.SIDE).ordinal()][state.get(FACING).getHorizontal()];
    }
}
