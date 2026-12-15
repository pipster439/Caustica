package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.rt.weather.VanillaRainSuppression;
import java.util.Queue;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.WaterDropParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticlesRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses vanilla rain and splash particles while the RT precipitation path is active.
 *
 * <p>{@link WaterDropParticle} is the provider for {@code ParticleTypes.RAIN}; {@code SplashParticle}
 * extends it, so blocking that hierarchy covers both vanilla rain drops and splashes. Existing
 * particles are pruned on tick and extract so enabling RT mid-rain clears them immediately instead
 * of leaving stale drops in the ray-traced particle capture.
 */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {
    @Shadow
    @Final
    private Queue<Particle> particlesToAdd;

    @Inject(method = "add", at = @At("HEAD"), cancellable = true)
    private void caustica$suppressVanillaRainParticle(Particle particle, CallbackInfo ci) {
        if (particle instanceof WaterDropParticle && VanillaRainSuppression.shouldSuppressVanillaRain()) {
            ci.cancel();
        }
    }

    @Inject(method = "tick", at = @At("HEAD"))
    private void caustica$pruneVanillaRainParticlesOnTick(CallbackInfo ci) {
        caustica$pruneVanillaRainParticles();
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void caustica$pruneVanillaRainParticlesOnExtract(ParticlesRenderState renderState, Frustum frustum,
            Camera camera, float partialTick, CallbackInfo ci) {
        caustica$pruneVanillaRainParticles();
    }

    private void caustica$pruneVanillaRainParticles() {
        if (!VanillaRainSuppression.shouldSuppressVanillaRain()) {
            return;
        }
        particlesToAdd.removeIf(particle -> particle instanceof WaterDropParticle);
        for (ParticleGroup<?> group : ((ParticleEngineAccessor) (Object) this).caustica$getParticleGroups().values()) {
            ((ParticleGroupAccessor) (Object) group).caustica$getParticles()
                    .removeIf(particle -> particle instanceof WaterDropParticle);
        }
    }
}
