package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.SkyEnvironment;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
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
        String fgStatus;
        if (CausticaConfig.Rt.Fg.ENABLED.get()) {
            RtDlssFg.INSTANCE.probeAvailabilityOnce();
            fgStatus = RtDlssFg.INSTANCE.isAvailable()
                    ? (RtDlssFg.INSTANCE.effectiveMultiFrameCount() + 1) + "x"
                    : "unavailable";
        } else {
            fgStatus = "off";
        }
        String skyMode = SkyEnvironment.skyModeName(SkyEnvironment.skyMode(
                minecraft.level == null ? null : minecraft.level.dimension().identifier().toString()));
        displayer.addLine(String.format(java.util.Locale.ROOT,
                "Caustica RT: %d fps | %dx%d | sky=%s weather=%s rain=%.2f clouds=%s[q=%d type=%d shadow=%.2f map=%s(q=%d) fastHigh=%s] fog=%s[q=%d tail=%s occ=%.0f%% halfRes=%s(q=%d)] caveDust=%s(%.4f) localCones=%s(%.2fx) shafts=%s[q=%d %.2fx] sun=%.2fx[q=%d halo=%.2f] caustics=%s[q=%d] waterWaves=%s snow=%s precipQ=%d fg=%s",
                minecraft.getFps(),
                minecraft.getWindow().getWidth(), minecraft.getWindow().getHeight(),
                skyMode,
                CausticaConfig.Rt.Weather.MODE.get(),
                CausticaConfig.Rt.Weather.MANUAL_RAIN.get(),
                CausticaConfig.Rt.Weather.CLOUDS_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.CLOUD_QUALITY.get(),
                CausticaConfig.Rt.Weather.CLOUD_TYPE.get(),
                CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.get(),
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.get(),
                CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.FOG_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.FOG_QUALITY.get(),
                CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.FOG_OCCLUSION.get() * 100f,
                CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.get(),
                CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.get(),
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.get(),
                CausticaConfig.Rt.Weather.GODRAYS_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.GODRAY_QUALITY.get(),
                CausticaConfig.Rt.Weather.GODRAY_STRENGTH.get(),
                CausticaConfig.Rt.Sky.SUN_SIZE.get(),
                CausticaConfig.Rt.Sky.SUN_QUALITY.get(),
                CausticaConfig.Rt.Sky.SUN_CORONA.get(),
                CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.get(),
                CausticaConfig.Rt.Composite.WATER_WAVES.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.SNOW_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.get(),
                fgStatus));
        RtExposure exposure = composite.exposure();
        if (exposure.ready()) {
            String line = exposure.debugSummaryLine();
            if (line != null) {
                displayer.addLine(line);
            }
        }
        RtTerrain terrain = RtTerrain.currentOrNull();
        displayer.addLine("Caustica LOD: "
                + (CausticaConfig.Rt.Terrain.LOD_ENABLED.get() ? "on" : "off")
                + " q=" + CausticaConfig.Rt.Terrain.LOD_QUALITY.get()
                + " dynamicLights=" + (CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.get() ? "on" : "off")
                + " " + (terrain == null ? "not-ready" : terrain.lodStats().toString()));
        int[] dlssRrRender = RtDlssRr.INSTANCE.activeRenderSize();
        String dlssRrRenderText = dlssRrRender == null ? "none" : dlssRrRender[0] + "x" + dlssRrRender[1];
        int dlssRrQuality = CausticaConfig.Rt.DlssRr.QUALITY.get();
        displayer.addLine(String.format(java.util.Locale.ROOT,
                "Caustica Wave2: dlssRr=%s ready=%s q=%d(%s) render=%s | gi=%s(%s) cones=%s(%s) lodDynLights=%s foliage=%s(r=%s,s=%s) particles=%s ctm=%s",
                CausticaConfig.Rt.DlssRr.ENABLED.get() ? "on" : "off",
                RtDlssRr.INSTANCE.isReady(),
                dlssRrQuality,
                dlssQualityName(dlssRrQuality),
                dlssRrRenderText,
                settingValue("lights.restir.gi.enabled", "caustica.rt.restir.gi.enabled", "caustica.rt.restir.giEnabled"),
                settingValue("lights.restir.gi.quality", "caustica.rt.restir.gi.quality", "caustica.rt.restir.giQuality"),
                settingValue("fog.local-light-cones.enabled"),
                settingValue("fog.local-light-cones.strength"),
                settingValue("terrain.lod.dynamic-lights"),
                settingValue("world.waving-foliage.enabled"),
                settingValue("world.waving-foliage.radius"),
                settingValue("world.waving-foliage.strength"),
                settingValue("world.ambient-particles.enabled"),
                settingValue("materials.connected-textures.enabled")));
        displayer.addLine(String.format(java.util.Locale.ROOT,
                "Caustica Lights: ris=%d restirDI=%s[q=%d pool=%s] restirGI=%s[q=%d fullRes=%s] dynamic=%s[q=%d]",
                CausticaConfig.Rt.Lights.RIS_CANDIDATES.get(),
                CausticaConfig.Rt.Lights.RESTIR_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Lights.RESTIR_QUALITY.get(),
                CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.get() ? "on" : "off",
                CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.get() ? "on" : "off",
                CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.get(),
                CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.get() ? "on" : "off",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.get() ? "on" : "off",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.get()));
        displayer.addLine("Caustica World: foliage="
                + (CausticaConfig.Rt.World.WavingFoliage.ENABLED.get() ? "on" : "off")
                + " q=" + CausticaConfig.Rt.World.WavingFoliage.QUALITY.get()
                + " r=" + CausticaConfig.Rt.World.WavingFoliage.RADIUS.get()
                + " s=" + CausticaConfig.Rt.World.WavingFoliage.STRENGTH.get()
                + " wind=" + CausticaConfig.Rt.Weather.WIND_SPEED.get()
                + " storm=" + CausticaConfig.Rt.Weather.MANUAL_THUNDER.get()
                + " " + (terrain == null ? "not-ready" : terrain.foliageDebugSummary())
                + " " + dev.comfyfluffy.caustica.rt.terrain.ConnectedTextures.debugSummary());
        displayer.addLine("Caustica Ambient: "
                + (CausticaConfig.Rt.World.AmbientParticles.ENABLED.get() ? "on" : "off")
                + " leaves=" + (CausticaConfig.Rt.World.AmbientParticles.LEAVES.get() ? "on" : "off")
                + " fireflies=" + (CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.get() ? "on" : "off")
                + " waterfalls=" + (CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.get() ? "on" : "off")
                + " drips=" + (CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.get() ? "on" : "off")
                + " density=" + CausticaConfig.Rt.World.AmbientParticles.DENSITY.get()
                + " r=" + CausticaConfig.Rt.World.AmbientParticles.RADIUS.get()
                + " q=" + CausticaConfig.Rt.World.AmbientParticles.QUALITY.get()
                + " " + dev.comfyfluffy.caustica.rt.ambient.AmbientParticleSystem.INSTANCE.debugSummary()
                + " " + composite.dynamicLightDebugSummary());
    }

    private static String settingValue(String tomlPath, String... keys) {
        CausticaConfig.ensureRegistered();
        for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
            if (tomlPath.equals(setting.tomlPath())) {
                return formatSettingValue(setting);
            }
            for (String key : keys) {
                if (key.equals(setting.key())) {
                    return formatSettingValue(setting);
                }
            }
        }
        return "absent";
    }

    private static String formatSettingValue(CausticaConfig.RuntimeSetting<?> setting) {
        Object value = setting.get();
        return value == null ? "null" : value.toString();
    }

    private static String dlssQualityName(int quality) {
        return switch (quality) {
            case 0 -> "Performance";
            case 1 -> "Balanced";
            case 2 -> "Quality";
            case 3 -> "UltraPerformance";
            case 5 -> "DLAA";
            default -> "Unknown(" + quality + ")";
        };
    }

    @Override
    public boolean isAllowed(boolean reducedDebugInfo) {
        return !reducedDebugInfo;
    }
}
