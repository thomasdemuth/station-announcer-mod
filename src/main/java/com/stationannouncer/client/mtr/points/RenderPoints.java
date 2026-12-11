/*
 * Ported from Minecraft Transit Railway pull request #1526 by TonyD365
 * ("Render points (turnouts) with moving switch blades and a point machine"), MIT licence,
 * https://github.com/Minecraft-Transit-Railway/Minecraft-Transit-Railway/pull/1526
 * Changes for Station Announcer: the switch state comes from our own PointsClient (the PR's
 * core-side Points class does not exist in MTR 4.0.1), MTR internals are reached through mixins,
 * and a right-click on the point machine sends our own packet.
 */
package com.stationannouncer.client.mtr.points;

import com.stationannouncer.mixin.RailResourceSchemaAccessor;
import org.mtr.mod.render.MainRenderer;
import org.mtr.mod.render.QueuedRenderLayer;
import org.mtr.mod.render.RenderRails;

import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.TransportMode;
import java.util.HashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mapping.holder.*;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mapping.mapper.OptimizedRenderer;
import org.mtr.mod.Init;
import org.mtr.mod.client.CustomResourceLoader;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.config.Config;
import org.mtr.mod.resource.RailResource;

import javax.annotation.Nullable;

/**
 * Draws turnouts from the rail style's own model. Inside a turnout, {@link RenderRails} skips its normal segments and this
 * draws them instead, split into parts: the straight route gets long bearers under both tracks, the diverging route's
 * sleepers are dropped where the tracks overlap, and the two switch blades (the inner rails near the toe) slide sideways
 * as the points are thrown.
 */
public final class RenderPoints {

	/**
	 * Turnouts in view, by the hex ID of each exit rail.
	 */
	private static final Object2ObjectOpenHashMap<String, ObjectArrayList<Turnout>> TURNOUTS_BY_RAIL = new Object2ObjectOpenHashMap<>();
	private static final ObjectArrayList<Turnout> TURNOUTS = new ObjectArrayList<>();
	/**
	 * Everything that does not move (which turnout draws which piece of rail, sleepers, frogs) is worked out for all
	 * turnouts in view together, and only again when the switches or rails in view change, or after this long.
	 */
	private static final long REBUILD_MILLIS = 3000;
	private static long builtSignature;
	private static long builtAt;
	/**
	 * Every sleeper already laid (by a turnout, or by the normal rail rendering next to one): a later one is cut short or
	 * left out where it would lie across one of these.
	 */
	private static final Boxes BOXES = new Boxes();
	/**
	 * Where a frog replaces a rail, by rail and side ({@code hexId/side}): {turnout, rail line, from, to}. Any turnout
	 * drawing that rail leaves the gap, also for a frog that belongs to the turnout next to it.
	 */
	private static final HashMap<String, ObjectArrayList<Object[]>> GAPS = new HashMap<>();
	/**
	 * Crossing points that already have a frog: {x, z, turnout}
	 */
	private static final ObjectArrayList<double[]> FROG_POINTS = new ObjectArrayList<>();
	/**
	 * Set by the offline plan dump only: gets every piece instead of the renderer.
	 */
	@Nullable
	static Tracer TRACE;

	interface Tracer {

		void turnout(int order, double x, double z, double length);

		void sleeper(double centreX, double centreZ, double axisX, double axisZ, double minus, double plus, double halfDepth, boolean main);

		/**
		 * @param kind 0 rail, 1 blade, 2 frog, 3 check rail
		 */
		void rail(double x1, double z1, double x2, double z2, int kind);
	}
	private static boolean wasUsePressed;
	private static final double MACHINE_REACH = 5;

	private static final double MAX_RENDER_DISTANCE = 128;
	/**
	 * Lateral distance between track centres at which the diverging track gets its own sleepers again.
	 */
	private static final double SEPARATE_SLEEPERS_SPREAD = 2.3;
	// Extra room between two routes' own sleepers before they may both be drawn (they must not cross)
	private static final double SEPARATE_SLEEPERS_GAP = 0.35;
	// Turnouts this close may share sleepers (crossovers, ladders)
	// How far past the point where a diverging route gets its own sleepers the turnout keeps drawing it, so its first own
	// sleepers can be cut short where they would cross the last long bearers (MTR would draw them whole)
	private static final double CLEARANCE_EXTRA = 5.5;
	// A diverging route's sleeper cut short by a bearer stops this far from it
	private static final double SLEEPER_GAP = 0.01;
	// Over this distance after the long bearers end, a diverging route's sleepers swing from square to the straight route
	// (parallel to the last bearer) to square to their own track, as fanned timbers do on a real turnout
	// The fan turns at most this much per metre (neighbouring sleepers must not touch), and takes 1.5 to 4 m
	private static final double FAN_TURN_PER_METRE = 0.24;
	private static final double FAN_MIN = 1.5;
	private static final double FAN_MAX = 4;
	// A sleeper is never cut shorter than this from its track centre: it still carries its rail
	// A short sleeper under one rail only (the other rail stands on another track's sleeper) is at least this long
	private static final double MIN_SLEEPER_PIECE = 0.5;
	private static final double NEIGHBOUR_RANGE = 60;
	// Rails of other tracks are looked at this far around a turnout, and only those about level with it
	private static final double FOREIGN_MARGIN = 3;
	private static final double FOREIGN_LEVEL = 0.6;
	// Two frogs are never built this close together (three rails meeting in one point)
	private static final double FROG_SPACING = 0.6;
	/**
	 * How far an open blade swings away at its tip, and how long its tip takes to reach full thickness (as in Real Train Mod).
	 */
	// A real switch opens about 160 mm at the tip; a little more so it reads in game
	private static final double BLADE_OPEN = 0.2;
	private static final double BLADE_INSET = 0.07;
	private static final double BLADE_TAPER = 1.5;
	/**
	 * Every blade starts just past the toe, where its route parts from the stock rail; its heel is where its own route has
	 * pulled a rail head and a flangeway clear of the stock rail. Blade length follows from the geometry, not from the
	 * routes' total length.
	 */
	private static final double BLADE_TIP = 0.3;
	private static final double HEEL_SPREAD = 0.25;
	private static final double MIN_BLADE_LENGTH = 1;
	private static final double MAX_BLADE_LENGTH = 12;
	private static final double RAIL_CENTRE = 0.752;
	/**
	 * A frog replaces each crossing rail from this far before the crossing point to this far after it.
	 * Its nose begins where its two legs are a rail head apart; the wing rails run past the nose and flare out at their ends.
	 */
	private static final double FROG_APPROACH = 1.2;
	private static final double FROG_NOSE_LENGTH = 1.6;
	private static final double RAIL_HEAD = 0.07;
	private static final double FLANGEWAY = 0.12;
	private static final double WING_LENGTH = 1.2;
	private static final double WING_FLARE = 0.1;
	private static final double WING_FLARE_LENGTH = 0.4;
	private static final double MIN_FROG_SINE = 0.05;
	private static final double MAX_FROG_SINE = 0.9;
	private static final double CHECK_CLEARANCE = 0.4;
	private static final double CHECK_FLARE_WIDTH = 0.08;
	private static final double CHECK_HEIGHT = 0.85;
	private static final double CHECK_FLARE = 0.3;
	private static final double CHECK_LENGTH = 2.4;
	private static final double CHECK_OFFSET = 0.13;
	private static final double MACHINE_SCALE = 0.75;
	private static final double MACHINE_OFFSET = 1.05;
	// How far a stretcher bar reaches past each blade
	private static final double STRETCHER_OVERHANG = 0.08;
	// The steel part of the point machine's texture
	private static final float ROD_U1 = 0.52F;
	private static final float ROD_V1 = 0.02F;
	private static final float ROD_U2 = 0.73F;
	private static final float ROD_V2 = 0.23F;
	private static final String POINT_MACHINE_MODEL = "station_announcer:models/points/point_machine.obj";

	/**
	 * Work out which turnouts are drawn this frame. Call before {@link RenderRails#render()}.
	 */
	public static void prepare() {
		final ClientPlayerEntity player = MinecraftClient.getInstance().getPlayerMapped();
		if (player == null) {
			TURNOUTS_BY_RAIL.clear();
			TURNOUTS.clear();
			builtSignature = 0;
			return;
		}

		// Real time, so changing the in-game time never freezes the points
		final long millis = System.currentTimeMillis();
		final Vector3d playerPosition = player.getPos();
		final ObjectArrayList<Points> visible = new ObjectArrayList<>();
		final MinecraftClientData data = MinecraftClientData.getInstance();
		final long[] signature = {data.rails.size() + 1};
		PointsState.forEach(points -> {
			final Position position = points.position;
			if (Math.abs(position.getX() - playerPosition.getXMapped()) > MAX_RENDER_DISTANCE || Math.abs(position.getZ() - playerPosition.getZMapped()) > MAX_RENDER_DISTANCE) {
				return;
			}
			visible.add(points);
			signature[0] = signature[0] * 31 + position.hashCode();
			for (final Rail rail : points.exits) {
				signature[0] = signature[0] * 31 + System.identityHashCode(rail);
			}
		});
		if (signature[0] != builtSignature || millis - builtAt > REBUILD_MILLIS) {
			builtSignature = signature[0];
			builtAt = millis;
			build(visible, data.rails, RenderPoints::getModel, MinecraftClient.getInstance().getWorldMapped(), millis);
		} else {
			// Same switches as last time: only how far each is thrown can have changed
			for (final Turnout turnout : TURNOUTS) {
				turnout.update(visible.get(turnout.visibleIndex), millis);
			}
		}
	}

	/**
	 * Work out every turnout in view, together: which one draws each piece of rail two of them share, the frogs (also where
	 * a route crosses a rail of another turnout or of plain track), and the sleepers, laid in a fixed order so no two cross.
	 */
	static void build(java.util.List<Points> visible, Iterable<Rail> allRails, java.util.function.Function<Rail, RailObjModel> modelSource, @Nullable ClientWorld clientWorld, long millis) {
		TURNOUTS_BY_RAIL.clear();
		TURNOUTS.clear();
		BOXES.clear();
		GAPS.clear();
		FROG_POINTS.clear();
		// A fixed order (by position), so the same turnout wins every time two of them want the same spot
		final ObjectArrayList<int[]> order = new ObjectArrayList<>();
		for (int i = 0; i < visible.size(); i++) {
			order.add(new int[]{i});
		}
		order.sort((a, b) -> {
			final Position p1 = visible.get(a[0]).position;
			final Position p2 = visible.get(b[0]).position;
			final int x = Long.compare(p1.getX(), p2.getX());
			final int z = Long.compare(p1.getZ(), p2.getZ());
			return x != 0 ? x : z != 0 ? z : Long.compare(p1.getY(), p2.getY());
		});
		for (final int[] index : order) {
			final Points points = visible.get(index[0]);
			final ObjectArrayList<RailObjModel> models = new ObjectArrayList<>();
			boolean complete = true;
			for (final Rail rail : points.exits) {
				final RailObjModel model = modelSource.apply(rail);
				if (model == null) {
					// A style that can't be split keeps its normal rendering
					complete = false;
					break;
				}
				models.add(model);
			}
			if (!complete) {
				continue;
			}
			final Turnout turnout = new Turnout(points, models, millis, clientWorld, TURNOUTS.size(), index[0]);
			TURNOUTS.add(turnout);
			points.exits.forEach(rail -> TURNOUTS_BY_RAIL.computeIfAbsent(rail.getHexId(), key -> new ObjectArrayList<>()).add(turnout));
		}
		// Crossovers: each turnout's long bearers stop halfway to the next track's own turnout, so the two never overlap
		for (final Turnout turnout : TURNOUTS) {
			for (final Turnout other : TURNOUTS) {
				if (other != turnout && Math.abs(other.nodeX - turnout.nodeX) < NEIGHBOUR_RANGE && Math.abs(other.nodeZ - turnout.nodeZ) < NEIGHBOUR_RANGE) {
					turnout.addNeighbour(other);
				}
			}
		}
		// Rails of other tracks passing through each turnout, and the sleepers the normal rail rendering lays beside them
		final ObjectArrayList<Rail> near = new ObjectArrayList<>();
		for (final Rail rail : allRails) {
			if (rail.getTransportMode() != TransportMode.TRAIN) {
				continue;
			}
			boolean isNear = false;
			for (final Turnout turnout : TURNOUTS) {
				if (turnout.addForeign(rail)) {
					isNear = true;
				}
			}
			if (isNear || TURNOUTS_BY_RAIL.containsKey(rail.getHexId())) {
				near.add(rail);
			}
		}
		for (final Rail rail : near) {
			final RailObjModel model = modelSource.apply(rail);
			final double halfWidth = model == null ? 1.25 : model.sleeperHalfWidth;
			final double halfDepth = model == null ? 0.15 : model.sleeperHalfDepth;
			rail.railMath.render((x1, z1, x2, z2, x3, z3, x4, z4, y1, y2) -> {
				final double centreX = (x1 + x3) / 2;
				final double centreZ = (z1 + z3) / 2;
				if (isInTurnout(rail, centreX, centreZ)) {
					return;
				}
				final double lengthX = x3 - x1;
				final double lengthZ = z3 - z1;
				final double length = Math.max(1E-6, Math.sqrt(lengthX * lengthX + lengthZ * lengthZ));
				BOXES.add(new double[]{centreX, centreZ, -lengthZ / length, lengthX / length, halfWidth, halfDepth, -1, 0, (y1 + y2) / 2});
			}, 0.5, 0, 0);
		}
		TURNOUTS.forEach(Turnout::collectSegments);
		// Frogs: first each turnout's own, then where a route crosses a rail that is not its turnout's
		TURNOUTS.forEach(Turnout::findOwnFrogs);
		TURNOUTS.forEach(Turnout::findForeignFrogs);
		TURNOUTS.forEach(Turnout::finishFrogs);
		// Sleepers: every through route's (the long bearers) before any diverging route's
		TURNOUTS.forEach(Turnout::layMainSleepers);
		TURNOUTS.forEach(Turnout::layOwnSleepers);
		TURNOUTS.forEach(Turnout::markFrogGaps);
	}

	/**
	 * @return whether a rail segment centred at this point is drawn by a turnout instead of the normal rail rendering
	 */
	public static boolean isInTurnout(Rail rail, double x, double z) {
		final ObjectArrayList<Turnout> turnouts = TURNOUTS_BY_RAIL.get(rail.getHexId());
		if (turnouts != null) {
			for (final Turnout turnout : turnouts) {
				if (turnout.contains(x, z)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Right-clicking a point machine throws its points. Called every client tick.
	 */
	public static void tickInteraction() {
		final MinecraftClient minecraftClient = MinecraftClient.getInstance();
		final ClientPlayerEntity player = minecraftClient.getPlayerMapped();
		final boolean usePressed = minecraftClient.getOptionsMapped().getKeyUseMapped().isPressed();
		final boolean newPress = usePressed && !wasUsePressed;
		wasUsePressed = usePressed;
		if (!newPress || player == null || minecraftClient.getCurrentScreenMapped() != null || !player.getMainHandStack().isEmpty()) {
			return;
		}
		final Camera camera = minecraftClient.getGameRendererMapped().getCamera();
		final double yaw = Math.toRadians(camera.getYaw());
		final double pitch = Math.toRadians(camera.getPitch());
		final double dx = -Math.sin(yaw) * Math.cos(pitch);
		final double dy = -Math.sin(pitch);
		final double dz = Math.cos(yaw) * Math.cos(pitch);
		Turnout closest = null;
		double closestDistance = MACHINE_REACH;
		for (final Turnout turnout : TURNOUTS) {
			final double distance = turnout.hitMachine(camera.getPos(), dx, dy, dz);
			if (distance >= 0 && distance < closestDistance) {
				closest = turnout;
				closestDistance = distance;
			}
		}
		if (closest != null) {
			PointsState.sendThrow(closest.points);
		}
	}

	/**
	 * The offline plan dump: sends every piece to {@link #TRACE}
	 */
	static void traceAll() {
		TURNOUTS.forEach(turnout -> {
			TRACE.turnout(turnout.order, turnout.nodeX, turnout.nodeZ, turnout.turnoutLength);
			turnout.render(null);
		});
	}

	public static void render() {
		final ClientWorld clientWorld = MinecraftClient.getInstance().getWorldMapped();
		if (clientWorld != null) {
			TURNOUTS.forEach(turnout -> turnout.render(clientWorld));
		}
	}

	/**
	 * The split model of the style this rail is drawn with, or {@code null} if it is drawn flat or with an unsplittable model.
	 */
	@Nullable
	private static RailObjModel getModel(Rail rail) {
		if (rail.getTransportMode() != TransportMode.TRAIN) {
			return null;
		}
		final RailObjModel[] model = {null};
		for (final String style : rail.getStyles()) {
			final String newStyle = OptimizedRenderer.hasOptimizedRendering() && Config.getClient().getDefaultRail3D() && style.equals(CustomResourceLoader.DEFAULT_RAIL_ID) ? rail.isSiding() ? CustomResourceLoader.DEFAULT_RAIL_3D_SIDING_ID : CustomResourceLoader.DEFAULT_RAIL_3D_ID : style;
			if (!newStyle.equals(CustomResourceLoader.DEFAULT_RAIL_ID)) {
				CustomResourceLoader.getRailById(RailResource.getIdWithoutDirection(newStyle), railResource -> {
					if (model[0] == null) {
						model[0] = RailObjModel.get(((RailResourceSchemaAccessor) (Object) railResource).stationAnnouncer$modelResource(), ((RailResourceSchemaAccessor) (Object) railResource).stationAnnouncer$textureResource(), railResource.getModelYOffset());
					}
				});
			}
		}
		return model[0];
	}

	private static double smoothStep(double t) {
		final double clamped = Math.max(0, Math.min(1, t));
		return clamped * clamped * (3 - 2 * clamped);
	}

	private static final class Turnout {

		private Points points;
		private final ObjectArrayList<RailObjModel> models;
		// Place in the fixed order of all turnouts in view (the lower one wins a contested spot), and in the list it was built from
		private final int order;
		private final int visibleIndex;
		private final int exitCount;
		@Nullable
		private final ClientWorld clientWorld;
		// For each exit: 1 if the rail's own direction (as the rail maths walks it) runs away from the toe, else -1
		private final double[] natural;
		// Rails of other tracks that pass through this turnout
		private final ObjectArrayList<Foreign> foreign = new ObjectArrayList<>();
		// Each exit's pieces inside this turnout, worked out once
		private ObjectArrayList<ObjectArrayList<Segment>> segments = new ObjectArrayList<>();
		@Nullable
		private ObjectArrayList<FrogPieces> frogPieces;
		@Nullable
		private ObjectArrayList<double[][]> checkRails;
		private final double nodeX;
		private final double nodeY;
		private final double nodeZ;
		// Track frame of the points: forward and sideways
		private final double fx;
		private final double fz;
		private final double sx;
		private final double sz;
		/**
		 * For each exit: which side it diverges to ({@code 1}, {@code -1}, or {@code 0} for the straight route),
		 * how far sideways its far end is, how far along, and how much the blades are set for it (0 to 1).
		 */
		private final double[] sides;
		private final double[] spreads;
		private final double[] lengths;
		private final double[] setAmounts;
		private final double turnoutLength;
		// Spread at which a diverging route gets its own sleepers: two sleeper lengths apart, so they never cross
		private final double separateSpread;
		// Other turnouts' straight routes nearby, in this turnout's frame: {along, lateral} sorted by along
		private final ObjectArrayList<double[][]> neighbours = new ObjectArrayList<>();
		/**
		 * Blades start this far from the toe; before that only the rails that don't move are drawn.
		 */
		private final double bladeTip;
		/**
		 * The through route: the one that leaves the toe straightest. Its sleepers become the bearers, and the other routes are measured from it.
		 */
		private final int mainExit;
		private final double machineSide;
		private final double machineX;
		private final double machineZ;
		private final ObjectArrayList<Frog> frogs = new ObjectArrayList<>();
		private ObjectArrayList<RailLine> railLines;
		/**
		 * Each exit's track centre sampled along the turnout: {along, lateral}, sorted by along.
		 */
		private final ObjectArrayList<ObjectArrayList<double[]>> centreLines;

		private Turnout(Points points, ObjectArrayList<RailObjModel> models, long millis, @Nullable ClientWorld clientWorld, int order, int visibleIndex) {
			this.points = points;
			this.models = models;
			this.clientWorld = clientWorld;
			this.order = order;
			this.visibleIndex = visibleIndex;
			nodeX = points.position.getX() + 0.5;
			nodeY = points.position.getY();
			nodeZ = points.position.getZ() + 0.5;
			fx = points.angle.cos;
			fz = points.angle.sin;
			sx = -fz;
			sz = fx;

			exitCount = points.exits.size();
			natural = new double[exitCount];
			centreLines = new ObjectArrayList<>();
			for (int exit = 0; exit < exitCount; exit++) {
				final ObjectArrayList<double[]> centreLine = new ObjectArrayList<>();
				points.exits.get(exit).railMath.render((x1, z1, x2, z2, x3, z3, x4, z4, y1, y2) -> {
					final double x = (x1 + x3) / 2 - nodeX;
					final double z = (z1 + z3) / 2 - nodeZ;
					centreLine.add(new double[]{x * fx + z * fz, x * sx + z * sz, (y1 + y2) / 2});
				}, 0.5, 0, 0);
				natural[exit] = centreLine.isEmpty() || centreLine.get(0)[0] <= centreLine.get(centreLine.size() - 1)[0] ? 1 : -1;
				centreLine.sort((a, b) -> Double.compare(a[0], b[0]));
				centreLines.add(centreLine);
			}
			int straightest = 0;
			double straightestBend = Double.MAX_VALUE;
			for (int exit = 0; exit < exitCount; exit++) {
				final double along = Math.max(1, Math.min(6, lastAlong(exit)));
				final double bend = Math.abs(getLateral(exit, along)) / along;
				if (bend < straightestBend - 1E-3) {
					straightestBend = bend;
					straightest = exit;
				}
			}
			mainExit = straightest;
			final RailObjModel mainModel = models.get(mainExit);
			separateSpread = Math.max(SEPARATE_SLEEPERS_SPREAD, (mainModel == null ? 1.25 : mainModel.sleeperHalfWidth) * 2 + SEPARATE_SLEEPERS_GAP);
			sides = new double[exitCount];
			spreads = new double[exitCount];
			lengths = new double[exitCount];
			setAmounts = new double[exitCount];
			double longest = 0;
			for (int exit = 0; exit < exitCount; exit++) {
				final Position end = points.getExitEnd(exit);
				final double ex = end.getX() + 0.5 - nodeX;
				final double ez = end.getZ() + 0.5 - nodeZ;
				final double sideways = ex * sx + ez * sz;
				sides[exit] = exit == mainExit || Math.abs(sideways) < 0.25 ? 0 : sideways > 0 ? 1 : -1;
				if (exit != mainExit) {
					final double relative = getSeparation(mainExit, exit);
					if (Math.abs(relative) >= 0.25) {
						sides[exit] = relative > 0 ? 1 : -1;
					}
				}
				spreads[exit] = Math.abs(sideways);
				lengths[exit] = Math.max(1, ex * fx + ez * fz);
				if (exit != mainExit) {
					longest = Math.max(longest, findSpreadDistance(exit, separateSpread));
				}
			}
			turnoutLength = Math.max(2, longest + CLEARANCE_EXTRA);
			bladeTip = BLADE_TIP;
			update(points, millis);

			// The point machine goes on the side away from the first diverging route, unless something is in the way there
			double firstSide = 0;
			for (int exit = 0; exit < exitCount && firstSide == 0; exit++) {
				firstSide = sides[exit];
			}
			final double preferredSide = firstSide != 0 ? -firstSide : 1;
			machineSide = isMachineSpaceFree(preferredSide) || !isMachineSpaceFree(-preferredSide) ? preferredSide : -preferredSide;
			// Beside the blade tips, where its rods drive the blades
			final double machineAlong = bladeTip + 0.3;
			final double lateral = machineSide * (RAIL_CENTRE + MACHINE_OFFSET + getMaxSpreadOnSide(machineSide, machineAlong));
			machineX = nodeX + fx * machineAlong + sx * lateral;
			machineZ = nodeZ + fz * machineAlong + sz * lateral;
		}

		/**
		 * The same switch a moment later: how far the blades are set for each exit.
		 */
		private void update(Points points, long millis) {
			this.points = points;
			final double progress = smoothStep(points.getThrowProgress(millis));
			for (int exit = 0; exit < exitCount; exit++) {
				setAmounts[exit] = (points.getCurrentExit() == exit ? 1 - progress : 0) + (points.getTargetExit() == exit ? progress : 0);
			}
		}

		/**
		 * Whether this route's rail on this side faces another route leaving the same toe, so it is a blade.
		 * In a three-way turnout with both routes on one side, the middle route has a blade on each side.
		 */
		private boolean isBlade(int exit, double turnoutSide) {
			for (int other = 0; other < sides.length; other++) {
				if (other != exit && getSeparation(exit, other) * turnoutSide > 0.25) {
					return true;
				}
			}
			return false;
		}

		/**
		 * How far route {@code other} lies to the side of route {@code exit} where the two are furthest apart. Not just at
		 * their ends: two routes curving the same way can end the same distance out to the side (one further along) and
		 * still leave the toe on different sides.
		 */
		private double getSeparation(int exit, int other) {
			if (separations == null) {
				separations = new double[centreLines.size()][centreLines.size()];
				for (int i = 0; i < centreLines.size(); i++) {
					for (int j = 0; j < centreLines.size(); j++) {
						separations[i][j] = i == j ? 0 : measureSeparation(i, j);
					}
				}
			}
			return separations[exit][other];
		}

		@Nullable
		private double[][] separations;

		/**
		 * @return how far along the turnout the first frog on this route's rail on this side begins (its approach), or
		 * infinity if there is none
		 */
		private double getFirstFrogAlong(int exit, double turnoutSide) {
			final RailLine rail = getRailLine(exit, turnoutSide);
			double first = Double.MAX_VALUE;
			for (final Frog frog : frogs) {
				if (frog.rails[0] == rail || frog.rails[1] == rail) {
					first = Math.min(first, frog.pu - (frog.isOwn() ? frog.approach : Math.max(frog.approach, frog.nose)));
				}
			}
			return first;
		}

		/**
		 * @return the route whose rail on this side is the stock rail a blade of route {@code exit} on this side closes
		 * against, or {@code -1}. That is the nearest route on that side whose own rail there is not a blade: with two routes
		 * on one side (a three-way turnout) both blades on that side close against the same outer stock rail, never against
		 * each other.
		 */
		private int getPartner(int exit, double turnoutSide) {
			int partner = -1;
			double nearest = Double.MAX_VALUE;
			for (int other = 0; other < sides.length; other++) {
				final double separation = other == exit ? 0 : getSeparation(exit, other) * turnoutSide;
				if (separation > 0.25 && separation < nearest && !isBlade(other, turnoutSide)) {
					nearest = separation;
					partner = other;
				}
			}
			return partner;
		}

		/**
		 * Where a blade's heel is: where its own route has pulled {@link #HEEL_SPREAD} clear of the stock rail, but always
		 * short of the first frog on that rail, so a blade never runs into a crossing.
		 */
		private double getHeel(int exit, double turnoutSide) {
			final int key = exit * 2 + (turnoutSide > 0 ? 1 : 0);
			if (heels == null) {
				heels = new double[sides.length * 2];
				java.util.Arrays.fill(heels, Double.NaN);
			}
			if (Double.isNaN(heels[key])) {
				final int partner = getPartner(exit, turnoutSide);
				double clear = bladeTip + MAX_BLADE_LENGTH;
				if (partner >= 0) {
					for (double along = bladeTip; along < bladeTip + MAX_BLADE_LENGTH; along += 0.25) {
						if (Math.abs(getLateral(exit, along) - getLateral(partner, along)) >= HEEL_SPREAD) {
							clear = along;
							break;
						}
					}
				}
				final double frog = getFirstFrogAlong(exit, turnoutSide) - 0.3;
				heels[key] = Math.max(bladeTip + 0.5, Math.min(Math.max(bladeTip + MIN_BLADE_LENGTH, clear), frog));
			}
			return heels[key];
		}

		@Nullable
		private double[] heels;

		/**
		 * The furthest any blade reaches: check rails stay beyond it
		 */
		private double getSwitchEnd() {
			double end = bladeTip;
			for (int exit = 0; exit < sides.length; exit++) {
				for (int side = -1; side <= 1; side += 2) {
					if (isBlade(exit, side)) {
						end = Math.max(end, getHeel(exit, side));
					}
				}
			}
			return end;
		}

		/**
		 * Which side route {@code other} leaves route {@code exit} on, and how far apart they get. The side is where they
		 * first part, and only where both routes still exist: beyond a route's end its last point would be compared with
		 * wherever the longer route has wandered off to, which can lie on the other side.
		 */
		private double measureSeparation(int exit, int other) {
			final double end = Math.min(lastAlong(exit), lastAlong(other));
			double side = 0;
			double furthest = 0;
			for (double along = 0; along <= end; along += 0.25) {
				final double difference = getLateral(other, along) - getLateral(exit, along);
				if (side == 0 && Math.abs(difference) > 0.3) {
					side = Math.signum(difference);
				}
				furthest = Math.max(furthest, Math.abs(difference));
			}
			if (side == 0) {
				final double difference = getLateral(other, end) - getLateral(exit, end);
				return difference;
			}
			return side * furthest;
		}

		private double lastAlong(int exit) {
			final ObjectArrayList<double[]> centreLine = centreLines.get(exit);
			return centreLine.isEmpty() ? 0 : centreLine.get(centreLine.size() - 1)[0];
		}

		/**
		 * Real Train Mod's blade curve: how far along its swing the blade has closed up, from the tip (0) to the middle of the route (1).
		 */
		private static double bladeSigmoid(double x) {
			final double scaled = x * 3.5;
			return scaled / Math.sqrt(1 + scaled * scaled) * 0.75 + 0.25;
		}

		private boolean isMachineSpaceFree(double machineSide) {
			if (clientWorld == null) {
				return true;
			}
			final double lateral = machineSide * (RAIL_CENTRE + MACHINE_OFFSET);
			for (double along = bladeTip - 0.6; along <= bladeTip + 1.2; along += 0.9) {
				final BlockPos blockPos = Init.newBlockPos(nodeX + fx * along + sx * lateral, nodeY, nodeZ + fz * along + sz * lateral);
				if (!clientWorld.getBlockState(blockPos).isAir() || !clientWorld.getBlockState(blockPos.up()).isAir()) {
					return false;
				}
			}
			return true;
		}

		/**
		 * Sideways distance between the straight track and an exit's track centre at a distance along the turnout.
		 */
		private double getSpread(int exit, double distance) {
			return Math.abs(getCentre(exit, distance));
		}

		/**
		 * How far a blade is pushed sideways from where its own route's rail runs, modelled on a real flexible switch:
		 * <ul>
		 * <li>The stock rail (the rail of the route beside it) never moves and is never bent.</li>
		 * <li>A closed blade is its own route's rail: it gives that route its gauge. Where the two routes still run together it
		 * can't sit on the stock rail, so it lies tight inside it, a rail head's width in (the planed tip tucked under the
		 * stock rail's head), until its own route has pulled away from the stock rail by that much.</li>
		 * <li>An open blade is pushed inwards by the switch opening at the tip. The blade is clamped at its heel, so it bends
		 * like a cantilever: the opening shrinks towards the heel and the blade meets its closure rail with no kink.</li>
		 * <li>Both blades are joined by stretcher bars, so they always move together; the rods use this same offset.</li>
		 * </ul>
		 */
		private double getBladeOffset(int exit, double turnoutSide, double along) {
			final double nominal = getLateral(exit, along) + turnoutSide * RAIL_CENTRE;
			double closed = nominal;
			final int partner = getPartner(exit, turnoutSide);
			if (partner >= 0) {
				final double limit = getLateral(partner, along) + turnoutSide * RAIL_CENTRE - turnoutSide * BLADE_INSET;
				if (turnoutSide * (closed - limit) > 0) {
					closed = limit;
				}
			}
			final double heel = getHeel(exit, turnoutSide);
			final double u = Math.max(0, Math.min(1, (along - bladeTip) / (heel - bladeTip)));
			final double bend = (1 - u) * (1 - u) * (2 + u) / 2;
			final double open = -turnoutSide * BLADE_OPEN * (1 - setAmounts[exit]) * bend;
			return closed - nominal + open;
		}

		/**
		 * How much further a bearer of the through route reaches on one side. As on a real turnout, a bearer reaches under
		 * every track that is still close to a track it already carries, so with two routes on one side it carries both until
		 * each has moved a sleeper's length clear of the one inside it. A route under the bearers has no sleepers of its own.
		 */
		private double getBearerReach(double side, double along) {
			final double[] spreadsOnSide = new double[sides.length];
			int count = 0;
			for (int exit = 0; exit < sides.length; exit++) {
				if (exit != mainExit && sides[exit] == side) {
					spreadsOnSide[count++] = getSpread(exit, along);
				}
			}
			java.util.Arrays.sort(spreadsOnSide, 0, count);
			double reach = 0;
			for (int i = 0; i < count; i++) {
				if (spreadsOnSide[i] - reach >= separateSpread) {
					break;
				}
				reach = Math.max(reach, spreadsOnSide[i]);
			}
			// Never past halfway to another track that has sleepers of its own there
			final RailObjModel mainModel = models.get(mainExit);
			final double halfWidth = mainModel == null ? 1.25 : mainModel.sleeperHalfWidth;
			final double own = getLateral(mainExit, along);
			for (final double[][] line : neighbours) {
				final double lateral = lateralAt(line, along);
				if (!Double.isNaN(lateral)) {
					final double distance = (lateral - own) * side;
					if (distance > 0.5) {
						reach = Math.min(reach, Math.max(0, distance / 2 - halfWidth));
					}
				}
			}
			return reach;
		}

		/**
		 * Another turnout's straight route, turned into this turnout's frame
		 */
		private void addNeighbour(Turnout other) {
			// Not a rail that is also one of this turnout's own routes (the next switch along a diverging route can have that
			// route as its through route): the bearers must still reach under it
			final String otherMain = other.points.exits.get(other.mainExit).getHexId();
			for (final Rail exit : points.exits) {
				if (exit.getHexId().equals(otherMain)) {
					return;
				}
			}
			final ObjectArrayList<double[]> line = other.centreLines.get(other.mainExit);
			final double[][] points = new double[line.size()][];
			for (int i = 0; i < line.size(); i++) {
				final double[] point = line.get(i);
				final double x = other.nodeX + other.fx * point[0] + other.sx * point[1];
				final double z = other.nodeZ + other.fz * point[0] + other.sz * point[1];
				points[i] = new double[]{(x - nodeX) * fx + (z - nodeZ) * fz, (x - nodeX) * sx + (z - nodeZ) * sz};
			}
			java.util.Arrays.sort(points, (a, b) -> Double.compare(a[0], b[0]));
			if (points.length >= 2) {
				neighbours.add(points);
			}
		}

		/**
		 * Sideways position of a neighbour line at {@code along}, or NaN where it doesn't reach
		 */
		private static double lateralAt(double[][] line, double along) {
			if (along < line[0][0] || along > line[line.length - 1][0]) {
				return Double.NaN;
			}
			for (int i = 1; i < line.length; i++) {
				if (along <= line[i][0]) {
					final double[] previous = line[i - 1];
					final double span = line[i][0] - previous[0];
					final double t = span < 1E-6 ? 0 : (along - previous[0]) / span;
					return previous[1] + (line[i][1] - previous[1]) * t;
				}
			}
			return line[line.length - 1][1];
		}

		/**
		 * Whether a diverging route here runs within another track's sleepers (it is joining that track), so it gets none of its own
		 */
		private boolean isOnNeighbour(int exit, double along) {
			final double lateral = getLateral(exit, along);
			for (final double[][] line : neighbours) {
				final double other = lateralAt(line, along);
				if (!Double.isNaN(other) && Math.abs(other - lateral) < separateSpread) {
					return true;
				}
			}
			return false;
		}

		private boolean isUnderBearers(int exit, double along) {
			return exit == mainExit || getSpread(exit, along) <= getBearerReach(sides[exit], along) + 1E-6;
		}

		/**
		 * Sideways position (turnout frame) of the middle of a blade's head
		 */
		private double getBladeLateral(int exit, double turnoutSide, double along) {
			return getLateral(exit, along) + turnoutSide * RAIL_CENTRE + getBladeOffset(exit, turnoutSide, along);
		}

		/**
		 * Height of the track at a point of the turnout, taken from the route running closest to it, so pieces on a route
		 * that climbs or falls away from the others follow it
		 */
		private double getHeight(double along, double lateral) {
			int closest = 0;
			double closestDistance = Double.MAX_VALUE;
			for (int exit = 0; exit < centreLines.size(); exit++) {
				final double distance = Math.abs(getLateral(exit, along) - lateral);
				if (distance < closestDistance) {
					closestDistance = distance;
					closest = exit;
				}
			}
			final ObjectArrayList<double[]> centreLine = centreLines.isEmpty() ? null : centreLines.get(closest);
			if (centreLine == null || centreLine.isEmpty()) {
				return nodeY;
			}
			if (along <= centreLine.get(0)[0]) {
				return centreLine.get(0)[2];
			}
			for (int i = 1; i < centreLine.size(); i++) {
				final double[] next = centreLine.get(i);
				if (along <= next[0]) {
					final double[] previous = centreLine.get(i - 1);
					final double t = next[0] - previous[0] < 1E-6 ? 0 : (along - previous[0]) / (next[0] - previous[0]);
					return previous[2] + (next[2] - previous[2]) * t;
				}
			}
			return centreLine.get(centreLine.size() - 1)[2];
		}

		private double getLateral(int exit, double along) {
			final ObjectArrayList<double[]> centreLine = centreLines.get(exit);
			if (centreLine.isEmpty()) {
				return 0;
			}
			if (along <= centreLine.get(0)[0]) {
				return centreLine.get(0)[1];
			}
			for (int i = 1; i < centreLine.size(); i++) {
				final double[] next = centreLine.get(i);
				if (along <= next[0]) {
					final double[] previous = centreLine.get(i - 1);
					final double t = next[0] - previous[0] < 1E-6 ? 0 : (along - previous[0]) / (next[0] - previous[0]);
					return previous[1] + (next[1] - previous[1]) * t;
				}
			}
			return centreLine.get(centreLine.size() - 1)[1];
		}

		private double getMaxSpreadOnSide(double side, double distance) {
			double spread = 0;
			for (int exit = 0; exit < sides.length; exit++) {
				if (exit != mainExit && sides[exit] == side) {
					spread = Math.max(spread, getSpread(exit, distance));
				}
			}
			return spread;
		}

		private double findSpreadDistance(int exit, double spread) {
			for (double along = 0; along < lengths[exit]; along += 0.25) {
				if (getSpread(exit, along) >= spread) {
					return along;
				}
			}
			return lengths[exit];
		}

		/**
		 * Whether this turnout is the one that draws this spot of one of its exits. Two turnouts can have the same rail as an
		 * exit (a crossover, a short track between two switches): each draws the part nearer its own toe, never both.
		 */
		private boolean owns(Rail rail, double x, double z) {
			if (!contains(x, z)) {
				return false;
			}
			final ObjectArrayList<Turnout> sharing = TURNOUTS_BY_RAIL.get(rail.getHexId());
			if (sharing == null) {
				return false;
			}
			final double own = (x - nodeX) * (x - nodeX) + (z - nodeZ) * (z - nodeZ);
			boolean listed = false;
			for (final Turnout other : sharing) {
				if (other == this) {
					listed = true;
				} else if (other.contains(x, z)) {
					final double distance = (x - other.nodeX) * (x - other.nodeX) + (z - other.nodeZ) * (z - other.nodeZ);
					if (distance < own - 1E-9 || distance <= own + 1E-9 && other.order < order) {
						return false;
					}
				}
			}
			return listed;
		}

		private double worldX(double along, double lateral) {
			return nodeX + fx * along + sx * lateral;
		}

		private double worldZ(double along, double lateral) {
			return nodeZ + fz * along + sz * lateral;
		}

		/**
		 * Take note of a rail of another track if it passes through this turnout.
		 *
		 * @return whether it does
		 */
		private boolean addForeign(Rail rail) {
			final String hexId = rail.getHexId();
			for (final Rail exit : points.exits) {
				if (exit == rail || exit.getHexId().equals(hexId)) {
					return false;
				}
			}
			final double range = turnoutLength + FOREIGN_MARGIN + 16;
			if (rail.railMath.maxY < nodeY - 3 || rail.railMath.minY > nodeY + 3
					|| rail.railMath.maxX < nodeX - range || rail.railMath.minX > nodeX + range
					|| rail.railMath.maxZ < nodeZ - range || rail.railMath.minZ > nodeZ + range) {
				return false;
			}
			final ObjectArrayList<double[]> line = new ObjectArrayList<>();
			final int[] inside = {-1, -1};
			rail.railMath.render((x1, z1, x2, z2, x3, z3, x4, z4, y1, y2) -> {
				final double x = (x1 + x3) / 2 - nodeX;
				final double z = (z1 + z3) / 2 - nodeZ;
				final double along = x * fx + z * fz;
				final double lateral = x * sx + z * sz;
				if (along > -FOREIGN_MARGIN && along < turnoutLength + FOREIGN_MARGIN && Math.abs(lateral) < 16) {
					if (inside[0] < 0) {
						inside[0] = line.size();
					}
					inside[1] = line.size();
				}
				line.add(new double[]{along, lateral, (y1 + y2) / 2});
			}, 0.5, 0, 0);
			if (inside[0] < 0) {
				return false;
			}
			final ObjectArrayList<double[]> part = new ObjectArrayList<>();
			for (int i = Math.max(0, inside[0] - 1); i <= Math.min(line.size() - 1, inside[1] + 1); i++) {
				part.add(line.get(i));
			}
			if (part.size() >= 2) {
				foreign.add(new Foreign(rail, part));
			}
			return true;
		}

		/**
		 * The pieces of each exit that this turnout draws
		 */
		private void collectSegments() {
			segments = new ObjectArrayList<>();
			for (int exit = 0; exit < exitCount; exit++) {
				final ObjectArrayList<Segment> list = new ObjectArrayList<>();
				final Rail rail = points.exits.get(exit);
				rail.railMath.render((x1, z1, x2, z2, x3, z3, x4, z4, y1, y2) -> {
					final double centreX = (x1 + x3) / 2;
					final double centreZ = (z1 + z3) / 2;
					if (owns(rail, centreX, centreZ)) {
						list.add(new Segment(this, centreX, centreZ, x3 - x1, z3 - z1, y1, y2));
					}
				}, 0.5, 0, 0);
				segments.add(list);
			}
		}

		/**
		 * The through route's sleepers, lengthened into bearers under the routes beside it. One that would lie across a
		 * sleeper already there (another turnout's, or plain track's) stops short of it.
		 */
		private void layMainSleepers() {
			final RailObjModel model = models.get(mainExit);
			if (model == null) {
				return;
			}
			final double halfWidth = model.sleeperHalfWidth;
			for (final Segment segment : segments.get(mainExit)) {
				final double reachPositive = getBearerReach(1, segment.along);
				final double reachNegative = getBearerReach(-1, segment.along);
				// The model's +x end reaches towards localToTurnoutSide
				final double[] fit = BOXES.fit(segment, segment.sx, segment.sz, halfWidth + (segment.localToTurnoutSide > 0 ? reachNegative : reachPositive), halfWidth + (segment.localToTurnoutSide > 0 ? reachPositive : reachNegative), RAIL_CENTRE, model.sleeperHalfDepth, order, mainExit);
				if (fit == null) {
					// It would lie on another track's sleepers, which carry this track here
					continue;
				}
				segment.setSleeper(segment.sx, segment.sz, 1, fit[1], fit[0]);
				BOXES.add(segment, model.sleeperHalfDepth, order, mainExit);
			}
		}

		/**
		 * A diverging route's own sleepers: wherever no sleeper already laid carries it (the bearers of its own turnout, or of
		 * the turnout next to it). Just after the bearers a sleeper lies parallel to them, turning to square with its own
		 * track over 1.5 to 4 m (sharper partings turn faster), as fanned timbers do on a real turnout. One that would run into
		 * a sleeper already there is cut short to butt against it; where only one rail is carried, the other gets a short one.
		 */
		private void layOwnSleepers() {
			for (int exit = 0; exit < exitCount; exit++) {
				final RailObjModel model = models.get(exit);
				if (exit == mainExit || model == null) {
					continue;
				}
				final double fanStart = findSpreadDistance(exit, separateSpread);
				final double parting = Math.abs(Math.atan((getLateral(exit, fanStart + 0.25) - getLateral(exit, fanStart - 0.25)) / 0.5)
						- Math.atan((getLateral(mainExit, fanStart + 0.25) - getLateral(mainExit, fanStart - 0.25)) / 0.5));
				final double fanLength = Math.max(FAN_MIN, Math.min(FAN_MAX, parting / FAN_TURN_PER_METRE));
				// Measured as a straight line from where the fan starts: a siding that curves right round stops moving
				// along the straight route, so the turnout's own frame would never finish the fan
				final double startLateral = getLateral(exit, fanStart);
				final double startX = worldX(fanStart, startLateral);
				final double startZ = worldZ(fanStart, startLateral);
				for (final Segment segment : segments.get(exit)) {
					final double along = segment.along;
					double axisSx = segment.sx;
					double axisSz = segment.sz;
					final double fromStart = along < fanStart ? 0 : Math.sqrt((segment.centreX - startX) * (segment.centreX - startX) + (segment.centreZ - startZ) * (segment.centreZ - startZ));
					final double fan = Math.max(0, Math.min(1, fromStart / fanLength));
					if (fan < 1) {
						final double slopeMain = (getLateral(mainExit, along + 0.25) - getLateral(mainExit, along - 0.25)) / 0.5;
						final double tangentX = fx + sx * slopeMain;
						final double tangentZ = fz + sz * slopeMain;
						final double tangentLength = Math.sqrt(tangentX * tangentX + tangentZ * tangentZ);
						double mainSx = -tangentZ / tangentLength;
						double mainSz = tangentX / tangentLength;
						if (mainSx * segment.sx + mainSz * segment.sz < 0) {
							mainSx = -mainSx;
							mainSz = -mainSz;
						}
						final double blendX = mainSx * (1 - fan) + segment.sx * fan;
						final double blendZ = mainSz * (1 - fan) + segment.sz * fan;
						final double blendLength = Math.max(1E-6, Math.sqrt(blendX * blendX + blendZ * blendZ));
						axisSx = blendX / blendLength;
						axisSz = blendZ / blendLength;
					}
					// A turned sleeper is longer, so it still reaches past both rails and its painted pads sit where the rails cross it
					final double scale = 1 / Math.max(0.5, Math.abs(axisSx * segment.sx + axisSz * segment.sz));
					final double[] fit = BOXES.fit(segment, axisSx, axisSz, model.sleeperHalfWidth * scale, model.sleeperHalfWidth * scale, RAIL_CENTRE * scale, model.sleeperHalfDepth, order, exit);
					if (fit == null) {
						continue;
					}
					segment.setSleeper(axisSx, axisSz, scale, fit[1], fit[0]);
					BOXES.add(segment, model.sleeperHalfDepth, order, exit);
				}
			}
			// A sleeper left on its own between two that had to be left out only looks lost
			for (final ObjectArrayList<Segment> list : segments) {
				for (int i = 0; i < list.size(); i++) {
					if (list.get(i).sleeper && (i == 0 || !list.get(i - 1).sleeper) && (i == list.size() - 1 || !list.get(i + 1).sleeper) && list.size() > 2) {
						list.get(i).lone = true;
					}
				}
				list.forEach(segment -> segment.sleeper &= !segment.lone);
			}
		}

		/**
		 * Which pieces of rail a frog replaces: this turnout's own, or one beside it that crosses the same rail
		 */
		private void markFrogGaps() {
			for (int exit = 0; exit < exitCount; exit++) {
				final String hexId = points.exits.get(exit).getHexId();
				for (final Segment segment : segments.get(exit)) {
					segment.gapLeft = isInGap(hexId, -1, segment);
					segment.gapRight = isInGap(hexId, 1, segment);
				}
			}
		}

		private static boolean isInGap(String hexId, int railSide, Segment segment) {
			final ObjectArrayList<Object[]> gaps = GAPS.get(hexId + "/" + railSide);
			if (gaps == null) {
				return false;
			}
			final double x = segment.centreX + segment.sx * railSide * RAIL_CENTRE;
			final double z = segment.centreZ + segment.sz * railSide * RAIL_CENTRE;
			for (final Object[] gap : gaps) {
				final Turnout turnout = (Turnout) gap[0];
				final RailLine line = (RailLine) gap[1];
				final double along = (x - turnout.nodeX) * turnout.fx + (z - turnout.nodeZ) * turnout.fz;
				final double lateral = (x - turnout.nodeX) * turnout.sx + (z - turnout.nodeZ) * turnout.sz;
				if (line.distanceFrom(along, lateral) < 0.3) {
					final double distance = line.project(along, lateral);
					if (distance - 0.25 >= (double) gap[2] && distance + 0.25 <= (double) gap[3]) {
						return true;
					}
				}
			}
			return false;
		}

		private boolean contains(double x, double z) {
			final double along = (x - nodeX) * fx + (z - nodeZ) * fz;
			return along > -0.3 && along < turnoutLength;
		}

		/**
		 * @return the distance along the ray at which it hits the point machine, or {@code -1}
		 */
		private double hitMachine(Vector3d origin, double dx, double dy, double dz) {
			// Ray in the machine's frame: along the track, across it, and up
			final double ox = origin.getXMapped() - machineX;
			final double oz = origin.getZMapped() - machineZ;
			final double[] start = {ox * fx + oz * fz, ox * sx + oz * sz, origin.getYMapped() - nodeY};
			final double[] direction = {dx * fx + dz * fz, dx * sx + dz * sz, dy};
			final double[] half = {0.9 * MACHINE_SCALE, 0.45 * MACHINE_SCALE, 0.5 * MACHINE_SCALE};
			final double[] centre = {0, 0, 0.25 * MACHINE_SCALE};
			double near = 0;
			double far = Double.MAX_VALUE;
			for (int i = 0; i < 3; i++) {
				final double low = centre[i] - half[i] - start[i];
				final double high = centre[i] + half[i] - start[i];
				if (Math.abs(direction[i]) < 1E-9) {
					if (low > 0 || high < 0) {
						return -1;
					}
				} else {
					final double t1 = low / direction[i];
					final double t2 = high / direction[i];
					near = Math.max(near, Math.min(t1, t2));
					far = Math.min(far, Math.max(t1, t2));
				}
			}
			return near <= far ? near : -1;
		}

		private void render(@Nullable ClientWorld clientWorld) {
			renderStretchers(clientWorld);
			renderFrogs(clientWorld);
			for (int exit = 0; exit < exitCount; exit++) {
				final RailObjModel model = models.get(exit);
				final int exitIndex = exit;
				final boolean straight = exit == mainExit;

				for (final Segment segment : segments.get(exit)) {
					final double centreX = segment.centreX;
					final double centreZ = segment.centreZ;
					final double segmentFx = segment.fx;
					final double segmentFz = segment.fz;
					// Model +x points along the segment's own sideways axis; map it onto the turnout's sideways axis
					final double segmentSx = segment.sx;
					final double segmentSz = segment.sz;
					final double localToTurnoutSide = segment.localToTurnoutSide;
					final double centreY = segment.y + model.yOffset;
					final double slope = segment.slope;
					final double centreAlong = segment.along;
					if (TRACE != null) {
						trace(segment, exitIndex, model);
						continue;
					}
					final int light = getLight(clientWorld, centreX, centreY + 0.1, centreZ);

					MainRenderer.scheduleRender(model.texture, false, QueuedRenderLayer.EXTERIOR, (graphicsHolder, offset) -> {
						// As on a real turnout: until the tracks are a sleeper's length apart, the straight route's sleepers are long
						// bearers square to it, reaching under every track beside it; only after that does each route get its own,
						// fanned at first. Which sleepers there are, how they lie and where they are cut short was worked out for
						// all turnouts in view together (layMainSleepers, layOwnSleepers), so no two cross.
						if (segment.sleeper) {
							final double lift = straight ? 0 : 0.003;
							final double axisSx = segment.axisSx;
							final double axisSz = segment.axisSz;
							final double axisFx = axisSz;
							final double axisFz = -axisSx;
							final double scale = segment.scale;
							final double halfWidth = model.sleeperHalfWidth;
							// In model x, before the sleeper is lengthened
							final double endPlus = segment.plus / scale;
							final double endMinus = segment.minus / scale;
							final double stretchPlus = straight ? Math.max(0, endPlus - halfWidth) : 0;
							final double stretchMinus = straight ? Math.max(0, endMinus - halfWidth) : 0;
							final boolean whole = endPlus >= halfWidth - 1E-6 && endMinus >= halfWidth - 1E-6;
							model.sleeper.forEach(face -> {
								final RailObjModel.CornerTransform transform = corner -> {
									final double[] stretched = corner.clone();
									stretched[0] *= scale;
									// Only the sleeper's own ends are lengthened: plates and fastenings stay under their rails, and
									// the top (pads painted on it) keeps its size; sleeperEnds covers the lengthened part
									if (straight && !face.top && Math.abs(corner[0]) >= halfWidth - 0.03) {
										stretched[0] += corner[0] > 0 ? stretchPlus : -stretchMinus;
									}
									final double[] placed = place(centreX, centreY, centreZ, axisFx, axisFz, axisSx, axisSz, slope, stretched, 0);
									placed[1] += lift;
									return placed;
								};
								if (whole) {
									face.draw(graphicsHolder, offset, transform, light);
								} else {
									face.drawClipped(graphicsHolder, offset, transform, light, endMinus >= halfWidth - 1E-6 ? -1E6 : -endMinus, endPlus >= halfWidth - 1E-6 ? 1E6 : endPlus);
								}
							});
							if (stretchPlus > 0 || stretchMinus > 0) {
								model.sleeperEnds.forEach(face -> {
									final double stretch = face.side() > 0 ? stretchPlus : stretchMinus;
									if (stretch <= 0) {
										return;
									}
									face.draw(graphicsHolder, offset, corner -> {
										final double[] stretched = corner.clone();
										if (Math.abs(corner[0]) > halfWidth + 0.0005) {
											stretched[0] += Math.signum(corner[0]) * stretch;
										}
										return place(centreX, centreY, centreZ, segmentFx, segmentFz, segmentSx, segmentSz, slope, stretched, 0);
									}, light);
								});
							}
						}

						// Rails, as Real Train Mod draws them: a route's rail that faces another route is a blade. It is left out up to the
						// blade tip, where only the other route's rail is drawn, and when its route isn't set it swings away from that rail,
						// most at the tip and dying away towards the middle of the route.
						for (int railSide = -1; railSide <= 1; railSide += 2) {
							final double turnoutSide = railSide * localToTurnoutSide;
							final boolean isBlade = isBlade(exitIndex, turnoutSide);
							if (isBlade && centreAlong < bladeTip) {
								continue;
							}
							// Leave a flangeway gap where this rail crosses another rail; the frog is drawn there instead
							if (railSide < 0 ? segment.gapLeft : segment.gapRight) {
								continue;
							}
							final double modelRailCentre = railSide * RAIL_CENTRE;
							(railSide < 0 ? model.leftRail : model.rightRail).forEach(face -> face.draw(graphicsHolder, offset, corner -> {
								final double[] tapered = corner.clone();
								final double alongCorner = centreAlong + corner[2];
								if (isBlade) {
									// The tip thins on the side away from the rail it closes against
									final double thickness = Math.max(0.2, Math.min(1, (alongCorner - bladeTip) / BLADE_TAPER));
									final double fromCentre = corner[0] - modelRailCentre;
									if (fromCentre * localToTurnoutSide * -turnoutSide > 0) {
										tapered[0] = modelRailCentre + fromCentre * thickness;
									}
								}
								final double[] placed = place(centreX, centreY, centreZ, segmentFx, segmentFz, segmentSx, segmentSz, slope, tapered, 0);
								if (isBlade) {
									final double along = (placed[0] - nodeX) * fx + (placed[2] - nodeZ) * fz;
									final double amount = getBladeOffset(exitIndex, turnoutSide, along);
									placed[0] += sx * amount;
									placed[2] += sz * amount;
									// Sit the blade's foot just under the other rail's, so the two don't flicker where they overlap
									placed[1] -= 0.004;
								}
								return placed;
							}, light));
						}
					});
				}
			}
		}

		/**
		 * The offline plan dump: what {@link #render} would draw for this piece
		 */
		private void trace(Segment segment, int exit, RailObjModel model) {
			if (segment.sleeper) {
				TRACE.sleeper(segment.centreX, segment.centreZ, segment.axisSx, segment.axisSz, segment.minus, segment.plus, model.sleeperHalfDepth, exit == mainExit);
			}
			for (int railSide = -1; railSide <= 1; railSide += 2) {
				final double turnoutSide = railSide * segment.localToTurnoutSide;
				final boolean isBlade = isBlade(exit, turnoutSide);
				if (isBlade && segment.along < bladeTip || (railSide < 0 ? segment.gapLeft : segment.gapRight)) {
					continue;
				}
				final double amount = isBlade ? getBladeOffset(exit, turnoutSide, segment.along) : 0;
				final double x = segment.centreX + segment.sx * railSide * RAIL_CENTRE + sx * amount;
				final double z = segment.centreZ + segment.sz * railSide * RAIL_CENTRE + sz * amount;
				TRACE.rail(x - segment.fx * 0.27, z - segment.fz * 0.27, x + segment.fx * 0.27, z + segment.fz * 0.27, isBlade ? 1 : 0);
			}
		}

		private static int getLight(@Nullable ClientWorld clientWorld, double x, double y, double z) {
			if (clientWorld == null) {
				return 0;
			}
			final BlockPos blockPos = Init.newBlockPos(x, y, z);
			return LightmapTextureManager.pack(clientWorld.getLightLevel(LightType.getBlockMapped(), blockPos), clientWorld.getLightLevel(LightType.getSkyMapped(), blockPos));
		}

		/**
		 * A rail, or another line parallel to a route's centre, traced along its route in the turnout frame (along, across),
		 * with the distance along the line at each point. Offsets are measured square to the route, so curves and steep routes are exact.
		 */
		private static final class RailLine {

			private final int exit;
			private final double side;
			private final double[] u;
			private final double[] v;
			private final double[] s;

			@Nullable
			private RailLine reversed;

			/**
			 * The same line traced the other way
			 */
			private RailLine reversed() {
				if (reversed == null) {
					reversed = new RailLine(this);
				}
				return reversed;
			}

			private double length() {
				return s.length == 0 ? 0 : s[s.length - 1];
			}

			private RailLine(RailLine other) {
				exit = other.exit;
				side = other.side;
				final int count = other.u.length;
				u = new double[count];
				v = new double[count];
				s = new double[count];
				for (int i = 0; i < count; i++) {
					u[i] = other.u[count - 1 - i];
					v[i] = other.v[count - 1 - i];
					s[i] = other.length() - other.s[count - 1 - i];
				}
			}

			private RailLine(ObjectArrayList<double[]> centreLine, int exit, double side, double offset) {
				this.exit = exit;
				this.side = side;
				final int count = centreLine.size();
				u = new double[count];
				v = new double[count];
				s = new double[count];
				for (int i = 0; i < count; i++) {
					final double[] previous = centreLine.get(Math.max(0, i - 1));
					final double[] next = centreLine.get(Math.min(count - 1, i + 1));
					double tu = next[0] - previous[0];
					double tv = next[1] - previous[1];
					final double length = Math.sqrt(tu * tu + tv * tv);
					if (length > 1E-9) {
						tu /= length;
						tv /= length;
					} else {
						tu = 1;
						tv = 0;
					}
					u[i] = centreLine.get(i)[0] - tv * offset;
					v[i] = centreLine.get(i)[1] + tu * offset;
					s[i] = i == 0 ? 0 : s[i - 1] + Math.sqrt((u[i] - u[i - 1]) * (u[i] - u[i - 1]) + (v[i] - v[i - 1]) * (v[i] - v[i - 1]));
				}
			}

			/**
			 * @return {along, across, direction along, direction across} at this distance along the line
			 */
			private double[] at(double distance) {
				if (u.length < 2) {
					return new double[]{u.length == 0 ? 0 : u[0], v.length == 0 ? 0 : v[0], 1, 0};
				}
				int i = 1;
				while (i < u.length - 1 && s[i] < distance) {
					i++;
				}
				final double du = u[i] - u[i - 1];
				final double dv = v[i] - v[i - 1];
				final double length = Math.max(1E-9, Math.sqrt(du * du + dv * dv));
				final double t = (distance - s[i - 1]) / length;
				return new double[]{u[i - 1] + du * t, v[i - 1] + dv * t, du / length, dv / length};
			}

			/**
			 * Distance along the line level with a point of the route's centre line, found by the centre point's index.
			 */
			private double distanceAtIndex(double index) {
				final int i = Math.max(0, Math.min(s.length - 2, (int) Math.floor(index)));
				return s.length < 2 ? 0 : s[i] + (s[i + 1] - s[i]) * (index - i);
			}

			/**
			 * @return how far this point is from the line
			 */
			private double distanceFrom(double pu, double pv) {
				double nearest = Double.MAX_VALUE;
				for (int i = 1; i < u.length; i++) {
					final double du = u[i] - u[i - 1];
					final double dv = v[i] - v[i - 1];
					final double lengthSquared = du * du + dv * dv;
					final double t = lengthSquared < 1E-12 ? 0 : Math.max(0, Math.min(1, ((pu - u[i - 1]) * du + (pv - v[i - 1]) * dv) / lengthSquared));
					final double eu = u[i - 1] + du * t - pu;
					final double ev = v[i - 1] + dv * t - pv;
					nearest = Math.min(nearest, eu * eu + ev * ev);
				}
				return Math.sqrt(nearest);
			}

			/**
			 * @return the distance along the line at the point nearest this point
			 */
			private double project(double pu, double pv) {
				double nearest = Double.MAX_VALUE;
				double distance = 0;
				for (int i = 1; i < u.length; i++) {
					final double du = u[i] - u[i - 1];
					final double dv = v[i] - v[i - 1];
					final double lengthSquared = du * du + dv * dv;
					final double t = lengthSquared < 1E-12 ? 0 : Math.max(0, Math.min(1, ((pu - u[i - 1]) * du + (pv - v[i - 1]) * dv) / lengthSquared));
					final double eu = u[i - 1] + du * t - pu;
					final double ev = v[i - 1] + dv * t - pv;
					if (eu * eu + ev * ev < nearest) {
						nearest = eu * eu + ev * ev;
						distance = s[i - 1] + (s[i] - s[i - 1]) * t;
					}
				}
				return distance;
			}
		}

		/**
		 * Where a rail of one route crosses another rail: the crossing point, where it is along each rail and each rail's direction there,
		 * and how far the frog reaches back along the rails and forward past the crossing. The other rail is another route of this
		 * turnout, or a rail of another track passing through (a crossing of two tracks, a scissors crossover).
		 */
		private static final class Frog {

			private final RailLine[] rails;
			private final double[] distances;
			// Which way along each rail the frog's nose leg runs: 1 = as the rail line is traced, -1 = against it
			private final int[] ways;
			// The same rails traced so that the nose legs run forwards, and the crossing's distance along those
			private final RailLine[] legs;
			private final double[] legDistances;
			private final double[][] directions;
			// A rail the normal rail rendering draws: it runs through unbroken, and nothing is drawn on top of it
			private final boolean[] plain = new boolean[2];
			private final boolean own;
			private final double pu;
			private final double pv;
			private final double sine;
			private double approach = FROG_APPROACH;
			private double nose = FROG_NOSE_LENGTH;

			private Frog(RailLine rail1, RailLine rail2, double distance1, double distance2, int way1, int way2, double pu, double pv, boolean own) {
				rails = new RailLine[]{rail1, rail2};
				distances = new double[]{distance1, distance2};
				ways = new int[]{way1, way2};
				legs = new RailLine[]{way1 > 0 ? rail1 : rail1.reversed(), way2 > 0 ? rail2 : rail2.reversed()};
				legDistances = new double[]{way1 > 0 ? distance1 : rail1.length() - distance1, way2 > 0 ? distance2 : rail2.length() - distance2};
				directions = new double[][]{legs[0].at(legDistances[0]), legs[1].at(legDistances[1])};
				this.pu = pu;
				this.pv = pv;
				this.own = own;
				sine = Math.abs(directions[0][2] * directions[1][3] - directions[0][3] * directions[1][2]);
			}

			private boolean isOwn() {
				return own;
			}

			private double distanceOn(RailLine rail) {
				return rails[0] == rail ? distances[0] : rails[1] == rail ? distances[1] : Double.NaN;
			}

			/**
			 * The stretch of rail {@code i} this frog replaces, as distances along that rail line
			 */
			private double from(int i) {
				return distances[i] - (ways[i] > 0 ? approach : nose);
			}

			private double to(int i) {
				return distances[i] + (ways[i] > 0 ? nose : approach);
			}

			private double fromOn(RailLine rail) {
				return rails[0] == rail ? from(0) : rails[1] == rail ? from(1) : Double.NaN;
			}

			private double toOn(RailLine rail) {
				return rails[0] == rail ? to(0) : rails[1] == rail ? to(1) : Double.NaN;
			}
		}

		/**
		 * A rail of another track passing through this turnout: its centre line in the turnout frame {along, lateral, height},
		 * in the order the rail maths walks it.
		 */
		private static final class Foreign {

			private final Rail rail;
			private final ObjectArrayList<double[]> centreLine;

			private Foreign(Rail rail, ObjectArrayList<double[]> centreLine) {
				this.rail = rail;
				this.centreLine = centreLine;
			}
		}

		private static final class FrogPieces {

			private final ObjectArrayList<double[]> pieces = new ObjectArrayList<>();
			private final ObjectArrayList<double[]> pointedPieces = new ObjectArrayList<>();
			private double pu;
			private double pv;
		}

		/**
		 * This turnout's routes' rails first (two for each exit), then the rails of other tracks passing through.
		 */
		private ObjectArrayList<RailLine> getRailLines() {
			if (railLines == null) {
				railLines = new ObjectArrayList<>();
				for (int exit = 0; exit < exitCount; exit++) {
					for (int side = -1; side <= 1; side += 2) {
						railLines.add(new RailLine(centreLines.get(exit), exit, side, side * RAIL_CENTRE));
					}
				}
				for (int i = 0; i < foreign.size(); i++) {
					for (int side = -1; side <= 1; side += 2) {
						railLines.add(new RailLine(foreign.get(i).centreLine, exitCount + i, side, side * RAIL_CENTRE));
					}
				}
			}
			return railLines;
		}

		private RailLine getRailLine(int exit, double side) {
			return getRailLines().get(exit * 2 + (side > 0 ? 1 : 0));
		}

		private Rail getRail(RailLine line) {
			return line.exit < exitCount ? points.exits.get(line.exit) : foreign.get(line.exit - exitCount).rail;
		}

		/**
		 * Which of a rail's two rails this line is, in the rail's own terms (-1 left, 1 right, as its model is drawn)
		 */
		private int getRailSide(RailLine line) {
			return (int) (line.exit < exitCount ? line.side * natural[line.exit] : line.side);
		}

		private interface Crossing {

			void accept(int a, int b, double distance1, double distance2, double pu, double pv);
		}

		/**
		 * Every point where two rail lines cross
		 */
		private static void forEachCrossing(RailLine line1, RailLine line2, Crossing crossing) {
			for (int a = 1; a < line1.u.length; a++) {
				for (int b = 1; b < line2.u.length; b++) {
					final double au = line1.u[a] - line1.u[a - 1];
					final double av = line1.v[a] - line1.v[a - 1];
					final double bu = line2.u[b] - line2.u[b - 1];
					final double bv = line2.v[b] - line2.v[b - 1];
					final double denominator = au * bv - av * bu;
					if (Math.abs(denominator) < 1E-9) {
						continue;
					}
					final double wu = line2.u[b - 1] - line1.u[a - 1];
					final double wv = line2.v[b - 1] - line1.v[a - 1];
					final double t = (wu * bv - wv * bu) / denominator;
					final double r = (wu * av - wv * au) / denominator;
					if (t < 0 || t >= 1 || r < 0 || r >= 1) {
						continue;
					}
					crossing.accept(a, b, line1.s[a - 1] + (line1.s[a] - line1.s[a - 1]) * t, line2.s[b - 1] + (line2.s[b] - line2.s[b - 1]) * r, line1.u[a - 1] + au * t, line1.v[a - 1] + av * t);
				}
			}
		}

		/**
		 * @return whether a frog may be built here: inside this turnout, past the blade tips, and not where another frog already is
		 */
		private boolean isFrogSpotFree(double pu, double pv, boolean alsoOwn) {
			if (pu < bladeTip + 0.2 || pu >= turnoutLength) {
				return false;
			}
			final double x = worldX(pu, pv);
			final double z = worldZ(pu, pv);
			for (final double[] point : FROG_POINTS) {
				if ((alsoOwn || point[2] != order) && (point[0] - x) * (point[0] - x) + (point[1] - z) * (point[1] - z) < FROG_SPACING * FROG_SPACING) {
					return false;
				}
			}
			return true;
		}

		/**
		 * Every place past the blades where a rail of one route crosses a rail of another route of this turnout, at a real
		 * angle, in the part of both rails that this turnout draws.
		 */
		private void findOwnFrogs() {
			final ObjectArrayList<RailLine> lines = getRailLines();
			for (int i = 0; i < exitCount * 2; i++) {
				for (int j = i + 1; j < exitCount * 2; j++) {
					final RailLine line1 = lines.get(i);
					final RailLine line2 = lines.get(j);
					if (line1.exit == line2.exit) {
						continue;
					}
					forEachCrossing(line1, line2, (a, b, distance1, distance2, pu, pv) -> {
						final Frog frog = new Frog(line1, line2, distance1, distance2, 1, 1, pu, pv, true);
						// Every crossing past the blade tips is a frog. Rails that only touch where their routes leave the toe
						// together meet at almost no angle, and rails meeting almost square get a plain crossing instead.
						if (frog.sine > MIN_FROG_SINE && frog.sine < MAX_FROG_SINE && isFrogSpotFree(pu, pv, false)
								&& owns(getRail(line1), worldX(pu, pv), worldZ(pu, pv)) && owns(getRail(line2), worldX(pu, pv), worldZ(pu, pv))) {
							frogs.add(frog);
							FROG_POINTS.add(new double[]{worldX(pu, pv), worldZ(pu, pv), order});
						}
					});
				}
			}
		}

		/**
		 * Where a rail of one of this turnout's routes crosses a rail of another track: the routes of two turnouts crossing
		 * each other (a scissors crossover, a double junction), or a route crossing plain track. The frog's nose legs run
		 * into the corner that lies outside both tracks, as on a real crossing. If the other rail belongs to a turnout too,
		 * the one earlier in the fixed order builds the frog and both leave the gap for it.
		 */
		private void findForeignFrogs() {
			final ObjectArrayList<RailLine> lines = getRailLines();
			for (int i = 0; i < exitCount * 2; i++) {
				for (int j = exitCount * 2; j < lines.size(); j++) {
					final RailLine line1 = lines.get(i);
					final RailLine line2 = lines.get(j);
					final Foreign other = foreign.get(line2.exit - exitCount);
					forEachCrossing(line1, line2, (a, b, distance1, distance2, pu, pv) -> {
						final double x = worldX(pu, pv);
						final double z = worldZ(pu, pv);
						if (Math.abs(other.centreLine.get(b - 1)[2] - getHeight(pu, pv)) > FOREIGN_LEVEL || !isFrogSpotFree(pu, pv, true) || !owns(getRail(line1), x, z)) {
							return;
						}
						Turnout otherOwner = null;
						final ObjectArrayList<Turnout> sharing = TURNOUTS_BY_RAIL.get(other.rail.getHexId());
						if (sharing != null) {
							for (final Turnout turnout : sharing) {
								if (turnout.owns(other.rail, x, z)) {
									otherOwner = turnout;
								}
							}
						}
						if (otherOwner != null && otherOwner.order < order && otherOwner.canBuildFrogAt(x, z)) {
							return;
						}
						// Each rail's own track lies to one side of it; the nose legs run where the other rail leads away from that
						final double[] direction1 = line1.at(distance1);
						final double[] direction2 = line2.at(distance2);
						final double towards1 = -line1.side * (-direction1[3] * direction2[2] + direction1[2] * direction2[3]);
						final double towards2 = -line2.side * (-direction2[3] * direction1[2] + direction2[2] * direction1[3]);
						final Frog frog = new Frog(line1, line2, distance1, distance2, towards2 > 0 ? -1 : 1, towards1 > 0 ? -1 : 1, pu, pv, false);
						if (frog.sine > MIN_FROG_SINE && frog.sine < MAX_FROG_SINE) {
							frog.plain[1] = otherOwner == null;
							frogs.add(frog);
							FROG_POINTS.add(new double[]{x, z, order});
						}
					});
				}
			}
		}

		private boolean canBuildFrogAt(double x, double z) {
			final double along = (x - nodeX) * fx + (z - nodeZ) * fz;
			return along >= bladeTip + 0.2 && along < turnoutLength;
		}

		/**
		 * Each frog reaches as far as a real one would, but no further than halfway to the next frog on either of its rails,
		 * and not into the blades. Then every rail it replaces is noted, for whichever turnout draws that rail.
		 */
		private void finishFrogs() {
			final double firstAlong = bladeTip + 0.2;
			for (final Frog frog : frogs) {
				for (int i = 0; i < 2; i++) {
					final RailLine rail = frog.rails[i];
					if (rail.exit < exitCount) {
						for (int k = 0; k < rail.u.length; k++) {
							if (rail.u[k] >= firstAlong) {
								final double room = frog.distances[i] - rail.s[k];
								if (frog.ways[i] > 0) {
									frog.approach = Math.min(frog.approach, room);
								} else {
									frog.nose = Math.min(frog.nose, room);
								}
								break;
							}
						}
					}
				}
				for (final Frog other : frogs) {
					if (other != frog) {
						for (int i = 0; i < 2; i++) {
							final double otherDistance = other.distanceOn(frog.rails[i]);
							if (!Double.isNaN(otherDistance)) {
								final double gap = (otherDistance - frog.distances[i]) * frog.ways[i];
								if (gap > 0) {
									frog.nose = Math.min(frog.nose, gap / 2);
								} else {
									frog.approach = Math.min(frog.approach, -gap / 2);
								}
							}
						}
					}
				}
				frog.approach = Math.max(0, frog.approach);
				frog.nose = Math.max(0, frog.nose);
			}
			for (final Frog frog : frogs) {
				for (int i = 0; i < 2; i++) {
					if (!frog.plain[i]) {
						final RailLine rail = frog.rails[i];
						GAPS.computeIfAbsent(getRail(rail).getHexId() + "/" + getRailSide(rail), key -> new ObjectArrayList<>()).add(new Object[]{this, rail, frog.from(i), frog.to(i)});
					}
				}
			}
		}

		/**
		 * Lateral position of an exit's track centre at a distance along the turnout.
		 */
		private double getCentre(int exit, double along) {
			return exit == mainExit ? 0 : getLateral(exit, along) - getLateral(mainExit, along);
		}

		/**
		 * A frog at each crossing, built from the rail style's own rail, as in a real crossing: each rail runs on as one leg of the V-shaped nose;
		 * the rail approaching on each line becomes a wing rail, bent out at the throat to run a flangeway away from the other line's nose leg,
		 * and flared away at its end.
		 */
		private ObjectArrayList<FrogPieces> getFrogPieces() {
			if (frogPieces == null) {
				frogPieces = new ObjectArrayList<>();
				for (final Frog frog : frogs) {
					final FrogPieces result = new FrogPieces();
					result.pu = frog.pu;
					result.pv = frog.pv;
					// The nose begins where its legs are a rail head apart
					final double noseStart = Math.min(frog.nose * 0.5, Math.max(0.1, RAIL_HEAD / frog.sine));
					final ObjectArrayList<double[]> pieces = result.pieces;
					for (int i = 0; i < 2; i++) {
						final RailLine rail = frog.legs[i];
						final double distance = frog.legDistances[i];
						final double[] other = frog.directions[1 - i];
						final double[] own = frog.directions[i];
						final double throat = Math.min(frog.approach, FLANGEWAY / frog.sine);
						if (!frog.plain[i]) {
							// Nose leg: this rail itself, from the nose point to the end of the frog
							addPieces(rail, distance + noseStart, distance + frog.nose, result.pointedPieces, pieces);
							// Wing rail: this rail up to where it is a flangeway from the other line, then alongside the other leg, then flared away
							addPieces(rail, distance - frog.approach, distance - throat, null, pieces);
						}
						final double[] knuckle = rail.at(distance - throat);
						double outU = -other[3];
						double outV = other[2];
						if (outU * own[2] + outV * own[3] > 0) {
							outU = -outU;
							outV = -outV;
						}
						final double alongOther = (knuckle[0] - frog.pu) * other[2] + (knuckle[1] - frog.pv) * other[3];
						final double wingLength = Math.max(0, Math.min(noseStart + WING_LENGTH, frog.nose - WING_FLARE_LENGTH) - alongOther);
						final double endU = knuckle[0] + other[2] * wingLength;
						final double endV = knuckle[1] + other[3] * wingLength;
						pieces.add(new double[]{knuckle[0], knuckle[1], endU, endV});
						pieces.add(new double[]{endU, endV, endU + other[2] * WING_FLARE_LENGTH + outU * WING_FLARE, endV + other[3] * WING_FLARE_LENGTH + outV * WING_FLARE});
					}
					frogPieces.add(result);
				}
			}
			return frogPieces;
		}

		private void renderFrogs(@Nullable ClientWorld clientWorld) {
			final RailObjModel model = models.get(0);
			final double y = nodeY + model.yOffset;
			for (final FrogPieces frog : getFrogPieces()) {
				if (TRACE != null) {
					frog.pieces.forEach(piece -> TRACE.rail(worldX(piece[0], piece[1]), worldZ(piece[0], piece[1]), worldX(piece[2], piece[3]), worldZ(piece[2], piece[3]), 2));
					frog.pointedPieces.forEach(piece -> TRACE.rail(worldX(piece[0], piece[1]), worldZ(piece[0], piece[1]), worldX(piece[2], piece[3]), worldZ(piece[2], piece[3]), 2));
					continue;
				}
				final int light = getLight(clientWorld, worldX(frog.pu, frog.pv), nodeY + 0.5, worldZ(frog.pu, frog.pv));
				MainRenderer.scheduleRender(model.texture, false, QueuedRenderLayer.EXTERIOR, (graphicsHolder, offset) -> {
					frog.pieces.forEach(piece -> drawRawPiece(graphicsHolder, offset, model, light, y, piece[0], piece[1], piece[2], piece[3], false, 1));
					frog.pointedPieces.forEach(piece -> drawRawPiece(graphicsHolder, offset, model, light, y, piece[0], piece[1], piece[2], piece[3], true, 1));
				});
			}
			for (final double[][] checkRail : getCheckRails()) {
				final double[] middle = checkRail[checkRail.length / 2];
				if (TRACE != null) {
					for (int j = 0; j + 1 < checkRail.length; j++) {
						TRACE.rail(worldX(checkRail[j][0], checkRail[j][1]), worldZ(checkRail[j][0], checkRail[j][1]), worldX(checkRail[j + 1][0], checkRail[j + 1][1]), worldZ(checkRail[j + 1][0], checkRail[j + 1][1]), 3);
					}
					continue;
				}
				final int light = getLight(clientWorld, worldX(middle[0], middle[1]), nodeY + 0.5, worldZ(middle[0], middle[1]));
				MainRenderer.scheduleRender(model.texture, false, QueuedRenderLayer.EXTERIOR, (graphicsHolder, offset) -> {
					for (int j = 0; j + 1 < checkRail.length; j++) {
						drawRawPiece(graphicsHolder, offset, model, light, y, checkRail[j][0], checkRail[j][1], checkRail[j + 1][0], checkRail[j + 1][1], false, CHECK_HEIGHT);
					}
				});
			}
		}

		/**
		 * Short straight pieces following a line between two distances along it; the first goes in {@code firstPieces} if given.
		 */
		private static void addPieces(RailLine line, double start, double end, @Nullable ObjectArrayList<double[]> firstPieces, ObjectArrayList<double[]> pieces) {
			if (end - start < 0.05) {
				return;
			}
			final int steps = (int) Math.ceil((end - start) / 0.4);
			for (int j = 0; j < steps; j++) {
				final double[] from = line.at(start + (end - start) * j / steps);
				final double[] to = line.at(start + (end - start) * (j + 1) / steps);
				(j == 0 && firstPieces != null ? firstPieces : pieces).add(new double[]{from[0], from[1], to[0], to[1]});
			}
		}

		/**
		 * Check rails: inside the running rail opposite each frog of the turnout's own, on every route through it, holding the
		 * wheels away from the frog nose. Check rails on the same rail that would overlap become one; a check rail is left
		 * out wherever it would meet the blades, a frog on its own rail, another track's rails, or a part of the rail another
		 * turnout draws. Each is a row of points in the turnout frame.
		 */
		private ObjectArrayList<double[][]> getCheckRails() {
			if (checkRails != null) {
				return checkRails;
			}
			checkRails = new ObjectArrayList<>();
			// Key: exit * 2 + (check rail side > 0 ? 1 : 0); value: list of {start, end} along the check rail line
			final HashMap<Integer, ObjectArrayList<double[]>> ranges = new HashMap<>();
			final HashMap<Integer, RailLine> checkLines = new HashMap<>();
			for (final Frog frog : frogs) {
				if (!frog.isOwn()) {
					continue;
				}
				for (int i = 0; i < 2; i++) {
					final int exit = frog.rails[i].exit;
					final double checkSide = -frog.rails[i].side;
					final int key = exit * 2 + (checkSide > 0 ? 1 : 0);
					final RailLine checkLine = checkLines.computeIfAbsent(key, k -> new RailLine(centreLines.get(exit), exit, checkSide, checkSide * (RAIL_CENTRE - CHECK_OFFSET)));
					final double middle = checkLine.project(frog.pu, frog.pv) + frog.nose / 2;
					double start = middle - CHECK_LENGTH / 2;
					double end = middle + CHECK_LENGTH / 2;
					final ObjectArrayList<double[]> list = ranges.computeIfAbsent(key, k -> new ObjectArrayList<>());
					// Join any check rail this one overlaps
					for (int j = list.size() - 1; j >= 0; j--) {
						final double[] range = list.get(j);
						if (range[0] <= end && range[1] >= start) {
							start = Math.min(start, range[0]);
							end = Math.max(end, range[1]);
							list.remove(j);
						}
					}
					list.add(new double[]{start, end});
				}
			}
			ranges.forEach((key, list) -> {
				final RailLine checkLine = checkLines.get(key);
				final RailLine runningRail = getRailLine(checkLine.exit, checkLine.side);
				for (final double[] range : list) {
					// Draw each clear stretch of the range
					final double step = 0.2;
					double runStart = Double.NaN;
					for (double distance = range[0]; distance <= range[1] + step; distance += step) {
						final boolean clear = distance <= range[1] && isCheckRailClear(checkLine, runningRail, distance);
						if (clear && Double.isNaN(runStart)) {
							runStart = distance;
						} else if (!clear && !Double.isNaN(runStart)) {
							addCheckRail(checkLine, runStart, distance - step);
							runStart = Double.NaN;
						}
					}
				}
			});
			return checkRails;
		}

		private boolean isCheckRailClear(RailLine checkLine, RailLine runningRail, double distance) {
			final double[] point = checkLine.at(distance);
			if (point[0] < getSwitchEnd() + 0.3 || !owns(points.exits.get(checkLine.exit), worldX(point[0], point[1]), worldZ(point[0], point[1]))) {
				return false;
			}
			// Not where its own running rail is part of a frog
			final double runningDistance = runningRail.project(point[0], point[1]);
			for (final Frog frog : frogs) {
				final double from = frog.fromOn(runningRail);
				if (!Double.isNaN(from) && runningDistance > from - 0.2 && runningDistance < frog.toOn(runningRail) + 0.2) {
					return false;
				}
			}
			// Not near any other route's rails, or another track's
			for (final RailLine line : getRailLines()) {
				if (line.exit != checkLine.exit && line.distanceFrom(point[0], point[1]) < CHECK_CLEARANCE) {
					return false;
				}
			}
			return true;
		}

		private void addCheckRail(RailLine checkLine, double start, double end) {
			if (end - start < 0.8) {
				return;
			}
			final int steps = (int) Math.ceil((end - start) / 0.4);
			final double[][] points = new double[steps + 1][];
			for (int j = 0; j <= steps; j++) {
				final double distance = start + (end - start) * j / steps;
				final double[] point = checkLine.at(distance);
				// Both ends flare away from the running rail, to lead the wheels in
				final double fromEnd = Math.min(distance - start, end - distance);
				final double flare = fromEnd < CHECK_FLARE ? -checkLine.side * CHECK_FLARE_WIDTH * (1 - fromEnd / CHECK_FLARE) : 0;
				points[j] = new double[]{point[0] - point[3] * flare, point[1] + point[2] * flare};
			}
			checkRails.add(points);
		}

		/**
		 * One straight piece of the style's rail between two points of the turnout frame (along, across).
		 */
		private void drawRawPiece(GraphicsHolder graphicsHolder, Vector3d offset, RailObjModel model, int light, double y, double u1, double v1, double u2, double v2, boolean pointed, double heightScale) {
			final double x1 = nodeX + fx * u1 + sx * v1;
			final double z1 = nodeZ + fz * u1 + sz * v1;
			final double x2 = nodeX + fx * u2 + sx * v2;
			final double z2 = nodeZ + fz * u2 + sz * v2;
			final double length = Math.sqrt((x2 - x1) * (x2 - x1) + (z2 - z1) * (z2 - z1));
			if (length < 0.05) {
				return;
			}
			final double dirX = (x2 - x1) / length;
			final double dirZ = (z2 - z1) / length;
			final double centreX = (x1 + x2) / 2;
			final double centreZ = (z1 + z2) / 2;
			final double h1 = getHeight(u1, v1) - nodeY;
			final double h2 = getHeight(u2, v2) - nodeY;
			final double centreY = y + (h1 + h2) / 2;
			final double slope = (h2 - h1) / length;
			model.rightRail.forEach(face -> face.draw(graphicsHolder, offset, corner -> {
				// The model's rail segment is 0.6 long; stretch it to the piece and centre it on the line
				final double t = corner[2] / 0.6;
				final double width = pointed ? Math.max(0.15, Math.min(1, t + 0.5)) : 1;
				return place(centreX, centreY, centreZ, dirX, dirZ, -dirZ, dirX, slope, new double[]{(corner[0] - RAIL_CENTRE) * width, corner[1] * heightScale, t * length}, 0);
			}, light));
		}

		/**
		 * The point machine stands beside the toe. As on a real flexible switch, two stretcher bars lie low in the cribs
		 * between the bearers and tie the two blades together, and a drive rod runs from the machine under the near stock
		 * rail to the first of them. All of them sit at the blades' real positions, so they move exactly with the blades.
		 */
		private void renderStretchers(@Nullable ClientWorld clientWorld) {
			if (TRACE != null) {
				return;
			}
			final RailObjModel machine = RailObjModel.getWhole(POINT_MACHINE_MODEL);
			if (machine == null) {
				return;
			}
			final double machineY = getHeight(bladeTip + 0.3, 0);
			final int light = getLight(clientWorld, machineX, machineY + 0.5, machineZ);
			// Model +x points away from the track
			final double awayX = sx * machineSide;
			final double awayZ = sz * machineSide;

			// Every blade of the turnout: a stretcher bar ties them all, so they move as one (two on each side in a three-way turnout)
			final ObjectArrayList<double[]> blades = new ObjectArrayList<>();
			double firstHeel = Double.MAX_VALUE;
			for (int exit = 0; exit < setAmounts.length; exit++) {
				for (int side = -1; side <= 1; side += 2) {
					if (isBlade(exit, side)) {
						blades.add(new double[]{exit, side});
						firstHeel = Math.min(firstHeel, getHeel(exit, side));
					}
				}
			}
			final ObjectArrayList<double[]> boxes = new ObjectArrayList<>();
			if (!blades.isEmpty()) {
				final double machineAlong = bladeTip + 0.3;
				// Only in cribs where every blade is already there and still short of its heel
				final double first = getCrib(Math.max(machineAlong, bladeTip + 0.4));
				final double second = getCrib(first + 1.5);
				final double yOffset = models.get(mainExit).yOffset;
				for (final double crib : new double[]{first, second}) {
					if (crib <= bladeTip + 0.15 || crib >= firstHeel - 0.3 || crib != first && crib <= first) {
						continue;
					}
					// The blades furthest out on each side (towards the machine, and away from it)
					double nearMost = Double.NaN;
					double farMost = Double.NaN;
					for (final double[] blade : blades) {
						final double lateral = getBladeLateral((int) blade[0], blade[1], crib);
						if (Double.isNaN(nearMost) || (lateral - nearMost) * machineSide > 0) {
							nearMost = lateral;
						}
						if (Double.isNaN(farMost) || (farMost - lateral) * machineSide > 0) {
							farMost = lateral;
						}
					}
					final double y = getHeight(crib, 0) + yOffset;
					final double nearEnd = nearMost + machineSide * STRETCHER_OVERHANG;
					// Stretcher bar from just outside the blades on one side to just outside those on the other, below the rail foot
					boxes.add(new double[]{crib, nearEnd, farMost - machineSide * STRETCHER_OVERHANG, y + 0.035, y + 0.09, 0.035});
				}
			}

			MainRenderer.scheduleRender(machine.texture, false, QueuedRenderLayer.EXTERIOR, (graphicsHolder, offset) -> {
				boxes.forEach(box -> drawBox(graphicsHolder, offset, light, box[0] - box[5], box[0] + box[5], box[1], box[2], box[3], box[4]));
			});
		}

		/**
		 * The middle of the gap between two of the straight route's sleepers nearest to {@code along}
		 */
		private double getCrib(double along) {
			final ObjectArrayList<double[]> sleepers = centreLines.get(mainExit);
			double best = along;
			double bestDistance = Double.MAX_VALUE;
			for (int i = 1; i < sleepers.size(); i++) {
				final double crib = (sleepers.get(i - 1)[0] + sleepers.get(i)[0]) / 2;
				if (Math.abs(crib - along) < bestDistance) {
					bestDistance = Math.abs(crib - along);
					best = crib;
				}
			}
			return best;
		}

		/**
		 * A steel box square to the turnout, from along1 to along2 and lateral1 to lateral2, at absolute heights y1 to y2
		 */
		private void drawBox(GraphicsHolder graphicsHolder, Vector3d offset, int light, double along1, double along2, double lateral1, double lateral2, double y1, double y2) {
			final double[][] p = new double[8][];
			for (int i = 0; i < 8; i++) {
				final double along = (i & 1) == 0 ? along1 : along2;
				final double lateral = (i & 2) == 0 ? lateral1 : lateral2;
				p[i] = new double[]{nodeX + fx * along + sx * lateral, (i & 4) == 0 ? y1 : y2, nodeZ + fz * along + sz * lateral};
			}
			final int[][] faces = {{4, 5, 7, 6}, {0, 2, 3, 1}, {0, 1, 5, 4}, {2, 6, 7, 3}, {0, 4, 6, 2}, {1, 3, 7, 5}};
			for (final int[] face : faces) {
				RailObjModel.drawQuad(graphicsHolder, offset, p[face[0]], p[face[1]], p[face[2]], p[face[3]], ROD_U1, ROD_V1, ROD_U2, ROD_V2, light);
			}
		}

		/**
		 * Place a model corner (x across, y up, z along) on a track segment, optionally pushed sideways by {@code extraSideways}.
		 */
		private static double[] place(double centreX, double centreY, double centreZ, double segmentFx, double segmentFz, double segmentSx, double segmentSz, double slope, double[] corner, double extraSideways) {
			final double across = corner[0] + extraSideways;
			final double along = corner[2];
			return new double[]{
					centreX + segmentSx * across + segmentFx * along,
					centreY + corner[1] + slope * along,
					centreZ + segmentSz * across + segmentFz * along,
			};
		}
	}

	/**
	 * One piece of an exit rail that a turnout draws (the rail maths cuts every rail into pieces half a block long), with what
	 * was worked out for it: its sleeper, if it has one, and which of its two rails a frog replaces.
	 */
	private static final class Segment {

		private final double centreX;
		private final double centreZ;
		private final double y;
		private final double slope;
		private final double fx;
		private final double fz;
		private final double sx;
		private final double sz;
		private final double localToTurnoutSide;
		private final double along;
		private boolean sleeper;
		// The way the sleeper lies (model +x), how much longer than the model it is, and how far it reaches each way
		private double axisSx;
		private double axisSz;
		private double scale = 1;
		private double plus;
		private double minus;
		private boolean lone;
		private boolean gapLeft;
		private boolean gapRight;

		private Segment(Turnout turnout, double centreX, double centreZ, double lengthX, double lengthZ, double y1, double y2) {
			this.centreX = centreX;
			this.centreZ = centreZ;
			final double length = Math.max(1E-6, Math.sqrt(lengthX * lengthX + lengthZ * lengthZ));
			fx = lengthX / length;
			fz = lengthZ / length;
			sx = -fz;
			sz = fx;
			localToTurnoutSide = sx * turnout.sx + sz * turnout.sz >= 0 ? 1 : -1;
			y = (y1 + y2) / 2;
			slope = (y2 - y1) / length;
			along = (centreX - turnout.nodeX) * turnout.fx + (centreZ - turnout.nodeZ) * turnout.fz;
		}

		private void setSleeper(double axisSx, double axisSz, double scale, double plus, double minus) {
			sleeper = true;
			this.axisSx = axisSx;
			this.axisSz = axisSz;
			this.scale = scale;
			this.plus = plus;
			this.minus = minus;
		}
	}

	/**
	 * The sleepers laid so far, as rectangles in the XZ plane: {centreX, centreZ, lengthwiseX, lengthwiseZ, halfLength,
	 * halfDepth, turnout (-1 = plain track), exit, height}, in a grid so a new one is only tested against those near it.
	 */
	private static final class Boxes {

		private static final double CELL = 4;
		private final HashMap<Long, ObjectArrayList<double[]>> cells = new HashMap<>();

		private void clear() {
			cells.clear();
		}

		private void add(double[] box) {
			final double extentX = Math.abs(box[2]) * box[4] + Math.abs(box[3]) * box[5];
			final double extentZ = Math.abs(box[3]) * box[4] + Math.abs(box[2]) * box[5];
			for (long cellX = (long) Math.floor((box[0] - extentX) / CELL); cellX <= (long) Math.floor((box[0] + extentX) / CELL); cellX++) {
				for (long cellZ = (long) Math.floor((box[1] - extentZ) / CELL); cellZ <= (long) Math.floor((box[1] + extentZ) / CELL); cellZ++) {
					cells.computeIfAbsent(cellX << 32 ^ cellZ & 0xFFFFFFFFL, key -> new ObjectArrayList<>()).add(box);
				}
			}
		}

		private void add(Segment segment, double halfDepth, int turnout, int exit) {
			final double shift = (segment.plus - segment.minus) / 2;
			add(new double[]{segment.centreX + segment.axisSx * shift, segment.centreZ + segment.axisSz * shift, segment.axisSx, segment.axisSz, (segment.plus + segment.minus) / 2, halfDepth, turnout, exit, segment.y});
		}

		/**
		 * Whether a sleeper centred here, lying along (ux, uz), would cross one already laid. The same route's own are not
		 * counted (they are its neighbours along the track), nor those on another level.
		 */
		private boolean hits(double centreX, double centreZ, double y, double ux, double uz, double halfLength, double halfDepth, int turnout, int exit) {
			final double extentX = Math.abs(ux) * halfLength + Math.abs(uz) * halfDepth;
			final double extentZ = Math.abs(uz) * halfLength + Math.abs(ux) * halfDepth;
			for (long cellX = (long) Math.floor((centreX - extentX) / CELL); cellX <= (long) Math.floor((centreX + extentX) / CELL); cellX++) {
				for (long cellZ = (long) Math.floor((centreZ - extentZ) / CELL); cellZ <= (long) Math.floor((centreZ + extentZ) / CELL); cellZ++) {
					final ObjectArrayList<double[]> boxes = cells.get(cellX << 32 ^ cellZ & 0xFFFFFFFFL);
					if (boxes != null) {
						for (final double[] box : boxes) {
							if ((box[6] != turnout || box[7] != exit) && Math.abs(box[8] - y) <= 1 && overlaps(box, centreX, centreZ, ux, uz, halfLength, halfDepth)) {
								return true;
							}
						}
					}
				}
			}
			return false;
		}

		/**
		 * Whether the stretch of a sleeper from {@code from} to {@code to} along the way it lies (0 = its track centre) is clear
		 */
		private boolean isFree(Segment segment, double ux, double uz, double from, double to, double halfDepth, int turnout, int exit) {
			final double middle = (from + to) / 2;
			return !hits(segment.centreX + ux * middle, segment.centreZ + uz * middle, segment.y, ux, uz, Math.abs(to - from) / 2, halfDepth, turnout, exit);
		}

		/**
		 * The furthest a sleeper that is clear from {@code from} to {@code start} can go on towards {@code limit}
		 */
		private double extend(Segment segment, double ux, double uz, double from, double start, double limit, double halfDepth, int turnout, int exit) {
			if (isFree(segment, ux, uz, from, limit, halfDepth, turnout, exit)) {
				return limit;
			}
			double low = start;
			double high = limit;
			for (int i = 0; i < 12; i++) {
				final double middle = (low + high) / 2;
				if (isFree(segment, ux, uz, from, middle, halfDepth, turnout, exit)) {
					low = middle;
				} else {
					high = middle;
				}
			}
			return low;
		}

		/**
		 * Fit a sleeper among those already laid. It wants to lie from {@code -wantedMinus} to {@code wantedPlus} along
		 * (ux, uz), its rails standing on it at {@code -rail} and {@code rail}. Where another sleeper is in the way it is cut
		 * to butt against that. A rail that already stands on another sleeper needs none here: then only the other rail gets
		 * a short one.
		 *
		 * @return {minus, plus}: it lies from {@code -minus} to {@code plus} (one of them below zero for a short one under
		 * one rail), or {@code null} if both rails are carried already
		 */
		@Nullable
		private double[] fit(Segment segment, double ux, double uz, double wantedMinus, double wantedPlus, double rail, double halfDepth, int turnout, int exit) {
			if (isFree(segment, ux, uz, -wantedMinus, wantedPlus, halfDepth, turnout, exit)) {
				return new double[]{wantedMinus, wantedPlus};
			}
			// The seat of each rail
			final double seat = 0.12;
			final boolean plusFree = isFree(segment, ux, uz, rail - seat, rail + seat, halfDepth, turnout, exit);
			final boolean minusFree = isFree(segment, ux, uz, -rail - seat, -rail + seat, halfDepth, turnout, exit);
			if (plusFree && minusFree && isFree(segment, ux, uz, -rail - seat, rail + seat, halfDepth, turnout, exit)) {
				return new double[]{
						-extend(segment, ux, uz, rail + seat, -rail - seat, -wantedMinus, halfDepth, turnout, exit),
						extend(segment, ux, uz, -rail - seat, rail + seat, wantedPlus, halfDepth, turnout, exit),
				};
			}
			double[] best = null;
			for (int side = -1; side <= 1; side += 2) {
				if (side > 0 ? plusFree : minusFree) {
					// Outwards as far as wanted, inwards no further than the other rail's seat
					final double outer = extend(segment, ux, uz, side * (rail - seat), side * (rail + seat), side * (side > 0 ? wantedPlus : wantedMinus), halfDepth, turnout, exit);
					final double inner = extend(segment, ux, uz, side * (rail + seat), side * (rail - seat), -side * (rail - seat), halfDepth, turnout, exit);
					final double[] piece = side > 0 ? new double[]{-inner, outer} : new double[]{-outer, inner};
					if (piece[0] + piece[1] >= MIN_SLEEPER_PIECE && (best == null || piece[0] + piece[1] > best[0] + best[1])) {
						best = piece;
					}
				}
			}
			return best;
		}

		/**
		 * Separating-axis test of two rectangles in the XZ plane
		 */
		private static boolean overlaps(double[] box, double centreX, double centreZ, double ux, double uz, double halfLength, double halfDepth) {
			final double dx = centreX - box[0];
			final double dz = centreZ - box[1];
			final double[][] axes = {{box[2], box[3]}, {-box[3], box[2]}, {ux, uz}, {-uz, ux}};
			for (final double[] axis : axes) {
				final double radiusBox = box[4] * Math.abs(box[2] * axis[0] + box[3] * axis[1]) + box[5] * Math.abs(-box[3] * axis[0] + box[2] * axis[1]);
				final double radiusOther = halfLength * Math.abs(ux * axis[0] + uz * axis[1]) + halfDepth * Math.abs(-uz * axis[0] + ux * axis[1]);
				if (Math.abs(dx * axis[0] + dz * axis[1]) > radiusBox + radiusOther + SLEEPER_GAP) {
					return false;
				}
			}
			return true;
		}
	}
}
