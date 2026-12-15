package dev.comfyfluffy.caustica.client;

import com.mojang.serialization.Codec;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaConfig.BooleanSetting;
import dev.comfyfluffy.caustica.CausticaConfig.FloatSetting;
import dev.comfyfluffy.caustica.CausticaConfig.IntSetting;
import dev.comfyfluffy.caustica.CausticaConfig.StringSetting;
import dev.comfyfluffy.caustica.CausticaMod;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/**
 * Player-facing controls for the runtime weather, volumetric cloud, rain/wetness, dynamic-light,
 * exposure, and distant-terrain LOD settings.
 *
 * <p>Every widget writes through its {@link CausticaConfig} setting immediately, so the renderer sees the
 * new value on its next frame. {@code Save} persists the live values to {@code caustica.toml}; {@code Reload}
 * replaces the live values from disk and rebuilds this screen so every slider reflects the file.
 */
public final class CausticaSettingsScreen extends OptionsSubScreen {
    private static final int ROW_WIDTH = 310;
    private static final int FOOTER_HEIGHT = 60;
    private static final int FOOTER_BUTTON_WIDTH = 100;
    private static final int FOOTER_BUTTON_SPACING = 4;

    private final Component initialStatus;
    private StringWidget statusWidget;

    public CausticaSettingsScreen(Screen lastScreen, Options options) {
        this(lastScreen, options, Component.translatable("caustica.options.status.hint"));
    }

    private CausticaSettingsScreen(Screen lastScreen, Options options, Component initialStatus) {
        super(lastScreen, options, Component.translatable("caustica.options.title"));
        this.initialStatus = initialStatus;
        // Reserve room for the status line above the three action buttons.
        layout.setFooterHeight(FOOTER_HEIGHT);
    }

    @Override
    protected void addOptions() {
        list.addHeader(Component.translatable("caustica.options.weather.header"));
        list.addBig(weatherMode());
        list.addBig(manualRain());
        list.addBig(manualThunder());
        list.addBig(weatherTransition());
        list.addBig(percentOption("caustica.options.weather.stormLightStrength",
                CausticaConfig.Rt.Weather.STORM_LIGHT_STRENGTH));
        list.addBig(percentOption("caustica.options.weather.stormSkyDarkening",
                CausticaConfig.Rt.Weather.STORM_SKY_DARKENING));
        list.addBig(boolOption("caustica.options.weather.precisionWrap",
                CausticaConfig.Rt.Weather.PRECISION_WRAP));
        list.addBig(boolOption("caustica.options.weather.lightningEnabled",
                CausticaConfig.Rt.Weather.LIGHTNING_ENABLED));
        list.addBig(floatOption("caustica.options.weather.lightningStrength",
                CausticaConfig.Rt.Weather.LIGHTNING_STRENGTH, 0, 200, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(qualityOption("caustica.options.weather.lightningQuality",
                CausticaConfig.Rt.Weather.LIGHTNING_QUALITY));

        list.addHeader(Component.translatable("caustica.options.rain.header"));
        list.addBig(boolOption("caustica.options.rain.realisticRain",
                CausticaConfig.Rt.Weather.REALISTIC_RAIN));
        list.addBig(boolOption("caustica.options.rain.wetness",
                CausticaConfig.Rt.Weather.RAIN_WETNESS));
        list.addBig(boolOption("caustica.options.rain.wetnessDetails",
                CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED));
        list.addBig(qualityOption("caustica.options.rain.wetnessDetailsQuality",
                CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY));
        list.addBig(boolOption("caustica.options.rain.wetnessSecondaryProbe",
                CausticaConfig.Rt.Weather.WETNESS_SECONDARY_PROBE));
        list.addBig(floatOption("caustica.options.rain.density", CausticaConfig.Rt.Weather.RAIN_DENSITY,
                0, 200, 100.0f, "%.2f", "caustica.options.unit.scale"));
        list.addBig(floatOption("caustica.options.rain.speed", CausticaConfig.Rt.Weather.RAIN_SPEED,
                4, 64, 1.0f, "%.0f", "caustica.options.unit.blocksPerSecond"));
        list.addBig(floatOption("caustica.options.rain.streakLength", CausticaConfig.Rt.Weather.RAIN_STREAK_LENGTH,
                1, 80, 10.0f, "%.1f", "caustica.options.unit.blocks"));
        list.addBig(percentOption("caustica.options.rain.splashStrength",
                CausticaConfig.Rt.Weather.RAIN_SPLASH_STRENGTH));
        list.addBig(floatOption("caustica.options.rain.maxDistance", CausticaConfig.Rt.Weather.RAIN_MAX_DISTANCE,
                8, 128, 1.0f, "%.0f", "caustica.options.unit.blocks"));
        list.addBig(percentOption("caustica.options.rain.wetnessStrength",
                CausticaConfig.Rt.Weather.WETNESS_STRENGTH));
        list.addBig(percentOption("caustica.options.rain.puddleCoverage",
                CausticaConfig.Rt.Weather.PUDDLE_COVERAGE));
        list.addBig(percentOption("caustica.options.rain.puddleRipples",
                CausticaConfig.Rt.Weather.PUDDLE_RIPPLE_STRENGTH));
        list.addBig(boolOption("caustica.options.rain.snowEnabled",
                CausticaConfig.Rt.Weather.SNOW_ENABLED));
        list.addBig(qualityOption("caustica.options.rain.precipitationQuality",
                CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY));
        list.addBig(boolOption("caustica.options.rain.suppressVanillaParticles",
                CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES));
        list.addBig(boolOption("caustica.options.rain.streaksEnabled",
                CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED));
        list.addBig(floatOption("caustica.options.rain.streakDistance",
                CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE, 16, 48, 1.0f, "%.0f",
                "caustica.options.unit.blocks"));
        list.addBig(qualityOption("caustica.options.rain.streaksQuality",
                CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY));
        list.addBig(boolOption("caustica.options.rain.ripplesEnabled",
                CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED));
        list.addBig(qualityOption("caustica.options.rain.ripplesQuality",
                CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY));
        list.addBig(boolOption("caustica.options.rain.entityShelter",
                CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER));

        list.addHeader(Component.translatable("caustica.options.caustics.header"));
        list.addBig(boolOption("caustica.options.caustics.enabled",
                CausticaConfig.Rt.Weather.CAUSTICS_ENABLED));
        list.addBig(qualityOption("caustica.options.caustics.quality",
                CausticaConfig.Rt.Weather.CAUSTIC_QUALITY));

        list.addHeader(Component.translatable("caustica.options.world.header"));
        list.addBig(boolOption("caustica.options.world.wavingFoliage",
                CausticaConfig.Rt.World.WavingFoliage.ENABLED));
        list.addBig(intOption("caustica.options.world.wavingFoliageRadius",
                CausticaConfig.Rt.World.WavingFoliage.RADIUS, 8, 64, "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.world.wavingFoliageStrength",
                CausticaConfig.Rt.World.WavingFoliage.STRENGTH, 0, 300, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(qualityOption("caustica.options.world.wavingFoliageQuality",
                CausticaConfig.Rt.World.WavingFoliage.QUALITY));
        list.addBig(boolOption("caustica.options.world.ambientParticles",
                CausticaConfig.Rt.World.AmbientParticles.ENABLED));
        list.addBig(boolOption("caustica.options.world.ambientParticlesLeaves",
                CausticaConfig.Rt.World.AmbientParticles.LEAVES));
        list.addBig(boolOption("caustica.options.world.ambientParticlesFireflies",
                CausticaConfig.Rt.World.AmbientParticles.FIREFLIES));
        list.addBig(boolOption("caustica.options.world.ambientParticlesWaterfalls",
                CausticaConfig.Rt.World.AmbientParticles.WATERFALLS));
        list.addBig(boolOption("caustica.options.world.ambientParticlesCaveDrips",
                CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS));
        list.addBig(floatOption("caustica.options.world.ambientParticlesDensity",
                CausticaConfig.Rt.World.AmbientParticles.DENSITY, 0, 200, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(intOption("caustica.options.world.ambientParticlesRadius",
                CausticaConfig.Rt.World.AmbientParticles.RADIUS, 16, 64, "caustica.options.unit.blocks"));
        list.addBig(qualityOption("caustica.options.world.ambientParticlesQuality",
                CausticaConfig.Rt.World.AmbientParticles.QUALITY));

        list.addHeader(Component.translatable("caustica.options.materials.header"));
        list.addBig(boolOption("caustica.options.materials.connectedTextures",
                CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED));
        list.addBig(connectedTextureBlocksOption());

        list.addHeader(Component.translatable("caustica.options.lighting.header"));
        list.addBig(boolOption("caustica.options.lighting.dynamicLights",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS));
        list.addBig(boolOption("caustica.options.lighting.heldItemLighting",
                CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING));
        list.addBig(dynamicLightQualityOption());
        list.addBig(floatOption("caustica.options.lighting.dynamicLightBrightness",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_BRIGHTNESS, 0, 400, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(intOption("caustica.options.lighting.dynamicLightMaxCount",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT, 0, 256, null));
        list.addBig(floatOption("caustica.options.lighting.dynamicLightRange",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_RANGE_MULTIPLIER, 25, 400, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(boolOption("caustica.options.lighting.dynamicLightUnderwater",
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_UNDERWATER_EXTINGUISH));
        list.addBig(intOption("caustica.options.lighting.risCandidates",
                CausticaConfig.Rt.Lights.RIS_CANDIDATES, 0, 32, null));
        list.addBig(boolOption("caustica.options.lighting.restirEnabled",
                CausticaConfig.Rt.Lights.RESTIR_ENABLED));
        list.addBig(qualityOption("caustica.options.lighting.restirQuality",
                CausticaConfig.Rt.Lights.RESTIR_QUALITY));
        list.addBig(boolOption("caustica.options.lighting.restirTilePool",
                CausticaConfig.Rt.Lights.RESTIR_TILE_POOL));
        list.addBig(boolOption("caustica.options.lighting.restirDisocclusionBoost",
                CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST));
        list.addBig(boolOption("caustica.options.lighting.restirVisibilityReuse",
                CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE));
        list.addBig(floatOption("caustica.options.lighting.restirSpatialNormalThreshold",
                CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD, 50, 100, 100.0f, "%.2f", null));
        list.addBig(floatOption("caustica.options.lighting.restirSpatialDepthThreshold",
                CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD, 1, 100, 1000.0f, "%.3f", null));
        list.addBig(boolOption("caustica.options.lighting.restirGiEnabled",
                CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED));
        list.addBig(qualityOption("caustica.options.lighting.restirGiQuality",
                CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY));
        list.addBig(boolOption("caustica.options.lighting.restirGiFullRes",
                CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES));

        list.addHeader(Component.translatable("caustica.options.exposure.header"));
        list.addBig(floatOption("caustica.options.exposure.underwaterBias",
                CausticaConfig.Rt.Exposure.UNDERWATER_EV_BIAS, -40, 40, 10.0f, "%.1f",
                "caustica.options.unit.ev"));
        list.addBig(floatOption("caustica.options.exposure.underwaterNightBias",
                CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS, -40, 40, 10.0f, "%.1f",
                "caustica.options.unit.ev"));
        list.addBig(floatOption("caustica.options.exposure.nightBias",
                CausticaConfig.Rt.Exposure.NIGHT_EV_BIAS, -40, 40, 10.0f, "%.1f",
                "caustica.options.unit.ev"));

        list.addHeader(Component.translatable("caustica.options.terrainLod.header"));
        list.addBig(boolOption("caustica.options.terrainLod.enabled",
                CausticaConfig.Rt.Terrain.LOD_ENABLED));
        list.addBig(intOption("caustica.options.terrainLod.fullDetailChunks",
                CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS, 0, 256, null));
        list.addBig(intOption("caustica.options.terrainLod.maxDistanceChunks",
                CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS, 16, 256, null));
        list.addBig(qualityOption("caustica.options.terrainLod.quality",
                CausticaConfig.Rt.Terrain.LOD_QUALITY));
        list.addBig(boolOption("caustica.options.terrainLod.octree",
                CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED));
        list.addBig(boolOption("caustica.options.terrainLod.dynamicLights",
                CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS));
        list.addBig(boolOption("caustica.options.terrainLod.diskCache",
                CausticaConfig.Rt.Terrain.LOD_DISK_CACHE));

        list.addHeader(Component.translatable("caustica.options.clouds.header"));
        list.addBig(boolOption("caustica.options.clouds.enabled", CausticaConfig.Rt.Weather.CLOUDS_ENABLED));
        list.addBig(cloudTypeOption());
        list.addBig(boolOption("caustica.options.clouds.smoothTransitions",
                CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS));
        list.addBig(floatOption("caustica.options.clouds.transitionSeconds",
                CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS, 0, 1200, 10.0f, "%.1f",
                "caustica.options.unit.seconds"));
        list.addBig(boolOption("caustica.options.clouds.blendedStyle",
                CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE));
        list.addBig(percentOption("caustica.options.clouds.coverage", CausticaConfig.Rt.Weather.CLOUD_COVERAGE));
        list.addBig(percentOption("caustica.options.clouds.density", CausticaConfig.Rt.Weather.CLOUD_DENSITY));
        list.addBig(intOption("caustica.options.clouds.baseAltitude", CausticaConfig.Rt.Weather.CLOUD_BASE_ALTITUDE,
                0, 1024, "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.clouds.thickness", CausticaConfig.Rt.Weather.CLOUD_THICKNESS,
                16, 256, 1.0f, "%.0f", "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.clouds.detail", CausticaConfig.Rt.Weather.CLOUD_DETAIL,
                25, 400, 100.0f, "%.2f", "caustica.options.unit.scale"));
        list.addBig(qualityOption("caustica.options.clouds.quality", CausticaConfig.Rt.Weather.CLOUD_QUALITY));
        list.addBig(boolOption("caustica.options.clouds.transmittanceMapEnabled",
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED));
        list.addBig(qualityOption("caustica.options.clouds.transmittanceMapQuality",
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY));
        list.addBig(boolOption("caustica.options.clouds.fastHigh",
                CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH));
        list.addBig(intOption("caustica.options.clouds.steps", CausticaConfig.Rt.Weather.CLOUD_STEPS,
                8, 64, null));
        list.addBig(intOption("caustica.options.clouds.lightSteps", CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS,
                0, 16, null));
        list.addBig(floatOption("caustica.options.clouds.windSpeed", CausticaConfig.Rt.Weather.WIND_SPEED,
                0, 640, 10.0f, "%.1f", "caustica.options.unit.blocksPerSecond"));
        list.addBig(floatOption("caustica.options.clouds.windDirection", CausticaConfig.Rt.Weather.WIND_DIRECTION,
                0, 360, 1.0f, "%.0f", "caustica.options.unit.degrees"));
        list.addBig(percentOption("caustica.options.clouds.shadowStrength",
                CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH));

        list.addHeader(Component.translatable("caustica.options.clouds.high.header"));
        list.addBig(boolOption("caustica.options.clouds.high.enabled",
                CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED));
        list.addBig(percentOption("caustica.options.clouds.high.coverage",
                CausticaConfig.Rt.Weather.HIGH_CLOUD_COVERAGE));
        list.addBig(percentOption("caustica.options.clouds.high.density",
                CausticaConfig.Rt.Weather.HIGH_CLOUD_DENSITY));
        list.addBig(intOption("caustica.options.clouds.high.baseAltitude",
                CausticaConfig.Rt.Weather.HIGH_CLOUD_BASE_ALTITUDE, 0, 1024, "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.clouds.high.thickness",
                CausticaConfig.Rt.Weather.HIGH_CLOUD_THICKNESS, 8, 128, 1.0f, "%.0f",
                "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.clouds.high.detail",
                CausticaConfig.Rt.Weather.HIGH_CLOUD_DETAIL, 25, 400, 100.0f, "%.2f",
                "caustica.options.unit.scale"));

        list.addHeader(Component.translatable("caustica.options.fog.header"));
        list.addBig(boolOption("caustica.options.fog.enabled", CausticaConfig.Rt.Weather.FOG_ENABLED));
        list.addBig(qualityOption("caustica.options.fog.quality", CausticaConfig.Rt.Weather.FOG_QUALITY));
        list.addBig(percentOption("caustica.options.fog.occlusion",
                CausticaConfig.Rt.Weather.FOG_OCCLUSION));
        list.addBig(floatOption("caustica.options.fog.density", CausticaConfig.Rt.Weather.FOG_DENSITY,
                0, 1000, 10000.0f, "%.4f", null));
        list.addBig(intOption("caustica.options.fog.baseAltitude", CausticaConfig.Rt.Weather.FOG_BASE_ALTITUDE,
                -256, 2048, "caustica.options.unit.blocks"));
        list.addBig(floatOption("caustica.options.fog.falloff", CausticaConfig.Rt.Weather.FOG_FALLOFF,
                0, 1000, 10000.0f, "%.4f", null));
        list.addBig(floatOption("caustica.options.fog.maxDistance", CausticaConfig.Rt.Weather.FOG_MAX_DISTANCE,
                32, 2048, 1.0f, "%.0f", "caustica.options.unit.blocks"));
        list.addBig(boolOption("caustica.options.fog.analyticTail",
                CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL));
        list.addBig(boolOption("caustica.options.fog.halfResEnabled",
                CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED));
        list.addBig(qualityOption("caustica.options.fog.halfResQuality",
                CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY));
        list.addBig(boolOption("caustica.options.fog.localLightConesEnabled",
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED));
        list.addBig(floatOption("caustica.options.fog.localLightConesStrength",
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH,
                0, 400, 100.0f, "%.2f", "caustica.options.unit.scale"));
        list.addBig(boolOption("caustica.options.fog.caveDust",
                CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED));
        list.addBig(floatOption("caustica.options.fog.caveDustDensity",
                CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY,
                0, 1000, 10000.0f, "%.4f", null));

        list.addHeader(Component.translatable("caustica.options.godrays.header"));
        list.addBig(boolOption("caustica.options.godrays.enabled",
                CausticaConfig.Rt.Weather.GODRAYS_ENABLED));
        list.addBig(qualityOption("caustica.options.godrays.quality",
                CausticaConfig.Rt.Weather.GODRAY_QUALITY));
        list.addBig(floatOption("caustica.options.godrays.strength",
                CausticaConfig.Rt.Weather.GODRAY_STRENGTH, 0, 200, 100.0f, "%.2f",
                "caustica.options.unit.scale"));
        list.addBig(boolOption("caustica.options.godrays.underwater",
                CausticaConfig.Rt.Weather.UNDERWATER_GODRAYS_ENABLED));

        list.addHeader(Component.translatable("caustica.options.sky.header"));
        list.addBig(floatOption("caustica.options.sky.sunSize", CausticaConfig.Rt.Sky.SUN_SIZE,
                25, 800, 100.0f, "%.2f", "caustica.options.unit.scale"));
        list.addBig(qualityOption("caustica.options.sky.sunQuality",
                CausticaConfig.Rt.Sky.SUN_QUALITY));
        list.addBig(floatOption("caustica.options.sky.sunCorona", CausticaConfig.Rt.Sky.SUN_CORONA,
                0, 250, 100.0f, "%.2f", "caustica.options.unit.scale"));
        list.addBig(boolOption("caustica.options.sky.dimensionSky",
                CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED));

        list.addHeader(Component.translatable("caustica.options.dlss.header"));
        list.addBig(RtVideoOptions.frameGenerationEnabledOption());
        list.addBig(RtVideoOptions.frameGenerationMultiplierOption());
    }

    @Override
    protected void addFooter() {
        statusWidget = new StringWidget(ROW_WIDTH, 12, initialStatus, font);

        LinearLayout actions = LinearLayout.horizontal().spacing(FOOTER_BUTTON_SPACING);
        actions.addChild(Button.builder(Component.translatable("caustica.options.button.save"), button -> saveConfig())
                .width(FOOTER_BUTTON_WIDTH)
                .build());
        actions.addChild(Button.builder(Component.translatable("caustica.options.button.reload"), button -> reloadConfig())
                .width(FOOTER_BUTTON_WIDTH)
                .build());
        actions.addChild(Button.builder(CommonComponents.GUI_DONE, button -> onClose())
                .width(FOOTER_BUTTON_WIDTH)
                .build());

        LinearLayout footer = LinearLayout.vertical().spacing(4);
        footer.addChild(statusWidget, settings -> settings.alignHorizontallyCenter());
        footer.addChild(actions, settings -> settings.alignHorizontallyCenter());
        layout.addToFooter(footer);
    }

    private static OptionInstance<String> connectedTextureBlocksOption() {
        CausticaConfig.StringListSetting setting = CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS;
        List<String> presets = new ArrayList<>(List.of("default", "glassOnly", "glassBookshelf", "glowingOnly"));
        List<String> current = setting.get();
        String initial = "custom";
        if (current.equals(setting.defaultValue())) {
            initial = "default";
        } else if (current.equals(List.of("minecraft:glass", "*_glass"))) {
            initial = "glassOnly";
        } else if (current.equals(List.of("minecraft:glass", "*_glass", "minecraft:bookshelf"))) {
            initial = "glassBookshelf";
        } else if (current.equals(List.of("minecraft:glass", "*_glass", "minecraft:sea_lantern",
                "minecraft:redstone_lamp", "minecraft:glowstone", "minecraft:shroomlight",
                "minecraft:copper_bulb", "*_froglight"))) {
            initial = "glowingOnly";
        }
        if ("custom".equals(initial)) {
            presets.add("custom");
        }
        return new OptionInstance<>(
                "caustica.options.materials.connectedTexturesBlocks",
                tooltip("caustica.options.materials.connectedTexturesBlocks.tooltip"),
                (caption, value) -> Options.genericValueLabel(caption,
                        Component.translatable("caustica.options.materials.connectedTexturesBlocks." + value)),
                new OptionInstance.Enum<>(presets, Codec.STRING),
                initial,
                value -> {
                    switch (value) {
                        case "default" -> setting.set(setting.defaultValue());
                        case "glassOnly" -> setting.set(List.of("minecraft:glass", "*_glass"));
                        case "glassBookshelf" -> setting.set(List.of("minecraft:glass", "*_glass",
                                "minecraft:bookshelf"));
                        case "glowingOnly" -> setting.set(List.of("minecraft:glass", "*_glass",
                                "minecraft:sea_lantern", "minecraft:redstone_lamp", "minecraft:glowstone",
                                "minecraft:shroomlight", "minecraft:copper_bulb", "*_froglight"));
                        default -> {
                            // Custom TOML lists are preserved when this option already reads "custom".
                        }
                    }
                });
    }

    private static OptionInstance<String> weatherMode() {
        StringSetting setting = CausticaConfig.Rt.Weather.MODE;
        List<String> modes = List.of("off", "vanilla", "dynamic", "manual");
        String currentMode = setting.get();
        String initialMode = modes.contains(currentMode) ? currentMode : "vanilla";
        return new OptionInstance<>(
                "caustica.options.weather.mode",
                tooltip("caustica.options.weather.mode.tooltip"),
                (caption, value) -> Component.translatable("caustica.options.weather.mode." + value),
                new OptionInstance.Enum<>(modes, Codec.STRING),
                initialMode,
                setting::set);
    }

    private static OptionInstance<Integer> dynamicLightQualityOption() {
        CausticaConfig.IntSetting setting = CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY;
        List<Integer> values = List.of(0, 1, 2);
        int initialValue = Math.clamp(setting.value(), 0, 2);
        return new OptionInstance<>(
                "caustica.options.lighting.dynamicLightQuality",
                tooltip("caustica.options.lighting.dynamicLightQuality.tooltip"),
                (caption, value) -> Options.genericValueLabel(caption,
                        Component.translatable("caustica.options.lighting.dynamicLightQuality."
                                + dynamicLightQualityName(value))),
                new OptionInstance.Enum<>(values, Codec.INT),
                initialValue,
                setting::set);
    }

    private static String dynamicLightQualityName(int value) {
        return value <= 0 ? "uniform" : value == 1 ? "weighted" : "weightedRis";
    }

    private static OptionInstance<Integer> cloudTypeOption() {
        IntSetting setting = CausticaConfig.Rt.Weather.CLOUD_TYPE;
        List<Integer> types = List.of(0, 1, 2, 3);
        int initialType = Math.clamp(setting.value(), 0, 3);
        return new OptionInstance<>(
                "caustica.options.clouds.type",
                tooltip("caustica.options.clouds.type.tooltip"),
                (caption, value) -> Component.translatable(
                        "caustica.options.clouds.type." + cloudTypeName(value)),
                new OptionInstance.Enum<>(types, Codec.INT),
                initialType,
                setting::set);
    }

    private static OptionInstance<Integer> manualRain() {
        return percentOption("caustica.options.weather.manualRain", CausticaConfig.Rt.Weather.MANUAL_RAIN);
    }

    private static OptionInstance<Integer> manualThunder() {
        return percentOption("caustica.options.weather.manualThunder", CausticaConfig.Rt.Weather.MANUAL_THUNDER);
    }

    private static OptionInstance<Integer> weatherTransition() {
        return floatOption("caustica.options.weather.transition", CausticaConfig.Rt.Weather.TRANSITION_SECONDS,
                0, 300, 10.0f, "%.1f", "caustica.options.unit.seconds");
    }

    private static OptionInstance<Boolean> boolOption(String captionKey, BooleanSetting setting) {
        return OptionInstance.createBoolean(
                captionKey,
                tooltip(captionKey + ".tooltip"),
                setting.value(),
                setting::set);
    }

    private static OptionInstance<Integer> intOption(String captionKey, IntSetting setting, int min, int max,
                                                     String unitKey) {
        int initialValue = Math.clamp(setting.value(), min, max);
        return new OptionInstance<>(
                captionKey,
                tooltip(captionKey + ".tooltip"),
                (caption, value) -> Options.genericValueLabel(caption,
                        withUnit(unitKey, Component.literal(Integer.toString(value)))),
                new OptionInstance.IntRange(min, max, true),
                initialValue,
                setting::set);
    }

    private static OptionInstance<Integer> floatOption(String captionKey, FloatSetting setting,
                                                       int minStep, int maxStep, float unitsPerStep,
                                                       String valueFormat, String unitKey) {
        int initialStep = Math.clamp(Math.round(setting.value() * unitsPerStep), minStep, maxStep);
        return new OptionInstance<>(
                captionKey,
                tooltip(captionKey + ".tooltip"),
                (caption, step) -> Options.genericValueLabel(caption,
                        withUnit(unitKey, Component.literal(String.format(Locale.ROOT, valueFormat,
                                step / (double) unitsPerStep)))),
                new OptionInstance.IntRange(minStep, maxStep, true),
                initialStep,
                step -> setting.set(step / unitsPerStep));
    }

    private static OptionInstance<Integer> qualityOption(String captionKey, IntSetting setting) {
        int initialValue = Math.clamp(setting.value(), 0, 2);
        return new OptionInstance<>(
                captionKey,
                tooltip(captionKey + ".tooltip"),
                (caption, value) -> Options.genericValueLabel(caption,
                        Component.translatable("caustica.options.quality." + qualityName(value))),
                new OptionInstance.IntRange(0, 2, true),
                initialValue,
                setting::set);
    }

    private static String qualityName(int value) {
        return value <= 0 ? "low" : value == 1 ? "medium" : "high";
    }

    private static String cloudTypeName(int value) {
        return switch (value) {
            case 1 -> "cumulus";
            case 2 -> "stratus";
            case 3 -> "cumulonimbus";
            default -> "auto";
        };
    }

    private static Component withUnit(String unitKey, Component value) {
        return unitKey == null ? value : Component.translatable(unitKey, value);
    }

    private static OptionInstance<Integer> percentOption(String captionKey, FloatSetting setting) {
        int initialStep = Math.clamp(Math.round(setting.value() * 100.0f), 0, 100);
        return new OptionInstance<>(
                captionKey,
                tooltip(captionKey + ".tooltip"),
                (caption, step) -> Options.genericValueLabel(caption,
                        Component.literal(percentLabel(step))),
                new OptionInstance.IntRange(0, 100, true),
                initialStep,
                step -> setting.set(step / 100.0f));
    }

    static String percentLabel(int step) {
        return step + "%";
    }

    private static <T> OptionInstance.TooltipSupplier<T> tooltip(String key) {
        return OptionInstance.cachedConstantTooltip(Component.translatable(key));
    }

    private void saveConfig() {
        try {
            CausticaConfig.save();
            setStatus(Component.translatable("caustica.options.status.saved"));
            CausticaMod.LOGGER.info("Saved Caustica config to {}", CausticaConfig.configPath());
        } catch (RuntimeException e) {
            setStatus(Component.translatable("caustica.options.status.saveFailed"));
            CausticaMod.LOGGER.error("Failed to save Caustica config to {}", CausticaConfig.configPath(), e);
        }
    }

    private void reloadConfig() {
        boolean reloaded;
        try {
            reloaded = CausticaConfig.reload();
        } catch (RuntimeException e) {
            reloaded = false;
            CausticaMod.LOGGER.error("Caustica config reload threw an exception", e);
        }

        Component status = Component.translatable(
                reloaded ? "caustica.options.status.reloaded" : "caustica.options.status.reloadFailed");
        if (reloaded) {
            CausticaMod.LOGGER.info("Caustica settings reloaded from {}", CausticaConfig.configPath());
        } else {
            CausticaMod.LOGGER.warn("Caustica settings reload failed; live values were left unchanged");
        }

        // Rebuilding is the only way to refresh every slider's displayed value from the reloaded settings.
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.gui.setScreen(new CausticaSettingsScreen(lastScreen, options, status));
    }

    private void setStatus(Component status) {
        if (statusWidget != null) {
            statusWidget.setMessage(status);
        }
    }
}
