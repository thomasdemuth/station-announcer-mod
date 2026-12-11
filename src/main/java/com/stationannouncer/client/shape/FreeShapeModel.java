package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeData;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.renderer.v1.Renderer;
import net.fabricmc.fabric.api.renderer.v1.RendererAccess;
import net.fabricmc.fabric.api.renderer.v1.material.BlendMode;
import net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial;
import net.fabricmc.fabric.api.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.renderer.v1.render.RenderContext;
import net.fabricmc.fabric.api.rendering.data.v1.RenderAttachedBlockView;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayers;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.render.model.Baker;
import net.minecraft.client.render.model.ModelBakeSettings;
import net.minecraft.client.render.model.UnbakedModel;
import net.minecraft.client.render.model.json.ModelOverrideList;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.util.SpriteIdentifier;
import net.minecraft.item.ItemStack;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.BlockRenderView;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The Shape Block's model: quads built from its {@link ShapeData} while the chunk is
 * meshed (Fabric renderer API — Sodium needs Indium). A shape's faces are computed once
 * (greedy-merged per direction and texture) and kept on the interned {@link ShapeData}, so
 * every block with the same content shares them. Faces on the cell boundary carry a cull
 * face and vanish against solid neighbours like any block's; a side covered by a
 * neighbouring Shape Block is not drawn at all.
 */
@Environment(EnvType.CLIENT)
public final class FreeShapeModel implements UnbakedModel, BakedModel {
    private static final Direction[] DIRS = Direction.values();
    private static final SpriteIdentifier PARTICLE = new SpriteIdentifier(PlayerScreenHandler.BLOCK_ATLAS_TEXTURE,
            new Identifier("minecraft", "block/smooth_stone"));
    /** A material block's look per side: sprite + tint index. Dropped when models are baked again. */
    private record Look(Sprite[] sprites, int[] tints, BlockState state, RenderMaterial material) {
    }

    private final ConcurrentHashMap<Block, Look> looks = new ConcurrentHashMap<>();
    private Sprite particle;

    // ------------------------------------------------------------------ mesh

    /**
     * A shape's faces, merged (greedy) per direction and texture. {@code inner} are the faces inside
     * the cell; {@code side[d]} those lying on the cell boundary toward direction d, kept apart so a
     * side that a neighbouring shape covers is skipped whole. A quad is: direction ordinal, box
     * x0,y0,z0,x1,y1,z1 in blocks (flat on the direction's axis), palette index.
     */
    private static final class Mesh {
        float[][] inner;
        final float[][][] side = new float[6][][];
        int count;
    }

    private static Mesh mesh(ShapeData data) {
        if (data.mesh instanceof Mesh cached) {
            return cached;
        }
        Mesh mesh = new Mesh();
        List<float[]> inner = new ArrayList<>();
        int[] mask = new int[256];
        boolean[] seeThrough = new boolean[Math.max(1, data.paletteSize())];
        for (int m = 0; m < seeThrough.length; m++) {
            seeThrough[m] = !data.material(m).getDefaultState().isOpaque();
        }
        for (Direction dir : DIRS) {
            int d = dir.ordinal();
            boolean positive = dir.getDirection() == Direction.AxisDirection.POSITIVE;
            List<float[]> side = new ArrayList<>();
            for (int s = 0; s < 16; s++) {
                boolean any = false;
                for (int j = 0; j < 16; j++) {
                    for (int i = 0; i < 16; i++) {
                        int x, y, z;
                        switch (dir.getAxis()) {
                            case Y -> {
                                x = i;
                                y = s;
                                z = j;
                            }
                            case Z -> {
                                x = i;
                                y = j;
                                z = s;
                            }
                            default -> {
                                x = s;
                                y = j;
                                z = i;
                            }
                        }
                        int nx = x + dir.getOffsetX(), ny = y + dir.getOffsetY(), nz = z + dir.getOffsetZ();
                        boolean inside = (nx | ny | nz) >= 0 && nx < 16 && ny < 16 && nz < 16;
                        boolean shown = data.get(x, y, z);
                        if (shown && inside && data.get(nx, ny, nz)) {
                            // behind another texture of this block: seen only through one that is see-through (glass)
                            int mine = data.materialIndex(x, y, z);
                            int theirs = data.materialIndex(nx, ny, nz);
                            shown = mine != theirs && seeThrough[theirs];
                        }
                        mask[j * 16 + i] = shown ? data.materialIndex(x, y, z) + 1 : 0;
                        any |= shown;
                    }
                }
                if (!any) {
                    continue;
                }
                boolean boundary = positive ? s == 15 : s == 0;
                float plane = (positive ? s + 1 : s) / 16f;
                for (int j = 0; j < 16; j++) {
                    for (int i = 0; i < 16; i++) {
                        int m = mask[j * 16 + i];
                        if (m == 0) {
                            continue;
                        }
                        int i1 = i + 1;
                        while (i1 < 16 && mask[j * 16 + i1] == m) {
                            i1++;
                        }
                        int j1 = j + 1;
                        grow:
                        while (j1 < 16) {
                            for (int k = i; k < i1; k++) {
                                if (mask[j1 * 16 + k] != m) {
                                    break grow;
                                }
                            }
                            j1++;
                        }
                        for (int b = j; b < j1; b++) {
                            for (int a = i; a < i1; a++) {
                                mask[b * 16 + a] = 0;
                            }
                        }
                        float a0 = i / 16f, a1 = i1 / 16f, b0 = j / 16f, b1 = j1 / 16f;
                        float[] quad = switch (dir.getAxis()) {
                            case Y -> new float[]{d, a0, plane, b0, a1, plane, b1, m - 1};
                            case Z -> new float[]{d, a0, b0, plane, a1, b1, plane, m - 1};
                            default -> new float[]{d, plane, b0, a0, plane, b1, a1, m - 1};
                        };
                        (boundary ? side : inner).add(quad);
                        i = i1 - 1;
                    }
                }
            }
            mesh.side[d] = side.toArray(new float[0][]);
            mesh.count += side.size();
        }
        mesh.inner = inner.toArray(new float[0][]);
        mesh.count += inner.size();
        data.mesh = mesh;
        return mesh;
    }

    /** How many faces a shape costs in the chunk mesh (for the tools' readout). */
    public static int quadCount(ShapeData data) {
        return mesh(data).count;
    }

    // ------------------------------------------------------------------ emit

    private Look look(Block block) {
        Look look = looks.get(block);
        if (look != null) {
            return look;
        }
        BlockState state = block.getDefaultState();
        BakedModel model = MinecraftClient.getInstance().getBlockRenderManager().getModel(state);
        Sprite[] sprites = new Sprite[6];
        int[] tints = new int[6];
        for (Direction dir : DIRS) {
            List<BakedQuad> quads = model.getQuads(state, dir, Random.create(42L));
            if (quads.isEmpty()) {
                // not a cube: take whatever it draws without a cull face that looks this way
                for (BakedQuad quad : model.getQuads(state, null, Random.create(42L))) {
                    if (quad.getFace() == dir) {
                        quads = List.of(quad);
                        break;
                    }
                }
            }
            sprites[dir.ordinal()] = quads.isEmpty() ? model.getParticleSprite() : quads.get(0).getSprite();
            tints[dir.ordinal()] = quads.isEmpty() || !quads.get(0).hasColor() ? -1 : quads.get(0).getColorIndex();
        }
        Renderer renderer = RendererAccess.INSTANCE.getRenderer();
        RenderMaterial material = renderer == null ? null
                : renderer.materialFinder().blendMode(BlendMode.fromRenderLayer(RenderLayers.getBlockLayer(state))).find();
        look = new Look(sprites, tints, state, material);
        looks.put(block, look);
        return look;
    }

    @Override
    public boolean isVanillaAdapter() {
        return false;
    }

    @Override
    public void emitBlockQuads(BlockRenderView world, BlockState state, BlockPos pos, Supplier<Random> randomSupplier,
                               RenderContext context) {
        Object attachment = world instanceof RenderAttachedBlockView view ? view.getBlockEntityRenderAttachment(pos) : null;
        ShapeData data = attachment instanceof ShapeData shape ? shape : ShapeData.DEFAULT;
        Mesh mesh = mesh(data);
        QuadEmitter emitter = context.getEmitter();
        Look[] used = new Look[data.paletteSize()];
        emit(mesh.inner, null, data, used, emitter, world, pos);
        for (Direction dir : DIRS) {
            float[][] side = mesh.side[dir.ordinal()];
            if (side.length != 0 && !covered(world, pos, dir, data)) {
                emit(side, dir, data, used, emitter, world, pos);
            }
        }
    }

    private void emit(float[][] quads, @Nullable Direction cull, ShapeData data, Look[] used, QuadEmitter emitter,
                      BlockRenderView world, BlockPos pos) {
        for (float[] q : quads) {
            Direction dir = DIRS[(int) q[0]];
            int m = (int) q[7];
            Look look = used[m];
            if (look == null) {
                look = used[m] = look(data.material(m));
            }
            float x0 = q[1], y0 = q[2], z0 = q[3], x1 = q[4], y1 = q[5], z1 = q[6];
            switch (dir) {
                case UP -> emitter.pos(0, x0, y0, z0).pos(1, x0, y0, z1).pos(2, x1, y0, z1).pos(3, x1, y0, z0);
                case DOWN -> emitter.pos(0, x0, y0, z1).pos(1, x0, y0, z0).pos(2, x1, y0, z0).pos(3, x1, y0, z1);
                case EAST -> emitter.pos(0, x0, y1, z1).pos(1, x0, y0, z1).pos(2, x0, y0, z0).pos(3, x0, y1, z0);
                case WEST -> emitter.pos(0, x0, y1, z0).pos(1, x0, y0, z0).pos(2, x0, y0, z1).pos(3, x0, y1, z1);
                case SOUTH -> emitter.pos(0, x0, y1, z0).pos(1, x0, y0, z0).pos(2, x1, y0, z0).pos(3, x1, y1, z0);
                default -> emitter.pos(0, x1, y1, z0).pos(1, x1, y0, z0).pos(2, x0, y0, z0).pos(3, x0, y1, z0);
            }
            emitter.cullFace(cull);
            emitter.nominalFace(dir);
            if (look.material() != null) {
                emitter.material(look.material());
            }
            emitter.spriteBake(look.sprites()[dir.ordinal()], MutableQuadView.BAKE_LOCK_UV);
            int tint = look.tints()[dir.ordinal()];
            int color = tint < 0 ? -1
                    : 0xFF000000 | MinecraftClient.getInstance().getBlockColors().getColor(look.state(), world, pos, tint);
            emitter.color(color, color, color, color);
            emitter.emit();
        }
    }

    /**
     * True when the Shape Block on {@code dir} fills every pixel this block touches it with, in
     * textures that hide what is behind them: nobody can see this side (a run of one profile, or a
     * carved wall, then costs its visible faces only).
     */
    private static boolean covered(BlockRenderView world, BlockPos pos, Direction dir, ShapeData data) {
        BlockPos beside = pos.offset(dir);
        if (!(world instanceof RenderAttachedBlockView view)
                || !(view.getBlockEntityRenderAttachment(beside) instanceof ShapeData next) || !next.allOpaque()) {
            return false;
        }
        // A nudged block of the pair no longer meets the other face to face.
        it.unimi.dsi.fastutil.longs.Long2LongMap nudges = com.stationannouncer.block.Nudge.CLIENT;
        if (nudges != null && (nudges.get(pos.asLong()) != 0 || nudges.get(beside.asLong()) != 0)) {
            return false;
        }
        long[] mine = data.layer(dir.ordinal());
        long[] theirs = next.layer(dir.getOpposite().ordinal());
        return (mine[0] & ~theirs[0] | mine[1] & ~theirs[1] | mine[2] & ~theirs[2] | mine[3] & ~theirs[3]) == 0;
    }

    @Override
    public void emitItemQuads(ItemStack stack, Supplier<Random> randomSupplier, RenderContext context) {
    }

    // ------------------------------------------------------------ BakedModel

    @Override
    public List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction face, Random random) {
        return List.of();
    }

    @Override
    public boolean useAmbientOcclusion() {
        return true;
    }

    @Override
    public boolean hasDepth() {
        return true;
    }

    @Override
    public boolean isSideLit() {
        return true;
    }

    @Override
    public boolean isBuiltin() {
        return false;
    }

    @Override
    public Sprite getParticleSprite() {
        return particle;
    }

    @Override
    public ModelTransformation getTransformation() {
        return ModelTransformation.NONE;
    }

    @Override
    public ModelOverrideList getOverrides() {
        return ModelOverrideList.EMPTY;
    }

    // ---------------------------------------------------------- UnbakedModel

    @Override
    public Collection<Identifier> getModelDependencies() {
        return List.of();
    }

    @Override
    public void setParents(Function<Identifier, UnbakedModel> modelLoader) {
    }

    @Nullable
    @Override
    public BakedModel bake(Baker baker, Function<SpriteIdentifier, Sprite> textureGetter, ModelBakeSettings rotationContainer,
                           Identifier modelId) {
        particle = textureGetter.apply(PARTICLE);
        looks.clear();
        return this;
    }
}
