package com.stationannouncer.client.mtr;

import com.stationannouncer.mtr.StationDecorBlock;
import com.stationannouncer.block.FacingDecorBlock;
import com.stationannouncer.mtr.StationDecorBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.RotationAxis;
import org.mtr.core.data.Station;

/**
 * Renders the station decor blocks: the NYC mosaic station-name band and the
 * station-colored / named iron columns. Same emissive quad-canvas pipeline as
 * the PIDS screens; station name and color come live from MTR
 * ({@code InitClient.findStation}), with the block's custom name overriding
 * the text when set.
 */
@Environment(EnvType.CLIENT)
public class StationDecorRenderer implements BlockEntityRenderer<StationDecorBlockEntity> {
    private static final int MOSAIC_FIELD = 0xFFE8E0CE;   // cream tile field
    private static final int MOSAIC_GROUT = 0xFFCDC3AC;   // grout lines between tiles
    private static final int MOSAIC_TEXT = 0xFF17172B;    // deep navy lettering
    private static final int FALLBACK_COLOR = 0xFF1F4D3A; // classic dark green border
    private static final int BOARD_BLACK = 0xFF0C0C0E;
    private static final int TEXT_WHITE = 0xFFF5F5F5;

    /** Canvas resolution used throughout: 64 units per block. */
    private static final float UNIT = 1.0f / 64.0f;

    @Override
    public void render(StationDecorBlockEntity entity, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider vertexConsumers, int light, int overlay) {
        net.minecraft.block.Block block = entity.getCachedState().getBlock();
        // Holding lights draw no text at all — they never need the station
        // lookup, which is the most expensive thing in this method.
        if (block instanceof com.stationannouncer.mtr.HoldingLightBlock holdingLight) {
            matrices.push();
            matrices.translate(0.5, 0.0, 0.5);
            matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f - facingOf(entity).asRotation()));
            paintHoldingLight(entity, matrices, vertexConsumers, holdingLight);
            matrices.pop();
            return;
        }

        // Employee doors carry only a label plate — no station lookup at all,
        // and an empty label means a genuinely blank door, not "automatic".
        if (block instanceof com.stationannouncer.mtr.EmployeeDoorBlock) {
            paintDoorLabel(entity, matrices, vertexConsumers);
            return;
        }

        // MTA-style sign panels resolve their own (cached) station data.
        if (block instanceof com.stationannouncer.mtr.MtaSignBlock) {
            MtaSignPainter.paint(entity, matrices, vertexConsumers);
            return;
        }

        Direction facing;
        if (block instanceof com.stationannouncer.mtr.RailingSignBlock) {
            // The panel plane follows the railing run; the block owns that rule
            // so the settings screen can name the two faces the same way.
            facing = com.stationannouncer.mtr.RailingSignBlock.frontOf(entity.getCachedState());
        } else {
            facing = entity.getCachedState().contains(StationDecorBlock.FACING)
                    ? entity.getCachedState().get(StationDecorBlock.FACING)
                    : Direction.NORTH;
        }

        Station station = MtrDataCache.station(entity.getPos());
        String custom = entity.getCustomName();
        String name = !custom.isEmpty() ? custom
                : station != null ? firstLang(station.getName()) : "";
        int color = 0xFF000000 | (station != null ? station.getColor() : FALLBACK_COLOR & 0xFFFFFF);

        matrices.push();
        matrices.translate(0.5, 0.0, 0.5);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f - facing.asRotation()));
        if (block instanceof StationDecorBlock) {
            // Adjacent mosaics merge into one band (see mosaicPanel): a lone
            // block centres on itself, two side by side centre on their seam.
            MosaicPanel mosaic = mosaicPanel(entity, facing, name);
            if (mosaic.run() > 0) {
                paintMosaic(matrices, vertexConsumers, mosaic.text(), color, mosaic.run());
            }
        } else if (block instanceof com.stationannouncer.mtr.ElNameBoardBlock) {
            paintElNameBoard(entity, matrices, vertexConsumers,
                    entity.getCachedState().get(com.stationannouncer.mtr.ElNameBoardBlock.MOUNT));
        } else if (block instanceof com.stationannouncer.mtr.StationColumnBlock column) {
            paintColumnBoard(entity, matrices, vertexConsumers, column.boardOffset(),
                    column.boardWidth(), column.boardHeight());
        } else if (block instanceof com.stationannouncer.mtr.RailingSignBlock) {
            paintRailingSign(entity, matrices, vertexConsumers, name);
        } else if (block instanceof com.stationannouncer.mtr.ElEntranceSignBlock) {
            paintEntranceSign(entity, matrices, vertexConsumers, name);
        } else if (block instanceof com.stationannouncer.mtr.EsiWindscreenSignBlock) {
            paintWindscreenSign(entity, matrices, vertexConsumers);
        } else if (block instanceof com.stationannouncer.mtr.ElWallSignBlock) {
            // wall course: board y 3..13 on the panel's near face (z 0.2)
            paintEdgeSign(entity, matrices, vertexConsumers, facing, station, 13.0f, 40, 0.2f,
                    st -> st.getBlock() instanceof com.stationannouncer.mtr.ElWallSignBlock);
        } else if (block instanceof com.stationannouncer.mtr.ElRailingSignBlock) {
            // railing: board y 4..17 between bottom and top rail, panel near face z 0.2
            paintEdgeSign(entity, matrices, vertexConsumers, facing, station, 17.0f, 52, 0.2f,
                    st -> st.getBlock() instanceof com.stationannouncer.mtr.ElRailingSignBlock);
        }
        matrices.pop();
    }

    /** The block's facing, defaulting to north for blocks without the property. */
    private static Direction facingOf(StationDecorBlockEntity entity) {
        return entity.getCachedState().contains(StationDecorBlock.FACING)
                ? entity.getCachedState().get(StationDecorBlock.FACING)
                : Direction.NORTH;
    }

    // ------------------------------------------------------ holding lights

    /** Last known departure time per holding-light position (for the green 15 s window). */
    private static final java.util.Map<Long, Long> LAST_DEPARTURE = new java.util.HashMap<>();

    /** Drops all per-position state (called on disconnect so nothing leaks across worlds). */
    static void clearWorldState() {
        MtaSignPainter.clear();
        LAST_DEPARTURE.clear();
        SIGN_PANELS.clear();
        RouteBullets.clearCache();
        lastNameInput = null;
        lastNameUpper = "";
    }

    /**
     * One-entry memo for {@code name.toUpperCase()}. Station names are drawn
     * upper-case on every mosaic and name board, every frame, and a whole
     * station's worth of columns share one name.
     */
    private static String lastNameInput;
    private static String lastNameUpper = "";

    private static String upperCase(String name) {
        if (!name.equals(lastNameInput)) {
            lastNameInput = name;
            lastNameUpper = name.toUpperCase();
        }
        return lastNameUpper;
    }

    /**
     * Three round lenses on both faces of the hanging box. Yellow: lit from
     * {@code on} seconds before arrival until {@code off} seconds before
     * departure (held trains keep it lit, since MTR pushes the departure time
     * back). Green: solid from {@code on} seconds before departure until
     * {@code off} seconds after the train has gone. Both edges default to the
     * light's own timing and are adjustable per block with the MTR brush.
     *
     * <p>A yellow light may additionally follow the addon's platform hold rules
     * (Feature 1): while a rule is actually holding a train at its platform the
     * lenses are lit, and in {@code ONLY} mode that is all the light ever does.
     * Every state of every holding light is solid — a lamp on a platform is
     * either on or it is off.</p>
     */
    private void paintHoldingLight(StationDecorBlockEntity entity, MatrixStack matrices,
                                   VertexConsumerProvider vertexConsumers,
                                   com.stationannouncer.mtr.HoldingLightBlock light) {
        boolean green = light.green;
        // Timing is per block: the brush can move both edges of the window.
        long onMillis = 1000L * entity.lightSecondsOr(entity.getLightOnSeconds(), light.defaultOnSeconds());
        long offMillis = 1000L * entity.lightSecondsOr(entity.getLightOffSeconds(), light.defaultOffSeconds());
        long platformId = resolvePlatform(entity);
        StationDecorBlockEntity.HoldIndicator holdMode =
                green ? StationDecorBlockEntity.HoldIndicator.OFF : entity.getHoldIndicator();
        boolean active = false;
        if (platformId != 0 && holdMode != StationDecorBlockEntity.HoldIndicator.ONLY) {
            long offset = org.mtr.mod.data.ArrivalsCacheClient.INSTANCE.getMillisOffset();
            long now = System.currentTimeMillis();
            Long storedDeparture = LAST_DEPARTURE.get(entity.getPos().asLong());
            for (org.mtr.core.operation.ArrivalResponse arrival
                    : MtrDataCache.arrivalsForPlatform(entity.getPos().asLong(), platformId)) {
                long arrivalLocal = arrival.getArrival() - offset;
                long departureLocal = arrival.getDeparture() - offset;
                if (green) {
                    // Remember the upcoming departure so the window survives
                    // the arrival entry disappearing once the train leaves.
                    if (departureLocal >= now) {
                        LAST_DEPARTURE.put(entity.getPos().asLong(), departureLocal);
                        storedDeparture = departureLocal;
                    }
                } else if (now >= arrivalLocal - onMillis && now <= departureLocal - offMillis) {
                    active = true;
                }
                break; // only the first (current/next) arrival matters
            }
            if (green && storedDeparture != null
                    && now >= storedDeparture - onMillis && now <= storedDeparture + offMillis) {
                active = true; // solid "time to leave"
            }
        }

        // A dispatcher hold overrides the timetable: the schedule says go, the
        // rule says wait, so the lenses stay lit for as long as the hold lasts.
        if (holdMode.followsHoldRules() && platformId != 0
                && com.stationannouncer.client.mtraddon.ClientHoldState.isHeld(platformId)) {
            active = true;
        }

        int lit = green ? 0xFF38E464 : 0xFFFFC03C;
        int dark = green ? 0xFF15321D : 0xFF3A3220;
        int lens = active ? lit : dark;
        for (int side = 0; side < 2; side++) {
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // Lens face of the box (model x 3..13, y 9..13, z 6..10).
            matrices.translate(0.3125, 13.0 / 16.0, -0.125 - 0.003);
            matrices.scale(-UNIT, -UNIT, UNIT);
            CanvasPainter painter = new CanvasPainter(matrices, vertexConsumers);
            for (float cx : LENS_CENTERS) {
                painter.circleBullet(cx, 8, 4.5f, lens, "", false);
                if (active) {
                    painter.circleBullet(cx, 8, 3.0f, green ? 0xFFA0FFC0 : 0xFFFFE49A, "", false);
                }
            }
            matrices.pop();
        }
    }

    /** Centers of the three lenses, in canvas units. */
    private static final float[] LENS_CENTERS = {8, 20, 32};

    /** Configured platform id (stored via the brush picker) or the closest platform; 0 = none. */
    private static long resolvePlatform(StationDecorBlockEntity entity) {
        String stored = entity.getCustomName();
        if (!stored.isEmpty()) {
            try {
                long id = Long.parseLong(stored.trim());
                if (org.mtr.mod.client.MinecraftClientData.getInstance().platformIdMap.containsKey(id)) {
                    return id;
                }
            } catch (NumberFormatException ignored) {
                // fall through to auto-detection
            }
        }
        return MtrDataCache.closestPlatform(entity.getPos(), 8);
    }

    // -------------------------------------------------------- railing sign

    /** Longest run of adjacent sign segments merged into one panel. */
    private static final int MAX_SIGN_RUN = 8;

    /**
     * A merged sign panel: how many segments it spans (0 = this segment draws
     * nothing), its text, which faces carry a sign and the route bullets on
     * each face.
     *
     * <p>Every segment of a run can be brushed, so the run has to agree on one
     * answer: a face is off when ANY segment says off (switching a face off
     * anywhere switches the whole merged panel), and the bullets come from the
     * first segment that has any — the same "first one that says something
     * wins" rule the custom name follows.</p>
     */
    private record SignPanel(int run, com.stationannouncer.mtr.sign.SignFaces faces) {
    }

    /**
     * Walking the run costs up to eight block-state lookups plus a block
     * entity lookup per segment, and the answer only changes when somebody
     * builds or renames — so it is resolved a couple of times a second
     * instead of every frame.
     */
    private static final java.util.Map<Long, SignPanel> SIGN_PANELS = new java.util.HashMap<>();
    private static final long SIGN_PANEL_TTL_MS = 500;
    private static long signPanelExpiry;

    private static SignPanel signPanel(StationDecorBlockEntity entity, net.minecraft.client.world.ClientWorld world,
                                       net.minecraft.util.math.BlockPos pos, String autoName) {
        long now = System.currentTimeMillis();
        if (now >= signPanelExpiry) {
            SIGN_PANELS.clear();
            signPanelExpiry = now + SIGN_PANEL_TTL_MS;
        }
        SignPanel cached = SIGN_PANELS.get(pos.asLong());
        if (cached != null) {
            return cached;
        }
        // The run is perpendicular to the face the panel looks at.
        Direction frontFace = com.stationannouncer.mtr.RailingSignBlock.frontOf(entity.getCachedState());
        Direction negDir = frontFace.rotateYCounterclockwise();
        Direction posDir = frontFace.rotateYClockwise();

        SignPanel panel;
        // Only the first segment of a contiguous run draws (the merged panel).
        if (world.getBlockState(pos.offset(negDir)).getBlock() instanceof com.stationannouncer.mtr.RailingSignBlock) {
            panel = new SignPanel(0, null);
        } else {
            int run = 1;
            while (run < MAX_SIGN_RUN
                    && world.getBlockState(pos.offset(posDir, run)).getBlock() instanceof com.stationannouncer.mtr.RailingSignBlock) {
                run++;
            }
            // The first segment with a saved sign wins; else the merged legacy
            // fields (a custom name typed on ANY segment beats the auto name).
            panel = new SignPanel(run, MtaSignPainter.legacyFaces(world, pos, posDir, run,
                    com.stationannouncer.mtr.sign.LegacySigns.Kind.RAILING));
        }
        SIGN_PANELS.put(pos.asLong(), panel);
        return panel;
    }

    /** Canvas z of the panel's two faces: model x 5..11 either side of the railing's centre plane. */
    private static final float PANEL_FRONT_Z = 0.0f;
    private static final float PANEL_CENTRE_Z = 12.25f;
    private static final float PANEL_BACK_Z = 24.5f;

    /**
     * How far in front of the panel face its inner keyline sits. Both are
     * quads in the SAME debug-quad layer, and the hanging board's z-fighting
     * cost us a lesson here: 0.001 blocks apart is not enough. 0.4 canvas
     * units is ~0.006 blocks.
     */
    private static final float KEYLINE_STANDOFF = 0.4f;

    /** How far the slab's lids clear the rails they meet, in canvas units (~0.005 blocks). */
    private static final float SLAB_OVERSHOOT = 0.3f;

    /**
     * The black station-name panel set into the entrance railing. It is a
     * SOLID slab, not two facing sheets: the two faces sit at ±3/16 from the
     * railing's centre plane (inside the post width, so nothing z-fights) and
     * the space between them is filled, which is what stops the lettering
     * reading as though it were floating in mid-air with the balusters showing
     * through. Adjacent sign segments merge: the run's first block draws one
     * continuous panel across all of them, so long station names get the room
     * they need.
     *
     * <p>Each face is independent — it can be switched off (that side then
     * shows plain railing, and the slab stops at the centre plane) and carries
     * its own route bullets.</p>
     */
    private void paintRailingSign(StationDecorBlockEntity entity, MatrixStack matrices,
                                  VertexConsumerProvider vertexConsumers, String autoName) {
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null) {
            return;
        }
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        SignPanel panel = signPanel(entity, world, pos, autoName);
        if (panel.run() == 0) {
            return; // not the first segment of the run: the first one draws it all
        }
        com.stationannouncer.mtr.sign.SignSpec frontSpec = panel.faces().frontSpec();
        com.stationannouncer.mtr.sign.SignSpec backSpec = panel.faces().backSpec();
        boolean front = frontSpec != null;
        boolean back = backSpec != null;
        if (!front && !back) {
            return; // both faces off: a plain railing segment
        }
        int run = panel.run();

        float panelWidth = 64 * run - 8;           // canvas units (1 px margin each end)
        float halfWidthBlocks = (16 * run - 2) / 32.0f;
        float centerOffset = (run - 1) / 2.0f;     // run center, in blocks from this segment

        for (int side = 0; side < 2; side++) {
            boolean thisSide = side == 0 ? front : back;
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // Panel: y 6..18 (48 canvas units tall), spanning the whole run.
            matrices.translate((side == 0 ? centerOffset : -centerOffset) + halfWidthBlocks,
                    1.125, -0.1875 - 0.004);
            matrices.scale(-UNIT, -UNIT, UNIT);
            CanvasPainter painter = new CanvasPainter(matrices, vertexConsumers);

            // The slab itself is drawn once, from the first side's frame: a face
            // that is switched off stops the mass at the railing's centre plane.
            if (side == 0) {
                // The slab OVERSHOOTS the panel's 48 units top and bottom: the
                // railing's balusters end at exactly model y 6 and y 18, and a
                // lid flush with them would be coplanar with the rails they meet.
                // Overshooting buries those faces inside the slab instead.
                CanvasPainter.box(vertexConsumers.getBuffer(CanvasPainter.layer()),
                        matrices.peek().getPositionMatrix(),
                        0, -SLAB_OVERSHOOT, front ? PANEL_FRONT_Z : PANEL_CENTRE_Z,
                        panelWidth, 48 + SLAB_OVERSHOOT, back ? PANEL_BACK_Z : PANEL_CENTRE_Z,
                        BOARD_BLACK);
            }
            if (thisSide) {
                // The face is one canvas unit inside the slab's edge all round.
                matrices.translate(1, 1, -KEYLINE_STANDOFF);
                // A resized plate is a slab of its own, back to the railing's centre plane.
                MtaSignPainter.plateSlab(matrices, vertexConsumers, side == 0 ? frontSpec : backSpec,
                        panelWidth - 2, 46, (PANEL_CENTRE_Z + KEYLINE_STANDOFF) * UNIT, false);
                MtaSignPainter.paintFace(matrices, vertexConsumers, side == 0 ? frontSpec : backSpec,
                        panelWidth - 2, 46, pos);
            }
            matrices.pop();
        }
    }

    /**
     * Bullet geometry on a 48-unit-tall panel, in canvas units.
     *
     * <p>The bullets sit UNDER the station name, left-aligned and small — the
     * real entrance signs read that way ("Borough Hall Station" over a row of
     * small ② ③ discs), not as one big disc beside the name.</p>
     */
    private static final float BULLET_DIAMETER = 13;
    private static final float BULLET_GAP = 3;
    /** Left margin for both the name and the bullet row, so their edges line up. */
    private static final float SIGN_LEFT = 9;
    private static final float SIGN_BOTTOM = 5;
    /** The bullet row never takes more than this share of the panel width. */
    private static final float BULLET_MAX_SHARE = 0.8f;

    /**
     * One face of the sign: the station name, and beneath it the route bullets
     * in a left-aligned row.
     */
    private void paintRailingFace(CanvasPainter painter, String text, java.util.List<String> routes, float panelWidth) {
        int count = routes.size();
        float maxWidth = Math.max(20, panelWidth - 2 * SIGN_LEFT);

        float diameter = BULLET_DIAMETER;
        float gap = BULLET_GAP;
        if (count > 0) {
            float rowWidth = count * diameter + (count - 1) * gap;
            float allowed = maxWidth * BULLET_MAX_SHARE;
            if (rowWidth > allowed) {
                float scale = allowed / rowWidth;
                diameter *= scale;
                gap *= scale;
            }
        }

        // The name gets whatever height the bullet row does not need.
        float bulletBand = count > 0 ? diameter + SIGN_BOTTOM + 2 : 0;
        float nameHeight = 48 - bulletBand;

        float size = 13;
        java.util.List<String> lines;
        if (painter.width(text, size) <= maxWidth) {
            lines = java.util.List.of(text);
        } else {
            size = 9;
            java.util.List<String> wrapped = painter.wrap(text, size, maxWidth);
            if (wrapped.size() == 1) {
                // one very long word: shrink it onto a single line instead
                size = Math.max(5, maxWidth / Math.max(1, painter.width(text, 1)));
                lines = java.util.List.of(text);
            } else {
                lines = java.util.List.of(painter.trimToWidth(wrapped.get(0), size, maxWidth),
                        painter.trimToWidth(wrapped.get(1), size, maxWidth));
            }
        }

        if (lines.size() == 1) {
            painter.text(lines.get(0), SIGN_LEFT, nameHeight / 2 - size / 2.0f, size, TEXT_WHITE);
        } else {
            painter.text(lines.get(0), SIGN_LEFT, nameHeight / 2 - size - 1, size, TEXT_WHITE);
            painter.text(lines.get(1), SIGN_LEFT, nameHeight / 2 + 1, size, TEXT_WHITE);
        }

        float bulletY = 48 - SIGN_BOTTOM - diameter / 2.0f;
        float bulletX = SIGN_LEFT + diameter / 2.0f;
        for (String routeName : routes) {
            RouteBullets.Bullet bullet = RouteBullets.bulletFor(routeName);
            if (RouteBullets.isNoEntry(routeName)) {
                painter.prohibitionBullet(bulletX, bulletY, diameter / 2.0f, bullet.color());
            } else {
                painter.routeBullet(bulletX, bulletY, diameter / 2.0f, bullet);
            }
            bulletX += diameter + gap;
        }
    }

    /**
     * The lit entrance sign box under a stair hood: model box x 0..16, y 12..22,
     * z 2..5 (the near side, toward FACING), so the front face sits at local
     * z -0.375 and the back at -0.1875. Canvas 56 x 40 units. Layout follows
     * the Van Siclen Av photo: route bullets on the left, the name beside
     * them; without bullets the name is centred. Each face has its own
     * on/off flag and bullet list, now edited in the sign editor (SignEditScreen).
     */
    private void paintEntranceSign(StationDecorBlockEntity entity, MatrixStack matrices,
                                   VertexConsumerProvider vertexConsumers, String autoName) {
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null) {
            return;
        }
        // Adjacent sign cells with the same facing merge into one panel drawn
        // by the run's first cell (the one with no sign on its negDir side).
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        Direction facing = entity.getCachedState().get(FacingDecorBlock.FACING);
        Direction negDir = facing.rotateYCounterclockwise();
        Direction posDir = facing.rotateYClockwise();
        if (isEntranceSign(world.getBlockState(pos.offset(negDir)), facing)) {
            return;
        }
        int run = 1;
        while (run < MAX_SIGN_RUN && isEntranceSign(world.getBlockState(pos.offset(posDir, run)), facing)) {
            run++;
        }
        com.stationannouncer.mtr.sign.SignFaces faces = MtaSignPainter.legacyFaces(world, pos, posDir, run,
                com.stationannouncer.mtr.sign.LegacySigns.Kind.ENTRANCE);
        float w = 64 * run - 4;                 // 2 px margin at each end of the merged box
        float h = 40;
        float halfWidthBlocks = (16 * run - 1) / 32.0f;
        float centerOffset = (run - 1) / 2.0f;
        for (int side = 0; side < 2; side++) {
            com.stationannouncer.mtr.sign.SignSpec spec = side == 0 ? faces.frontSpec() : faces.backSpec();
            if (spec == null) {
                continue;
            }
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // front face at local z -0.375 (viewer on -Z); the back face is at
            // -0.1875 and after the 180-degree turn sits at +0.1875 with its
            // normal toward the new -Z, so its canvas goes just inside that
            matrices.translate((side == 0 ? centerOffset : -centerOffset) + halfWidthBlocks, 22.0 / 16.0,
                    side == 0 ? -0.375 - 0.004 : 0.1875 - 0.004);
            matrices.scale(-UNIT, -UNIT, UNIT);
            matrices.translate(1, 1, 0);
            // The box is 3 px deep (model z 2..5): a resized plate reaches its centre plane.
            MtaSignPainter.plateSlab(matrices, vertexConsumers, spec, w - 2, h - 2, 1.5f / 16.0f + 0.004f, false);
            MtaSignPainter.paintFace(matrices, vertexConsumers, spec, w - 2, h - 2, pos);
            matrices.pop();
        }
    }

    private static boolean isEntranceSign(net.minecraft.block.BlockState state, Direction facing) {
        return state.getBlock() instanceof com.stationannouncer.mtr.ElEntranceSignBlock
                && state.get(FacingDecorBlock.FACING) == facing;
    }

    /** MTR names can be "English|Other Language" — display the first part. */
    private static String firstLang(String raw) {
        if (raw == null) {
            return "";
        }
        int split = raw.indexOf('|');
        return (split >= 0 ? raw.substring(0, split) : raw).trim();
    }

    // ------------------------------------------------------------- mosaic

    /** Longest run of adjacent mosaic blocks merged into one band. */
    private static final int MAX_MOSAIC_RUN = 8;

    /** A merged mosaic band: how many blocks it spans (0 = this block draws nothing) and its text. */
    private record MosaicPanel(int run, String text) {
    }

    /** Same cheap TTL cache as the railing sign — the answer only changes when somebody builds or renames. */
    private static final java.util.Map<Long, MosaicPanel> MOSAIC_PANELS = new java.util.HashMap<>();
    private static long mosaicPanelExpiry;

    /**
     * Resolves the merged band this mosaic belongs to. Neighbours count only
     * when they are mosaics facing the same way, so two back-to-back signs on
     * opposite walls never merge into one another.
     *
     * <p>The band is drawn by the block at the run's start, centred on the
     * run — which is what lets an even-length run centre on a seam (two
     * blocks centre across 4 blocks' worth of wall) instead of always being
     * symmetric about one block's middle.</p>
     */
    private static MosaicPanel mosaicPanel(StationDecorBlockEntity entity, Direction facing, String autoName) {
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null) {
            return new MosaicPanel(1, autoName);
        }
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        long now = System.currentTimeMillis();
        if (now >= mosaicPanelExpiry) {
            MOSAIC_PANELS.clear();
            mosaicPanelExpiry = now + SIGN_PANEL_TTL_MS;
        }
        MosaicPanel cached = MOSAIC_PANELS.get(pos.asLong());
        if (cached != null) {
            return cached;
        }

        // The band runs along the wall, i.e. perpendicular to the facing:
        // local +X in the rotated render frame is facing.rotateYClockwise().
        Direction posDir = facing.rotateYClockwise();
        Direction negDir = facing.rotateYCounterclockwise();

        MosaicPanel panel;
        if (isMosaicFacing(world, pos.offset(negDir), facing)) {
            panel = new MosaicPanel(0, ""); // a block further back draws the whole band
        } else {
            int run = 1;
            while (run < MAX_MOSAIC_RUN && isMosaicFacing(world, pos.offset(posDir, run), facing)) {
                run++;
            }
            // A custom name typed on ANY block of the run wins over the auto name.
            String custom = entity.getCustomName();
            for (int i = 1; i < run && custom.isEmpty(); i++) {
                if (world.getBlockEntity(pos.offset(posDir, i)) instanceof StationDecorBlockEntity other) {
                    custom = other.getCustomName();
                }
            }
            panel = new MosaicPanel(run, !custom.isEmpty() ? custom : autoName);
        }
        MOSAIC_PANELS.put(pos.asLong(), panel);
        return panel;
    }

    /** True when the block at {@code pos} is a mosaic mounted the same way as its neighbour. */
    private static boolean isMosaicFacing(net.minecraft.client.world.ClientWorld world,
                                          net.minecraft.util.math.BlockPos pos, Direction facing) {
        net.minecraft.block.BlockState state = world.getBlockState(pos);
        return state.getBlock() instanceof StationDecorBlock
                && state.contains(StationDecorBlock.FACING)
                && state.get(StationDecorBlock.FACING) == facing;
    }

    /**
     * The classic mosaic frieze: cream tile field, station-color border tile
     * rows, dark lettering. The band auto-sizes to the name (never narrower
     * than the run it spans) and is centred on the run, so it extends evenly
     * past both ends however many blocks were placed.
     */
    private void paintMosaic(MatrixStack matrices, VertexConsumerProvider vertexConsumers,
                             String name, int color, int run) {
        String text = upperCase(name.isEmpty() ? "BAKER CITY" : name);
        // The band paints directly onto the wall behind the block: 0.01 in
        // front of the wall face (local +0.5) so nothing z-fights. The X shift
        // moves the origin to the RUN's centre — half a block per extra block,
        // which is exactly the seam for an even-length run.
        matrices.push();
        matrices.translate((run - 1) / 2.0, 1.0, 0.5 - 0.01);
        matrices.scale(-UNIT, -UNIT, UNIT);
        CanvasPainter painter = new CanvasPainter(matrices, vertexConsumers);

        float textSize = 26;
        float textWidth = painter.width(text, textSize);
        // Snap the band to whole 8-unit tiles so the border pattern always
        // fits exactly (no partial tiles, nothing hanging past the edges).
        float bandWidth = (float) (Math.ceil(Math.max(64.0 * run, textWidth + 40) / 8.0) * 8.0);
        float left = -bandWidth / 2.0f;
        float right = bandWidth / 2.0f;

        // Grout backing for the whole frame, then individual border tiles
        // inset by the grout gap — the frame reads as real small tiles.
        painter.quad(left, 0, right, 64, 0.0f, darken(color));
        for (float x = left; x < right - 0.1f; x += 8) {
            painter.quad(x + 0.4f, 0.4f, x + 7.6f, 7.6f, -0.1f, color);       // top row
            painter.quad(x + 0.4f, 56.4f, x + 7.6f, 63.6f, -0.1f, color);     // bottom row
        }
        for (float y = 8; y < 56 - 0.1f; y += 8) {
            painter.quad(left + 0.4f, y + 0.4f, left + 7.6f, y + 7.6f, -0.1f, color);   // left column
            painter.quad(right - 7.6f, y + 0.4f, right - 0.4f, y + 7.6f, -0.1f, color); // right column
        }

        // Cream field with its own grout grid.
        painter.quad(left + 8, 8, right - 8, 56, -0.1f, MOSAIC_FIELD);
        for (float x = left + 8; x <= right - 8 + 0.1f; x += 8) {
            painter.quad(Math.max(x - 0.4f, left + 8), 8, Math.min(x + 0.4f, right - 8), 56, -0.2f, MOSAIC_GROUT);
        }
        for (float y = 16; y <= 48; y += 8) {
            painter.quad(left + 8, y - 0.4f, right - 8, y + 0.4f, -0.2f, MOSAIC_GROUT);
        }

        painter.textCentered(text, 0, 32 - textSize / 2.0f, textSize, MOSAIC_TEXT);
        matrices.pop();
    }

    private static int darken(int argb) {
        int r = (argb >> 16 & 0xFF) * 3 / 4;
        int g = (argb >> 8 & 0xFF) * 3 / 4;
        int b = (argb & 0xFF) * 3 / 4;
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    // ------------------------------------------------------------- column

    /**
     * The black station-name board on both flange faces of a named column
     * (the column body itself, including the station-color tint, comes from
     * the block model and color provider).
     */
    /** Column name plate: 0.6 px of steel standing off the flange, the painted face a hair in front of it. */
    private static final float COLUMN_PLATE_DEPTH = 0.0375f;
    private static final float COLUMN_FACE_STANDOFF = 0.008f;

    private void paintColumnBoard(StationDecorBlockEntity entity, MatrixStack matrices,
                                  VertexConsumerProvider vertexConsumers, float offset, float width, float height) {
        // Name board on both wide faces; the face plane comes from the block
        // (iron column flange 0.25, the slim el column 0.1875). Content goes
        // through the sign layout like every other text sign, so a long name
        // stacks onto two lines and a step-free station carries the symbol.
        com.stationannouncer.mtr.sign.SignFaces faces = com.stationannouncer.mtr.sign.LegacySigns.of(entity);
        for (int side = 0; side < 2; side++) {
            com.stationannouncer.mtr.sign.SignSpec spec = side == 0 ? faces.frontSpec() : faces.backSpec();
            if (spec == null) {
                continue;
            }
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // Board centred on the column, top at model y 12 (0.75) for the
            // 16-tall board; smaller boards keep the same centre line (y 10).
            float centreY = 0.625f;
            matrices.translate(width * UNIT / 2.0f, centreY + height * UNIT / 2.0f,
                    -offset - COLUMN_PLATE_DEPTH - COLUMN_FACE_STANDOFF);
            matrices.scale(-UNIT, -UNIT, UNIT);
            // The plate itself is geometry drawn here, not part of the block
            // model, so it follows the sign's own plate size: a real slab from
            // the painted face back into the flange. Where the plate is wider
            // than the column, its back face is what you see from behind.
            MtaSignPainter.plateSlab(matrices, vertexConsumers, spec, width, height,
                    COLUMN_FACE_STANDOFF + COLUMN_PLATE_DEPTH + 0.004f, true);
            MtaSignPainter.paintFace(matrices, vertexConsumers, spec, width, height, entity.getPos());
            matrices.pop();
        }
    }

    // ------------------------------------------------------- el wall sign

    /**
     * The windscreen name band: one black board across a contiguous run of
     * sign courses (same facing), on the RIDER (facing) side only. The panel
     * sits at model z 14.2..15.8; after the caller's translate+rotate the
     * viewer is on local -Z and model z maps to local z/16 - 0.5, so the
     * board is painted at 14.2/16 - 0.5 = 0.3875 pushed 0.006 toward the
     * viewer. The run extends toward facing.rotateYClockwise(), which is
     * local +X; canvas x grows toward local -X, hence the translate to the
     * run's far end. Only the run's first segment (nothing at the
     * counter-clockwise side) draws.
     */
    private void paintEdgeSign(StationDecorBlockEntity entity, MatrixStack matrices,
                               VertexConsumerProvider vertexConsumers, Direction facing, Station station,
                               float topPx, float heightUnits, float frontPx,
                               java.util.function.Predicate<net.minecraft.block.BlockState> family) {
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null) {
            return;
        }
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        Direction negDir = facing.rotateYCounterclockwise();
        Direction posDir = facing.rotateYClockwise();
        if (isEdgeSign(world.getBlockState(pos.offset(negDir)), facing, family)) {
            return;
        }
        int run = 1;
        while (run < MAX_SIGN_RUN && isEdgeSign(world.getBlockState(pos.offset(posDir, run)), facing, family)) {
            run++;
        }
        com.stationannouncer.mtr.sign.SignSpec spec = MtaSignPainter.legacyFaces(world, pos, posDir, run,
                com.stationannouncer.mtr.sign.LegacySigns.Kind.BOARD).frontSpec();

        float panelWidth = 64 * run - 8;
        float halfWidthBlocks = (16 * run - 2) / 32.0f;
        float centerOffset = (run - 1) / 2.0f;
        matrices.push();
        // Board y 3..13 of the course (40 units tall), 1 px in from the run ends.
        matrices.translate(centerOffset + halfWidthBlocks, topPx / 16.0, frontPx / 16.0 - 0.5 - 0.006);
        matrices.scale(-UNIT, -UNIT, UNIT);
        // The band is 1.6 px of model (z 14.2..15.8); a resized plate is a slab of the same depth.
        MtaSignPainter.plateSlab(matrices, vertexConsumers, spec, panelWidth, heightUnits, 1.6f / 16.0f + 0.006f, false);
        MtaSignPainter.paintFace(matrices, vertexConsumers, spec, panelWidth, heightUnits, pos);
        matrices.pop();
    }

    private static boolean isEdgeSign(net.minecraft.block.BlockState state, Direction facing,
                                      java.util.function.Predicate<net.minecraft.block.BlockState> family) {
        return family.test(state)
                && state.get(com.stationannouncer.block.FacingDecorBlock.FACING) == facing;
    }

    // ------------------------------------------------- ESI name windscreen

    /**
     * The black sign along the top of an ESI windscreen run (Astoria Blvd): one
     * canvas from the inner face of the run's left end post to its right end
     * post, both faces. Only the upper cell with nothing on its LEFT (model -x)
     * paints; the run grows toward model +x. Sign box (gen_esi_windscreen.py):
     * upper-cell y 7..14.5, z 7.3..8.7 - centred on z 8, so the back face reuses
     * the front's numbers after the 180 turn, exactly like the standing name board.
     */
    private void paintWindscreenSign(StationDecorBlockEntity entity, MatrixStack matrices,
                                     VertexConsumerProvider vertexConsumers) {
        net.minecraft.block.BlockState state = entity.getCachedState();
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        if (world == null || !com.stationannouncer.mtr.EsiWindscreenSignBlock.sameSign(state, state)) {
            return;
        }
        Direction posDir = state.get(com.stationannouncer.block.FacingDecorBlock.FACING).rotateYClockwise();
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        if (com.stationannouncer.mtr.EsiWindscreenSignBlock.sameSign(state, world.getBlockState(pos.offset(posDir.getOpposite())))) {
            return;
        }
        int run = 1;
        while (run < MAX_SIGN_RUN
                && com.stationannouncer.mtr.EsiWindscreenSignBlock.sameSign(state, world.getBlockState(pos.offset(posDir, run)))) {
            run++;
        }
        com.stationannouncer.mtr.sign.SignFaces faces = MtaSignPainter.legacyFaces(world, pos, posDir, run,
                com.stationannouncer.mtr.sign.LegacySigns.Kind.WINDSCREEN);
        float width = com.stationannouncer.mtr.EsiWindscreenSignBlock.signWidth(run);
        float height = com.stationannouncer.mtr.EsiWindscreenSignBlock.SIGN_HEIGHT;
        float halfWidthBlocks = width / 2.0f * UNIT;
        float centreOffset = (run - 1) / 2.0f;
        for (int side = 0; side < 2; side++) {
            com.stationannouncer.mtr.sign.SignSpec spec = side == 0 ? faces.frontSpec() : faces.backSpec();
            if (spec == null) {
                continue;
            }
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            matrices.translate((side == 0 ? centreOffset : -centreOffset) + halfWidthBlocks,
                    com.stationannouncer.mtr.EsiWindscreenSignBlock.SIGN_TOP / 16.0f,
                    com.stationannouncer.mtr.EsiWindscreenSignBlock.SIGN_FRONT / 16.0f - 0.5f - 0.004f);
            matrices.scale(-UNIT, -UNIT, UNIT);
            // a resized plate is a slab back to the sign's centre plane (0.7 px)
            MtaSignPainter.plateSlab(matrices, vertexConsumers, spec, width, height, 0.7f / 16.0f + 0.004f, false);
            MtaSignPainter.paintFace(matrices, vertexConsumers, spec, width, height, pos);
            matrices.pop();
        }
    }

    // ------------------------------------------------------- el name board

    /**
     * The elevated platform's black name board: white text on the block-model
     * plate (the plate itself is geometry; only the letters are painted here).
     *
     * <p>The plate is 14 x 7 model px on every mount — x 1..15, 7 px tall,
     * 1.2 px thick — so the canvas is always 56 x 28 units (64 units/block)
     * and the text fitting never changes. Only the plate's TOP y and FRONT z
     * move with MOUNT (see {@code NAME_BOARD_PLATE} in
     * {@code tools/gen_el_assets.py} — the same table):
     * <pre>
     *   standing  y 6..13  z 7.4..8.6   top 13   front 7.4   both faces
     *   hanging   y 5..12  z 7.4..8.6   top 12   front 7.4   both faces
     *   wall      y 5..12  z 13.8..15   top 12   front 13.8  front only
     * </pre>
     * Canvas math: after the caller's {@code translate(0.5, 0, 0.5)} +
     * {@code rotate(180 - facing)} the viewer sits on local -Z, so model
     * coordinate m maps to local m/16 - 0.5. The canvas origin is therefore
     * (x 15 → 0.4375, y top/16, z front/16 - 0.5) pushed 0.008 toward the
     * viewer, and {@code scale(-UNIT, -UNIT, UNIT)} grows canvas x toward
     * model x 1 and canvas y downward. The BACK face reuses the same numbers
     * because the standing and hanging plates are centred on z = 8: rotating
     * 180° about Y negates local x and z, so the identical translate lands on
     * the far face. The wall plate is NOT centred (it is against the wall),
     * which is exactly why it is drawn one-sided.
     */
    private void paintElNameBoard(StationDecorBlockEntity entity, MatrixStack matrices,
                                  VertexConsumerProvider vertexConsumers,
                                  com.stationannouncer.mtr.ElNameBoardBlock.Mount mount) {
        // el_sign boards side by side are ONE sign: the segment with nothing on
        // its LEFT (facing.rotateYCounterclockwise(), local -X) paints the whole
        // run, 1 px in from the run's two ends; the others draw nothing.
        net.minecraft.block.BlockState state = entity.getCachedState();
        net.minecraft.client.world.ClientWorld world = net.minecraft.client.MinecraftClient.getInstance().world;
        int run = 1;
        com.stationannouncer.mtr.sign.SignFaces faces;
        if (world != null && state.getBlock() instanceof com.stationannouncer.mtr.ElNameBoardBlock board && board.merges()) {
            Direction facing = state.get(com.stationannouncer.block.FacingDecorBlock.FACING);
            Direction posDir = facing.rotateYClockwise();
            net.minecraft.util.math.BlockPos pos = entity.getPos();
            if (com.stationannouncer.mtr.ElNameBoardBlock.sameSign(state, world.getBlockState(pos.offset(posDir.getOpposite())))) {
                return;
            }
            while (run < MAX_SIGN_RUN
                    && com.stationannouncer.mtr.ElNameBoardBlock.sameSign(state, world.getBlockState(pos.offset(posDir, run)))) {
                run++;
            }
            faces = MtaSignPainter.legacyFaces(world, pos, posDir, run, com.stationannouncer.mtr.sign.LegacySigns.Kind.BOARD);
        } else {
            faces = com.stationannouncer.mtr.sign.LegacySigns.of(entity);
        }
        float width = 64 * run - 8;
        float halfWidthBlocks = (16 * run - 2) / 32.0f;
        float centreOffset = (run - 1) / 2.0f;
        boolean wall = mount == com.stationannouncer.mtr.ElNameBoardBlock.Mount.WALL;
        float top = mount == com.stationannouncer.mtr.ElNameBoardBlock.Mount.STANDING ? 13.0f : 12.0f;
        float front = wall ? 13.8f : 7.4f;
        int sides = wall ? 1 : 2;
        for (int side = 0; side < sides; side++) {
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // The run grows toward local +X; seen from behind (rotated 180) that is -X.
            matrices.translate((side == 0 ? centreOffset : -centreOffset) + halfWidthBlocks,
                    top / 16.0f, front / 16.0f - 0.5 - 0.008);
            matrices.scale(-UNIT, -UNIT, UNIT);
            // Plate 1.2 px thick: to the wall when wall-mounted, to the centre plane otherwise.
            MtaSignPainter.plateSlab(matrices, vertexConsumers, side == 0 ? faces.frontSpec() : faces.backSpec(),
                    width, 28, (wall ? 1.2f : 0.6f) / 16.0f + 0.008f, false);
            MtaSignPainter.paintFace(matrices, vertexConsumers, side == 0 ? faces.frontSpec() : faces.backSpec(),
                    width, 28, entity.getPos());
            matrices.pop();
        }
    }

    // ------------------------------------------------------ employee doors

    private static final int DOOR_PLATE_FACE = 0xFFE9E7E1;
    private static final int DOOR_PLATE_BORDER = 0xFF3A3A3C;
    private static final int DOOR_PLATE_TEXT = 0xFF17171B;

    /**
     * The label plate on an employees-only door, drawn on both faces at eye
     * level. The block entity sits on the LOWER half, so the plate is painted a
     * block and a half up, on the upper leaf ({@code rendersOutsideBoundingBox}
     * is already true for this renderer). An empty label draws nothing — that
     * is the door's "blank" option.
     */
    private void paintDoorLabel(StationDecorBlockEntity entity, MatrixStack matrices,
                                VertexConsumerProvider vertexConsumers) {
        String label = entity.getCustomName();
        if (label.isEmpty()) {
            return;
        }
        // Plate proportions in canvas units (64/block): sized to the leaf's
        // panel width (11 px = 44 units), one text line tall.
        final float plateWidth = 44;
        final float plateHeight = 12;
        matrices.push();
        matrices.translate(0.5, 0.0, 0.5);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f - facingOf(entity).asRotation()));
        // An open leaf is the closed geometry swung 90° about the hinge at
        // model (3, 8) — local x −0.3125, z 0. The plate rides the leaf, so it
        // takes the exact same turn before either face is painted.
        var doorState = entity.getCachedState();
        if (doorState.contains(com.stationannouncer.mtr.EmployeeDoorBlock.OPEN)
                && doorState.get(com.stationannouncer.mtr.EmployeeDoorBlock.OPEN)) {
            final float hingeX = 3.0f / 16.0f - 0.5f;
            matrices.translate(hingeX, 0.0, 0.0);
            matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(90.0f));
            matrices.translate(-hingeX, 0.0, 0.0);
        }
        for (int side = 0; side < 2; side++) {
            matrices.push();
            if (side == 1) {
                matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f));
            }
            // Leaf faces sit at local ±(9.5/16 − 0.5); the plate floats just proud.
            matrices.translate(plateWidth / 2.0f * UNIT, 1.55, -(0.09375f + 0.004f));
            matrices.scale(-UNIT, -UNIT, UNIT);
            CanvasPainter painter = new CanvasPainter(matrices, vertexConsumers);
            painter.quad(0, 0, plateWidth, plateHeight, 0.0f, DOOR_PLATE_BORDER);
            painter.quad(0.8f, 0.8f, plateWidth - 0.8f, plateHeight - 0.8f, -0.5f, DOOR_PLATE_FACE);
            String text = upperCase(label);
            float size = Math.min(6.5f, (plateWidth - 6) / Math.max(1, painter.width(text, 1)));
            matrices.translate(0, 0, -1.0); // text plane just proud of the plate face
            painter.textCentered(text, plateWidth / 2.0f, plateHeight / 2.0f - size / 2.0f, size, DOOR_PLATE_TEXT);
            matrices.pop();
        }
        matrices.pop();
    }

    @Override
    public boolean rendersOutsideBoundingBox(StationDecorBlockEntity blockEntity) {
        return true; // the mosaic band extends past the block
    }
}
