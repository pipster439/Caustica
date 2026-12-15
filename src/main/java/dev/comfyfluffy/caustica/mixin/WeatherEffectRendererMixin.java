package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.weather.VanillaRainSuppression;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla weather columns while Caustica's RT precipitation path owns the frame.
 *
 * <p>Extraction is skipped so vanilla column instances are not built for an unused weather target,
 * and render is skipped defensively for any direct caller. Both checks use
 * {@link VanillaRainSuppression#shouldSuppressVanillaRain()}, which stays false when realistic rain
 * is disabled so {@code VanillaRainFallback} keeps drawing vanilla precipitation over the RT image.
 */
@Mixin(WeatherEffectRenderer.class)
public abstract class WeatherEffectRendererMixin {
    @Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true)
    private void caustica$suppressVanillaWeatherExtract(ClientLevel level, float partialTick,
            Vec3 cameraPos, WeatherRenderState renderState, CallbackInfo ci) {
        if (VanillaRainSuppression.shouldSuppressVanillaRain()) {
            if (renderState != null) {
                renderState.reset();
            }
            ci.cancel();
        }
    }

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void caustica$suppressVanillaWeatherRender(Vec3 cameraPos, WeatherRenderState renderState,
            CallbackInfo ci) {
        if (VanillaRainSuppression.shouldSuppressVanillaRain()) {
            ci.cancel();
        }
    }
}
