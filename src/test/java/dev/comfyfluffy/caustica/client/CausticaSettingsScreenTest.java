package dev.comfyfluffy.caustica.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class CausticaSettingsScreenTest {
    @Test
    void percentLabelUsesTheSliderStepDirectly() {
        assertEquals("0%", CausticaSettingsScreen.percentLabel(0));
        assertEquals("28%", CausticaSettingsScreen.percentLabel(28));
        assertEquals("100%", CausticaSettingsScreen.percentLabel(100));
    }
}
