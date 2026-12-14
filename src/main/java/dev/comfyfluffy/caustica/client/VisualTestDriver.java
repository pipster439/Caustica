package dev.comfyfluffy.caustica.client;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.tags.FluidTags;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Opt-in scene driver for repeatable in-game visual checks. It is dormant unless
 * {@code -Dcaustica.visualTest=<scenario>} is present.
 */
public final class VisualTestDriver {
    private static final String SCENARIO = System.getProperty("caustica.visualTest", "");
    private static final Deque<Step> STEPS = new ArrayDeque<>();

    private static boolean initialized;
    private static boolean finished;
    private static int waitTicks;
    private static int screenshotSerial;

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
        if (client.level == null || client.player == null || client.getConnection() == null) {
            initialized = false;
            waitTicks = 0;
            return;
        }
        if (!initialized) {
            initialized = true;
            waitTicks = 80;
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
            case "rain" -> buildRain(client);
            case "rain-ab" -> buildRainAb(client);
            default -> {
            }
        }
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
            if (!client.gui.hud.isHidden()) {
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
            if (!client.gui.hud.isHidden()) {
                client.gui.hud.toggle();
            }
        });
        step(client, 40, () -> {
            logState(client, "mainhand-glowstone-near-wall");
            capture(client, "mainhand-glowstone-near-wall");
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
            logState(client, "lod-off");
            capture(client, "lod-off");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(true);
        });
        step(client, 400, () -> {
            logState(client, "lod-on");
            capture(client, "lod-on");
        });
        step(client, 20, () -> {
            CausticaConfig.Rt.Terrain.LOD_ENABLED.set(false);
        });
        step(client, 120, () -> {
            logState(client, "lod-off-after");
            capture(client, "lod-off-after");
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

    private static void capture(Minecraft client, String name) {
        String scenario = SCENARIO.replaceAll("[^a-z0-9_-]+", "-");
        String fileName = String.format("%02d-%s-%s.png", ++screenshotSerial, scenario, name);
        Screenshot.grab(client.gameDirectory, fileName, client.gameRenderer.mainRenderTarget(), 1,
                message -> CausticaMod.LOGGER.info("visual test screenshot: {}", message.getString()));
        CausticaMod.LOGGER.info("visual test requested screenshot {}", fileName);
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
        CausticaMod.LOGGER.info(
                "visual test {}: pos=({}, {}, {}) eyeY={} underwater={} exposure={} lod={}",
                label, client.player.getX(), client.player.getY(), client.player.getZ(),
                client.player.getEyeY(), underwater,
                exposure.ready() ? exposure.debugSummaryLine() : "not-ready", lod);
        CausticaMod.LOGGER.info(
                "visual test {}: rainMode={} realisticRain={} rainWetness={} manualRain={}",
                label,
                CausticaConfig.Rt.Weather.MODE.get(),
                CausticaConfig.Rt.Weather.REALISTIC_RAIN.get(),
                CausticaConfig.Rt.Weather.RAIN_WETNESS.get(),
                CausticaConfig.Rt.Weather.MANUAL_RAIN.get());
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
