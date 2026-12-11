package com.stationannouncer.client.material;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.render.model.Baker;
import net.minecraft.client.render.model.ModelBakeSettings;
import net.minecraft.client.render.model.UnbakedModel;
import net.minecraft.client.render.model.json.JsonUnbakedModel;
import net.minecraft.client.render.model.json.ModelOverrideList;
import net.minecraft.client.render.model.json.ModelTransformation;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.util.SpriteIdentifier;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A block model whose quads are computed in Java from the blockstate — the
 * shapes JSON cannot express (a 1:12 slope, a cut along a curve) and the
 * textures JSON cannot know in advance (any full block's, from the material
 * palette).
 *
 * <p>It is a plain {@link BakedModel}: {@code getQuads(state, side, random)}
 * builds (once per state, then cached) and returns the quads. That is the path
 * Sodium meshes without the Fabric renderer API, so these blocks get the
 * normal chunk pipeline — smooth lighting, AO, face culling — on Thomas's
 * Sodium-without-Indium setup.</p>
 *
 * <p>A {@link Geometry} describes faces in block pixels (0..16) with the
 * direction they project their texture from ({@code face}) and the side they
 * are culled against ({@code cull}, null = never). Textures are world-aligned
 * like vanilla's {@code uvlock}: a face's uv comes from its vertex positions,
 * so neighbouring blocks — and full blocks of the same material — continue the
 * texture seamlessly. Winding is fixed up from the intended normal, so
 * geometry code never has to get vertex order right.</p>
 */
@Environment(EnvType.CLIENT)
public final class ShapeModel implements UnbakedModel, BakedModel {
    /** Where a face's texture comes from. */
    public sealed interface Tex permits Tex.Material, Tex.Second, Tex.Fixed {
        /** The block's material, the sprite it uses on {@code face}'s side. */
        record Material() implements Tex {
        }

        /** The block's second material ({@link Geometry#secondMaterial}: a mixed slab's top half). */
        record Second() implements Tex {
        }

        /** A fixed sprite by name (a key of the model's texture map). */
        record Fixed(String key) implements Tex {
        }

        Tex MATERIAL = new Material();
        Tex SECOND = new Second();
    }

    /**
     * One face: 4 vertices (x,y,z in px; a triangle repeats a vertex), the
     * outward normal it should face, the direction its texture projects from,
     * its cull side (nullable), its texture, and an optional explicit uv
     * (8 floats, 0..16 px on the sprite) replacing the projected one.
     */
    public record Face(float[] v, float nx, float ny, float nz, Direction face, @Nullable Direction cull, Tex tex,
                       float @Nullable [] uv) {
        public static Face of(float[] v, Direction face, @Nullable Direction cull, Tex tex) {
            return new Face(v, face.getOffsetX(), face.getOffsetY(), face.getOffsetZ(), face, cull, tex, null);
        }
    }

    /** Computes a state's faces (block pixels), and which material they wear. */
    public interface Geometry {
        List<Face> faces(BlockState state);

        /**
         * Weighted look variants of a state (null = one look), picked per block from the
         * render random like vanilla's weighted models — the concrete floor's grime.
         */
        default int @Nullable [] variantWeights(BlockState state) {
            return null;
        }

        /** The faces of one variant (only called when {@link #variantWeights} is non-null). */
        default List<Face> faces(BlockState state, int variant) {
            return faces(state);
        }

        /** The material a state wears (null for fixed-texture geometry). */
        @Nullable
        default BlockState material(BlockState state) {
            return null;
        }

        /** The second material, for faces textured {@link Tex#SECOND} (null = none). */
        @Nullable
        default BlockState secondMaterial(BlockState state) {
            return null;
        }

        /**
         * Smooth-lighting AO for this geometry. Vanilla samples AO for a face that
         * is not flush with the block side from the block's OWN cell and treats any
         * full-cube neighbour as an occluder, so a long 1:12 slope picks up a dark
         * band beside a full-cube landing (seen on the rig). Sloped geometry turns
         * it off and lights flat: an upward slope then reads as bright as any top.
         */
        default boolean ambientOcclusion() {
            return true;
        }
    }

    /** Tint indices at or above this belong to the second material (index − offset). */
    public static final int SECOND_TINT_OFFSET = 1000;

    private final Geometry geometry;
    private final Map<String, Identifier> textures;
    private final @Nullable String particleKey;

    // baked
    private Map<String, Sprite> sprites = Map.of();
    private Sprite particle;
    private final Map<BlockState, List<BakedQuad>[]> cache = new ConcurrentHashMap<>();
    private final Map<BlockState, List<BakedQuad>[][]> variantCache = new ConcurrentHashMap<>();
    private volatile int cacheVersion = -1;

    public ShapeModel(Geometry geometry, Map<String, Identifier> textures, @Nullable String particleKey) {
        this.geometry = geometry;
        this.textures = textures;
        this.particleKey = particleKey;
    }

    // ------------------------------------------------------------ unbaked

    @Override
    public Collection<Identifier> getModelDependencies() {
        return List.of();
    }

    @Override
    public void setParents(Function<Identifier, UnbakedModel> modelLoader) {
    }

    @Nullable
    @Override
    public BakedModel bake(Baker baker, Function<SpriteIdentifier, Sprite> textureGetter, ModelBakeSettings rotation, Identifier modelId) {
        // A resource reload re-bakes every model; material sprites from the old atlas must go.
        MaterialSprites.invalidate();
        ShapeModel baked = new ShapeModel(geometry, textures, particleKey);
        Map<String, Sprite> resolved = new java.util.HashMap<>();
        textures.forEach((key, id) -> resolved.put(key,
                textureGetter.apply(new SpriteIdentifier(PlayerScreenHandler.BLOCK_ATLAS_TEXTURE, id))));
        baked.sprites = resolved;
        baked.particle = particleKey != null && resolved.containsKey(particleKey) ? resolved.get(particleKey)
                : textureGetter.apply(new SpriteIdentifier(PlayerScreenHandler.BLOCK_ATLAS_TEXTURE,
                new Identifier("minecraft", "block/smooth_stone")));
        return baked;
    }

    // ------------------------------------------------------------ baked

    @Override
    public List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, Random random) {
        if (state == null) {
            return List.of();
        }
        int version = MaterialSprites.version();
        if (version != cacheVersion) {
            cache.clear();
            variantCache.clear();
            cacheVersion = version;
        }
        int[] weights = geometry.variantWeights(state);
        if (weights != null && weights.length > 1) {
            int total = 0;
            for (int w : weights) {
                total += w;
            }
            // Vanilla's WeightedBakedModel pick: same random (seeded from the position) → same look.
            int roll = Math.abs((int) random.nextLong()) % Math.max(1, total);
            int variant = 0;
            while (variant < weights.length - 1 && roll >= weights[variant]) {
                roll -= weights[variant];
                variant++;
            }
            @SuppressWarnings("unchecked")
            List<BakedQuad>[][] all = variantCache.computeIfAbsent(state, k -> new List[weights.length][]);
            List<BakedQuad>[] bySide = all[variant];
            if (bySide == null) {
                final int v = variant;
                bySide = build(state, geometry.faces(state, v));
                all[variant] = bySide;
            }
            return bySide[side == null ? 6 : side.ordinal()];
        }
        List<BakedQuad>[] bySide = cache.computeIfAbsent(state, this::build);
        return bySide[side == null ? 6 : side.ordinal()];
    }

    // ------------------------------------------------------------ see-through materials

    /**
     * A block has one render layer (ours: cutout), which draws stained glass as a solid colour. With a
     * Fabric renderer present (Indium beside Sodium) the mesh comes through here instead, and a state
     * whose material is drawn blended by the game (stained glass, tinted glass, ice…) gets its faces in
     * the translucent layer. Without one this is never called and the block looks as before.
     */
    @Override
    public boolean isVanillaAdapter() {
        return false;
    }

    private static final Direction[] CULL_FACES = {Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST,
            Direction.EAST, null};
    private static net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial plainMaterial;
    private static net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial blendedMaterial;

    private static boolean blended(@Nullable BlockState material) {
        return material != null && net.minecraft.client.render.RenderLayers.getBlockLayer(material)
                == net.minecraft.client.render.RenderLayer.getTranslucent();
    }

    @Override
    public void emitBlockQuads(net.minecraft.world.BlockRenderView world, BlockState state, net.minecraft.util.math.BlockPos pos,
                               java.util.function.Supplier<Random> randomSupplier,
                               net.fabricmc.fabric.api.renderer.v1.render.RenderContext context) {
        net.fabricmc.fabric.api.renderer.v1.Renderer renderer = net.fabricmc.fabric.api.renderer.v1.RendererAccess.INSTANCE.getRenderer();
        if (renderer == null) {
            return;
        }
        if (plainMaterial == null) {
            plainMaterial = renderer.materialFinder().find();
            blendedMaterial = renderer.materialFinder()
                    .blendMode(net.fabricmc.fabric.api.renderer.v1.material.BlendMode.TRANSLUCENT).find();
        }
        net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial material =
                blended(geometry.material(state)) || blended(geometry.secondMaterial(state)) ? blendedMaterial : plainMaterial;
        net.fabricmc.fabric.api.renderer.v1.mesh.QuadEmitter emitter = context.getEmitter();
        for (Direction cull : CULL_FACES) {
            // the same random for every side, as the game's own model pass does
            for (BakedQuad quad : getQuads(state, cull, randomSupplier.get())) {
                emitter.fromVanilla(quad, material, cull);
                emitter.emit();
            }
        }
    }

    @Override
    public void emitItemQuads(net.minecraft.item.ItemStack stack, java.util.function.Supplier<Random> randomSupplier,
                              net.fabricmc.fabric.api.renderer.v1.render.RenderContext context) {
    }

    @SuppressWarnings("unchecked")
    private List<BakedQuad>[] build(BlockState state) {
        return build(state, geometry.faces(state));
    }

    @SuppressWarnings("unchecked")
    private List<BakedQuad>[] build(BlockState state, List<Face> faceList) {
        List<BakedQuad>[] bySide = new List[7];
        for (int i = 0; i < 7; i++) {
            bySide[i] = new ArrayList<>();
        }
        BlockState material = geometry.material(state);
        MaterialSprites.Set materialSprites = material == null ? null : MaterialSprites.of(material);
        BlockState second = geometry.secondMaterial(state);
        MaterialSprites.Set secondSprites = second == null ? null : MaterialSprites.of(second);
        for (Face face : faceList) {
            Sprite sprite;
            int tint = -1;
            int uvTransform = 0;
            if (face.tex() instanceof Tex.Fixed fixed) {
                sprite = sprites.getOrDefault(fixed.key(), particle);
            } else if (face.tex() instanceof Tex.Second && secondSprites != null) {
                sprite = secondSprites.sprite(face.face());
                int t = secondSprites.tint(face.face());
                tint = t < 0 ? -1 : t + SECOND_TINT_OFFSET; // the colour provider maps it back to the second material
                uvTransform = secondSprites.uvTransform(face.face());
            } else if (materialSprites != null) {
                sprite = materialSprites.sprite(face.face());
                tint = materialSprites.tint(face.face());
                uvTransform = materialSprites.uvTransform(face.face());
            } else {
                sprite = particle;
            }
            bySide[face.cull() == null ? 6 : face.cull().ordinal()].add(bake(face, sprite, tint, uvTransform));
        }
        return bySide;
    }

    /** One face → a BakedQuad (vertex layout: xyz floats, colour, uv floats, light, normal). */
    public static BakedQuad bake(Face face, Sprite sprite, int tint) {
        return bake(face, sprite, tint, 0);
    }

    /** As {@link #bake(Face, Sprite, int)}, turning the projected uv by a {@link MaterialSprites#transform}. */
    public static BakedQuad bake(Face face, Sprite sprite, int tint, int uvTransform) {
        float[] v = face.v();
        // Wind counter-clockwise seen from outside. The polygon's own normal comes from
        // Newell's method over all four vertices: a clipped polygon can put its first
        // three vertices on one line (or repeat one, for a triangle), and a normal taken
        // from those alone then points nowhere and the face gets culled.
        int[] order = {0, 1, 2, 3};
        float cx = 0, cy = 0, cz = 0;
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float xi = v[i * 3], yi = v[i * 3 + 1], zi = v[i * 3 + 2];
            float xj = v[j * 3], yj = v[j * 3 + 1], zj = v[j * 3 + 2];
            cx += (yi - yj) * (zi + zj);
            cy += (zi - zj) * (xi + xj);
            cz += (xi - xj) * (yi + yj);
        }
        if (cx * face.nx() + cy * face.ny() + cz * face.nz() < 0) {
            order = new int[]{0, 3, 2, 1};
        }
        float len = (float) Math.sqrt(face.nx() * face.nx() + face.ny() * face.ny() + face.nz() * face.nz());
        int normal = packNormal(face.nx() / len, face.ny() / len, face.nz() / len);
        int[] data = new int[32];
        for (int i = 0; i < 4; i++) {
            int src = order[i];
            float x = v[src * 3], y = v[src * 3 + 1], z = v[src * 3 + 2];
            float u, w;
            if (face.uv() != null) {
                u = face.uv()[src * 2];
                w = face.uv()[src * 2 + 1];
            } else {
                float[] projected = project(face.face(), x, y, z);
                if (uvTransform != 0) {
                    projected = MaterialSprites.transform(uvTransform, projected[0], projected[1]);
                }
                u = projected[0];
                w = projected[1];
            }
            int o = i * 8;
            data[o] = Float.floatToRawIntBits(x / 16f);
            data[o + 1] = Float.floatToRawIntBits(y / 16f);
            data[o + 2] = Float.floatToRawIntBits(z / 16f);
            data[o + 3] = -1;
            data[o + 4] = Float.floatToRawIntBits(sprite.getFrameU(clamp16(u) / 16f));
            data[o + 5] = Float.floatToRawIntBits(sprite.getFrameV(clamp16(w) / 16f));
            data[o + 6] = 0;
            data[o + 7] = normal;
        }
        return new BakedQuad(data, tint, face.face(), sprite, true);
    }

    private static float clamp16(float value) {
        return Math.max(0f, Math.min(16f, value));
    }

    /** Vanilla's auto-uv per face direction (what uvlock gives a rotated full block). */
    static float[] project(Direction face, float x, float y, float z) {
        return switch (face) {
            case UP -> new float[]{x, z};
            case DOWN -> new float[]{x, 16 - z};
            case NORTH -> new float[]{16 - x, 16 - y};
            case SOUTH -> new float[]{x, 16 - y};
            case WEST -> new float[]{z, 16 - y};
            case EAST -> new float[]{16 - z, 16 - y};
        };
    }

    private static int packNormal(float x, float y, float z) {
        return ((int) (x * 127) & 0xFF) | (((int) (y * 127) & 0xFF) << 8) | (((int) (z * 127) & 0xFF) << 16);
    }

    @Override
    public boolean useAmbientOcclusion() {
        return geometry.ambientOcclusion();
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

    // ------------------------------------------------------------ item

    /**
     * The item model for a material block: renders the geometry of
     * {@code itemState} in the material the stack carries. Vanilla's
     * {@code block/block} display transforms; one baked model per material,
     * built on first use.
     */
    public static final class Item implements UnbakedModel {
        private static final Identifier BLOCK_PARENT = new Identifier("minecraft", "block/block");
        private final Geometry geometry;
        private final BlockState itemState;
        private final Function<net.minecraft.item.ItemStack, String> materialOf;
        private final Function<String, BlockState> parse;

        public Item(Geometry geometry, BlockState itemState, Function<net.minecraft.item.ItemStack, String> materialOf,
                    Function<String, BlockState> parse) {
            this.geometry = geometry;
            this.itemState = itemState;
            this.materialOf = materialOf;
            this.parse = parse;
        }

        @Override
        public Collection<Identifier> getModelDependencies() {
            return List.of(BLOCK_PARENT);
        }

        @Override
        public void setParents(Function<Identifier, UnbakedModel> modelLoader) {
            modelLoader.apply(BLOCK_PARENT).setParents(modelLoader);
        }

        @Nullable
        @Override
        public BakedModel bake(Baker baker, Function<SpriteIdentifier, Sprite> textureGetter, ModelBakeSettings rotation, Identifier modelId) {
            ModelTransformation transformation = ModelTransformation.NONE;
            if (baker.getOrLoadModel(BLOCK_PARENT) instanceof JsonUnbakedModel parent) {
                transformation = parent.getTransformations();
            }
            Sprite particle = textureGetter.apply(new SpriteIdentifier(PlayerScreenHandler.BLOCK_ATLAS_TEXTURE,
                    new Identifier("minecraft", "block/smooth_stone")));
            return new ItemBaked(transformation, particle, new Overrides(baker, this, transformation, particle));
        }

        /** Per-material baked item models. */
        private static final class Overrides extends ModelOverrideList {
            private final Item owner;
            private final ModelTransformation transformation;
            private final Sprite particle;
            private final Map<String, BakedModel> byMaterial = new ConcurrentHashMap<>();
            private volatile int version = -1;

            Overrides(Baker baker, Item owner, ModelTransformation transformation, Sprite particle) {
                super(baker, null, List.of());
                this.owner = owner;
                this.transformation = transformation;
                this.particle = particle;
            }

            @Nullable
            @Override
            public BakedModel apply(BakedModel model, net.minecraft.item.ItemStack stack,
                                    @Nullable net.minecraft.client.world.ClientWorld world,
                                    @Nullable net.minecraft.entity.LivingEntity entity, int seed) {
                if (MaterialSprites.version() != version) {
                    byMaterial.clear();
                    version = MaterialSprites.version();
                }
                String material = owner.materialOf.apply(stack);
                return byMaterial.computeIfAbsent(material, key -> {
                    BlockState materialState = owner.parse.apply(key);
                    MaterialSprites.Set set = materialState == null ? null : MaterialSprites.of(materialState);
                    List<BakedQuad>[] bySide = sideLists();
                    for (Face face : owner.geometry.faces(owner.itemState)) {
                        Sprite sprite = set == null ? particle : set.sprite(face.face());
                        int tint = set == null ? -1 : set.tint(face.face());
                        int uvTransform = set == null ? 0 : set.uvTransform(face.face());
                        bySide[face.cull() == null ? 6 : face.cull().ordinal()].add(ShapeModel.bake(face, sprite, tint, uvTransform));
                    }
                    Sprite itemParticle = set == null ? particle : set.sprite(Direction.NORTH);
                    return new StaticBaked(bySide, transformation, itemParticle);
                });
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<BakedQuad>[] sideLists() {
        List<BakedQuad>[] bySide = new List[7];
        for (int i = 0; i < 7; i++) {
            bySide[i] = new ArrayList<>();
        }
        return bySide;
    }

    /** The item model shell: no quads of its own, everything comes from the overrides. */
    private record ItemBaked(ModelTransformation transformation, Sprite particle, ModelOverrideList overrides)
            implements BakedModel {
        @Override
        public List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, Random random) {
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
            return transformation;
        }

        @Override
        public ModelOverrideList getOverrides() {
            return overrides;
        }
    }

    /** A finished quad list (item form of one material). */
    private record StaticBaked(List<BakedQuad>[] bySide, ModelTransformation transformation, Sprite particle)
            implements BakedModel {
        @Override
        public List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, Random random) {
            return bySide[side == null ? 6 : side.ordinal()];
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
            return transformation;
        }

        @Override
        public ModelOverrideList getOverrides() {
            return ModelOverrideList.EMPTY;
        }
    }
}
