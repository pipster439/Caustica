package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtParallaxTest {
    private static final float EPS = 1.0e-4f;

    @Test
    void flatTopHeightReturnsUnshiftedUv() {
        RtParallax.Offset offset = RtParallax.offset(0.4f, 0.6f, 0.7f, 0.0f, 0.7f, 2, 0.08f,
                (u, v) -> 1.0f);
        assertEquals(0.4f, offset.u(), EPS);
        assertEquals(0.6f, offset.v(), EPS);
    }

    @Test
    void recessedSurfaceShiftsOppositeToViewerTangentDirection() {
        // Viewer on the +U side looks toward -U as it descends into the recess.
        RtParallax.Offset rightView = RtParallax.offset(0.5f, 0.5f, 1.0f, 0.0f, 1.0f, 1, 0.1f,
                (u, v) -> 0.0f);
        assertTrue(rightView.u() < 0.5f - 0.05f);
        assertEquals(0.5f, rightView.v(), EPS);

        RtParallax.Offset leftView = RtParallax.offset(0.5f, 0.5f, -1.0f, 0.0f, 1.0f, 1, 0.1f,
                (u, v) -> 0.0f);
        assertTrue(leftView.u() > 0.5f + 0.05f);

        RtParallax.Offset straightView = RtParallax.offset(0.5f, 0.5f, 0.0f, 0.0f, 1.0f, 1, 0.1f,
                (u, v) -> 0.0f);
        assertEquals(0.5f, straightView.u(), EPS);
        assertEquals(0.5f, straightView.v(), EPS);
    }

    @Test
    void raisedStepStopsAtStepBoundaryBeforeFullDepth() {
        // Height is 0 for u >= 0.5 (recessed) and 1 for u < 0.5 (raised). From the +U side the ray
        // marches toward -U and must stop when it reaches the raised wall, not at full depth.
        RtParallax.Offset offset = RtParallax.offset(0.52f, 0.5f, 1.0f, 0.0f, 1.0f, 2, 0.1f,
                (u, v) -> u < 0.5f ? 1.0f : 0.0f);
        assertTrue(offset.u() < 0.52f);
        assertTrue(offset.u() > 0.48f, "march should stop near the raised step, not deep into the pit");
    }

    @Test
    void grazingOrDisabledViewReturnsUnshiftedUv() {
        RtParallax.Offset grazing = RtParallax.offset(0.3f, 0.3f, 0.99f, 0.0f, 0.1f, 1, 0.1f,
                (u, v) -> 0.0f);
        assertEquals(0.3f, grazing.u(), EPS);
        assertEquals(0.3f, grazing.v(), EPS);

        RtParallax.Offset disabled = RtParallax.offset(0.3f, 0.3f, 0.7f, 0.0f, 0.7f, -1, 0.1f,
                (u, v) -> 0.0f);
        assertEquals(0.3f, disabled.u(), EPS);
    }
}
