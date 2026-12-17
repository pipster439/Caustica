package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtBlockMaterialsDecodeTest {
    private static final float EPS = 1.0e-4f;
    private static final int WHITE = 0xFFFFFFFF;

    @Test
    void decodesLabPbrGreenAsCanonicalPositiveVTilt() {
        RtBlockMaterials.Raster albedo = solid(1, 1, WHITE);
        RtBlockMaterials.Raster normal = new RtBlockMaterials.Raster(2, 1,
                (x, y) -> x == 0 ? argb(128, 255, 100, 200) : argb(128, 0, 0, 255));
        RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(
                albedo, null, normal, RtMaterialRegistry.FEATURE_NORMAL);
        RtMaterialTextureData.Level level = decoded.levels().get(0);
        assertEquals(2, level.width());
        assertEquals(1, level.height());
        // LabPBR green follows +V directly (255 = +V / image down, 0 = -V / image up),
        // matching the canonical page bitangent B = +dP/dV without flipping Y.
        assertTrue(level.normalAo()[1] > 0.99f);
        assertTrue(level.normalAo()[5] < 0.01f);
        assertEquals(ARGB_RED_128_ENCODED, level.normalAo()[0], EPS);
        assertEquals(100.0f / 255.0f, level.normalAo()[2], EPS);
        assertEquals(200.0f / 255.0f, level.normalAo()[3], EPS);
    }

    @Test
    void decodesAtLargestMapResolutionAndResamplesAlbedo() {
        RtBlockMaterials.Raster albedo = new RtBlockMaterials.Raster(2, 1,
                (x, y) -> x == 0 ? argb(0, 0, 0, 255) : WHITE);
        RtBlockMaterials.Raster spec = solid(4, 1, argb(255, 255, 0, 255)); // custom metal uses albedo F0
        RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(
                albedo, spec, null, RtMaterialRegistry.FEATURE_SPEC);
        RtMaterialTextureData.Level level = decoded.levels().get(0);
        assertEquals(4, level.width());
        assertEquals(1, level.height());
        float[] expectedF0 = {0.0f, 0.25f, 0.75f, 1.0f};
        for (int x = 0; x < 4; x++) {
            int i = x * 4;
            assertEquals(0.0f, level.surface0()[i], EPS);
            assertEquals(1.0f, level.surface0()[i + 1], EPS);
            assertEquals(expectedF0[x], level.surface1()[i], EPS);
            assertEquals(expectedF0[x], level.surface1()[i + 1], EPS);
            assertEquals(expectedF0[x], level.surface1()[i + 2], EPS);
        }
        assertEquals(3, decoded.levels().size()); // maxLodFor(4, 1) = 2 plus mip 0
        assertEquals(2, decoded.levels().get(1).width());
        assertEquals(1, decoded.levels().get(2).width());
    }

    @Test
    void resamplesSpecPhysicalChannelsAndKeepsHigherResolutionNormals() {
        RtBlockMaterials.Raster albedo = solid(2, 2, WHITE);
        RtBlockMaterials.Raster spec = new RtBlockMaterials.Raster(2, 2,
                (x, y) -> x == 0 ? argb(0, 0, 0, 255) : argb(255, 0, 0, 255));
        RtBlockMaterials.Raster normal = new RtBlockMaterials.Raster(4, 4,
                (x, y) -> (x + y) % 2 == 0 ? argb(128, 0, 0, 255) : argb(128, 255, 0, 255));
        RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(albedo, spec, normal,
                RtMaterialRegistry.FEATURE_SPEC | RtMaterialRegistry.FEATURE_NORMAL);
        RtMaterialTextureData.Level level = decoded.levels().get(0);
        assertEquals(4, level.width());
        assertEquals(4, level.height());
        // Physical linear roughness is resampled after LabPBR smoothness decoding: [1, 0.75, 0.25, 0].
        float[] expectedRoughness = {1.0f, 0.75f, 0.25f, 0.0f};
        for (int x = 0; x < 4; x++) {
            assertEquals(expectedRoughness[x], level.surface0()[x * 4], EPS);
        }
        // The native normal map resolution is preserved without nearest-neighbour sampling loss.
        assertTrue(level.normalAo()[1] < 0.01f);
        assertTrue(level.normalAo()[5] > 0.99f);
    }

    @Test
    void resamplesNormalsWhenAnotherMapIsLarger() {
        RtBlockMaterials.Raster albedo = solid(4, 1, WHITE);
        RtBlockMaterials.Raster normal = new RtBlockMaterials.Raster(2, 1,
                (x, y) -> x == 0 ? argb(128, 0, 0, 255) : argb(128, 255, 0, 255));
        RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(
                albedo, null, normal, RtMaterialRegistry.FEATURE_NORMAL);
        RtMaterialTextureData.Level level = decoded.levels().get(0);
        assertEquals(4, level.width());
        assertEquals(1, level.height());
        float[] expectedY = {0.0f, 0.25f, 0.75f, 1.0f};
        for (int x = 0; x < 4; x++) {
            assertEquals(expectedY[x], level.normalAo()[x * 4 + 1], EPS);
        }
    }

    @Test
    void preservesLabPbrAlbedoPorosityInSurface1Alpha() {
        RtBlockMaterials.Raster albedo = new RtBlockMaterials.Raster(2, 1,
                (x, y) -> x == 0 ? argb(128, 128, 128, 0) : argb(128, 128, 128, 255));
        RtBlockMaterials.Raster spec = solid(2, 1, argb(200, 10, 0, 0));
        RtBlockMaterials.Decoded decoded = RtBlockMaterials.decode(
                albedo, spec, null, RtMaterialRegistry.FEATURE_SPEC);
        RtMaterialTextureData.Level level = decoded.levels().get(0);
        // LabPBR 1.3 albedo alpha: 0 = fully porous, 255 = non-porous.
        assertEquals(1.0f, level.surface1()[3], EPS);
        assertEquals(0.0f, level.surface1()[7], EPS);
        // Resampled mip preserves the mean porosity.
        assertEquals(0.5f, decoded.levels().get(1).surface1()[3], EPS);
    }

    @Test
    void detectsHeightVariationInNormalMapAlphaForParallax() {
        RtBlockMaterials.Raster albedo = solid(2, 2, WHITE);
        RtBlockMaterials.Raster flatAlpha = new RtBlockMaterials.Raster(2, 2,
                (x, y) -> argb(128, 128, 255, 255));
        RtBlockMaterials.Decoded flat = RtBlockMaterials.decode(
                albedo, null, flatAlpha, RtMaterialRegistry.FEATURE_NORMAL);
        assertTrue(!flat.heightVariation(), "constant normal alpha has no height field");

        RtBlockMaterials.Raster variedAlpha = new RtBlockMaterials.Raster(2, 2,
                (x, y) -> x == 0 ? argb(128, 128, 255, 40) : argb(128, 128, 255, 220));
        RtBlockMaterials.Decoded varied = RtBlockMaterials.decode(
                albedo, null, variedAlpha, RtMaterialRegistry.FEATURE_NORMAL);
        assertTrue(varied.heightVariation(), "varying normal alpha must enable height feature");
    }

    private static final float ARGB_RED_128_ENCODED =
            ((128.0f / 127.5f - 1.0f) / (float) Math.sqrt(1.0f + (128.0f / 127.5f - 1.0f) * (128.0f / 127.5f - 1.0f))) * 0.5f + 0.5f;

    private static RtBlockMaterials.Raster solid(int width, int height, int argb) {
        return new RtBlockMaterials.Raster(width, height, (x, y) -> argb);
    }

    private static int argb(int r, int g, int b, int a) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }
}
