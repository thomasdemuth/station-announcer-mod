package com.stationannouncer.client;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.AbstractPaBlockEntity;
import com.stationannouncer.block.AmbienceBlockEntity;
import com.stationannouncer.block.AnnouncerBlockEntity;
import com.stationannouncer.block.ControlBoxBlockEntity;
import com.stationannouncer.block.SpeakerBlockEntity;
import com.stationannouncer.client.gui.AmbienceScreen;
import com.stationannouncer.client.gui.PaSourceScreen;
import com.stationannouncer.client.gui.SpeakerScreen;
import com.stationannouncer.client.render.LinkLineRenderer;
import com.stationannouncer.client.render.PaRangeRenderer;
import com.stationannouncer.client.sound.AmbienceSoundManager;
import com.stationannouncer.client.tts.TtsManager;
import com.stationannouncer.net.AnnouncerNetworking;
import com.stationannouncer.pa.PaText;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.blockrenderlayer.v1.BlockRenderLayerMap;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.client.sound.SoundInstance;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvent;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

public class StationAnnouncerClient implements ClientModInitializer {
    // The voice waits for the selected chime to finish before speaking; the
    // per-chime lead ticks live in ModContent.CHIME_OPTIONS.

    /** Pending client-side actions, e.g. "speak after the chime finishes". */
    private static final List<DelayedTask> TASKS = new ArrayList<>();

    /** Size of {@link #TASKS}, readable without taking the lock every client tick. */
    private static volatile int pendingTasks;

    /** The chime currently playing, kept so a newer announcement can cut it off. */
    private static SoundInstance currentChime;
    /** Wall-clock estimate of when the PA audio playing now ends (for queued announcements). */
    private static long busyUntil;
    private static final long QUEUE_GAP_MILLIS = 700;

    @Override
    public void onInitializeClient() {
        // World overlays draw into our own buffers, drawn at the end of each phase (Iris batches the shared ones).
        com.stationannouncer.client.render.OverlayBuffers.register();
        // Key binds (both unbound by default) show up in vanilla's Controls screen.
        StationAnnouncerKeys.register();
        // One Esc rule for every editor (Save / Discard / Keep editing).
        com.stationannouncer.client.gui.EscGuard.install();
        // /stationannouncer (settings) and /mapplus (web map link) work without Mod Menu or keybinds.
        ClientCommands.register();
        // Tooltip hints from lang (hint.station_announcer.<id>) + the empty-hand "hold the brush" hint.
        HintTooltips.register();
        // Ramps and stairs in any full block's texture: palette, models, picker.
        com.stationannouncer.client.material.MaterialClient.register();
        // Benches etc. slide onto slabs and half walls: their model moved while the chunk is meshed (needs Indium).
        com.stationannouncer.client.render.SnugModel.register();
        com.stationannouncer.client.render.NudgeClient.register();
        com.stationannouncer.client.shape.ShapesClient.register();
        // CCTV: live feeds, monitor/camera renderers, brush screens, link beams.
        com.stationannouncer.client.cctv.CctvClient.init();
        // Handrails / ramp rails: icon per mode, ghost of a two-click run.
        com.stationannouncer.client.rail.RailClient.register();

        // The barrier's wire mesh is a cutout texture (alpha holes).
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_ROOF, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_WALL_GLASS, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_WALL_WINDOW, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_STREET_COLUMN_LATTICE, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_STAIR_WALL_GLASS, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_STAIR_UPPER, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_STAIR_ROOF, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.EL_LANDING_ROOF, net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.PLATFORM_BARRIER,
                net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.SUBWAY_STAIRS,
                net.minecraft.client.render.RenderLayer.getCutoutMipped());
        // The gate ironwork is see-through between the bars.
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.GATE_SCROLL,
                net.minecraft.client.render.RenderLayer.getCutoutMipped());
        BlockRenderLayerMap.INSTANCE.putBlock(ModContent.GATE_GRILLE,
                net.minecraft.client.render.RenderLayer.getCutoutMipped());


        // Lets the (common) block classes open the matching client-only screen safely.
        StationAnnouncer.GUI_OPENER = be -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (be instanceof ControlBoxBlockEntity || be instanceof AnnouncerBlockEntity) {
                client.setScreen(new PaSourceScreen((AbstractPaBlockEntity) be));
            } else if (be instanceof SpeakerBlockEntity speaker) {
                client.setScreen(new SpeakerScreen(speaker));
            } else if (be instanceof AmbienceBlockEntity ambience) {
                client.setScreen(new AmbienceScreen(ambience));
            }
        };

        // Looping station ambience around ambience blocks.
        AmbienceSoundManager.register();

        // Dev-only helper: touching <runDir>/screenshot.flag saves a vanilla
        // screenshot — lets headless test tooling grab visual proof without
        // OS-level screen capture permissions. No-op in production.
        if (FabricLoader.getInstance().isDevelopmentEnvironment()) {
            ClientTickEvents.END_CLIENT_TICK.register(client -> {
                if (client.world == null) {
                    return;
                }
                java.io.File flag = new java.io.File(client.runDirectory, "screenshot.flag");
                if (flag.exists() && flag.delete()) {
                    net.minecraft.client.util.ScreenshotRecorder.saveScreenshot(
                            client.runDirectory, client.getFramebuffer(), text -> {});
                }
                // Dev-only helper #2: <runDir>/commands.txt is consumed one line per
                // tick and sent as chat commands from this player (needs op/cheats),
                // so a headless rig can place blocks and teleport without a console.
                java.io.File commands = new java.io.File(client.runDirectory, "commands.txt");
                if (commands.exists() && client.player != null && (client.player.age % 25) == 0) {
                    try {
                        java.util.List<String> lines = java.nio.file.Files.readAllLines(commands.toPath());
                        java.util.List<String> rest = new java.util.ArrayList<>();
                        boolean sent = false;
                        for (String line : lines) {
                            String cmd = line.strip();
                            if (cmd.isEmpty()) {
                                continue;
                            }
                            if (!sent) {
                                if (cmd.startsWith("#pose ")) {
                                    // Dev-only: hold a fare barrier at an absolute angle
                                    // (#pose x y z degrees; omit degrees to release).
                                    String[] a = cmd.split("\\s+");
                                    net.minecraft.util.math.BlockPos p = new net.minecraft.util.math.BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                                    if (a.length > 4) {
                                        com.stationannouncer.client.mtr.TurnstileRenderer.DEV_POSE.put(p, Float.parseFloat(a[4]));
                                    } else {
                                        com.stationannouncer.client.mtr.TurnstileRenderer.DEV_POSE.remove(p);
                                    }
                                } else if (cmd.startsWith("#turn ") || cmd.startsWith("#deny ")) {
                                    // Dev-only: pose a fare barrier's animation on THIS client
                                    // (#turn x y z [ticksAgo] [dir] / #deny x y z [ticksAgo]) —
                                    // freeze ticks first and the pose holds for a screenshot.
                                    String[] a = cmd.split("\\s+");
                                    net.minecraft.util.math.BlockPos p = new net.minecraft.util.math.BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                                    long ago = a.length > 4 ? Long.parseLong(a[4]) : 4;
                                    int dir = a.length > 5 ? Integer.parseInt(a[5]) : 1;
                                    if (client.world.getBlockEntity(p) instanceof com.stationannouncer.mtr.TurnstileBlockEntity be) {
                                        long now = client.world.getTime();
                                        if (cmd.startsWith("#turn ")) {
                                            be.devPose(now - ago, dir, -1);
                                        } else {
                                            be.devPose(-1, dir, now - ago);
                                        }
                                    }
                                } else if (cmd.startsWith("#crack ")) {
                                    // Dev-only: pose a mining crack on a block on THIS client
                                    // (#crack x y z stage, stage 0-9; -1 clears) — how the
                                    // breaking overlay on renderer-drawn blocks gets screenshotted.
                                    String[] a = cmd.split("\\s+");
                                    net.minecraft.util.math.BlockPos p = new net.minecraft.util.math.BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                                    int stage = a.length > 4 ? Integer.parseInt(a[4]) : 5;
                                    // One breaking block per "entity" in vanilla, so each pos gets
                                    // its own synthetic (negative, never a real entity) breaker id.
                                    int breaker = Long.hashCode(p.asLong()) | Integer.MIN_VALUE;
                                    client.worldRenderer.setBlockBreakingInfo(breaker, p, stage);
                                } else if (cmd.equals("#reload")) {
                                    // Dev-only: F3+T without a keyboard, so a headless rig can
                                    // pick up regenerated models/textures copied into build/resources.
                                    client.reloadResources();
                                } else if (cmd.startsWith("#wand ")) {
                                    // Dev-only: set a Shape Wand selection in pixels and open its menu (see ShapeWandClient.dev).
                                    com.stationannouncer.client.shape.ShapeWandClient.dev(cmd.split("\\s+"));
                                } else if (cmd.startsWith("#copy ")) {
                                    // Dev-only: set a Copy Tool selection / curve and open its menu (see CopyToolClient.dev).
                                    com.stationannouncer.client.shape.CopyToolClient.dev(cmd.split("\\s+"));
                                } else if (cmd.startsWith("#shape ")) {
                                    // Dev-only: open the Shape Block editor (#shape x y z).
                                    String[] a = cmd.split("\\s+");
                                    if (client.world != null && client.world.getBlockEntity(new net.minecraft.util.math.BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3])))
                                            instanceof com.stationannouncer.block.shape.ShapeBlockEntity shape) {
                                        com.stationannouncer.block.shape.Shapes.OPENER.accept(shape);
                                    }
                                } else if (cmd.startsWith("#cctv-")) {
                                    // #cctv-open x y z | #cctv-view heading tilt fov | #cctv-close
                                    com.stationannouncer.client.cctv.CctvClient.devHook(client, cmd);
                                } else if (cmd.startsWith("#atmo-")) {
                                    // Dev-only: atmosphere screens (#atmo-maint, #atmo-weather, #atmo-close).
                                    com.stationannouncer.client.atmosphere.AtmosphereClient.devHook(client, cmd);
                                } else if (cmd.startsWith("#sign-")) {
                                    // Dev-only: the MTA sign editor / loader (#sign-editor x y z,
                                    // #sign-load x y z <json file>, #sign-close).
                                    com.stationannouncer.client.mtr.SignDevHooks.open(client, cmd);
                                } else if (cmd.startsWith("#switch-screen ")) {
                                    // Dev-only: the settings screen of the switch nearest x y z.
                                    String[] a = cmd.split("\\s+");
                                    com.stationannouncer.client.mtr.points.SwitchOrbs.devOpen(
                                            Double.parseDouble(a[1]), Double.parseDouble(a[2]), Double.parseDouble(a[3]));
                                } else if (cmd.startsWith("#signal-screen ")) {
                                    // Dev-only: the brush screen of the signal at x y z.
                                    String[] a = cmd.split("\\s+");
                                    if (client.world.getBlockEntity(new net.minecraft.util.math.BlockPos(Integer.parseInt(a[1]),
                                            Integer.parseInt(a[2]), Integer.parseInt(a[3])))
                                            instanceof com.stationannouncer.mtr.SignalBlockEntity signal) {
                                        client.setScreen(new com.stationannouncer.client.mtr.SignalScreen(signal));
                                    }
                                } else if (cmd.equals("#bridge-editor")) {
                                    // Dev-only: the Bridge Creator screen for the held item.
                                    client.setScreen(new com.stationannouncer.client.mtr.BridgeCreatorScreen(
                                            net.minecraft.util.Hand.MAIN_HAND, client.player.getMainHandStack()));
                                } else if (cmd.startsWith("#arch-")) {
                                    // Dev-only: Arch Bridge Creator panel (#arch-editor, #arch-set k v, #arch-build, #arch-close).
                                    com.stationannouncer.client.mtr.ArchClient.devHook(client, cmd);
                                } else if (cmd.startsWith("#sweep-")) {
                                    // Dev-only: Structure Sweeper screens (#sweep-editor [view], #sweep-save, #sweep-close).
                                    com.stationannouncer.client.mtr.SweepClient.devHook(client, cmd);
                                } else if (cmd.startsWith("#earthworks-editor")) {
                                    // Dev-only: the earthworks screen for the held tool
                                    // (#earthworks-editor [part] [before]).
                                    net.minecraft.item.ItemStack held = client.player.getMainHandStack();
                                    if (held.getItem() instanceof com.stationannouncer.mtr.ItemEarthworksCreator tool) {
                                        com.stationannouncer.client.mtr.EarthworksScreen screen = new com.stationannouncer.client.mtr.EarthworksScreen(
                                                net.minecraft.util.Hand.MAIN_HAND, held, tool.kind);
                                        String[] a = cmd.split("\\s+");
                                        if (a.length > 1) {
                                            screen.select(a[1]);
                                        }
                                        if (a.length > 2 && a[2].equals("before")) {
                                            screen.showBefore();
                                        }
                                        client.setScreen(screen);
                                    }
                                } else if (cmd.startsWith("#retexture ") || cmd.startsWith("#break ")) {
                                    // Dev-only: #retexture x y z material (whole run, like the picker)
                                    // / #break x y z (a player's left click: client prediction + packet).
                                    String[] a = cmd.split("\\s+");
                                    BlockPos p = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                                    if (cmd.startsWith("#break ")) {
                                        client.interactionManager.attackBlock(p, net.minecraft.util.math.Direction.UP);
                                    } else {
                                        net.minecraft.network.PacketByteBuf buf = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                                        buf.writeBlockPos(p);
                                        buf.writeString(a[4]);
                                        buf.writeBoolean(true);
                                        ClientPlayNetworking.send(com.stationannouncer.material.MaterialBlocks.SET_BLOCK_MATERIAL_C2S, buf);
                                    }
                                } else if (cmd.startsWith("#curved-edge")) {
                                    // Dev-only: curved edge picker (#curved-edge hand), editor
                                    // (#curved-edge x y z), or the editor's real save packet
                                    // (#curved-edge-send x y z facing shape strip [material]).
                                    String[] a = cmd.split(" ");
                                    if (a[0].equals("#curved-edge-send") && a.length >= 7) {
                                        net.minecraft.network.PacketByteBuf buf = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                                        buf.writeBlockPos(new net.minecraft.util.math.BlockPos(Integer.parseInt(a[1]),
                                                Integer.parseInt(a[2]), Integer.parseInt(a[3])));
                                        buf.writeByte(Integer.parseInt(a[4]));
                                        buf.writeVarInt(Integer.parseInt(a[5]));
                                        buf.writeBoolean(Boolean.parseBoolean(a[6]));
                                        buf.writeString(a.length > 7 ? a[7] : "");
                                        ClientPlayNetworking.send(com.stationannouncer.mtr.CurvedEdgeNetworking.BLOCK_C2S, buf);
                                    } else if (a.length >= 4) {
                                        net.minecraft.util.math.BlockPos p = new net.minecraft.util.math.BlockPos(
                                                Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                                        net.minecraft.client.gui.screen.Screen screen =
                                                com.stationannouncer.client.mtr.CurvedEdgeScreen.forBlock(p, client.world.getBlockState(p));
                                        if (screen != null) {
                                            client.setScreen(screen);
                                        }
                                    } else {
                                        client.setScreen(com.stationannouncer.client.mtr.CurvedEdgeScreen.forHand(
                                                net.minecraft.util.Hand.MAIN_HAND, client.player.getMainHandStack()));
                                    }
                                } else if (cmd.equals("#material-picker")) {
                                    // Dev-only: the ramp/stairs texture picker for the held item.
                                    client.setScreen(com.stationannouncer.client.material.MaterialPickerScreen.forHand(
                                            net.minecraft.util.Hand.MAIN_HAND, client.player.getMainHandStack()));
                                } else if (cmd.startsWith("#marker-")) {
                                    // Dev-only: exit/place marker editors without a mouse
                                    // (#marker-editor x y z / #marker-exit x y z NAME dest… /
                                    // #marker-place x y z category name…) — see WayfindingClient.
                                    com.stationannouncer.client.mtr.WayfindingClient.devHook(client, cmd);
                                } else if (cmd.startsWith("#interline")) {
                                    // Dev-only: drive the Interlining screen without a mouse
                                    // (#interline [sections N | depots N | groups | suggest DIR [target]
                                    // | apply | delay N DURATION]) — see InterlineScreen.devHook.
                                    com.stationannouncer.client.mtraddon.InterlineScreen.devHook(client, cmd);
                                } else if (cmd.startsWith("#cab-")) {
                                    // Dev-only: the cab HUD with sample data (#cab-demo run|appr|plat|held|guard|off,
                                    // #cab-detail) so the headless rig can screenshot it without riding a train.
                                    com.stationannouncer.client.mtraddon.cab.CabDevHooks.handle(cmd);
                                } else if (cmd.startsWith("#track-")) {
                                    // Dev-only: the track geometry editor (#track-editor x y z
                                    // [3d|node|piece N|tilt|height|mtr], #track-close).
                                    com.stationannouncer.client.track.TrackEditorDevHooks.handle(cmd);
                                } else if (cmd.startsWith("#poster-")) {
                                    // Dev-only: open the poster screens without a mouse
                                    // (#poster-list <disruptionId> / #poster-editor <posterId> /
                                    // #poster-picker <x> <y> <z>) so the rig can screenshot them.
                                    com.stationannouncer.client.mtraddon.PosterDevHooks.open(client, cmd);
                                } else if (cmd.startsWith("#pa-fire ") || cmd.startsWith("#pa-net ")) {
                                    // Dev-only: send the editor's packets without clicking —
                                    // #pa-fire x y z [message…] / #pa-net bx by bz sx sy sz unlink|vol radius.
                                    String[] a = cmd.split("\\s+", cmd.startsWith("#pa-fire ") ? 5 : 9);
                                    net.minecraft.network.PacketByteBuf buf = net.fabricmc.fabric.api.networking.v1.PacketByteBufs.create();
                                    buf.writeBlockPos(new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3])));
                                    if (cmd.startsWith("#pa-fire ")) {
                                        buf.writeString(a.length > 4 ? a[4] : "", AbstractPaBlockEntity.MAX_TEXT_LENGTH);
                                        ClientPlayNetworking.send(AnnouncerNetworking.FIRE_NOW_C2S, buf);
                                    } else {
                                        BlockPos target = new BlockPos(Integer.parseInt(a[4]), Integer.parseInt(a[5]), Integer.parseInt(a[6]));
                                        boolean unlink = a[7].equals("unlink");
                                        buf.writeVarInt(unlink ? 1 : 0);
                                        if (unlink) {
                                            buf.writeBlockPos(target);
                                        }
                                        buf.writeVarInt(unlink ? 0 : 1);
                                        if (!unlink) {
                                            buf.writeBlockPos(target);
                                            buf.writeVarInt(Integer.parseInt(a[7]));
                                            buf.writeVarInt(Integer.parseInt(a[8]));
                                        }
                                        ClientPlayNetworking.send(AnnouncerNetworking.NETWORK_EDIT_C2S, buf);
                                    }
                                } else if (cmd.startsWith("#rail ")) {
                                    com.stationannouncer.client.mtraddon.DashboardRail.devHook(cmd);
                                } else if (cmd.startsWith("#press ")) {
                                    // Dev-only: press the first button on the open screen whose label contains the text.
                                    String part = cmd.substring(7).trim().toLowerCase(java.util.Locale.ROOT);
                                    if (client.currentScreen != null) {
                                        for (net.minecraft.client.gui.widget.ClickableWidget widget
                                                : net.fabricmc.fabric.api.client.screen.v1.Screens.getButtons(client.currentScreen)) {
                                            if (widget instanceof net.minecraft.client.gui.widget.PressableWidget pressable
                                                    && widget.getMessage().getString().toLowerCase(java.util.Locale.ROOT).contains(part)) {
                                                pressable.onPress();
                                                break;
                                            }
                                        }
                                    }
                                } else if (cmd.startsWith("#lines")) {
                                    // Dev-only: #lines open [folder] / select / tab N / new / route / move / name / save.
                                    com.stationannouncer.client.mtraddon.LineFolderScreen.devHook(client, cmd);
                                } else if (cmd.startsWith("#route ")) {
                                    // Dev-only: #route open <name part> (our swap replaces MTR's screen),
                                    // then #route tab N | stop N | scope N | own N secs | shape N | scroll PX.
                                    com.stationannouncer.client.mtraddon.RouteSettingsScreen.devHook(client, cmd);
                                } else if (cmd.startsWith("#platform")) {
                                    // Dev-only: #platform open <station part> [number] opens MTR's real
                                    // platform screen (our swap replaces it); then #platform select N|hold,
                                    // #platform own N seconds, #platform window N — PlatformSettingsScreen.devHook.
                                    com.stationannouncer.client.mtraddon.PlatformSettingsScreen.devHook(client, cmd);
                                } else if (cmd.startsWith("#line-style")) {
                                    com.stationannouncer.client.mtraddon.ClientLineStyles.devHook(client, cmd);
                                } else if (cmd.startsWith("#place ")) {
                                    // Dev-only: a real right-click with the held block item on the
                                    // top of the block under (x y z), i.e. placing it at x y z.
                                    String[] a = cmd.split("\\s+");
                                    net.minecraft.util.math.BlockPos below = new net.minecraft.util.math.BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]) - 1, Integer.parseInt(a[3]));
                                    client.interactionManager.interactBlock(client.player, net.minecraft.util.Hand.MAIN_HAND,
                                            new net.minecraft.util.hit.BlockHitResult(below.toCenterPos().add(0, 0.5, 0),
                                                    net.minecraft.util.math.Direction.UP, below, false));
                                } else if (cmd.equals("#use")) {
                                    // Dev-only: a right-click with the held item (opens MTR's dashboard).
                                    client.interactionManager.interactItem(client.player, net.minecraft.util.Hand.MAIN_HAND);
                                } else if (cmd.equals("#pa-close")) {
                                    client.setScreen(null);
                                } else if (cmd.startsWith("#route-pa ")) {
                                    // Dev-only: a route's on-board train PA editor (#route-pa routeId [row]).
                                    String[] a = cmd.split("\\s+");
                                    com.stationannouncer.client.gui.RouteTrainScreen screen =
                                            new com.stationannouncer.client.gui.RouteTrainScreen(Long.parseLong(a[1]), "route " + a[1], null);
                                    client.setScreen(screen);
                                    if (a.length > 2) {
                                        screen.devShow(Integer.parseInt(a[2]));
                                    }
                                } else if (cmd.startsWith("#pa-gui ")) {
                                    // Dev-only: open a PA block's screen (control box, announcer,
                                    // speaker) without a mouse: #pa-gui x y z [card N | network | templates | chime].
                                    String[] a = cmd.split("\\s+");
                                    net.minecraft.block.entity.BlockEntity be = client.world.getBlockEntity(new BlockPos(
                                            Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3])));
                                    if (be != null) {
                                        StationAnnouncer.GUI_OPENER.accept(be);
                                        if (a.length > 4 && client.currentScreen instanceof PaSourceScreen pa) {
                                            pa.devShow(a[4], a.length > 5 ? a[5] : ""); // card N | network | templates | chime
                                        }
                                    }
                                } else {
                                    client.player.networkHandler.sendChatCommand(
                                            cmd.startsWith("/") ? cmd.substring(1) : cmd);
                                }
                                sent = true;
                            } else {
                                rest.add(line);
                            }
                        }
                        if (rest.isEmpty()) {
                            commands.delete();
                        } else {
                            java.nio.file.Files.write(commands.toPath(), rest);
                        }
                    } catch (java.io.IOException ignored) {
                    }
                }
            });
        }

        // White link lines between control boxes and speakers while the tool is held.
        LinkLineRenderer.register();
        // Speaker reach rings and the area-link box (Speaker Link held / speaker screen open).
        PaRangeRenderer.register();

        // The bench seat entity is invisible — nothing to draw.
        net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry.register(
                ModContent.SEAT_ENTITY, net.minecraft.client.render.entity.EmptyEntityRenderer::new);

        // NYC PIDS renderers; class only touched when MTR is present.
        if (FabricLoader.getInstance().isModLoaded("mtr")) {
            com.stationannouncer.client.mtr.MtrPidsClient.register();
            com.stationannouncer.client.mtraddon.AddonClientInit.register();
            com.stationannouncer.client.atmosphere.AtmosphereClient.register();
        }

        ClientPlayNetworking.registerGlobalReceiver(AnnouncerNetworking.ANNOUNCE_S2C,
                (client, handler, buf, responseSender) -> {
                    String text = buf.readString(AbstractPaBlockEntity.MAX_TEXT_LENGTH);
                    float volume = buf.readFloat();
                    BlockPos pos = buf.readBlockPos();
                    boolean showChat = buf.readBoolean();
                    boolean playChime = buf.readBoolean();
                    String chimeSound = buf.readString(AbstractPaBlockEntity.MAX_CHIME_SOUND_LENGTH);
                    // Train-timed announcements wait their turn (written last; older servers omit it).
                    boolean queued = buf.isReadable() && buf.readBoolean();
                    client.execute(() -> handleAnnouncement(client, text, volume, pos, showChat, playChime, chimeSound, queued));
                });

        // The control box screen's Network tab: every member's health and settings.
        ClientPlayNetworking.registerGlobalReceiver(AnnouncerNetworking.NETWORK_INFO_S2C,
                (client, handler, buf, responseSender) -> {
                    BlockPos boxPos = buf.readBlockPos();
                    int count = Math.min(buf.readVarInt(), AnnouncerNetworking.MAX_NETWORK_ROWS);
                    List<ControlBoxBlockEntity.Member> members = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        members.add(new ControlBoxBlockEntity.Member(buf.readBlockPos(), buf.readBoolean(),
                                buf.readByte(), buf.readVarInt(), buf.readVarInt(), buf.readString(128)));
                    }
                    client.execute(() -> PaSourceScreen.receiveNetworkInfo(boxPos, members));
                });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            // Almost every tick there is nothing queued: check that first so
            // the common case costs one field read and no iterator.
            if (pendingTasks == 0) {
                return;
            }
            // Due tasks run AFTER the walk: a queued announcement schedules its own
            // speech, which would otherwise modify TASKS mid-iteration.
            List<Runnable> due = new ArrayList<>();
            synchronized (TASKS) {
                Iterator<DelayedTask> iterator = TASKS.iterator();
                while (iterator.hasNext()) {
                    DelayedTask task = iterator.next();
                    if (--task.ticks <= 0) {
                        iterator.remove();
                        due.add(task.action);
                    }
                }
                pendingTasks = TASKS.size();
            }
            due.forEach(Runnable::run);
        });

        // Leaving a world: cancel queued speech and anything still pending.
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            synchronized (TASKS) {
                TASKS.clear();
                pendingTasks = 0;
            }
            TtsManager.stop();
            currentChime = null; // the sound engine stops world sounds itself
            LinkLineRenderer.invalidate();
            PaRangeRenderer.clearPreview();
        });
    }

    private static void handleAnnouncement(MinecraftClient client, String text, float volume, BlockPos pos,
                                           boolean showChat, boolean playChime, String chimeSound, boolean queued) {
        if (client.player == null || client.world == null || text.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (queued && now < busyUntil) {
            // Wait for what is playing (by estimate) instead of cutting it off; a later
            // ordinary announcement still interrupts everything, this one included.
            int ticks = (int) Math.max(1, (busyUntil - now + 49) / 50);
            busyUntil += estimateMillis(text, playChime, chimeSound) + QUEUE_GAP_MILLIS;
            schedule(ticks, () -> present(client, text, volume, showChat, playChime, chimeSound));
            return;
        }
        interruptPlayback(client);
        busyUntil = now + estimateMillis(text, playChime, chimeSound);
        present(client, text, volume, showChat, playChime, chimeSound);
    }

    /** Chat line, chime and voice for one announcement (whatever it interrupts is already stopped). */
    private static void present(MinecraftClient client, String text, float volume, boolean showChat,
                                boolean playChime, String chimeSound) {
        if (client.player == null || client.world == null) {
            return;
        }
        ClientConfig config = ClientConfig.get();
        // The client half of PaText: the clock, then "{shown|spoken}" split into
        // what chat shows and what the voice says.
        String filled = text.contains(PaText.TIME) ? PaText.fill(text, null, PaText.clock()) : text;
        String shown = PaText.shown(filled);
        String spoken = PaText.spoken(filled);

        if (showChat && !shown.isBlank()) {
            Text message = Text.literal("[PA] ").formatted(Formatting.GOLD, Formatting.BOLD)
                    .append(Text.literal(shown).formatted(Formatting.YELLOW));
            client.player.sendMessage(message, config.useActionBar());
        }
        play(client, spoken, volume, playChime, chimeSound);
    }

    /**
     * An editor's ▶: plays one message on THIS client only — chime and voice,
     * no chat — exactly as a listener at {@code volume} would hear it.
     * {@code {station}} is looked up client-side at {@code stationPos}.
     */
    public static void previewLocally(String raw, @org.jetbrains.annotations.Nullable BlockPos stationPos,
                                      float volume, boolean playChime, String chimeSound) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) {
            return;
        }
        String text = PaText.fillTrain(PaText.stripDisabled(raw), PaText.SAMPLE);
        if (text.contains(PaText.STATION)) {
            text = PaText.fill(text, PaText.clientStationAt(stationPos), null);
        }
        text = PaText.fill(text, null, PaText.clock());
        interruptPlayback(client);
        busyUntil = System.currentTimeMillis() + estimateMillis(text, playChime, chimeSound);
        play(client, PaText.spoken(text), Math.max(volume, TtsManager.AUDIBLE_THRESHOLD), playChime, chimeSound);
    }

    /** Stops whatever PA audio is playing on this client (an editor's ■). */
    public static void stopPreview() {
        interruptPlayback(MinecraftClient.getInstance());
    }

    /**
     * Rough length of an announcement: the chime's lead plus ~0.42 s a word. Only used
     * to line up queued train announcements — TTS backends do not report when they finish.
     */
    private static long estimateMillis(String text, boolean playChime, String chimeSound) {
        int words = PaText.spoken(text).split("\\s+").length;
        long chime = playChime && ClientConfig.get().enableChime ? ModContent.chimeLeadTicks(chimeSound) * 50L : 0;
        return chime + 600 + words * 420L;
    }

    private static void play(MinecraftClient client, String spoken, float volume, boolean playChime, String chimeSound) {
        ClientConfig config = ClientConfig.get();

        boolean audible = volume >= TtsManager.AUDIBLE_THRESHOLD;
        boolean chime = audible && playChime && config.enableChime;
        if (chime) {
            // Played through the sound manager (not world.playSound) so the next
            // announcement can cut it off.
            //
            // NO ATTENUATION, and at the listener rather than at the speaker.
            // The server has already worked out this player's volume from their
            // distance to the loudest source in range; letting Minecraft apply
            // its own distance rolloff on top attenuated it TWICE, and its
            // rolloff runs out around 16 blocks while a PA radius may be 128 —
            // so anyone standing further than that from the block heard nothing
            // at all. The ambience block solves it the same way.
            currentChime = new PositionedSoundInstance(
                    resolveChime(client, chimeSound).getId(), config.chimeSoundCategory(),
                    volume, 1.0f, SoundInstance.createRandom(), false, 0,
                    SoundInstance.AttenuationType.NONE, 0.0, 0.0, 0.0, true);
            client.getSoundManager().play(currentChime);
        }
        if (audible && config.enableTts && !spoken.isBlank()) {
            schedule(chime ? ModContent.chimeLeadTicks(chimeSound) : 1, () -> TtsManager.speak(spoken, volume));
        }
    }

    /**
     * Latest announcement wins: whenever a new one arrives, whatever is still
     * playing — a queued voice line, speech in progress, or the chime itself —
     * is stopped first so PA audio never overlaps.
     */
    private static void interruptPlayback(MinecraftClient client) {
        synchronized (TASKS) {
            TASKS.clear(); // pending "speak after chime" actions, queued announcements
            pendingTasks = 0;
        }
        busyUntil = 0;
        TtsManager.stop();
        if (currentChime != null) {
            client.getSoundManager().stop(currentChime);
            currentChime = null;
        }
    }

    /**
     * Resolves the block's custom chime sound id, falling back to the built-in
     * ding-dong if the id is malformed or no resource pack provides it.
     */
    private static SoundEvent resolveChime(MinecraftClient client, String chimeSound) {
        if (!chimeSound.isBlank()) {
            Identifier id = Identifier.tryParse(chimeSound);
            if (id != null && client.getSoundManager().get(id) != null) {
                return SoundEvent.of(id);
            }
            // Diagnostic breadcrumb: an unknown id usually means the client
            // runs an older mod version or is missing a resource pack.
            StationAnnouncer.LOGGER.warn("Chime sound '{}' not found on this client, playing the default chime", chimeSound);
        }
        return ModContent.CHIME;
    }

    private static void schedule(int ticks, Runnable action) {
        synchronized (TASKS) {
            TASKS.add(new DelayedTask(ticks, action));
            pendingTasks = TASKS.size();
        }
    }

    private static final class DelayedTask {
        int ticks;
        final Runnable action;

        DelayedTask(int ticks, Runnable action) {
            this.ticks = ticks;
            this.action = action;
        }
    }
}
