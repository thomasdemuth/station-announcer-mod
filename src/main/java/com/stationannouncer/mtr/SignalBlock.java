package com.stationannouncer.mtr;

import com.stationannouncer.StationAnnouncer;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockRenderType;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A trackside signal (NYC automatic, home or dwarf). FACING is the way the
 * lenses look, i.e. toward the approaching train; the signal governs the
 * nearest rail running the other way. MOUNT is what holds it (post, ceiling
 * drop, an arm from a side wall, flat on the wall behind, or clamped onto
 * an upright pole: click a pole's side and the signal takes that pole segment,
 * drawing the pole through its cell so poles, car-stop markers and more
 * signals can carry on above and below it) and HORIZONTAL
 * lays the lamps in a row for low tunnels and platform walls. Head, hardware
 * and lamps are drawn by the block entity renderer; the MTR brush opens the
 * settings (timer, posted speed, timed length, layout).
 */
public class SignalBlock extends Block implements BlockEntityProvider, com.stationannouncer.block.PoleMountable {
    public enum Mount implements StringIdentifiable {
        // Append only: saved states name the value, but keep the order anyway.
        FLOOR("floor"), CEILING("ceiling"), WALL_LEFT("wall_left"), WALL_RIGHT("wall_right"), WALL_BACK("wall_back"),
        POLE("pole");

        private final String name;

        Mount(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<Mount> MOUNT = EnumProperty.of("mount", Mount.class);
    public static final BooleanProperty HORIZONTAL = BooleanProperty.of("horizontal");
    /** Extra turn past FACING, clockwise seen from above, in MTR's 22.5° steps (floor, ceiling and pole signals). */
    public static final EnumProperty<Angle> ANGLE = EnumProperty.of("angle", Angle.class);

    /** 0 / 22.5 / 45 / 67.5 degrees. APPEND only. */
    public enum Angle implements net.minecraft.util.StringIdentifiable {
        A0("0", 0), A22("22", 22.5f), A45("45", 45), A67("67", 67.5f);

        private final String name;
        public final float degrees;

        Angle(String name, float degrees) {
            this.name = name;
            this.degrees = degrees;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    /** The way the lenses look, as a yaw in degrees (Minecraft's: south 0, west 90). */
    public static float lensYaw(BlockState state) {
        return state.get(FACING).asRotation() + state.get(ANGLE).degrees;
    }

    private static final VoxelShape SHAPE = Block.createCuboidShape(4, 0, 4, 12, 16, 12);

    /** {@link com.stationannouncer.mtraddon.signal.SignalEngine} KIND_* value. */
    public final int kind;

    public SignalBlock(Settings settings, int kind) {
        super(settings);
        this.kind = kind;
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH).with(MOUNT, Mount.FLOOR).with(HORIZONTAL, false)
                .with(ANGLE, Angle.A0));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, MOUNT, HORIZONTAL, ANGLE);
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        Direction side = context.getSide();
        Direction look = context.getHorizontalPlayerFacing();
        Direction facing = look.getOpposite();
        // Free-standing signals turn in 22.5° steps, lenses toward the player (like MTR's own blocks).
        float yaw = context.getPlayerYaw() + 180;
        int steps = Math.floorMod(Math.round(yaw / 22.5f), 16);
        Direction snapped = Direction.fromHorizontal(steps / 4);
        Angle angle = Angle.values()[steps % 4];
        if (com.stationannouncer.block.PoleBlock.isUprightPole(context.getWorld().getBlockState(context.getBlockPos()))) {
            // Replacing a pole segment (PoleBlock.canReplace): clamp onto it, lenses toward the player.
            return getDefaultState().with(FACING, snapped).with(ANGLE, angle).with(MOUNT, Mount.POLE).with(HORIZONTAL, false);
        }
        if (side == Direction.UP || side == Direction.DOWN) {
            Mount mount = side == Direction.UP ? Mount.FLOOR : Mount.CEILING;
            boolean horizontal = mount == Mount.CEILING && kind != com.stationannouncer.mtraddon.signal.SignalEngine.KIND_DWARF;
            return getDefaultState().with(FACING, snapped).with(ANGLE, angle).with(MOUNT, mount).with(HORIZONTAL, horizontal);
        }
        Mount mount;
        if (side == Direction.UP) {
            mount = Mount.FLOOR;
        } else if (side == Direction.DOWN) {
            mount = Mount.CEILING;
        } else if (side == facing) {
            // Looking straight at the wall: flat on it, lenses out.
            mount = Mount.WALL_BACK;
        } else {
            // A side wall: the lenses face back along the track toward the player.
            if (facing.getAxis() == side.getAxis()) {
                facing = side.rotateYClockwise();
                if (facing == look) {
                    facing = facing.getOpposite();
                }
            }
            // Seen from in front, the viewer's left is facing.rotateYClockwise().
            mount = side.getOpposite() == facing.rotateYClockwise() ? Mount.WALL_LEFT : Mount.WALL_RIGHT;
        }
        // Ceiling and wall signals start as a row of lamps: that is where they have to be low.
        boolean horizontal = mount == Mount.CEILING && kind != com.stationannouncer.mtraddon.signal.SignalEngine.KIND_DWARF;
        return getDefaultState().with(FACING, facing).with(MOUNT, mount).with(HORIZONTAL, horizontal);
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!player.getStackInHand(hand).isOf(org.mtr.mod.Items.BRUSH.get().data)) {
            return ActionResult.PASS;
        }
        if (world.isClient) {
            if (world.getBlockEntity(pos) instanceof SignalBlockEntity signal) {
                StationAnnouncer.GUI_OPENER.accept(signal);
            }
            return ActionResult.SUCCESS;
        }
        return ActionResult.CONSUME;
    }

    @Override
    public BlockRenderType getRenderType(BlockState state) {
        // On a pole the block model is that pole; otherwise everything is the block entity renderer's.
        return state.get(MOUNT) == Mount.POLE ? BlockRenderType.MODEL : BlockRenderType.ENTITYBLOCK_ANIMATED;
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return SHAPE;
    }

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new SignalBlockEntity(pos, state);
    }

    @Nullable
    @Override
    @SuppressWarnings("unchecked")
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(World world, BlockState state, BlockEntityType<T> type) {
        return world.isClient || type != Signals.SIGNAL_BLOCK_ENTITY ? null
                : (BlockEntityTicker<T>) (BlockEntityTicker<SignalBlockEntity>) SignalBlockEntity::serverTick;
    }
}
