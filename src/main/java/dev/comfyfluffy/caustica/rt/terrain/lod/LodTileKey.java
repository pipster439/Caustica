package dev.comfyfluffy.caustica.rt.terrain.lod;

/** Chunk-aligned identity of one fixed-size LOD tile. */
public record LodTileKey(int x, int z) {
    public long packed() {
        return ((long) x << 32) ^ (z & 0xFFFF_FFFFL);
    }

    public static LodTileKey fromPacked(long packed) {
        return new LodTileKey((int) (packed >> 32), (int) packed);
    }

    public static LodTileKey containingChunk(int chunkX, int chunkZ) {
        return new LodTileKey(Math.floorDiv(chunkX, LodTileLayout.TILE_CHUNKS),
                Math.floorDiv(chunkZ, LodTileLayout.TILE_CHUNKS));
    }
}
