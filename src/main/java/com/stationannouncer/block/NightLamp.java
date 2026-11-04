package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;

import java.util.function.ToIntFunction;

/**
 * Station lamps that can switch themselves on only at night (platform lamp
 * heads and canopy light strips, classic and ESI). {@link #NIGHT_ONLY} is the
 * lamp's mode, {@link #LIT} whether it shines now (luminance and the lit/dark
 * model follow it). A night-only lamp re-checks the sky every few seconds with
 * a scheduled tick; "night" is vanilla's {@code World.isNight()}, so lamps also
 * come on in a thunderstorm's gloom and stay on in dimensions without a sky.
 *
 * <p>Empty-hand right-click toggles always on / night only (a canopy strip
 * switches its whole run); sneak + right-click sets every lamp within
 * {@link #AREA} blocks to the new mode. A lamp placed next to another of the
 * same kind takes its mode.
 */
public final class NightLamp {
    private NightLamp() {
    }

    /** Blocks that carry {@link #NIGHT_ONLY} and {@link #LIT}. */
    public interface Host {
        /** The cells this click toggles together (a light strip's run); just pos by default. */
        default Iterable<BlockPos> group(World world, BlockPos pos, BlockState state) {
            return java.util.List.of(pos);
        }
    }

    public static final BooleanProperty NIGHT_ONLY = BooleanProperty.of("night_only");
    public static final BooleanProperty LIT = Properties.LIT;
    public static final int AREA = 24;
    private static final int RECHECK_TICKS = 100;

    /** Luminance for Settings.luminance: {@code on} while lit, dark otherwise. */
    public static ToIntFunction<BlockState> luminance(int on) {
        return state -> state.contains(LIT) && !state.get(LIT) ? 0 : on;
    }

    public static boolean dark(WorldAccess world) {
        return world instanceof World w && w.isNight();
    }

    /** Placement: take the mode of a neighbouring lamp of the same block. */
    public static BlockState placed(BlockState state, WorldAccess world, BlockPos pos) {
        boolean night = false;
        for (Direction dir : Direction.values()) {
            BlockState other = world.getBlockState(pos.offset(dir));
            if (other.isOf(state.getBlock())) {
                night = other.get(NIGHT_ONLY);
                break;
            }
        }
        return state.with(NIGHT_ONLY, night).with(LIT, !night || dark(world));
    }

    /** Call from onBlockAdded: a night-only lamp starts its sky checks. */
    public static void added(BlockState state, World world, BlockPos pos) {
        if (!world.isClient && state.get(NIGHT_ONLY)) {
            schedule(world, pos, state.getBlock());
        }
    }

    private static void schedule(World world, BlockPos pos, Block block) {
        // jitter so a station's lamps come on over a few seconds, not in one frame
        world.scheduleBlockTick(pos, block, RECHECK_TICKS + world.random.nextInt(40));
    }

    /** Call from scheduledTick. */
    public static void tick(BlockState state, ServerWorld world, BlockPos pos) {
        if (!state.get(NIGHT_ONLY)) {
            if (!state.get(LIT)) {
                world.setBlockState(pos, state.with(LIT, true), Block.NOTIFY_ALL);
            }
            return;
        }
        boolean lit = dark(world);
        if (lit != state.get(LIT)) {
            world.setBlockState(pos, state.with(LIT, lit), Block.NOTIFY_ALL);
        }
        schedule(world, pos, state.getBlock());
    }

    private static void apply(World world, BlockPos pos, BlockState state, boolean night) {
        BlockState next = state.with(NIGHT_ONLY, night).with(LIT, !night || dark(world));
        if (next != state) {
            world.setBlockState(pos, next, Block.NOTIFY_ALL);
        }
        if (night) {
            schedule(world, pos, state.getBlock());
        }
    }

    /** Call from onUse; returns PASS unless the hand is empty. */
    public static ActionResult use(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand) {
        if (hand != Hand.MAIN_HAND || !player.getStackInHand(hand).isEmpty()) {
            return ActionResult.PASS;
        }
        if (world.isClient) {
            return ActionResult.SUCCESS;
        }
        boolean night = !state.get(NIGHT_ONLY);
        int count = 0;
        if (player.isSneaking()) {
            for (BlockPos p : BlockPos.iterate(pos.add(-AREA, -AREA / 2, -AREA), pos.add(AREA, AREA / 2, AREA))) {
                BlockState s = world.getBlockState(p);
                if (s.getBlock() instanceof Host && s.contains(NIGHT_ONLY)) {
                    apply(world, p.toImmutable(), s, night);
                    count++;
                }
            }
        } else if (state.getBlock() instanceof Host host) {
            for (BlockPos p : host.group(world, pos, state)) {
                BlockState s = world.getBlockState(p);
                if (s.isOf(state.getBlock())) {
                    apply(world, p, s, night);
                    count++;
                }
            }
        }
        player.sendMessage(Text.translatable(night ? "msg.station_announcer.lamp.night_only"
                : "msg.station_announcer.lamp.always_on", count), true);
        return ActionResult.CONSUME;
    }
}
