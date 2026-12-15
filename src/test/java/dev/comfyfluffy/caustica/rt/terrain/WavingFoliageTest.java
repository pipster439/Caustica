package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class WavingFoliageTest {
    @Test
    void zeroWindAndOutOfRangeProduceNoDisplacement() {
        float[] out = new float[3];
        WavingFoliage.displacement(0.0f, 1.0f, 0.0f, WavingFoliage.KIND_GRASS, 1.0f,
                1.0f, 0.0f, 0.0f, 0.0f, 1.0f, 1,
                0.0f, 0.0f, 0.0f, 28.0f, out);
        assertEquals(0.0f, out[0]);
        assertEquals(0.0f, out[1]);
        assertEquals(0.0f, out[2]);

        WavingFoliage.displacement(40.0f, 1.0f, 0.0f, WavingFoliage.KIND_GRASS, 1.0f,
                1.0f, 10.0f, 0.0f, 0.0f, 1.0f, 1,
                0.0f, 0.0f, 0.0f, 28.0f, out);
        assertEquals(0.0f, out[0]);
        assertEquals(0.0f, out[1]);
        assertEquals(0.0f, out[2]);

        WavingFoliage.displacement(0.0f, 1.0f, 0.0f, WavingFoliage.KIND_NONE, 1.0f,
                1.0f, 10.0f, 0.0f, 0.0f, 1.0f, 1,
                0.0f, 0.0f, 0.0f, 28.0f, out);
        assertEquals(0.0f, out[0]);
    }

    @Test
    void windDisplacesFoliageAndStormIncreasesAmplitude() {
        float[] calm = new float[3];
        float[] storm = new float[3];
        WavingFoliage.displacement(1.25f, 2.5f, 0.5f, WavingFoliage.KIND_LEAVES, 1.0f,
                3.0f, 10.0f, 2.0f, 0.0f, 1.0f, 1,
                0.0f, 0.0f, 0.0f, 28.0f, calm);
        WavingFoliage.displacement(1.25f, 2.5f, 0.5f, WavingFoliage.KIND_LEAVES, 1.0f,
                3.0f, 10.0f, 2.0f, 1.0f, 1.0f, 1,
                0.0f, 0.0f, 0.0f, 28.0f, storm);
        float calmMag = (float) Math.sqrt(calm[0] * calm[0] + calm[1] * calm[1] + calm[2] * calm[2]);
        float stormMag = (float) Math.sqrt(storm[0] * storm[0] + storm[1] * storm[1] + storm[2] * storm[2]);
        assertTrue(calmMag > 0.0f, "wind should displace foliage");
        assertTrue(stormMag > calmMag, "thunder should increase displacement amplitude");
    }

    @Test
    void radialAttenuationIsSmoothAndZeroAtRadius() {
        assertEquals(1.0f, WavingFoliage.radialWeight(0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 28.0f), 1.0e-6f);
        assertEquals(1.0f, WavingFoliage.radialWeight(18.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 28.0f), 1.0e-6f);
        float mid = WavingFoliage.radialWeight(25.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 28.0f);
        assertTrue(mid > 0.0f && mid < 1.0f, "boundary region should attenuate");
        assertEquals(0.0f, WavingFoliage.radialWeight(28.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 28.0f));
        assertEquals(0.0f, WavingFoliage.radialWeight(35.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 28.0f));
    }

    @Test
    void classificationRecognizesFoliageKinds() {
        assertEquals(WavingFoliage.KIND_LEAVES, WavingFoliage.classifyPath("oak_leaves"));
        assertEquals(WavingFoliage.KIND_LEAVES, WavingFoliage.classifyPath("cherry_leaves"));
        assertEquals(WavingFoliage.KIND_GRASS, WavingFoliage.classifyPath("short_grass"));
        assertEquals(WavingFoliage.KIND_GRASS, WavingFoliage.classifyPath("tall_grass"));
        assertEquals(WavingFoliage.KIND_GRASS, WavingFoliage.classifyPath("fern"));
        assertEquals(WavingFoliage.KIND_FLOWER, WavingFoliage.classifyPath("poppy"));
        assertEquals(WavingFoliage.KIND_FLOWER, WavingFoliage.classifyPath("sunflower"));
        assertEquals(WavingFoliage.KIND_VINE, WavingFoliage.classifyPath("vine"));
        assertEquals(WavingFoliage.KIND_VINE, WavingFoliage.classifyPath("cave_vines"));
        assertEquals(WavingFoliage.KIND_CROP, WavingFoliage.classifyPath("wheat"));
        assertEquals(WavingFoliage.KIND_CROP, WavingFoliage.classifyPath("torchflower_crop"));
        assertEquals(WavingFoliage.KIND_NONE, WavingFoliage.classifyPath("stone"));
        assertEquals(WavingFoliage.KIND_NONE, WavingFoliage.classifyPath("grass_block"));
        assertEquals(WavingFoliage.KIND_NONE, WavingFoliage.classifyPath("potted_poppy"));
    }

    @Test
    void swayWeightAnchorsBaseAndMovesTip() {
        assertEquals(0.0f, WavingFoliage.swayWeight(WavingFoliage.KIND_GRASS, 0.0f), 1.0e-6f);
        assertEquals(1.0f, WavingFoliage.swayWeight(WavingFoliage.KIND_GRASS, 1.0f), 1.0e-6f);
        assertTrue(WavingFoliage.swayWeight(WavingFoliage.KIND_GRASS, 0.5f) > 0.0f);
        assertEquals(1.0f, WavingFoliage.swayWeight(WavingFoliage.KIND_LEAVES, 0.0f), 1.0e-6f);
        assertEquals(0.0f, WavingFoliage.swayWeight(WavingFoliage.KIND_VINE, 1.0f), 1.0e-6f);
        assertEquals(1.0f, WavingFoliage.swayWeight(WavingFoliage.KIND_VINE, 0.0f), 1.0e-6f);
    }

    @Test
    void packedMetadataRoundTrips() {
        int meta = WavingFoliage.packMeta(WavingFoliage.KIND_FLOWER, 0.75f);
        assertEquals(WavingFoliage.KIND_FLOWER, WavingFoliage.metaKind(meta));
        assertEquals(0.75f, WavingFoliage.metaWeight(meta), 1.0f / 255.0f + 1.0e-5f);
    }

    @Test
    void sectionAabbDistanceMatchesBounds() {
        assertEquals(0.0, WavingFoliage.aabbDistanceSquared(0, 0, 0, 8.0, 8.0, 8.0), 1.0e-9);
        assertEquals(16.0, WavingFoliage.aabbDistanceSquared(0, 0, 0, 20.0, 8.0, 8.0), 1.0e-9);
        assertEquals(48.0, WavingFoliage.aabbDistanceSquared(0, 0, 0, 20.0, 20.0, 20.0), 1.0e-9);
    }
}
