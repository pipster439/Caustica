package dev.comfyfluffy.caustica.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import dev.comfyfluffy.caustica.client.VanillaRenderController;
import dev.comfyfluffy.caustica.client.WorldRenderScaler;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtReflex;
import dev.comfyfluffy.caustica.rt.RtUiOverlay;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightCollector;
import dev.comfyfluffy.caustica.rt.overlay.RtWorldOverlay;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.util.LightCoordsUtil;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Brackets the level-rendering section of {@link GameRenderer#render} with the
 * render-scale window: low-res textures are swapped into the main target just
 * before {@code renderLevel} (so the level frame graph, sky, entity outline and
 * post chains all run at reduced resolution) and restored + upscaled right
 * before the pre-GUI depth clear.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {
	@Shadow
	@Final
	private RenderTarget mainRenderTarget;

	// Reset the UI overlay's per-frame clear latch at the very start of the frame (before the world, hand,
	// or GUI render into it).
	@Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("HEAD"))
	private void caustica$beginOverlayFrame(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		RtUiOverlay.beginFrame();
		// Clear the stale HDR-present flag every frame: composite() only runs while a level renders, so on
		// menu frames it would otherwise stay true from the last world frame and present a black HDR image.
		RtComposite.INSTANCE.beginFrame();
		// Reflex RENDERSUBMIT_START: render-graph recording begins here; RENDERSUBMIT_END is set at
		// VulkanGpuSurface.present() HEAD (VulkanGpuSurfaceMixin), just before the real present.
		if (RtReflex.enabled()) {
			long swapchain = RtReflex.INSTANCE.appliedSwapchain();
			if (swapchain != 0L
					&& ((GpuDeviceAccessor) RenderSystem.getDevice()).caustica$getBackend() instanceof VulkanDevice device) {
				RtReflex.INSTANCE.marker(device.vkDevice(), swapchain, RtReflex.MARKER_RENDERSUBMIT_START,
						RtReflex.INSTANCE.currentSimFrameId());
			}
		}
	}

	@Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V", at = @At("TAIL"))
	private void caustica$endRtFrameStats(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		RtComposite.INSTANCE.finalizeDisplayIfPending(this.mainRenderTarget);
		RtComposite.INSTANCE.endFrame();
	}

	@Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel(Lnet/minecraft/client/DeltaTracker;)V"))
	private void caustica$beginWorldScale(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.begin(this.mainRenderTarget);
	}

	// When the first-person hand renders into the dedicated HDR hand target, force neutral full
	// lightmap coordinates so the HDR hand composite shader receives clean texture albedo instead
	// of Minecraft's quantized 0-15 lightmap. Fallback frames keep held/dynamic lightmap boosting.
	@ModifyExpressionValue(method = "renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;FLorg/joml/Matrix4fc;)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;getPackedLightCoords(Lnet/minecraft/world/entity/Entity;F)I"))
	private int caustica$rtHandLight(int original) {
		if (RtUiOverlay.isHandRedirectActive()) {
			return LightCoordsUtil.FULL_BRIGHT;
		}
		if (!dev.comfyfluffy.caustica.CausticaConfig.Rt.Lights.HELD_ITEM_LIGHTING.value()) {
			return original;
		}
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) {
			return original;
		}
		int block = LightCoordsUtil.block(original);
		int sky = LightCoordsUtil.sky(original);
		int held = Math.max(DynamicLightCollector.heldItemLightLevel(player.getMainHandItem()),
				DynamicLightCollector.heldItemLightLevel(player.getOffhandItem()));
		int dynamic = RtComposite.INSTANCE.handDynamicLightLevel();
		int boosted = Math.max(block, Math.max(held, dynamic));
		return boosted == block ? original : LightCoordsUtil.pack(boosted, sky);
	}

	// On RT frames, render the first-person hand into its own transparent RGBA8+D32 target so
	// RtComposite lights and composites it into the scene-linear HDR buffer before Bloom and ACES
	// display mapping, and patches gDepth/gMotion for DLSS-FG interpolation while keeping 2D HUD
	// crisp in RtUiOverlay.
	@WrapOperation(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;FLorg/joml/Matrix4fc;)V"))
	private void caustica$redirectHandToOverlay(GameRenderer self, CameraRenderState cameraState, float deltaPartialTick,
			Matrix4fc modelViewMatrix, Operation<Void> original) {
		boolean redirect = RtUiOverlay.enabled();
		boolean hdrHandInWorld = redirect && RtComposite.INSTANCE.isPendingDisplayFinalize();
		// The RT world cancels LevelRenderer.render(), which normally installs the level's cardinal
		// lighting UBO before the hand renders. Restore it so the vanilla item shader uses world
		// lighting instead of the previous frame's GUI lighting.
		self.lighting().setupFor(com.mojang.blaze3d.platform.Lighting.Entry.LEVEL);
		TextureTarget handTarget = null;
		if (hdrHandInWorld) {
			handTarget = RtUiOverlay.beginHandRedirect(this.mainRenderTarget);
		} else if (redirect) {
			RtUiOverlay.beginOutputRedirect(this.mainRenderTarget);
		}
		boolean rendered = false;
		try {
			original.call(self, cameraState, deltaPartialTick, modelViewMatrix);
			rendered = true;
		} finally {
			if (handTarget != null) {
				RtUiOverlay.endHandRedirect();
				RtComposite.INSTANCE.finalizeDisplay(this.mainRenderTarget, rendered ? handTarget : null);
			} else if (redirect) {
				RtUiOverlay.endOutputRedirect();
			}
		}
	}

	// Redirect the screen-effect flush (fire, underwater, view-blocking-block overlays submitted by
	// ScreenEffectRenderer.submit) into the same combined UI overlay as the GUI. Finalizes pending
	// RT display output first in case renderItemInHand was skipped (third person, spectator, F1).
	@WrapOperation(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;renderAllFeatures(Lnet/minecraft/client/renderer/SubmitNodeStorage;)V"))
	private void caustica$redirectScreenEffectsToOverlay(FeatureRenderDispatcher self, SubmitNodeStorage storage,
			Operation<Void> original) {
		RtComposite.INSTANCE.finalizeDisplayIfPending(this.mainRenderTarget);
		boolean redirect = RtUiOverlay.enabled();
		if (redirect) {
			RtUiOverlay.beginOutputRedirect(this.mainRenderTarget);
		}
		try {
			original.call(self, storage);
		} finally {
			if (redirect) {
				RtUiOverlay.endOutputRedirect();
			}
		}
	}

	// Safety net only: the primary end-of-window is caustica$endWorldScaleBeforeHand
	// inside renderLevel. This catches any path where renderLevel bailed early
	// (end() no-ops when the window is already closed).
	@Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/fog/FogRenderer;endFrame()V",
					shift = At.Shift.AFTER))
	private void caustica$endWorldScale(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.endSafetyNet(this.mainRenderTarget);
	}

	// Capture the frame's camera for the RT composite at the exact point the level projection is built
	// (this projection already includes view bobbing, exactly as rendered). The RT path jitters the
	// primary ray in the shader, so the projection matrix itself is left unmodified — we only read it.
	@ModifyArg(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/blaze3d/buffers/GpuBufferSlice;"),
			index = 0)
	private Matrix4f caustica$captureLevelProjection(Matrix4f projection) {
		if (!VanillaRenderController.rtRuntimeWorkRequested()) {
			return projection;
		}

		var cameraState = this.gameRenderState().levelRenderState.cameraRenderState;
		float aspect = cameraState.projectionMatrix.m00() != 0.0f
				? Math.abs(cameraState.projectionMatrix.m11() / cameraState.projectionMatrix.m00())
				: 1.0f;
		if (!Float.isFinite(aspect) || aspect <= 0.0f) {
			aspect = 1.0f;
		}
		RtComposite.INSTANCE.captureFrame(projection, cameraState.viewRotationMatrix,
				cameraState.pos.x, cameraState.pos.y, cameraState.pos.z,
				Camera.PROJECTION_Z_NEAR, cameraState.depthFar,
				(float) Math.toRadians(this.mainCamera().getFov()), aspect);
		VanillaRenderController.INSTANCE.markProjectionCaptured();
		return projection;
	}

	// Primary end-of-window: right after the 3D-HUD projection is set and *before*
	// vanilla's pre-hand depth clear. The world (incl. entity outline targets and
	// translucency compositing) has fully rendered at low res by this point; the
	// upscale runs here, then the hand, screen effects and 3D crosshair draw at
	// native resolution on top — keeping the screen-fixed hand out of the FSR
	// inputs entirely (camera-reprojection MVs would be exactly wrong for it).
	@Inject(method = "renderLevel(Lnet/minecraft/client/DeltaTracker;)V",
			at = @At(value = "INVOKE",
					target = "Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V",
					ordinal = 1,
					shift = At.Shift.AFTER))
	private void caustica$endWorldScaleBeforeHand(DeltaTracker deltaTracker, CallbackInfo ci) {
		WorldRenderScaler.INSTANCE.end(this.mainRenderTarget);
		// Fold RT world overlays into the shared transparent UI image before hand/screen effects and the GUI
		// add their own layers. RtUiOverlay then performs the single final blend to SDR/HDR.
		try {
			RtWorldOverlay.INSTANCE.compositeIntoUiOverlay(
					this.mainRenderTarget, RtComposite.INSTANCE.currentGraphicsUse());
		} finally {
			// When HDR hand compositing defers bloom/display/copy past renderItemInHand, finishGraphicsUse
			// runs at the end of finalizeDisplay so the frame token covers both command buffers.
			if (!RtComposite.INSTANCE.isPendingDisplayFinalize()) {
				RtComposite.INSTANCE.finishGraphicsUse();
			}
		}
	}

	// Composite the redirected UI overlay back over the world once the GUI has fully rendered into it.
	// Done here (not at GuiRenderer.draw TAIL) because that TAIL inject did not fire on in-game HUD frames;
	// this INVOKE-after seam runs unconditionally once per frame in both gameplay and menus.
	@Inject(method = "render(Lnet/minecraft/client/DeltaTracker;Z)V",
			at = @At(value = "INVOKE",
					target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V",
					shift = At.Shift.AFTER))
	private void caustica$compositeUiOverlay(DeltaTracker deltaTracker, boolean advanceGameTime, CallbackInfo ci) {
		RtComposite.INSTANCE.finalizeDisplayIfPending(this.mainRenderTarget);
		// DLSS-FG quality: snapshot the main target before the combined UI overlay composites back below.
		// World overlays, screen effects, and 2D GUI are carried by the optional DLSSG UI resource.
		RtComposite.INSTANCE.captureFgHudless(this.mainRenderTarget);
		dev.comfyfluffy.caustica.rt.RtUiOverlay.compositeIfUsed();
	}

	@Shadow
	public abstract net.minecraft.client.renderer.state.GameRenderState gameRenderState();

	@Shadow
	public abstract Camera mainCamera();
}
