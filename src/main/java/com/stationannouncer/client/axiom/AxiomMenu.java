package com.stationannouncer.client.axiom;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.Nudges;
import com.stationannouncer.block.shape.ShapeEdits;
import com.stationannouncer.block.shape.ShapeWandItem;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.util.Arm;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/**
 * Axiom (optional; 4.9 and 5.4 were read): the Shape Wand and the Nudge Tool as two more entries of
 * its builder-tool slot (left of the hotbar; its tool switcher lists them after Axiom's own). With one
 * of them picked there, left and right clicks do what they do with the item in hand, nothing in the
 * hand needed.
 *
 * <p>Axiom's {@code BuilderTool} interface differs between its versions, so the two entries are
 * run-time proxies of it (no Axiom type is compiled against); {@code mixin/AxiomToolsMixin} appends
 * them to {@code BuilderToolManager.tools}, {@code AxiomToolIconsMixin} / {@code AxiomHotbarIconMixin}
 * draw their item icons where Axiom draws its own from a fixed sprite sheet.
 */
@Environment(EnvType.CLIENT)
public final class AxiomMenu {
    private static final String MANAGER = "com.moulberry.axiom.buildertools.BuilderToolManager";
    /** Where our entries sit in Axiom's tool list; -1 until they are added. */
    private static int wandIndex = -1;
    private static int nudgeIndex = -1;
    private static MethodHandle slotActive;
    private static MethodHandle slotSelected;
    private static boolean warned;

    private AxiomMenu() {
    }

    private static void warn(Throwable problem) {
        if (!warned) {
            warned = true;
            StationAnnouncer.LOGGER.warn("Axiom: the Shape Wand and Nudge Tool could not be added to its tool slot", problem);
        }
    }

    /** Axiom's tool list with our two entries appended (the same list back when that fails). */
    public static List<Object> extend(List<Object> tools) {
        try {
            Class<?> type = Class.forName("com.moulberry.axiom.buildertools.BuilderTool");
            List<Object> out = new ArrayList<>(tools);
            wandIndex = out.size();
            out.add(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new Tool(VirtualTools.SHAPE_WAND, "Shape Wand")));
            nudgeIndex = out.size();
            out.add(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new Tool(VirtualTools.NUDGE, "Nudge Tool")));
            VirtualTools.ACTIVE = AxiomMenu::active;
            return out;
        } catch (Throwable e) {
            wandIndex = nudgeIndex = -1;
            warn(e);
            return tools;
        }
    }

    /** Which of our tools is picked in Axiom's slot right now. */
    private static int active() {
        int selected = selected(true);
        return selected < 0 ? VirtualTools.NONE : selected == wandIndex ? VirtualTools.SHAPE_WAND
                : selected == nudgeIndex ? VirtualTools.NUDGE : VirtualTools.NONE;
    }

    /** Axiom's selected tool index; -1 when unknown, or ({@code needActive}) when its slot is not the active one. */
    private static int selected(boolean needActive) {
        if (wandIndex < 0) {
            return -1;
        }
        try {
            if (slotActive == null) {
                Class<?> manager = Class.forName(MANAGER);
                slotActive = MethodHandles.publicLookup().findStatic(manager, "isToolSlotActive", MethodType.methodType(boolean.class));
                slotSelected = MethodHandles.publicLookup().findStatic(manager, "getToolSlotSelected", MethodType.methodType(int.class));
            }
            if (needActive && !(boolean) slotActive.invokeExact()) {
                return -1;
            }
            return (int) slotSelected.invokeExact();
        } catch (Throwable e) {
            warn(e);
            return -1;
        }
    }

    private static ItemStack icon(int index) {
        return index == wandIndex ? new ItemStack(ShapeEdits.WAND) : index == nudgeIndex ? new ItemStack(Nudges.TOOL) : ItemStack.EMPTY;
    }

    /** Axiom draws tool {@code i} at this x: left of the hotbar, right of it for a left-handed player. */
    private static int iconX(int width) {
        MinecraftClient client = MinecraftClient.getInstance();
        boolean right = client.player == null || client.player.getMainArm() == Arm.RIGHT;
        return right ? width / 2 - 91 - 26 : width / 2 + 101;
    }

    /** Axiom's tool switcher was drawn: our entries get a backing and their item icon (its sprite sheet ends before them). */
    public static void drawSwitcher(DrawContext context, int width, int height) {
        if (wandIndex < 0) {
            return;
        }
        int x = iconX(width);
        for (int index : new int[]{wandIndex, nudgeIndex}) {
            int y = height - 19 - 20 * index;
            context.fill(x - 2, y - 2, x + 18, y + 18, 0xB0101014);
            context.drawItem(icon(index), x, y);
        }
    }

    /** Axiom's hotbar slot was drawn: with one of our tools picked and the slot active, its icon goes in. */
    public static void drawHotbar(DrawContext context, int width, int height) {
        int selected = selected(true);
        if (selected >= 0 && (selected == wandIndex || selected == nudgeIndex)) {
            context.drawItem(icon(selected), iconX(width), height - 19);
        }
    }

    private static void click(int kind, boolean left, Object target) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null) {
            return;
        }
        BlockHitResult block = target instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? hit : null;
        if (kind == VirtualTools.SHAPE_WAND) {
            if (left) {
                return;
            }
            if (block != null) {
                ShapeWandItem.CLICK.accept(new ItemUsageContext(client.player, Hand.MAIN_HAND, block));
            } else {
                ShapeWandItem.USE_AIR.run();
            }
            return;
        }
        if (block == null && left) {
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeByte(block == null ? Nudges.CLICK_AIR : left ? Nudges.CLICK_LEFT : Nudges.CLICK_RIGHT);
        if (block != null) {
            buf.writeBlockPos(block.getBlockPos());
            buf.writeEnumConstant(block.getSide());
            buf.writeDouble(block.getPos().x);
            buf.writeDouble(block.getPos().y);
            buf.writeDouble(block.getPos().z);
        }
        ClientPlayNetworking.send(Nudges.CLICK_C2S, buf);
    }

    /** One entry of Axiom's tool list: answers its {@code BuilderTool} calls by name. */
    private record Tool(int kind, String name) implements InvocationHandler {
        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "leftClick" -> {
                    click(kind, true, args[0]);
                    return null;
                }
                case "rightClick" -> {
                    click(kind, false, args[0]);
                    return null;
                }
                case "getName" -> {
                    return name;
                }
                case "shouldRenderBlockOutline" -> {
                    return true;
                }
                case "scroll", "canBeReset", "setPos1", "setPos2" -> {
                    return false;
                }
                case "requiredPermissions" -> {
                    return EnumSet.noneOf((Class) Class.forName("com.moulberry.axiom.restrictions.AxiomPermission"));
                }
                case "renderScreen", "renderWorld", "reset", "handleInput", "middleClick" -> {
                    return null;
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                case "toString" -> {
                    return "StationAnnouncer " + name;
                }
                default -> {
                }
            }
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            Class<?> type = method.getReturnType();
            return type == boolean.class ? Boolean.FALSE : type == int.class ? Integer.valueOf(0) : null;
        }
    }
}
