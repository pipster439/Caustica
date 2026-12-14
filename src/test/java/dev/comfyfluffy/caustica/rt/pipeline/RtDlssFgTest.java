package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.CausticaConfig;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class RtDlssFgTest {
    @Test
    void unknownDriverMaxFallsBackToSingleFrame2x() {
        assertEquals(1, RtDlssFg.clampMultiFrameCount(1, 0));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(2, 0));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(3, 0));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(3, -1));
        assertEquals(2, RtDlssFg.maxMultiplierFor(0));
        assertEquals(2, RtDlssFg.maxMultiplierFor(-4));
    }

    @Test
    void clampsToDriverMaxAndFourXCap() {
        assertEquals(1, RtDlssFg.clampMultiFrameCount(1, 1));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(3, 1));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(1, 3));
        assertEquals(2, RtDlssFg.clampMultiFrameCount(2, 3));
        assertEquals(3, RtDlssFg.clampMultiFrameCount(3, 3));
        assertEquals(2, RtDlssFg.clampMultiFrameCount(3, 2));
        assertEquals(3, RtDlssFg.clampMultiFrameCount(99, 5));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(0, 3));
        assertEquals(1, RtDlssFg.clampMultiFrameCount(-2, 3));
        assertEquals(2, RtDlssFg.maxMultiplierFor(1));
        assertEquals(3, RtDlssFg.maxMultiplierFor(2));
        assertEquals(4, RtDlssFg.maxMultiplierFor(3));
        assertEquals(4, RtDlssFg.maxMultiplierFor(9));
    }

    @Test
    void effectiveCountFallsBackSafelyBeforeProbeAndRespectsConfig() {
        CausticaConfig.IntSetting setting = CausticaConfig.Rt.Fg.MULTI_FRAME_COUNT;
        int previous = setting.value();
        try {
            setting.set(3);
            assertEquals(3, setting.value());
            // Unprobed/unavailable device must never claim MFG; 2x is the safe fallback.
            assertEquals(1, RtDlssFg.INSTANCE.effectiveMultiFrameCount());
            assertEquals(1, RtDlssFg.INSTANCE.maxSupportedMultiFrameCount());
            assertEquals(2, RtDlssFg.INSTANCE.maxMultiplier());
            assertEquals(3, RtDlssFg.INSTANCE.requestedMultiFrameCount());
            assertEquals(0, RtDlssFg.INSTANCE.multiFrameCountMax());
        } finally {
            setting.set(previous);
        }
    }
}
