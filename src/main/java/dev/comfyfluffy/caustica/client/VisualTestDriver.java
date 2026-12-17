package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.SkyEnvironment;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import dev.comfyfluffy.caustica.rt.weather.WeatherState;
import dev.comfyfluffy.caustica.rt.weather.WeatherSystem;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.tags.FluidTags;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Opt-in scene driver for repeatable in-game visual checks. It is dormant unless
 * {@code -Dcaustica.visualTest=<scenario>} is present.
 *
 * <p>Scenarios build deterministic structures, place the camera, drive live
 * {@link CausticaConfig} switches and capture both clean and F3-overlay screenshots
 * (with the Caustica feature and exposure debug lines enabled) into {@code run/screenshots/}.
 * The driver forces a 1920x1080 window and waits for pending screenshot callbacks before
 * stopping the client.
 */
public final class VisualTestDriver {
    private static final String SCENARIO = System.getProperty("caustica.visualTest", "");
    private static final Deque<Step> STEPS = new ArrayDeque<>();
    private static final int CAPTURE_WIDTH = 1920;
    private static final int CAPTURE_HEIGHT = 1080;

    private static boolean initialized;
    private static boolean finished;
    private static int waitTicks;
    private static int screenshotSerial;
    private static int pendingScreenshots;
    private static float restirSpinYawPerTick;
    private static float restirSpinPitchPerTick;
    private static String burstName;
    private static int burstRemaining;
    private static int burstFrame;
    private static int burstStride = 1;
    private static int burstTick;

    private VisualTestDriver() {
    }

    public static boolean enabled() {
        return !SCENARIO.isBlank();
    }

    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(VisualTestDriver::tick);
        CausticaMod.LOGGER.info("Caustica visual test driver enabled: {}", SCENARIO);
    }

    private static void tick(Minecraft client) {
        if (finished) {
            return;
        }
        // Automated runs send no real input; keep the vanilla AFK framerate tracker from throttling
        // captures to 30 FPS so logged frame rates reflect live rendering.
        client.getFramerateLimitTracker().onInputReceived();
        if (client.level == null || client.player == null || client.getConnection() == null) {
            initialized = false;
            waitTicks = 0;
            restirSpinYawPerTick = 0.0f;
            restirSpinPitchPerTick = 0.0f;
            burstName = null;
            burstRemaining = 0;
            return;
        }
        if (RtComposite.enabled() && !RtComposite.INSTANCE.hasFailed()
                && !RtComposite.INSTANCE.isWorldPipelineReady()) {
            return;
        }
        if (restirSpinYawPerTick != 0.0f || restirSpinPitchPerTick != 0.0f) {
            setPlayerRotation(client, client.player.getYRot() + restirSpinYawPerTick,
                    Math.clamp(client.player.getXRot() + restirSpinPitchPerTick, -89.0f, 89.0f));
        }
        if (burstName != null && burstRemaining > 0) {
            if ((burstTick++ % Math.max(burstStride, 1)) == 0) {
                captureBurstFrame(client, burstName, burstFrame++);
                burstRemaining--;
                if (burstRemaining == 0) {
                    CausticaMod.LOGGER.info("visual test burst end {} frames={}", burstName, burstFrame);
                    burstName = null;
                }
            }
        }
        if (!initialized) {
            initialized = true;
            waitTicks = 80;
            if (client.getWindow().getWidth() != CAPTURE_WIDTH
                    || client.getWindow().getHeight() != CAPTURE_HEIGHT) {
                client.getWindow().setWindowed(CAPTURE_WIDTH, CAPTURE_HEIGHT);
            }
            buildScenario(client);
            if (STEPS.isEmpty()) {
                fail(client, "unknown scenario: " + SCENARIO);
            }
            return;
        }
        if (waitTicks > 0) {
            waitTicks--;
            return;
        }
        if (STEPS.isEmpty()) {
            if (pendingScreenshots > 0) {
                return;
            }
            finish(client);
            return;
        }
        Step step = STEPS.poll();
        if (step == null) {
            finish(client);
            return;
        }
        try {
            step.action().run();
            waitTicks = step.delayTicks();
        } catch (Throwable failure) {
            fail(client, failure.toString());
        }
    }

    private static void buildScenario(Minecraft client) {
        switch (SCENARIO) {
            case "dynamic-shadow" -> buildDynamicShadow(client);
            case "dynamic-close" -> buildDynamicClose(client);
            case "underwater-exposure" -> buildUnderwaterExposure(client);
            case "terrain-lod" -> buildTerrainLod(client);
            case "lod-natural" -> buildLodNatural(client);
            case "lod-features" -> buildLodFeatures(client);
            case "lod-cache" -> buildLodCache(client);
            case "lod-octree" -> buildLodOctree(client);
            case "lightning-ab" -> buildLightningAb(client);
            case "wetness-details-ab" -> buildWetnessDetailsAb(client);
            case "wetness-secondary-ab" -> buildWetnessSecondaryAb(client);
            case "underwater-shafts-ab" -> buildUnderwaterShaftsAb(client);
            case "weather-wrap-ab" -> buildWeatherWrapAb(client);
            case "cloud-transition" -> buildCloudTransition(client);
            case "materials-ideas" -> buildMaterialsIdeas(client);
            case "rain" -> buildRain(client);
            case "rain-ab" -> buildRainAb(client);
            case "restir-pool" -> buildRestirPool(client);
            case "restir-fixes" -> buildRestirFixes(client);
            case "restir-gi" -> buildRestirGi(client);
            case "caustics-water" -> buildCausticsWater(client);
            case "lod-night-dynamic" -> buildLodNightDynamic(client);
            case "dynamic-light-quality" -> buildDynamicLightQuality(client);
            case "snow" -> buildSnow(client);
            case "cloud-motion" -> buildCloudMotion(client);
            case "fog-tail" -> buildFogTail(client);
            case "fog-half-res" -> buildFogHalfRes(client);
            case "local-light-cones" -> buildLocalLightCones(client);
            case "perf-fog-clouds" -> buildPerfFogClouds(client);
            case "perf-daily" -> buildPerfDaily(client);
            case "restir-stress" -> buildRestirStress(client);
            case "porosity" -> buildPorosity(client);
            case "accept" -> {
                buildAcceptCave(client);
                buildAcceptForest(client);
                buildAcceptSun(client);
                buildAcceptClouds(client);
                buildAcceptRain(client);
                buildAcceptNether(client);
                buildAcceptEnd(client);
            }
            case "accept-cave" -> buildAcceptCave(client);
            case "accept-forest" -> buildAcceptForest(client);
            case "accept-sun" -> buildAcceptSun(client);
            case "accept-clouds" -> buildAcceptClouds(client);
            case "accept-rain" -> buildAcceptRain(client);
            case "accept-nether" -> buildAcceptNether(client);
            case "accept-end" -> buildAcceptEnd(client);
            case "rain-fixes" -> buildRainFixes(client);
            case "waving-foliage-ab" -> buildWavingFoliageAb(client);
            case "ambient-particles-ab" -> buildAmbientParticlesAb(client);
            case "connected-textures-ab" -> buildConnectedTexturesAb(client);
            case "visual-polish-accept" -> buildVisualPolishAccept(client);
            case "round2-accept" -> buildRound2Accept(client);
            case "round3-accept" -> buildRound3Accept(client);
            case "labpbr-accept" -> buildLabPbrAccept(client);
            case "regression-suite" -> buildRegressionSuite(client);
            default -> {
            }
        }
    }

    private static void prepareOverworld(Minecraft client, String time) {
        command(client, "execute in minecraft:overworld run tp @s 0.5 120.0 0.5 0 0");
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set " + time);
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(true);
            CausticaConfig.Rt.Weather.FOG_BASE_ALTITUDE.set(0);
            CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(1.0f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.SNOW_ENABLED.set(true);
            CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Sky.SUN_SIZE.set(2.5f);
            CausticaConfig.Rt.Sky.SUN_QUALITY.set(1);
            CausticaConfig.Rt.Sky.SUN_CORONA.set(0.65f);
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
    }

    private static void buildAcceptCave(Minecraft client) {
        prepareOverworld(client, "9000");
        command(client, "forceload add -316 -316 -284 -284");
        command(client, "fill -316 118 -316 -284 140 -284 air");
        command(client, "fill -313 120 -313 -287 136 -287 stone");
        command(client, "fill -312 121 -312 -288 135 -288 air");
        // West-facing cave mouth at x=-313, y 122..126, z -302..-300.
        command(client, "fill -313 122 -302 -313 126 -300 air");
        command(client, "setblock -300 130 -300 minecraft:glowstone");
        command(client, "setblock -306 129 -294 minecraft:glowstone");
        command(client, "tp @s -292.5 121.0 -300.5 90 0");
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "cave-opening");
        step(client, 0, () -> CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "cave-opening-shafts-off");
        step(client, 0, () -> CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true));
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(0f));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "cave-opening-fog-occlusion-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(1f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(false);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "cave-opening-cave-dust-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            setFrozenManualEv(-9.2f);
        });
        command(client, "tp @s -303.5 121.0 -300.5 90 0");
        step(client, 100, () -> {
        });
        captureWithDebug(client, "cave-deep");
    }

    private static void buildAcceptForest(Minecraft client) {
        prepareOverworld(client, "2000");
        command(client, "forceload add -364 -284 -324 -244");
        command(client, "fill -364 118 -284 -324 142 -244 air");
        command(client, "fill -364 117 -284 -324 117 -244 grass_block");
        int[][] trees = {
                {-350, -268}, {-340, -264}, {-330, -270},
                {-348, -254}, {-338, -250}, {-328, -256}
        };
        for (int[] tree : trees) {
            int x = tree[0];
            int z = tree[1];
            command(client, String.format("fill %d 118 %d %d 123 %d oak_log", x, z, x, z));
            command(client, String.format("fill %d 122 %d %d 127 %d oak_leaves",
                    x - 3, z - 3, x + 3, z + 3));
        }
        command(client, "tp @s -336.5 118.0 -260.5 -95 -22");
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "forest-canopy");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.012f);
            setFrozenManualEv(-13.4f);
        });
        step(client, 200, () -> {
        });
        captureWithDebug(client, "forest-canopy-dense-fog");
        step(client, 0, () -> CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "forest-canopy-dense-fog-shafts-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(false);
        });
        step(client, 200, () -> {
        });
        captureWithDebug(client, "forest-canopy-dense-fog-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0012f);
        });
        command(client, "tp @s -340.5 118.0 -258.5 -90 5");
        step(client, 120, () -> {
        });
        captureWithDebug(client, "forest-ground");
    }

    private static void buildAcceptSun(Minecraft client) {
        prepareOverworld(client, "500");
        command(client, "forceload add 180 180 220 220");
        command(client, "fill 180 150 180 220 170 220 air");
        command(client, "fill 180 145 180 220 149 220 stone");
        command(client, "tp @s 200.5 150.0 200.5 -90 -4");
        step(client, 160, () -> {
        });
        captureWithDebug(client, "sunrise");
        command(client, "time set 11500");
        command(client, "tp @s 200.5 150.0 200.5 90 -4");
        step(client, 160, () -> {
        });
        captureWithDebug(client, "sunset");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false));
        command(client, "time set 6000");
        command(client, "tp @s 200.5 150.0 200.5 0 -55");
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Sky.SUN_SIZE.set(0.4f);
            CausticaConfig.Rt.Sky.SUN_QUALITY.set(0);
            CausticaConfig.Rt.Sky.SUN_CORONA.set(0.0f);
        });
        step(client, 45, () -> {
        });
        captureWithDebug(client, "sun-noon-legacy");
        step(client, 0, () -> {
            CausticaConfig.Rt.Sky.SUN_SIZE.set(2.5f);
            CausticaConfig.Rt.Sky.SUN_QUALITY.set(1);
            CausticaConfig.Rt.Sky.SUN_CORONA.set(0.65f);
        });
        step(client, 45, () -> {
        });
        captureWithDebug(client, "sun-noon");
        step(client, 0, () -> CausticaConfig.Rt.Sky.SUN_SIZE.set(5.0f));
        step(client, 45, () -> {
        });
        captureWithDebug(client, "sun-noon-large");
        step(client, 0, () -> CausticaConfig.Rt.Sky.SUN_CORONA.set(0.0f));
        step(client, 45, () -> {
        });
        captureWithDebug(client, "sun-noon-large-corona-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Sky.SUN_SIZE.set(2.5f);
            CausticaConfig.Rt.Sky.SUN_CORONA.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
        });
    }

    private static void buildAcceptClouds(Minecraft client) {
        prepareOverworld(client, "3000");
        command(client, "forceload add 136 136 264 264");
        command(client, "fill 140 150 140 260 150 260 stone");
        command(client, "tp @s 200.5 151.0 200.5 0 -30");
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "clouds-cumulus");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TYPE.set(2));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "clouds-stratus");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TYPE.set(3));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0));
        step(client, 60, () -> {
        });
        command(client, "tp @s 200.5 151.0 200.5 0 22");
        step(client, 80, () -> {
        });
        captureWithDebug(client, "clouds-shadow-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0f));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "clouds-shadow-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(0);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "clouds-quality-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(2));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "clouds-quality-high");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(1));
    }

    private static void buildAcceptRain(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -16 119 -16 16 119 16 stone");
        command(client, "fill -16 120 14 16 128 14 stone");
        command(client, "fill -15 120 15 15 127 15 air");
        command(client, "setblock 0 126 10 minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 0.5 0 5");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
        });
        step(client, 200, () -> {
        });
        captureWithDebug(client, "rain-outdoor");
        command(client, "tp @s 0.5 122.0 10.5 180 0");
        step(client, 60, () -> {
        });
        captureWithDebug(client, "rain-sheltered");
    }

    private static void buildVisualPolishAccept(Minecraft client) {
        // 1. Noon clear sky + held iron sword (sunlit hand, crisp clouds, no sky banding)
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -16 119 -16 16 119 16 stone");
        command(client, "fill -16 120 -16 16 132 16 air");
        command(client, "fill -16 120 14 16 128 14 stone");
        command(client, "fill -6 120 -4 -4 124 -4 oak_leaves");
        command(client, "setblock 0 120 6 minecraft:iron_block");
        command(client, "setblock 2 120 6 minecraft:gold_block");
        command(client, "item replace entity @s weapon.mainhand with minecraft:iron_sword");
        command(client, "tp @s 0.5 120.0 -2.5 0 -10");
        step(client, 100, () -> {
            if (client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 10, () -> {
            logState(client, "noon-hand");
            capture(client, "noon-hand");
        });

        // 2. Low-sun storm (~5 deg sun elevation + full storm + dense clouds & fog)
        command(client, "time set 11850");
        command(client, "tp @s 0.5 120.0 -2.5 90 -6");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(1.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0022f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
        });
        step(client, 120, () -> {
            logState(client, "low-sun-storm");
            capture(client, "low-sun-storm");
        });

        // 3. Rainy night puddles + static emitters + held torch
        command(client, "time set 18000");
        command(client, "setblock -3 120 5 minecraft:lantern");
        command(client, "setblock 3 120 5 minecraft:soul_lantern");
        command(client, "setblock 0 126 10 minecraft:glowstone");
        command(client, "item replace entity @s weapon.mainhand with minecraft:torch");
        command(client, "tp @s 0.5 120.0 -3.5 0 14");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0005f);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.60f);
        });
        step(client, 140, () -> {
            logState(client, "rain-night-puddles");
            capture(client, "rain-night-puddles");
        });

        // 4. Underwater caustics + submerged hand
        command(client, "time set 6000");
        command(client, "forceload add 148 -16 180 16");
        command(client, "fill 156 118 -4 172 118 12 stone");
        command(client, "fill 157 119 -3 171 119 11 smooth_quartz");
        command(client, "fill 156 119 -4 172 124 -4 stone");
        command(client, "fill 156 119 12 172 124 12 stone");
        command(client, "fill 156 119 -4 156 124 12 stone");
        command(client, "fill 172 119 -4 172 124 12 stone");
        command(client, "fill 157 120 -3 171 123 11 water");
        command(client, "fill 157 124 -3 171 124 11 air");
        command(client, "item replace entity @s weapon.mainhand with minecraft:iron_sword");
        command(client, "tp @s 164.5 120.5 8.5 180 24");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
        });
        step(client, 100, () -> {
            logState(client, "underwater-caustics");
            capture(client, "underwater-caustics");
        });

        // 5 & 6. Enclosed dark room: held torch & held glowstone (HDR bloom + scene-lit hand)
        command(client, "time set 18000");
        command(client, "fill -6 119 -28 6 126 -16 oak_planks");
        command(client, "fill -5 120 -27 5 125 -17 air");
        command(client, "tp @s 0.5 120.0 -22.0 0 5");
        command(client, "item replace entity @s weapon.mainhand with minecraft:torch");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 10, () -> {
            CausticaConfig.Rt.Composite.WATER_WAVES.set(false);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
        });
        step(client, 100, () -> {
            logState(client, "indoor-held-torch");
            capture(client, "indoor-held-torch");
        });
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        step(client, 80, () -> {
            logState(client, "indoor-held-glowstone");
            capture(client, "indoor-held-glowstone");
        });
    }

    private static void buildRound2Accept(Minecraft client) {
        // 1 & 2. Enclosed oak cabin at night with offhand glowstone: still haze/black-level + fast spin disocclusion.
        prepareOverworld(client, "18000");
        command(client, "forceload add -32 -48 32 32");
        command(client, "fill -6 119 -28 6 126 -16 oak_planks");
        command(client, "fill -5 120 -27 5 125 -17 air");
        command(client, "setblock -4 124 -18 minecraft:lantern");
        command(client, "tp @s 0.5 120.0 -22.0 0 4");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.defaultValue());
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(true);
        });
        step(client, 100, () -> {
            logState(client, "cabin-glowstone-still");
            capture(client, "cabin-glowstone-still");
        });
        step(client, 20, () -> restirSpinYawPerTick = 12.0f);
        step(client, 2, () -> {
            logState(client, "cabin-spin-disocclusion");
            capture(client, "cabin-spin-disocclusion");
            restirSpinYawPerTick = 0.0f;
        });

        // 3. Flat stone wall lit by cyan soul_lantern + orange lantern + top glowstone (ReSTIR DI blotches & Mach bands).
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "fill -16 119 -8 16 119 14 stone");
        command(client, "fill -16 120 -8 16 132 14 air");
        command(client, "fill -16 120 10 16 130 10 smooth_stone");
        command(client, "setblock -4 121 9 minecraft:soul_lantern");
        command(client, "setblock 4 121 9 minecraft:lantern");
        command(client, "setblock 0 128 9 minecraft:glowstone");
        command(client, "setblock -8 124 9 minecraft:glowstone");
        command(client, "tp @s 0.5 122.0 1.5 0 -4");
        step(client, 100, () -> {
            logState(client, "stone-wall-restir-mix");
            capture(client, "stone-wall-restir-mix");
        });

        // 4. Outdoor foggy sky elevation with low cloud deck and mid-distance cherry grove / LOD horizon.
        command(client, "time set 3000");
        command(client, "fill -24 119 -8 24 119 48 grass_block");
        command(client, "fill -24 120 -8 24 134 20 air");
        command(client, "fill -24 120 21 24 134 48 air");
        command(client, "fill -12 120 26 -12 124 26 cherry_log");
        command(client, "fill -14 124 24 -10 127 28 cherry_leaves");
        command(client, "fill 12 120 30 12 124 30 cherry_log");
        command(client, "fill 10 124 28 14 127 32 cherry_leaves");
        command(client, "setblock -11 120 25 minecraft:lantern");
        command(client, "setblock 11 120 29 minecraft:lantern");
        command(client, "tp @s 0.5 120.5 0.5 0 -11");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.35f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0020f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
        });
        step(client, 100, () -> {
            logState(client, "fog-horizon-band");
            capture(client, "fog-horizon-band");
        });

        // 5. Heavy rain over flat ground (near vacuum, horizontal depth cutoff, streak quality).
        command(client, "time set 11000");
        command(client, "tp @s 0.5 120.5 0.5 0 16");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0005f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
        });
        step(client, 100, () -> {
            logState(client, "rain-near-ground");
            capture(client, "rain-near-ground");
        });

        // 6. Night snowfall with offhand glowstone looking up at snowy sky.
        command(client, "time set 18000");
        command(client, "fillbiome -24 110 -16 24 140 48 minecraft:snowy_plains");
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        command(client, "tp @s 0.5 120.5 0.5 0 -8");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.SNOW_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0004f);
        });
        step(client, 100, () -> {
            logState(client, "snow-night-glowstone");
            capture(client, "snow-night-glowstone");
        });

        // 7. Held light first-person self-shadow check on enclosed stone floor/wall.
        command(client, "fillbiome -24 110 -16 24 140 48 minecraft:plains");
        command(client, "fill -6 119 -28 6 126 -16 smooth_stone");
        command(client, "fill -5 120 -27 5 125 -17 air");
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "tp @s 0.5 120.0 -22.0 0 65");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
        });
        step(client, 100, () -> {
            logState(client, "held-self-shadow");
            capture(client, "held-self-shadow");
        });
    }

    private static void buildRound3Accept(Minecraft client) {
        // 1-3. Large heterochromatic emitters (6x6 lava pool + 2x6 glowstone pillar + 2x6 sea lantern
        // pillar) illuminating a stone wall behind a foreground dirt mound, plus exposure false-color
        // and a close-up of the lava pool.
        prepareOverworld(client, "18000");
        command(client, "forceload add -32 -48 32 48");
        command(client, "kill @e[type=minecraft:zombie]");
        command(client, "fillbiome -12 116 12 12 128 36 minecraft:plains");
        command(client, "fill -16 118 -8 16 119 16 stone");
        command(client, "fill -16 120 -8 16 132 16 air");
        command(client, "fill -16 120 11 16 130 11 smooth_stone");
        // 6x6 lava pool recessed into the floor.
        command(client, "fill -10 119 3 -5 119 8 lava");
        // 2x6 glowstone pillar and 2x6 sea lantern pillar.
        command(client, "fill -1 120 7 0 125 8 glowstone");
        command(client, "fill 5 120 7 6 125 8 sea_lantern");
        // Foreground dirt mound casting real shadows onto the stone wall.
        command(client, "fill -3 120 4 2 121 5 dirt");
        command(client, "tp @s 0.5 122.0 -1.5 0 6");
        step(client, 10, () -> {
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(
                    CausticaConfig.Rt.Lights.RIS_CANDIDATES.defaultValue());
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS.set(
                    CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS.defaultValue());
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.defaultValue());
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        step(client, 100, () -> {
            logState(client, "emissive-wall-mix");
            capture(client, "emissive-wall-mix");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(8));
        step(client, 20, () -> {
            logState(client, "emissive-wall-falsecolor");
            capture(client, "emissive-wall-falsecolor");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });
        command(client, "tp @s -7.5 121.0 1.5 0 42");
        step(client, 90, () -> {
            logState(client, "lava-pool-closeup");
            capture(client, "lava-pool-closeup");
        });

        // 4-6. Night rain (level + angled) near lanterns/emitters and night snow sky with offhand glowstone.
        command(client, "tp @s 0.5 121.0 -3.5 12 -6");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0004f);
        });
        step(client, 90, () -> {
            logState(client, "rain-night-level");
            capture(client, "rain-night-level");
        });
        command(client, "tp @s -4.5 121.5 -2.5 -24 -26");
        step(client, 70, () -> {
            logState(client, "rain-night-angled");
            capture(client, "rain-night-angled");
        });
        // Prepare the water basin and dry shore before the night rain/snow sky shots so the camera
        // stands reliably on solid ground overlooking the pool.
        command(client, "fill -20 115 16 20 119 42 stone");
        command(client, "fill -20 120 16 20 132 42 air");
        command(client, "fill -20 119 16 20 119 20 grass_block");
        command(client, "fill -16 116 21 16 119 40 water");
        command(client, "fill -16 115 21 16 115 40 sand");
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 18.5 0 -22");
        step(client, 70, () -> {
            logState(client, "rain-night-glowstone-sky");
            capture(client, "rain-night-glowstone-sky");
        });
        command(client, "fillbiome -12 116 12 12 128 36 minecraft:snowy_plains");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.SNOW_ENABLED.set(true);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
        });
        step(client, 90, () -> {
            logState(client, "snow-night-sky");
            capture(client, "snow-night-sky");
        });

        // 8-10. Night water basin: dark shore, submerged underwater, and waterline near-plane check.
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "fillbiome -12 116 12 12 128 36 minecraft:plains");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.defaultValue());
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
        });
        command(client, "tp @s 0.5 120.2 18.5 0 14");
        step(client, 100, () -> {
            logState(client, "night-water-shore");
            capture(client, "night-water-shore");
        });
        command(client, "tp @s 0.5 117.0 26.5 0 4");
        step(client, 100, () -> {
            logState(client, "night-water-underwater");
            capture(client, "night-water-underwater");
        });
        // Eye height is +1.62 -> feet at 118.28 puts eye at 119.90, ~0.01 blocks above the 119.889
        // water surface. Spectator mode keeps the camera locked with zero water drift.
        command(client, "gamemode spectator");
        command(client, "tp @s 0.5 118.28 24.5 0 10");
        step(client, 90, () -> {
            logState(client, "night-water-halfline");
            capture(client, "night-water-halfline");
        });
        command(client, "gamemode creative");

        // 10. Daylight close-up of zombie + third-person player skin sharpness.
        command(client, "time set 3000");
        command(client, "fill -8 119 -12 8 119 -2 grass_block");
        command(client, "fill -8 120 -12 8 128 -2 air");
        command(client, "summon minecraft:zombie 1.5 120.0 -5.8 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b,Rotation:[165f,0f]}");
        command(client, "tp @s 0.2 120.0 -8.2 -12 6");
        step(client, 10, () -> client.options.setCameraType(CameraType.THIRD_PERSON_BACK));
        step(client, 90, () -> {
            logState(client, "zombie-player-closeup");
            capture(client, "zombie-player-closeup");
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        command(client, "kill @e[type=minecraft:zombie]");

        // 11. Floating stone platform vertical side & underside in heavy rain (High wetness detail).
        command(client, "time set 6000");
        command(client, "fill -10 119 -14 10 119 2 stone");
        command(client, "fill -10 120 -14 10 130 2 air");
        command(client, "fill -3 123 -6 3 125 -2 smooth_stone");
        command(client, "tp @s 0.5 121.0 -11.5 0 -10");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0003f);
        });
        step(client, 100, () -> {
            logState(client, "floating-stone-ledge-rain");
            capture(client, "floating-stone-ledge-rain");
        });

        // 12 & 13. Enclosed smooth-stone room at night:
        //   (12) Held glowstone looking down -> NO giant false triangular self-shadow.
        //   (13) Back to placed static lantern -> real first-person player torso shadow on floor/wall.
        command(client, "time set 18000");
        command(client, "fill -6 119 -28 6 126 -16 smooth_stone");
        command(client, "fill -5 120 -27 5 125 -17 air");
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "tp @s 0.5 120.0 -22.0 0 62");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        step(client, 100, () -> {
            logState(client, "held-glowstone-lookdown");
            capture(client, "held-glowstone-lookdown");
        });

        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "setblock 0 121 -25 minecraft:lantern");
        command(client, "tp @s 0.5 120.0 -22.2 0 32");
        step(client, 100, () -> {
            logState(client, "placed-lantern-player-shadow");
            capture(client, "placed-lantern-player-shadow");
        });
    }

    private static void buildLabPbrAccept(Minecraft client) {
        // LabPBR (_n / _s) acceptance wall facing -X (West) under oblique afternoon sunlight
        // (time 9500) so raised top bevels face the sun (+Y / -X) and bottom bevels face away.
        prepareOverworld(client, "9500");
        command(client, "forceload add -16 -16 16 16");
        command(client, "kill @e[type=minecraft:zombie]");
        command(client, "fillbiome -12 116 -12 12 128 12 minecraft:plains");
        command(client, "fill -10 118 -12 12 119 12 stone");
        command(client, "fill -10 120 -12 12 132 12 air");
        // Wet-testable LabPBR floor in front of the wall.
        command(client, "fill -6 119 -10 6 119 0 stone_bricks");
        command(client, "fill -6 119 1 6 119 10 cobblestone");
        // Backing wall behind the glass bay so transmission and reflections are clear.
        command(client, "fill 9 120 6 9 125 9 stone_bricks");
        // Six material panels along x = 6, z = -8..9 (each 3 blocks wide, 6 blocks tall):
        //   z = -8..-6: stone_bricks
        //   z = -5..-3: cobblestone
        //   z = -2..0:  oak_planks
        //   z =  1..3:  gold_block (bottom) + iron_block (top)
        //   z =  4..6:  copper_block (bottom) + bricks (top)
        //   z =  7..9:  glass (bottom) + light_blue_stained_glass (top)
        command(client, "fill 6 120 -8 6 125 -6 stone_bricks");
        command(client, "fill 6 120 -5 6 125 -3 cobblestone");
        command(client, "fill 6 120 -2 6 125 0 oak_planks");
        command(client, "fill 6 120 1 6 122 3 gold_block");
        command(client, "fill 6 123 1 6 125 3 iron_block");
        command(client, "fill 6 120 4 6 122 6 copper_block");
        command(client, "fill 6 123 4 6 125 6 bricks");
        command(client, "fill 6 120 7 6 122 9 glass");
        command(client, "fill 6 123 7 6 125 9 light_blue_stained_glass");

        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Materials.PARALLAX_ENABLED.set(true);
            CausticaConfig.Rt.Materials.PARALLAX_QUALITY.set(1);
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });

        // 1. Oblique grazing view across all panels + LabPBR floor (dry).
        command(client, "tp @s -1.5 120.5 -7.5 -42 4");
        step(client, 100, () -> {
            logState(client, "oblique-dry");
            capture(client, "oblique-dry");
        });

        // 2. Close-up on stone_bricks, cobblestone, and oak_planks (dry).
        command(client, "tp @s 3.2 120.8 -3.2 -86 0");
        step(client, 90, () -> {
            logState(client, "closeup-stone-wood-dry");
            capture(client, "closeup-stone-wood-dry");
        });

        // 3. Close-up on gold, iron, copper, bricks, and glass (dry) + LabPBR debug guide views
        //    (Normals=1, Roughness=4, Specular reflectance=6).
        command(client, "tp @s 2.4 120.8 4.8 -88 -2");
        step(client, 90, () -> {
            logState(client, "closeup-metal-glass-dry");
            capture(client, "closeup-metal-glass-dry");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(1));
        step(client, 15, () -> {
            logState(client, "debug-normals-dry");
            capture(client, "debug-normals-dry");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(4));
        step(client, 15, () -> {
            logState(client, "debug-roughness-dry");
            capture(client, "debug-roughness-dry");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(6));
        step(client, 15, () -> {
            logState(client, "debug-specular-dry");
            capture(client, "debug-specular-dry");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });

        // 4. Same oblique grazing view in heavy rain (wet walls + puddles on LabPBR floor)
        //    plus wet Roughness=4 and Specular reflectance=6 debug views.
        command(client, "tp @s -1.5 120.5 -7.5 -42 4");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
        });
        step(client, 110, () -> {
            logState(client, "oblique-rain-wet");
            capture(client, "oblique-rain-wet");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(4));
        step(client, 15, () -> {
            logState(client, "debug-roughness-wet");
            capture(client, "debug-roughness-wet");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(6));
        step(client, 15, () -> {
            logState(client, "debug-specular-wet");
            capture(client, "debug-specular-wet");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });

        // 5. Same close-up on stone_bricks, cobblestone, and oak_planks in rain-wet state.
        command(client, "tp @s 3.2 120.8 -3.2 -86 0");
        step(client, 90, () -> {
            logState(client, "closeup-stone-wood-wet");
            capture(client, "closeup-stone-wood-wet");
        });
    }

    private static void buildRegressionSuite(Minecraft client) {
        // Consolidated visual regression suite covering every historical regression class plus
        // diagnostic captures (exposure false-color, DLSS-RR-off raw, and 2-frame temporal pairs).
        // Pair with tools/visual_regression.py for automated metrics, diff heatmaps, and verdicts.
        prepareOverworld(client, "18000");
        command(client, "forceload add -32 -48 32 48");
        command(client, "kill @e[type=minecraft:zombie]");
        command(client, "fillbiome -12 116 -12 12 128 36 minecraft:plains");

        // 1. Large heterochromatic emitters (6x6 lava + 2x6 glowstone + 2x6 sea lantern) on stone
        //    wall behind a foreground dirt mound, plus 2-frame static diff, false-color, DLSS-RR off,
        //    and lava close-up.
        command(client, "fill -16 118 -8 16 119 16 stone");
        command(client, "fill -16 120 -8 16 132 16 air");
        command(client, "fill -16 120 11 16 130 11 smooth_stone");
        command(client, "fill -10 119 3 -5 119 8 lava");
        command(client, "fill -1 120 7 0 125 8 glowstone");
        command(client, "fill 5 120 7 6 125 8 sea_lantern");
        command(client, "fill -3 120 4 2 121 5 dirt");
        command(client, "tp @s 0.5 122.0 -1.5 0 6");
        step(client, 10, () -> {
            CausticaConfig.Rt.DlssRr.ENABLED.set(true);
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(
                    CausticaConfig.Rt.Lights.RIS_CANDIDATES.defaultValue());
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS.set(
                    CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS.defaultValue());
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.defaultValue());
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        step(client, 100, () -> {
            logState(client, "emissive-wall-t0");
            capture(client, "emissive-wall-t0");
        });
        step(client, 10, () -> {
            logState(client, "emissive-wall-t1");
            capture(client, "emissive-wall-t1");
            startBurst("emissive-static-flicker", 12, 1);
        });
        step(client, 14, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(8));
        step(client, 15, () -> {
            logState(client, "emissive-wall-falsecolor");
            capture(client, "emissive-wall-falsecolor");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
            CausticaConfig.Rt.DlssRr.ENABLED.set(false);
        });
        step(client, 35, () -> {
            logState(client, "emissive-wall-norr");
            capture(client, "emissive-wall-norr");
            CausticaConfig.Rt.DlssRr.ENABLED.set(true);
        });
        command(client, "tp @s -7.5 121.0 1.5 0 42");
        step(client, 90, () -> {
            logState(client, "lava-closeup");
            capture(client, "lava-closeup");
        });

        // 2. Enclosed oak-planks cabin at night: held glowstone still (2-frame diff + false-color),
        //    rapid camera spin disocclusion, held-light look-down (no false self-shadow), and back
        //    to placed lantern (real first-person player torso shadow).
        command(client, "fill -6 119 -28 6 126 -16 oak_planks");
        command(client, "fill -5 120 -27 5 125 -17 air");
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "tp @s 0.5 120.0 -22.0 0 8");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        step(client, 100, () -> {
            logState(client, "cabin-held-still-t0");
            capture(client, "cabin-held-still-t0");
        });
        step(client, 10, () -> {
            logState(client, "cabin-held-still-t1");
            capture(client, "cabin-held-still-t1");
            startBurst("cabin-static-firefly", 12, 1);
        });
        step(client, 14, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(8));
        step(client, 15, () -> {
            logState(client, "cabin-held-falsecolor");
            capture(client, "cabin-held-falsecolor");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });
        step(client, 15, () -> restirSpinYawPerTick = 12.0f);
        step(client, 3, () -> {
            logState(client, "cabin-held-spin");
            capture(client, "cabin-held-spin");
            restirSpinYawPerTick = 0.0f;
        });
        command(client, "tp @s 0.5 120.0 -22.0 0 62");
        step(client, 80, () -> {
            logState(client, "cabin-held-lookdown");
            capture(client, "cabin-held-lookdown");
        });
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "setblock 0 121 -25 minecraft:lantern");
        command(client, "tp @s 0.5 120.0 -22.2 0 32");
        step(client, 90, () -> {
            logState(client, "cabin-placed-lantern-shadow");
            capture(client, "cabin-placed-lantern-shadow");
        });

        // 3. Rain night multi-angle (level 2-frame diff, angled, offhand glowstone sky) + daylight
        //    floating smooth-stone ledge vertical side wetness & puddle reflection.
        command(client, "fill -20 115 16 20 119 42 stone");
        command(client, "fill -20 120 16 20 132 42 air");
        command(client, "fill -20 119 16 20 119 20 grass_block");
        command(client, "fill -16 116 21 16 119 40 water");
        command(client, "fill -16 115 21 16 115 40 sand");
        command(client, "tp @s 0.5 121.0 -3.5 12 -6");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0004f);
        });
        step(client, 90, () -> {
            logState(client, "rain-night-level-t0");
            capture(client, "rain-night-level-t0");
        });
        step(client, 6, () -> {
            logState(client, "rain-night-level-t1");
            capture(client, "rain-night-level-t1");
        });
        command(client, "tp @s -4.5 121.5 -2.5 -24 -26");
        step(client, 70, () -> {
            logState(client, "rain-night-angled");
            capture(client, "rain-night-angled");
        });
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 18.5 0 -22");
        step(client, 70, () -> {
            logState(client, "rain-night-sky");
            capture(client, "rain-night-sky");
        });
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "time set 6000");
        command(client, "fill -10 119 -14 10 119 2 stone");
        command(client, "fill -10 120 -14 10 130 2 air");
        command(client, "fill -3 123 -6 3 125 -2 smooth_stone");
        command(client, "tp @s 0.5 121.0 -11.5 0 -10");
        step(client, 90, () -> {
            logState(client, "floating-stone-ledge-rain");
            capture(client, "floating-stone-ledge-rain");
        });

        // 4. Night water shore, submerged night underwater (+ false-color), drift-free half-waterline,
        //    and daylight underwater caustics.
        command(client, "time set 18000");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
        });
        command(client, "tp @s 0.5 120.2 18.5 0 14");
        step(client, 90, () -> {
            logState(client, "night-water-shore");
            capture(client, "night-water-shore");
        });
        command(client, "tp @s 0.5 117.0 26.5 0 4");
        step(client, 90, () -> {
            logState(client, "night-water-underwater");
            capture(client, "night-water-underwater");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(8));
        step(client, 15, () -> {
            logState(client, "night-water-underwater-falsecolor");
            capture(client, "night-water-underwater-falsecolor");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });
        command(client, "gamemode spectator");
        command(client, "tp @s 0.5 118.28 24.5 0 10");
        step(client, 80, () -> {
            logState(client, "night-water-halfline");
            capture(client, "night-water-halfline");
        });
        command(client, "time set 4500");
        command(client, "tp @s 0.5 117.2 27.5 0 28");
        step(client, 80, () -> {
            logState(client, "day-underwater-caustics");
            capture(client, "day-underwater-caustics");
        });
        command(client, "gamemode creative");

        // 5. Daylight close-up of zombie + third-person player skin sharpness.
        command(client, "time set 3000");
        command(client, "fill -8 119 -12 8 119 -2 grass_block");
        command(client, "fill -8 120 -12 8 128 -2 air");
        command(client, "summon minecraft:zombie 1.5 120.0 -5.8 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b,Rotation:[165f,0f]}");
        command(client, "tp @s 0.2 120.0 -8.2 -12 6");
        step(client, 10, () -> client.options.setCameraType(CameraType.THIRD_PERSON_BACK));
        step(client, 90, () -> {
            logState(client, "zombie-player-closeup");
            capture(client, "zombie-player-closeup");
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        command(client, "kill @e[type=minecraft:zombie]");

        buildRegressionSuiteExtremes(client);
    }

    /**
     * Extreme-boundary extension of {@code regression-suite}. Every shot name is a unique suffix so
     * {@code tools/visual_regression.py} can locate it by {@code *-<name>.png} without colliding with
     * the core shots above.
     */
    private static void buildRegressionSuiteExtremes(Minecraft client) {
        command(client, "difficulty peaceful");
        command(client, "kill @e[type=!minecraft:player]");
        command(client, "forceload add 32 -48 72 0");
        command(client, "forceload add -32 40 72 84");
        command(client, "fillbiome 20 116 -40 72 134 84 minecraft:plains");
        command(client, "fillbiome -20 116 40 20 134 84 minecraft:plains");

        // 6. 2x2 narrow skylight in a sealed stone room (1-block-thick ceiling so the oblique
        //    morning sun enters at full 2-block width), viewed side-on facing north.
        command(client, "time set 2500");
        command(client, "fill 34 119 -44 50 132 -28 air");
        command(client, "fill 34 119 -44 50 131 -28 stone");
        command(client, "fill 35 120 -43 49 130 -29 air");
        command(client, "fill 42 131 -37 43 131 -36 air");
        command(client, "tp @s 42.5 120.0 -30.5 180 -30");
        step(client, 10, () -> {
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(CausticaConfig.Rt.Weather.FOG_DENSITY.defaultValue());
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.defaultValue());
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true);
            client.options.setCameraType(CameraType.FIRST_PERSON);
        });
        step(client, 90, () -> {
            logState(client, "skylight-oblique-godrays");
            capture(client, "skylight-oblique-godrays");
            startBurst("skylight-godrays-pan", 16, 1);
            restirSpinYawPerTick = 0.80f;
        });
        step(client, 18, () -> {
            restirSpinYawPerTick = 0.0f;
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false);
        });
        command(client, "tp @s 42.5 120.0 -30.5 180 -30");
        step(client, 45, () -> {
            logState(client, "skylight-godrays-off");
            capture(client, "skylight-godrays-off");
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
        });

        // 7. Indoor placed glowstone + hanging lantern close halo inside the sealed cabin, with a
        //    local-light-cones-off reference for the volumetric halo shape.
        command(client, "setblock 3 120 -24 oak_planks");
        command(client, "setblock 3 121 -24 minecraft:glowstone");
        command(client, "setblock -3 125 -24 oak_planks");
        command(client, "setblock -3 124 -24 minecraft:lantern[hanging=true]");
        command(client, "tp @s 0.5 120.0 -18.2 190 -6");
        step(client, 90, () -> {
            logState(client, "lantern-close-halo");
            capture(client, "lantern-close-halo");
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(false);
        });
        step(client, 45, () -> {
            logState(client, "lantern-close-halo-cones-off");
            capture(client, "lantern-close-halo-cones-off");
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true);
        });

        // 8. Outdoor low-sun shafts through 2-block building gaps under a leaf canopy.
        command(client, "time set 900");
        command(client, "fill 38 119 -40 70 119 -8 grass_block");
        command(client, "fill 38 120 -40 70 134 -8 air");
        command(client, "fill 57 120 -36 58 131 -12 stone_bricks");
        command(client, "fill 57 120 -30 58 128 -29 air");
        command(client, "fill 57 120 -24 58 128 -23 air");
        command(client, "fill 57 120 -18 58 128 -17 air");
        command(client, "fill 51 125 -32 55 129 -14 oak_leaves");
        command(client, "fill 53 120 -24 53 125 -24 oak_log");
        command(client, "tp @s 44.5 120.5 -24.0 -90 -8");
        step(client, 10, () -> CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0025f));
        step(client, 90, () -> {
            logState(client, "outdoor-gap-godrays");
            capture(client, "outdoor-gap-godrays");
        });

        // 9. Wide rapid mouse-whip disocclusion across the bright canopy/gap scene, followed by
        //    a short static window so frame-by-frame burst analysis traces temporal recovery.
        step(client, 2, () -> {
            startBurst("mouse-whip-recovery", 18, 1);
            restirSpinYawPerTick = 35.0f;
        });
        step(client, 4, () -> {
            logState(client, "mouse-whip-disocclusion");
            capture(client, "mouse-whip-disocclusion");
            restirSpinYawPerTick = 0.0f;
        });
        step(client, 16, () -> {
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(CausticaConfig.Rt.Weather.FOG_DENSITY.defaultValue());
        });

        // 10. Daytime rain seen from under a dirt overhang: level and slightly upward views at
        //     micro-shifted eye positions near the overhang lip, where streak column occlusion can
        //     wipe whole bands or collapse streaks into a dot lattice.
        command(client, "time set 6000");
        command(client, "fill -16 119 44 16 119 76 grass_block");
        command(client, "fill -16 120 44 16 134 76 air");
        command(client, "fill -6 123 46 6 124 54 dirt");
        command(client, "fill -6 120 46 6 122 46 dirt");
        command(client, "fill -6 120 47 -6 122 52 dirt");
        command(client, "fill 6 120 47 6 122 52 dirt");
        // Smooth matte backdrop wall 16 blocks beyond the lip occludes the far streak band's depth
        // without adding mortar-line texture behind the rain streaks.
        command(client, "fill -18 120 70 18 128 70 gray_concrete");
        step(client, 10, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0004f);
        });
        command(client, "tp @s 0.5 120.0 52.6 0 0");
        step(client, 80, () -> {
            logState(client, "overhang-rain-level-a");
            capture(client, "overhang-rain-level-a");
        });
        command(client, "tp @s 0.8 120.0 53.4 3 1");
        step(client, 40, () -> {
            logState(client, "overhang-rain-level-b");
            capture(client, "overhang-rain-level-b");
        });
        // Deep under the overhang (~7 blocks back from the lip): the near and mid streak bands are
        // sheltered, so only the far band can carry the whole rain screen.
        command(client, "tp @s 0.5 120.0 48.0 0 -2");
        step(client, 40, () -> {
            logState(client, "overhang-rain-deep");
            capture(client, "overhang-rain-deep");
        });
        command(client, "tp @s 0.5 120.0 52.5 -2 -10");
        step(client, 40, () -> {
            logState(client, "overhang-rain-up-a");
            capture(client, "overhang-rain-up-a");
        });
        command(client, "tp @s 0.2 120.0 52.8 4 -18");
        step(client, 40, () -> {
            logState(client, "overhang-rain-up-b");
            capture(client, "overhang-rain-up-b");
        });
        // Continuous micro-tilt and slow yaw pan under the overhang lip to expose any transient
        // full-screen rain wipeout or dot-matrix pop between discrete angles.
        command(client, "tp @s 0.5 120.0 52.4 -6 -14");
        step(client, 10, () -> {
            startBurst("overhang-rain-sweep", 20, 1);
            restirSpinYawPerTick = 0.35f;
            restirSpinPitchPerTick = 0.85f;
        });
        step(client, 22, () -> {
            restirSpinYawPerTick = 0.0f;
            restirSpinPitchPerTick = 0.0f;
        });

        // 11. Tight 45-degree grazing view into the overhang's inner wall corner.
        command(client, "tp @s 2.5 120.0 49.5 -125 -18");
        step(client, 50, () -> {
            logState(client, "corner-grazing-45");
            capture(client, "corner-grazing-45");
        });

        // 12. Elevated overlook of a floating platform's rain footprint over wet terrain, lit and
        //     DEBUG_VIEW=6 specular reflectance (wetness F0 boundary).
        command(client, "fill 20 119 44 56 119 80 stone");
        command(client, "fill 20 120 44 56 134 80 air");
        command(client, "fill 24 119 48 52 119 76 grass_block");
        command(client, "fill 30 119 54 46 119 70 stone_bricks");
        command(client, "fill 32 127 56 44 128 68 smooth_stone");
        command(client, "tp @s 25.0 125.8 49.0 -45 24");
        step(client, 80, () -> {
            logState(client, "overlook-platform-lit");
            capture(client, "overlook-platform-lit");
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(6));
        step(client, 15, () -> {
            logState(client, "overlook-platform-dv6");
            capture(client, "overlook-platform-dv6");
            CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0);
        });

        // 13. High panoramic rain view across terrain toward the rain heightmap's +/-128 block
        //     coverage boundary, where wetness must not show a seam.
        command(client, "tp @s 0.5 150.0 40.5 0 14");
        step(client, 90, () -> {
            logState(client, "rain-heightmap-edge");
            capture(client, "rain-heightmap-edge");
        });

        // 14. Drift-free half-waterline look-down and look-up over the shore pool (spectator).
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0002f);
        });
        command(client, "gamemode spectator");
        command(client, "tp @s 0.5 118.28 30.5 0 62");
        step(client, 70, () -> {
            logState(client, "halfline-lookdown");
            capture(client, "halfline-lookdown");
        });
        command(client, "tp @s 0.5 118.0 30.5 0 -32");
        step(client, 60, () -> {
            logState(client, "halfline-lookup");
            capture(client, "halfline-lookup");
        });
        command(client, "gamemode creative");

        // 15. Ultra-dark sealed cabin to bright sunrise exposure transition: adapt in the dark,
        //     then step outside facing the rising sun and capture mid-adaptation and settled.
        command(client, "setblock 3 121 -24 air");
        command(client, "setblock -3 124 -24 air");
        command(client, "setblock 0 121 -25 air");
        command(client, "time set 23300");
        command(client, "tp @s 0.5 120.0 -22.0 90 0");
        step(client, 100, () -> {
            logState(client, "sunrise-transition-dark");
            startBurst("sunrise-exposure-sweep", 20, 2);
        });
        command(client, "tp @s 40.5 120.5 -10.5 -90 -6");
        step(client, 8, () -> {
            logState(client, "sunrise-transition-early");
            capture(client, "sunrise-transition-early");
        });
        step(client, 90, () -> {
            logState(client, "sunrise-transition-settled");
            capture(client, "sunrise-transition-settled");
        });
        step(client, 1, () -> CausticaConfig.Rt.Weather.FOG_DENSITY.set(
                CausticaConfig.Rt.Weather.FOG_DENSITY.defaultValue()));
    }

    private static void buildAcceptNether(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
        });
        command(client, "execute in minecraft:the_nether run forceload add -16 -16 16 16");
        command(client, "execute in minecraft:the_nether run fill -12 159 -12 12 159 12 stone");
        command(client, "execute in minecraft:the_nether run fill -6 160 -6 6 168 6 air");
        command(client, "execute in minecraft:the_nether run tp @s 0.5 160.0 0.5 0 -6");
        step(client, 160, () -> {
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 40, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "nether-before");
        step(client, 0, () -> CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "nether");
    }

    private static void buildAcceptEnd(Minecraft client) {
        command(client, "execute in minecraft:the_end run forceload add -16 -16 16 16");
        command(client, "execute in minecraft:the_end run tp @s 0.5 96.0 0.5 0 8");
        step(client, 180, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "end-before");
        step(client, 0, () -> CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "end");
    }

    private static void buildDynamicShadow(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "forceload add -224 -224 -212 -212");
        command(client, "fill -224 120 -224 -212 126 -212 stone");
        command(client, "fill -223 121 -223 -213 125 -213 air");
        command(client, "fill -222 121 -218 -222 123 -218 stone");
        command(client, "tp @s -222.4 121.0 -221.5 0 0");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:glowstone");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            if (client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 40, () -> {
            logState(client, "offhand-near-wall");
            capture(client, "dynamic-shadow-offhand-near-wall");
        });
        command(client, "tp @s -222.4 121.0 -221.5 0 55");
        step(client, 40, () -> {
            logState(client, "offhand-near-floor");
            capture(client, "dynamic-shadow-offhand-near-floor");
        });
        command(client, "tp @s -220.0 121.0 -221.5 0 0");
        step(client, 40, () -> {
            logState(client, "offhand-far-wall");
            capture(client, "dynamic-shadow-offhand-far-wall");
        });
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 40, () -> {
            logState(client, "mainhand-far-wall");
            capture(client, "dynamic-shadow-mainhand-far-wall");
        });
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(false);
        });
        step(client, 40, () -> {
            logState(client, "mainhand-far-wall-lights-off");
            capture(client, "dynamic-shadow-mainhand-far-wall-lights-off");
        });
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
        });
        step(client, 40, () -> {
            logState(client, "mainhand-far-wall-lights-on");
            capture(client, "dynamic-shadow-mainhand-far-wall-lights-on");
        });
    }

    private static void buildDynamicClose(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "forceload add -224 -224 -212 -212");
        command(client, "fill -224 120 -224 -212 126 -212 stone");
        command(client, "fill -223 121 -223 -213 125 -213 air");
        command(client, "fill -222 121 -218 -222 123 -218 stone");
        command(client, "tp @s -222.4 121.0 -213.7 0 0");
        command(client, "item replace entity @s weapon.mainhand with minecraft:glowstone");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            if (client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 40, () -> {
            logState(client, "mainhand-glowstone-near-wall");
            capture(client, "mainhand-glowstone-near-wall");
        });
        step(client, 0, () -> CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(false));
        step(client, 30, () -> {
            logState(client, "mainhand-glowstone-near-wall-before");
            capture(client, "mainhand-glowstone-near-wall-before");
        });
        step(client, 0, () -> CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true));
        step(client, 0, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(false));
        step(client, 30, () -> {
            logState(client, "mainhand-glowstone-near-wall-lights-off");
            capture(client, "mainhand-glowstone-near-wall-lights-off");
        });
        step(client, 0, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true));
        step(client, 20, () -> {
        });
        command(client, "tp @s -222.4 121.0 -213.7 0 70");
        step(client, 40, () -> {
            logState(client, "mainhand-glowstone-near-floor");
            capture(client, "mainhand-glowstone-near-floor");
        });
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:torch");
        command(client, "tp @s -222.4 121.0 -213.7 0 0");
        step(client, 40, () -> {
            logState(client, "offhand-torch-near-wall");
            capture(client, "offhand-torch-near-wall");
        });
        command(client, "tp @s -222.4 121.0 -213.7 0 70");
        step(client, 40, () -> {
            logState(client, "offhand-torch-near-floor");
            capture(client, "offhand-torch-near-floor");
        });
    }

    private static void buildUnderwaterExposure(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "forceload add -200 -224 -188 -212");
        command(client, "fill -200 120 -224 -188 125 -212 stone");
        command(client, "fill -199 121 -223 -189 124 -213 water");
        command(client, "fill -199 125 -223 -189 125 -213 air");
        command(client, "fill -195 121 -216 -193 122 -216 stone");
        command(client, "tp @s -194.5 121.0 -218.5 0 5");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        command(client, "time set noon");
        step(client, 30, () -> {
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 160, () -> {
        });
        step(client, 1, () -> {
            logState(client, "underwater-noon");
            capture(client, "underwater-noon");
        });
        command(client, "time set midnight");
        step(client, 160, () -> {
        });
        step(client, 1, () -> {
            logState(client, "underwater-midnight");
            capture(client, "underwater-midnight");
        });
        command(client, "time set noon");
        step(client, 120, () -> {
        });
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(2);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "underwater-noon-caustics-high");
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "underwater-noon-caustics-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
        });
    }

    private static void buildTerrainLod(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "time set noon");
        command(client, "weather clear");
        command(client, "forceload add -32 -32 32 32");
        command(client, "tp @s 0 200 0 0 15");
        step(client, 30, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 120, () -> {
        });
        captureWithDebug(client, "lod-off");
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
        });
        step(client, 400, () -> {
        });
        captureWithDebug(client, "lod-on");
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(0);
        });
        step(client, 320, () -> {
        });
        captureWithDebug(client, "lod-quality-low");
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(2);
        });
        step(client, 320, () -> {
        });
        captureWithDebug(client, "lod-quality-high");
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(false);
        });
        step(client, 120, () -> {
        });
        captureWithDebug(client, "lod-off-after");
    }

    private static void buildLodNatural(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "time set 6000");
        command(client, "weather clear");
        command(client, "forceload add -112 -112 112 112");
        command(client, "tp @s 0.5 140.0 0.5 0 22");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(false);
            if (client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 160, () -> {
            capture(client, "off");
        });
        step(client, 20, () -> CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true));
        step(client, 400, () -> {
            capture(client, "on");
        });
    }

    private static void buildLodFeatures(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -112 -112 112 112");
        // Grass plateau east (+X) with exposed cliff walls for side-material capture.
        command(client, "fill 96 100 -12 112 112 12 minecraft:grass_block");
        command(client, "fill 104 113 0 104 117 0 minecraft:oak_log");
        command(client, "fill 101 116 -3 107 120 3 minecraft:oak_leaves");
        // Lava basin and glowstone / sea-lantern towers northwest (-X, -Z) for emissive capture.
        command(client, "fill -96 100 -96 -72 100 -72 minecraft:stone");
        command(client, "fill -95 101 -95 -73 101 -73 minecraft:stone");
        command(client, "fill -93 101 -93 -75 101 -75 minecraft:lava");
        command(client, "fill -90 102 -90 -88 110 -88 minecraft:glowstone");
        command(client, "fill -80 102 -92 -78 108 -92 minecraft:sea_lantern");
        // Stepped grass hill south (+Z) for slope-normal capture.
        for (int step = 0; step < 8; step++) {
            int topY = 100 + step * 3;
            int z0 = 72 + step * 6;
            int halfWidth = 20 - step * 2;
            command(client, String.format("fill %d 100 %d %d %d 120 minecraft:grass_block",
                    -halfWidth, z0, halfWidth, topY));
        }
        command(client, "tp @s 0 140 0 0 15");
        step(client, 10, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(4);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(32);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.set(256);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
        });
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });

        command(client, "tp @s 16 128 0 -90 12");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(false));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-side-materials-off");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-side-materials-on");

        command(client, "tp @s 0 140 0 135 15");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(false));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-emissive-off");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-emissive-on");

        command(client, "tp @s 0 135 0 0 15");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(false));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-slope-normals-off");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-slope-normals-on");

        step(client, 1, () -> CausticaConfig.Rt.Terrain.LOD_QUALITY.set(2));
        step(client, 2, () -> {
        });
        captureWithDebug(client, "lod-quality-change-immediate");
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-quality-high-rebuilt");
        step(client, 1, () -> CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1));
        step(client, 100, () -> {
        });
        captureWithDebug(client, "lod-quality-restored");

        step(client, 1, () -> {
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(0);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(64);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true);
        });
    }

    private static void buildLodCache(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        // Distinct grass plateau + glowstone tower at origin area; no forceload so it unloads on travel.
        command(client, "fill 96 100 -24 144 116 24 minecraft:grass_block");
        command(client, "fill 118 117 -3 122 124 3 minecraft:glowstone");
        command(client, "fill 132 117 -2 132 122 2 minecraft:oak_log");
        command(client, "tp @s 0.5 140.0 0.5 0 12");
        step(client, 10, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(4);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(32);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.set(256);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
        });
        step(client, 220, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "lod-cache-seeded");

        command(client, "tp @s 448.5 150.0 0.5 90 10");
        step(client, 220, () -> {
        });
        captureWithDebug(client, "lod-cache-on");

        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(false));
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_ENABLED.set(false));
        step(client, 20, () -> CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true));
        step(client, 220, () -> {
        });
        captureWithDebug(client, "lod-cache-off");

        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true));
        step(client, 220, () -> {
        });
        captureWithDebug(client, "lod-cache-on-after");

        step(client, 1, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(0);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(64);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.set(256);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
        });
    }

    private static void buildLodOctree(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -112 -112 112 112");
        // Grass-capped cliff plateau east (+X) with a tall oak tree whose canopy overhangs the trunk.
        command(client, "fill 88 80 -24 112 118 24 minecraft:stone");
        command(client, "fill 88 119 -24 112 119 24 minecraft:dirt");
        command(client, "fill 88 120 -24 112 120 24 minecraft:grass_block");
        command(client, "fill 100 121 0 100 128 0 minecraft:oak_log");
        command(client, "fill 96 126 -4 104 132 4 minecraft:oak_leaves");
        // Stone arch south (+Z): two pillars with an open air span beneath a wide overhang roof.
        command(client, "fill -20 88 88 20 99 96 minecraft:stone");
        command(client, "fill -16 100 88 -10 118 96 minecraft:stone");
        command(client, "fill 10 100 88 16 118 96 minecraft:stone");
        command(client, "fill -20 119 88 20 124 96 minecraft:stone");
        command(client, "fill -20 125 88 20 125 96 minecraft:grass_block");
        command(client, "tp @s 0 140 0 -90 12");
        step(client, 10, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(4);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(32);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.set(256);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
        });
        step(client, 220, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });

        // View 1: cliff plateau and overhanging tree canopy east (+X).
        command(client, "tp @s 0 140 0 -90 12");
        step(client, 20, () -> {
        });
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(false));
        step(client, 120, () -> {
        });
        captureWithDebug(client, "plateau-column");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(true));
        step(client, 120, () -> {
        });
        captureWithDebug(client, "plateau-octree");

        // View 2: stone arch overhang south (+Z).
        command(client, "tp @s 0 140 0 0 8");
        step(client, 20, () -> {
        });
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(false));
        step(client, 120, () -> {
        });
        captureWithDebug(client, "overhang-column");
        step(client, 10, () -> CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(true));
        step(client, 120, () -> {
        });
        captureWithDebug(client, "overhang-octree");

        step(client, 1, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(0);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(64);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.set(true);
            CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.set(256);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.set(true);
            CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(true);
        });
    }

    private static void buildSnow(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fillbiome -8 100 -8 8 140 8 minecraft:snowy_plains");
        command(client, "fill -16 119 -16 16 119 16 stone");
        command(client, "fill -16 120 14 16 128 14 stone");
        command(client, "fill -15 120 15 15 127 15 air");
        command(client, "setblock 0 126 10 minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 0.5 0 5");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.SNOW_ENABLED.set(true);
            CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.set(1);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 200, () -> {
        });
        captureWithDebug(client, "snow-outdoor");
        step(client, 1, () -> CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.set(0));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "snow-outdoor-precip-low");
        step(client, 1, () -> CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "snow-outdoor-precip-high");
        step(client, 1, () -> CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.set(1));
        command(client, "tp @s 0.5 122.0 10.5 180 0");
        step(client, 60, () -> {
        });
        captureWithDebug(client, "snow-sheltered");
        command(client, "tp @s 0.5 120.0 0.5 0 5");
        step(client, 1, () -> CausticaConfig.Rt.Weather.SNOW_ENABLED.set(false));
        step(client, 50, () -> {
        });
        captureWithDebug(client, "snow-outdoor-disabled");
        step(client, 1, () -> CausticaConfig.Rt.Weather.SNOW_ENABLED.set(true));
        command(client, "fillbiome -8 100 -8 8 140 8 minecraft:plains");
    }

    private static void buildCloudMotion(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamerule advance_time true");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -16 119 -16 16 119 16 stone");
        command(client, "tp @s 0.5 120.0 0.5 0 -35");
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(1);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.85f);
            CausticaConfig.Rt.Weather.WIND_SPEED.set(48.0f);
            CausticaConfig.Rt.Weather.WIND_DIRECTION.set(45.0f);
        });
        step(client, 120, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(5));
        step(client, 10, () -> {
        });
        captureWithDebug(client, "cloud-motion-vectors");
        for (int i = 2; i <= 6; i++) {
            String label = "cloud-motion-vectors-" + i;
            step(client, 1, () -> {
            });
            step(client, 0, () -> capture(client, label));
        }
        step(client, 1, () -> CausticaConfig.Rt.Composite.DEBUG_VIEW.set(0));
        step(client, 10, () -> {
        });
        captureWithDebug(client, "cloud-motion-view");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WIND_SPEED.set(10.0f));
    }

    private static void buildFogTail(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -32 -32 32 32");
        command(client, "tp @s 0.5 160.0 0.5 0 12");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.006f);
            CausticaConfig.Rt.Weather.FOG_BASE_ALTITUDE.set(100);
            CausticaConfig.Rt.Weather.FOG_FALLOFF.set(0.006f);
            CausticaConfig.Rt.Weather.FOG_MAX_DISTANCE.set(192.0f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(false);
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
        });
        step(client, 400, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-tail-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-tail-on");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(true);
            CausticaConfig.Rt.Weather.FOG_BASE_ALTITUDE.set(0);
            CausticaConfig.Rt.Weather.FOG_FALLOFF.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_MAX_DISTANCE.set(512.0f);
        });
    }

    private static void buildFogHalfRes(Minecraft client) {
        prepareOverworld(client, "2000");
        command(client, "forceload add -364 -284 -324 -244");
        command(client, "fill -364 118 -284 -324 142 -244 air");
        command(client, "fill -364 117 -284 -324 117 -244 grass_block");
        int[][] trees = {
                {-350, -268}, {-340, -264}, {-330, -270},
                {-348, -254}, {-338, -250}, {-328, -256}
        };
        for (int[] tree : trees) {
            int x = tree[0];
            int z = tree[1];
            command(client, String.format("fill %d 118 %d %d 123 %d oak_log", x, z, x, z));
            command(client, String.format("fill %d 122 %d %d 127 %d oak_leaves",
                    x - 3, z - 3, x + 3, z + 3));
        }
        command(client, "tp @s -336.5 118.0 -260.5 -95 -22");
        step(client, 200, () -> {
        });
        step(client, 0, () -> {
            freezeExposure(client);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.012f);
            setFrozenManualEv(-13.4f);
        });
        step(client, 120, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(0));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-high");
        command(client, "fill -342 118 -266 -342 124 -266 stone");
        command(client, "fill -339 118 -263 -339 124 -263 stone");
        command(client, "tp @s -337.5 120.5 -264.5 90 0");
        step(client, 40, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-edge-off");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-edge-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-edge-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0012f);
        });
    }

    private static void buildCloudPerf(Minecraft client) {
        prepareOverworld(client, "3000");
        command(client, "forceload add 136 136 264 264");
        command(client, "fill 140 150 140 260 150 260 stone");
        command(client, "tp @s 200.5 151.0 200.5 0 22");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(1);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.42f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.8f);
            CausticaConfig.Rt.Weather.CLOUD_THICKNESS.set(80.0f);
            CausticaConfig.Rt.Weather.CLOUD_DETAIL.set(4.0f);
            CausticaConfig.Rt.Weather.CLOUD_STEPS.set(32);
            CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS.set(6);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_COVERAGE.set(0.35f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DENSITY.set(0.3f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_THICKNESS.set(64.0f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DETAIL.set(1.8f);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(2);
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(false);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
        });
        step(client, 180, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-baseline");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-map-only");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-fast-high-only");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-map-fast-high");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(1));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-map-quality-medium");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-map-quality-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-high-map-low-fast-high-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.45f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.55f);
            CausticaConfig.Rt.Weather.CLOUD_THICKNESS.set(64.0f);
            CausticaConfig.Rt.Weather.CLOUD_DETAIL.set(1.0f);
            CausticaConfig.Rt.Weather.CLOUD_STEPS.set(24);
            CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS.set(4);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_COVERAGE.set(0.28f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DENSITY.set(0.32f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_THICKNESS.set(56.0f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DETAIL.set(1.7f);
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0012f);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true);
        });
    }

    private static void buildPerfFogClouds(Minecraft client) {
        buildFogHalfRes(client);
        buildCloudPerf(client);
    }

    private static final String GI_ENABLED_TOML = "lights.restir.gi.enabled";
    private static final String GI_QUALITY_TOML = "lights.restir.gi.quality";
    private static final String[] GI_ENABLED_KEYS = {
            "caustica.rt.restir.gi.enabled", "caustica.rt.restir.giEnabled"
    };
    private static final String[] GI_QUALITY_KEYS = {
            "caustica.rt.restir.gi.quality", "caustica.rt.restir.giQuality"
    };

    private static void buildPerfDaily(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode creative");
        command(client, "gamerule doFireTick false");
        command(client, "gamerule advance_time false");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");

        // Dense forest fog: half-resolution fog off/on and its quality tiers.
        command(client, "forceload add -364 -284 -324 -244");
        // Keep each fill within the 32768-block command limit.
        command(client, "fill -364 118 -284 -344 142 -244 air");
        command(client, "fill -343 118 -284 -324 142 -244 air");
        command(client, "fill -364 117 -284 -324 117 -244 grass_block");
        int[][] trees = {
                {-350, -268}, {-340, -264}, {-330, -270},
                {-348, -254}, {-338, -250}, {-328, -256}
        };
        for (int[] tree : trees) {
            int x = tree[0];
            int z = tree[1];
            command(client, String.format("fill %d 118 %d %d 123 %d oak_log", x, z, x, z));
            command(client, String.format("fill %d 122 %d %d 127 %d oak_leaves",
                    x - 3, z - 3, x + 3, z + 3));
        }
        command(client, "tp @s -336.5 118.0 -260.5 -95 -22");
        step(client, 200, () -> {
        });
        step(client, 0, () -> {
            freezeExposure(client);
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(true);
            CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(1.0f);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            setFrozenManualEv(-13.4f);
        });
        step(client, 120, () -> {
        });
        captureWithDebug(client, "fog-halfres-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-on-medium");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(0));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-on-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-halfres-on-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
        });

        // Heavy Cumulonimbus clouds at High quality: transmittance map, fast-high, and map quality tiers.
        command(client, "forceload add 136 136 264 264");
        command(client, "fill 140 150 140 260 150 260 stone");
        command(client, "tp @s 200.5 151.0 200.5 0 22");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(3);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(2);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.42f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.8f);
            CausticaConfig.Rt.Weather.CLOUD_THICKNESS.set(80.0f);
            CausticaConfig.Rt.Weather.CLOUD_DETAIL.set(4.0f);
            CausticaConfig.Rt.Weather.CLOUD_STEPS.set(32);
            CausticaConfig.Rt.Weather.CLOUD_LIGHT_STEPS.set(6);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_COVERAGE.set(0.35f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DENSITY.set(0.3f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_THICKNESS.set(64.0f);
            CausticaConfig.Rt.Weather.HIGH_CLOUD_DETAIL.set(1.8f);
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(false);
            CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
        });
        step(client, 180, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-baseline");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-map-only");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-fast-high-only");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-map-fast-high");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(1));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-map-quality-medium");
        step(client, 0, () -> CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "clouds-cumulonimbus-high-map-quality-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
        });

        // Outdoor rain: vanilla particles, RT rain streaks, and surface ripples.
        command(client, "forceload add 496 -504 536 -464");
        command(client, "fill 500 118 -500 532 118 -468 grass_block");
        command(client, "fill 504 118 -496 528 118 -472 stone");
        command(client, "fill 508 119 -476 524 121 -476 stone");
        command(client, "setblock 512 119 -484 minecraft:glowstone");
        command(client, "setblock 520 119 -484 minecraft:glowstone");
        command(client, "weather rain");
        command(client, "tp @s 516.5 119.0 -492.5 0 10");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.set(1.0f);
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(28.0f);
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(1);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.PUDDLE_RIPPLE_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "rain-outdoor-baseline");
        step(client, 0, () -> CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "rain-outdoor-vanilla-particles-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(false);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "rain-outdoor-streaks-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(false);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "rain-outdoor-ripples-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(true);
        });

        // Multi-light indoor room with static emitters and dynamic light entities.
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add 796 796 828 816");
        command(client, "fill 800 118 800 824 128 812 stone");
        command(client, "fill 802 120 802 822 126 810 air");
        command(client, "fill 802 120 802 822 120 810 smooth_quartz");
        command(client, "fill 808 121 808 808 126 809 stone");
        command(client, "fill 816 121 808 816 126 809 stone");
        command(client, "setblock 804 125 804 minecraft:glowstone");
        command(client, "setblock 820 125 808 minecraft:glowstone");
        command(client, "setblock 812 126 806 minecraft:shroomlight");
        command(client, "setblock 812 126 804 minecraft:shroomlight");
        command(client, "setblock 806 121 806 minecraft:torch");
        command(client, "setblock 810 121 804 minecraft:torch");
        command(client, "setblock 814 121 808 minecraft:torch");
        command(client, "setblock 818 121 804 minecraft:torch");
        command(client, "fill 811 120 805 813 120 805 minecraft:lava");
        command(client, "summon minecraft:blaze 808.5 122.0 806.5 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 816.5 122.0 804.5 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "summon minecraft:magma_cube 812.5 121.0 806.5 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "tp @s 803.5 121.0 806.5 -90 4");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:torch");
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true);
            CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(true);
            CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT.set(64);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_BRIGHTNESS.set(1.0f);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_RANGE_MULTIPLIER.set(1.0f);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
            setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS);
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "indoor-multilight-baseline");
        step(client, 0, () -> {
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(false);
            setBooleanSetting(false, GI_ENABLED_TOML, GI_ENABLED_KEYS);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "indoor-multilight-restir-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS);
        });
    }

    private static void buildRestirStress(Minecraft client) {
        prepareOverworld(client, "18000");
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "gamerule doFireTick false");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add 1000 1000 1052 1010");
        // Enclosed corridor: shell 53 x 11 x 11 = 6413 blocks, interior 49 x 7 x 7 = 2401 blocks.
        command(client, "fill 1000 118 1000 1052 128 1010 minecraft:stone");
        command(client, "fill 1002 120 1002 1050 126 1008 minecraft:air");
        command(client, "fill 1002 120 1002 1050 120 1008 minecraft:smooth_quartz");
        // Low pillars and colored glass panels break up spatial reuse and exercise GI color bounce.
        command(client, "fill 1012 121 1005 1012 123 1005 minecraft:stone");
        command(client, "fill 1026 121 1005 1026 123 1005 minecraft:stone");
        command(client, "fill 1040 121 1005 1040 123 1005 minecraft:stone");
        command(client, "fill 1016 121 1002 1018 123 1002 minecraft:red_stained_glass");
        command(client, "fill 1024 121 1008 1026 123 1008 minecraft:blue_stained_glass");
        command(client, "fill 1032 121 1002 1034 123 1002 minecraft:orange_stained_glass");
        command(client, "fill 1042 121 1008 1044 123 1008 minecraft:lime_stained_glass");
        // Five sealed 1x1 lava basins replace floor blocks; surrounding smooth quartz keeps them contained.
        for (int x : new int[] {1008, 1018, 1028, 1038, 1048}) {
            command(client, "setblock " + x + " 120 1004 minecraft:lava");
        }
        // Eight ceiling glowstone lights.
        for (int x = 1004; x <= 1048; x += 6) {
            command(client, "setblock " + x + " 126 1004 minecraft:glowstone");
        }
        // Six shroomlight / sea-lantern wall sconces.
        command(client, "setblock 1010 124 1002 minecraft:shroomlight");
        command(client, "setblock 1022 124 1008 minecraft:shroomlight");
        command(client, "setblock 1034 124 1002 minecraft:shroomlight");
        command(client, "setblock 1046 124 1008 minecraft:shroomlight");
        command(client, "setblock 1014 124 1008 minecraft:sea_lantern");
        command(client, "setblock 1030 124 1002 minecraft:sea_lantern");
        // Sixteen floor torches along both walls.
        for (int x = 1004; x <= 1046; x += 6) {
            command(client, "setblock " + x + " 121 1003 minecraft:torch");
            command(client, "setblock " + x + " 121 1007 minecraft:torch");
        }
        // Moving emissive entities plus the player's held torch provide moving dynamic lights.
        command(client, "summon minecraft:blaze 1012.5 122.0 1006.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 1020.5 123.0 1004.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 1030.5 122.0 1007.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 1042.5 123.0 1005.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:magma_cube 1016.5 121.0 1005.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:magma_cube 1028.5 121.0 1005.5 {PersistenceRequired:1b}");
        command(client, "summon minecraft:magma_cube 1036.5 121.0 1005.5 {PersistenceRequired:1b}");
        command(client, "tp @s 1003.5 121.0 1005.5 -90 2");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:torch");
        boolean giEnabledSetting = hasRestirGiEnabledSetting();
        boolean giQualitySetting = hasRestirGiQualitySetting();
        step(client, 5, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true);
            CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(true);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.set(0.9f);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.set(0.008f);
            CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT.set(64);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_BRIGHTNESS.set(1.0f);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_RANGE_MULTIPLIER.set(1.0f);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
            setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS);
            setIntSetting(1, GI_QUALITY_TOML, GI_QUALITY_KEYS);
        });
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });

        // Static view: converged ReSTIR DI + GI comparison.
        captureWithDebug(client, "static-baseline");
        if (giEnabledSetting) {
            step(client, 0, () -> setBooleanSetting(false, GI_ENABLED_TOML, GI_ENABLED_KEYS));
            step(client, 60, () -> {
            });
            captureWithDebug(client, "static-gi-off");
            step(client, 0, () -> setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS));
        }
        if (giQualitySetting) {
            step(client, 0, () -> setIntSetting(0, GI_QUALITY_TOML, GI_QUALITY_KEYS));
            step(client, 60, () -> {
            });
            captureWithDebug(client, "static-gi-low");
            step(client, 0, () -> setIntSetting(2, GI_QUALITY_TOML, GI_QUALITY_KEYS));
            step(client, 60, () -> {
            });
            captureWithDebug(client, "static-gi-high");
            step(client, 0, () -> setIntSetting(1, GI_QUALITY_TOML, GI_QUALITY_KEYS));
        }
        step(client, 0, () -> CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(0));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "static-restir-low");
        step(client, 0, () -> CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(2));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "static-restir-high");
        step(client, 0, () -> CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1));
        step(client, 0, () -> {
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(false);
            setBooleanSetting(false, GI_ENABLED_TOML, GI_ENABLED_KEYS);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "static-restir-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS);
        });
        step(client, 0, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(0));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "static-dynamic-uniform");
        step(client, 0, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(1));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "static-dynamic-weighted");
        step(client, 0, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2));
        step(client, 40, () -> {
        });

        // Rapid rotation: freshly disoccluded surfaces with moving lights and held-light sweep.
        step(client, 0, () -> restirSpinYawPerTick = 3.0f);
        captureWithDebug(client, "spin-baseline");
        if (giEnabledSetting) {
            step(client, 0, () -> setBooleanSetting(false, GI_ENABLED_TOML, GI_ENABLED_KEYS));
            captureWithDebug(client, "spin-gi-off");
            step(client, 0, () -> setBooleanSetting(true, GI_ENABLED_TOML, GI_ENABLED_KEYS));
        }
        step(client, 0, () -> {
            restirSpinYawPerTick = 0.0f;
            setPlayerRotation(client, -90.0f, 2.0f);
        });
        step(client, 80, () -> {
        });
        captureWithDebug(client, "spin-settle");
    }

    private static CausticaConfig.RuntimeSetting<?> findSetting(String tomlPath, String... keys) {
        CausticaConfig.ensureRegistered();
        for (CausticaConfig.RuntimeSetting<?> setting : CausticaConfig.settings()) {
            if (tomlPath.equals(setting.tomlPath())) {
                return setting;
            }
            for (String key : keys) {
                if (key.equals(setting.key())) {
                    return setting;
                }
            }
        }
        return null;
    }

    private static boolean hasRestirGiEnabledSetting() {
        CausticaConfig.Rt.Lights.RIS_CANDIDATES.get();
        return findSetting(GI_ENABLED_TOML, GI_ENABLED_KEYS) != null;
    }

    private static boolean hasRestirGiQualitySetting() {
        CausticaConfig.Rt.Lights.RIS_CANDIDATES.get();
        return findSetting(GI_QUALITY_TOML, GI_QUALITY_KEYS) != null;
    }

    private static boolean setBooleanSetting(boolean value, String tomlPath, String... keys) {
        if (findSetting(tomlPath, keys) instanceof CausticaConfig.BooleanSetting setting) {
            setting.set(value);
            return true;
        }
        return false;
    }

    private static boolean setIntSetting(int value, String tomlPath, String... keys) {
        if (findSetting(tomlPath, keys) instanceof CausticaConfig.IntSetting setting) {
            setting.set(value);
            return true;
        }
        return false;
    }

    private static String formatSettingValue(CausticaConfig.RuntimeSetting<?> setting) {
        if (setting == null) {
            return "absent";
        }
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

    private static void buildLocalLightCones(Minecraft client) {
        prepareOverworld(client, "18000");
        command(client, "forceload add -24 -24 24 24");
        command(client, "fill -24 119 -24 24 119 24 grass_block");
        command(client, "fill -12 120 -12 -12 123 -12 stone");
        command(client, "fill 12 120 -12 12 123 -12 stone");
        command(client, "fill 2 124 -10 10 124 -1 stone");
        command(client, "fill 10 120 -10 10 123 -1 stone");
        command(client, "setblock -6 120 0 minecraft:glowstone");
        command(client, "setblock -2 120 4 minecraft:lantern");
        command(client, "setblock 3 120 2 minecraft:torch");
        command(client, "setblock 6 120 -5 minecraft:lantern");
        command(client, "setblock 4 120 -7 minecraft:torch");
        command(client, "setblock 12 120 -5 minecraft:glowstone");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:torch");
        command(client, "tp @s 0.5 120.0 14.5 180 6");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.set(1.0f);
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.set(true);
            CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(1.0f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.set(0);
            CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.set(true);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-off");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(0.5f));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-strength-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(2.0f));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-strength-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(0);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-quality-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-quality-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(false);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "rain-night-halfres-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.022f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(false);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "fog-off");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(2.0f));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "fog-strength-high");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f));

        // Sealed dark room: roof heightmap suppresses the outdoor fog layer, leaving cave dust lit by
        // the placed static emitters and the held torch.
        command(client, "fill -16 119 -16 16 126 16 stone");
        command(client, "fill -15 120 -15 15 124 15 air");
        command(client, "setblock -8 120 -4 minecraft:lantern");
        command(client, "setblock 8 120 -4 minecraft:glowstone");
        command(client, "setblock 0 120 -10 minecraft:torch");
        command(client, "setblock 4 120 2 minecraft:torch");
        command(client, "setblock 10 120 -5 minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 11.5 180 4");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_OCCLUSION.set(1.0f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(false);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.set(true);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
        });
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "cave-off");
        step(client, 0, () -> CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "cave-on");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_QUALITY.set(0));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "cave-quality-low");
        step(client, 0, () -> CausticaConfig.Rt.Weather.FOG_QUALITY.set(2));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "cave-quality-high");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.FOG_QUALITY.set(1);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0012f);
            CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.set(0.012f);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
        });
    }

    private static void buildPorosity(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -12 119 -12 12 119 12 stone");
        command(client, "fill 2 120 2 8 126 8 stone");
        command(client, "fill 3 120 3 7 125 7 air");
        command(client, "tp @s 0.5 120.0 0.5 -45 10");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
        });
        step(client, 200, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "porosity-wet-on");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false));
        step(client, 10, () -> {
        });
        captureWithDebug(client, "porosity-wet-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
        });
    }

    private static void buildRain(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set noon");
        command(client, "weather clear");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -12 119 -12 12 119 12 stone");
        command(client, "fill 2 120 2 8 126 8 stone");
        command(client, "fill 3 120 3 7 125 7 air");
        command(client, "setblock 5 125 5 minecraft:glowstone");
        command(client, "tp @s 0 120 0 180 10");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 220, () -> {
            logState(client, "outdoor-rain");
            capture(client, "outdoor-rain");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
        });
        step(client, 60, () -> {
            logState(client, "outdoor-rain-wetness-off");
            capture(client, "outdoor-rain-wetness-off");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
        });
        step(client, 100, () -> {
            logState(client, "outdoor-rain-wetness-on");
            capture(client, "outdoor-rain-wetness-on");
        });
        command(client, "tp @s 5 121 5 180 10");
        step(client, 80, () -> {
            logState(client, "indoor-rain");
            capture(client, "indoor-rain");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
        });
        command(client, "tp @s 0 120 0 180 10");
        command(client, "weather rain");
        step(client, 120, () -> {
            logState(client, "vanilla-rain-fallback");
            capture(client, "vanilla-rain-fallback");
        });
    }

    private static void buildRainAb(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set noon");
        command(client, "weather clear");
        command(client, "forceload add -32 -32 32 32");
        command(client, "fill -16 119 -16 16 119 16 black_concrete");
        command(client, "fill -16 120 12 16 126 12 black_concrete");
        command(client, "tp @s 0 120 0 0 0");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 120, () -> {
            logState(client, "streaks-off");
            capture(client, "streaks-off");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
        });
        step(client, 120, () -> {
            logState(client, "streaks-on");
            capture(client, "streaks-on");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
        });
        step(client, 120, () -> {
            logState(client, "streaks-off-after");
            capture(client, "streaks-off-after");
        });
    }

    private static void buildRestirPool(Minecraft client) {
        command(client, "gamemode creative");
        command(client, "gamerule advance_time false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "forceload add -16 -16 16 16");
        // Enclosed dark room with several emitters and a smooth diffuse floor so RIS sampling noise
        // and the tile-pool resampling pattern are visible.
        command(client, "fill -12 119 -12 12 127 12 stone");
        command(client, "fill -11 120 -11 11 126 11 air");
        command(client, "fill -8 120 -8 8 120 8 smooth_quartz");
        command(client, "setblock -6 124 -6 minecraft:glowstone");
        command(client, "setblock 6 124 4 minecraft:glowstone");
        command(client, "setblock 0 126 6 minecraft:shroomlight");
        command(client, "setblock -7 122 5 minecraft:torch");
        command(client, "setblock 7 122 -5 minecraft:torch");
        command(client, "tp @s 0.5 121.0 8.5 180 8");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 120, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ris-pool-off");
        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "ris-pool-on");
        step(client, 1, () -> CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(16));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "ris-pool-on-m16");
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true);
        });
    }

    private static void buildDynamicLightQuality(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add -16 -16 16 16");
        // Enclosed dark room with several emissive mobs so the weighted alias proposal and RIS tiers
        // have multiple dynamic lights of different intensity and range to choose from.
        command(client, "fill -12 119 -12 12 127 12 stone");
        command(client, "fill -11 120 -11 11 126 11 air");
        command(client, "fill -8 120 -8 8 120 8 smooth_quartz");
        command(client, "summon minecraft:blaze -6 121 -4");
        command(client, "summon minecraft:blaze 5 121 -5");
        command(client, "summon minecraft:blaze 0 122 -7");
        command(client, "summon minecraft:blaze 6 123 3");
        command(client, "summon minecraft:magma_cube -6 121 2");
        command(client, "tp @s 0.5 121.0 8.5 180 8");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(0);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 80, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "dynamic-quality-uniform");
        step(client, 1, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(1));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "dynamic-quality-weighted");
        step(client, 1, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "dynamic-quality-weighted-ris");
        step(client, 1, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2));
    }

    private static void buildRestirFixes(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "gamerule doFireTick false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add -24 -24 24 24");
        // Dark emitter room with a central pillar: rapid camera rotation exposes new wall regions
        // with no temporal history, exercising the disocclusion candidate boost.
        command(client, "fill -16 119 -12 -2 127 4 stone");
        command(client, "fill -15 120 -11 -3 126 3 air");
        command(client, "fill -15 120 -11 -3 120 3 smooth_quartz");
        command(client, "fill -9 120 -6 -9 125 -6 stone");
        command(client, "setblock -14 126 -10 minecraft:glowstone");
        command(client, "setblock -4 126 2 minecraft:glowstone");
        command(client, "setblock -14 125 2 minecraft:shroomlight");
        command(client, "setblock -4 125 -10 minecraft:shroomlight");
        command(client, "setblock -12 121 0 minecraft:torch");
        command(client, "setblock -5 121 -10 minecraft:torch");
        command(client, "setblock -13 121 2 minecraft:torch");
        // Narrow corridor with multiple emitters, a doorway wall, and moving dynamic lights so
        // spatial reuse crosses depth/normal discontinuities and occluded emitters.
        command(client, "fill 2 119 -8 24 125 -4 stone");
        command(client, "fill 3 120 -7 23 124 -5 air");
        command(client, "fill 3 120 -7 23 120 -5 smooth_quartz");
        command(client, "fill 12 120 -7 12 124 -5 stone");
        command(client, "fill 12 121 -6 12 122 -6 air");
        command(client, "setblock 5 124 -7 minecraft:glowstone");
        command(client, "setblock 10 124 -5 minecraft:glowstone");
        command(client, "setblock 15 124 -7 minecraft:shroomlight");
        command(client, "setblock 20 124 -5 minecraft:glowstone");
        command(client, "setblock 7 121 -6 minecraft:torch");
        command(client, "setblock 18 121 -6 minecraft:torch");
        command(client, "summon minecraft:blaze 9 121 -6");
        command(client, "summon minecraft:blaze 16 121 -6");
        command(client, "summon minecraft:magma_cube 20 121 -6");
        command(client, "tp @s -8.5 121.0 1.5 180 8");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true);
            CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(true);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.set(0.9f);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.set(0.008f);
            CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });

        // Continuous rotation keeps freshly exposed pixels disoccluded through the capture window.
        step(client, 0, () -> restirSpinYawPerTick = 3.0f);
        captureWithDebug(client, "room-disocclusion-boost-on");
        step(client, 0, () -> {
            restirSpinYawPerTick = 0.0f;
            setPlayerRotation(client, 180.0f, 8.0f);
        });
        step(client, 60, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(false));
        step(client, 0, () -> restirSpinYawPerTick = 3.0f);
        captureWithDebug(client, "room-disocclusion-boost-off");
        step(client, 0, () -> {
            restirSpinYawPerTick = 0.0f;
            setPlayerRotation(client, 180.0f, 8.0f);
        });
        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(true));

        command(client, "tp @s 4.5 121.0 -6.0 -90 0");
        step(client, 120, () -> {
        });
        captureWithDebug(client, "corridor-default");
        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "corridor-visibility-reuse-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(true);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.set(0.85f);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.set(0.015f);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "corridor-spatial-loose");
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.set(0.9f);
            CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.set(0.008f);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(1);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "corridor-dynamic-quality-weighted");
        step(client, 1, () -> CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2));
    }

    private static void buildRestirGi(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "gamerule doFireTick false");
        command(client, "time set midnight");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add -24 -24 24 24");
        // Dark enclosed room with a smooth diffuse floor, a stained-glass partition and an emitter
        // alcove behind it. Torches and glowstone provide primary emitters; the alcove behind the
        // colored glass creates colored indirect bounce light for the GI reservoir to converge on.
        command(client, "fill -12 118 -12 12 128 12 stone");
        command(client, "fill -11 119 -11 11 127 11 air");
        command(client, "fill -10 119 -10 10 119 10 smooth_quartz");
        command(client, "fill -10 120 -2 10 125 -2 minecraft:red_stained_glass");
        command(client, "fill -3 120 -2 3 125 -2 minecraft:blue_stained_glass");
        command(client, "fill -10 120 -10 10 125 -3 air");
        command(client, "setblock -7 124 -8 minecraft:glowstone");
        command(client, "setblock 7 124 -8 minecraft:glowstone");
        command(client, "setblock -4 120 -6 minecraft:torch");
        command(client, "setblock 4 120 -6 minecraft:torch");
        command(client, "setblock 0 126 -6 minecraft:shroomlight");
        command(client, "setblock -6 120 4 minecraft:torch");
        command(client, "setblock 6 120 4 minecraft:torch");
        command(client, "setblock 0 124 5 minecraft:glowstone");
        // A quartz pillar occludes part of the room so spatial reuse crosses depth discontinuities.
        command(client, "fill 4 120 1 5 123 2 stone");
        command(client, "tp @s 0.5 120.0 8.5 180 8");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.RIS_CANDIDATES.set(8);
            CausticaConfig.Rt.Lights.RESTIR_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.set(true);
            CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.set(true);
            CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(false);
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(false);
            CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "gi-off");

        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(0);
            CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(false);
        });
        step(client, 80, () -> {
        });
        captureWithDebug(client, "gi-low");

        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(1));
        step(client, 80, () -> {
        });
        captureWithDebug(client, "gi-medium");

        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(true));
        step(client, 80, () -> {
        });
        captureWithDebug(client, "gi-medium-fullres");

        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(2);
            CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(false);
        });
        step(client, 80, () -> {
        });
        captureWithDebug(client, "gi-high");

        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(false);
        });
        step(client, 60, () -> {
        });
        step(client, 0, () -> restirSpinYawPerTick = 3.0f);
        captureWithDebug(client, "gi-medium-spin");
        step(client, 0, () -> {
            restirSpinYawPerTick = 0.0f;
            setPlayerRotation(client, 180.0f, 8.0f);
        });
        step(client, 1, () -> CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(false));
        step(client, 60, () -> {
        });
        step(client, 0, () -> restirSpinYawPerTick = 3.0f);
        captureWithDebug(client, "gi-off-spin");
        step(client, 0, () -> {
            restirSpinYawPerTick = 0.0f;
            setPlayerRotation(client, 180.0f, 8.0f);
        });
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.set(true);
            CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.set(1);
            CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.set(false);
        });
    }

    private static void buildCausticsWater(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "time set 6000");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add 148 -16 180 16");
        // Open-air water pool with a smooth quartz floor and a dynamic blaze light hovering above
        // the surface, so caustics are exercised through the water surface by both sky fill/direct
        // light and the dynamic point light.
        command(client, "fill 156 118 -4 172 118 12 stone");
        command(client, "fill 157 119 -3 171 119 11 smooth_quartz");
        command(client, "fill 156 119 -4 172 124 -4 stone");
        command(client, "fill 156 119 12 172 124 12 stone");
        command(client, "fill 156 119 -4 156 124 12 stone");
        command(client, "fill 172 119 -4 172 124 12 stone");
        command(client, "fill 157 120 -3 171 123 11 water");
        command(client, "fill 157 124 -3 171 124 11 air");
        command(client, "summon minecraft:blaze 164 126 4 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "tp @s 164.5 120.8 8.5 180 28");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
            CausticaConfig.Rt.Composite.WATER_WAVES.set(true);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 120, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-noon-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(0);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-noon-low");
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-noon-medium");
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(2));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-noon-high");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(false);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-noon-dynamic-off");

        command(client, "time set 18000");
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(false);
            setFrozenManualEv(3.0f);
        });
        step(client, 100, () -> {
        });
        captureWithDebug(client, "caustics-midnight-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(0);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-midnight-low");
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-midnight-medium");
        step(client, 1, () -> CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(2));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-midnight-high");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(false);
        });
        step(client, 60, () -> {
        });
        captureWithDebug(client, "caustics-midnight-dynamic-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(1);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
        });
    }

    private static void buildLodNightDynamic(Minecraft client) {
        command(client, "gamemode spectator");
        command(client, "gamerule advance_time false");
        command(client, "time set 18000");
        command(client, "weather clear");
        command(client, "kill @e[type=minecraft:item]");
        command(client, "kill @e[type=minecraft:blaze]");
        command(client, "kill @e[type=minecraft:magma_cube]");
        command(client, "forceload add 32 -32 80 32");
        // Distant non-emissive town beyond the full-detail radius, with emissive-entity dynamic lights
        // (blazes) hovering over the streets so LOD dynamic-light NEE is the only night illumination.
        command(client, "fill 44 100 -12 68 100 12 minecraft:smooth_quartz");
        command(client, "fill 48 101 -8 54 107 -2 minecraft:stone");
        command(client, "fill 56 101 -8 62 110 2 minecraft:stone");
        command(client, "fill 64 101 -6 68 106 6 minecraft:stone");
        command(client, "fill 49 108 -7 53 108 -3 minecraft:stone_slab");
        command(client, "fill 57 111 -7 61 111 -3 minecraft:stone_slab");
        command(client, "fill 65 107 -5 67 107 5 minecraft:stone_slab");
        command(client, "summon minecraft:blaze 50 108 2 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 58 111 -4 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "summon minecraft:blaze 64 108 2 {NoAI:1b,NoGravity:1b,PersistenceRequired:1b}");
        command(client, "tp @s 0.5 126.0 0.5 -90 18");
        command(client, "item replace entity @s weapon.mainhand with minecraft:air");
        command(client, "item replace entity @s weapon.offhand with minecraft:air");
        step(client, 30, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(1);
            CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.set(32);
            CausticaConfig.Rt.Terrain.LOD_QUALITY.set(1);
            CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.set(true);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(false);
            CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.set(false);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 420, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "lod-dynamic-off");
        step(client, 1, () -> CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.set(true));
        step(client, 80, () -> {
        });
        captureWithDebug(client, "lod-dynamic-on");
        step(client, 1, () -> {
            CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.set(true);
            CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.set(0);
            CausticaConfig.Rt.Terrain.LOD_EMISSIVE.set(true);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(true);
        });
    }

    private static void buildLightningAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -12 119 -12 12 119 12 stone");
        command(client, "fill -8 120 10 8 126 10 stone");
        command(client, "fill -2 120 10 2 124 10 air");
        command(client, "fill -6 120 -6 -6 124 -6 stone");
        command(client, "fill 6 120 -6 6 124 -6 stone");
        command(client, "tp @s 0.5 121.0 -2.0 0 6");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(1.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(3);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0035f);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(1);
            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.LIGHTNING_ENABLED.set(false);
            CausticaConfig.Rt.Weather.LIGHTNING_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.LIGHTNING_QUALITY.set(1);
        });
        step(client, 140, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "lightning-off");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.LIGHTNING_ENABLED.set(true);
            long now = client.level.getLevelData().getGameTime();
            long peak = nextLightningPeakTick(client, now + 6, 140);
            if (peak > 0L) {
                int delay = (int) Math.max(0L, peak - now - 6L);
                step(client, delay, () -> CausticaMod.LOGGER.info(
                        "visual test lightning capture peak={} actual={}", peak,
                        client.level.getLevelData().getGameTime()));
                captureWithDebug(client, "lightning-on");
            } else {
                CausticaMod.LOGGER.warn("visual test lightning: no active flash peak found");
            }
        });
    }

    private static void buildWetnessDetailsAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -12 119 -12 12 119 12 stone");
        command(client, "fill -8 120 -8 8 126 -8 stone");
        command(client, "fill -2 120 -6 0 124 -6 stone");
        command(client, "fill 1 118 -6 5 118 -3 stone");
        command(client, "fill 1 119 -6 5 119 -3 air");
        command(client, "tp @s 0.5 121.0 -2.5 180 12");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.set(1.0f);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
        });
        step(client, 140, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "wetness-details-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.set(true));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "wetness-details-on");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(2));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "wetness-details-high");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.set(1));
    }

    private static void buildWetnessSecondaryAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -12 119 -28 12 119 12 stone");
        command(client, "fill -8 125 2 8 125 10 stone");
        command(client, "fill -8 120 10 8 124 10 white_wool");
        command(client, "fill -8 120 2 -8 124 10 stone");
        command(client, "fill 8 120 2 8 124 10 stone");
        command(client, "setblock 0 124 6 minecraft:glowstone");
        command(client, "tp @s 0.5 120.2 -20.5 0 6");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.set(1.0f);
            CausticaConfig.Rt.Weather.WETNESS_STRENGTH.set(1.0f);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(1.0f);
            CausticaConfig.Rt.Weather.WETNESS_SECONDARY_PROBE.set(false);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
        });
        step(client, 140, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "wetness-secondary-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WETNESS_SECONDARY_PROBE.set(true));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "wetness-secondary-on");
    }

    private static void buildUnderwaterShaftsAb(Minecraft client) {
        prepareOverworld(client, "4000");
        command(client, "gamemode spectator");
        command(client, "forceload add 304 -32 336 0");
        command(client, "fill 312 119 -20 328 125 4 stone");
        command(client, "fill 313 120 -19 327 124 3 water");
        command(client, "fill 313 125 -19 327 125 3 air");
        command(client, "fill 316 120 -12 324 120 -4 stone");
        command(client, "fill 318 120 -8 322 120 -8 stone");
        command(client, "tp @s 314.5 121.0 -8.0 -90 -8");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.GODRAYS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(2);
            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.set(1.5f);
            CausticaConfig.Rt.Weather.UNDERWATER_GODRAYS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.set(2);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.002f);
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "underwater-shafts-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.UNDERWATER_GODRAYS_ENABLED.set(true));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "underwater-shafts-on");
        step(client, 1, () -> CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(0));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "underwater-shafts-low");
        step(client, 1, () -> CausticaConfig.Rt.Weather.GODRAY_QUALITY.set(2));
    }

    private static void buildWeatherWrapAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "tp @s 0.5 140.0 0.5 0 -35");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.85f);
            CausticaConfig.Rt.Weather.WIND_SPEED.set(48.0f);
            CausticaConfig.Rt.Weather.WIND_DIRECTION.set(45.0f);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.PRECISION_WRAP.set(false);
        });
        step(client, 120, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        step(client, 0, () -> {
            long hugeTicks = 2_000_000_000L;
            setGameTime(client, hugeTicks);
            logWeatherWrap(client, hugeTicks, "wrap-off");
        });
        step(client, 4, () -> capture(client, "precision-wrap-off"));
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.PRECISION_WRAP.set(true);
            long hugeTicks = 2_000_000_000L;
            setGameTime(client, hugeTicks);
            logWeatherWrap(client, hugeTicks, "wrap-on");
        });
        step(client, 4, () -> capture(client, "precision-wrap-on"));
    }

    private static void buildMaterialsIdeas(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "gamemode spectator");
        command(client, "forceload add 496 -16 624 16");
        command(client, "fill 496 119 -8 624 119 8 stone");
        command(client, "fill 496 120 -8 624 126 -8 stone");
        command(client, "fill 496 120 8 624 126 8 stone");
        command(client, "fill 504 118 -3 508 118 3 stone");
        command(client, "fill 504 119 -3 508 119 3 water");
        command(client, "fill 510 120 -7 510 124 7 glass");
        command(client, "fill 513 120 2 515 123 4 ice");
        command(client, "tp @s 502.5 121.3 -6.0 -105 12");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Materials.TAIL_MIPS.set(true);
            CausticaConfig.Rt.Materials.PARALLAX_ENABLED.set(true);
            CausticaConfig.Rt.Materials.PARALLAX_QUALITY.set(1);
            CausticaConfig.Rt.Materials.PARALLAX_DEPTH.set(0.05f);
            CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION.set(true);
            CausticaConfig.Rt.Materials.DIELECTRIC_GGX.set(true);
            CausticaConfig.Rt.Materials.WATER_PBR.set(true);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });

        command(client, "tp @s 502.5 121.3 -6.0 -105 12");
        step(client, 30, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Materials.PARALLAX_ENABLED.set(false));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "parallax-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.PARALLAX_ENABLED.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "parallax-on");
        step(client, 0, () -> CausticaConfig.Rt.Materials.PARALLAX_QUALITY.set(2));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "parallax-high");
        step(client, 0, () -> CausticaConfig.Rt.Materials.PARALLAX_QUALITY.set(1));

        command(client, "tp @s 500.5 121.5 0.5 -90 8");
        step(client, 30, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Materials.TAIL_MIPS.set(false));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "tail-mips-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.TAIL_MIPS.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "tail-mips-on");

        command(client, "tp @s 503.0 120.2 -4.5 -42 18");
        step(client, 30, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Materials.WATER_PBR.set(false));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "water-pbr-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.WATER_PBR.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "water-pbr-on");
        step(client, 0, () -> CausticaConfig.Rt.Materials.DIELECTRIC_GGX.set(false));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "dielectric-ggx-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.DIELECTRIC_GGX.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "dielectric-ggx-on");

        command(client, "tp @s 507.5 121.3 0.5 -90 0");
        step(client, 30, () -> {
        });
        step(client, 0, () -> CausticaConfig.Rt.Materials.DIELECTRIC_GGX.set(false));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "glass-ggx-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.DIELECTRIC_GGX.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "glass-ggx-on");

        command(client, "time set 18000");
        command(client, "tp @s 511.5 121.5 3.5 -90 0");
        step(client, 0, () -> {
            CausticaConfig.Rt.Exposure.MODE.set("manual");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(-13.0f);
            CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION.set(false);
        });
        step(client, 30, () -> {
        });
        step(client, 5, () -> {
        });
        captureWithDebug(client, "dielectric-emission-off");
        step(client, 0, () -> CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION.set(true));
        step(client, 15, () -> {
        });
        captureWithDebug(client, "dielectric-emission-on");
    }

    private static void buildWavingFoliageAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -4 16 20");
        command(client, "fill -10 118 -4 10 118 20 stone");
        command(client, "fill -10 119 -4 10 119 20 grass_block");
        // Oak and birch canopies close to the camera, plus a cherry canopy behind them.
        command(client, "fill -6 120 10 -6 124 10 oak_log");
        command(client, "fill -9 124 7 -3 128 13 oak_leaves");
        command(client, "fill 6 120 10 6 124 10 birch_log");
        command(client, "fill 3 124 7 9 128 13 birch_leaves");
        command(client, "fill 0 120 15 0 123 15 cherry_log");
        command(client, "fill -3 123 12 3 127 18 cherry_leaves");
        // Foreground grass, flowers, crops, and a vine-covered pillar.
        command(client, "fill -8 120 1 -4 120 4 short_grass");
        command(client, "fill -3 120 1 0 120 4 tall_grass");
        command(client, "setblock -6 120 2 minecraft:poppy");
        command(client, "setblock -2 120 2 minecraft:dandelion");
        command(client, "setblock -7 120 4 minecraft:cornflower");
        command(client, "setblock -1 120 4 minecraft:allium");
        command(client, "fill 2 120 1 6 120 5 farmland");
        command(client, "fill 2 121 1 6 121 5 wheat[age=7]");
        command(client, "fill 8 120 4 8 125 4 stone");
        for (int y = 120; y <= 125; y++) {
            command(client, "setblock 8 " + y + " 3 minecraft:vine[south=true]");
        }
        command(client, "tp @s 0.5 120.0 0.5 0 -10");
        step(client, 220, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.WIND_SPEED.set(10.0f);
            CausticaConfig.Rt.Weather.WIND_DIRECTION.set(45.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.World.WavingFoliage.ENABLED.set(true);
            CausticaConfig.Rt.World.WavingFoliage.RADIUS.set(28);
            CausticaConfig.Rt.World.WavingFoliage.STRENGTH.set(1.0f);
            CausticaConfig.Rt.World.WavingFoliage.QUALITY.set(1);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 60, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "waving-foliage-wind-a");
        step(client, 20, () -> {
        });
        captureWithDebug(client, "waving-foliage-wind-b");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WIND_SPEED.set(0.0f));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "waving-foliage-wind-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.WIND_SPEED.set(10.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.85f);
        });
        step(client, 30, () -> {
        });
        captureWithDebug(client, "waving-foliage-storm");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.World.WavingFoliage.RADIUS.set(8);
        });
        step(client, 80, () -> {
        });
        captureWithDebug(client, "waving-foliage-radius-8");
        step(client, 1, () -> CausticaConfig.Rt.World.WavingFoliage.RADIUS.set(28));
        step(client, 80, () -> {
        });
        captureWithDebug(client, "waving-foliage-radius-28");
        step(client, 1, () -> CausticaConfig.Rt.World.WavingFoliage.ENABLED.set(false));
        step(client, 25, () -> {
        });
        captureWithDebug(client, "waving-foliage-off");
        step(client, 1, () -> CausticaConfig.Rt.World.WavingFoliage.ENABLED.set(true));
        step(client, 25, () -> {
        });
        captureWithDebug(client, "waving-foliage-on-restored");
    }

    private static void buildAmbientParticlesAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 32 24");
        command(client, "fill -12 118 -12 30 118 22 stone");
        command(client, "fill -12 119 -12 30 119 22 grass_block");
        // Wetland pond and grass/flower hosts for night fireflies.
        command(client, "fill -3 119 5 3 119 11 water");
        command(client, "fill -5 120 1 5 120 3 short_grass");
        command(client, "fill -4 120 4 4 120 4 short_grass");
        command(client, "setblock -4 120 4 minecraft:poppy");
        command(client, "setblock -2 120 4 minecraft:dandelion");
        command(client, "setblock 1 120 4 minecraft:cornflower");
        command(client, "setblock 3 120 4 minecraft:allium");
        // Species-coloured canopies close to the camera (oak, birch, cherry).
        command(client, "fill -6 120 10 -6 121 10 oak_log");
        command(client, "fill -9 122 7 -3 126 13 oak_leaves");
        command(client, "fill 6 120 10 6 121 10 birch_log");
        command(client, "fill 3 122 7 9 126 13 birch_leaves");
        command(client, "fill 0 120 14 0 121 14 cherry_log");
        command(client, "fill -3 121 12 3 125 17 cherry_leaves");
        // Falling-water column over a pool for waterfall mist.
        command(client, "fill 5 119 6 9 119 10 water");
        command(client, "fill 7 120 8 7 123 8 water");
        // Enclosed cave chamber with water floor, stone ceiling, and glowstone lighting for drips.
        command(client, "fill 17 118 -11 29 128 0 stone");
        command(client, "fill 19 120 -9 27 126 -2 air");
        command(client, "fill 19 119 -9 27 119 -2 water");
        command(client, "setblock 20 125 -3 minecraft:glowstone");
        command(client, "setblock 26 125 -8 minecraft:glowstone");
        command(client, "tp @s 0.5 120.0 0.5 0 8");
        step(client, 160, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.WIND_SPEED.set(10.0f);
            CausticaConfig.Rt.Weather.WIND_DIRECTION.set(45.0f);
            CausticaConfig.Rt.Weather.FOG_ENABLED.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.World.AmbientParticles.ENABLED.set(true);
            CausticaConfig.Rt.World.AmbientParticles.LEAVES.set(true);
            CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.set(true);
            CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.set(true);
            CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.set(true);
            CausticaConfig.Rt.World.AmbientParticles.DENSITY.set(1.0f);
            CausticaConfig.Rt.World.AmbientParticles.RADIUS.set(32);
            CausticaConfig.Rt.World.AmbientParticles.QUALITY.set(1);
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 120, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ambient-leaves-wind-on");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WIND_SPEED.set(0.0f));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "ambient-leaves-wind-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.WIND_SPEED.set(10.0f));
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.LEAVES.set(false));
        step(client, 10, () -> {
        });
        captureWithDebug(client, "ambient-leaves-off");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.LEAVES.set(true));
        step(client, 90, () -> {
        });
        captureWithDebug(client, "ambient-leaves-on-restored");
        command(client, "tp @s 2.5 120.0 2.5 -35 5");
        step(client, 120, () -> {
        });
        captureWithDebug(client, "ambient-waterfalls-on");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.set(false));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ambient-waterfalls-off");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "ambient-waterfalls-on-restored");
        command(client, "tp @s 0.5 120.0 0.5 0 4");
        command(client, "time set 18000");
        step(client, 1, () -> {
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(0.0f);
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ambient-fireflies-night-on");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.set(false));
        step(client, 25, () -> {
        });
        captureWithDebug(client, "ambient-fireflies-night-off");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "ambient-fireflies-night-on-restored");
        command(client, "time set 6000");
        step(client, 1, () -> CausticaConfig.Rt.Exposure.MODE.set("auto"));
        step(client, 120, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ambient-fireflies-day");
        command(client, "tp @s 23.5 121.0 -8.5 0 -18");
        step(client, 1, () -> CausticaConfig.Rt.Exposure.MODE.set("auto"));
        step(client, 140, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ambient-drips-on");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.set(false));
        step(client, 90, () -> {
        });
        captureWithDebug(client, "ambient-drips-off");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.set(true));
        step(client, 160, () -> {
        });
        captureWithDebug(client, "ambient-drips-on-restored");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.ENABLED.set(false));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ambient-all-off");
        step(client, 1, () -> CausticaConfig.Rt.World.AmbientParticles.ENABLED.set(true));
        step(client, 80, () -> {
        });
        captureWithDebug(client, "ambient-all-on-restored");
    }

    private static void buildConnectedTexturesAb(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -12 -12 12 12");
        command(client, "fill -10 119 -10 10 119 10 stone");
        // Clear glass wall with a lit backdrop so refraction and reflections read clearly.
        command(client, "fill -2 120 6 2 122 6 glass");
        command(client, "fill -3 120 9 3 122 9 stone");
        command(client, "setblock 0 121 9 minecraft:sea_lantern");
        // Stained glass wall beside it.
        command(client, "fill 4 120 6 8 122 6 cyan_stained_glass");
        command(client, "fill 4 120 9 8 122 9 stone");
        // Bookshelf wall facing west.
        command(client, "fill 6 120 -2 6 122 2 bookshelf");
        // Glowing-block wall facing north, with a water pool in front for reflections.
        command(client, "fill -3 120 -6 -1 121 -6 sea_lantern");
        command(client, "fill 0 120 -6 2 121 -6 redstone_lamp[lit=true]");
        command(client, "fill -3 122 -6 -1 123 -6 copper_bulb[lit=true]");
        command(client, "fill 0 122 -6 2 123 -6 glowstone");
        command(client, "fill -3 120 -7 2 123 -7 redstone_block");
        command(client, "fill -3 120 -5 2 120 -3 water");
        command(client, "tp @s 0.5 120.0 2.5 0 0");
        step(client, 140, () -> {
            CausticaConfig.Rt.Weather.WIND_SPEED.set(0.0f);
            CausticaConfig.Rt.World.WavingFoliage.ENABLED.set(false);
            CausticaConfig.Rt.World.AmbientParticles.ENABLED.set(false);
            CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(true);
            CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.set(
                    CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.defaultValue());
            CausticaConfig.Rt.Exposure.MODE.set("auto");
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 80, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "ctm-glass-on");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-glass-off");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-glass-on-restored");
        command(client, "tp @s 6.5 120.0 2.5 0 0");
        step(client, 40, () -> {
        });
        captureWithDebug(client, "ctm-stained-glass-on");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-stained-glass-off");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-stained-glass-on-restored");
        command(client, "tp @s 2.5 120.0 0.5 -90 0");
        step(client, 40, () -> {
        });
        captureWithDebug(client, "ctm-bookshelf-on");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.set(
                java.util.List.of("*_glass")));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-bookshelf-list-glass-only");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.set(
                CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.defaultValue()));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-bookshelf-list-restored");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-bookshelf-off");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-bookshelf-on-restored");
        command(client, "tp @s 0.5 120.0 -1.0 180 -15");
        step(client, 40, () -> {
        });
        captureWithDebug(client, "ctm-glowing-on");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(false));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-glowing-off");
        step(client, 1, () -> CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.set(true));
        step(client, 30, () -> {
        });
        captureWithDebug(client, "ctm-glowing-on-restored");
    }

    private static void buildRainFixes(Minecraft client) {
        prepareOverworld(client, "6000");
        command(client, "forceload add -16 -16 16 16");
        command(client, "fill -16 119 -16 16 119 16 grass_block");
        command(client, "fill -8 119 -8 8 119 8 stone");
        command(client, "fill -12 120 8 -8 123 8 stone");
        command(client, "fill 8 120 6 8 124 6 stone");
        // Low glowstone lamps give puddles a sharp specular source so ripple normals read clearly.
        command(client, "setblock -3 120 4 minecraft:glowstone");
        command(client, "setblock 3 120 4 minecraft:glowstone");
        command(client, "weather rain");
        command(client, "tp @s 0.5 120.0 0.5 0 4");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.RAIN_WETNESS.set(true);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.65f);
            CausticaConfig.Rt.Weather.WETNESS_BUILD_SECONDS.set(1.0f);
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(false);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(28.0f);
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
        });
        step(client, 160, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "vanilla-particles-on");
        step(client, 1, () -> CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(true));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "vanilla-particles-off");
        step(client, 1, () -> CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(false));
        step(client, 60, () -> {
        });
        captureWithDebug(client, "vanilla-fallback");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.REALISTIC_RAIN.set(true);
            CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.set(true);
        });
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(false));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "streaks-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(16.0f);
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(1);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "streak-distance-16");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(28.0f));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "streak-distance-28");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(48.0f));
        step(client, 40, () -> {
        });
        captureWithDebug(client, "streak-distance-48");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(28.0f);
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(2);
        });
        step(client, 40, () -> {
        });
        captureWithDebug(client, "streak-quality-high");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.set(1);
            CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.set(28.0f);
            CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.set(true);
        });
        command(client, "tp @s 0.5 120.0 0.5 0 32");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.9f);
            CausticaConfig.Rt.Weather.PUDDLE_RIPPLE_STRENGTH.set(1.0f);
        });
        step(client, 40, () -> {
        });
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(false));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ripples-off");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.set(true);
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(0);
        });
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ripples-low");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(1));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ripples-medium");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(2));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "ripples-high");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.set(1);
            CausticaConfig.Rt.Weather.PUDDLE_RIPPLE_STRENGTH.set(0.5f);
        });
        command(client, "kill @e[type=minecraft:armor_stand]");
        command(client, "tp @s 0.5 120.5 0.5 15 32");
        command(client, "summon minecraft:armor_stand 0.5 120.0 4.5");
        step(client, 30, () -> CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER.set(false));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "entity-wetness-continuous");
        step(client, 1, () -> CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER.set(true));
        step(client, 20, () -> {
        });
        captureWithDebug(client, "entity-shelter-blocking");
        step(client, 1, () -> {
            CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER.set(false);
            CausticaConfig.Rt.Weather.PUDDLE_COVERAGE.set(0.65f);
        });
    }

    private static long nextLightningPeakTick(Minecraft client, long startTick, int horizonTicks) {
        long seed = client.level.dimension().identifier().hashCode();
        WeatherSystem.Tuning tuning = WeatherSystem.Tuning.fromConfig();
        long bestTick = -1L;
        float best = 0.0f;
        for (int offset = 0; offset <= horizonTicks; offset++) {
            long tick = startTick + offset;
            WeatherState state = WeatherSystem.compute("manual", 1.0f, 1.0f, false, tick, seed,
                    0.0, 0.0, 0.0, client.level.getSeaLevel(), tuning);
            if (state.lightning() > best) {
                best = state.lightning();
                bestTick = tick;
            }
        }
        CausticaMod.LOGGER.info("visual test lightning peak tick={} intensity={}", bestTick, best);
        return bestTick >= 0L && best >= 0.35f ? bestTick : -1L;
    }

    private static void buildCloudTransition(Minecraft client) {
        prepareOverworld(client, "3000");
        command(client, "gamemode spectator");
        command(client, "forceload add 136 136 264 264");
        command(client, "fill 140 150 140 260 150 260 stone");
        command(client, "tp @s 200.5 151.0 200.5 0 -30");
        step(client, 30, () -> {
            CausticaConfig.Rt.Weather.MODE.set("manual");
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.TRANSITION_SECONDS.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUDS_ENABLED.set(true);
            CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.set(false);
            CausticaConfig.Rt.Weather.CLOUD_QUALITY.set(1);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
            CausticaConfig.Rt.Weather.CLOUD_COVERAGE.set(0.35f);
            CausticaConfig.Rt.Weather.CLOUD_DENSITY.set(0.50f);
            CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.set(0.65f);
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(false);
            CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS.set(2.0f);
            CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE.set(true);
            CausticaConfig.Rt.Weather.FOG_DENSITY.set(0.0001f);
        });
        step(client, 100, () -> {
        });
        step(client, 0, () -> freezeExposure(client));
        step(client, 5, () -> {
        });
        captureWithDebug(client, "cloud-transition-baseline");

        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.85f);
        });
        captureWithDebug(client, "cloud-transition-smoothing-off-jump");

        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
        });
        step(client, 20, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(true);
            CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE.set(true);
        });
        step(client, 10, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(1.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.85f);
        });
        captureWithDebug(client, "cloud-transition-smoothing-on-early");
        step(client, 100, () -> {
        });
        captureWithDebug(client, "cloud-transition-smoothing-on-settled");

        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(false);
            CausticaConfig.Rt.Weather.MANUAL_RAIN.set(0.0f);
            CausticaConfig.Rt.Weather.MANUAL_THUNDER.set(0.0f);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(1);
        });
        step(client, 20, () -> {
        });
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(2);
        });
        captureWithDebug(client, "cloud-transition-type-on-early");
        step(client, 100, () -> {
        });
        captureWithDebug(client, "cloud-transition-type-on-settled");
        step(client, 0, () -> {
            CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS.set(20.0f);
            CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE.set(true);
            CausticaConfig.Rt.Weather.CLOUD_TYPE.set(0);
        });
    }

    private static void setGameTime(Minecraft client, long ticks) {
        if (client.level != null && client.level.getLevelData() instanceof ClientLevel.ClientLevelData data) {
            data.setGameTime(ticks);
        }
    }

    private static void logWeatherWrap(Minecraft client, long ticks, String label) {
        long seed = client.level.dimension().identifier().hashCode();
        WeatherState state = WeatherSystem.compute("manual", 0.0f, 0.0f, false, ticks, seed,
                0.0, 0.0, 0.0, client.level.getSeaLevel(), WeatherSystem.Tuning.fromConfig());
        CausticaMod.LOGGER.info(
                "visual test weather wrap {}: ticks={} windOffset=({}, {}) animationSeconds={} rainTime={}",
                label, ticks, state.windOffsetX(), state.windOffsetZ(),
                state.animationSeconds(), state.rainTime());
    }

    private static void setPlayerRotation(Minecraft client, float yaw, float pitch) {
        client.player.setYRot(yaw);
        client.player.setXRot(pitch);
        client.player.setYHeadRot(yaw);
        client.player.yRotO = yaw;
        client.player.xRotO = pitch;
    }

    private static void freezeExposure(Minecraft client) {
        if ("accept".equals(SCENARIO)) {
            return;
        }
        RtExposure exposure = RtComposite.INSTANCE.exposure();
        float ev = exposure.currentAppliedEv();
        if (Float.isFinite(ev)) {
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(ev);
            CausticaConfig.Rt.Exposure.MODE.set("manual");
            CausticaMod.LOGGER.info("visual test froze exposure at {} EV", ev);
        }
    }

    /** Adjusts the frozen manual EV without leaking a manual-ev bias into the auto-exposure full run. */
    private static void setFrozenManualEv(float ev) {
        if (!"accept".equals(SCENARIO)) {
            CausticaConfig.Rt.Exposure.MANUAL_EV.set(ev);
        }
    }

    private static void captureWithDebug(Minecraft client, String name) {
        step(client, 0, () -> {
            client.debugEntries.setOverlayVisible(false);
            logState(client, name);
        });
        step(client, 2, () -> capture(client, name));
        step(client, 0, () -> {
            if (client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
            enableModDebugEntries(client);
            client.debugEntries.setOverlayVisible(true);
        });
        step(client, 3, () -> {
            logState(client, name + "-debug");
            capture(client, name + "-debug");
        });
        step(client, 0, () -> {
            client.debugEntries.setOverlayVisible(false);
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
    }

    private static void enableModDebugEntries(Minecraft client) {
        for (var id : java.util.List.of(RtExposureDebugEntry.ID, RtFeatureDebugEntry.ID)) {
            if (!client.debugEntries.isCurrentlyEnabled(id)) {
                client.debugEntries.setStatus(id, DebugScreenEntryStatus.IN_OVERLAY);
            }
        }
    }

    private static void command(Minecraft client, String command) {
        step(client, 3, () -> {
            client.player.connection.sendCommand(command);
            CausticaMod.LOGGER.info("visual test command: /{}", command);
        });
    }

    private static void step(Minecraft client, int delayTicks, Runnable action) {
        if (delayTicks > 0) {
            STEPS.add(new Step(delayTicks, () -> {
            }));
        }
        STEPS.add(new Step(0, action));
    }

    private static void startBurst(String name, int frames, int stride) {
        burstName = name;
        burstRemaining = frames;
        burstFrame = 0;
        burstStride = Math.max(stride, 1);
        burstTick = 0;
        CausticaMod.LOGGER.info("visual test burst start {} frames={} stride={}", name, frames, burstStride);
    }

    private static void captureBurstFrame(Minecraft client, String name, int index) {
        String scenario = SCENARIO.replaceAll("[^a-z0-9_-]+", "-");
        String fileName = String.format("burst-%s-%s-f%03d.png", scenario, name, index);
        pendingScreenshots++;
        Screenshot.grab(client.gameDirectory, fileName, client.gameRenderer.mainRenderTarget(), 1,
                message -> pendingScreenshots = Math.max(0, pendingScreenshots - 1));
    }

    private static void capture(Minecraft client, String name) {
        String scenario = SCENARIO.replaceAll("[^a-z0-9_-]+", "-");
        String fileName = String.format("%02d-%s-%s.png", ++screenshotSerial, scenario, name);
        pendingScreenshots++;
        Screenshot.grab(client.gameDirectory, fileName, client.gameRenderer.mainRenderTarget(), 1,
                message -> {
                    pendingScreenshots = Math.max(0, pendingScreenshots - 1);
                    CausticaMod.LOGGER.info("visual test screenshot: {}", message.getString());
                });
        CausticaMod.LOGGER.info("visual test requested screenshot {} fps={} window={}x{}",
                fileName, client.getFps(),
                client.getWindow().getWidth(), client.getWindow().getHeight());
    }

    private static void logState(Minecraft client, String label) {
        RtComposite composite = RtComposite.INSTANCE;
        if (composite.hasFailed()) {
            CausticaMod.LOGGER.info("visual test {}: RT failed", label);
            return;
        }
        RtExposure exposure = composite.exposure();
        boolean underwater = client.player.isEyeInFluid(FluidTags.WATER);
        RtTerrain terrain = RtTerrain.currentOrNull();
        String lod = terrain == null ? "not-ready" : terrain.lodStats().toString();
        String dimension = client.level == null ? "none" : client.level.dimension().identifier().toString();
        String skyMode = SkyEnvironment.skyModeName(SkyEnvironment.skyMode(
                client.level == null ? null : dimension));
        CausticaMod.LOGGER.info(
                "visual test {}: dimension={} skyMode={} pos=({}, {}, {}) eyeY={} underwater={} fps={} window={}x{} exposure={} lod={}",
                label, dimension, skyMode,
                client.player.getX(), client.player.getY(), client.player.getZ(),
                client.player.getEyeY(), underwater, client.getFps(),
                client.getWindow().getWidth(), client.getWindow().getHeight(),
                exposure.ready() ? exposure.debugSummaryLine() : "not-ready", lod);
        CausticaMod.LOGGER.info(
                "visual test {}: rainMode={} realisticRain={} rainWetness={} manualRain={} snowEnabled={} precipQuality={} causticsEnabled={} causticQuality={} waterWaves={} fogEnabled={} fogDensity={} fogQuality={} fogTail={} fogOcclusion={} fogHalfResEnabled={} fogHalfResQuality={} localLightConesEnabled={} localLightConesStrength={} caveDust={} caveDustDensity={} godRays={} godRayQuality={} godRayStrength={} cloudsEnabled={} cloudQuality={} cloudType={} cloudShadowStrength={} cloudTransmittanceMapEnabled={} cloudTransmittanceMapQuality={} cloudFastHigh={} sunSize={} sunQuality={} sunCorona={}",
                label,
                CausticaConfig.Rt.Weather.MODE.get(),
                CausticaConfig.Rt.Weather.REALISTIC_RAIN.get(),
                CausticaConfig.Rt.Weather.RAIN_WETNESS.get(),
                CausticaConfig.Rt.Weather.MANUAL_RAIN.get(),
                CausticaConfig.Rt.Weather.SNOW_ENABLED.get(),
                CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.get(),
                CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.get(),
                CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.get(),
                CausticaConfig.Rt.Composite.WATER_WAVES.get(),
                CausticaConfig.Rt.Weather.FOG_ENABLED.get(),
                CausticaConfig.Rt.Weather.FOG_DENSITY.get(),
                CausticaConfig.Rt.Weather.FOG_QUALITY.get(),
                CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.get() ? "on" : "off",
                CausticaConfig.Rt.Weather.FOG_OCCLUSION.get(),
                CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.get(),
                CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.get(),
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.get(),
                CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.get(),
                CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.get(),
                CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.get(),
                CausticaConfig.Rt.Weather.GODRAYS_ENABLED.get(),
                CausticaConfig.Rt.Weather.GODRAY_QUALITY.get(),
                CausticaConfig.Rt.Weather.GODRAY_STRENGTH.get(),
                CausticaConfig.Rt.Weather.CLOUDS_ENABLED.get(),
                CausticaConfig.Rt.Weather.CLOUD_QUALITY.get(),
                CausticaConfig.Rt.Weather.CLOUD_TYPE.get(),
                CausticaConfig.Rt.Weather.CLOUD_SHADOW_STRENGTH.get(),
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.get(),
                CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.get(),
                CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.get(),
                CausticaConfig.Rt.Sky.SUN_SIZE.get(),
                CausticaConfig.Rt.Sky.SUN_QUALITY.get(),
                CausticaConfig.Rt.Sky.SUN_CORONA.get());
        CausticaMod.LOGGER.info(
                "visual test {}: lodEmissive={} lodSideMaterials={} lodSlopeNormals={} lodOctree={} lodQuality={} lodDiskCache={} lodCacheMaxMiB={} lodFullDetailChunks={} lodMaxDistanceChunks={} lodDynamicLights={}",
                label,
                CausticaConfig.Rt.Terrain.LOD_EMISSIVE.get(),
                CausticaConfig.Rt.Terrain.LOD_SIDE_MATERIALS.get(),
                CausticaConfig.Rt.Terrain.LOD_SLOPE_NORMALS.get(),
                CausticaConfig.Rt.Terrain.LOD_OCTREE_ENABLED.get(),
                CausticaConfig.Rt.Terrain.LOD_QUALITY.get(),
                CausticaConfig.Rt.Terrain.LOD_DISK_CACHE.get(),
                CausticaConfig.Rt.Terrain.LOD_DISK_CACHE_MAX_MIB.get(),
                CausticaConfig.Rt.Terrain.LOD_FULL_DETAIL_CHUNKS.get(),
                CausticaConfig.Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS.get(),
                CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.get());
        CausticaMod.LOGGER.info(
                "visual test {}: risCandidates={} restirEnabled={} restirQuality={} restirTilePool={} dynamicLightQuality={} restirGiEnabled={} restirGiQuality={} restirGiFullRes={}",
                label,
                CausticaConfig.Rt.Lights.RIS_CANDIDATES.get(),
                CausticaConfig.Rt.Lights.RESTIR_ENABLED.get(),
                CausticaConfig.Rt.Lights.RESTIR_QUALITY.get(),
                CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.get(),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_QUALITY.get(),
                CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.get(),
                CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.get(),
                CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.get());
        CausticaMod.LOGGER.info(
                "visual test {}: precisionWrap={} lightning={} lightningQuality={} wetnessDetails={} wetnessQuality={} wetnessSecondaryProbe={} underwaterGodRays={}",
                label,
                CausticaConfig.Rt.Weather.PRECISION_WRAP.get(),
                CausticaConfig.Rt.Weather.LIGHTNING_ENABLED.get(),
                CausticaConfig.Rt.Weather.LIGHTNING_QUALITY.get(),
                CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.get(),
                CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.get(),
                CausticaConfig.Rt.Weather.WETNESS_SECONDARY_PROBE.get(),
                CausticaConfig.Rt.Weather.UNDERWATER_GODRAYS_ENABLED.get());
        CausticaMod.LOGGER.info(
                "visual test {}: tailMips={} parallax={} parallaxQuality={} parallaxDepth={} dielectricEmission={} dielectricGgx={} waterPbr={}",
                label,
                CausticaConfig.Rt.Materials.TAIL_MIPS.get(),
                CausticaConfig.Rt.Materials.PARALLAX_ENABLED.get(),
                CausticaConfig.Rt.Materials.PARALLAX_QUALITY.get(),
                CausticaConfig.Rt.Materials.PARALLAX_DEPTH.get(),
                CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION.get(),
                CausticaConfig.Rt.Materials.DIELECTRIC_GGX.get(),
                CausticaConfig.Rt.Materials.WATER_PBR.get());
        CausticaMod.LOGGER.info(
                "visual test {}: cloudSmoothTransitions={} cloudTransitionSeconds={} cloudBlendedStyle={}",
                label,
                CausticaConfig.Rt.Weather.CLOUD_SMOOTH_TRANSITIONS.get(),
                CausticaConfig.Rt.Weather.CLOUD_TRANSITION_SECONDS.get(),
                CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE.get());
        CausticaMod.LOGGER.info(
                "visual test {}: restirDisocclusionBoost={} restirSpatialNormalThreshold={} restirSpatialDepthThreshold={} restirVisibilityReuse={}",
                label,
                CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.get(),
                CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.get(),
                CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.get(),
                CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.get());
        CausticaMod.LOGGER.info(
                "visual test {}: suppressVanillaParticles={} rainStreaks={} rainStreakDistance={} rainStreakQuality={} rainRipples={} rainRippleQuality={} rainEntityShelter={}",
                label,
                CausticaConfig.Rt.Weather.SUPPRESS_VANILLA_PARTICLES.get(),
                CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.get(),
                CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.get(),
                CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.get(),
                CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.get(),
                CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.get(),
                CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER.get());
        RtDlssFg.INSTANCE.probeAvailabilityOnce();
        int[] dlssRrRender = RtDlssRr.INSTANCE.activeRenderSize();
        String dlssRrRenderText = dlssRrRender == null ? "none" : dlssRrRender[0] + "x" + dlssRrRender[1];
        int dlssRrQuality = CausticaConfig.Rt.DlssRr.QUALITY.get();
        CausticaMod.LOGGER.info(
                "visual test {}: dlssRrEnabled={} dlssRrReady={} dlssRrQuality={} dlssRrQualityName={} dlssRrRender={} fgEnabled={} fgAvailable={} fps={}",
                label,
                CausticaConfig.Rt.DlssRr.ENABLED.get(),
                RtDlssRr.INSTANCE.isReady(),
                dlssRrQuality,
                dlssQualityName(dlssRrQuality),
                dlssRrRenderText,
                CausticaConfig.Rt.Fg.ENABLED.get(),
                RtDlssFg.INSTANCE.isAvailable(),
                client.getFps());
        CausticaMod.LOGGER.info(
                "visual test {}: restirGiEnabled={} restirGiQuality={} localLightCones={} localLightConeStrength={} lodDynamicLights={} wavingFoliage={} wavingFoliageRadius={} wavingFoliageStrength={} ambientParticles={} connectedTextures={} dynamicLights={} heldItemLighting={} dynamicLightMaxCount={}",
                label,
                formatSettingValue(findSetting(GI_ENABLED_TOML, GI_ENABLED_KEYS)),
                formatSettingValue(findSetting(GI_QUALITY_TOML, GI_QUALITY_KEYS)),
                formatSettingValue(findSetting("fog.local-light-cones.enabled")),
                formatSettingValue(findSetting("fog.local-light-cones.strength")),
                formatSettingValue(findSetting("terrain.lod.dynamic-lights")),
                formatSettingValue(findSetting("world.waving-foliage.enabled")),
                formatSettingValue(findSetting("world.waving-foliage.radius")),
                formatSettingValue(findSetting("world.waving-foliage.strength")),
                formatSettingValue(findSetting("world.ambient-particles.enabled")),
                formatSettingValue(findSetting("materials.connected-textures.enabled")),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHTS.get(),
                CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.get(),
                CausticaConfig.Rt.Lights.DYNAMIC_LIGHT_MAX_COUNT.get());
        CausticaMod.LOGGER.info(
                "visual test {}: wavingFoliage={} wavingFoliageRadius={} wavingFoliageStrength={} wavingFoliageQuality={} foliageStats={}",
                label,
                CausticaConfig.Rt.World.WavingFoliage.ENABLED.get(),
                CausticaConfig.Rt.World.WavingFoliage.RADIUS.get(),
                CausticaConfig.Rt.World.WavingFoliage.STRENGTH.get(),
                CausticaConfig.Rt.World.WavingFoliage.QUALITY.get(),
                terrain == null ? "not-ready" : terrain.foliageDebugSummary());
        CausticaMod.LOGGER.info(
                "visual test {}: ambientParticles={} leaves={} fireflies={} waterfalls={} caveDrips={} density={} radius={} quality={} ambientStats={} {}",
                label,
                CausticaConfig.Rt.World.AmbientParticles.ENABLED.get(),
                CausticaConfig.Rt.World.AmbientParticles.LEAVES.get(),
                CausticaConfig.Rt.World.AmbientParticles.FIREFLIES.get(),
                CausticaConfig.Rt.World.AmbientParticles.WATERFALLS.get(),
                CausticaConfig.Rt.World.AmbientParticles.CAVE_DRIPS.get(),
                CausticaConfig.Rt.World.AmbientParticles.DENSITY.get(),
                CausticaConfig.Rt.World.AmbientParticles.RADIUS.get(),
                CausticaConfig.Rt.World.AmbientParticles.QUALITY.get(),
                dev.comfyfluffy.caustica.rt.ambient.AmbientParticleSystem.INSTANCE.debugSummary(),
                composite.dynamicLightDebugSummary());
        CausticaMod.LOGGER.info(
                "visual test {}: connectedTextures={} connectedTexturesBlocks={} {}",
                label,
                CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_ENABLED.get(),
                CausticaConfig.Rt.Materials.CONNECTED_TEXTURES_BLOCKS.get(),
                dev.comfyfluffy.caustica.rt.terrain.ConnectedTextures.debugSummary());
    }

    private static void finish(Minecraft client) {
        finished = true;
        CausticaMod.LOGGER.info("visual test finished: {}", SCENARIO);
        client.stop();
    }

    private static void fail(Minecraft client, String reason) {
        finished = true;
        CausticaMod.LOGGER.error("visual test failed: {}: {}", SCENARIO, reason);
        client.stop();
    }

    private record Step(int delayTicks, Runnable action) {
    }
}
