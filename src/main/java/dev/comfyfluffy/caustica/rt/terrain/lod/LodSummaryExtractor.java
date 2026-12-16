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
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Render-thread extraction of one chunk's far-terrain columns and voxel hierarchy.
 *
 * <p>Heightmaps provide the upper and lower scan bounds for the column summary. A column keeps the
 * highest solid block (including leaves and solid non-model shapes) and the highest fluid surface.
 * The visible top chooses the material: lava when lava sits above the floor, water tint/roughness
 * when water is above the floor, otherwise the solid block's top-face texture average multiplied by
 * its biome tint. When water covers a solid floor, the floor's color and roughness are also stored
 * compactly so the column mesher can emit a seabed layer below the water surface. Solid blocks whose
 * horizontal faces resolve a different texture than the top also store a compact side-face albedo
 * for cliff walls. Emitting blocks and lava record their emission luminance in cd/m² so the LOD hit
 * shader can add the same albedo-colored radiance as full-detail terrain.
 *
 * <p>The voxel pass iterates non-empty chunk sections and records every solid, water, and lava block
 * into a {@link LodVoxelHierarchy.Builder}, which downsamples 2x2x2 children into averaged materials
 * at levels 1..4. This preserves 3D canopies, overhangs, and cliff silhouettes rather than keeping
 * only the highest surface per column. All albedos are stored as linear BT.709, matching
 * {@code LodPrim.albedo}.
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
        LevelChunkSection[] sections = chunk.getSections();
        LodVoxelHierarchy.Builder octree = new LodVoxelHierarchy.Builder(
                Math.clamp(sections.length, 1, LodVoxelHierarchy.MAX_SECTIONS));
        extractOctree(level, chunk, chunkX, chunkZ, blockColors, octree);
        builder.setOctree(octree.build());
        return builder.build();
    }

    private static void extractOctree(ClientLevel level, LevelChunk chunk, int chunkX, int chunkZ,
                                      BlockColors blockColors, LodVoxelHierarchy.Builder builder) {
        LevelChunkSection[] sections = chunk.getSections();
        int minY = level.getMinY();
        int maxYExclusive = level.getMaxY() + 1;
        IdentityHashMap<BlockState, BaseMaterial> baseCache = new IdentityHashMap<>();
        IdentityHashMap<BlockState, Integer> untintedIds = new IdentityHashMap<>();
        IdentityHashMap<BlockState, int[]> tintedIds = new IdentityHashMap<>();
        int[] waterIds = new int[LodChunkSummary.COLUMNS];
        int waterRoughnessQ = LodChunkSummary.quantizeUnit(RtMaterials.WATER_ROUGH);
        int lavaId = 0;
        int lavaRoughnessQ = LodChunkSummary.quantizeUnit(RtMaterials.LAVA_ROUGH);
        int lavaEmissionQ = LodChunkSummary.quantizeEmission(emissionForLight(15));
        int lavaFlags = LodChunkSummary.FLAG_LAVA
                | (lavaEmissionQ > 0 ? LodChunkSummary.FLAG_EMISSIVE : 0);
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
            LevelChunkSection section = sections[sectionIndex];
            if (section == null || section.hasOnlyAir()) {
                continue;
            }
            int sectionBaseY = sectionIndex * 16;
            int worldSectionBaseY = minY + sectionBaseY;
            PalettedContainer<BlockState> states = section.getStates();
            for (int localY = 0; localY < 16; localY++) {
                int worldY = worldSectionBaseY + localY;
                if (worldY < minY || worldY >= maxYExclusive) {
                    continue;
                }
                int blockY = sectionBaseY + localY;
                for (int localZ = 0; localZ < 16; localZ++) {
                    int worldZ = (chunkZ << 4) + localZ;
                    for (int localX = 0; localX < 16; localX++) {
                        BlockState state = states.get(localX, localY, localZ);
                        if (state.isAir()) {
                            continue;
                        }
                        if (state.isSolid()) {
                            BaseMaterial base = baseCache.get(state);
                            if (base == null) {
                                base = resolveBaseMaterial(state);
                                baseCache.put(state, base);
                            }
                            if (!base.tinted) {
                                Integer id = untintedIds.get(state);
                                if (id == null) {
                                    id = builder.intern(base.meta, base.shade);
                                    untintedIds.put(state, id);
                                }
                                builder.setBlockId(localX, blockY, localZ, id);
                            } else {
                                int column = LodChunkSummary.columnIndex(localX, localZ);
                                int[] columnIds = tintedIds.get(state);
                                if (columnIds == null) {
                                    columnIds = new int[LodChunkSummary.COLUMNS];
                                    tintedIds.put(state, columnIds);
                                }
                                int id = columnIds[column];
                                if (id == 0) {
                                    int worldX = (chunkX << 4) + localX;
                                    pos.set(worldX, worldY, worldZ);
                                    long meta = solidMeta(level, pos, state, blockColors, base);
                                    id = builder.intern(meta, base.shade);
                                    columnIds[column] = id;
                                }
                                builder.setBlockId(localX, blockY, localZ, id);
                            }
                        } else {
                            FluidState fluid = state.getFluidState();
                            if (fluid.is(FluidTags.WATER)) {
                                int column = LodChunkSummary.columnIndex(localX, localZ);
                                int id = waterIds[column];
                                if (id == 0) {
                                    int worldX = (chunkX << 4) + localX;
                                    pos.set(worldX, worldY, worldZ);
                                    int waterRgb = BiomeColors.getAverageWaterColor(level, pos);
                                    int albedo = LodChunkSummary.linearRgbFromSrgb(waterRgb);
                                    long meta = LodVoxelMaterial.packMeta(albedo, albedo,
                                            LodChunkSummary.FLAG_WATER, waterRoughnessQ);
                                    id = builder.intern(meta, 0);
                                    waterIds[column] = id;
                                }
                                builder.setBlockId(localX, blockY, localZ, id);
                            } else if (fluid.is(FluidTags.LAVA)) {
                                if (lavaId == 0) {
                                    int worldX = (chunkX << 4) + localX;
                                    pos.set(worldX, worldY, worldZ);
                                    int albedo = lavaAlbedo(level, pos);
                                    long meta = LodVoxelMaterial.packMeta(albedo, albedo,
                                            lavaFlags, lavaRoughnessQ);
                                    int shade = LodVoxelMaterial.packShade(0, lavaEmissionQ);
                                    lavaId = builder.intern(meta, shade);
                                }
                                builder.setBlockId(localX, blockY, localZ, lavaId);
                            }
                        }
                    }
                }
            }
        }
    }

    private static BaseMaterial resolveBaseMaterial(BlockState state) {
        Face topFace = topFace(state);
        Face sideFace = sideFace(state);
        float[] topAverage = topFace != null ? spriteAverage(topFace.sprite) : null;
        float[] sideAverage = sideFace != null ? spriteAverage(sideFace.sprite) : null;
        boolean hasSideMaterial = sideFace != null && !sideFace.equals(topFace);
        int roughnessQ = LodChunkSummary.quantizeUnit(RtMaterials.roughness(state));
        int metalnessQ = LodChunkSummary.quantizeUnit(RtMaterials.metalness(state));
        int emissionQ = LodChunkSummary.quantizeEmission(solidEmission(state, topFace));
        int flags = emissionQ > 0 ? LodChunkSummary.FLAG_EMISSIVE : 0;
        boolean tinted = topAverage == null
                || (topFace != null && topFace.tintIndex >= 0)
                || (hasSideMaterial && (sideAverage == null || sideFace.tintIndex >= 0));
        long meta = 0L;
        int shade = LodVoxelMaterial.packShade(metalnessQ, emissionQ);
        if (!tinted) {
            int topAlbedo = LodChunkSummary.packLinear(topAverage[0], topAverage[1], topAverage[2]);
            int sideAlbedo = hasSideMaterial
                    ? LodChunkSummary.packLinear(sideAverage[0], sideAverage[1], sideAverage[2])
                    : topAlbedo;
            meta = LodVoxelMaterial.packMeta(topAlbedo, sideAlbedo, flags, roughnessQ);
        }
        return new BaseMaterial(topFace, sideFace, topAverage, sideAverage, roughnessQ, flags,
                hasSideMaterial, tinted, meta, shade);
    }

    private static long solidMeta(ClientLevel level, BlockPos pos, BlockState state,
                                  BlockColors blockColors, BaseMaterial base) {
        int topAlbedo = faceAlbedo(level, pos, state, blockColors, base.topFace, base.topAverage);
        int sideAlbedo = base.hasSideMaterial
                ? faceAlbedo(level, pos, state, blockColors, base.sideFace, base.sideAverage)
                : topAlbedo;
        return LodVoxelMaterial.packMeta(topAlbedo, sideAlbedo, base.flags, base.roughnessQ);
    }

    private static final class BaseMaterial {
        final Face topFace;
        final Face sideFace;
        final float[] topAverage;
        final float[] sideAverage;
        final int roughnessQ;
        final int flags;
        final boolean hasSideMaterial;
        final boolean tinted;
        final long meta;
        final int shade;

        BaseMaterial(Face topFace, Face sideFace, float[] topAverage, float[] sideAverage,
                     int roughnessQ, int flags, boolean hasSideMaterial, boolean tinted,
                     long meta, int shade) {
            this.topFace = topFace;
            this.sideFace = sideFace;
            this.topAverage = topAverage;
            this.sideAverage = sideAverage;
            this.roughnessQ = roughnessQ;
            this.flags = flags;
            this.hasSideMaterial = hasSideMaterial;
            this.tinted = tinted;
            this.meta = meta;
            this.shade = shade;
        }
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
        return faceAlbedo(level, pos, state, blockColors, face, average);
    }

    private static int faceAlbedo(ClientLevel level, BlockPos pos, BlockState state, BlockColors blockColors,
                                  Face face, float[] average) {
        if (average != null) {
            float r = average[0];
            float g = average[1];
            float b = average[2];
            if (face != null && face.tintIndex >= 0 && blockColors != null) {
                BlockTintSource source = blockColors.getTintSource(state, face.tintIndex);
                if (source != null) {
                    int tint = source.colorInWorld(state, level, pos);
                    if ((tint >>> 24) != 0 || (tint & 0xFFFFFF) != 0) {
                        r *= linearChannel(((tint >> 16) & 0xFF) * (1.0f / 255.0f));
                        g *= linearChannel(((tint >> 8) & 0xFF) * (1.0f / 255.0f));
                        b *= linearChannel((tint & 0xFF) * (1.0f / 255.0f));
                    }
                }
            }
            return LodChunkSummary.packLinear(r, g, b);
        }
        int rgb = 0;
        if (blockColors != null) {
            List<BlockTintSource> sources = blockColors.getTintSources(state);
            if (!sources.isEmpty()) {
                int tint = sources.getFirst().colorInWorld(state, level, pos);
                if ((tint >>> 24) != 0 || (tint & 0xFFFFFF) != 0) {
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
                sumR += linearChannel(ARGB.red(pixel) * (1.0f / 255.0f)) * alpha;
                sumG += linearChannel(ARGB.green(pixel) * (1.0f / 255.0f)) * alpha;
                sumB += linearChannel(ARGB.blue(pixel) * (1.0f / 255.0f)) * alpha;
                sumA += alpha;
            }
        }
        if (sumA <= 0.0) {
            return null;
        }
        double invA = 1.0 / sumA;
        return new float[]{
                (float) (sumR * invA),
                (float) (sumG * invA),
                (float) (sumB * invA)
        };
    }

    private static float linearChannel(float srgb) {
        float v = Math.clamp(srgb, 0.0f, 1.0f);
        return v <= 0.04045f ? v / 12.92f : (float) Math.pow((v + 0.055f) / 1.055f, 2.4f);
    }

    private record Face(TextureAtlasSprite sprite, int tintIndex) {
    }
}
