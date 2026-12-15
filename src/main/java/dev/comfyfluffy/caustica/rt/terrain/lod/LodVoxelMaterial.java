package dev.comfyfluffy.caustica.rt.terrain.lod;

/**
 * Immutable material for one voxel of a {@link LodVoxelHierarchy}.
 *
 * <p>Colours are linear BT.709 8-bit channels packed as {@code 0xRRGGBB}; roughness and metalness are
 * quantized to {@code 0..255}; emission is the same 16-bit fixed-point cd/m² lane used by {@code
 * LodPrim.flags}. Side albedo is stored separately so vertical faces can use the block's side-face
 * average without losing the top material.
 */
public record LodVoxelMaterial(int albedo, int sideAlbedo, int flags, int roughnessQ,
                               int metalnessQ, int emissionQ) {
    public static final int FLAG_WATER = LodChunkSummary.FLAG_WATER;
    public static final int FLAG_LAVA = LodChunkSummary.FLAG_LAVA;
    public static final int FLAG_EMISSIVE = LodChunkSummary.FLAG_EMISSIVE;

    public LodVoxelMaterial {
        albedo &= 0x00FF_FFFF;
        sideAlbedo &= 0x00FF_FFFF;
        flags &= 0xFF;
        roughnessQ = Math.clamp(roughnessQ, 0, 255);
        metalnessQ = Math.clamp(metalnessQ, 0, 255);
        emissionQ = Math.clamp(emissionQ, 0, 0xFFFF);
    }

    public static LodVoxelMaterial of(int albedo, int sideAlbedo, int flags,
                                      int roughnessQ, int metalnessQ, int emissionQ) {
        return new LodVoxelMaterial(albedo, sideAlbedo, flags, roughnessQ, metalnessQ, emissionQ);
    }

    public static LodVoxelMaterial fromFloats(int albedo, int sideAlbedo, int flags,
                                              float roughness, float metalness, float emissionCdM2) {
        return new LodVoxelMaterial(
                albedo,
                sideAlbedo,
                flags,
                LodChunkSummary.quantizeUnit(roughness),
                LodChunkSummary.quantizeUnit(metalness),
                LodChunkSummary.quantizeEmission(emissionCdM2));
    }

    public static LodVoxelMaterial fromPacked(long meta, int shade) {
        return new LodVoxelMaterial(
                (int) (meta & 0x00FF_FFFFL),
                (int) ((meta >>> 24) & 0x00FF_FFFFL),
                (int) ((meta >>> 48) & 0xFFL),
                (int) ((meta >>> 56) & 0xFFL),
                shade & 0xFF,
                (shade >>> 8) & 0xFFFF);
    }

    public static long packMeta(int albedo, int sideAlbedo, int flags, int roughnessQ) {
        return (albedo & 0x00FF_FFFFL)
                | ((long) (sideAlbedo & 0x00FF_FFFF) << 24)
                | ((long) (flags & 0xFF) << 48)
                | ((long) (Math.clamp(roughnessQ, 0, 255) & 0xFF) << 56);
    }

    public static int packShade(int metalnessQ, int emissionQ) {
        return (Math.clamp(metalnessQ, 0, 255) & 0xFF)
                | ((Math.clamp(emissionQ, 0, 0xFFFF) & 0xFFFF) << 8);
    }

    public static int albedoOf(long meta) {
        return (int) (meta & 0x00FF_FFFFL);
    }

    public static int sideAlbedoOf(long meta) {
        return (int) ((meta >>> 24) & 0x00FF_FFFFL);
    }

    public static int flagsOf(long meta) {
        return (int) ((meta >>> 48) & 0xFFL);
    }

    public static int roughnessQOf(long meta) {
        return (int) ((meta >>> 56) & 0xFFL);
    }

    public static int metalnessQOf(int shade) {
        return shade & 0xFF;
    }

    public static int emissionQOf(int shade) {
        return (shade >>> 8) & 0xFFFF;
    }

    public long meta() {
        return packMeta(albedo, sideAlbedo, flags, roughnessQ);
    }

    public int shade() {
        return packShade(metalnessQ, emissionQ);
    }

    public boolean isWater() {
        return (flags & FLAG_WATER) != 0;
    }

    public boolean isLava() {
        return (flags & FLAG_LAVA) != 0;
    }

    public boolean isEmissive() {
        return (flags & FLAG_EMISSIVE) != 0;
    }

    /** Packed per-triangle flags word matching {@code LodPrim.flags}. */
    public int primFlags() {
        return (flags & 0xFF) | ((metalnessQ & 0xFF) << 8) | ((emissionQ & 0xFFFF) << 16);
    }
}
