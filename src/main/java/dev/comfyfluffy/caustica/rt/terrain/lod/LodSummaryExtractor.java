package dev.comfyfluffy.caustica.rt.terrain.lod;

import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;

import java.util.List;

/**
 * Render-thread extraction of one chunk's far-terrain columns.
 *
 * <p>Heightmaps provide the upper and lower scan bounds. A column keeps the highest solid block (including
 * leaves and solid non-model shapes) and the highest water surface. The visible top chooses the material:
 * water tint/roughness when water is above the floor, otherwise the solid block's biome tint or map color.
 * When water covers a solid floor, the floor's color and roughness are also stored compactly so the mesher
 * can emit a seabed layer below the water surface. The resulting albedo is stored as linear BT.709, matching
 * {@code LodPrim.albedo}.
 */
public final class LodSummaryExtractor {
    private static final float SOLID_TOP_OFFSET = 1.0f;
    private static final int MAX_COLUMN_SCAN = 96;
    private static final int FALLBACK_ALBEDO = 0x7F7F7F;

    private LodSummaryExtractor() {
    }

    /**
     * Extract a chunk summary, or return null when the chunk is not a loaded client chunk. This method
     * must be called on the render thread; it reads live level state and biome tint caches.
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
}
