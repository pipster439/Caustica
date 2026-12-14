package dev.comfyfluffy.caustica.rt.terrain.lod;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.rt.material.RtMaterialDesc;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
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
 * leaves and solid non-model shapes) and the highest fluid surface. The visible top chooses the material:
 * lava when lava sits above the floor, water tint/roughness when water is above the floor, otherwise the
 * solid block's top-face texture average multiplied by its biome tint. When water covers a solid floor, the
 * floor's color and roughness are also stored compactly so the mesher can emit a seabed layer below the water
 * surface. Solid blocks whose horizontal faces resolve a different texture than the top also store a compact
 * side-face albedo for cliff walls. Emitting blocks and lava record their emission luminance in cd/m² so the
 * LOD hit shader can add the same albedo-colored radiance as full-detail terrain. The resulting albedo is
 * stored as linear BT.709, matching {@code LodPrim.albedo}.
 */
public final class LodSummaryExtractor {
    private static final float SOLID_TOP_OFFSET = 1.0f;
    private static final int MAX_COLUMN_SCAN = 96;
    private static final int FALLBACK_ALBEDO = 0x7F7F7F;
    private static final int FALLBACK_LAVA_ALBEDO = 0xD94A00;
    private static final float FALLBACK_EMISSION_CD_M2 = 318.0f;
    private static final Identifier LAVA_STILL_SPRITE = Identifier.withDefaultNamespace("block/lava_still");

    private static BlockStateModelSet cachedModelSet;
    private static final Map<BlockState, Face> TOP_FACES = new IdentityHashMap<>();
    private static final Map<BlockState, Face> SIDE_FACES = new IdentityHashMap<>();
    private static final Direction[] HORIZONTAL_DIRECTIONS = {
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST
    };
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
                int lavaBlockY = Integer.MIN_VALUE;
                float lavaSurfaceY = Float.NaN;
                for (int y = surfaceTop; y >= scanFloor; y--) {
                    pos.set(worldX, y, worldZ);
                    BlockState state = chunk.getBlockState(pos);
                    FluidState fluid = state.getFluidState();
                    if (waterBlockY == Integer.MIN_VALUE && fluid.is(FluidTags.WATER)) {
                        waterBlockY = y;
                        waterSurfaceY = y + fluid.getHeight(level, pos);
                    }
                    if (lavaBlockY == Integer.MIN_VALUE && fluid.is(FluidTags.LAVA)) {
                        lavaBlockY = y;
                        lavaSurfaceY = y + fluid.getHeight(level, pos);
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
                int lavaQ = lavaBlockY == Integer.MIN_VALUE
                        ? LodChunkSummary.NO_WATER
                        : LodChunkSummary.quantizeHeight(lavaSurfaceY);
                boolean waterAbove = waterQ != LodChunkSummary.NO_WATER
                        && (surfaceQ == LodChunkSummary.NO_SURFACE || waterQ > surfaceQ);
                boolean lavaAbove = lavaQ != LodChunkSummary.NO_WATER
                        && (surfaceQ == LodChunkSummary.NO_SURFACE || lavaQ > surfaceQ);
                boolean lavaTop = lavaAbove && (!waterAbove || lavaQ >= waterQ);
                boolean waterTop = waterAbove && !lavaTop;
                int fluidQ = lavaTop ? lavaQ : waterTop ? waterQ : LodChunkSummary.NO_WATER;
                builder.setSurfaceYQ(column, surfaceQ);
                builder.setWaterYQ(column, fluidQ);

                if (lavaTop) {
                    pos.set(worldX, lavaBlockY, worldZ);
                    float emission = emissionForLight(15);
                    int flags = LodChunkSummary.FLAG_LAVA
                            | (emission > 0.0f ? LodChunkSummary.FLAG_EMISSIVE : 0);
                    builder.setMaterial(column, lavaAlbedo(level, pos), RtMaterials.LAVA_ROUGH, 0.0f, flags);
                    builder.setEmission(column, emission);
                    if (solidState != null) {
                        pos.set(worldX, solidBlockY, worldZ);
                        builder.setSeabedMaterial(column,
                                solidAlbedo(level, pos, solidState, blockColors),
                                RtMaterials.roughness(solidState));
                    }
                } else if (waterTop) {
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
                    Face topFace = topFace(solidState);
                    Face sideFace = sideFace(solidState);
                    float emission = solidEmission(solidState, topFace);
                    int flags = emission > 0.0f ? LodChunkSummary.FLAG_EMISSIVE : 0;
                    builder.setMaterial(column,
                            solidAlbedo(level, pos, solidState, blockColors, topFace),
                            RtMaterials.roughness(solidState), RtMaterials.metalness(solidState), flags);
                    if (sideFace != null && !sideFace.equals(topFace)) {
                        builder.setSideMaterial(column,
                                solidAlbedo(level, pos, solidState, blockColors, sideFace));
                    }
                    if (emission > 0.0f) {
                        builder.setEmission(column, emission);
                    }
                }
            }
        }
        return builder.build();
    }

    private static boolean isTerrainSolid(BlockState state) {
        return !state.isAir() && state.isSolid();
    }

    private static int solidAlbedo(ClientLevel level, BlockPos pos, BlockState state, BlockColors blockColors) {
        return solidAlbedo(level, pos, state, blockColors, topFace(state));
    }

    private static int solidAlbedo(ClientLevel level, BlockPos pos, BlockState state, BlockColors blockColors,
                                   Face face) {
        float[] average = face != null ? spriteAverage(face.sprite) : null;
        if (average != null) {
            float tintR = 1.0f;
            float tintG = 1.0f;
            float tintB = 1.0f;
            if (face.tintIndex >= 0 && blockColors != null) {
                BlockTintSource source = blockColors.getTintSource(state, face.tintIndex);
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

    private static int lavaAlbedo(ClientLevel level, BlockPos pos) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft != null && minecraft.getTextureManager() != null) {
            var texture = minecraft.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
            if (texture instanceof TextureAtlas atlas) {
                TextureAtlasSprite sprite = atlas.getSprite(LAVA_STILL_SPRITE);
                if (sprite != null && sprite != atlas.missingSprite()) {
                    float[] average = spriteAverage(sprite);
                    if (average != null) {
                        return LodChunkSummary.packLinear(average[0], average[1], average[2]);
                    }
                }
            }
        }
        MapColor mapColor = Blocks.LAVA.defaultBlockState().getMapColor(level, pos);
        int rgb = mapColor != null ? mapColor.col & 0xFFFFFF : 0;
        return LodChunkSummary.linearRgbFromSrgb(rgb == 0 ? FALLBACK_LAVA_ALBEDO : rgb);
    }

    private static float emissionForLight(int lightEmission) {
        if (lightEmission <= 0) {
            return 0.0f;
        }
        return baselineEmission() * (Math.min(15, lightEmission) / 15.0f);
    }

    private static float solidEmission(BlockState state, Face topFace) {
        int lightEmission = state.getLightEmission();
        if (lightEmission <= 0) {
            return 0.0f;
        }
        float baseline = baselineEmission();
        float factor = Math.min(15, lightEmission) / 15.0f;
        if (topFace != null && RtMaterialRegistry.INSTANCE.isReady()) {
            try {
                RtMaterialRegistry.Snapshot snapshot = RtMaterialRegistry.INSTANCE.requireSnapshot();
                int materialId = snapshot.resolve(topFace.sprite, state, false);
                RtMaterialDesc desc = snapshot.material(materialId);
                if (desc.emissionSource() != RtMaterialDesc.EmissionSource.NONE) {
                    float strength = desc.emissionStrength() > 0.0f ? desc.emissionStrength() : baseline;
                    if (desc.emissionSource() == RtMaterialDesc.EmissionSource.STATE_UNIFORM) {
                        return strength * factor;
                    }
                    RtMaterialDesc.EmissionSummary summary = desc.emissionSummary();
                    float[] average = spriteAverage(topFace.sprite);
                    if (summary.emissive() && average != null) {
                        float albedoLuminance = 0.2126f * average[0] + 0.7152f * average[1]
                                + 0.0722f * average[2];
                        float maskFactor = Math.clamp(
                                summary.integratedLuminance() / Math.max(albedoLuminance, 0.05f),
                                0.0f, 1.0f);
                        return strength * factor * maskFactor;
                    }
                    return strength * factor;
                }
            } catch (Throwable ignored) {
            }
        }
        return baseline * factor;
    }

    private static float baselineEmission() {
        try {
            return RtMaterialRegistry.defaultEmissionLuminanceCdM2();
        } catch (Throwable ignored) {
            return FALLBACK_EMISSION_CD_M2;
        }
    }

    private static Face topFace(BlockState state) {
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
            SIDE_FACES.clear();
            SPRITE_AVERAGES.clear();
        }
        if (TOP_FACES.containsKey(state)) {
            return TOP_FACES.get(state);
        }
        Face face = resolveTopFace(modelSet, state);
        TOP_FACES.put(state, face);
        return face;
    }

    private static Face sideFace(BlockState state) {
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
            SIDE_FACES.clear();
            SPRITE_AVERAGES.clear();
        }
        if (SIDE_FACES.containsKey(state)) {
            return SIDE_FACES.get(state);
        }
        Face face = resolveSideFace(modelSet, state);
        SIDE_FACES.put(state, face);
        return face;
    }

    private static Face resolveTopFace(BlockStateModelSet modelSet, BlockState state) {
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
                    return new Face(sprite, quad.materialInfo().tintIndex());
                }
            }
        }
        for (BlockStateModelPart part : parts) {
            List<BakedQuad> quads = part.getQuads(null);
            if (!quads.isEmpty()) {
                BakedQuad quad = quads.getFirst();
                TextureAtlasSprite sprite = quad.materialInfo().sprite();
                if (sprite != null) {
                    return new Face(sprite, quad.materialInfo().tintIndex());
                }
            }
        }
        Material.Baked particle = model.particleMaterial();
        if (particle != null && particle.sprite() != null) {
            return new Face(particle.sprite(), -1);
        }
        return null;
    }

    private static Face resolveSideFace(BlockStateModelSet modelSet, BlockState state) {
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return null;
        }
        List<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(0L), parts);
        for (BlockStateModelPart part : parts) {
            for (Direction direction : HORIZONTAL_DIRECTIONS) {
                List<BakedQuad> quads = part.getQuads(direction);
                if (!quads.isEmpty()) {
                    BakedQuad quad = quads.getFirst();
                    TextureAtlasSprite sprite = quad.materialInfo().sprite();
                    if (sprite != null) {
                        return new Face(sprite, quad.materialInfo().tintIndex());
                    }
                }
            }
        }
        return resolveTopFace(modelSet, state);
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

    private record Face(TextureAtlasSprite sprite, int tintIndex) {
    }
}
