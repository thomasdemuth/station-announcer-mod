package com.stationannouncer.block.combo;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.Cells;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import com.stationannouncer.item.NudgeToolItem;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.sound.SoundCategory;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.List;

/**
 * Free-form phase 4: several things in one cell. Placing a block where another (non-cube) block
 * already stands puts both in that cell as a {@link ComboBlock}; more can follow. Left-click takes
 * the part you look at out again (the last one left turns back into the plain block); the Nudge
 * tool moves the part you click. Creative players and operators only, like the Nudge tool.
 *
 * <p>What can share a cell: any block the Nudge tool may move that is one cell big and has no
 * block entity (a part keeps no data and no behaviour, only its look, shape and light).</p>
 */
public final class Combos {
    public static final ComboBlock BLOCK = new ComboBlock(AbstractBlock.Settings.create().strength(1.5f, 6.0f)
            .sounds(BlockSoundGroup.STONE).nonOpaque().dynamicBounds().dropsNothing()
            .luminance(state -> state.get(ComboBlock.LIGHT))
            .solidBlock((state, world, pos) -> false).suffocates((state, world, pos) -> false)
            .blockVision((state, world, pos) -> false));
    public static final BlockEntityType<ComboBlockEntity> BLOCK_ENTITY =
            BlockEntityType.Builder.create(ComboBlockEntity::new, BLOCK).build(null);

    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;

    private Combos() {
    }

    public static void register() {
        Registry.register(Registries.BLOCK, StationAnnouncer.id("combo_block"), BLOCK);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("combo_block"), BLOCK_ENTITY);

        // Left-click: the part looked at comes out, the rest stays.
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (!world.getBlockState(pos).isOf(BLOCK) || !Nudges.allowed(player)
                    || player.getStackInHand(hand).getItem() instanceof NudgeToolItem) {
                return ActionResult.PASS;
            }
            if (world instanceof ServerWorld server && world.getBlockEntity(pos) instanceof ComboBlockEntity combo) {
                remove(server, pos, combo, aimed(combo.data(), player, pos, null), player);
            }
            return ActionResult.SUCCESS;
        });
    }

    /** A block that may share a cell with others. */
    public static boolean combinable(BlockState state, BlockPos pos) {
        return !(state.getBlock() instanceof ComboBlock) && Nudge.eligible(state.getBlock()) && !state.hasBlockEntity()
                && Cells.of(state, pos).size() == 1;
    }

    /**
     * Called when a block item cannot be placed because its cell is taken: when what stands there may
     * share its cell, the new block joins it. Runs on both sides (the client only says yes or no).
     */
    public static boolean place(BlockItem item, ItemPlacementContext context) {
        PlayerEntity player = context.getPlayer();
        if (player == null || !Nudges.allowed(player)) {
            return false;
        }
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        BlockState existing = world.getBlockState(pos);
        boolean combo = existing.isOf(BLOCK);
        if (!combo && !combinable(existing, pos)) {
            return false;
        }
        BlockState placed = item.getBlock().getPlacementState(context);
        if (placed == null || !combinable(placed, pos)) {
            return false;
        }
        return join(world, pos, existing, placed, 0, 0, 0, player);
    }

    /** A placement aimed at the cell of the block that was clicked, not the one in front of it. */
    private static final class Inside extends ItemPlacementContext {
        private final BlockPos cell;

        Inside(ItemPlacementContext from, BlockPos cell) {
            super(from.getWorld(), from.getPlayer(), from.getHand(), from.getStack(),
                    new net.minecraft.util.hit.BlockHitResult(from.getHitPos(), from.getSide(), cell, false));
            this.cell = cell;
        }

        @Override
        public BlockPos getBlockPos() {
            return cell;
        }

        @Override
        public boolean canPlace() {
            return true;
        }
    }

    /**
     * Called before any placement: a click on a face INSIDE a cell (the underside of a top slab, the
     * top of a bottom slab, the face of a half wall) puts one of our blocks into that cell's free part,
     * resting on the clicked face, when it fits there whole. Anything else places as it always did.
     */
    public static boolean placeInside(BlockItem item, ItemPlacementContext context) {
        PlayerEntity player = context.getPlayer();
        if (player == null || context.canReplaceExisting() || !Nudges.allowed(player)
                || !StationAnnouncer.MOD_ID.equals(Registries.BLOCK.getId(item.getBlock()).getNamespace())) {
            return false;
        }
        World world = context.getWorld();
        Direction side = context.getSide();
        Direction.Axis axis = side.getAxis();
        BlockPos pos = context.getBlockPos().offset(side.getOpposite());
        double face = context.getHitPos().getComponentAlongAxis(axis) - pos.getComponentAlongAxis(axis);
        if (face < 1.0 / 16.0 || face > 15.0 / 16.0) {
            return false; // the cell's own boundary: the next cell is the place
        }
        BlockState existing = world.getBlockState(pos);
        if (!existing.isOf(BLOCK) && !combinable(existing, pos)) {
            return false;
        }
        BlockState placed = item.getBlock().getPlacementState(new Inside(context, pos));
        if (placed == null || !combinable(placed, pos)) {
            return false;
        }
        net.minecraft.util.shape.VoxelShape shape = placed.getOutlineShape(world, pos);
        if (shape.isEmpty()) {
            return false;
        }
        boolean outward = side.getDirection() == Direction.AxisDirection.POSITIVE;
        double slide = outward ? face - shape.getMin(axis) : face - shape.getMax(axis);
        int px = (int) Math.round(slide * 16.0);
        double near = (outward ? shape.getMax(axis) : shape.getMin(axis)) + px / 16.0;
        if (outward ? px < 0 || near > 1.0 + 1e-6 : px > 0 || near < -1e-6) {
            return false; // does not fit in what is left of the cell
        }
        return join(world, pos, existing, placed, side.getOffsetX() == 0 ? 0 : px, side.getOffsetY() == 0 ? 0 : px,
                side.getOffsetZ() == 0 ? 0 : px, player);
    }

    private static boolean join(World world, BlockPos pos, BlockState existing, BlockState placed, int dx, int dy, int dz,
                                PlayerEntity player) {
        boolean combo = existing.isOf(BLOCK);
        if (!(world instanceof ServerWorld server)) {
            return combo ? !ComboBlock.data(world, pos).has(placed, dx, dy, dz)
                    : placed != existing || dx != 0 || dy != 0 || dz != 0 || Nudge.offset(world, pos, existing) != Vec3d.ZERO;
        }
        ComboData data;
        if (combo) {
            data = ComboBlock.data(world, pos);
        } else {
            int packed = Nudges.offsetAt(server, pos, existing);
            data = new ComboData(List.of(new ComboData.Part(existing, (byte) (packed >> 16), (byte) (packed >> 8), (byte) packed)));
        }
        if (data.has(placed, dx, dy, dz)) {
            return false;
        }
        if (data.parts().size() >= ComboData.MAX_PARTS) {
            player.sendMessage(Text.translatable("msg.station_announcer.combo.full", ComboData.MAX_PARTS), true);
            return false;
        }
        data = data.with(new ComboData.Part(placed, dx, dy, dz));
        if (!combo) {
            Nudges.set(server, pos, null, 0, 0, 0);
            server.setBlockState(pos, BLOCK.getDefaultState().with(ComboBlock.LIGHT, data.light()), FLAGS);
        }
        if (!(server.getBlockEntity(pos) instanceof ComboBlockEntity entity)) {
            return false;
        }
        entity.set(data);
        BlockSoundGroup sound = placed.getSoundGroup();
        server.playSound(null, pos, sound.getPlaceSound(), SoundCategory.BLOCKS, (sound.getVolume() + 1f) / 2f, sound.getPitch() * 0.8f);
        player.sendMessage(Text.translatable("msg.station_announcer.combo.added", data.parts().size()), true);
        return true;
    }

    /** The part {@code player} looks at ({@code toward} = a point on it when known), else the last one added. */
    private static int aimed(ComboData data, PlayerEntity player, BlockPos pos, Vec3d toward) {
        Vec3d eye = player.getEyePos();
        Vec3d direction = toward == null ? player.getRotationVec(1f) : toward.subtract(eye).normalize();
        int index = data.aimed(eye, eye.add(direction.multiply(8.0)), pos);
        return index >= 0 ? index : data.parts().size() - 1;
    }

    private static void remove(ServerWorld world, BlockPos pos, ComboBlockEntity combo, int index, PlayerEntity player) {
        ComboData data = combo.data();
        if (index < 0 || index >= data.parts().size()) {
            world.setBlockState(pos, net.minecraft.block.Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
            return;
        }
        ComboData.Part gone = data.parts().get(index);
        ComboData left = data.without(index);
        BlockSoundGroup sound = gone.state().getSoundGroup();
        world.playSound(null, pos, sound.getBreakSound(), SoundCategory.BLOCKS, (sound.getVolume() + 1f) / 2f, sound.getPitch() * 0.8f);
        if (left.parts().isEmpty()) {
            world.setBlockState(pos, net.minecraft.block.Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
        } else if (left.parts().size() == 1) {
            // back to the plain block, where it sat
            ComboData.Part last = left.parts().get(0);
            world.setBlockState(pos, last.state(), FLAGS);
            Nudges.set(world, pos, last.state().getBlock(), last.dx(), last.dy(), last.dz());
        } else {
            combo.set(left);
        }
        player.sendMessage(Text.translatable("msg.station_announcer.combo.removed", gone.state().getBlock().getName(), left.parts().size()), true);
    }

    /** The Nudge tool on a combined block: the part clicked moves one pixel along {@code direction}. */
    public static boolean nudge(ServerWorld world, BlockPos pos, Vec3d hit, Direction direction, PlayerEntity player) {
        if (!(world.getBlockEntity(pos) instanceof ComboBlockEntity combo) || combo.data().parts().isEmpty()) {
            return false;
        }
        if (!Nudges.allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.not_allowed"), true);
            return true;
        }
        ComboData data = combo.data();
        int index = aimed(data, player, pos, hit);
        ComboData.Part part = data.parts().get(index);
        int dx = clamp(part.dx() + direction.getOffsetX());
        int dy = clamp(part.dy() + direction.getOffsetY());
        int dz = clamp(part.dz() + direction.getOffsetZ());
        combo.set(data.replaced(index, new ComboData.Part(part.state(), dx, dy, dz)));
        player.sendMessage(Text.translatable("msg.station_announcer.nudge.moved", dx, dy, dz), true);
        return true;
    }

    /** Left-click with the Nudge tool: the part looked at goes back on the grid. */
    public static boolean reset(ServerWorld world, BlockPos pos, PlayerEntity player) {
        if (!(world.getBlockEntity(pos) instanceof ComboBlockEntity combo) || combo.data().parts().isEmpty()) {
            return false;
        }
        ComboData data = combo.data();
        int index = aimed(data, player, pos, null);
        ComboData.Part part = data.parts().get(index);
        boolean moved = part.dx() != 0 || part.dy() != 0 || part.dz() != 0;
        if (moved) {
            combo.set(data.replaced(index, new ComboData.Part(part.state(), 0, 0, 0)));
        }
        player.sendMessage(Text.translatable(moved ? "msg.station_announcer.nudge.reset" : "msg.station_announcer.nudge.on_grid"), true);
        return true;
    }

    private static int clamp(int px) {
        return Math.max(-Nudge.MAX, Math.min(Nudge.MAX, px));
    }
}
