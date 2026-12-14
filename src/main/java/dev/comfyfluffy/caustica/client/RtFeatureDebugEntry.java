package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenDisplayer;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntry;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/**
 * F3 line summarising the active Caustica feature switches and frame rate. Registered like
 * {@link RtExposureDebugEntry}; off by default and enabled through the F3 entry list or the
 * visual-test driver so acceptance screenshots carry the renderer state they were taken with.
 */
public final class RtFeatureDebugEntry implements DebugScreenEntry {
    public static final Identifier ID = DebugScreenEntries.register(
            Identifier.fromNamespaceAndPath("caustica", "rt_features"), new RtFeatureDebugEntry());

    @Override
    public void display(DebugScreenDisplayer displayer, @Nullable Level serverOrClientLevel,
                        @Nullable LevelChunk clientChunk, @Nullable LevelChunk serverChunk) {
        RtComposite composite = RtComposite.INSTANCE;
        if (composite.hasFailed()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        displayer.addLine(String.format(java.util.Locale.ROOT,
                "Caustica RT: %d fps | %dx%d | weather=%s rain=%.2f fog=%.4f clouds=%s",
                minecraft.getFps(),
                minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight(),
                CausticaConfig.Rt.Weather.MODE.get(),
                CausticaConfig.Rt.Weather.MANUAL_RAIN.get(),
                CausticaConfig.Rt.Weather.FOG_DENSITY.get(),
                CausticaConfig.Rt.Weather.CLOUDS_ENABLED.get() ? "on" : "off"));
        RtExposure exposure = composite.exposure();
        if (exposure.ready()) {
            String line = exposure.debugSummaryLine();
            if (line != null) {
                displayer.addLine(line);
            }
        }
        RtTerrain terrain = RtTerrain.currentOrNull();
        displayer.addLine("Caustica LOD: "
                + (terrain == null ? "not-ready" : terrain.lodStats().toString()));
    }

    @Override
    public boolean isAllowed(boolean reducedDebugInfo) {
        return !reducedDebugInfo;
    }
}
