package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.rt.gen.ExposureResolvePushData;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtExposureSceneStateTest {
    private static final float EPSILON = 1.0e-4f;

    @Test
    void sceneBiasAddsEvBeforeTheAbsoluteClamp() {
        float base = RtExposure.resolveTargetEv(0.18f, 0.0f, 0.0f, -2.0f, 0.0f, 1.0f,
                -18.0f, 6.0f);
        float biased = RtExposure.resolveTargetEv(0.18f, 0.0f, 1.5f, -2.0f, 0.0f, 1.0f,
                -18.0f, 6.0f);

        assertEquals(1.5f, biased - base, EPSILON);
    }

    @Test
    void targetClampsAtTheCalibratedBounds() {
        assertEquals(6.0f, RtExposure.resolveTargetEv(0.18f, 0.0f, 20.0f, 0.0f, 0.0f, 1.0f,
                -18.0f, 6.0f), EPSILON);
        assertEquals(-18.0f, RtExposure.resolveTargetEv(0.18f, 0.0f, -20.0f, 0.0f, 0.0f, 1.0f,
                -18.0f, 6.0f), EPSILON);
    }

    @Test
    void preExposureCancelsFromTheTarget() {
        float lowPreExposure = targetForPreExposure(1.0f);
        float highPreExposure = targetForPreExposure(100.0f);

        assertEquals(lowPreExposure, highPreExposure, EPSILON);
    }

    @Test
    void sceneStateIsFiniteAndAvailableToTheAutoConfig() {
        RtExposure exposure = new RtExposure();
        exposure.setSceneState(1.5f, RtExposure.SCENE_FLAG_SUBMERGED | RtExposure.SCENE_FLAG_NIGHT);

        assertEquals(1.5f, exposure.sceneEvBias(), EPSILON);
        assertEquals(3, exposure.sceneFlags());
        assertEquals(1, RtExposure.SCENE_FLAG_SUBMERGED);
        assertEquals(2, RtExposure.SCENE_FLAG_NIGHT);
        assertThrows(IllegalArgumentException.class,
                () -> exposure.setSceneState(Float.NaN, 0));
    }

    @Test
    void resolvePushCarriesSceneStateAtTheFrozenOffsets() {
        ByteBuffer push = ByteBuffer.allocateDirect(ExposureResolvePushData.BYTE_SIZE)
                .order(ByteOrder.nativeOrder());
        new ExposureResolvePushData(
                0.18f, -18.0f, 6.0f, 2.0f, 0.4f, 1.0f / 60.0f, 0.0f, 0.5f, 0.95f, 0.25f,
                -2.0f, -3.0f, 2.0f, -2.0f, 8.0f, 0.0f, 15.0f, 1.0f, 0.10f, 3.0f, 1.0f, 0,
                1.5f, 3
        ).write(push);

        assertEquals(96, ExposureResolvePushData.BYTE_SIZE);
        assertEquals(1.5f, push.getFloat(88), EPSILON);
        assertEquals(3, push.getInt(92));
    }

    @Test
    void onlyEnteringAutoFromManualRequestsAHistoryReset() {
        assertTrue(RtExposure.shouldResetForModeTransition(
                RtExposure.Mode.MANUAL, RtExposure.Mode.AUTO));
        assertFalse(RtExposure.shouldResetForModeTransition(
                RtExposure.Mode.AUTO, RtExposure.Mode.MANUAL));
        assertFalse(RtExposure.shouldResetForModeTransition(
                RtExposure.Mode.AUTO, RtExposure.Mode.AUTO));
        assertFalse(RtExposure.shouldResetForModeTransition(
                RtExposure.Mode.MANUAL, RtExposure.Mode.MANUAL));
        assertFalse(RtExposure.shouldResetForModeTransition(
                null, RtExposure.Mode.AUTO));
    }

    private static float targetForPreExposure(float preExposure) {
        float sceneLuminance = 0.01f;
        float avgLogLum = (float) (Math.log(sceneLuminance * preExposure) / Math.log(2.0));
        return RtExposure.resolveTargetEv(0.18f, 0.0f, 0.0f, avgLogLum, 0.0f, preExposure,
                -18.0f, 6.0f);
    }
}
