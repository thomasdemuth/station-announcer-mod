package com.stationannouncer.cctv;

import com.stationannouncer.block.FacingDecorBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.IntProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Hand;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationPropertyHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A CCTV camera. The block model is only the mount (ceiling plate and stem,
 * wall arm, or a collar on top of a pole); the housing is drawn by the
 * renderer at the camera's real heading and tilt.
 *
 * <p>Placement: click the underside of a block = ceiling, the top = pole,
 * a side = wall (FACING points out of the wall). The heading snaps to the
 * nearest 22.5° step of where the player is looking, like a standing sign;
 * a wall camera aimed into its own wall turns round. The MTR brush opens
 * pan / tilt / zoom.</p>
 */
public class CctvCameraBlock extends Block implements BlockEntityProvider {
    public enum Mount implements StringIdentifiable {
        CEILING("ceiling"), WALL("wall"), POLE("pole");

        private final String id;

        Mount(String id) {
            this.id = id;
        }

        @Override
        public String asString() {
            return id;
        }
    }

    public static final EnumProperty<Mount> MOUNT = EnumProperty.of("mount", Mount.class);
    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final IntProperty ROTATION = Properties.ROTATION;

    private static final VoxelShape HEAD_HANGING = Block.createCuboidShape(4.5, 4.5, 4.5, 11.5, 12, 11.5);
    private static final VoxelShape HEAD_POLE = Block.createCuboidShape(4.5, 4.5, 4.5, 11.5, 12, 11.5);
    private static final VoxelShape CEILING = VoxelShapes.union(HEAD_HANGING,
            Block.createCuboidShape(5, 11, 5, 11, 16, 11)).simplify();
    private static final VoxelShape POLE = VoxelShapes.union(HEAD_POLE,
            Block.createCuboidShape(6.5, 0, 6.5, 9.5, 5, 9.5)).simplify();
    private static final VoxelShape[] WALL = FacingDecorBlock.rotations(VoxelShapes.union(HEAD_HANGING,
            Block.createCuboidShape(7, 10, 8, 9, 12.5, 15), Block.createCuboidShape(5.5, 8, 15, 10.5, 14, 16)).simplify());

    public CctvCameraBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(MOUNT, Mount.CEILING).with(FACING, Direction.NORTH).with(ROTATION, 0));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(MOUNT, FACING, ROTATION);
    }

    /** The head pivot in block space (matches the mount models). */
    public static Vec3d pivot(BlockState state) {
        if (state.contains(MOUNT) && state.get(MOUNT) == Mount.POLE) {
            return new Vec3d(0.5, 6 / 16.0, 0.5);
        }
        return new Vec3d(0.5, 10 / 16.0, 0.5);
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        Direction side = context.getSide();
        float yaw = context.getPlayerYaw();
        BlockState state = getDefaultState();
        if (side == Direction.DOWN) {
            state = state.with(MOUNT, Mount.CEILING);
        } else if (side == Direction.UP) {
            state = state.with(MOUNT, Mount.POLE);
        } else {
            state = state.with(MOUNT, Mount.WALL).with(FACING, side);
            // A camera on a wall looks away from it.
            Vec3d look = Vec3d.fromPolar(0, yaw);
            if (look.x * side.getOffsetX() + look.z * side.getOffsetZ() < 0) {
                yaw += 180;
            }
        }
        return state.with(ROTATION, RotationPropertyHelper.fromYaw(MathHelper.wrapDegrees(yaw)));
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!Cctv.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (world.isClient && world.getBlockEntity(pos) instanceof CctvCameraBlockEntity camera) {
            Cctv.OPEN_SCREEN.accept(camera);
        }
        return ActionResult.success(world.isClient);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return switch (state.get(MOUNT)) {
            case CEILING -> CEILING;
            case POLE -> POLE;
            case WALL -> WALL[state.get(FACING).getHorizontal()];
        };
    }

    @Override
    public BlockState rotate(BlockState state, BlockRotation rotation) {
        return state.with(FACING, rotation.rotate(state.get(FACING)))
                .with(ROTATION, rotation.rotate(state.get(ROTATION), 16));
    }

    @Override
    public BlockState mirror(BlockState state, BlockMirror mirror) {
        return state.with(FACING, mirror.apply(state.get(FACING)))
                .with(ROTATION, mirror.mirror(state.get(ROTATION), 16));
    }

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new CctvCameraBlockEntity(pos, state);
    }
}
