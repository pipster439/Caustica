package dev.comfyfluffy.caustica.rt.light.dynamic;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class DynamicLightAccumulatorTest {
    private static final float EPSILON = 1.0e-3f;
    private static final DynamicLightProfile TEST_PROFILE =
            new DynamicLightProfile(100.0f, 10.0f, 1.0f, 0.5f, 0.2f, true);

    @Test
    void capKeepsNearestSourcesAndWritesThemInDistanceOrder() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(2, 1.0f, 1.0f, 0.0, 0.0, 0.0, 10.0, 20.0, 30.0);

        assertTrue(accumulator.offer(10L, 5.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertTrue(accumulator.offer(11L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertTrue(accumulator.offer(12L, 3.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertEquals(2, accumulator.count());

        ByteBuffer buffer = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        accumulator.writeTo(buffer);
        assertEquals(-9.0f, buffer.getFloat(0), EPSILON);
        assertEquals(-7.0f, buffer.getFloat(DynamicLightPacker.BYTES), EPSILON);
    }

    @Test
    void brightnessRangeAndColourLuminanceAreClampedAndNormalised() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(1, 4.0f, 4.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        DynamicLightProfile bright = new DynamicLightProfile(
                30_000.0f, 20.0f, 1.0f, 0.5f, 0.2f, false);

        assertTrue(accumulator.offer(1L, 1.0, 0.0, 0.0, bright, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        ByteBuffer buffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        accumulator.writeTo(buffer);

        assertEquals(DynamicLightAccumulator.MAX_RADIUS,
                buffer.getFloat(DynamicLightPacker.RADIUS_OFFSET), EPSILON);
        float r = buffer.getFloat(DynamicLightPacker.INTENSITY_OFFSET);
        float g = buffer.getFloat(DynamicLightPacker.INTENSITY_OFFSET + 4);
        float b = buffer.getFloat(DynamicLightPacker.INTENSITY_OFFSET + 8);
        float luminance = 0.27222872f * r + 0.67408177f * g + 0.05368952f * b;
        assertEquals(DynamicLightAccumulator.MAX_INTENSITY_CD, luminance, 0.01f);
    }

    @Test
    void waterFadeMarksTheRecordAndThePublishedState() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(1, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        assertTrue(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 0.5f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        assertTrue(accumulator.fadeActive());

        ByteBuffer buffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        accumulator.writeTo(buffer);
        int flags = buffer.getInt(DynamicLightPacker.FLAGS_OFFSET);
        assertTrue((flags & DynamicLightFlags.ACTIVE) != 0);
        assertTrue((flags & DynamicLightFlags.WATER_SENSITIVE) != 0);
        assertTrue((flags & DynamicLightFlags.FADING) != 0);
    }

    @Test
    void duplicateStableIdsDoNotPublishTwoLights() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(4, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        assertTrue(accumulator.offer(7L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        assertFalse(accumulator.offer(7L, 2.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        assertEquals(1, accumulator.count());
    }

    @Test
    void nonFiniteFramesAndSourcesAreRejected() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(4, 1.0f, 1.0f, Double.NaN, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertFalse(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));

        accumulator.begin(4, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertFalse(accumulator.offer(1L, Double.NaN, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        assertEquals(0, accumulator.count());
    }

    @Test
    void sourceExclusionRadiusRoundTripsThroughTheFlagsHighByte() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(1, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        assertTrue(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 0.5f,
                0.654f, DynamicLightFlags.SOURCE_HELD));

        ByteBuffer buffer = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
        accumulator.writeTo(buffer);
        int flags = buffer.getInt(DynamicLightPacker.FLAGS_OFFSET);

        assertEquals(0.65f, DynamicLightFlags.unpackSourceRadius(flags), EPSILON);
        assertTrue((flags & DynamicLightFlags.ACTIVE) != 0);
        assertTrue((flags & DynamicLightFlags.WATER_SENSITIVE) != 0);
        assertTrue((flags & DynamicLightFlags.FADING) != 0);
        assertEquals(DynamicLightFlags.SOURCE_HELD | DynamicLightFlags.ACTIVE
                        | DynamicLightFlags.WATER_SENSITIVE | DynamicLightFlags.FADING,
                flags & 0xFF);
    }

    @Test
    void lightLevelAtSamplesRetainedSourcesInWorldSpace() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(4, 1.0f, 1.0f, 99.0, 64.0, -50.0, 10.0, 20.0, 30.0);
        assertTrue(accumulator.offer(1L, 100.0, 64.0, -50.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));

        assertTrue(accumulator.lightLevelAt(100.0, 64.0, -50.0) >= 12);
        assertTrue(accumulator.lightLevelAt(105.0, 64.0, -50.0) > 0);
        assertEquals(0, accumulator.lightLevelAt(111.0, 64.0, -50.0));

        accumulator.begin(0, 1.0f, 1.0f, 99.0, 64.0, -50.0, 10.0, 20.0, 30.0);
        assertEquals(0, accumulator.lightLevelAt(100.0, 64.0, -50.0));
    }

    @Test
    void aliasTableMatchesNormalizedWeightsAndVoseProbabilities() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        int capacity = 4;
        accumulator.begin(capacity, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertTrue(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertTrue(accumulator.offer(2L, 10.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertTrue(accumulator.offer(3L, 50.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_DROPPED));
        assertEquals(3, accumulator.count());

        ByteBuffer buffer = ByteBuffer.allocate(DynamicLightAliasLayout.totalBytes(capacity))
                .order(ByteOrder.LITTLE_ENDIAN);
        accumulator.writeTo(buffer);
        accumulator.writeAliasTo(buffer, capacity);

        float invWeightSum = buffer.getFloat(
                DynamicLightAliasLayout.headerOffset(capacity) + DynamicLightAliasLayout.INV_WEIGHT_SUM_OFFSET);
        float[] weights = new float[3];
        double weightSum = 0.0;
        for (int i = 0; i < 3; i++) {
            weights[i] = buffer.getFloat(DynamicLightAliasLayout.weightOffset(capacity, i));
            assertTrue(weights[i] > 0.0f);
            weightSum += weights[i];
        }
        assertEquals(1.0 / weightSum, invWeightSum, 1.0e-5);

        // offer() normalises the profile colour so its luminance equals the requested intensity (100 cd).
        double luma = TEST_PROFILE.intensityCd();
        double[] distances = {1.0, 10.0, 50.0};
        for (int i = 0; i < 3; i++) {
            double expected = luma * 100.0 / (distances[i] * distances[i] + 100.0 + 1.0e-4);
            assertEquals(expected, weights[i], 1.0e-3 * expected + 1.0e-5);
        }

        // Reconstruct each light's Vose probability: self accept plus every alias column pointing at it.
        double[] probabilities = new double[3];
        for (int column = 0; column < 3; column++) {
            int entry = DynamicLightAliasLayout.aliasEntryOffset(capacity, column);
            int aliasIndex = buffer.getInt(entry);
            float accept = buffer.getFloat(entry + 4);
            assertTrue(aliasIndex >= 0 && aliasIndex < 3);
            assertTrue(accept >= 0.0f && accept <= 1.0f);
            probabilities[column] += accept / 3.0;
            if (aliasIndex != column) {
                probabilities[aliasIndex] += (1.0 - accept) / 3.0;
            }
        }
        for (int i = 0; i < 3; i++) {
            assertEquals(weights[i] * invWeightSum, probabilities[i], 1.0e-4);
        }
    }

    @Test
    void aliasTableRejectsUndersizedBuffersAndCapacities() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(2, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
        assertTrue(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));
        assertTrue(accumulator.offer(2L, 2.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                0.65f, DynamicLightFlags.SOURCE_HELD));

        ByteBuffer small = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> accumulator.writeAliasTo(small, 2));
        ByteBuffer capacityTooSmall = ByteBuffer.allocate(DynamicLightAliasLayout.totalBytes(2))
                .order(ByteOrder.LITTLE_ENDIAN);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> accumulator.writeAliasTo(capacityTooSmall, 1));
    }

    @Test
    void invalidSourceExclusionRadiusIsRejected() {
        DynamicLightAccumulator accumulator = new DynamicLightAccumulator();
        accumulator.begin(1, 1.0f, 1.0f, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0);

        assertFalse(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                -0.01f, DynamicLightFlags.SOURCE_HELD));
        assertFalse(accumulator.offer(1L, 1.0, 0.0, 0.0, TEST_PROFILE, 1.0f, 1.0f,
                Float.NaN, DynamicLightFlags.SOURCE_HELD));
        assertEquals(0, accumulator.count());
    }
}
