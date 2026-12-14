package dev.comfyfluffy.caustica.rt.pipeline;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtFramePresenter;
import dev.comfyfluffy.caustica.rt.RtReflex;
import org.junit.jupiter.api.Test;

import java.lang.foreign.MemorySegment;
import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    @Test
    void destroyResetsFrameGenerationProbeAndFailureState() throws Exception {
        RtDlssFg fg = RtDlssFg.INSTANCE;
        setField(fg, "failed", true);
        setField(fg, "probed", true);
        setField(fg, "available", true);
        setField(fg, "multiFrameCountMax", 5);
        setField(fg, "initialized", true);
        setField(fg, "featureWidth", 1920);
        setField(fg, "featureHeight", 1080);
        setField(fg, "featureRenderWidth", 960);
        setField(fg, "featureRenderHeight", 540);
        setField(fg, "featureNativeBackbufferFormat", 44);
        setField(fg, "featureMultiFrameCount", 3);
        setField(fg, "feature", MemorySegment.ofAddress(0x1000L));

        fg.destroy();
        // A second destroy must be a safe no-op that keeps the state clean.
        fg.destroy();

        assertFalse((boolean) getField(fg, "failed"));
        assertFalse((boolean) getField(fg, "probed"));
        assertFalse((boolean) getField(fg, "available"));
        assertFalse((boolean) getField(fg, "initialized"));
        assertEquals(0, (int) getField(fg, "multiFrameCountMax"));
        assertEquals(MemorySegment.NULL, getField(fg, "feature"));
        assertEquals(-1, (int) getField(fg, "featureWidth"));
        assertEquals(-1, (int) getField(fg, "featureHeight"));
        assertEquals(-1, (int) getField(fg, "featureRenderWidth"));
        assertEquals(-1, (int) getField(fg, "featureRenderHeight"));
        assertEquals(Integer.MIN_VALUE, (int) getField(fg, "featureNativeBackbufferFormat"));
        assertEquals(-1, (int) getField(fg, "featureMultiFrameCount"));
        assertFalse(fg.isReady());
        assertFalse(fg.isAvailable());
        assertEquals(1, fg.effectiveMultiFrameCount());
    }

    @Test
    void destroyResetsRayReconstructionFailureAndProbeState() throws Exception {
        RtDlssRr rr = RtDlssRr.INSTANCE;
        setField(rr, "failed", true);
        setField(rr, "loggedAvailable", true);
        setField(rr, "initialized", true);
        setField(rr, "resetHistory", true);
        setField(rr, "lastFrameNanos", 1234L);
        setField(rr, "featureRenderWidth", 960);
        setField(rr, "featureRenderHeight", 540);
        setField(rr, "featureDisplayWidth", 1920);
        setField(rr, "featureDisplayHeight", 1080);
        setField(rr, "featureQuality", 0);
        setField(rr, "featurePreset", 1);
        setField(rr, "feature", MemorySegment.ofAddress(0x2000L));

        rr.destroy();
        rr.destroy();

        assertFalse((boolean) getField(rr, "failed"));
        assertFalse((boolean) getField(rr, "loggedAvailable"));
        assertFalse((boolean) getField(rr, "initialized"));
        assertFalse((boolean) getField(rr, "resetHistory"));
        assertEquals(0L, (long) getField(rr, "lastFrameNanos"));
        assertEquals(MemorySegment.NULL, getField(rr, "feature"));
        assertEquals(-1, (int) getField(rr, "featureRenderWidth"));
        assertEquals(-1, (int) getField(rr, "featureRenderHeight"));
        assertEquals(-1, (int) getField(rr, "featureDisplayWidth"));
        assertEquals(-1, (int) getField(rr, "featureDisplayHeight"));
        assertEquals(Integer.MIN_VALUE, (int) getField(rr, "featureQuality"));
        assertEquals(Integer.MIN_VALUE, (int) getField(rr, "featurePreset"));
        assertFalse(rr.isReady());
    }

    @Test
    void framePresenterAndReflexDestroyResetSessionState() throws Exception {
        RtFramePresenter presenter = RtFramePresenter.INSTANCE;
        setField(presenter, "failed", true);
        setField(presenter, "loggedCapacityClamp", true);
        setField(presenter, "pendingCount", 2);
        setField(presenter, "pendingImageIndex", new int[] {1, 2});
        setField(presenter, "pendingPresentSem", new long[] {10L, 11L});
        setField(presenter, "realFramesInWindow", 4);
        setField(presenter, "generatedFramesInWindow", 12);
        setField(presenter, "interpOkInWindow", 11);
        setField(presenter, "interpFallbackInWindow", 1);
        presenter.destroy(null);

        assertFalse((boolean) getField(presenter, "failed"));
        assertFalse((boolean) getField(presenter, "loggedCapacityClamp"));
        assertEquals(0, (int) getField(presenter, "pendingCount"));
        assertEquals(0, ((int[]) getField(presenter, "pendingImageIndex")).length);
        assertEquals(0, ((long[]) getField(presenter, "pendingPresentSem")).length);
        assertEquals(0, (int) getField(presenter, "realFramesInWindow"));
        assertEquals(0, (int) getField(presenter, "generatedFramesInWindow"));
        assertEquals(0, (int) getField(presenter, "interpOkInWindow"));
        assertEquals(0, (int) getField(presenter, "interpFallbackInWindow"));

        RtReflex reflex = RtReflex.INSTANCE;
        setField(reflex, "failed", true);
        setField(reflex, "sleepModeSwapchain", 99L);
        setField(reflex, "counter", 7L);
        setField(reflex, "presentCounter", 9L);
        setField(reflex, "lastBoost", true);
        setField(reflex, "lastMinIntervalUs", 2000);
        reflex.destroy(null);

        assertFalse((boolean) getField(reflex, "failed"));
        assertEquals(0L, (long) getField(reflex, "sleepModeSwapchain"));
        assertEquals(0L, (long) getField(reflex, "counter"));
        assertEquals(0L, (long) getField(reflex, "presentCounter"));
        assertFalse((boolean) getField(reflex, "lastBoost"));
        assertEquals(0, (int) getField(reflex, "lastMinIntervalUs"));
        assertTrue(RtReflex.INSTANCE.currentSimFrameId() == 0L);
    }

    @Test
    void nativeBackbufferFormatUsesLiveSwapchainFormatWithFallback() {
        int hdr10Pq = 64; // VK_FORMAT_A2B10G10R10_UNORM_PACK32
        int bgra8 = 44; // VK_FORMAT_B8G8R8A8_UNORM
        int internalHdr = 97; // VK_FORMAT_R16G16B16A16_SFLOAT
        assertEquals(hdr10Pq, RtDlssFg.resolveNativeBackbufferFormat(hdr10Pq, internalHdr));
        assertEquals(bgra8, RtDlssFg.resolveNativeBackbufferFormat(bgra8, 37));
        assertEquals(internalHdr, RtDlssFg.resolveNativeBackbufferFormat(0, internalHdr));
        assertEquals(internalHdr, RtDlssFg.resolveNativeBackbufferFormat(-1, internalHdr));
    }

    @Test
    void featureReadyForRequiresMatchingNativeFormatAndMultiFrameCount() throws Exception {
        RtDlssFg fg = RtDlssFg.INSTANCE;
        setField(fg, "multiFrameCountMax", 3);
        setField(fg, "initialized", true);
        setField(fg, "featureWidth", 1920);
        setField(fg, "featureHeight", 1080);
        setField(fg, "featureRenderWidth", 960);
        setField(fg, "featureRenderHeight", 540);
        setField(fg, "featureNativeBackbufferFormat", 64);
        setField(fg, "featureMultiFrameCount", 3);
        setField(fg, "feature", MemorySegment.ofAddress(0x1000L));

        try {
            assertTrue(fg.featureReadyFor(1920, 1080, 960, 540, 64, 3));
            // Swapchain format change must recreate the feature.
            assertFalse(fg.featureReadyFor(1920, 1080, 960, 540, 44, 3));
            // Generated-frame count change must recreate the feature.
            assertFalse(fg.featureReadyFor(1920, 1080, 960, 540, 64, 2));
            // Size change must recreate the feature.
            assertFalse(fg.featureReadyFor(2560, 1440, 960, 540, 64, 3));
            assertFalse(fg.featureReadyFor(1920, 1080, 1280, 720, 64, 3));
        } finally {
            fg.destroy();
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
