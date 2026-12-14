package dev.comfyfluffy.caustica.rt.terrain.lod;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Render-thread extraction of one chunk's far-terrain columns.
 *
 * <p>Heightmaps provide the upper and lower scan bounds. A column keeps the highest solid block (including
 * leaves and solid non-model shapes) and the highest water surface. The visible top chooses the material:
 * water tint/roughness when water is above the floor, otherwise the solid block's top-face texture average
 * multiplied by its biome tint. When water covers a solid floor, the floor's color and roughness are also
 * stored compactly so the mesher can emit a seabed layer below the water surface. The resulting albedo is
 * stored as linear BT.709, matching {@code LodPrim.albedo}.
 */
public final class LodSummaryExtractor {
    private static final float SOLID_TOP_OFFSET = 1.0f;
    private static final int MAX_COLUMN_SCAN = 96;
    private static final int FALLBACK_ALBEDO = 0x7F7F7F;

    private static BlockStateModelSet cachedModelSet;
    private static final Map<BlockState, TopFace> TOP_FACES = new IdentityHashMap<>();
    private static final Map<TextureAtlasSprite, float[]> SPRITE_AVERAGES = new IdentityHashMap<>();

    private LodSummaryExtractor() {
    }

    /**
     * Extract a chunk summary, or return null when the chunk is not a loaded client chunk. This method
     * must be called on the render thread; it reads live level state, block models, and biome tint caches.
     */
    public static LodChunkSummary extract(ClientLevel level, int chunkX, int chunkZ, BlockColors blockColors) {
        if (level == null || !level.hasChunk(chunkX, chunkZ)) {
            return null;
        }
        LevelChunk chunk = level.getChunk(chunkX, chunkZ);
        if (chunk == null || chunk instanceof EmptyLevelChunk) {
            return null;
        }

        LodChunkSummary.Builder builder = new LodChunkSummary.Builder(chunkX, chunkZ);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int minY = level.getMinY();
        int maxY = level.getMaxY();
        for (int localZ = 0; localZ < 16; localZ++) {
            for (int localX = 0; localX < 16; localX++) {
                int worldX = (chunkX << 4) + localX;
                int worldZ = (chunkZ << 4) + localZ;
                int surfaceTop = Math.min(maxY,
                        Math.max(level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, worldX, worldZ),
                                level.getHeight(Heightmap.Types.WORLD_SURFACE, worldX, worldZ)));
                int oceanFloor = Math.min(maxY,
                        level.getHeight(Heightmap.Types.OCEAN_FLOOR, worldX, worldZ));
                int scanFloor = Math.max(minY,
                        Math.min(surfaceTop - MAX_COLUMN_SCAN, oceanFloor - 4));

                BlockState solidState = null;
                int solidBlockY = Integer.MIN_VALUE;
                int waterBlockY = Integer.MIN_VALUE;
                float waterSurfaceY = Float.NaN;
                for (int y = surfaceTop; y >= scanFloor; y--) {
                    pos.set(worldX, y, worldZ);
                    BlockState state = chunk.getBlockState(pos);
                    FluidState fluid = state.getFluidState();
                    if (waterBlockY == Integer.MIN_VALUE && fluid.is(FluidTags.WATER)) {
                        waterBlockY = y;
                        waterSurfaceY = y + fluid.getHeight(level, pos);
                    }
                    if (isTerrainSolid(state)) {
                        solidState = state;
                        solidBlockY = y;
                        break;
                    }
                }

                int column = LodChunkSummary.columnIndex(localX, localZ);
                int surfaceQ = solidState == null
                        ? LodChunkSummary.NO_SURFACE
                        : LodChunkSummary.quantizeHeight(solidBlockY + SOLID_TOP_OFFSET);
                int waterQ = waterBlockY == Integer.MIN_VALUE
                        ? LodChunkSummary.NO_WATER
                        : LodChunkSummary.quantizeHeight(waterSurfaceY);
                builder.setSurfaceYQ(column, surfaceQ);
                builder.setWaterYQ(column, waterQ);

                boolean waterTop = waterQ != LodChunkSummary.NO_WATER
                        && (surfaceQ == LodChunkSummary.NO_SURFACE || waterQ > surfaceQ);
                if (waterTop) {
                    pos.set(worldX, waterBlockY, worldZ);
                    int waterRgb = BiomeColors.getAverageWaterColor(level, pos);
                    builder.setMaterial(column,
                            LodChunkSummary.linearRgbFromSrgb(waterRgb),
                            RtMaterials.WATER_ROUGH, 0.0f, LodChunkSummary.FLAG_WATER);
                    if (solidState != null) {
                        pos.set(worldX, solidBlockY, worldZ);
                        builder.setSeabedMaterial(column,
                                solidAlbedo(level, pos, solidState, blockColors),
                                RtMaterials.roughness(solidState));
                    }
                } else if (solidState != null) {
                    pos.set(worldX, solidBlockY, worldZ);
                    builder.setMaterial(column,
                            solidAlbedo(level, pos, solidState, blockColors),
                            RtMaterials.roughness(solidState), RtMaterials.metalness(solidState), 0);
                }
            }
        }
        return builder.build();
    }

    private static boolean isTerrainSolid(BlockState state) {
        return !state.isAir() && state.isSolid();
    }

    private static int solidAlbedo(ClientLevel level, BlockPos pos, BlockState state, BlockColors blockColors) {
        TopFace topFace = topFace(state);
        float[] average = topFace != null ? spriteAverage(topFace.sprite) : null;
        if (average != null) {
            float tintR = 1.0f;
            float tintG = 1.0f;
            float tintB = 1.0f;
            if (topFace.tintIndex >= 0 && blockColors != null) {
                BlockTintSource source = blockColors.getTintSource(state, topFace.tintIndex);
                if (source != null) {
                    int tint = source.colorInWorld(state, level, pos);
                    if ((tint >>> 24) != 0) {
                        tintR = linearChannel((tint >> 16) & 0xFF);
                        tintG = linearChannel((tint >> 8) & 0xFF);
                        tintB = linearChannel(tint & 0xFF);
                    }
                }
            }
            return LodChunkSummary.packLinear(average[0] * tintR, average[1] * tintG, average[2] * tintB);
        }
        int rgb = 0;
        if (blockColors != null) {
            List<BlockTintSource> sources = blockColors.getTintSources(state);
            if (!sources.isEmpty()) {
                int tint = sources.getFirst().colorInWorld(state, level, pos);
                if ((tint >>> 24) != 0) {
                    rgb = tint & 0xFFFFFF;
                }
            }
        }
        if (rgb == 0) {
            MapColor color = state.getMapColor(level, pos);
            rgb = color != null ? color.col & 0xFFFFFF : 0;
        }
        if (rgb == 0) {
            rgb = FALLBACK_ALBEDO;
        }
        return LodChunkSummary.linearRgbFromSrgb(rgb);
    }

    private static TopFace topFace(BlockState state) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft == null || minecraft.getModelManager() == null) {
            return null;
        }
        BlockStateModelSet modelSet = minecraft.getModelManager().getBlockStateModelSet();
        if (modelSet == null) {
            return null;
        }
        if (modelSet != cachedModelSet) {
            cachedModelSet = modelSet;
            TOP_FACES.clear();
            SPRITE_AVERAGES.clear();
        }
        if (TOP_FACES.containsKey(state)) {
            return TOP_FACES.get(state);
        }
        TopFace face = resolveTopFace(modelSet, state);
        TOP_FACES.put(state, face);
        return face;
    }

    private static TopFace resolveTopFace(BlockStateModelSet modelSet, BlockState state) {
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return null;
        }
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(0L), parts);
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(Direction.UP);
            if (!quads.isEmpty()) {
                BakedQuad quad = quads.getFirst();
                TextureAtlasSprite sprite = quad.materialInfo().sprite();
                if (sprite != null) {
                    return new TopFace(sprite, quad.materialInfo().tintIndex());
                }
            }
        }
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(null);
            if (!quads.isEmpty()) {
                BakedQuad quad = quads.getFirst();
                TextureAtlasSprite sprite = quad.materialInfo().sprite();
                if (sprite != null) {
                    return new TopFace(sprite, quad.materialInfo().tintIndex());
                }
            }
        }
        Material.Baked particle = model.particleMaterial();
        if (particle != null && particle.sprite() != null) {
            return new TopFace(particle.sprite(), -1);
        }
        return null;
    }

    private static float[] spriteAverage(TextureAtlasSprite sprite) {
        if (SPRITE_AVERAGES.containsKey(sprite)) {
            return SPRITE_AVERAGES.get(sprite);
        }
        float[] average = computeSpriteAverage(sprite);
        SPRITE_AVERAGES.put(sprite, average);
        return average;
    }

    private static float[] computeSpriteAverage(TextureAtlasSprite sprite) {
        var contents = sprite.contents();
        int width = contents.width();
        int height = contents.height();
        NativeImage image = ((SpriteContentsAccessor) contents).caustica$originalImage();
        if (image == null || width <= 0 || height <= 0) {
            return null;
        }
        double sumR = 0.0;
        double sumG = 0.0;
        double sumB = 0.0;
        double sumA = 0.0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = image.getPixel(x, y);
                int alpha = ARGB.alpha(pixel);
                if (alpha <= 0) {
                    continue;
                }
                sumR += ARGB.red(pixel) * alpha;
                sumG += ARGB.green(pixel) * alpha;
                sumB += ARGB.blue(pixel) * alpha;
                sumA += alpha;
            }
        }
        if (sumA <= 0.0) {
            return null;
        }
        double scale = 1.0 / (sumA * 255.0);
        return new float[]{
                linearChannel((float) (sumR * scale)),
                linearChannel((float) (sumG * scale)),
                linearChannel((float) (sumB * scale))
        };
    }

    private static float linearChannel(float srgb) {
        float v = Math.clamp(srgb, 0.0f, 1.0f);
        return v <= 0.04045f ? v / 12.92f : (float) Math.pow((v + 0.055f) / 1.055f, 2.4f);
    }

    private record TopFace(TextureAtlasSprite sprite, int tintIndex) {
    }
}
