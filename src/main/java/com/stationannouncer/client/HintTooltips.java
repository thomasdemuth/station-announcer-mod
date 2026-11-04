package com.stationannouncer.client;

import com.stationannouncer.StationAnnouncer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.BlockState;
import net.minecraft.client.resource.language.I18n;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;

/**
 * Makes hidden controls discoverable:
 * <ul>
 *   <li>any mod item with a lang key {@code hint.station_announcer.<id>} gets
 *       those lines ("\n"-separated) under its name — the hints are pure data;</li>
 *   <li>right-clicking a block in {@code #station_announcer:brush_edited} with
 *       an empty hand says "Hold MTR's Brush to edit this" instead of doing
 *       nothing (client-side action bar; the click itself still passes).</li>
 * </ul>
 */
@Environment(EnvType.CLIENT)
public final class HintTooltips {
    public static final TagKey<net.minecraft.block.Block> BRUSH_EDITED =
            TagKey.of(RegistryKeys.BLOCK, StationAnnouncer.id("brush_edited"));

    private static long lastBrushHint;

    private HintTooltips() {
    }

    public static void register() {
        ItemTooltipCallback.EVENT.register((stack, context, lines) -> {
            Identifier id = Registries.ITEM.getId(stack.getItem());
            if (!StationAnnouncer.MOD_ID.equals(id.getNamespace())) {
                return;
            }
            String key = "hint.station_announcer." + id.getPath();
            if (!I18n.hasTranslation(key)) {
                return;
            }
            for (String line : I18n.translate(key).split("\n")) {
                lines.add(Text.literal(line).formatted(Formatting.GRAY));
            }
        });

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient || hand != Hand.MAIN_HAND || player.isSneaking()
                    || !player.getMainHandStack().isEmpty() || !player.getOffHandStack().isEmpty()) {
                return ActionResult.PASS;
            }
            BlockState state = world.getBlockState(hit.getBlockPos());
            if (state.isIn(BRUSH_EDITED)) {
                long now = System.currentTimeMillis();
                if (now - lastBrushHint > 1500) { // once per click, not once per held-button repeat
                    lastBrushHint = now;
                    player.sendMessage(Text.translatable("msg.station_announcer.hold_brush"), true);
                }
            }
            return ActionResult.PASS;
        });
    }
}
