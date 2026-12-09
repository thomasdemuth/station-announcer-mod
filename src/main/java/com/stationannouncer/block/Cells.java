package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

/**
 * The cells one placed thing occupies, so the Nudge tool moves a turnstile, a door or a
 * fare machine as a whole. Anything with vanilla's {@code half} (lower/upper) is two
 * cells high without registering; other layouts (the 2×2 HEET) register theirs.
 */
public final class Cells {
    private static final Map<Block, BiFunction<BlockState, BlockPos, List<BlockPos>>> RULES = new IdentityHashMap<>();

    private Cells() {
    }

    /** {@code cells(state, pos)} = every cell of the thing that has {@code state} at {@code pos}. Call during registration. */
    public static void register(Block block, BiFunction<BlockState, BlockPos, List<BlockPos>> cells) {
        RULES.put(block, cells);
    }

    public static List<BlockPos> of(BlockState state, BlockPos pos) {
        BiFunction<BlockState, BlockPos, List<BlockPos>> rule = RULES.get(state.getBlock());
        if (rule != null) {
            return rule.apply(state, pos);
        }
        if (state.contains(Properties.DOUBLE_BLOCK_HALF)) {
            BlockPos lower = state.get(Properties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER ? pos.down() : pos;
            return List.of(lower, lower.up());
        }
        return List.of(pos);
    }
}
