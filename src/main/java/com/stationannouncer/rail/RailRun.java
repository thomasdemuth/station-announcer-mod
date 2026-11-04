package com.stationannouncer.rail;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A run of rail laid with two clicks. The path goes straight, or along the
 * longer side first and then turns once (an L), column by column; in each
 * column the rail cell follows the walking surface — up a block where the
 * next column is occupied (a stair, a ramp's top), down where it has nothing
 * under it (going down a flight). Every cell then takes its auto shape with
 * the whole run in place, so stairs give slopes and their ends, the turn gives
 * a corner, and the rail stays on the same side of the walker all the way.
 * The client runs the same planner for the preview, so preview == build.
 */
public final class RailRun {
    public static final int MAX = 96;
    private static boolean building;

    private RailRun() {
    }

    /** True while a run is being written (rails then skip refreshing each other). */
    public static boolean building() {
        return building;
    }

    /** One cell: walking {@code in} into it, {@code out} leaving it (they differ at the turn). */
    public record Step(BlockPos pos, Direction in, Direction out) {
    }

    /** The cells, and whether a wall cut the run short. */
    public record Plan(List<Step> steps, boolean blocked, boolean tooLong) {
    }

    public static Plan plan(BlockView view, Block rail, BlockPos start, BlockPos end, Direction look) {
        int dx = end.getX() - start.getX();
        int dz = end.getZ() - start.getZ();
        if (Math.abs(dx) + Math.abs(dz) + 1 > MAX) {
            return new Plan(List.of(), false, true);
        }
        boolean xFirst = Math.abs(dx) >= Math.abs(dz);
        Direction d1 = xFirst ? (dx >= 0 ? Direction.EAST : Direction.WEST) : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
        Direction d2 = xFirst ? (dz >= 0 ? Direction.SOUTH : Direction.NORTH) : (dx >= 0 ? Direction.EAST : Direction.WEST);
        int n1 = xFirst ? Math.abs(dx) : Math.abs(dz);
        int n2 = xFirst ? Math.abs(dz) : Math.abs(dx);
        if (n1 == 0 && n2 == 0) {
            d1 = d2 = look;
        } else if (n1 == 0) {
            d1 = d2;
        } else if (n2 == 0) {
            d2 = d1;
        }
        List<BlockPos> cells = new ArrayList<>();
        List<Direction> walk = new ArrayList<>();
        cells.add(start);
        walk.add(d1);
        BlockPos cur = start;
        boolean blocked = false;
        for (int leg = 0; leg < 2 && !blocked; leg++) {
            Direction d = leg == 0 ? d1 : d2;
            int n = leg == 0 ? n1 : n2;
            for (int i = 0; i < n; i++) {
                BlockPos next = column(view, rail, cur.offset(d));
                if (next == null) {
                    blocked = true;
                    break;
                }
                cells.add(next);
                walk.add(d);
                cur = next;
            }
        }
        List<Step> steps = new ArrayList<>(cells.size());
        for (int i = 0; i < cells.size(); i++) {
            Direction in = walk.get(i);
            Direction out = i + 1 < cells.size() ? walk.get(i + 1) : in;
            steps.add(new Step(cells.get(i), in, out));
        }
        return new Plan(steps, blocked, false);
    }

    /** The rail cell in this column, starting at {@code guess}'s height; null when blocked. */
    @Nullable
    private static BlockPos column(BlockView view, Block rail, BlockPos guess) {
        if (!free(view, rail, guess)) {
            BlockPos up = guess.up();
            return free(view, rail, up) ? up : null;
        }
        if (!supported(view, rail, guess)) {
            for (int k = 1; k <= 2; k++) {
                BlockPos down = guess.down(k);
                if (!free(view, rail, down)) {
                    break;
                }
                if (supported(view, rail, down)) {
                    return down;
                }
            }
        }
        return guess;
    }

    private static boolean free(BlockView view, Block rail, BlockPos pos) {
        BlockState state = view.getBlockState(pos);
        return state.isReplaceable() || state.isOf(rail);
    }

    private static boolean supported(BlockView view, Block rail, BlockPos pos) {
        return !free(view, rail, pos.down());
    }

    /** Is the rail on the walker's right, from where the start was clicked? */
    public static boolean right(Plan plan, double hitX, double hitZ) {
        if (plan.steps().isEmpty()) {
            return false;
        }
        Direction right = plan.steps().get(0).out().rotateYClockwise();
        return hitX * right.getOffsetX() + hitZ * right.getOffsetZ() > 0;
    }

    /** The state of every cell, shaped with the whole run in place. */
    public static Map<BlockPos, BlockState> states(BlockView view, RailBlock rail, List<Step> steps, boolean right) {
        Map<BlockPos, BlockState> over = new LinkedHashMap<>();
        for (Step step : steps) {
            over.put(step.pos(), rail.provisional(step.in()));
        }
        for (int pass = 0; pass < 2; pass++) {
            Overlay snapshot = new Overlay(view, new LinkedHashMap<>(over));
            for (Step step : steps) {
                over.put(step.pos(), rail.autoState(snapshot, step.pos(), RailHint.walking(step.in(), right)));
            }
        }
        return over;
    }

    /** Lay the run (server). Takes the rails from the stack unless creative. */
    public static void build(ServerWorld world, ServerPlayerEntity player, ItemStack stack, RailBlock rail,
                             BlockPos start, BlockPos end, double hitX, double hitZ) {
        Block block = (Block) rail;
        Plan plan = plan(world, block, start, end, player.getHorizontalFacing());
        if (plan.tooLong()) {
            player.sendMessage(Text.translatable("gui.station_announcer.rail_run.too_long", MAX), true);
            return;
        }
        Map<BlockPos, BlockState> states = states(world, rail, plan.steps(), right(plan, hitX, hitZ));
        int needed = 0;
        for (BlockPos pos : states.keySet()) {
            if (!world.getBlockState(pos).isOf(block)) {
                needed++;
            }
        }
        if (!player.getAbilities().creativeMode && needed > stack.getCount()) {
            player.sendMessage(Text.translatable("gui.station_announcer.rail_run.need", needed), true);
            return;
        }
        building = true;
        try {
            for (Map.Entry<BlockPos, BlockState> e : states.entrySet()) {
                if (world.canPlayerModifyAt(player, e.getKey())) {
                    world.setBlockState(e.getKey(), e.getValue(), Block.NOTIFY_ALL);
                }
            }
        } finally {
            building = false;
        }
        // rails beside the run (not part of it) may now turn into it
        for (BlockPos pos : states.keySet()) {
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos n = pos.offset(d);
                if (!states.containsKey(n) && world.getBlockState(n).getBlock() instanceof RailBlock other) {
                    other.refreshTurn(world, n);
                }
            }
        }
        if (!player.getAbilities().creativeMode) {
            stack.decrement(needed);
        }
        BlockState last = states.values().stream().reduce((a, b) -> b).orElse(block.getDefaultState());
        world.playSound(null, end, last.getSoundGroup().getPlaceSound(), SoundCategory.BLOCKS, 1f, 0.9f);
        player.sendMessage(Text.translatable(plan.blocked() ? "gui.station_announcer.rail_run.placed_blocked"
                : "gui.station_announcer.rail_run.placed", states.size()), true);
    }

    /** The world with some cells swapped for planned states. */
    public record Overlay(BlockView base, Map<BlockPos, BlockState> over) implements BlockView {
        @Nullable
        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return over.containsKey(pos) ? null : base.getBlockEntity(pos);
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            BlockState s = over.get(pos);
            return s != null ? s : base.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public int getHeight() {
            return base.getHeight();
        }

        @Override
        public int getBottomY() {
            return base.getBottomY();
        }
    }
}
