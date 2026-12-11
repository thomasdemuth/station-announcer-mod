package com.stationannouncer.client.shape;

import com.stationannouncer.block.combo.ComboData;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.renderer.v1.Renderer;
import net.fabricmc.fabric.api.renderer.v1.RendererAccess;
import net.fabricmc.fabric.api.renderer.v1.material.BlendMode;
import net.fabricmc.fabric.api.renderer.v1.material.RenderMaterial;
import net.fabricmc.fabric.api.renderer.v1.render.RenderContext;
import net.fabricmc.fabric.api.rendering.data.v1.RenderAttachedBlockView;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.render.RenderLayer;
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

import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The combined block's model: each part's own baked model, moved by the part's offset, while the
 * chunk is meshed (Fabric renderer API — Sodium needs Indium). Every part draws in its own render
 * layer and with its own tint; no face is culled against a neighbour (parts rarely fill the cell).
 */
@Environment(EnvType.CLIENT)
public final class ComboModel implements UnbakedModel, BakedModel {
    private static final SpriteIdentifier PARTICLE = new SpriteIdentifier(PlayerScreenHandler.BLOCK_ATLAS_TEXTURE,
            new Identifier("minecraft", "block/smooth_stone"));
    private final ConcurrentHashMap<RenderLayer, RenderMaterial> materials = new ConcurrentHashMap<>();
    private Sprite particle;

    private RenderMaterial material(BlockState state) {
        RenderLayer layer = RenderLayers.getBlockLayer(state);
        RenderMaterial material = materials.get(layer);
        if (material == null) {
            Renderer renderer = RendererAccess.INSTANCE.getRenderer();
            if (renderer == null) {
                return null;
            }
            material = renderer.materialFinder().blendMode(BlendMode.fromRenderLayer(layer)).find();
            materials.put(layer, material);
        }
        return material;
    }

    private static int multiply(int a, int b) {
        int alpha = ((a >>> 24) * (b >>> 24) + 127) / 255;
        int red = (((a >> 16) & 0xFF) * ((b >> 16) & 0xFF) + 127) / 255;
        int green = (((a >> 8) & 0xFF) * ((b >> 8) & 0xFF) + 127) / 255;
        int blue = ((a & 0xFF) * (b & 0xFF) + 127) / 255;
        return alpha << 24 | red << 16 | green << 8 | blue;
    }

    @Override
    public boolean isVanillaAdapter() {
        return false;
    }

    @Override
    public void emitBlockQuads(BlockRenderView world, BlockState state, BlockPos pos, Supplier<Random> randomSupplier,
                               RenderContext context) {
        Object attachment = world instanceof RenderAttachedBlockView view ? view.getBlockEntityRenderAttachment(pos) : null;
        if (!(attachment instanceof ComboData data)) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        BlockColors colors = client.getBlockColors();
        for (ComboData.Part part : data.parts()) {
            BlockState inner = part.state();
            BakedModel model = client.getBlockRenderManager().getModel(inner);
            RenderMaterial material = material(inner);
            float dx = part.dx() / 16f;
            float dy = part.dy() / 16f;
            float dz = part.dz() / 16f;
            context.pushTransform(quad -> {
                for (int i = 0; i < 4; i++) {
                    quad.pos(i, quad.x(i) + dx, quad.y(i) + dy, quad.z(i) + dz);
                }
                quad.cullFace(null);
                if (material != null) {
                    quad.material(material);
                }
                // The renderer would tint with the combined block's own (colourless) state.
                int tint = quad.colorIndex();
                if (tint >= 0) {
                    int color = 0xFF000000 | colors.getColor(inner, world, pos, tint);
                    for (int i = 0; i < 4; i++) {
                        quad.color(i, multiply(quad.color(i), color));
                    }
                    quad.colorIndex(-1);
                }
                return true;
            });
            try {
                model.emitBlockQuads(world, inner, pos, randomSupplier, context);
            } finally {
                context.popTransform();
            }
        }
    }

    @Override
    public void emitItemQuads(ItemStack stack, Supplier<Random> randomSupplier, RenderContext context) {
    }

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
        materials.clear();
        return this;
    }
}
