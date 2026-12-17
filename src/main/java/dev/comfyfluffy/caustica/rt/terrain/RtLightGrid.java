package dev.comfyfluffy.caustica.rt.terrain;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * CPU builder for the section-sized light candidate-proposal grid. Every nearby light remains
 * eligible, but a cell stores one weighted contiguous range per lit section instead of duplicating
 * every light index. The span count is naturally bounded by the spatial neighborhood, not by an
 * arbitrary light cap.
 */
final class RtLightGrid {
    static final int NEIGHBOR_RADIUS = 3;
    private static final int MAX_DENSE_GRID_CELLS = 4_000_000;
    // Matches the 10-bit per-axis section coordinate packing in RtLightHierarchy / light_sampling.slang.
    private static final int MAX_PACKED_GRID_DIM = 1024;

    static double sectionWeight(double power, int dx, int dy, int dz) {
        int distanceSq = dx * dx + dy * dy + dz * dz;
        int chebyshev = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        double shellTaper = chebyshev >= NEIGHBOR_RADIUS ? 0.30
                : (chebyshev == NEIGHBOR_RADIUS - 1 ? 0.70 : 1.0);
        return power * shellTaper / Math.max(1, distanceSq);
    }

    private RtLightGrid() {
    }

    static Data build(List<SectionLights> sections, int rebaseX, int rebaseY, int rebaseZ,
                      BooleanSupplier cancelled) {
        if (sections.isEmpty()) return null;

        // Only powered sections enter this builder. Their +/-NEIGHBOR_RADIUS extents define the
        // cells that can use a local proposal; unlit terrain residency is irrelevant and no longer
        // needs to be copied or hashed on every light update.
        long minX = Long.MAX_VALUE, minY = Long.MAX_VALUE, minZ = Long.MAX_VALUE;
        long maxX = Long.MIN_VALUE, maxY = Long.MIN_VALUE, maxZ = Long.MIN_VALUE;
        int poweredCount = 0;
        for (int i = 0; i < sections.size(); i++) {
            if ((i & 255) == 0) checkCancelled(cancelled);
            SectionLights section = sections.get(i);
            if (!(section.power > 0.0)) continue;
            poweredCount++;
            if (section.lightCount > 0xffff) {
                throw new IllegalStateException("Section light count exceeds Span16 capacity: "
                        + section.lightCount);
            }
            minX = Math.min(minX, (long) section.x - NEIGHBOR_RADIUS);
            minY = Math.min(minY, (long) section.y - NEIGHBOR_RADIUS);
            minZ = Math.min(minZ, (long) section.z - NEIGHBOR_RADIUS);
            maxX = Math.max(maxX, (long) section.x + NEIGHBOR_RADIUS);
            maxY = Math.max(maxY, (long) section.y + NEIGHBOR_RADIUS);
            maxZ = Math.max(maxZ, (long) section.z + NEIGHBOR_RADIUS);
        }
        if (poweredCount == 0) return null;
        long dimXLong = maxX - minX + 1L;
        long dimYLong = maxY - minY + 1L;
        long dimZLong = maxZ - minZ + 1L;
        if (dimXLong <= 0L || dimYLong <= 0L || dimZLong <= 0L
                || dimXLong > MAX_PACKED_GRID_DIM || dimYLong > MAX_PACKED_GRID_DIM
                || dimZLong > MAX_PACKED_GRID_DIM) {
            return null;
        }
        long volumeLong = dimXLong * dimYLong * dimZLong;
        if (volumeLong > MAX_DENSE_GRID_CELLS) {
            // Widely separated emitter clusters can make their dense bounding box mostly empty.
            // Fall back to the global proposal rather than allocating an unexpectedly huge sparse map.
            return null;
        }
        int minXi = (int) minX, minYi = (int) minY, minZi = (int) minZ;
        int dimX = (int) dimXLong, dimY = (int) dimYLong, dimZ = (int) dimZLong;
        int volume = (int) volumeLong;
        int[] cellOffsets = new int[volume];
        int[] cellCounts = new int[volume];
        float[] cellInvWeightSums = new float[volume];
        long spanCountLong = 0L;
        for (int sourceIndex = 0; sourceIndex < sections.size(); sourceIndex++) {
            if ((sourceIndex & 63) == 0) checkCancelled(cancelled);
            SectionLights source = sections.get(sourceIndex);
            if (!(source.power > 0.0)) continue;
            for (int dz = -NEIGHBOR_RADIUS; dz <= NEIGHBOR_RADIUS; dz++) {
                for (int dy = -NEIGHBOR_RADIUS; dy <= NEIGHBOR_RADIUS; dy++) {
                    for (int dx = -NEIGHBOR_RADIUS; dx <= NEIGHBOR_RADIUS; dx++) {
                        int linear = ((source.z + dz - minZi) * dimY
                                + (source.y + dy - minYi)) * dimX + (source.x + dx - minXi);
                        cellCounts[linear]++;
                        spanCountLong++;
                    }
                }
            }
        }
        if (spanCountLong > Integer.MAX_VALUE) {
            return null;
        }

        int populatedCells = 0;
        int maxCellSpans = 0;
        int prefix = 0;
        for (int cell = 0; cell < volume; cell++) {
            cellOffsets[cell] = prefix;
            int count = cellCounts[cell];
            prefix += count;
            if (count != 0) {
                populatedCells++;
                maxCellSpans = Math.max(maxCellSpans, count);
            }
        }
        int[] spanFirstLights = new int[prefix];
        int[] spanLightCounts = new int[prefix];
        int[] spanAliasFirstLights = new int[prefix];
        int[] spanAliasLightCounts = new int[prefix];
        float[] spanAccept = new float[prefix];
        double[] spanWeights = new double[prefix];
        int[] writeOffsets = cellOffsets.clone();

        // Sections arrive sorted by first light. Appending sources in that order means every cell's
        // span range is already sorted, avoiding 343-element per-cell lists and sorts.
        for (int sourceIndex = 0; sourceIndex < sections.size(); sourceIndex++) {
            if ((sourceIndex & 63) == 0) checkCancelled(cancelled);
            SectionLights source = sections.get(sourceIndex);
            if (!(source.power > 0.0)) continue;
            for (int dz = -NEIGHBOR_RADIUS; dz <= NEIGHBOR_RADIUS; dz++) {
                for (int dy = -NEIGHBOR_RADIUS; dy <= NEIGHBOR_RADIUS; dy++) {
                    for (int dx = -NEIGHBOR_RADIUS; dx <= NEIGHBOR_RADIUS; dx++) {
                        int linear = ((source.z + dz - minZi) * dimY
                                + (source.y + dy - minYi)) * dimX + (source.x + dx - minXi);
                        int span = writeOffsets[linear]++;
                        spanFirstLights[span] = source.firstLight;
                        spanLightCounts[span] = source.lightCount;
                        // Keep the weight in section units with a smooth outer-shell taper so the
                        // shader can reconstruct the exact mixture PDF in O(1).
                        spanWeights[span] = sectionWeight(source.power, dx, dy, dz);
                    }
                }
            }
        }

        // Vose alias-table construction (weights, small/large scratch, accept/alias write-back) is
        // identical to the section-local aliases RtLightHierarchy builds; share that implementation
        // instead of a second copy of the same 40-odd lines.
        int[] spanAliasIndex = new int[prefix];
        RtLightHierarchy.AliasScratch scratch = new RtLightHierarchy.AliasScratch(maxCellSpans);
        for (int cell = 0; cell < volume; cell++) {
            if ((cell & 4095) == 0) checkCancelled(cancelled);
            int first = cellOffsets[cell];
            int count = cellCounts[cell];
            if (count == 0) continue;
            double totalWeight = RtLightHierarchy.buildAliasInto(spanWeights, first, count,
                    spanAliasIndex, spanAccept, first, scratch, cancelled);
            float invWeight = totalWeight > 0.0 ? (float) (1.0 / totalWeight) : 0.0f;
            if (!Float.isFinite(invWeight) || invWeight <= 0.0f) {
                cellCounts[cell] = 0;
                cellInvWeightSums[cell] = 0.0f;
                populatedCells--;
                continue;
            }
            cellInvWeightSums[cell] = invWeight;
            for (int i = 0; i < count; i++) {
                int aliasSpan = first + spanAliasIndex[first + i];
                spanAliasFirstLights[first + i] = spanFirstLights[aliasSpan];
                spanAliasLightCounts[first + i] = spanLightCounts[aliasSpan];
            }
        }

        return new Data(minXi * 16 - rebaseX, minYi * 16 - rebaseY, minZi * 16 - rebaseZ,
                dimX, dimY, dimZ, cellOffsets, cellCounts, cellInvWeightSums,
                spanFirstLights, spanLightCounts, spanAliasFirstLights, spanAliasLightCounts,
                spanAccept, populatedCells, spanCountLong);
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException("Superseded light grid build");
    }

    record SectionLights(int firstLight, int lightCount, int x, int y, int z, double power) {
    }

    record Data(int originX, int originY, int originZ, int dimX, int dimY, int dimZ,
                int[] cellOffsets, int[] cellCounts, float[] cellInvWeightSums,
                int[] spanFirstLights, int[] spanLightCounts,
                int[] spanAliasFirstLights, int[] spanAliasLightCounts,
                float[] spanAccept, int populatedCells, long representedSections) {
        long cellBytes() {
            return Math.multiplyExact((long) cellOffsets.length, 12L);
        }

        long spanBytes() {
            return Math.multiplyExact((long) spanFirstLights.length, 16L);
        }
    }
}
