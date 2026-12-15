package dev.comfyfluffy.caustica.rt.weather;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VanillaRainSuppressionTest {
    @Test
    void suppressesOnlyWhenEveryPrerequisiteIsActive() {
        assertTrue(VanillaRainSuppression.shouldSuppress(
                true, true, true, true, true, false, false));
    }

    @Test
    void keepsVanillaRainWhenToggleRealisticRainOrRtStateIsInactive() {
        assertFalse(VanillaRainSuppression.shouldSuppress(
                false, true, true, true, true, false, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, false, true, true, true, false, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, true, false, true, true, false, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, true, true, false, true, false, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, true, true, true, false, false, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, true, true, true, true, true, false));
        assertFalse(VanillaRainSuppression.shouldSuppress(
                true, true, true, true, true, false, true));
    }
}
