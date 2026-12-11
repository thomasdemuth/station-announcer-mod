/*
 * Ported from Minecraft Transit Railway pull request #1526 by TonyD365
 * ("Render points (turnouts) with moving switch blades and a point machine"), MIT licence,
 * https://github.com/Minecraft-Transit-Railway/Minecraft-Transit-Railway/pull/1526
 * Changes for Station Announcer: the switch state comes from our own PointsClient (the PR's
 * core-side Points class does not exist in MTR 4.0.1), MTR internals are reached through mixins,
 * and a right-click on the point machine sends our own packet.
 */
package com.stationannouncer.client.mtr.points;

import com.stationannouncer.mixin.CustomResourceLoaderPointsInvoker;

import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mapping.holder.Direction;
import org.mtr.mapping.holder.Identifier;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mod.client.IDrawing;
import org.mtr.mod.resource.CustomResourceTools;

import javax.annotation.Nullable;

/**
 * A rail style's OBJ segment split into its parts (sleeper, left rail, right rail), so a turnout can be drawn from the
 * style's own geometry and texture: rails can be moved one at a time and sleepers lengthened.
 * Only plain OBJ styles can be split; other styles keep their normal rendering at points.
 */
public final class RailObjModel {

	public final Identifier texture;
	public final ObjectArrayList<Face> sleeper = new ObjectArrayList<>();
	public final ObjectArrayList<Face> leftRail = new ObjectArrayList<>();
	public final ObjectArrayList<Face> rightRail = new ObjectArrayList<>();
	/** Chairs / clips / pads, kept apart and not drawn in a turnout: under moved or missing rails they float as blobs. */
	public final ObjectArrayList<Face> fastening = new ObjectArrayList<>();
	/**
	 * Top strips for a lengthened bearer's ends, cut from the plain end of the sleeper's top texture: the top itself is
	 * never stretched, or the rail pads painted on it would slide out from under the rails.
	 */
	public final ObjectArrayList<Face> sleeperEnds = new ObjectArrayList<>();
	public final double yOffset;
	/** Half the sleeper's length (largest |x| of its faces); a bearer is lengthened only at these ends. */
	public double sleeperHalfWidth = 1.25;
	/** Half the sleeper's size along the track (its own width) */
	public double sleeperHalfDepth = 0.15;

	private static final Object2ObjectOpenHashMap<String, RailObjModel> CACHE = new Object2ObjectOpenHashMap<>();
	private static final RailObjModel NONE = new RailObjModel(new Identifier("minecraft", "missing"), 0);
	/**
	 * Faces whose centre is this far or more from the track centre line, but not past the rail edge, belong to a rail.
	 */
	private static final double RAIL_MIN = 0.55;
	private static final double RAIL_MAX = 0.9;

	private RailObjModel(Identifier texture, double yOffset) {
		this.texture = texture;
		this.yOffset = yOffset;
	}

	/**
	 * @return the split model for a rail style's OBJ, or {@code null} if it can't be split (not an OBJ, no rails found)
	 */
	@Nullable
	public static RailObjModel get(String modelResource, String textureResource, double yOffset) {
		final RailObjModel railObjModel = CACHE.computeIfAbsent(modelResource + "|" + textureResource, key -> load(modelResource, textureResource, yOffset, true));
		return railObjModel == NONE ? null : railObjModel;
	}

	/**
	 * Load a whole OBJ model without splitting it; all faces end up in {@link #sleeper}. Used for the point machine.
	 */
	@Nullable
	public static RailObjModel getWhole(String modelResource) {
		final RailObjModel railObjModel = CACHE.computeIfAbsent("whole|" + modelResource, key -> load(modelResource, "", 0, false));
		return railObjModel == NONE ? null : railObjModel;
	}

	public static void clearCache() {
		CACHE.clear();
	}

	private static RailObjModel load(String modelResource, String textureResource, double yOffset, boolean splitParts) {
		if (!modelResource.endsWith(".obj")) {
			return NONE;
		}
		try {
			final String obj = CustomResourceLoaderPointsInvoker.stationAnnouncer$readResource(CustomResourceTools.formatIdentifierWithDefault(modelResource, "obj"));
			final Identifier texture = CustomResourceTools.formatIdentifierWithDefault(textureResource.isEmpty() ? modelResource.replace(".obj", ".png") : textureResource, "png");
			final RailObjModel railObjModel = new RailObjModel(texture, yOffset);
			final ObjectArrayList<double[]> positions = new ObjectArrayList<>();
			final ObjectArrayList<double[]> uvs = new ObjectArrayList<>();

			// Faces beside the rails: the rail itself, or the chairs / clips / pads that hold it to a sleeper
			final ObjectArrayList<Object[]> railBand = new ObjectArrayList<>();
			double minZ = Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
			for (final String rawLine : obj.split("\n")) {
				final String[] split = rawLine.trim().split("\\s+");
				if (split.length == 0) {
					continue;
				}
				switch (split[0]) {
					case "v":
						positions.add(new double[]{Double.parseDouble(split[1]), Double.parseDouble(split[2]), Double.parseDouble(split[3])});
						break;
					case "vt":
						uvs.add(new double[]{Double.parseDouble(split[1]), Double.parseDouble(split[2])});
						break;
					case "f":
						if (split.length >= 4) {
							final int count = Math.min(4, split.length - 1);
							final double[][] facePositions = new double[4][];
							final double[][] faceUvs = new double[4][];
							for (int i = 0; i < 4; i++) {
								final String[] indices = split[1 + Math.min(i, count - 1)].split("/");
								facePositions[i] = positions.get(Integer.parseInt(indices[0]) - 1);
								faceUvs[i] = indices.length > 1 && !indices[1].isEmpty() ? uvs.get(Integer.parseInt(indices[1]) - 1) : new double[]{0, 0};
							}
							final Face face = new Face(facePositions, faceUvs);
							final double centreX = Math.abs(face.centreX);
							if (splitParts && centreX >= RAIL_MIN && centreX < RAIL_MAX) {
								railBand.add(new Object[]{face, facePositions});
							} else {
								railObjModel.sleeper.add(face);
							}
							for (final double[] position : facePositions) {
								minZ = Math.min(minZ, position[2]);
								maxZ = Math.max(maxZ, position[2]);
							}
						}
						break;
					default:
						break;
				}
			}

			// A fastening is short along the track and stands clear of the segment's ends; it belongs to its sleeper (a
			// route drawn without sleepers of its own must not leave its clips floating on the bearers under it)
			final double extent = maxZ - minZ;
			for (final Object[] entry : railBand) {
				final Face face = (Face) entry[0];
				double faceMin = Double.MAX_VALUE, faceMax = -Double.MAX_VALUE;
				for (final double[] position : (double[][]) entry[1]) {
					faceMin = Math.min(faceMin, position[2]);
					faceMax = Math.max(faceMax, position[2]);
				}
				final boolean endCap = faceMax - faceMin < 1E-4 && (Math.abs(faceMin - minZ) < 1E-4 || Math.abs(faceMax - maxZ) < 1E-4);
				if (extent > 0.1 && faceMax - faceMin < extent * 0.5 && !endCap) {
					railObjModel.fastening.add(face);
				} else {
					(face.centreX < 0 ? railObjModel.leftRail : railObjModel.rightRail).add(face);
				}
			}

			if (splitParts) {
				// The sleeper's top: the highest point of its plain ends, beyond the rails
				double top = -Double.MAX_VALUE;
				for (final Face face : railObjModel.sleeper) {
					if (Math.abs(face.centreX) >= 1.0) {
						top = Math.max(top, face.maxY);
					}
				}
				if (top > -Double.MAX_VALUE) {
					final ObjectArrayList<Face> kept = new ObjectArrayList<>();
					for (final Face face : railObjModel.sleeper) {
						final double x = Math.abs(face.centreX);
						(x >= 0.3 && x < 1.0 && face.minY >= top - 1E-3 && face.maxY > top + 1E-3 ? railObjModel.fastening : kept).add(face);
					}
					railObjModel.sleeper.clear();
					railObjModel.sleeper.addAll(kept);
				}
			}

			double halfWidth = 0;
			double halfDepth = 0;
			for (final Face face : railObjModel.sleeper) {
				halfWidth = Math.max(halfWidth, face.maxAbsX());
				halfDepth = Math.max(halfDepth, face.maxAbsZ());
			}
			if (halfDepth > 0.02 && halfDepth < 1) {
				railObjModel.sleeperHalfDepth = halfDepth;
			}
			if (halfWidth > 0.5) {
				railObjModel.sleeperHalfWidth = halfWidth;
			}
			if (splitParts) {
				addSleeperEnds(railObjModel);
			}
			return splitParts && (railObjModel.leftRail.isEmpty() || railObjModel.rightRail.isEmpty()) || railObjModel.sleeper.isEmpty() && !splitParts ? NONE : railObjModel;
		} catch (Exception e) {
			return NONE;
		}
	}

	private static void addSleeperEnds(RailObjModel model) {
		final double hw = model.sleeperHalfWidth;
		double topY = -Double.MAX_VALUE;
		for (final Face face : model.sleeper) {
			topY = Math.max(topY, face.maxY);
		}
		for (final Face face : model.sleeper) {
			if (face.minY < topY - 1E-4 || face.maxAbsX() < hw - 1E-3) {
				continue;
			}
			double minX = Double.MAX_VALUE;
			for (final double[] corner : face.rawPositions) {
				minX = Math.min(minX, corner[0]);
			}
			if (minX > -hw + 1E-3) {
				continue;
			}
			face.top = true;
			for (int side = -1; side <= 1; side += 2) {
				final ObjectArrayList<Integer> outer = new ObjectArrayList<>();
				final ObjectArrayList<Integer> inner = new ObjectArrayList<>();
				for (int i = 0; i < 4; i++) {
					(face.rawPositions[i][0] * side > 0 ? outer : inner).add(i);
				}
				if (outer.size() != 2 || inner.size() != 2) {
					continue;
				}
				final double[][] positions = new double[4][];
				final double[][] uvs = new double[4][];
				for (int k = 0; k < 2; k++) {
					final int o = outer.get(k);
					int partner = inner.get(0);
					if (Math.abs(face.rawPositions[inner.get(1)][2] - face.rawPositions[o][2]) < Math.abs(face.rawPositions[partner][2] - face.rawPositions[o][2])) {
						partner = inner.get(1);
					}
					final double[] outerPosition = face.rawPositions[o];
					final double[] partnerPosition = face.rawPositions[partner];
					final double span = outerPosition[0] - partnerPosition[0];
					final double t = Math.abs(span) < 1E-6 ? 1 : (side * (hw - 0.15) - partnerPosition[0]) / span;
					final double[] uvOuter = face.rawUvs[o];
					final double[] uvPartner = face.rawUvs[partner];
					final double[] uvInner = {uvPartner[0] + (uvOuter[0] - uvPartner[0]) * t, uvPartner[1] + (uvOuter[1] - uvPartner[1]) * t};
					// A loop: inner 0, outer 0, outer 1, inner 1. The outer edge sits a hair past the end, which marks it for lengthening
					positions[k == 0 ? 0 : 3] = new double[]{side * hw, outerPosition[1], outerPosition[2]};
					uvs[k == 0 ? 0 : 3] = uvInner;
					positions[k == 0 ? 1 : 2] = new double[]{side * (hw + 0.001), outerPosition[1], outerPosition[2]};
					uvs[k == 0 ? 1 : 2] = uvOuter;
				}
				model.sleeperEnds.add(new Face(positions, uvs));
			}
		}
	}

	/**
	 * One face of the model. Its corners are reordered to match {@link GraphicsHolder#drawTextureInWorld}, which maps a UV
	 * rectangle to the corners in the order (u1, v2), (u2, v2), (u2, v1), (u1, v1).
	 */
	public static final class Face {

		private final double[][] corners = new double[4][];
		private final float u1;
		private final float v1;
		private final float u2;
		private final float v2;
		private final double centreX;
		private final double minY;
		private final double maxY;
		private final double[][] rawPositions;
		private final double[][] rawUvs;
		/** The sleeper's top across its whole length: drawn at its own size even on a lengthened bearer. */
		public boolean top;

		private Face(double[][] positions, double[][] uvs) {
			rawPositions = positions;
			rawUvs = uvs;
			double minU = Double.MAX_VALUE, maxU = -Double.MAX_VALUE, minV = Double.MAX_VALUE, maxV = -Double.MAX_VALUE, sumX = 0;
			for (int i = 0; i < 4; i++) {
				minU = Math.min(minU, uvs[i][0]);
				maxU = Math.max(maxU, uvs[i][0]);
				minV = Math.min(minV, uvs[i][1]);
				maxV = Math.max(maxV, uvs[i][1]);
				sumX += positions[i][0];
			}
			u1 = (float) minU;
			v1 = (float) minV;
			u2 = (float) maxU;
			v2 = (float) maxV;
			centreX = sumX / 4;
			double lowY = Double.MAX_VALUE, highY = -Double.MAX_VALUE;
			for (int i = 0; i < 4; i++) {
				lowY = Math.min(lowY, positions[i][1]);
				highY = Math.max(highY, positions[i][1]);
			}
			minY = lowY;
			maxY = highY;
			final double[][] targets = {{minU, maxV}, {maxU, maxV}, {maxU, minV}, {minU, minV}};
			final boolean[] used = new boolean[4];
			for (int i = 0; i < 4; i++) {
				int best = 0;
				double bestDistance = Double.MAX_VALUE;
				for (int j = 0; j < 4; j++) {
					final double distance = used[j] ? Double.MAX_VALUE : Math.abs(uvs[j][0] - targets[i][0]) + Math.abs(uvs[j][1] - targets[i][1]);
					if (distance < bestDistance) {
						bestDistance = distance;
						best = j;
					}
				}
				used[best] = true;
				corners[i] = positions[best];
			}
		}

		double maxAbsZ() {
			double max = 0;
			for (final double[] corner : corners) {
				max = Math.max(max, Math.abs(corner[2]));
			}
			return max;
		}

		/**
		 * Which end of the sleeper this face is nearer to (model x): 1 or -1
		 */
		double side() {
			return centreX >= 0 ? 1 : -1;
		}

		double maxAbsX() {
			double max = 0;
			for (final double[] corner : corners) {
				max = Math.max(max, Math.abs(corner[0]));
			}
			return max;
		}

		/**
		 * Draw this face placed along the track.
		 *
		 * @param transform maps a model corner (x across, y up, z along) to world coordinates
		 */
		public void draw(GraphicsHolder graphicsHolder, Vector3d offset, CornerTransform transform, int light) {
			drawQuad(graphicsHolder, offset, transform.apply(corners[0]), transform.apply(corners[1]), transform.apply(corners[2]), transform.apply(corners[3]), u1, v1, u2, v2, light);
		}

		/**
		 * Draw this face cut off at {@code minX} and {@code maxX} across the track (model x). The cut part is left out, not
		 * squashed: the UV rectangle is cut by the same amount, so the texture stays where it was. A face lying wholly past a
		 * cut (the sleeper's end) is moved onto the cut.
		 */
		public void drawClipped(GraphicsHolder graphicsHolder, Vector3d offset, CornerTransform transform, int light, double minX, double maxX) {
			final double[][] clipped = {corners[0].clone(), corners[1].clone(), corners[2].clone(), corners[3].clone()};
			// Corner slots map to (u1, v2), (u2, v2), (u2, v1), (u1, v1)
			final float[] uv = {u1, v1, u2, v2};
			if (!clip(clipped, uv, maxX, 1) || !clip(clipped, uv, minX, -1)) {
				return;
			}
			drawQuad(graphicsHolder, offset, transform.apply(clipped[0]), transform.apply(clipped[1]), transform.apply(clipped[2]), transform.apply(clipped[3]), uv[0], uv[1], uv[2], uv[3], light);
		}

		/**
		 * @return false if the face is cut away entirely
		 */
		private static boolean clip(double[][] corners, float[] uv, double limit, int side) {
			final boolean[] outside = new boolean[4];
			int count = 0;
			double lowX = Double.MAX_VALUE, highX = -Double.MAX_VALUE;
			for (int i = 0; i < 4; i++) {
				outside[i] = (corners[i][0] - limit) * side > 1E-5;
				count += outside[i] ? 1 : 0;
				lowX = Math.min(lowX, corners[i][0]);
				highX = Math.max(highX, corners[i][0]);
			}
			if (count == 0) {
				return true;
			}
			if (count == 4) {
				// An end face standing across the sleeper moves with the cut; anything else past it is gone
				if (highX - lowX < 1E-4) {
					for (final double[] corner : corners) {
						corner[0] = limit;
					}
					return true;
				}
				return false;
			}
			// Slot pairs along each UV edge: {outer, partner, uv index changed}
			final int[][] edges = {{1, 0, 2}, {2, 3, 2}, {0, 1, 0}, {3, 2, 0}, {0, 3, 3}, {1, 2, 3}, {3, 0, 1}, {2, 1, 1}};
			if (count == 2) {
				for (int pair = 0; pair < 4; pair++) {
					final int[] first = edges[pair * 2];
					final int[] second = edges[pair * 2 + 1];
					if (outside[first[0]] && outside[second[0]] && !outside[first[1]] && !outside[second[1]]) {
						final double[] outer = corners[first[0]];
						final double[] partner = corners[first[1]];
						final double span = outer[0] - partner[0];
						final double t = Math.abs(span) < 1E-6 ? 1 : (limit - partner[0]) / span;
						// u1/u2 or v1/v2: the partner side keeps its value, the outer side moves towards it
						final int changed = first[2];
						final int kept = changed == 0 ? 2 : changed == 2 ? 0 : changed == 1 ? 3 : 1;
						uv[changed] = (float) (uv[kept] + (uv[changed] - uv[kept]) * t);
						for (final int slot : new int[]{first[0], second[0]}) {
							final double[] corner = corners[slot];
							final double[] from = corners[slot == first[0] ? first[1] : second[1]];
							final double s = Math.abs(corner[0] - from[0]) < 1E-6 ? 1 : (limit - from[0]) / (corner[0] - from[0]);
							corner[1] = from[1] + (corner[1] - from[1]) * s;
							corner[2] = from[2] + (corner[2] - from[2]) * s;
							corner[0] = limit;
						}
						return true;
					}
				}
			}
			// Not a face cut cleanly by the plane: pull the corners in
			for (final double[] corner : corners) {
				if ((corner[0] - limit) * side > 0) {
					corner[0] = limit;
				}
			}
			return true;
		}

		private static Direction getDirection(double x, double y, double z) {
			final double absX = Math.abs(x), absY = Math.abs(y), absZ = Math.abs(z);
			if (absY >= absX && absY >= absZ) {
				return y >= 0 ? Direction.UP : Direction.DOWN;
			} else if (absX >= absZ) {
				return x >= 0 ? Direction.EAST : Direction.WEST;
			} else {
				return z >= 0 ? Direction.SOUTH : Direction.NORTH;
			}
		}
	}

	/**
	 * Draw a quad seen from both sides, shaded by the direction it faces. Corners in the order (u1, v2), (u2, v2), (u2, v1), (u1, v1).
	 */
	public static void drawQuad(GraphicsHolder graphicsHolder, Vector3d offset, double[] p1, double[] p2, double[] p3, double[] p4, float u1, float v1, float u2, float v2, int light) {
		final double ax = p2[0] - p1[0], ay = p2[1] - p1[1], az = p2[2] - p1[2];
		final double bx = p4[0] - p1[0], by = p4[1] - p1[1], bz = p4[2] - p1[2];
		final double nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
		final Direction facing = Face.getDirection(nx, ny, nz);
		final Direction opposite = Face.getDirection(-nx, -ny, -nz);
		IDrawing.drawTexture(graphicsHolder, p1[0], p1[1], p1[2], p2[0], p2[1], p2[2], p3[0], p3[1], p3[2], p4[0], p4[1], p4[2], offset, u1, v1, u2, v2, facing, 0xFFFFFFFF, light);
		IDrawing.drawTexture(graphicsHolder, p4[0], p4[1], p4[2], p3[0], p3[1], p3[2], p2[0], p2[1], p2[2], p1[0], p1[1], p1[2], offset, u1, v2, u2, v1, opposite, 0xFFFFFFFF, light);
	}

	@FunctionalInterface
	public interface CornerTransform {
		double[] apply(double[] corner);
	}
}
