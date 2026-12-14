package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtFrameStatsTest {
    @Test
    void registersEveryStageUsedByTheRainAndLightGridPaths() {
        assertTrue(RtFrameStats.FRAME.hasStage("frame.rain"));
        assertTrue(RtFrameStats.FRAME.hasStage("terrain.lightGridPublish"));
    }
}
