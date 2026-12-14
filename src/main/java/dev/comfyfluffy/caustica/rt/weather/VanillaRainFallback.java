package dev.comfyfluffy.caustica.rt.weather;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtComposite;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Restores vanilla weather panels when {@code realisticRain} is disabled.
 *
 * <p>The RT path cancels {@code LevelRenderer.render()} at its head, so vanilla never creates its
 * frame-graph weather target or runs {@code WeatherEffectRenderer}. This fallback captures the
 * level projection, fog, camera transform, and extracted weather columns at that seam, then runs the
 * real vanilla renderer over the finished RT color image. Vanilla's weather columns already stop at
 * the motion-blocking height map; the RT guide depth is copied into the main target before this pass
 * so the columns also self-occlude against ray-traced terrain.
 *
 * <p>When vanilla weather is actually drawn, HDR presentation is suppressed for that frame. The UI
 * overlay then composites into the same SDR image and the existing SDR-&gt;PQ path carries both the
 * UI and the weather to a PQ swapchain; HDR presentation resumes as soon as no weather columns are
 * submitted.
 */
public final class VanillaRainFallback {
    private static final Matrix4f MODEL_VIEW = new Matrix4f();

    private static GpuBufferSlice projectionBuffer;
    private static ProjectionType projectionType;
    private static GpuBufferSlice fogBuffer;
    private static Vec3 cameraPos;
    private static WeatherRenderState weatherState;
    private static boolean captured;

    private VanillaRainFallback() {
    }

    /** Capture the vanilla weather inputs while the level projection and fog are still current. */
    public static void capture(CameraRenderState cameraState, Matrix4fc modelViewMatrix,
                               GpuBufferSlice terrainFog, WeatherRenderState state) {
        if (CausticaConfig.Rt.Weather.REALISTIC_RAIN.value()
                || cameraState == null || state == null || terrainFog == null) {
            captured = false;
            return;
        }
        projectionBuffer = RenderSystem.getProjectionMatrixBuffer();
        projectionType = RenderSystem.getProjectionType();
        fogBuffer = terrainFog;
        MODEL_VIEW.set(modelViewMatrix);
        cameraPos = cameraState.pos;
        weatherState = state;
        captured = true;
    }

    /**
     * Draw the captured vanilla weather over {@code main} after the RT composite copied its world
     * image there. The projection is restored because this runs after the level projection has been
     * replaced by the hand projection.
     */
    public static void renderAfterComposite(RenderTarget main) {
        if (!captured) {
            return;
        }
        captured = false;
        if (main == null || main.getColorTextureView() == null || main.getDepthTextureView() == null
                || cameraPos == null || weatherState == null || fogBuffer == null
                || weatherState.intensity <= 0.0f
                || (weatherState.rainColumns.isEmpty() && weatherState.snowColumns.isEmpty())) {
            return;
        }

        GpuBufferSlice previousProjection = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType previousType = RenderSystem.getProjectionType();
        GpuBufferSlice previousFog = RenderSystem.getShaderFog();
        var modelViewStack = RenderSystem.getModelViewStack();
        modelViewStack.pushMatrix();
        try {
            // The level renderer normally installs this transform itself before submitting features,
            // but its HEAD was cancelled. Reset the top of the stack so a caller that left an
            // unrelated transform there cannot shift the weather columns.
            modelViewStack.identity().mul(MODEL_VIEW);
            boolean depthCopied = RtComposite.INSTANCE.copyGuideDepthTo(main);
            RenderSystem.setProjectionMatrix(projectionBuffer, projectionType);
            RenderSystem.setShaderFog(fogBuffer);
            if (!depthCopied) {
                // Keeping the RT scene depth is preferable; if the handoff is unavailable, clearing
                // is the only way to avoid testing weather against an unrelated previous-frame depth.
                RenderSystem.getDevice().createCommandEncoder()
                        .clearDepthTexture(main.getDepthTexture(), 0.0);
            }
            Minecraft.getInstance().levelRenderer.weatherEffectRenderer().render(cameraPos, weatherState);
            RtComposite.INSTANCE.suppressHdrPresentForVanillaRain();
        } finally {
            modelViewStack.popMatrix();
            RenderSystem.setShaderFog(previousFog);
            RenderSystem.setProjectionMatrix(previousProjection, previousType);
        }
    }

    /** Forget a captured frame when the RT window closes without producing a replacement image. */
    public static void discard() {
        captured = false;
    }
}
