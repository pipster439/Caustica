package dev.comfyfluffy.caustica.rt;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanGpuTexture;
import com.mojang.blaze3d.vulkan.VulkanGpuTextureView;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.CausticaJitter;
import dev.comfyfluffy.caustica.mixin.CommandEncoderAccessor;
import dev.comfyfluffy.caustica.rt.gen.RisPoolPushData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushConstantsData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.BreakEntry;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float2;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float3;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Int4;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightCollector;
import dev.comfyfluffy.caustica.rt.light.dynamic.DynamicLightProfile;
import dev.comfyfluffy.caustica.rt.light.dynamic.RtDynamicLightBuffer;
import dev.comfyfluffy.caustica.rt.ambient.AmbientParticleSystem;
import dev.comfyfluffy.caustica.rt.ambient.RtAmbientEffectsBuffer;
import dev.comfyfluffy.caustica.rt.light.restir.RtGiReservoirBuffer;
import dev.comfyfluffy.caustica.rt.light.restir.RtReservoirBuffer;
import dev.comfyfluffy.caustica.rt.light.restir.RtRisPool;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.material.FluidState;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageMemoryBarrier;
import org.lwjgl.vulkan.VkImageMemoryBarrier2;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.accel.RtImage;
import dev.comfyfluffy.caustica.rt.entity.RtEntities;
import dev.comfyfluffy.caustica.rt.entity.RtEntityTextures;
import dev.comfyfluffy.caustica.rt.material.RtBlockMaterials;
import dev.comfyfluffy.caustica.rt.material.RtEmissionSemantics;
import dev.comfyfluffy.caustica.rt.material.RtMaterialOverrides;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.pipeline.RtDebugPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtBloomPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtDepthCopyPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtSkyLut;
import dev.comfyfluffy.caustica.rt.pipeline.RtDisplayPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssFg;
import dev.comfyfluffy.caustica.rt.pipeline.RtDlssRr;
import dev.comfyfluffy.caustica.rt.overlay.RtWorldOverlay;
import dev.comfyfluffy.caustica.rt.pipeline.RtHandCompositePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtHandFgGuidePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtHdrCompositePipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtRainPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtRisPoolPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtCameraMediaPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtFogHalfResPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtCloudMapPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipelineCache;
import dev.comfyfluffy.caustica.rt.pipeline.RtSdrPresentPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtExposure;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import dev.comfyfluffy.caustica.rt.pipeline.RtToneLut;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;
import dev.comfyfluffy.caustica.rt.weather.RtRainHeightmap;
import dev.comfyfluffy.caustica.rt.weather.VanillaRainFallback;
import dev.comfyfluffy.caustica.rt.weather.WeatherState;
import dev.comfyfluffy.caustica.rt.weather.WeatherSystem;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * On-screen composite. Each frame, ray-trace into a render-res storage image (+ guide buffers), use
 * DLSS Ray Reconstruction to denoise and upscale it to display res, write that into a storage-capable
 * copy of the world color, and copy the result back to the world target at the
 * end-of-world seam. Gated by {@code -Dcaustica.rt=true}.
 *
 * <p>The path tracer and its guide buffers run at the configured render scale of display res with a per-frame
 * sub-pixel camera jitter; DLSS-RR ({@link RtDlssRr}) reconstructs the display-res image. With RR
 * disabled the trace runs at 1:1 and a linear blit stands in for the upscale (a raw, noisy reference).
 *
 * <p>Traces the extracted {@link RtTerrain} with perspective camera rays (camera matrices captured
 * each frame via {@link #captureFrame}); writes nothing until terrain is available.
 * Pipelines/SBT/descriptors are built once; sized images rebuilt on resize.
 */
public final class RtComposite {
    public static final RtComposite INSTANCE = new RtComposite();

    public static boolean enabled() {
        return CausticaConfig.Rt.ENABLED.value();
    }

    // WorldPushData and its serializer are generated from Slang's reflected Std430DataLayout. Java never
    // owns or calculates a shader byte offset, struct size, array stride, or fixed-array capacity.
    private static final int WORLD_PUSH_SIZE = WorldPushData.BYTE_SIZE;
    // Real inline push constants (fast constant-bank reads), separate from the WorldPush BDA ring above.
    // Hot addresses/frameIndex avoid unnecessary global-memory dereferences; WorldPushConstantsData is
    // generated from the same Slang module and owns this second ABI as well. debugView is no longer
    // part of it -- no world shader reads it anymore; debug views are a downstream compute pass.
    private static final long PATH_RECORD_BYTES = 48L;
    private static int debugView() {
        return CausticaConfig.Rt.Composite.DEBUG_VIEW.value();
    }

    private static int spp() {
        return CausticaConfig.Rt.Composite.SPP.value();
    }

    private static int maxBounces() {
        return CausticaConfig.Rt.Composite.MAX_BOUNCES.value();
    }

    private static boolean waterWaves() {
        return CausticaConfig.Rt.Composite.WATER_WAVES.value();
    }

    private static boolean restirRequested() {
        return CausticaConfig.Rt.Lights.RESTIR_ENABLED.value()
                && CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() > 0;
    }

    private static boolean risPoolRequested() {
        return CausticaConfig.Rt.Lights.RESTIR_TILE_POOL.value()
                && CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() > 0;
    }

    private static boolean restirGiRequested() {
        return CausticaConfig.Rt.Lights.RESTIR_GI_ENABLED.value();
    }

    private static final int WATER_ANCHOR_MASK = 4095;
    /** WorldPush.flags bit enabling dynamic point-light NEE on far-LOD terrain instances. */
    public static final int WORLD_FLAG_LOD_DYNAMIC_LIGHTS = 1 << 28;
    /** WorldPush.flags bit indicating camera-segment participating media was precomputed in compute. */
    public static final int WORLD_FLAG_CAMERA_MEDIA = 1 << 30;
    private static final float SKY_ANGLE_JUMP_RAD = 0.25f;
    private static final float SKY_TILT_JUMP_RAD = 1.0e-4f;
    // The versioned look package owns every photometric anchor and the sky geometry. Its sun illuminance is the
    // photometric solar constant at the top of the atmosphere; the shader's transmittance LUT brings that
    // to ~117,000 lux under a zenith sun and reddens/dims it through sunset, and because world.rmiss tints
    // the visible disc from the same LUT, the light on terrain and the sky's sunset are one number.
    //
    // world.rgen consumes it as ILLUMINANCE at normal incidence (lux) — the NEE term is brdf·E·ndl with no
    // solid-angle factor, and the diffuse BRDF's 1/π turns 100,000 lux into
    // 31,800 cd/m² white / 5,730 cd/m² 18%-grey noon surface. The angular radii therefore set the
    // visible disc and NEE footprint, not the total irradiance; both consumers use the same radius.
    private static final RtLookPackage LOOK = RtLookPackage.current();
    // Sign of the sub-pixel jitter as reported to DLSS-RR + applied to the primary ray, mirroring the
    // validated DLSS-SR convention (Vulkan flipped clip space wants Y negated).
    private static float jitterSignX() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_X.value();
    }

    private static float jitterSignY() {
        return CausticaConfig.Rt.Composite.JITTER_SIGN_Y.value();
    }

    // Monotonic per-composite frame counter used for cache eviction, shader sampling, and diagnostics.
    private static volatile long frameCounter;

    public static long frameCounter() {
        return frameCounter;
    }

    private RtPipeline worldPipeline;
    private ExecutorService pipelineCompilerExecutor;
    private CompletableFuture<AsyncPipelineBundle> worldPipelineFuture;
    private long worldPipelineGeneration;
    private volatile boolean compilingWorldPipeline;
    private volatile boolean firstLaunchPipelineCompile;
    private volatile long pipelineCompileStartNanos;
    // Set at the HEAD of Minecraft.reloadResourcePacks() (mixin): a resource reload recreates the block
    // atlas + entity textures. We tear down the world pipeline there (drops all descriptor references) and
    // rebuild it once the NEW atlas is in place — detected by the atlas view handle changing away from
    // boundBlockAlbedoAtlasHandle to a fresh non-zero value (MC's deferred free keeps the old handle live for a few
    // frames, so "handle != 0" alone isn't enough to tell old from new).
    private volatile boolean reloadRebindRequested;
    // The block-atlas view handle currently bound into the world pipeline (set by bindWorldTextures).
    private long boundBlockAlbedoAtlasHandle;
    private int bindlessTextureCapacity;
    // True after the LabPBR atlases have been resolved/bound for the currently alive world pipeline.
    private boolean materialBindingsReady;
    // Set when a new material epoch is published. The first composite returns to vanilla so the next
    // client tick can apply RtTerrain's full-clear before any old-epoch primitive IDs are traced.
    private boolean materialEpochTraceGate;
    // World push data lives in a host-visible BDA ring; only the slot address and a small hot subset are
    // pushed inline (the full generated structure exceeds NVIDIA's 256-byte push-constant ceiling).
    // Exact graphics completion guards host writes; ring depth only avoids routine waits.
    private static final int PUSH_RING = 6;
    private PushSlot[] pushRing;
    private int pushSlot;
    private RtDisplayPipeline displayPipeline;
    private RtBloomPipeline bloomPipeline;
    // Atmosphere LUTs (transmittance + multiple scattering + this frame's sky view). Device-lifetime; the
    // two static tables are baked on the first frame that records the pass.
    private RtSkyLut skyLut;
    private RtDebugPresentPipeline debugPresentPipeline;
    private RtToneLut sdrToneLut;
    private RtToneLut hdrToneLut;
    private RtToneLut lookLut;
    private int loadedHdrLutNits = -1;
    private RtImage output;
    // Packed primary -> indirect continuations. Pass A is fixed at one sample and owns two records per
    // render pixel (base + optional transmission); Pass B resamples them at the configured SPP.
    private RtBuffer continuationQueue;
    private RtImage displayImage;
    // Bloom pyramid, finest first: level 0 is half display resolution and each level halves again. The
    // display mapper reads level 0, which the upsample sweep leaves holding the sum of every band.
    private RtImage[] bloomLevels = new RtImage[0];
    // Parallel PQ-encoded ([0,1], ST.2084) HDR display image. Written alongside displayImage when HDR is
    // enabled. When the PQ swapchain is active, the combined UI overlay is composited over this image, then
    // this image is blitted straight to the swapchain.
    private RtImage hdrDisplayImage;
    // Set true after this frame's display dispatch wrote hdrDisplayImage (HDR enabled + RT ran); gates the
    // HDR present blit so a frame where RT did not run falls back to the vanilla SDR present.
    private boolean hdrWrittenThisFrame;
    // Set when the vanilla-rain fallback has rendered into the SDR main target for this frame. HDR
    // presentation must be suppressed for that frame so the UI overlay composites into the same SDR
    // image and the existing SDR->PQ path presents the rain instead of the HDR world without it.
    private boolean hdrPresentSuppressedThisFrame;
    // DLSS-FG "hudless" resource: a copy of the main render target before the combined UI overlay
    // composites back on top. Lazily allocated (only meaningful once FG + the UI overlay redirect are both
    // active), resized on demand.
    private RtImage fgHudlessImage;
    // Same idea as fgHudlessImage but for the HDR present path: a copy of hdrDisplayImage taken in
    // presentHdr right before its own combined-UI composite dispatch overwrites it in place (see
    // captureFgHdrHudless). Already PQ-encoded (same as hdrDisplayImage), so this is a plain image copy, not
    // a format conversion — DLSS-FG requires a display-ready EOTF-encoded [0,1] signal (its programming
    // guide explicitly disallows scRGB), and PQ is exactly that.
    private RtImage fgHdrHudlessImage;
    // Step C.2: composites the combined UI overlay over hdrDisplayImage at paper white, just before present.
    private RtHdrCompositePipeline hdrCompositePipeline;
    private RtHandCompositePipeline handCompositePipeline;
    private RtHandFgGuidePipeline handFgGuidePipeline;
    private long hdrUiSampler;
    private boolean pendingDisplayFinalize;
    private RtImage pendingDisplayScene;
    private long pendingDstImage;
    private int pendingDisplayW;
    private int pendingDisplayH;
    private int pendingDebugView;
    private long pendingPushBufAddress;
    private long pendingLightBufAddress;
    private long pendingLightGridCellAddress;
    private long pendingLightGridSpanAddress;
    private float smoothedHandSkyOpen = 1.0f;
    private float smoothedHandBlockFloor = 0.0f;
    private boolean handLightHistoryValid;
    private long lastHandLightNanos;

    private static final class PushSlot {
        final RtBuffer buffer;
        final RtGpuExecutor.TrackedGraphicsUse graphicsUse = new RtGpuExecutor.TrackedGraphicsUse();

        PushSlot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }

    private record AsyncPipelineBundle(
            long generation,
            int bindlessCapacity,
            RtPipeline worldPipeline,
            RtCameraMediaPipeline cameraMediaPipeline,
            RtFogHalfResPipeline fogHalfResPipeline,
            RtCloudMapPipeline cloudMapPipeline,
            RtRainPipeline rainPipeline) {
        void destroyAll() {
            if (worldPipeline != null) {
                worldPipeline.destroy();
            }
            if (cameraMediaPipeline != null) {
                cameraMediaPipeline.destroy();
            }
            if (fogHalfResPipeline != null) {
                fogHalfResPipeline.destroy();
            }
            if (cloudMapPipeline != null) {
                cloudMapPipeline.destroy();
            }
            if (rainPipeline != null) {
                rainPipeline.destroy();
            }
        }
    }
    // Menu/non-RT present: converts the SDR main target (sRGB) to PQ-encoded at paper white so menus,
    // the title panorama and the loading screen present correctly to the PQ swapchain instead of being
    // raw-copied (misdisplayed). Lazily created; the image is sized to the swapchain.
    private RtSdrPresentPipeline sdrPresentPipeline;
    private RtImage sdrPresentImage;
    // DLSS Frame Generation: per-generated-frame interpolated output images (backbuffer size/format), and
    // the jitter-free camera matrices/pose snapshotted when updateMotion runs (fgInterpolate runs after
    // composite, when mvPrevProjView has already advanced to the current frame). In HDR mode these hold
    // DLSSG's raw PQ-encoded output, which is blitted straight to the (PQ) swapchain — no decode needed
    // since the swapchain itself is PQ-native.
    private RtImage[] fgInterp = new RtImage[0];
    private int fgInterpW = -1;
    private int fgInterpH = -1;
    private int fgInterpFormat = Integer.MIN_VALUE;
    private boolean fgReset = true;
    private boolean fgWasEnabled;
    // True when the combined UI overlay actually held this frame's UI (populated before FG capture); gates the
    // optional DLSSG UI resource so a stale overlay image is never fed to frame generation.
    private boolean fgUiPopulatedThisFrame;
    private final Matrix4f fgCurProjView = new Matrix4f();
    private final Matrix4f fgPrevProjView = new Matrix4f();
    private final Matrix4f fgViewToClip = new Matrix4f();
    private final Matrix4f fgFlipY = new Matrix4f().scaling(1.0f, -1.0f, 1.0f);
    private boolean rtRenderedThisFrame;
    private final Matrix4f fgClipToCameraView = new Matrix4f();
    private final Matrix4f fgClipToPrevClip = new Matrix4f();
    private final Matrix4f fgPrevClipToClip = new Matrix4f();
    private final Matrix4f fgTranslation = new Matrix4f();
    private final Matrix4f fgMatTmp = new Matrix4f();
    private final Matrix4f fgMatTmp2 = new Matrix4f();
    private final Matrix4f fgViewToWorld = new Matrix4f();
    private final Vector3f fgCamPos = new Vector3f();
    private final Vector3f fgCamUp = new Vector3f();
    private final Vector3f fgCamRight = new Vector3f();
    private final Vector3f fgCamFwd = new Vector3f();
    private float fgCamDeltaX;
    private float fgCamDeltaY;
    private float fgCamDeltaZ;
    private float fgCameraNear = 0.05f;
    private float fgCameraFar = 1000.0f;
    private float fgCameraFovRadians;
    private float fgCameraAspect = 1.0f;
    private long fgBackbufferFrameId;
    // Guide buffers (first-hit attributes for DLSS-RR): normal+roughness, albedo, depth, motion,
    // specular albedo, and reflection motion.
    private RtImage gNormal;
    private RtImage gAlbedo;
    private RtImage gDepth;
    private RtImage gMotion;
    private RtImage gSpecAlbedo;
    private RtImage gSpecMotion;
    // Display-res RT image the display mapper reads: DLSS-RR writes it (render -> display denoise+upscale), or a
    // linear blit of `output` fills it when RR is off/unavailable (the no-RR reference / fallback).
    private RtImage rrOutput;
    private RtRainPipeline rainPipeline;
    private RtRisPoolPipeline risPoolPipeline;
    private RtFogHalfResPipeline fogHalfResPipeline;
    private float fogHalfResPrevPreExposure;
    private int fogHalfResConfigHash;
    private RtCameraMediaPipeline cameraMediaPipeline;
    private long boundCameraMediaView;
    private RtCloudMapPipeline cloudMapPipeline;
    private long boundCloudMapView;
    private long boundCloudMapSampler;
    // The rain output is single-buffered. The rain dispatch and every downstream read are recorded
    // into the same frame command buffer, and encoder.execute() defers that buffer into the
    // graphics-queue submission. The next frame is submitted later on the same queue, after this
    // frame's end barrier, so reuse needs no per-frame ring.
    private RtDepthCopyPipeline depthCopyPipeline;
    private final RtRainHeightmap rainHeightmap = RtRainHeightmap.INSTANCE;
    private final RtExposure exposure = new RtExposure();
    private final RtDynamicLightBuffer dynamicLights = new RtDynamicLightBuffer();
    private final RtAmbientEffectsBuffer ambientEffects = new RtAmbientEffectsBuffer();
    private long ambientLastNanos;
    private final RtReservoirBuffer reservoirs = new RtReservoirBuffer();
    private final RtGiReservoirBuffer giReservoirs = new RtGiReservoirBuffer();
    private final RtRisPool risPool = new RtRisPool();

    // Trace + guide buffers run at render res; composite (display-mapping) runs at display res.
    private int displayW = -1;
    private int displayH = -1;
    private int renderW = -1;
    private int renderH = -1;
    // What ensureOutput last sized the render/guide images for, so a quality change (or RR being
    // toggled) at a fixed window size is noticed even though displayW/displayH didn't change.
    private boolean renderSizeRrEnabled;
    private int renderSizeRrQuality = Integer.MIN_VALUE;

    // Motion-vector reprojection state: the previous frame's camera-relative view-projection and
    // camera position, read into the push constant each frame then advanced at frame end.
    private final Matrix4f mvPrevProjView = new Matrix4f();
    private final Matrix4f mvCurProjView = new Matrix4f();
    private final Matrix4f mvPushMatrix = new Matrix4f();
    private final Matrix4f frameInvViewProj = new Matrix4f();
    private final BlockPos.MutableBlockPos cameraBlockPos = new BlockPos.MutableBlockPos();
    private final BlockPos.MutableBlockPos waterSurfacePos = new BlockPos.MutableBlockPos();
    private double mvPrevCamX;
    private double mvPrevCamY;
    private double mvPrevCamZ;
    private float mvCamDeltaX;
    private float mvCamDeltaY;
    private float mvCamDeltaZ;
    private boolean mvHasPrev;
    private float previousWaterWaveTime;
    private float previousSunAngle;
    private float previousMoonAngle;
    private float previousStarAngle;
    private float previousNoonTilt;
    private float pendingSunAngle;
    private float pendingMoonAngle;
    private float pendingStarAngle;
    private float pendingNoonTilt;
    private float previousWeatherAnimation;
    private float pendingWeatherAnimation;
    private boolean skyAngleHistoryValid;
    private boolean weatherAnimationHistoryValid;
    private boolean waterWaveTimeValid;
    private float smoothedNightSkyOpen = 1.0f;
    private boolean nightSkyOpenValid;
    private long atlasSampler;
    private long materialPageSampler;
    private boolean failed;
    private boolean loggedActive;

    // Camera captured each frame from GameRenderer (unjittered level projection + camera rotation + pos).
    private final Matrix4f frameProjection = new Matrix4f();
    private final Matrix4f frameViewRotation = new Matrix4f();
    private double camX;
    private double camY;
    private double camZ;
    private float frameNear = 0.05f;
    private float frameFar = 1000.0f;
    private float frameFovRadians = (float) Math.toRadians(70.0);
    private float frameAspect = 1.0f;
    private boolean frameCaptured;
    // Per-frame TLAS resources, rebuilt in place from a small ring of persistent slots (see
    // RtAccel.TlasRing — replaces the old create-and-defer-destroy-per-frame churn whose VMA slow path
    // showed up as rare multi-ms prepareTlas spikes).
    private final RtAccel.TlasRing tlasRing = new RtAccel.TlasRing();
    private final RtGpuProfiler gpuProfiler = new RtGpuProfiler();

    // This frame's TLAS handle, published after prepareTlas so the world-overlay pass (block outline's
    // rayQueryEXT occlusion test) can bind the exact same acceleration structure the primary trace used —
    // same-queue submission order (RtWorldOverlay's transient buffer runs later, same graphics queue)
    // makes the TLAS build's writes visible without an extra semaphore, matching every other overlay
    // feature's reliance on in-order queue execution for this frame's world content.
    private volatile long currentTlasHandle;
    private RtGpuExecutor.GraphicsUse pendingGraphicsUse;

    private RtComposite() {
    }

    /** This frame's TLAS handle (0 if none built yet), for {@code dev.comfyfluffy.caustica.rt.overlay} occlusion queries. */
    public long currentTlasHandle() {
        return currentTlasHandle;
    }

    public boolean hasFailed() {
        return this.failed;
    }

    /** True once the world RT pipeline and its material bindings are ready to trace frames. */
    public boolean isWorldPipelineReady() {
        return worldPipeline != null && materialBindingsReady && !failed;
    }

    /** True while RT pipelines are compiling on the background compiler thread. */
    public boolean isWorldPipelineCompiling() {
        return compilingWorldPipeline;
    }

    /** Status banner text displayed while RT pipelines compile asynchronously. */
    public String worldPipelineCompileStatusText() {
        long startNs = pipelineCompileStartNanos;
        double elapsedSec = startNs > 0L ? Math.max(0.0, (System.nanoTime() - startNs) / 1.0e9) : 0.0;
        if (firstLaunchPipelineCompile) {
            return String.format(Locale.ROOT, "Compiling RT pipelines (first launch)... %.1fs", elapsedSec);
        }
        return String.format(Locale.ROOT, "Compiling RT pipelines... %.1fs", elapsedSec);
    }

    /** Dynamic point-light block level ({@code 0..15}) at a world-space position. */
    public int dynamicLightLevelAt(double worldX, double worldY, double worldZ) {
        return dynamicLights.lightLevelAt(worldX, worldY, worldZ);
    }

    /** Dynamic-light pool occupancy and publication state for F3 and visual-test logs. */
    public String dynamicLightDebugSummary() {
        return "dynLights=" + dynamicLights.count() + "/" + dynamicLights.capacity()
                + (dynamicLights.active() ? "" : "(off)")
                + " gen=" + dynamicLights.generation();
    }

    /**
     * Dynamic point-light level at the local player's held-item position, used to keep the
     * screen-fixed first-person hand overlay lit in dark scenes when the ray-traced world is lit by
     * held or nearby dynamic lights.
     */
    public int handDynamicLightLevel() {
        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        if (player == null || !dynamicLights.active()) {
            return 0;
        }
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var eye = player.getEyePosition(partial);
        var forward = player.getViewVector(partial);
        double x = eye.x + forward.x * 0.65;
        double y = eye.y + forward.y * 0.65 - 0.18;
        double z = eye.z + forward.z * 0.65;
        return dynamicLights.lightLevelAt(x, y, z);
    }

    /** Read-only access to the auto-exposure controller, for diagnostics (F3 entry, frame stats log). */
    public RtExposure exposure() {
        return exposure;
    }

    /**
     * Export the latest RT scene image at the exact input seam of the Look/LMT stage.
     *
     * <p>The GPU image stores {@code sceneLinear * preExposure} in fp16. This readback multiplies RGB by
     * the display shader's current 1x1 {@code residualExposure}, in float32, then quantizes the resulting
     * exposure-adjusted scene-linear image to fp16 EXR. Metadata keeps both factors so the original scene-linear
     * values can be reconstructed with {@code RGB / (preExposure * residualExposure)}.
     *
     * @return {@code true} when a current RT frame was available and written
     */
    public boolean exportLatestResidualExposureExr(Path outputPath) throws java.io.IOException {
        RenderSystem.assertOnRenderThread();
        RtContext ctx = RtContext.currentOrNull();
        if (!enabled() || failed || ctx == null || rrOutput == null || exposure.image() == null
                || displayW <= 0 || displayH <= 0 || pendingGraphicsUse != null) {
            return false;
        }

        long pixelCount = Math.multiplyExact((long) displayW, (long) displayH);
        long rgbaBytes = Math.multiplyExact(pixelCount, 4L * Short.BYTES);
        long totalBytes = Math.addExact(rgbaBytes, Float.BYTES);
        if (pixelCount > Integer.MAX_VALUE / 4L) {
            throw new IllegalArgumentException("EXR capture is too large for a Java array: "
                    + displayW + "x" + displayH);
        }

        // All ordinary frame commands have been submitted before the F2 key is handled. Drain them before
        // a private one-shot copy so rrOutput and the exposure image describe the same completed frame.
        ctx.waitIdle();
        RtBuffer readback = ctx.createReadbackBuffer(totalBytes, "residual-exposure EXR readback");
        try {
            ctx.submitSync(cmd -> recordExrReadback(ctx, cmd, readback, rgbaBytes));
            readback.invalidate();

            float residualExposure = MemoryUtil.memGetFloat(readback.mapped + rgbaBytes);
            RtExposure.CaptureMetadata exposureMetadata = exposure.captureMetadata(residualExposure);
            short[] exposedRgba = new short[Math.toIntExact(pixelCount * 4L)];
            for (int sample = 0; sample < exposedRgba.length; sample++) {
                short storedHalf = MemoryUtil.memGetShort(readback.mapped + (long) sample * Short.BYTES);
                float value = Float.float16ToFloat(storedHalf);
                if ((sample & 3) != 3) {
                    value *= residualExposure;
                }
                // Residual exposure is expected to keep this seam comfortably centred in fp16. Clamp only
                // true outliers/infinities so a pathological light cannot poison a grading application.
                value = Math.clamp(value, -65504.0f, 65504.0f);
                exposedRgba[sample] = Float.floatToFloat16(value);
            }

            RtOpenExrWriter.write(outputPath, displayW, displayH, exposedRgba,
                    new RtOpenExrWriter.Metadata(
                            exposureMetadata.preExposure(),
                            exposureMetadata.residualExposure(),
                            exposureMetadata.absoluteExposure(),
                            exposureMetadata.mode(),
                            exposureMetadata.evScene(),
                            exposureMetadata.evTarget(),
                            exposureMetadata.evApplied(),
                            LOOK.id() + "@" + LOOK.packageVersion(),
                            frameCounter));
            return true;
        } finally {
            readback.destroy();
        }
    }

    private void recordExrReadback(RtContext ctx, VkCommandBuffer cmd, RtBuffer readback, long exposureOffset) {
        try (MemoryStack stack = MemoryStack.stackPush();
             RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd,
                     "residual-exposure EXR readback")) {
            VkImageMemoryBarrier.Buffer imageBarriers = VkImageMemoryBarrier.calloc(2, stack);
            imageBarriers.get(0).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(rrOutput.image);
            imageBarriers.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            imageBarriers.get(1).sType$Default()
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_GENERAL).newLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                    .srcAccessMask(VK10.VK_ACCESS_SHADER_WRITE_BIT | VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_TRANSFER_READ_BIT)
                    .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                    .image(exposure.image().image);
            imageBarriers.get(1).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .levelCount(1).layerCount(1);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, imageBarriers);

            VkBufferImageCopy.Buffer sceneCopy = VkBufferImageCopy.calloc(1, stack);
            sceneCopy.get(0).bufferOffset(0L);
            sceneCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            sceneCopy.get(0).imageExtent().set(displayW, displayH, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, rrOutput.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, sceneCopy);

            VkBufferImageCopy.Buffer exposureCopy = VkBufferImageCopy.calloc(1, stack);
            exposureCopy.get(0).bufferOffset(exposureOffset);
            exposureCopy.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            exposureCopy.get(0).imageExtent().set(1, 1, 1);
            VK10.vkCmdCopyImageToBuffer(cmd, exposure.image().image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    readback.handle, exposureCopy);

            VkMemoryBarrier.Buffer hostBarrier = VkMemoryBarrier.calloc(1, stack);
            hostBarrier.get(0).sType$Default().srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK10.VK_ACCESS_HOST_READ_BIT);
            VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK10.VK_PIPELINE_STAGE_HOST_BIT, 0, hostBarrier, null, null);
        }
    }

    /**
     * Whether the current frame must retain vanilla world rendering while RT resource state converges.
     *
     * <p>The composite still runs at the normal seam so it can consume the one-frame epoch gate or observe
     * the newly uploaded atlas. This method only prevents {@code LevelRenderer} from being cancelled before
     * a deliberately transient {@link #composite} return. Such a return is not a renderer failure and must
     * not trip {@code VanillaRenderController}'s permanent safety latch.</p>
     */
    public boolean requiresVanillaWorldFallback() {
        // Pipeline creation publishes a new material epoch and deliberately makes composite() return
        // false once so RtTerrain can apply the matching full clear. Keep vanilla alive for that bring-up
        // frame; otherwise LevelRenderer is cancelled before composite() discovers it must fall back and
        // VanillaRenderController permanently latches the resulting missing replacement frame.
        if (worldPipeline == null || !materialBindingsReady) {
            return true;
        }
        if (materialEpochTraceGate) {
            return true;
        }
        if (RtEntityTextures.maxTextures() > bindlessTextureCapacity) {
            return true;
        }
        if (reloadRebindRequested) {
            long atlas = blockAlbedoAtlasView();
            return atlas == 0L || atlas == boundBlockAlbedoAtlasHandle;
        }
        return false;
    }

    /**
     * Clear the failure latch on an explicit render-state invalidation (F3+A, dimension change) so RT
     * re-arms after a transient error instead of staying on vanilla until restart. A deterministic
     * failure just latches again on the next frame (bounded log spam: one error line per invalidation).
     */
    public void resetFailureLatch() {
        if (failed) {
            failed = false;
            CausticaMod.LOGGER.info("RT failure latch cleared by render-state invalidation; retrying RT");
        }
    }

    /** Capture the frame's camera for the next composite. Called from GameRendererMixin. */
    public void captureFrame(Matrix4f projection, Matrix4fc viewRotation, double cameraX, double cameraY, double cameraZ,
            float near, float far, float fovRadians, float aspect) {
        frameProjection.set(projection);
        frameViewRotation.set(viewRotation);
        camX = cameraX;
        camY = cameraY;
        camZ = cameraZ;
        frameNear = near;
        frameFar = far;
        frameFovRadians = fovRadians;
        frameAspect = aspect > 0.0f ? aspect : 1.0f;
        frameCaptured = true;
    }

    /** Reset exposure filtering after an explicit render-state invalidation such as F3+A. */
    public void resetExposureHistory() {
        exposure.requestReset();
        invalidateSkyAngleHistory();
        reservoirs.resetHistory();
        giReservoirs.resetHistory();
        resetFogHalfResHistory();
    }

    /** Drop half-resolution fog/god-ray temporal history on the next dispatch. */
    private void resetFogHalfResHistory() {
        fogHalfResPrevPreExposure = 0f;
    }

    /** Drop the previous celestial angles when the next RT frame has no valid predecessor. */
    private void invalidateSkyAngleHistory() {
        skyAngleHistoryValid = false;
    }

    /**
     * The frame's forward camera-relative view-projection (jitter-free), exactly what {@code world.rgen}
     * traced with — overlay raster passes ({@code dev.comfyfluffy.caustica.rt.overlay}) reuse it so their content lands
     * pixel-exact on the RT image. Valid after {@code updateMotion} ran this frame; do not mutate.
     */
    public Matrix4fc currentViewProjection() {
        return mvCurProjView;
    }

    /**
     * Reset per-frame present state at the very start of {@link net.minecraft.client.renderer.GameRenderer}
     * render (before any RT work). Critical for menu/no-world frames: {@link #composite()} is only called
     * while a level is rendering ({@code WorldRenderScaler} opens its window in {@code renderLevel}), so on
     * menu frames {@code composite} never runs and {@code hdrWrittenThisFrame} would otherwise keep its stale
     * {@code true} from the last world frame — presenting a black/stale HDR image behind the menu. Clearing it
     * here every frame makes {@link #isHdrPresentActive()} false on menu frames so the SDR convert-present path
     * runs instead.
     */
    public void beginFrame() {
        if (pendingGraphicsUse != null) {
            throw new IllegalStateException("Previous RT graphics use was never completed");
        }
        RtFrameStats.FRAME.beginIfInactive();
        hdrWrittenThisFrame = false;
        hdrPresentSuppressedThisFrame = false;
        fgUiPopulatedThisFrame = false;
        rtRenderedThisFrame = false;
        pendingDisplayFinalize = false;
        pendingDisplayScene = null;
        pendingDstImage = 0L;
        // Increments once per rendered backbuffer frame (including frames with FG off) so DLSSG's
        // BackbufferFrameID always advances by one between evaluated frame pairs.
        fgBackbufferFrameId++;
        boolean fgEnabled = RtDlssFg.enabled();
        if (fgEnabled && !fgWasEnabled) {
            fgReset = true; // re-enabling FG has no valid temporal history
        }
        fgWasEnabled = fgEnabled;
    }

    /** Ask the next DLSSG evaluation to reset temporal history (e.g. after an interrupted multi-frame pair). */
    public void requestFgReset() {
        fgReset = true;
    }

    /** This frame's completion token, valid until {@link #finishGraphicsUse()} signals it. */
    public RtGpuExecutor.GraphicsUse currentGraphicsUse() {
        RenderSystem.assertOnRenderThread();
        return pendingGraphicsUse;
    }

    /** Signal this RT frame's shared completion token after its final TLAS consumer (world overlay). */
    public void finishGraphicsUse() {
        RtGpuExecutor.GraphicsUse graphicsUse = pendingGraphicsUse;
        if (graphicsUse == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            throw new IllegalStateException("RT context disappeared before graphics use completed");
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice()
                .createCommandEncoder()).caustica$getBackend();
        ctx.gpuExecutor().endGraphicsUse(encoder, graphicsUse);
        pendingGraphicsUse = null;
    }

    public void endFrame() {
        RtFrameStats.FRAME.end();
    }

    public boolean composite(GpuTexture nativeColor, int width, int height) {
        frameCounter++; // global frame serial used by remaining per-frame/entity rings and diagnostics
        VulkanDiagnostics.setInFlight("graphics-latest", "frame=" + frameCounter + " size=" + width + "x" + height);
        hdrWrittenThisFrame = false; // set true again below once this frame's HDR display image is written
        hdrPresentSuppressedThisFrame = false;
        if (failed) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null) {
            return false;
        }
        ctx.gpuExecutor().throwIfFailed();
        // Count-bounded terrain streaming (dispatch/drain/build kick) runs here once per render frame — before
        // the ready gate below, because it is what MAKES terrain ready during the initial fill.
        try {
            RtTerrain.frame(ctx);
        } catch (Throwable t) {
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT terrain streaming failed; reverting to vanilla path", t);
            return false;
        }
        if (RtTerrain.currentOrNull() == null || !frameCaptured || Minecraft.getInstance().level == null) {
            // No world this frame (incl. after quitting to the title — terrain residency + frameCaptured can
            // linger until an explicit invalidate, which would otherwise present a stale/empty HDR image as a
            // black menu background). Skip RT so the present path falls back to vanilla SDR / the PQ SDR
            // convert path, which shows the menu + panorama correctly.
            invalidateSkyAngleHistory();
            return false;
        }
        try {
            // A resource reload re-stitches the block atlas. We've already torn down the world pipeline
            // (onResourceReloadStart) so nothing references the old atlas, but MC's deferred free keeps the
            // old view handle live for a few frames, then swaps in the new atlas (whose GPU upload may lag,
            // leaving the handle 0 transiently). Skip RT — vanilla renders — until the handle becomes a
            // fresh, non-zero value different from what we last bound; only then rebuild against it.
            if (reloadRebindRequested) {
                long atlas = blockAlbedoAtlasView();
                if (atlas == 0L || atlas == boundBlockAlbedoAtlasHandle) {
                    return false;
                }
            }
            refreshPipelineShapeIfNeeded(ctx);
            RtPipeline active = ensureWorld(ctx);
            if (active == null) {
                return false;
            }
            if (materialEpochTraceGate) {
                materialEpochTraceGate = false;
                return false;
            }
            if (displayPipeline == null) {
                displayPipeline = RtDisplayPipeline.create(ctx);
            }
            if (bloomPipeline == null) {
                bloomPipeline = RtBloomPipeline.create(ctx);
            }
            if (rainPipeline == null) {
                rainPipeline = RtRainPipeline.create(ctx);
            }
            if (risPoolPipeline == null) {
                risPoolPipeline = RtRisPoolPipeline.create(ctx);
            }
            if (fogHalfResPipeline == null) {
                fogHalfResPipeline = RtFogHalfResPipeline.create(ctx);
            }
            if (cameraMediaPipeline == null) {
                cameraMediaPipeline = RtCameraMediaPipeline.create(ctx);
            }
            if (cloudMapPipeline == null) {
                cloudMapPipeline = RtCloudMapPipeline.create(ctx);
            }
            if (depthCopyPipeline == null) {
                depthCopyPipeline = RtDepthCopyPipeline.create(ctx);
            }
            if (skyLut == null) {
                skyLut = RtSkyLut.create(ctx);
            }
            if (debugPresentPipeline == null) {
                debugPresentPipeline = RtDebugPresentPipeline.create(ctx);
            }
            if (sdrToneLut == null) {
                sdrToneLut = RtToneLut.load(ctx, "sdr_aces2_rec709.bin");
            }
            // The mastering target is live, so track it each frame.
            int wantedHdrNits = CausticaConfig.Rt.Hdr.PEAK_NITS.value();
            if (hdrToneLut == null || loadedHdrLutNits != wantedHdrNits) {
                RtToneLut newHdrLut = RtToneLut.load(ctx, "hdr_aces2_rec2020_" + wantedHdrNits + "nit.bin");
                if (newHdrLut.size != sdrToneLut.size) {
                    // display.comp's lutSize push constant is shared by both LUT samples (see
                    // lutTexCoord()); bake_display_lut.py currently always sizes both the same, but
                    // this would silently misalign one LUT's edge texels if that ever changed.
                    newHdrLut.destroy();
                    throw new IllegalStateException("SDR/HDR tone LUT size mismatch: "
                            + sdrToneLut.size + " vs " + newHdrLut.size);
                }
                if (hdrToneLut != null) {
                    ctx.waitIdle(); // nits-step change is rare; no in-flight frame may sample the old LUT
                    hdrToneLut.destroy();
                }
                hdrToneLut = newHdrLut;
                loadedHdrLutNits = wantedHdrNits;
            }
            // The scene-referred LMT is part of the immutable versioned look package and shared by
            // both SDR and HDR output transforms. It cannot be switched independently from the
            // package's exposure and photometric anchors.
            if (lookLut == null) {
                lookLut = RtToneLut.loadResource(ctx, LOOK.lmtResource());
            }
            ensureOutput(ctx, width, height);
            reservoirs.ensure(ctx, renderW, renderH, restirRequested());
            giReservoirs.ensure(ctx, renderW, renderH, restirGiRequested(),
                    CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.value(),
                    CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.value());
            risPool.ensure(ctx, renderW, renderH, risPoolRequested());
            risPoolPipeline.setDepthImage(gDepth.view);
            fogHalfResPipeline.ensureResources(ctx, renderW, renderH);
            cloudMapPipeline.ensureResources(ctx,
                    CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.value());
            cloudMapPipeline.setImages(skyLut != null ? skyLut.transmittanceView() : 0L,
                    skyLut != null ? skyLut.sampler() : 0L);
            bindCloudMapToWorld(ctx);
            fogHalfResPipeline.setImages(gDepth.view, gNormal.view, blockAlbedoAtlasView(), atlasSampler(ctx),
                    skyLut != null ? skyLut.skyViewView() : 0L,
                    skyLut != null ? skyLut.transmittanceView() : 0L,
                    skyLut != null ? skyLut.sampler() : 0L,
                    cloudMapView(), cloudMapSampler());
            cameraMediaPipeline.ensureResources(ctx, renderW, renderH);
            cameraMediaPipeline.setImages(
                    fogHalfResPipeline.colorImage().view,
                    fogHalfResPipeline.depthImage().view,
                    fogHalfResPipeline.normalImage().view,
                    gDepth.view, gNormal.view, blockAlbedoAtlasView(), atlasSampler(ctx),
                    skyLut != null ? skyLut.skyViewView() : 0L,
                    skyLut != null ? skyLut.transmittanceView() : 0L,
                    skyLut != null ? skyLut.sampler() : 0L,
                    cloudMapView(), cloudMapSampler());
            bindCameraMediaToWorld(ctx);
            rainPipeline.ensureResources(ctx, width, height);
            // Both calls above invalidate the rain bindings when they replace a sampled image;
            // otherwise setImages is a no-op and leaves the descriptor set untouched.
            rainPipeline.setImages(rrOutput.view, gDepth.view, gNormal.view, rainPipeline.sampler(),
                    skyLut != null ? skyLut.skyViewView() : 0L,
                    skyLut != null ? skyLut.transmittanceView() : 0L);
            // displayPipeline and bloomPipeline bind their final displayScene (rrOutput or rain output)
            // inside recordFrame() once precipitation compositing is resolved for this frame.
            debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                    gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                    exposure.stateBuffer());
            // Cheap idempotent check every frame (not just on resize): if the exposure mode is switched
            // manual -> auto at runtime (video settings), the auto-mode histogram/state/pipeline must be
            // allocated before recordFrame's exposure.record() below needs them, or it throws.
            exposure.ensureResources(ctx);
            refreshMaterialBindingsIfNeeded(ctx);
            updateMotion();
            recordFrame(ctx, active, nativeColor);
            commitSkyAngleHistory();
            if (!loggedActive) {
                loggedActive = true;
                CausticaMod.LOGGER.info("RT composite active (terrain): {}x{}, RT output replaces the world target", width, height);
            }
            return true;
        } catch (Throwable t) {
            ctx.gpuExecutor().throwIfFailed();
            failed = true;
            CausticaMod.LOGGER.error("RT composite failed; reverting to vanilla path", t);
            return false;
        }
    }

    /**
     * Bring the world pipeline + LabPBR atlases up as soon as we're in a world and the block atlas is
     * loaded — <em>before</em> terrain tessellates — so the immutable material snapshot is available to
     * the first worker section. Driven from the client tick ahead of {@link RtTerrain#update}. No-op once
     * the pipeline exists, while a reload rebuild is pending (the reload path rebuilds against the new
     * atlas), or until we're in a world with the atlas ready. The heavy {@code _s}/{@code _n} atlases are
     * deliberately not built at the menu — only once a world is entered.
     */
    public void ensureResourcesReady(RtContext ctx) {
        if (failed || worldPipeline != null || reloadRebindRequested) {
            return;
        }
        if (Minecraft.getInstance().level == null || blockAlbedoAtlasView() == 0L) {
            return;
        }
        try {
            ensureWorld(ctx);
        } catch (Throwable t) {
            failed = true;
            CausticaMod.LOGGER.error("RT resource bring-up failed; reverting to vanilla path", t);
        }
    }

    private ExecutorService ensurePipelineCompilerExecutor() {
        if (pipelineCompilerExecutor == null || pipelineCompilerExecutor.isShutdown()) {
            pipelineCompilerExecutor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "Caustica-RT-Pipeline-Compiler");
                thread.setDaemon(true);
                return thread;
            });
        }
        return pipelineCompilerExecutor;
    }

    private RtPipeline ensureWorld(RtContext ctx) {
        if (worldPipeline != null) {
            return worldPipeline;
        }
        // Sky LUTs must exist before bindWorldTextures writes the sky-LUT descriptors.
        if (skyLut == null) {
            skyLut = RtSkyLut.create(ctx);
        }
        if (worldPipelineFuture != null) {
            if (!worldPipelineFuture.isDone()) {
                return null;
            }
            CompletableFuture<AsyncPipelineBundle> completed = worldPipelineFuture;
            worldPipelineFuture = null;
            compilingWorldPipeline = false;
            AsyncPipelineBundle bundle;
            try {
                bundle = completed.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed = true;
                CausticaMod.LOGGER.error("Async RT pipeline creation interrupted; reverting to vanilla path", e);
                return null;
            } catch (ExecutionException e) {
                failed = true;
                CausticaMod.LOGGER.error("Async RT pipeline creation failed; reverting to vanilla path",
                        e.getCause() != null ? e.getCause() : e);
                return null;
            }
            // Device-lifetime compute pipelines are independent of world resource reloads.
            if (bundle.cameraMediaPipeline() != null) {
                if (cameraMediaPipeline == null) {
                    cameraMediaPipeline = bundle.cameraMediaPipeline();
                } else {
                    bundle.cameraMediaPipeline().destroy();
                }
            }
            if (bundle.fogHalfResPipeline() != null) {
                if (fogHalfResPipeline == null) {
                    fogHalfResPipeline = bundle.fogHalfResPipeline();
                } else {
                    bundle.fogHalfResPipeline().destroy();
                }
            }
            if (bundle.cloudMapPipeline() != null) {
                if (cloudMapPipeline == null) {
                    cloudMapPipeline = bundle.cloudMapPipeline();
                } else {
                    bundle.cloudMapPipeline().destroy();
                }
            }
            if (bundle.rainPipeline() != null) {
                if (rainPipeline == null) {
                    rainPipeline = bundle.rainPipeline();
                } else {
                    bundle.rainPipeline().destroy();
                }
            }
            if (bundle.generation() != worldPipelineGeneration) {
                if (bundle.worldPipeline() != null) {
                    bundle.worldPipeline().destroy();
                }
                return startAsyncWorldBuild(ctx);
            }
            worldPipeline = bundle.worldPipeline();
            bindlessTextureCapacity = bundle.bindlessCapacity();
            if (pushRing == null) {
                pushRing = new PushSlot[PUSH_RING];
                for (int i = 0; i < PUSH_RING; i++) {
                    pushRing[i] = new PushSlot(ctx.createBuffer(WORLD_PUSH_SIZE,
                            VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, true, "rt world push " + i));
                }
            }
            if (output != null) {
                worldPipeline.setStorageImage(output.view);
                bindGuideImages();
            }
            bindWorldTextures(ctx);
            reloadRebindRequested = false;
            return worldPipeline;
        }
        return startAsyncWorldBuild(ctx);
    }

    private RtPipeline startAsyncWorldBuild(RtContext ctx) {
        long generation = worldPipelineGeneration;
        int desiredBindlessCapacity = RtEntityTextures.maxTextures();
        String primaryShader = RtDeviceBringup.worldPrimaryRaygenShader();
        String indirectShader = RtDeviceBringup.worldRaygenShader();
        boolean needCameraMedia = cameraMediaPipeline == null;
        boolean needFogHalfRes = fogHalfResPipeline == null;
        boolean needCloudMap = cloudMapPipeline == null;
        boolean needRain = rainPipeline == null;
        boolean firstLaunch = !Files.isRegularFile(
                RtPipelineCache.defaultCacheDirectory().resolve("world-rt-pipeline.vkcache"));
        firstLaunchPipelineCompile = firstLaunch;
        pipelineCompileStartNanos = System.nanoTime();
        compilingWorldPipeline = true;
        CausticaMod.LOGGER.info(
                "Starting async RT pipeline creation (generation={}, bindless={}, firstLaunch={}, raygens={}+{})",
                generation, desiredBindlessCapacity, firstLaunch, primaryShader, indirectShader);
        worldPipelineFuture = CompletableFuture.supplyAsync(() -> {
            RtPipeline createdWorld = null;
            RtCameraMediaPipeline createdCameraMedia = null;
            RtFogHalfResPipeline createdFogHalfRes = null;
            RtCloudMapPipeline createdCloudMap = null;
            RtRainPipeline createdRain = null;
            try {
                if (needCloudMap) {
                    createdCloudMap = RtCloudMapPipeline.create(ctx);
                }
                if (needFogHalfRes) {
                    createdFogHalfRes = RtFogHalfResPipeline.create(ctx);
                }
                if (needCameraMedia) {
                    createdCameraMedia = RtCameraMediaPipeline.create(ctx);
                }
                if (needRain) {
                    createdRain = RtRainPipeline.create(ctx);
                }
                createdWorld = RtPipeline.create(ctx,
                        new String[]{primaryShader, indirectShader, "restir_gi.rgen.spv"},
                        new String[]{"sky.rmiss.spv", "guide.rmiss.spv"},
                        "closest_hit.rchit.spv", "any_hit.rahit.spv",
                        WorldPushConstantsData.BYTE_SIZE, desiredBindlessCapacity);
                return new AsyncPipelineBundle(generation, desiredBindlessCapacity,
                        createdWorld, createdCameraMedia, createdFogHalfRes, createdCloudMap, createdRain);
            } catch (Throwable t) {
                if (createdWorld != null) {
                    createdWorld.destroy();
                }
                if (createdCameraMedia != null) {
                    createdCameraMedia.destroy();
                }
                if (createdFogHalfRes != null) {
                    createdFogHalfRes.destroy();
                }
                if (createdCloudMap != null) {
                    createdCloudMap.destroy();
                }
                if (createdRain != null) {
                    createdRain.destroy();
                }
                throw t;
            }
        }, ensurePipelineCompilerExecutor());
        return null;
    }

    private void refreshPipelineShapeIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadRebindRequested) {
            return;
        }
        int desiredBindlessCapacity = RtEntityTextures.maxTextures();
        if (desiredBindlessCapacity <= bindlessTextureCapacity) {
            return;
        }
        ctx.waitIdle();
        worldPipelineGeneration++;
        worldPipeline.destroy();
        worldPipeline = null;
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
        boundCameraMediaView = 0L;
        boundCloudMapView = 0L;
        boundCloudMapSampler = 0L;
    }

    /**
     * Resolve + bind every world-pipeline texture: the block atlas (binding 2 + bindless fallback slot 0)
     * and the canonical material page bundles in reserved bindless slots. Shared by first creation and
     * the post-reload rebind. Resets the entity bindless registry, recreates material pages, builds
     * the shared material registry, and invalidates old-epoch geometry before tracing resumes.
     */
    private void bindWorldTextures(RtContext ctx) {
        long sampler = atlasSampler(ctx);
        long materialSampler = materialPageSampler(ctx);
        long atlasView = blockAlbedoAtlasView();
        boundBlockAlbedoAtlasHandle = atlasView; // remember what we bound so a reload can detect the new atlas
        worldPipeline.setBlockAlbedoAtlas(atlasView, sampler);
        // Bindless slot 0 = fallback texture (the block atlas) so an entity whose texture can't be
        // resolved samples something defined rather than an unbound (partially-bound) descriptor.
        RtBlockMaterials.INSTANCE.reset();
        RtMaterialOverrides materialOverrides = RtMaterialOverrides.load();
        RtEmissionSemantics emissionSemantics = RtEmissionSemantics.analyze();
        RtBlockMaterials.INSTANCE.prepareAll(ctx, bindlessTextureCapacity, emissionSemantics, materialOverrides);
        RtEntityTextures.INSTANCE.reset(bindlessTextureCapacity);
        worldPipeline.setEntityAlbedoTexture(0, atlasView, sampler);
        RtBlockMaterials.INSTANCE.bindPages(worldPipeline, materialSampler);
        RtMaterialRegistry.INSTANCE.rebuild(ctx, RtBlockMaterials.INSTANCE, materialOverrides);
        materialBindingsReady = true;
        // The world descriptor layout reserves a celestials-atlas slot. The miss shader draws
        // procedural discs and does not sample this image; binding the atlas keeps the layout valid
        // across resource reloads and avoids a separate descriptor-set variant.
        long celView = celestialsAtlasView();
        if (worldPipeline.hasSkyAtlas()) {
            worldPipeline.setSkyAtlas(celView != 0L ? celView : atlasView, sampler);
            // Atmosphere LUTs live for the device's lifetime, but the world pipeline's descriptor sets do
            // not (a resource reload rebuilds it), so rebind them alongside the atlas.
            if (skyLut != null) {
                worldPipeline.setSkyLuts(skyLut.skyViewView(), skyLut.transmittanceView(),
                        skyLut.sampler());
            }
        }
        bindCameraMediaToWorld(ctx);
        bindCloudMapToWorld(ctx);
        // Atlas UVs and material IDs are one resource epoch. Drop old terrain as a unit rather than
        // incrementally displaying old UVs/IDs against the new atlas/table.
        RtTerrain.requestFullClear();
        materialEpochTraceGate = true;
        reservoirs.resetHistory();
        giReservoirs.resetHistory();
        resetFogHalfResHistory();
    }

    private void refreshMaterialBindingsIfNeeded(RtContext ctx) {
        if (worldPipeline == null || reloadRebindRequested) {
            return;
        }
        if (!materialBindingsReady) {
            bindWorldTextures(ctx);
        }
    }

    /** Vulkan image-view of the vanilla celestials atlas (sun + moon-phase sprites), or 0 if unavailable. */
    private static long celestialsAtlasView() {
        try {
            GpuTextureView view = Minecraft.getInstance().getAtlasManager()
                    .getAtlasOrThrow(AtlasIds.CELESTIALS).getTextureView();
            return vkImageView(view);
        } catch (Exception e) {
            return 0L;
        }
    }

    /**
     * Hooked at the HEAD of {@link net.minecraft.client.Minecraft#reloadResourcePacks()} (mixin). A
     * resource reload re-stitches the block atlas (and reloads entity textures): MC frees the old GPU
     * images via its deferred destruction queue, which refuses while any descriptor set still references
     * them ("in use by VkDescriptorSet" → device lost). So we drain in-flight frames and then <b>destroy
     * the world pipeline outright</b> — dropping every descriptor reference (block atlas binding 2 +
     * bindless set) — so MC can free its textures cleanly. The pipeline is cheap to rebuild (no terrain
     * re-upload); {@code ensureWorld} recreates it on the first world frame after the reload, once the new
     * atlas is ready (gated in {@link #composite}). The new material epoch clears terrain before trace.
     */
    public void onResourceReloadStart() {
        reloadRebindRequested = true;
        materialBindingsReady = false;
        worldPipelineGeneration++;
        invalidateSkyAngleHistory();
        reservoirs.resetHistory();
        giReservoirs.resetHistory();
        resetFogHalfResHistory();
        RtEntities.INSTANCE.onResourceReload();
        RtContext ctx = RtContext.currentOrNull();
        if (ctx != null) {
            ctx.waitIdle();
            if (worldPipeline != null) {
                worldPipeline.destroy();
                worldPipeline = null;
                bindlessTextureCapacity = 0;
            }
            boundCameraMediaView = 0L;
            boundCloudMapView = 0L;
            boundCloudMapSampler = 0L;
            if (fogHalfResPipeline != null) {
                fogHalfResPipeline.invalidateImageBindings();
            }
            if (cameraMediaPipeline != null) {
                cameraMediaPipeline.invalidateImageBindings();
            }
            if (cloudMapPipeline != null) {
                cloudMapPipeline.invalidateImageBindings();
            }
            RtMaterialRegistry.INSTANCE.destroy();
        }
    }

    /** Bind the guide buffers into the world pipeline's extra storage-image slots. */
    private void bindGuideImages() {
        if (worldPipeline == null || gNormal == null) {
            return;
        }
        worldPipeline.setExtraStorageImage(0, gNormal.view);
        worldPipeline.setExtraStorageImage(1, gAlbedo.view);
        worldPipeline.setExtraStorageImage(2, gDepth.view);
        worldPipeline.setExtraStorageImage(3, gMotion.view);
        worldPipeline.setExtraStorageImage(4, gSpecAlbedo.view);
        worldPipeline.setExtraStorageImage(5, gSpecMotion.view);
    }

    /** Bind the render-resolution camera participating media image into the world pipeline. */
    private void bindCameraMediaToWorld(RtContext ctx) {
        if (worldPipeline == null || cameraMediaPipeline == null || ctx == null) {
            return;
        }
        RtImage media = cameraMediaPipeline.image();
        if (media == null) {
            return;
        }
        if (boundCameraMediaView == media.view) {
            return;
        }
        ctx.waitIdle();
        worldPipeline.setCameraMediaImage(media.view);
        boundCameraMediaView = media.view;
    }

    private long cloudMapView() {
        return cloudMapPipeline != null && cloudMapPipeline.image() != null
                ? cloudMapPipeline.image().view : 0L;
    }

    private long cloudMapSampler() {
        return skyLut != null ? skyLut.sampler() : 0L;
    }

    /** Bind the per-frame cloud transmittance map into the world pipeline. */
    private void bindCloudMapToWorld(RtContext ctx) {
        if (worldPipeline == null || cloudMapPipeline == null || ctx == null) {
            return;
        }
        long view = cloudMapView();
        long sampler = cloudMapSampler();
        if (view == 0L || sampler == 0L) {
            return;
        }
        if (boundCloudMapView == view && boundCloudMapSampler == sampler) {
            return;
        }
        ctx.waitIdle();
        worldPipeline.setCloudTransmittanceMap(view, sampler);
        boundCloudMapView = view;
        boundCloudMapSampler = sampler;
    }

    private void destroyGuideImages() {
        if (gNormal != null) {
            gNormal.destroy();
            gNormal = null;
        }
        if (gAlbedo != null) {
            gAlbedo.destroy();
            gAlbedo = null;
        }
        if (gDepth != null) {
            gDepth.destroy();
            gDepth = null;
        }
        if (gMotion != null) {
            gMotion.destroy();
            gMotion = null;
        }
        if (gSpecAlbedo != null) {
            gSpecAlbedo.destroy();
            gSpecAlbedo = null;
        }
        if (gSpecMotion != null) {
            gSpecMotion.destroy();
            gSpecMotion = null;
        }
        if (rrOutput != null) {
            rrOutput.destroy();
            rrOutput = null;
        }
    }

    private void ensureOutput(RtContext ctx, int width, int height) {
        // Debug presentation is downstream of the ordinary frame graph and must not change the image
        // being inspected. In particular, toggling it must not rebuild at native resolution or disable
        // the RR path whose render-resolution guide inputs the debug pass visualizes.
        boolean rrEnabled = RtDlssRr.enabled();
        int rrQuality = rrEnabled ? RtDlssRr.quality() : Integer.MIN_VALUE;
        if (output != null && continuationQueue != null
                && displayImage != null && hdrDisplayImage != null && rrOutput != null
                && bloomLevels.length > 0 && exposure.ready()
                && displayW == width && displayH == height
                && renderSizeRrEnabled == rrEnabled && renderSizeRrQuality == rrQuality) {
            return;
        }
        ctx.waitIdle(); // resize is rare; no in-flight frame may use the old image/descriptor
        if (displayImage != null) {
            displayImage.destroy();
        }
        if (hdrDisplayImage != null) {
            hdrDisplayImage.destroy();
        }
        destroyBloomLevels();
        if (output != null) {
            output.destroy();
        }
        if (continuationQueue != null) {
            continuationQueue.destroy();
            continuationQueue = null;
        }
        destroyGuideImages();

        displayW = width;
        displayH = height;
        // The path tracer + its guide buffers run at render res; DLSS-RR (or a fallback blit) upscales
        // to display res. With RR off there is no reconstruction pass, so trace at 1:1 for a faithful reference.
        // With RR on, ask NGX what render resolution its chosen quality mode actually expects rather
        // than assuming a fixed ratio: different quality modes (and driver versions) use different
        // ratios, and DLSSD's own optimal-settings query is the source of truth for what it will accept.
        int[] optimal = rrEnabled ? RtDlssRr.INSTANCE.queryOptimalRenderSize(width, height) : null;
        renderW = optimal != null ? optimal[0] : width;
        renderH = optimal != null ? optimal[1] : height;
        renderSizeRrEnabled = rrEnabled;
        renderSizeRrQuality = rrQuality;

        // RT traces and DLSS-RR reconstruct scene-linear ACEScg in an HDR R16G16B16A16_SFLOAT target,
        // so radiance > 1 and wide-gamut colour survive to the display seam. displayImage stays
        // R8G8B8A8 to match the main target it is copied into
        // (vkCmdCopyImage requires texel-size-compatible formats).
        output = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "trace color " + renderW + "x" + renderH);
        long pixelRecords = Math.multiplyExact((long) renderW, (long) renderH);
        long continuationBytes = Math.multiplyExact(
                Math.multiplyExact(pixelRecords, 2L), PATH_RECORD_BYTES);
        continuationQueue = ctx.createBuffer(continuationBytes,
                VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, false,
                "path continuation queue " + renderW + "x" + renderH + "x2");
        displayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R8G8B8A8_UNORM, "RT display image " + width + "x" + height);
        // PQ-encoded ([0,1], ST.2084) HDR display image, written in parallel by display.comp when HDR mode is active.
        hdrDisplayImage = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "RT HDR display image " + width + "x" + height);
        // Bloom pyramid. Level 0 is half display resolution (the prefilter's 13-tap already covers a 5x5
        // display-pixel footprint, so nothing is lost by starting there); each further level halves again
        // until the look package's level count or the smallest useful size is reached.
        int bloomWidth = Math.max(1, (width + 1) / 2);
        int bloomHeight = Math.max(1, (height + 1) / 2);
        int bloomLevelCount = RtBloomPipeline.levelsFor(bloomWidth, bloomHeight, LOOK.bloom().levels());
        bloomLevels = new RtImage[bloomLevelCount];
        for (int level = 0; level < bloomLevelCount; level++) {
            bloomLevels[level] = ctx.createStorageImage(bloomWidth, bloomHeight,
                    VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT bloom level " + level + " " + bloomWidth + "x" + bloomHeight);
            bloomWidth = Math.max(1, bloomWidth / 2);
            bloomHeight = Math.max(1, bloomHeight / 2);
        }
        // Guide buffers match the trace (render) resolution; DLSS-RR consumes them at render res.
        gNormal = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide normal roughness " + renderW + "x" + renderH);
        gAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide diffuse albedo " + renderW + "x" + renderH);
        gDepth = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R32_SFLOAT, "guide linear depth " + renderW + "x" + renderH);
        gMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide motion " + renderW + "x" + renderH);
        gSpecAlbedo = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "guide specular albedo " + renderW + "x" + renderH);
        gSpecMotion = ctx.createStorageImage(renderW, renderH, VK10.VK_FORMAT_R16G16_SFLOAT, "guide specular motion " + renderW + "x" + renderH);
        // Display-res RT image the display mapper reads. Always present (DLSS-RR target, or blit-upscale fallback).
        rrOutput = ctx.createStorageImage(width, height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT, "DLSS-RR output " + width + "x" + height);
        if (rainPipeline != null) {
            // rrOutput/gDepth/gNormal are rain descriptor inputs. Their replacement can reuse the
            // old Vulkan handles, so invalidate explicitly instead of relying on handle equality.
            rainPipeline.invalidateImageBindings();
        }
        if (handCompositePipeline != null) {
            handCompositePipeline.invalidateBindings();
        }
        if (handFgGuidePipeline != null) {
            handFgGuidePipeline.invalidateBindings();
        }
        if (risPoolPipeline != null) {
            risPoolPipeline.setDepthImage(gDepth.view);
        }
        if (fogHalfResPipeline != null) {
            fogHalfResPipeline.invalidateImageBindings();
            fogHalfResPipeline.ensureResources(ctx, renderW, renderH);
        }
        if (cameraMediaPipeline != null) {
            cameraMediaPipeline.invalidateImageBindings();
            cameraMediaPipeline.ensureResources(ctx, renderW, renderH);
            boundCameraMediaView = 0L;
        }
        exposure.ensureResources(ctx);

        mvHasPrev = false; // recreated images -> first MV frame is zero
        invalidateSkyAngleHistory();
        waterWaveTimeValid = false;
        reservoirs.resetHistory();
        giReservoirs.resetHistory();
        resetFogHalfResHistory();
        if (worldPipeline != null) {
            worldPipeline.setStorageImage(output.view);
            bindGuideImages();
            bindCameraMediaToWorld(ctx);
            bindCloudMapToWorld(ctx);
        }
        RtToneLut boundLookLut = lookLut;
        displayPipeline.setImages(displayImage.view, rrOutput.view, exposure.image().view, hdrDisplayImage.view,
                sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(), hdrToneLut.sampler(),
                boundLookLut.view(), boundLookLut.sampler(), bloomLevels[0].view, bloomPipeline.sampler());
        bloomPipeline.setImages(rrOutput.view, exposure.image().view, bloomLevels);
        debugPresentPipeline.setImages(displayImage.view, gNormal.view, gAlbedo.view, gDepth.view,
                gMotion.view, gSpecAlbedo.view, gSpecMotion.view, rrOutput.view, exposure.image().view,
                exposure.stateBuffer());
    }

    private void destroyBloomLevels() {
        for (RtImage level : bloomLevels) {
            if (level != null) {
                level.destroy();
            }
        }
        bloomLevels = new RtImage[0];
    }

    /**
     * Compute this frame's motion-vector push data: the matrix that projects a current world point
     * into the previous frame's clip space, plus the per-frame camera translation. On the first frame
     * (or after a reset) push the current view-projection with zero delta so MVs come out zero.
     */
    private void updateMotion() {
        mvCurProjView.set(frameProjection).mul(frameViewRotation);
        if (mvHasPrev) {
            double dx = camX - mvPrevCamX;
            double dy = camY - mvPrevCamY;
            double dz = camZ - mvPrevCamZ;
            if (dx * dx + dy * dy + dz * dz > 16.0 * 16.0) {
                reservoirs.resetHistory();
                giReservoirs.resetHistory();
                resetFogHalfResHistory();
            }
            mvPushMatrix.set(mvPrevProjView);
            mvCamDeltaX = (float) dx;
            mvCamDeltaY = (float) dy;
            mvCamDeltaZ = (float) dz;
            fgPrevProjView.set(mvPrevProjView);
        } else {
            mvPushMatrix.set(mvCurProjView);
            mvCamDeltaX = 0f;
            mvCamDeltaY = 0f;
            mvCamDeltaZ = 0f;
            fgPrevProjView.set(mvCurProjView);
        }
        fgCurProjView.set(mvCurProjView);
        fgCamDeltaX = mvCamDeltaX;
        fgCamDeltaY = mvCamDeltaY;
        fgCamDeltaZ = mvCamDeltaZ;
        updateFgCameraSnapshot();
        mvPrevProjView.set(mvCurProjView);
        mvPrevCamX = camX;
        mvPrevCamY = camY;
        mvPrevCamZ = camZ;
        mvHasPrev = true;
    }

    /**
     * Snapshot the jitter-free camera/reprojection data DLSSG needs before the motion-vector state
     * advances. {@code cameraViewToClip}/{@code clipToCameraView} are the projection and its inverse;
     * {@code clipToPrevClip}/{@code prevClipToClip} include the camera translation between frames via
     * {@code T(camDelta)} in camera-relative world space, matching the depth/motion-vector convention.
     */
    private void updateFgCameraSnapshot() {
        // Caustica render targets (backbuffer, depth, motion) are stored bottom-up (row 0 = ndc.y -1)
        // and Y-flipped during swapchain blit, while DLSSG maps row 0 to clip.y = +1. Conjugate the
        // clip matrices by diag(1, -1, 1, 1) and invert cameraUp so clip space matches texture rows.
        fgViewToClip.set(fgFlipY).mul(frameProjection);
        fgClipToCameraView.set(frameProjection).invert().mul(fgFlipY);
        fgMatTmp.set(fgCurProjView).invert();
        fgTranslation.setTranslation(fgCamDeltaX, fgCamDeltaY, fgCamDeltaZ);
        fgMatTmp2.set(fgPrevProjView).mul(fgTranslation);
        fgClipToPrevClip.set(fgFlipY).mul(fgMatTmp2).mul(fgMatTmp).mul(fgFlipY);
        fgMatTmp.set(fgPrevProjView).invert();
        fgTranslation.setTranslation(-fgCamDeltaX, -fgCamDeltaY, -fgCamDeltaZ);
        fgMatTmp2.set(fgCurProjView).mul(fgTranslation);
        fgPrevClipToClip.set(fgFlipY).mul(fgMatTmp2).mul(fgMatTmp).mul(fgFlipY);

        fgViewToWorld.set(frameViewRotation).invert();
        fgCamPos.set((float) camX, (float) camY, (float) camZ);
        fgCamRight.set(1.0f, 0.0f, 0.0f).mulDirection(fgViewToWorld).normalize();
        fgCamUp.set(0.0f, -1.0f, 0.0f).mulDirection(fgViewToWorld).normalize();
        fgCamFwd.set(0.0f, 0.0f, -1.0f).mulDirection(fgViewToWorld).normalize();
        fgCameraNear = frameNear;
        fgCameraFar = frameFar;
        fgCameraFovRadians = frameFovRadians;
        fgCameraAspect = frameAspect;
    }

    private void recordFrame(RtContext ctx, RtPipeline active, GpuTexture nativeColor) {
        long dstImage = vkImage(nativeColor);
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        RtGpuExecutor gpuExecutor = ctx.gpuExecutor();
        // Reserve the graphics-use value that guards this frame's reusable TLAS and entity resources.
        RtGpuExecutor.GraphicsUse graphicsUse = gpuExecutor.beginGraphicsUse(encoder);
        RtGpuExecutor.GraphicsUseWaiter graphicsUseWaiter = gpuExecutor.graphicsUseWaiter();
        RtTerrain terrain = RtTerrain.currentOrNull();
        var level = Minecraft.getInstance().level;
        int skyMode = level == null || !CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.value()
                ? SkyEnvironment.EARTH
                : SkyEnvironment.skyMode(level.dimension().identifier().toString());
        boolean nonEarth = SkyEnvironment.isNonEarth(skyMode);
        WeatherState weather = WeatherSystem.sample(
                level, camX, camY, camZ,
                Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false));
        boolean snowRender = !nonEarth && weather.snow()
                && CausticaConfig.Rt.Weather.SNOW_ENABLED.value();
        boolean snowComposite = !nonEarth && weather.realisticRainEnabled() && snowRender
                && weather.precipitation() > 0f
                && rainPipeline != null && rainPipeline.outputImage() != null;
        boolean rainComposite = !nonEarth && weather.realisticRainEnabled() && weather.rainIntensity() > 0f
                && rainPipeline != null && rainPipeline.outputImage() != null;
        boolean precipitationComposite = rainComposite || snowComposite;
        boolean caveDustActive = !nonEarth
                && CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.value()
                && CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.value() > 0f;
        boolean wetnessDetailsActive = !nonEarth && weather.rainWetnessEnabled()
                && CausticaConfig.Rt.Weather.WETNESS_DETAILS_ENABLED.value();
        float wetnessDetail = wetnessDetailsActive
                ? 1f + CausticaConfig.Rt.Weather.WETNESS_DETAILS_QUALITY.value() : 0f;
        boolean needRain = precipitationComposite;
        boolean needRoof = SkyEnvironment.needRoofHeightmap(skyMode,
                weather.fogDensity() > 0f || caveDustActive
                        || (wetnessDetailsActive && weather.wetness() > 0f));
        RtBuffer rainHeightBuffer = null;
        RtBuffer roofHeightBuffer = null;
        if (needRain || needRoof) {
            // The heightmap ring waits only for the slot it reuses, and its addresses travel in the
            // rain push constants and WorldPush, so publishing a new grid cannot mutate an in-flight
            // descriptor set or frame.
            RtRainHeightmap.Heightmaps heightmaps = rainHeightmap.ensure(ctx, level, camX, camZ,
                    terrain.blockX, terrain.blockZ, needRain, needRoof,
                    graphicsUseWaiter, graphicsUse);
            if (heightmaps != null) {
                rainHeightBuffer = heightmaps.rain();
                roofHeightBuffer = heightmaps.roof();
            }
        }
        if (precipitationComposite) {
            rainPipeline.setHeightmap(rainHeightBuffer);
        }
        // Reuse a completed readback slot, then latch one pre-exposure value for both raygen and resolve.
        // The scene-state bias is supplied below once this frame's camera medium and sky are known; it
        // must still be latched before any world push data is written.
        pendingGraphicsUse = graphicsUse;
        RtEntities.FrameEntities frameEntities = null;
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_COMMAND_BUFFER, cmd.address(), "composite command buffer");
        int debugView = debugView();
        try (MemoryStack stack = MemoryStack.stackPush(); RtDebugLabels.Scope frameLabel = RtDebugLabels.scope(ctx, cmd, "composite frame")) {
            gpuProfiler.beginFrame(ctx, cmd, renderW, renderH, displayW, displayH);
            // RR drives the upscale: trace + jitter at render res, DLSS-RR denoises+upscales to display.
            // A debug view observes this ordinary path; it never changes jitter or disables RR.
            boolean rrPath = RtDlssRr.enabled();
            float jitterX = 0f;
            float jitterY = 0f;
            if (rrPath) {
                CausticaJitter.INSTANCE.prepare(renderW, renderH, displayW);
                jitterX = CausticaJitter.INSTANCE.jitterPixelsX() * jitterSignX();
                jitterY = CausticaJitter.INSTANCE.jitterPixelsY() * jitterSignY();
            }

            boolean rrDone = false;
            // Select the next BDA ring slot; the generated WorldPushData serializer fills it once all
            // frame-derived values (including entity addresses and block-breaking entries) are known.
            pushSlot = (pushSlot + 1) % PUSH_RING;
            PushSlot selectedPushSlot = pushRing[pushSlot];
            graphicsUseWaiter.await(selectedPushSlot.graphicsUse);
            selectedPushSlot.graphicsUse.mark(graphicsUse);
            RtBuffer pushBuf = selectedPushSlot.buffer;
            ByteBuffer push = MemoryUtil.memByteBuffer(pushBuf.mapped, WORLD_PUSH_SIZE);
            frameInvViewProj.set(frameProjection).mul(frameViewRotation).invert();
            // flags: camera-in-water (so the path tracer starts in the water medium when the eye is
            // submerged, fixing the air→water first-segment orientation) and animated water normals.
            // Bit 1 remains unused to avoid conflicting with stale external readers.
            int flags = 0;
            float cameraWaterDepth = 0.0f;
            double eyeX = camX;
            double eyeY = camY;
            double eyeZ = camZ;
            {
                // Recover the exact pinhole eye (including view bobbing) matching primaryCameraEye()
                // in math.slang so the CPU submerged flag and GPU primary ray origin test the same point.
                float ex = frameInvViewProj.m20();
                float ey = frameInvViewProj.m21();
                float ez = frameInvViewProj.m22();
                float ew = frameInvViewProj.m23();
                if (Math.abs(ew) > 1.0e-6f) {
                    eyeX += ex / ew;
                    eyeY += ey / ew;
                    eyeZ += ez / ew;
                }
            }
            if (level != null) {
                cameraBlockPos.set(Mth.floor(eyeX), Mth.floor(eyeY), Mth.floor(eyeZ));
                // Height-aware, mirroring vanilla's own Camera.getFluidInCamera(): a plain block-granular
                // test wrongly flags the eye submerged anywhere in a water column's top block, even well
                // above its actual surface (shallow/flowing water, or standing with your head just over a
                // source block).
                FluidState fs = level.getFluidState(cameraBlockPos);
                if (fs.is(FluidTags.WATER) && eyeY < cameraBlockPos.getY() + fs.getHeight(level, cameraBlockPos)) {
                    flags |= 0b01;
                    // The medium starts at the eye, but in-scatter needs the distance from the actual
                    // upper water surface. Walk the contiguous water column once per frame instead of
                    // treating the eye's current block top as the surface when the eye is deep.
                    waterSurfacePos.set(cameraBlockPos);
                    while (waterSurfacePos.getY() < level.getMaxY()) {
                        waterSurfacePos.move(0, 1, 0);
                        if (!level.getFluidState(waterSurfacePos).is(FluidTags.WATER)) {
                            waterSurfacePos.move(0, -1, 0);
                            break;
                        }
                    }
                    FluidState surfaceFluid = level.getFluidState(waterSurfacePos);
                    float surfaceY = waterSurfacePos.getY() + (surfaceFluid.is(FluidTags.WATER)
                            ? surfaceFluid.getHeight(level, waterSurfacePos) : 1.0f);
                    cameraWaterDepth = Math.max(0.0f, surfaceY - (float) eyeY);
                }
            }
            if (waterWaves()) {
                flags |= 0b10000; // animated water wave normals
            }
            if (SkyEnvironment.cloudsAllowed(skyMode)
                    && (weather.cloudsEnabled() || weather.highCloudsEnabled())) {
                flags |= 1 << 8;
            }
            if (SkyEnvironment.effectiveFogEnabled(skyMode, weather.fogEnabled())) {
                flags |= 1 << 9;
            }
            if (snowRender) {
                flags |= 1 << 10;
            }
            if (!nonEarth && weather.realisticRainEnabled()) {
                flags |= 1 << 11;
            }
            if (!nonEarth && weather.rainWetnessEnabled()) {
                flags |= 1 << 12;
            }
            if (!nonEarth && CausticaConfig.Rt.Weather.WETNESS_SECONDARY_PROBE.value()) {
                flags |= 1 << 18;
            }
            if (!nonEarth && CausticaConfig.Rt.Weather.UNDERWATER_GODRAYS_ENABLED.value()) {
                flags |= 1 << 17;
            }
            if (CausticaConfig.Rt.Weather.FOG_ANALYTIC_TAIL.value()) {
                flags |= 1 << 16;
            }
            if (CausticaConfig.Rt.Materials.TAIL_MIPS.value()) {
                flags |= 1 << 19;
            }
            if (CausticaConfig.Rt.Materials.DIELECTRIC_EMISSION.value()) {
                flags |= 1 << 20;
            }
            if (CausticaConfig.Rt.Materials.DIELECTRIC_GGX.value()) {
                flags |= 1 << 21;
            }
            if (CausticaConfig.Rt.Materials.WATER_PBR.value()) {
                flags |= 1 << 22;
            }
            // Auto-exposure gets a scene-aware bias only after the camera medium and solar elevation are
            // known. Manual exposure ignores it, and the bias is applied inside the resolve's absolute
            // clamp so it can lift dark underwater/night scenes without overriding highlight protection.
            boolean submerged = (flags & 0b01) != 0;
            var skyProbe = Minecraft.getInstance().gameRenderer.mainCamera().attributeProbe();
            float skyPartial = Minecraft.getInstance().getDeltaTracker().getGameTimeDeltaPartialTick(false);
            float sunAngle = skyProbe.getValue(EnvironmentAttributes.SUN_ANGLE, skyPartial)
                    * (float) (Math.PI / 180.0);
            float noonTilt = LOOK.sky().sunNoonSouthTiltDegrees() * (float) (Math.PI / 180.0);
            boolean night = Math.cos(noonTilt) * Math.cos(sunAngle) < -0.02f;
            float nightFactor = Math.clamp(
                    (float) ((-(Math.cos(noonTilt) * Math.cos(sunAngle)) - 0.02) / 0.16), 0f, 1f);
            var player = Minecraft.getInstance().player;
            boolean nightVision = player != null && player.hasEffect(MobEffects.NIGHT_VISION);
            boolean conduitPower = player != null && player.hasEffect(MobEffects.CONDUIT_POWER);
            boolean waterBreathing = player != null && player.hasEffect(MobEffects.WATER_BREATHING);
            float sceneEvBias = 0.0f;
            int sceneFlags = 0;
            if (submerged) {
                sceneEvBias += CausticaConfig.Rt.Exposure.UNDERWATER_EV_BIAS.value();
                sceneFlags |= RtExposure.SCENE_FLAG_SUBMERGED;
            }
            if (night) {
                // Attenuate night EV lift inside enclosed rooms and caves where sky light cannot
                // reach, preventing sealed interiors from getting washed-out grey blacks at night.
                float targetSkyOpen = 1.0f;
                if (level != null) {
                    int skyLight = level.getBrightness(LightLayer.SKY, cameraBlockPos);
                    float t = Math.clamp((skyLight - 2.0f) / 10.0f, 0.0f, 1.0f);
                    targetSkyOpen = t * t * (3.0f - 2.0f * t);
                }
                if (!nightSkyOpenValid) {
                    smoothedNightSkyOpen = targetSkyOpen;
                    nightSkyOpenValid = true;
                } else {
                    smoothedNightSkyOpen += (targetSkyOpen - smoothedNightSkyOpen) * 0.08f;
                }
                sceneEvBias += CausticaConfig.Rt.Exposure.NIGHT_EV_BIAS.value() * smoothedNightSkyOpen;
                sceneFlags |= RtExposure.SCENE_FLAG_NIGHT;
            } else {
                nightSkyOpenValid = false;
            }
            if (submerged && night) {
                sceneEvBias += CausticaConfig.Rt.Exposure.UNDERWATER_NIGHT_EV_BIAS.value();
            }
            if (nightVision) {
                sceneEvBias += 2.0f;
                sceneFlags |= RtExposure.SCENE_FLAG_NIGHT_VISION;
            }
            if (conduitPower) {
                sceneEvBias += 1.0f;
                sceneFlags |= RtExposure.SCENE_FLAG_CONDUIT_POWER;
            }
            if (waterBreathing) {
                sceneFlags |= RtExposure.SCENE_FLAG_WATER_BREATHING;
            }
            exposure.beginFrame(graphicsUseWaiter, sceneEvBias, sceneFlags);

            // Water parameters: camera-biome tint plus wrapped animation time. Per-water-body tint
            // comes from the primitive; this is the fallback for a camera already inside the medium.
            float wtr = 0.25f, wtg = 0.46f, wtb = 0.9f; // neutral ocean-ish default if no level/biome
            if (level != null) {
                int wc = BiomeColors.getAverageWaterColor(level, cameraBlockPos);
                wtr = ((wc >> 16) & 0xFF) / 255f;
                wtg = ((wc >> 8) & 0xFF) / 255f;
                wtb = (wc & 0xFF) / 255f;
            }
            float waterWaveTime = (float) (System.nanoTime() / 1.0e9 % 3600.0);
            float waterWaveDelta = waterWaveTime - previousWaterWaveTime;
            // A first frame, long pause, or one-hour phase wrap has no adjacent wave frame to reproject.
            // Use the current phase so the reflection MV is neutral instead of manufacturing a huge jump.
            float priorWaterWaveTime = waterWaveTimeValid
                    && waterWaveDelta >= 0f && waterWaveDelta <= 0.25f
                    ? previousWaterWaveTime : waterWaveTime;
            previousWaterWaveTime = waterWaveTime;
            waterWaveTimeValid = true;
            Float4 waterParams = linearAcesCgFromSrgb(wtr, wtg, wtb, waterWaveTime);
            // Wave-domain anchor: the terrain rebase origin reduced mod 4096 (kept small for shader
            // float precision). hitPos.xz (rebased) + anchor reconstructs a world-pinned coordinate, so the
            // ripple pattern stays fixed in the world as the player moves and the rebase origin shifts.
            Float4 waterAnchor = new Float4(terrain.blockX & WATER_ANCHOR_MASK,
                    terrain.blockZ & WATER_ANCHOR_MASK, priorWaterWaveTime, cameraWaterDepth);

            // Ambient micro-ecology simulation: leaves, fireflies, waterfall mist, and cave drips.
            // Firefly light offers feed the dynamic light pool below; ripple/mist records publish
            // through the ambient-effects ring before world push constants are written.
            long ambientNow = System.nanoTime();
            float ambientDt = ambientLastNanos == 0L ? (1f / 60f)
                    : (float) ((ambientNow - ambientLastNanos) / 1.0e9);
            ambientLastNanos = ambientNow;
            AmbientParticleSystem.INSTANCE.update(level, camX, camY, camZ, weather,
                    nightFactor, ambientDt);
            ambientEffects.update(ctx, AmbientParticleSystem.INSTANCE.rippleOutputs(),
                    AmbientParticleSystem.INSTANCE.mistOutputs(),
                    waterWaveTime, priorWaterWaveTime,
                    terrain.blockX, terrain.blockY, terrain.blockZ,
                    graphicsUse, graphicsUseWaiter);
            if (ambientEffects.active()) {
                flags |= 1 << 29;
            }

            boolean lowCloudsActive = SkyEnvironment.cloudsAllowed(skyMode) && weather.cloudsEnabled();
            boolean highCloudsActive = SkyEnvironment.cloudsAllowed(skyMode) && weather.highCloudsEnabled();
            float preHalfResFogDensity = SkyEnvironment.effectiveFogDensity(skyMode, weather.fogDensity());
            float preHalfResCaveDust = SkyEnvironment.effectiveCaveDustDensity(skyMode,
                    CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.value(),
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.value());
            boolean fogHalfResActive = CausticaConfig.Rt.Weather.FOG_HALF_RES_ENABLED.value()
                    && (flags & 0b01) == 0
                    && (lowCloudsActive || highCloudsActive
                        || preHalfResFogDensity > 0f || preHalfResCaveDust > 0f || ambientEffects.hasMist())
                    && fogHalfResPipeline != null && fogHalfResPipeline.ready();
            if (fogHalfResActive) {
                flags |= 1 << 25;
            }
            float fogHalfResPack = fogHalfResActive
                    ? 1f + CausticaConfig.Rt.Weather.FOG_HALF_RES_QUALITY.value() : 0f;

            dynamicLights.update(ctx, level, camX, camY, camZ,
                    terrain.blockX, terrain.blockY, terrain.blockZ,
                    graphicsUse, graphicsUseWaiter,
                    AmbientParticleSystem.INSTANCE.lightOffers());
            if (dynamicLights.active()) {
                flags |= 1 << 13;
            }
            if (dynamicLights.fadeActive()) {
                flags |= 1 << 15;
            }
            if (terrain.lodTableAddress() != 0L) {
                flags |= 1 << 14;
            }
            if (CausticaConfig.Rt.Terrain.LOD_DYNAMIC_LIGHTS.value()) {
                flags |= WORLD_FLAG_LOD_DYNAMIC_LIGHTS;
            }

            // Rebuild the TLAS this frame from static section instances merged with dynamic entity
            // instances, bind it into the pipeline's descriptor ring, record the build, then barrier so
            // the trace sees the finished TLAS. Section BLASes are already built (async, by RtTerrain);
            // only the cheap instance-level TLAS is rebuilt per frame. Retired terrain geometry/table
            // generations are reclaimed by graphics-timeline completion.
            // Entity BLASes are built inline below and merged into the per-frame TLAS. geomTableAddr
            // feeds the hit shader entity path (per-prim normal/tint) and motion vectors.
            RtEntities.FrameEntities fe = RtEntities.INSTANCE.beginFrame(ctx, terrain.staticInstances(),
                    terrain.blockX, terrain.blockY, terrain.blockZ, camX, camY, camZ, frameProjection, frameViewRotation);
            frameEntities = fe;
            // Block-breaking overlay: resolves each destroy-stage RenderType's texture into the
            // SAME bindless entity-texture array (destroy_stage_N.png is a standalone Sampler0 texture,
            // not a block-atlas sprite — see ModelBakery.BREAKING_LOCATIONS/DESTROY_TYPES), so any newly
            // resolved slot rides along with the uploadPending() call right below.
            BreakEntry[] breaking = breakingEntries(terrain);
            float effectiveCloudCoverage = lowCloudsActive ? weather.cloudCoverage() : 0f;
            float effectiveCloudDensity = lowCloudsActive ? weather.cloudDensity() : 0f;
            float effectiveHighCloudCoverage = highCloudsActive ? weather.highCloudCoverage() : 0f;
            float effectiveHighCloudDensity = highCloudsActive ? weather.highCloudDensity() : 0f;
            boolean cloudMapActive = CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED.value()
                    && (lowCloudsActive || highCloudsActive)
                    && weather.cloudLightSteps() > 0
                    && cloudMapPipeline != null && cloudMapPipeline.ready();
            if (cloudMapActive) {
                flags |= 1 << 26;
            }
            if (CausticaConfig.Rt.Weather.CLOUD_FAST_HIGH.value()) {
                flags |= 1 << 27;
            }
            boolean cameraMediaActive = (flags & 0b01) == 0
                    && (lowCloudsActive || highCloudsActive
                        || preHalfResFogDensity > 0f || preHalfResCaveDust > 0f || ambientEffects.hasMist())
                    && cameraMediaPipeline != null && cameraMediaPipeline.ready();
            if (cameraMediaActive) {
                flags |= WORLD_FLAG_CAMERA_MEDIA;
            }
            float cloudMapPack = cloudMapActive
                    ? 1f + CausticaConfig.Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY.value() : 0f;
            float effectiveFogDensity = SkyEnvironment.effectiveFogDensity(skyMode, weather.fogDensity());
            float effectiveFogFalloff = SkyEnvironment.effectiveFogFalloff(skyMode, weather.fogFalloff());
            float effectiveFogOcclusion = SkyEnvironment.effectiveFogOcclusion(skyMode,
                    CausticaConfig.Rt.Weather.FOG_OCCLUSION.value());
            float effectiveCaveDust = SkyEnvironment.effectiveCaveDustDensity(skyMode,
                    CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.value(),
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.value());
            boolean effectiveGodRays = SkyEnvironment.godRaysAllowed(skyMode)
                    && CausticaConfig.Rt.Weather.GODRAYS_ENABLED.value();
            float effectivePrecipitation = nonEarth ? 0f : weather.precipitation();
            float effectiveThunder = nonEarth ? 0f : weather.thunder();
            float effectiveLightning = nonEarth ? 0f : weather.lightning();
            float effectiveSnow = snowRender ? 1f : 0f;
            float effectiveSunTransmittance = nonEarth ? 1f : weather.sunTransmittance();
            float effectiveStormSun = nonEarth ? 1f : weather.stormSunTransmittance();
            float effectiveStormSky = nonEarth ? 1f : weather.stormSkyScale();
            float effectiveRainIntensity = nonEarth ? 0f : weather.rainIntensity();
            float effectiveWetness = nonEarth ? 0f : weather.wetness();
            float effectivePuddleCoverage = nonEarth ? 0f : weather.puddleCoverage();
            float rainStreakControl = CausticaConfig.Rt.Weather.RAIN_STREAKS_ENABLED.value()
                    ? 1f + CausticaConfig.Rt.Weather.RAIN_STREAK_QUALITY.value() : 0f;
            float rainStreakDistance = CausticaConfig.Rt.Weather.RAIN_STREAK_DISTANCE.value();
            float localLightConesStrength = CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.value()
                    ? CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.value() : 0f;
            int currentFogConfigHash = java.util.Objects.hash(
                    skyMode, fogHalfResPack,
                    CausticaConfig.Rt.Weather.FOG_ENABLED.value(),
                    CausticaConfig.Rt.Weather.FOG_DENSITY.value(),
                    CausticaConfig.Rt.Weather.FOG_OCCLUSION.value(),
                    CausticaConfig.Rt.Weather.CAVE_DUST_ENABLED.value(),
                    CausticaConfig.Rt.Weather.CAVE_DUST_DENSITY.value(),
                    CausticaConfig.Rt.Weather.GODRAYS_ENABLED.value(),
                    CausticaConfig.Rt.Weather.GODRAY_QUALITY.value(),
                    CausticaConfig.Rt.Weather.GODRAY_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_ENABLED.value(),
                    CausticaConfig.Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH.value(),
                    CausticaConfig.Rt.Weather.CLOUDS_ENABLED.value(),
                    CausticaConfig.Rt.Weather.HIGH_CLOUDS_ENABLED.value());
            if (!fogHalfResActive || currentFogConfigHash != fogHalfResConfigHash) {
                resetFogHalfResHistory();
                fogHalfResConfigHash = currentFogConfigHash;
            }
            float framePreExposure = exposure.preExposure();
            float fogHistoryPreExposure = fogHalfResActive ? fogHalfResPrevPreExposure : 0f;
            float rainRippleControl = CausticaConfig.Rt.Weather.RAIN_RIPPLES_ENABLED.value()
                    ? 1f + CausticaConfig.Rt.Weather.RAIN_RIPPLES_QUALITY.value() : 0f;
            float rainEntityShelter = CausticaConfig.Rt.Weather.RAIN_ENTITY_SHELTER.value() ? 1f : 0f;
            float weatherAnimation = weather.animationSeconds();
            SkyPush sky = skyPush(weatherAnimation);
            new WorldPushData(
                    frameInvViewProj,
                    new Float3((float) (camX - terrain.blockX), (float) (camY - terrain.blockY),
                            (float) (camZ - terrain.blockZ)),
                    (int) frameCounter,
                    mvPushMatrix,
                    new Float3(mvCamDeltaX, mvCamDeltaY, mvCamDeltaZ),
                    spp(),
                    new Float2(jitterX, jitterY),
                    flags,
                    maxBounces(),
                    sky.celestial(),
                    sky.look0(),
                    sky.look1(),
                    sky.look2(),
                    sky.look3(),
                    sky.skyPrev(),
                    new Float4(rainStreakControl, rainStreakDistance, localLightConesStrength,
                            fogHistoryPreExposure),
                    sky.moonUv(),
                    new Float4(effectiveCloudCoverage, effectiveCloudDensity,
                            weather.cloudBaseRelative(), weather.cloudThickness()),
                    new Float4(effectiveFogDensity, weather.fogBaseRelative(),
                            effectiveFogFalloff, weather.fogMaxDistance()),
                    new Float4(weather.windX(), weather.windZ(),
                            weatherAnimation, effectivePrecipitation),
                    new Float4(effectiveSunTransmittance, effectiveThunder,
                            effectiveSnow, weather.cloudDetailScale()),
                    new Float4(weather.anchorX(), weather.anchorZ(),
                            weather.cloudSteps(), weather.cloudLightSteps()),
                    new Float4(effectiveHighCloudCoverage, effectiveHighCloudDensity,
                            weather.highCloudBaseRelative(), weather.highCloudThickness()),
                    new Float4(effectiveStormSun, effectiveStormSky,
                            weather.highCloudDetailScale(), CausticaConfig.Rt.Weather.CLOUD_TYPE.value()),
                    waterParams,
                    waterAnchor,
                    mvCurProjView,
                    breaking.length,
                    breaking,
                    // RIS emitter NEE: candidate count (0 = emitter NEE off; the shader also requires
                    // lightCount > 0, so an empty buffer leaves only direct-hit emission). The light buffer
                    // device addresses themselves are pc.light*Addr — every 64-bit address lives in the
                    // push-constant block now, not here.
                    new Float4(terrain.lightRebaseOffsetX(), terrain.lightRebaseOffsetY(),
                            terrain.lightRebaseOffsetZ(), terrain.lightInvGlobalPowerSum()),
                    new Float4(terrain.lightGridOriginX(), terrain.lightGridOriginY(), terrain.lightGridOriginZ(), 16f),
                    new Int4(terrain.lightGridDimX(), terrain.lightGridDimY(), terrain.lightGridDimZ(), 0),
                    terrain.lightCount(),
                    CausticaConfig.Rt.Lights.RIS_CANDIDATES.value(),
                    // Must be the SAME value the exposure resolve divides out this frame (it reads it
                    // from the same RtExposure accessor), or the two stop cancelling.
                    exposure.preExposure(),
                    new Float4(effectiveRainIntensity, effectiveWetness,
                            effectivePuddleCoverage, weather.rainTime()),
                    new Float4(weather.windX(), weather.windZ(),
                            weather.rainSpeed(), weather.rainStreakLength()),
                    new Float4(weather.wetnessStrength(), weather.wetnessRoughness(),
                            weather.rainSplashStrength(), weather.puddleRippleStrength()),
                    new Float4(terrain.blockX & WATER_ANCHOR_MASK, (float) terrain.blockY,
                            terrain.blockZ & WATER_ANCHOR_MASK, 1f),
                    new Float4(weather.rainDensity(), weather.rainMaxDistance(),
                            weather.rainSplashRadius(), weather.previousRainTime()),
                    new Int4(dynamicLights.count(), dynamicLights.capacity(),
                            dynamicLights.stateFlags(), dynamicLights.generation()),
                    new Float4(CausticaConfig.Rt.Weather.FOG_QUALITY.value(),
                            effectiveFogOcclusion,
                            effectiveCaveDust,
                            CausticaConfig.Rt.Weather.CLOUD_QUALITY.value()),
                    new Float4(
                            effectiveGodRays ? 1f : 0f,
                            CausticaConfig.Rt.Weather.GODRAY_QUALITY.value(),
                            CausticaConfig.Rt.Weather.GODRAY_STRENGTH.value(),
                            CausticaConfig.Rt.Weather.CAUSTICS_ENABLED.value()
                                    ? 1f + CausticaConfig.Rt.Weather.CAUSTIC_QUALITY.value() : 0f),
                    new Float4(weather.windOffsetX(), weather.windOffsetZ(), fogHalfResPack,
                            cloudMapPack),
                    new Float4(effectiveLightning, weather.lightningDirX(), weather.lightningDirZ(),
                            CausticaConfig.Rt.Weather.LIGHTNING_QUALITY.value()),
                    new Float4(wetnessDetail, weather.snowResidual(), rainRippleControl,
                            rainEntityShelter),
                    new Float4(
                            CausticaConfig.Rt.Materials.PARALLAX_ENABLED.value()
                                    ? 1f + CausticaConfig.Rt.Materials.PARALLAX_QUALITY.value() : 0f,
                            CausticaConfig.Rt.Materials.PARALLAX_DEPTH.value(),
                            0f, 0f),
                    roofHeightBuffer == null ? 0L : roofHeightBuffer.deviceAddress,
                    new Float4(weather.cumulusWeight(), weather.stratusWeight(),
                            weather.cumulonimbusWeight(),
                            CausticaConfig.Rt.Weather.CLOUD_BLENDED_STYLE.value() ? 1f : 0f),
                    ambientEffects.bufferAddress()
            ).write(push);
            pushBuf.flush(0L, WORLD_PUSH_SIZE);
            // Upload any entity textures registered this frame into the bindless set before the trace.
            RtEntityTextures.INSTANCE.uploadPending(active, atlasSampler(ctx));
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.foliageRefit")) {
                terrain.recordWavingFoliage(ctx, cmd, camX, camY, camZ, weather,
                        graphicsUse, graphicsUseWaiter);
            }
            // Build the entity BLAS, the TLAS that references it and the terrain BLAS, then the trace.
            // Barriers separate each stage; the graphics-use timeline guards resource reuse.
            if (!fe.blas().isEmpty()) {
                try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.blasRecord")) {
                    RtAccel.recordBlasBuilds(ctx, cmd, fe.blas());
                }
                RtBarriers.asBuildToAsBuild(cmd, stack);
            }
            RtAccel.PreparedTlas frameTlas;
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.prepareTlas")) {
                frameTlas = RtAccel.prepareTlas(ctx, fe.baseInstances(), fe.dynamicInstances(), tlasRing,
                        graphicsUse);
            }
            active.setTlas(frameTlas.accel.handle, graphicsUse, graphicsUseWaiter);
            currentTlasHandle = frameTlas.accel.handle;
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.recordTlas")) {
                RtAccel.recordTlasBuild(ctx, cmd, frameTlas);
            }
            gpuProfiler.mark(cmd, 0);

            // Push the BDA ring slot's address plus the small hot subset used directly by the shaders.
            RtReservoirBuffer.Frame reservoirFrame = reservoirs.beginFrame(graphicsUse);
            RtGiReservoirBuffer.Frame giReservoirFrame = giReservoirs.beginFrame(graphicsUse);
            RtRisPool.Frame risPoolFrame = risPool.beginFrame(graphicsUse);
            boolean risPoolOn = risPoolRequested() && risPoolFrame.address() != 0L
                    && terrain.lightCount() > 0 && terrain.lightBufferAddress() != 0L;
            boolean restirOn = restirRequested() && reservoirFrame.currentAddress() != 0L;
            int restirConfig = RtReservoirBuffer.packConfig(restirOn,
                    CausticaConfig.Rt.Lights.RESTIR_QUALITY.value(), reservoirFrame.resetHistory(), risPoolOn,
                    CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.value(),
                    CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.value());
            boolean restirGiOn = restirGiRequested() && giReservoirFrame.currentAddress() != 0L;
            int restirGiConfig = RtGiReservoirBuffer.packConfig(restirGiOn,
                    CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.value(),
                    giReservoirFrame.resetHistory(),
                    CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.value(),
                    CausticaConfig.Rt.Lights.RESTIR_DISOCLUSION_BOOST.value(),
                    CausticaConfig.Rt.Lights.RESTIR_VISIBILITY_REUSE.value());
            ByteBuffer pushConstants = stack.malloc(WorldPushConstantsData.BYTE_SIZE);
            new WorldPushConstantsData(pushBuf.deviceAddress, terrain.tableAddress(), fe.geomTableAddr(),
                    RtMaterialRegistry.INSTANCE.tableAddress(),
                    terrain.lightBufferAddress(), terrain.lightAliasBufferAddress(),
                    terrain.lightLocalAliasBufferAddress(), terrain.lightGridCellBufferAddress(),
                    terrain.lightGridSpanBufferAddress(), continuationQueue.deviceAddress,
                    (int) frameCounter, dynamicLights.bufferAddress(),
                    terrain.lodTableAddress(),
                    restirOn ? reservoirFrame.previousAddress() : 0L,
                    restirOn ? reservoirFrame.currentAddress() : 0L,
                    restirConfig, risPoolOn ? risPoolFrame.address() : 0L,
                    CausticaConfig.Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD.value(),
                    CausticaConfig.Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD.value(),
                    restirGiOn ? giReservoirFrame.previousAddress() : 0L,
                    restirGiOn ? giReservoirFrame.currentAddress() : 0L,
                    restirGiConfig).write(pushConstants);
            // Sky LUTs and the cloud transmittance map depend only on WorldPush (and the static
            // transmittance LUT), so both overlap with the TLAS build and share one pre-primary barrier.
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("frame.skyLut")) {
                skyLut.record(cmd, pushBuf.deviceAddress, !nonEarth);
            }
            gpuProfiler.mark(cmd, 1);
            if (cloudMapActive) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "cloud map");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.cloudMap")) {
                    cloudMapPipeline.dispatch(cmd, pushConstants);
                }
            }
            RtBarriers.prePrimaryToTraceAndCompute(cmd, stack);
            gpuProfiler.mark(cmd, 2);

            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world primary trace");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.tracePrimary")) {
                active.trace(cmd, renderW, renderH, pushConstants, 0);
            }
            RtBarriers.rtToComputeAndRt(cmd, stack);
            gpuProfiler.mark(cmd, 3);
            // fogHalfRes, risPool, and restirGi depend only on primary outputs and overlap without
            // intervening barriers. cameraMedia waits only for fogHalfRes via a compute-to-compute barrier.
            if (fogHalfResActive) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fog half-res");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.fogHalfRes")) {
                    fogHalfResPipeline.setTlas(frameTlas.accel.handle, graphicsUse, graphicsUseWaiter);
                    int halfW = Math.max(1, (renderW + 1) / 2);
                    int halfH = Math.max(1, (renderH + 1) / 2);
                    fogHalfResPipeline.dispatch(cmd, pushConstants, halfW, halfH);
                }
            }
            gpuProfiler.mark(cmd, 4);
            if (risPoolOn) {
                try (RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.risPool")) {
                    risPoolPipeline.dispatch(cmd,
                            new RisPoolPushData(pushBuf.deviceAddress, terrain.lightBufferAddress(),
                                    terrain.lightAliasBufferAddress(), terrain.lightLocalAliasBufferAddress(),
                                    terrain.lightGridCellBufferAddress(), terrain.lightGridSpanBufferAddress(),
                                    risPoolFrame.address(), renderW, renderH, RtRisPool.TILE_SIZE,
                                    RtRisPool.POOL_SIZE),
                            RtRisPool.tilesX(renderW), RtRisPool.tilesY(renderH));
                }
            }
            gpuProfiler.mark(cmd, 5);
            boolean restirGiDispatched = false;
            if (restirGiOn && CausticaConfig.Rt.Composite.MAX_BOUNCES.value() >= 1) {
                int giW = RtGiReservoirBuffer.resolutionWidth(renderW,
                        CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.value(),
                        CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.value());
                int giH = RtGiReservoirBuffer.resolutionHeight(renderH,
                        CausticaConfig.Rt.Lights.RESTIR_GI_QUALITY.value(),
                        CausticaConfig.Rt.Lights.RESTIR_GI_FULL_RES.value());
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "ReSTIR GI trace");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.traceRestirGi")) {
                    active.trace(cmd, giW, giH, pushConstants, 2);
                }
                restirGiDispatched = true;
            }
            gpuProfiler.mark(cmd, 6);
            if (cameraMediaActive) {
                if (fogHalfResActive) {
                    RtBarriers.computeToComputeAndTransfer(cmd, stack);
                    fogHalfResPipeline.copyToHistory(cmd);
                }
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "camera media");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.cameraMedia")) {
                    cameraMediaPipeline.setTlas(frameTlas.accel.handle, graphicsUse, graphicsUseWaiter);
                    cameraMediaPipeline.dispatch(cmd, pushConstants, renderW, renderH);
                }
                if (fogHalfResActive) {
                    RtBarriers.transferToCompute(cmd, stack);
                }
            } else if (fogHalfResActive) {
                RtBarriers.computeToComputeAndTransfer(cmd, stack);
                fogHalfResPipeline.copyToHistory(cmd);
                RtBarriers.transferToCompute(cmd, stack);
            }
            fogHalfResPrevPreExposure = fogHalfResActive
                    && Float.isFinite(framePreExposure) && framePreExposure > 0f
                    ? framePreExposure : 0f;
            if (fogHalfResActive || risPoolOn || restirGiDispatched || cameraMediaActive) {
                RtBarriers.computeAndRtToRt(cmd, stack);
            }
            gpuProfiler.mark(cmd, 7);
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "world indirect trace");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.traceIndirect")) {
                active.trace(cmd, renderW, renderH, pushConstants, 1);
            }
            RtBarriers.rtToComputeAndTransfer(cmd, stack);
            gpuProfiler.mark(cmd, 8);
            // DLSS-RR denoise + upscale. The RT pass wrote noisy color (render res) + guides;
            // RR reads them and writes the display-res denoised result straight into rrOutput.
            if (rrPath && RtDlssRr.INSTANCE.ensureFeature(cmd.address(), renderW, renderH, displayW, displayH)) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "DLSS-RR evaluate");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.dlssRr")) {
                    rrDone = RtDlssRr.INSTANCE.evaluate(cmd.address(), output, gDepth, gMotion, gAlbedo,
                            gSpecAlbedo, gNormal, gSpecMotion, rrOutput, renderW, renderH, displayW, displayH,
                            -jitterX, -jitterY, frameViewRotation, frameProjection);
                }
            }

            // When DLSS-RR did not produce the display-res image (disabled or a runtime failure), bring
            // the render-res trace up to display res with a linear blit so the display mapper and
            // downstream debug pass always have a valid display-res scene image.
            if (!rrDone) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "fallback upscale");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.upscale")) {
                    blitUpscale(cmd, stack, output, rrOutput);
                }
            }
            RtBarriers.reconstructToPostCompute(cmd, stack);
            gpuProfiler.mark(cmd, 9);

            // Rain composite and auto-exposure both consume rrOutput independently and overlap before
            // the shared barrier feeding bloom and display mapping.
            RtImage displayScene = rrOutput;
            if (precipitationComposite) {
                try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "rain composite");
                     RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.rain")) {
                    rainPipeline.dispatch(cmd, pushBuf.deviceAddress, dynamicLights.bufferAddress(),
                            terrain.lightBufferAddress(), terrain.lightGridCellBufferAddress(),
                            terrain.lightGridSpanBufferAddress(),
                            terrain.lightLocalAliasBufferAddress(),
                            renderW, renderH, displayW, displayH, 0, (int) frameCounter);
                }
                displayScene = rainPipeline.outputImage();
            }
            gpuProfiler.mark(cmd, 10);

            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "exposure");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.exposure")) {
                exposure.record(ctx, cmd, stack, rrOutput, gDepth, gAlbedo);
                exposure.recordStateReadback(cmd, stack);
            }
            gpuProfiler.mark(cmd, 11);

            boolean deferDisplayForHand = RtUiOverlay.enabled() && debugView == 0;
            if (deferDisplayForHand) {
                pendingDisplayFinalize = true;
                pendingDisplayScene = displayScene;
                pendingDstImage = dstImage;
                pendingDisplayW = displayW;
                pendingDisplayH = displayH;
                pendingDebugView = debugView;
                pendingPushBufAddress = pushBuf.deviceAddress;
                pendingLightBufAddress = terrain.lightBufferAddress();
                pendingLightGridCellAddress = terrain.lightGridCellBufferAddress();
                pendingLightGridSpanAddress = terrain.lightGridSpanBufferAddress();
            } else {
                RtBarriers.computeAndTransferToCompute(cmd, stack);
                gpuProfiler.mark(cmd, 12);
                recordDisplayBloomAndCopy(ctx, cmd, stack, displayScene, dstImage,
                        displayW, displayH, debugView);
            }
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(rt composite) failed");
        }
        encoder.execute(cmd); // deferred into the frame's submission — correct for per-frame work
        // Do not attach a merely reserved token: failed recording may never signal it. Once execute succeeds,
        // every owner in this frame's manifest is protected through the final overlay consumer.
        RtEntities.INSTANCE.markGraphicsUse(frameEntities, graphicsUse);
        exposure.markStateReadbackUse(graphicsUse);
        rtRenderedThisFrame = true;
    }

    private void recordDisplayBloomAndCopy(RtContext ctx, VkCommandBuffer cmd, MemoryStack stack,
                                           RtImage displayScene, long dstImage,
                                           int displayW, int displayH, int debugView) {
        displayPipeline.setImages(displayImage.view, displayScene.view, exposure.image().view,
                hdrDisplayImage.view, sdrToneLut.view(), sdrToneLut.sampler(), hdrToneLut.view(),
                hdrToneLut.sampler(), lookLut.view(), lookLut.sampler(), bloomLevels[0].view,
                bloomPipeline.sampler());
        bloomPipeline.setImages(displayScene.view, exposure.image().view, bloomLevels);

        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "bloom");
             RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.bloom")) {
            RtLookPackage.Bloom bloom = LOOK.bloom();
            bloomPipeline.dispatch(cmd, bloomLevels,
                    bloom.thresholdSceneLinear(), bloom.softKneeFraction(), bloom.radius());
        }
        gpuProfiler.mark(cmd, 13);

        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "map RT to display");
             RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.displayMap")) {
            displayPipeline.dispatch(cmd, displayW, displayH, CausticaConfig.Rt.Hdr.enabled(),
                    sdrToneLut.size, CausticaConfig.Rt.Tonemap.GAMMA.value(), loadedHdrLutNits,
                    true, lookLut.size, LOOK.bloom().strength() / bloomLevels.length);
        }
        hdrWrittenThisFrame = CausticaConfig.Rt.Hdr.enabled();
        gpuProfiler.mark(cmd, 14);

        if (debugView != 0) {
            RtBarriers.computeToCompute(cmd, stack);
            try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "debug present");
                 RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.debugPresent")) {
                debugPresentPipeline.dispatch(cmd, displayW, displayH, debugView,
                        CausticaConfig.Rt.Exposure.CENTER_WEIGHT_SIGMA.value(),
                        CausticaConfig.Rt.Exposure.CENTER_WEIGHT_FLOOR.value());
            }
            hdrWrittenThisFrame = false;
        }
        RtBarriers.computeToTransferRead(cmd, stack);

        try (RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "copy composite to main target");
             RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.copyOutput")) {
            VK10.vkCmdCopyImage(cmd, displayImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    dstImage, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, displayW, displayH));
        }
        RtBarriers.transferToAllDownstream(cmd, stack);
        gpuProfiler.endFrame(cmd);
    }

    /**
     * Write this frame's guide depth into {@code main}'s depth attachment. This runs after the RT
     * composite has been submitted and before vanilla's weather fallback, so the weather pass can
     * depth test against the ray-traced scene instead of an unrelated stale attachment.
     *
     * @return {@code true} when the copy was recorded and submitted
     */
    public boolean copyGuideDepthTo(RenderTarget main) {
        RenderSystem.assertOnRenderThread();
        if (failed || depthCopyPipeline == null || gDepth == null || main == null
                || main.getDepthTexture() == null || main.getDepthTextureView() == null) {
            return false;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return false;
        }
        long destinationImage = vkImage(main.getDepthTexture());
        long destinationView = vkImageView(main.getDepthTextureView());
        if (destinationImage == 0L || destinationView == 0L) {
            return false;
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor)
                RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            depthCopyPipeline.copy(cmd, gDepth, destinationView, main.width, main.height);
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(guide depth copy) failed");
        }
        encoder.execute(cmd);
        return true;
    }

    /**
     * Block-breaking overlay: mirrors vanilla's {@code ClientLevel.destructionProgress()} (populated
     * by network packets, independent of the cancelled {@code LevelRenderer.render()}) into the push's
     * {@code breaking[]} list, so {@code world.rchit} can blend
     * the matching destroy-stage crack texture into a hit terrain block's albedo. Each block's own
     * destroy-stage texture ({@code minecraft:textures/block/destroy_stage_N.png}, resolved via
     * {@link ModelBakery#DESTROY_TYPES}) is a standalone {@code Sampler0} texture, not a block-atlas sprite,
     * so it rides the same bindless entity-texture array as entity textures ({@link RtEntityTextures}).
     */
    private BreakEntry[] breakingEntries(RtTerrain terrain) {
        BreakEntry[] result = new BreakEntry[WorldPushData.BREAKING_CAPACITY];
        int count = 0;
        var level = Minecraft.getInstance().level;
        if (level != null) {
            for (var entry : level.destructionProgress().long2ObjectEntrySet()) {
                if (count >= result.length) {
                    break;
                }
                var progresses = entry.getValue();
                if (progresses == null || progresses.isEmpty()) {
                    continue;
                }
                int stage = Mth.clamp(progresses.last().getProgress(), 0, 9);
                BlockPos pos = BlockPos.of(entry.getLongKey());
                int slot = RtEntityTextures.INSTANCE.slotFor(ModelBakery.DESTROY_TYPES.get(stage));
                result[count++] = new BreakEntry(new Int4(
                        pos.getX() - terrain.blockX,
                        pos.getY() - terrain.blockY,
                        pos.getZ() - terrain.blockZ,
                        slot));
            }
        }
        return count == result.length ? result : java.util.Arrays.copyOf(result, count);
    }

    private record SkyPush(Float4 celestial, Float4 look0, Float4 look1, Float4 look2, Float4 look3,
                           Float4 skyPrev,
                           Float4 sunUv, Float4 moonUv) {}

    /**
     * This frame's sky state: Minecraft's four eased celestial angles, its star brightness, the moon
     * phase, the dimension sky mode, and the look package's sky constants. Nothing else.
     *
     * <p>Every direction, colour, level and atmospheric transmittance is derived in {@code sky.slang}
     * from these values, keeping atmospheric evaluation in one implementation.
     *
     * <p>The angles come from the camera's {@link EnvironmentAttributeProbe} rather than from the tick:
     * in 26.2 they are timeline tracks driven through a cubic-bezier ease, and a datapack can replace the
     * track outright, so the probe is the only source that stays correct for a custom dimension.
     *
     * <p>The sky-view LUT's viewer altitude tracks the camera's real world height above sea level, not
     * the look package's fixed reference altitude: a build-limit mod or a rocket/space mod climbing
     * toward the 100 km shell should see the atmosphere actually thin out. The block-to-km scale is
     * exaggerated 10x (100 blocks = 1 km, not the literal 1000) — vanilla's build range is under half a
     * real km, which would put the whole playable height range within a rounding error of one LUT texel
     * row; at 100:1 the same climb is a few km, enough to see the horizon and zenith actually shift.
     * Clamped to [0, 99] km so an absurd Y (or one beyond the modelled 100 km shell) degrades to the
     * shell edge instead of an LUT sample outside its baked domain. The shader applies its own lower
     * floor — see {@code sky.MIN_VIEWER_ALTITUDE_KM}, which is set by what fp32 can resolve at planet
     * radius, not by anything visual — so zero here is safe and means "at or below sea level".
     */
    private SkyPush skyPush(float animationSeconds) {
        Minecraft mc = Minecraft.getInstance();
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var probe = mc.gameRenderer.mainCamera().attributeProbe();
        int seaLevel = mc.level != null ? mc.level.getSeaLevel() : 0;
        int skyMode = mc.level == null || !CausticaConfig.Rt.Sky.DIMENSION_SKY_ENABLED.value()
                ? SkyEnvironment.EARTH
                : SkyEnvironment.skyMode(mc.level.dimension().identifier().toString());
        float viewerAltitudeKm = Math.clamp((float) ((camY - seaLevel) / 100.0), 0.0f, 99.0f);
        float toRadians = (float) (Math.PI / 180.0);
        float sunAngle = probe.getValue(EnvironmentAttributes.SUN_ANGLE, partial) * toRadians;
        float moonAngle = probe.getValue(EnvironmentAttributes.MOON_ANGLE, partial) * toRadians;
        // Stars use Minecraft's own celestial rotation and brightness (the values vanilla's SkyRenderer
        // uses), so the field wheels about the celestial pole tied to world time and fades in and out at
        // dusk/dawn exactly like vanilla's.
        float starAngle = probe.getValue(EnvironmentAttributes.STAR_ANGLE, partial) * toRadians;
        float starBrightness = probe.getValue(EnvironmentAttributes.STAR_BRIGHTNESS, partial);
        // 0 full, 4 new, then back toward full through waxing phases.
        float moonPhase = probe.getValue(EnvironmentAttributes.MOON_PHASE, partial).index();

        RtLookPackage.Sky sky = LOOK.sky();
        RtLookPackage.Lighting lighting = LOOK.lighting();
        float noonTilt = sky.sunNoonSouthTiltDegrees() * toRadians;
        float sunRadius = Math.min(sky.sunAngularRadiusDegrees() * CausticaConfig.Rt.Sky.SUN_SIZE.value(),
                20.0f) * toRadians;
        // A teleport/time-set/dimension switch changes the angles by much more than one rendered
        // frame. Treating that as ordinary angular motion would feed a full-screen MV to RR and smear
        // the old sky across the new one; zero motion for that frame is the correct fallback.
        boolean historyUsable = skyAngleHistoryValid
                && Math.abs(wrappedAngleDelta(sunAngle, previousSunAngle)) <= SKY_ANGLE_JUMP_RAD
                && Math.abs(wrappedAngleDelta(moonAngle, previousMoonAngle)) <= SKY_ANGLE_JUMP_RAD
                && Math.abs(wrappedAngleDelta(starAngle, previousStarAngle)) <= SKY_ANGLE_JUMP_RAD
                && Math.abs(noonTilt - previousNoonTilt) <= SKY_TILT_JUMP_RAD;
        float previousSun = historyUsable ? previousSunAngle : sunAngle;
        float previousMoon = historyUsable ? previousMoonAngle : moonAngle;
        float previousStar = historyUsable ? previousStarAngle : starAngle;
        boolean animationHistoryUsable = weatherAnimationHistoryValid
                && animationSeconds >= previousWeatherAnimation
                && animationSeconds - previousWeatherAnimation <= 0.5f;
        float previousAnimation = animationHistoryUsable
                ? previousWeatherAnimation : animationSeconds;
        pendingSunAngle = sunAngle;
        pendingMoonAngle = moonAngle;
        pendingStarAngle = starAngle;
        pendingNoonTilt = noonTilt;
        pendingWeatherAnimation = animationSeconds;
        SkyPush result = new SkyPush(
                new Float4(sunAngle, moonAngle, starAngle, starBrightness),
                new Float4(lighting.sunIlluminanceLux(), lighting.moonIlluminanceLux(),
                        lighting.nightAirglowLuminanceCdM2(), lighting.starLuminanceCdM2()),
                new Float4(noonTilt,
                        sunRadius,
                        sky.moonAngularRadiusDegrees() * toRadians,
                        lighting.moonPhaseFixedFraction()),
                new Float4((float) skyMode,
                        (float) CausticaConfig.Rt.Weather.PRECIPITATION_QUALITY.value(),
                        viewerAltitudeKm, moonPhase),
                new Float4(sky.groundAlbedo(), sky.horizonSoftenDegrees() * toRadians,
                        CausticaConfig.Rt.Sky.SUN_QUALITY.value(),
                        CausticaConfig.Rt.Sky.SUN_CORONA.value()),
                new Float4(previousSun, previousMoon, previousStar, previousAnimation),
                new Float4(0f, 0f, 1f, 1f),
                new Float4(0f, 0f, 1f, 1f));
        return result;
    }

    private void commitSkyAngleHistory() {
        previousSunAngle = pendingSunAngle;
        previousMoonAngle = pendingMoonAngle;
        previousStarAngle = pendingStarAngle;
        previousNoonTilt = pendingNoonTilt;
        previousWeatherAnimation = pendingWeatherAnimation;
        skyAngleHistoryValid = true;
        weatherAnimationHistoryValid = true;
    }

    private static float wrappedAngleDelta(float current, float previous) {
        float delta = current - previous;
        float turn = (float) (Math.PI * 2.0);
        return delta - (float) Math.rint(delta / turn) * turn;
    }

    private static Float4 linearAcesCgFromSrgb(double r, double g, double b, float w) {
        return linearAcesCgFromBt709(
                srgbToLinear(r), srgbToLinear(g), srgbToLinear(b), w);
    }

    /** OCIO cg-config-v4.0.0 ACES 2.0: Linear Rec.709 (sRGB)/D65 to ACEScg/AP1/D60. */
    private static Float4 linearAcesCgFromBt709(double r, double g, double b, float w) {
        return new Float4(
                (float) (0.61309743 * r + 0.33952314 * g + 0.04737945 * b),
                (float) (0.07019372 * r + 0.91635388 * g + 0.01345240 * b),
                (float) (0.02061559 * r + 0.10956977 * g + 0.86981463 * b),
                w);
    }

    private static double srgbToLinear(double value) {
        return value <= 0.04045 ? value / 12.92
                : Math.pow((value + 0.055) / 1.055, 2.4);
    }

    public void destroy() {
        // Drain any in-flight asynchronous pipeline compilation before tearing down Vulkan device objects.
        worldPipelineGeneration++;
        CompletableFuture<AsyncPipelineBundle> pending = worldPipelineFuture;
        worldPipelineFuture = null;
        compilingWorldPipeline = false;
        if (pending != null) {
            try {
                AsyncPipelineBundle stale = pending.get(120, TimeUnit.SECONDS);
                if (stale != null) {
                    stale.destroyAll();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException e) {
                CausticaMod.LOGGER.warn("Timed out or failed while draining async RT pipeline compiler", e);
            }
        }
        if (pipelineCompilerExecutor != null) {
            pipelineCompilerExecutor.shutdownNow();
            pipelineCompilerExecutor = null;
        }
        // Teardown runs after the device is idle (CLIENT_STOPPING waits), so the TLAS ring's slots are no
        // longer in flight and can be freed immediately.
        tlasRing.destroy();
        gpuProfiler.destroy(RtContext.currentOrNull());
        RtDlssRr.INSTANCE.destroy();
        RtDlssFg.INSTANCE.destroy();
        if (displayImage != null) {
            displayImage.destroy();
            displayImage = null;
        }
        if (hdrDisplayImage != null) {
            hdrDisplayImage.destroy();
            hdrDisplayImage = null;
        }
        destroyBloomLevels();
        if (fgHudlessImage != null) {
            fgHudlessImage.destroy();
            fgHudlessImage = null;
        }
        if (fgHdrHudlessImage != null) {
            fgHdrHudlessImage.destroy();
            fgHdrHudlessImage = null;
        }
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[0];
        fgInterpW = -1;
        fgInterpH = -1;
        fgInterpFormat = Integer.MIN_VALUE;
        fgReset = true;
        fgWasEnabled = false;
        fgUiPopulatedThisFrame = false;
        fgBackbufferFrameId = 0L;
        fgCamDeltaX = 0f;
        fgCamDeltaY = 0f;
        fgCamDeltaZ = 0f;
        fgCameraNear = 0.05f;
        fgCameraFar = 1000.0f;
        fgCameraFovRadians = 0f;
        fgCameraAspect = 1.0f;
        fgCurProjView.identity();
        fgPrevProjView.identity();
        fgViewToClip.identity();
        fgClipToCameraView.identity();
        fgClipToPrevClip.identity();
        fgPrevClipToClip.identity();
        frameCaptured = false;
        RtWorldOverlay.INSTANCE.destroy(); // overlay features/pipelines/scratch live on the same device lifetime
        if (output != null) {
            output.destroy();
            output = null;
        }
        if (continuationQueue != null) {
            continuationQueue.destroy();
            continuationQueue = null;
        }
        destroyGuideImages();
        dynamicLights.destroy();
        ambientEffects.destroy();
        AmbientParticleSystem.INSTANCE.reset();
        reservoirs.destroy();
        giReservoirs.destroy();
        risPool.destroy();
        rainHeightmap.destroy();
        exposure.destroy();
        if (displayPipeline != null) {
            displayPipeline.destroy();
            displayPipeline = null;
        }
        if (bloomPipeline != null) {
            bloomPipeline.destroy();
            bloomPipeline = null;
        }
        if (rainPipeline != null) {
            rainPipeline.destroy();
            rainPipeline = null;
        }
        if (risPoolPipeline != null) {
            risPoolPipeline.destroy();
            risPoolPipeline = null;
        }
        if (fogHalfResPipeline != null) {
            fogHalfResPipeline.destroy();
            fogHalfResPipeline = null;
        }
        resetFogHalfResHistory();
        if (cameraMediaPipeline != null) {
            cameraMediaPipeline.destroy();
            cameraMediaPipeline = null;
        }
        boundCameraMediaView = 0L;
        if (cloudMapPipeline != null) {
            cloudMapPipeline.destroy();
            cloudMapPipeline = null;
        }
        boundCloudMapView = 0L;
        boundCloudMapSampler = 0L;
        if (depthCopyPipeline != null) {
            depthCopyPipeline.destroy();
            depthCopyPipeline = null;
        }
        if (skyLut != null) {
            skyLut.destroy();
            skyLut = null;
        }
        if (debugPresentPipeline != null) {
            debugPresentPipeline.destroy();
            debugPresentPipeline = null;
        }
        if (sdrToneLut != null) {
            sdrToneLut.destroy();
            sdrToneLut = null;
        }
        if (hdrToneLut != null) {
            hdrToneLut.destroy();
            hdrToneLut = null;
        }
        if (lookLut != null) {
            lookLut.destroy();
            lookLut = null;
        }
        loadedHdrLutNits = -1;
        if (hdrCompositePipeline != null) {
            hdrCompositePipeline.destroy();
            hdrCompositePipeline = null;
        }
        if (handCompositePipeline != null) {
            handCompositePipeline.destroy();
            handCompositePipeline = null;
        }
        if (handFgGuidePipeline != null) {
            handFgGuidePipeline.destroy();
            handFgGuidePipeline = null;
        }
        pendingDisplayFinalize = false;
        pendingDisplayScene = null;
        pendingDstImage = 0L;
        handLightHistoryValid = false;
        if (hdrUiSampler != 0L) {
            RtContext hdrCtx = RtContext.currentOrNull();
            if (hdrCtx != null) {
                VK10.vkDestroySampler(hdrCtx.vk(), hdrUiSampler, null);
            }
            hdrUiSampler = 0L;
        }
        if (sdrPresentPipeline != null) {
            sdrPresentPipeline.destroy();
            sdrPresentPipeline = null;
        }
        if (sdrPresentImage != null) {
            sdrPresentImage.destroy();
            sdrPresentImage = null;
        }
        if (worldPipeline != null) {
            worldPipeline.destroy();
            worldPipeline = null;
        }
        bindlessTextureCapacity = 0;
        materialBindingsReady = false;
        materialEpochTraceGate = false;
        RtMaterialRegistry.INSTANCE.destroy();
        if (pushRing != null) {
            for (PushSlot slot : pushRing) {
                if (slot != null) {
                    slot.buffer.destroy();
                }
            }
            pushRing = null;
        }
        if (atlasSampler != 0L) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null) {
                VK10.vkDestroySampler(ctx.vk(), atlasSampler, null);
            }
            atlasSampler = 0L;
        }
        if (materialPageSampler != 0L) {
            RtContext ctx = RtContext.currentOrNull();
            if (ctx != null) {
                VK10.vkDestroySampler(ctx.vk(), materialPageSampler, null);
            }
            materialPageSampler = 0L;
        }
    }

    private long materialPageSampler(RtContext ctx) {
        if (materialPageSampler == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkPhysicalDeviceProperties properties = VkPhysicalDeviceProperties.calloc(stack);
                VK10.vkGetPhysicalDeviceProperties(ctx.vk().getPhysicalDevice(), properties);
                float anisotropy = Math.min(16.0f, properties.limits().maxSamplerAnisotropy());
                if (!Float.isFinite(anisotropy) || anisotropy < 1.0f) anisotropy = 1.0f;
                VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .anisotropyEnable(anisotropy > 1.0f)
                        .maxAnisotropy(anisotropy)
                        .minLod(0f).maxLod(16f);
                LongBuffer p = stack.mallocLong(1);
                if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSampler(material page) failed");
                }
                materialPageSampler = p.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, materialPageSampler,
                        "material page sampler");
            }
        }
        return materialPageSampler;
    }

    private long atlasSampler(RtContext ctx) {
        if (atlasSampler == 0L) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                        .magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR)
                        .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR)
                        .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                        .minLod(0f).maxLod(16f);
                LongBuffer p = stack.mallocLong(1);
                if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                    throw new IllegalStateException("vkCreateSampler(block atlas) failed");
                }
                atlasSampler = p.get(0);
                RtDebugLabels.name(ctx, VK10.VK_OBJECT_TYPE_SAMPLER, atlasSampler, "block atlas sampler");
            }
        }
        return atlasSampler;
    }

    private static long blockAlbedoAtlasView() {
        GpuTextureView view = Minecraft.getInstance().getTextureManager()
                .getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
        return vkImageView(view);
    }

    private static long vkImageView(GpuTextureView view) {
        if (view instanceof VulkanGpuTextureView vulkanView) {
            return vulkanView.vkImageView();
        }
        throw new IllegalStateException("cannot resolve VkImageView for " + view);
    }

    private static long vkImage(GpuTexture texture) {
        if (texture instanceof VulkanGpuTexture vulkanTexture) {
            return vulkanTexture.vkImage();
        }
        throw new IllegalStateException("cannot resolve VkImage for " + texture);
    }

    private static VkImageCopy.Buffer copyRegion(MemoryStack stack, int width, int height) {
        VkImageCopy.Buffer region = VkImageCopy.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).extent().set(width, height, 1);
        return region;
    }

    /** Whether the RT path rendered the world on the current frame. */
    public boolean isRtRenderedThisFrame() {
        return rtRenderedThisFrame && !failed;
    }

    /** Whether bloom, display mapping, and copy-to-main are deferred pending first-person hand rendering. */
    public boolean isPendingDisplayFinalize() {
        return pendingDisplayFinalize && !failed;
    }

    /** Completes deferred display mapping without a hand layer (e.g. third-person, spectator, F1). */
    public void finalizeDisplayIfPending(RenderTarget main) {
        if (pendingDisplayFinalize) {
            finalizeDisplay(main, null);
        }
    }

    private record HandEmissiveSpec(float intensityCd, float r, float g, float b, float threshold) {
        static final HandEmissiveSpec NONE = new HandEmissiveSpec(0.0f, 1.0f, 1.0f, 1.0f, 1.0f);
    }

    private static HandEmissiveSpec heldEmissiveSpec(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return HandEmissiveSpec.NONE;
        }
        DynamicLightProfile profile = DynamicLightCollector.heldItemLightProfile(stack);
        if (profile == null || profile.intensityCd() <= 0.0f) {
            return HandEmissiveSpec.NONE;
        }
        String id = String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()));
        boolean partialEmitter = profile.waterSensitive()
                || id.contains("torch")
                || (id.contains("lantern") && !id.contains("sea_lantern") && !id.contains("jack_o_lantern"))
                || id.contains("candle")
                || id.contains("campfire")
                || id.contains("rod")
                || id.contains("powder")
                || id.contains("arrow")
                || id.contains("rocket")
                || id.contains("berries")
                || id.contains("cluster")
                || id.contains("eye")
                || id.contains("charge");
        float threshold = partialEmitter ? 0.34f : 0.14f;
        return new HandEmissiveSpec(profile.intensityCd(), profile.r(), profile.g(), profile.b(), threshold);
    }

    private void updateSmoothedHandEnvironmentLight(Minecraft mc) {
        float targetSky = 1.0f;
        float targetBlock = 0.0f;
        if (mc != null && mc.level != null && mc.player != null) {
            BlockPos eyePos = BlockPos.containing(mc.player.getEyePosition());
            int sky = mc.level.getBrightness(LightLayer.SKY, eyePos);
            int block = mc.level.getBrightness(LightLayer.BLOCK, eyePos);
            targetSky = (float) Math.pow(Math.clamp(sky / 15.0f, 0.0f, 1.0f), 1.8);
            targetBlock = (float) Math.pow(Math.clamp(block / 15.0f, 0.0f, 1.0f), 2.0);
        }
        long now = System.nanoTime();
        if (!handLightHistoryValid) {
            smoothedHandSkyOpen = targetSky;
            smoothedHandBlockFloor = targetBlock;
            handLightHistoryValid = true;
        } else {
            float dt = Math.clamp((now - lastHandLightNanos) * 1.0e-9f, 0.0f, 0.25f);
            float blend = 1.0f - (float) Math.exp(-dt / 0.08f);
            smoothedHandSkyOpen += (targetSky - smoothedHandSkyOpen) * blend;
            smoothedHandBlockFloor += (targetBlock - smoothedHandBlockFloor) * blend;
        }
        lastHandLightNanos = now;
    }

    /**
     * Lights and composites the optional first-person hand target into the pre-exposed linear HDR
     * scene image, updates DLSS-FG hand guides when FG is active, and runs the single shared Bloom,
     * ACES display mapping, copy-to-main, vanilla-rain fallback, and graphics-use completion.
     */
    public void finalizeDisplay(RenderTarget main, TextureTarget hand) {
        RenderSystem.assertOnRenderThread();
        if (!pendingDisplayFinalize) {
            return;
        }
        RtImage displayScene = pendingDisplayScene;
        long dstImage = pendingDstImage;
        int displayW = pendingDisplayW;
        int displayH = pendingDisplayH;
        int debugView = pendingDebugView;
        long pushAddr = pendingPushBufAddress;
        long lightBufAddr = pendingLightBufAddress;
        long lightGridCellAddr = pendingLightGridCellAddress;
        long lightGridSpanAddr = pendingLightGridSpanAddress;
        pendingDisplayFinalize = false;
        pendingDisplayScene = null;
        pendingDstImage = 0L;

        try {
            if (failed || displayScene == null || dstImage == 0L) {
                return;
            }
            RtContext ctx = RtContext.currentOrNull();
            if (ctx == null) {
                return;
            }
            long handColorView = 0L;
            long handDepthView = 0L;
            if (hand != null && debugView == 0
                    && hand.getColorTextureView() != null && hand.getDepthTextureView() != null) {
                try {
                    handColorView = vkImageView(hand.getColorTextureView());
                    handDepthView = vkImageView(hand.getDepthTextureView());
                } catch (IllegalStateException ignored) {
                    handColorView = 0L;
                    handDepthView = 0L;
                }
            }
            boolean compositeHand = handColorView != 0L && handDepthView != 0L
                    && skyLut != null && exposure.image() != null;
            if (compositeHand) {
                if (handCompositePipeline == null) {
                    handCompositePipeline = RtHandCompositePipeline.create(ctx);
                }
                if (RtDlssFg.enabled() && handFgGuidePipeline == null) {
                    handFgGuidePipeline = RtHandFgGuidePipeline.create(ctx);
                }
            }

            Minecraft mc = Minecraft.getInstance();
            HandEmissiveSpec rightSpec = HandEmissiveSpec.NONE;
            HandEmissiveSpec leftSpec = HandEmissiveSpec.NONE;
            if (compositeHand) {
                updateSmoothedHandEnvironmentLight(mc);
                if (mc != null && mc.player != null) {
                    boolean mainRight = mc.options.mainHand().get() == HumanoidArm.RIGHT;
                    HandEmissiveSpec mainSpec = heldEmissiveSpec(mc.player.getMainHandItem());
                    HandEmissiveSpec offSpec = heldEmissiveSpec(mc.player.getOffhandItem());
                    rightSpec = mainRight ? mainSpec : offSpec;
                    leftSpec = mainRight ? offSpec : mainSpec;
                }
            }

            var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice()
                    .createCommandEncoder()).caustica$getBackend();
            VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
            try (MemoryStack stack = MemoryStack.stackPush();
                 RtDebugLabels.Scope ignored = RtDebugLabels.scope(ctx, cmd, "hand HDR + bloom + display")) {
                RtBarriers.handRasterAndGuidesToCompute(cmd, stack);
                if (compositeHand) {
                    int handFlags = RtHandCompositePipeline.FLAG_SKY_LUT
                            | RtHandCompositePipeline.FLAG_TRANSMITTANCE_LUT;
                    try (RtFrameStats.Scope ignoredStats = RtFrameStats.FRAME.stage("frame.hand")) {
                        handCompositePipeline.dispatch(cmd, displayScene,
                                handColorView, handDepthView,
                                skyLut.skyViewView(), skyLut.transmittanceView(), skyLut.sampler(),
                                exposure.image().view,
                                pushAddr, dynamicLights.bufferAddress(),
                                lightBufAddr, lightGridCellAddr, lightGridSpanAddr,
                                smoothedHandSkyOpen, smoothedHandBlockFloor,
                                rightSpec.intensityCd(), rightSpec.r(), rightSpec.g(), rightSpec.b(),
                                rightSpec.threshold(),
                                leftSpec.intensityCd(), leftSpec.r(), leftSpec.g(), leftSpec.b(),
                                leftSpec.threshold(),
                                handFlags, hand.width, hand.height);
                    }
                    if (RtDlssFg.enabled() && handFgGuidePipeline != null && gDepth != null && gMotion != null) {
                        handFgGuidePipeline.dispatch(cmd, gDepth, gMotion, handColorView, handDepthView,
                                hand.width, hand.height, 0.0f, 0.0f);
                    }
                    RtBarriers.computeToCompute(cmd, stack);
                }
                gpuProfiler.mark(cmd, 12);
                recordDisplayBloomAndCopy(ctx, cmd, stack, displayScene, dstImage,
                        displayW, displayH, debugView);
            }
            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(display finalize) failed");
            }
            encoder.execute(cmd);
            if (main != null) {
                VanillaRainFallback.renderAfterComposite(main);
            }
        } finally {
            finishGraphicsUse();
        }
    }

    /**
     * Whether the HDR present path (HDR image + combined UI -> PQ swapchain) should replace the vanilla
     * SDR blit. False on frames where vanilla rain was drawn into the SDR target and must be presented.
     */
    public boolean isHdrPresentActive() {
        return CausticaConfig.Rt.Hdr.enabled()
                && hdrWrittenThisFrame
                && !hdrPresentSuppressedThisFrame
                && hdrDisplayImage != null;
    }

    /**
     * Suppress HDR presentation for the current frame after vanilla weather has been rendered into the
     * SDR main target. The UI overlay then composites into that same target and the existing SDR->PQ
     * present path carries both the UI and the vanilla rain to the PQ swapchain.
     */
    public void suppressHdrPresentForVanillaRain() {
        hdrPresentSuppressedThisFrame = true;
    }

    /**
     * DLSS-FG: the PQ-encoded HDR backbuffer (view/image), valid only right after {@link #presentHdr} has run
     * this frame (it's the same image {@code presentHdr} just composited UI into and blitted to the
     * swapchain) — used as the interpolation source for HDR frame generation instead of the SDR main target.
     * Already display-ready PQ, so it's fed to DLSSG directly with no extra encode step. 0 if HDR isn't
     * active this frame.
     */
    public long hdrBackbufferView() {
        return hdrDisplayImage != null ? hdrDisplayImage.view : 0L;
    }

    public long hdrBackbufferImage() {
        return hdrDisplayImage != null ? hdrDisplayImage.image : 0L;
    }

    /**
     * Blit this frame's PQ-encoded HDR image straight into the swapchain image, replacing Minecraft's SDR
     * blit. Replicates {@code VulkanGpuSurface.blitFromTexture}'s barrier + acquire-wait/present-signal
     * sequence with the HDR {@link RtImage} as the (GENERAL-layout) source; an added memory barrier makes the
     * display-compute writes visible to the blit read. The SDR main target is bypassed; the combined UI image
     * is blended over the HDR image here at paper white before the swapchain blit. The magic stage/access
     * values mirror vanilla {@code blitFromTexture} exactly. Y is flipped to match the vanilla swapchain blit.
     */
    public void presentHdr(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH, long acquireSem, long presentSem) {
        RtImage src = hdrDisplayImage;
        int copyW = Math.min(swapW, src.width);
        int copyH = Math.min(swapH, src.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            // DLSS-FG "hudless" capture: hdrDisplayImage right now holds the RT world before the combined
            // UI overlay is blended in. Snapshot it before that composite overwrites it in place, mirroring
            // captureFgHudless's SDR pattern (pre-UI copy) but reusing this frame's already-open command
            // buffer.
            if (RtDlssFg.enabled()) {
                fgUiPopulatedThisFrame = RtUiOverlay.populatedThisFrame();
                captureFgHdrHudless(cmd, stack, src);
            }

            // Step C.2: composite the combined UI overlay over the HDR world image (in place) at paper white,
            // before the swapchain blit. The overlay is an MC render target kept in GENERAL layout, sampled by
            // the compute pass. A memory barrier first makes the overlay writes + the world HDR writes visible
            // to the compute; the dep1 barrier below (ALL writes -> transfer read) then covers the compute's
            // HDR write for the blit.
            long overlayView = RtUiOverlay.populatedThisFrame() ? RtUiOverlay.overlayColorView() : 0L;
            if (overlayView != 0L) {
                ensureHdrUiResources();
                if (hdrCompositePipeline != null) {
                    VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default();
                    pre.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
                    VkDependencyInfo preDep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre);
                    KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, preDep);
                    hdrCompositePipeline.setImages(hdrDisplayImage.view, overlayView, hdrUiSampler);
                    hdrCompositePipeline.dispatch(cmd, src.width, src.height, CausticaConfig.Rt.Hdr.uiNits());
                }
                RtUiOverlay.markConsumed();
            }
            // Swapchain UNDEFINED -> TRANSFER_DST, plus make the HDR compute writes visible to the blit read.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(0L).srcAccessMask(0L).dstStageMask(4096L).dstAccessMask(4096L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit HDR (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(hdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
    }

    /** Lazily create the HDR UI-composite compute pipeline + its nearest/clamp sampler (first HDR present). */
    private void ensureHdrUiResources() {
        if (hdrCompositePipeline != null) {
            return;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return;
        }
        hdrCompositePipeline = RtHdrCompositePipeline.create(ctx);
    }

    /** Ensure the shared nearest/clamp sampler used to sample SDR/overlay targets in the present compute. */
    private boolean ensureUiSampler(RtContext ctx) {
        if (hdrUiSampler != 0L) {
            return true;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkSamplerCreateInfo sci = VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                    .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE);
            var p = stack.mallocLong(1);
            if (VK10.vkCreateSampler(ctx.vk(), sci, null, p) != VK10.VK_SUCCESS) {
                return false;
            }
            hdrUiSampler = p.get(0);
        }
        return true;
    }

    /**
     * Whether this frame should be SDR-&gt;PQ converted for present instead of using the HDR image.
     * True for a non-RT frame (menu, title panorama, loading screen) or an RT frame whose vanilla-rain
     * fallback has suppressed HDR presentation, whenever the PQ swapchain is active.
     */
    public boolean isPqSdrPresentActive() {
        // The conversion is needed only while the CURRENT swapchain is PQ and this frame has no HDR
        // image (menus/loading, or the short interval after the toggle changed but before configure()).
        // Once configure recreates a native-SDR swapchain, vanilla's ordinary blit is correct.
        return CausticaConfig.Rt.Hdr.swapchainPqActive()
                && !isHdrPresentActive();
    }

    /**
     * Present an SDR-authored frame to the PQ swapchain: convert the SDR main target (sRGB-encoded
     * rgba8, GENERAL layout, already holding the composited world + UI and, when applicable, vanilla
     * weather) to PQ-encoded at paper white via a compute pass into {@link #sdrPresentImage}, then blit
     * that into the swapchain. Mirrors {@link #presentHdr} barrier-for-barrier; returns false (keep
     * vanilla SDR blit) if resources are unavailable.
     */
    public boolean presentSdrToPq(VulkanCommandEncoder enc, long swapchainImage, int swapW, int swapH,
            long sdrMainView, long acquireSem, long presentSem) {
        if (sdrMainView == 0L || failed) {
            return false;
        }
        RtContext ctx = RtContext.get();
        if (ctx == null || !ensureUiSampler(ctx)) {
            return false;
        }
        if (sdrPresentPipeline == null) {
            sdrPresentPipeline = RtSdrPresentPipeline.create(ctx);
        }
        if (sdrPresentImage == null || sdrPresentImage.width != swapW || sdrPresentImage.height != swapH) {
            if (sdrPresentImage != null) {
                sdrPresentImage.destroy();
            }
            sdrPresentImage = ctx.createStorageImage(swapW, swapH, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "RT SDR->PQ present image " + swapW + "x" + swapH);
        }
        RtImage dst = sdrPresentImage;
        int copyW = Math.min(swapW, dst.width);
        int copyH = Math.min(swapH, dst.height);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();

            // Make the prior GUI/overlay writes to the SDR main target visible to the compute sample.
            VkMemoryBarrier2.Buffer pre = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            pre.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
            VkDependencyInfo preDep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(pre);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, preDep);

            sdrPresentPipeline.setImages(dst.view, sdrMainView, hdrUiSampler);
            sdrPresentPipeline.dispatch(cmd, dst.width, dst.height, CausticaConfig.Rt.Hdr.uiNits());

            // Swapchain UNDEFINED -> TRANSFER_DST, plus make the compute write visible to the blit read.
            VkImageMemoryBarrier2.Buffer toDst = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toDst.get(0).srcStageMask(0L).srcAccessMask(0L).dstStageMask(4096L).dstAccessMask(4096L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toDst.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer srcVis = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            srcVis.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(4096L).dstAccessMask(2048L);
            VkDependencyInfo dep1 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toDst).pMemoryBarriers(srcVis);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep1);

            // Blit converted PQ image (GENERAL) -> swapchain (TRANSFER_DST), Y-flipped like vanilla.
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            region.get(0).srcOffsets(1).set(copyW, copyH, 1); // srcOffsets[0] = (0,0,0) from calloc
            region.get(0).dstOffsets(0).set(0, copyH, 0);
            region.get(0).dstOffsets(1).set(copyW, 0, 1);
            VK10.vkCmdBlitImage(cmd, dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, swapchainImage,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            // Swapchain TRANSFER_DST -> PRESENT_SRC_KHR (1000001002).
            VkImageMemoryBarrier2.Buffer toPresent = VkImageMemoryBarrier2.calloc(1, stack).sType$Default();
            toPresent.get(0).srcStageMask(4096L).srcAccessMask(4096L).dstStageMask(65536L).dstAccessMask(0L)
                    .oldLayout(VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(1000001002)
                    .srcQueueFamilyIndex(-1).dstQueueFamilyIndex(-1).image(swapchainImage);
            toPresent.get(0).subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            VkMemoryBarrier2.Buffer mem2 = VkMemoryBarrier2.calloc(1, stack).sType$Default();
            mem2.get(0).srcStageMask(4096L).srcAccessMask(2048L).dstStageMask(65536L).dstAccessMask(98304L);
            VkDependencyInfo dep2 = VkDependencyInfo.calloc(stack).sType$Default().pImageMemoryBarriers(toPresent).pMemoryBarriers(mem2);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep2);

            if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEndCommandBuffer(sdr present) failed");
            }
            enc.waitSemaphore(acquireSem, 0L, 65536L);
            enc.execute(cmd);
            enc.signalSemaphore(presentSem, 0L, 4096L);
        }
        return true;
    }

    /**
     * Linear-filtered blit of the full render-res image into the full display-res image. Used as the
     * non-RR / fallback upscale so display mapping always sees a display-res RT image; a no-op stretch when
     * the two are the same size (RR disabled -> render == display).
     */
    private static void blitUpscale(VkCommandBuffer cmd, MemoryStack stack, RtImage src, RtImage dst) {
        VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
        region.get(0).srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).srcOffsets(1).set(src.width, src.height, 1); // srcOffsets[0] zeroed by calloc
        region.get(0).dstOffsets(1).set(dst.width, dst.height, 1);
        VK10.vkCmdBlitImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                dst.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region, VK10.VK_FILTER_LINEAR);
    }

    /**
     * DLSS Frame Generation quality: capture a copy of {@code main} (the main render target) into
     * {@link #fgHudlessImage} for {@link #fgInterpolate} to feed DLSSG as the "hudless" resource. Call from
     * {@code GameRendererMixin} right after {@code GuiRenderer.render()} but BEFORE
     * {@link RtUiOverlay#compositeIfUsed()} — at that point, when the UI overlay redirect is active, {@code
     * main} still has no combined UI baked in (world overlays, hand/screen effects and GUI went to the
     * overlay target instead). No-op (and {@link #fgInterpolate} passes 0/0/0 for hudless, same as always)
     * unless both FG and the UI overlay redirect are active — capturing this without the redirect would just
     * copy the ALREADY-composited backbuffer, which is useless as a distinct hudless input.
     */
    public void captureFgHudless(RenderTarget main) {
        fgUiPopulatedThisFrame = false;
        if (!RtDlssFg.enabled() || !RtUiOverlay.enabled() || isHdrPresentActive()
                || main == null || main.getColorTexture() == null) {
            return;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        long srcImage;
        try {
            srcImage = vkImage(main.getColorTexture());
        } catch (IllegalStateException e) {
            return; // not a Vulkan-backed texture (shouldn't happen on this backend)
        }
        // Snapshot the overlay's populated state before compositeIfUsed() consumes it later this frame.
        fgUiPopulatedThisFrame = RtUiOverlay.populatedThisFrame();
        if (fgHudlessImage == null || fgHudlessImage.width != main.width || fgHudlessImage.height != main.height) {
            if (fgHudlessImage != null) {
                ctx.waitIdle();
                fgHudlessImage.destroy();
            }
            fgHudlessImage = ctx.createStorageImage(main.width, main.height, VK10.VK_FORMAT_R8G8B8A8_UNORM,
                    "FG hudless capture " + main.width + "x" + main.height);
        }
        var encoder = (VulkanCommandEncoder) ((CommandEncoderAccessor) RenderSystem.getDevice().createCommandEncoder()).caustica$getBackend();
        VkCommandBuffer cmd = encoder.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Make writes into `main` visible to the copy (the combined UI has not touched `main` yet this
            // frame — it went to the UI overlay target instead).
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
            VK10.vkCmdCopyImage(cmd, srcImage, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    fgHudlessImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, main.width, main.height));
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg hudless capture) failed");
        }
        encoder.execute(cmd);
    }

    /**
     * HDR counterpart of {@link #captureFgHudless} — copies {@code src} (this frame's {@code hdrDisplayImage},
     * before the combined UI overlay is blended in) into {@link #fgHdrHudlessImage} for {@link
     * #fgInterpolate}'s HDR path to feed DLSSG as the "hudless" resource. A plain copy, not a format
     * conversion: both images are
     * already PQ-encoded (the display-ready EOTF-encoded [0,1] signal DLSS-FG's programming guide requires),
     * so no encode step is needed. Called from {@link #presentHdr} using its already-open {@code cmd}/
     * {@code stack}, right before that method's own combined-UI composite dispatch overwrites
     * {@code hdrDisplayImage} in place — same "capture before the UI gets baked back in" timing as the SDR
     * version, just within a single method instead of split across a mixin hook.
     */
    private void captureFgHdrHudless(VkCommandBuffer cmd, MemoryStack stack, RtImage src) {
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return;
        }
        if (fgHdrHudlessImage == null || fgHdrHudlessImage.width != src.width || fgHdrHudlessImage.height != src.height) {
            if (fgHdrHudlessImage != null) {
                ctx.waitIdle();
                fgHdrHudlessImage.destroy();
            }
            fgHdrHudlessImage = ctx.createStorageImage(src.width, src.height, VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                    "FG HDR hudless capture (PQ) " + src.width + "x" + src.height);
        }
        // Make composite()'s writes to hdrDisplayImage (an earlier submit this frame) visible to this copy;
        // the copy's write is then made visible to the UI-composite dispatch that follows (and to DLSSG's
        // read, in a later command buffer) by the same idiom.
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
        VK10.vkCmdCopyImage(cmd, src.image, VK10.VK_IMAGE_LAYOUT_GENERAL,
                fgHdrHudlessImage.image, VK10.VK_IMAGE_LAYOUT_GENERAL, copyRegion(stack, src.width, src.height));
        VulkanCommandEncoder.memoryBarrier(cmd, stack);
    }

    /**
     * DLSS Frame Generation: record the DLSSG evaluate for generated frame {@code index} of {@code count}
     * (backbuffer = the final frame; HW depth = {@code gDepth}; motion = {@code gMotion}) into Minecraft's
     * command encoder, returning the interpolated output image (backbuffer size) for {@link RtFramePresenter}
     * to blit into a generated swapchain image. On {@code index == 1} it ensures the feature (created in its
     * own synchronous submit), the per-index output images, and the jitter-free reprojection matrices.
     * Returns {@code null} (caller falls back to duplicating the real frame for this one frame, no session
     * impact) when there's simply no captured RT frame to interpolate from right now — routine and expected
     * on menu/loading/transition frames, since {@link RtFramePresenter#isActive} only gates on being in a
     * world, not on RT having actually produced a frame this tick. Throws instead for failures that should
     * never happen once RT is actively producing frames (DLSSG feature creation failing, an out-of-range
     * index, the evaluate itself failing) — the caller treats those as fatal and disables FG for the
     * session, same as any other FG present-record failure, rather than silently degrading to duplicated
     * (non-interpolated) frames forever with no visible sign anything is wrong. Matrices and camera pose
     * are jitter-free; clipToPrevClip/prevClipToClip include the per-frame camera translation via
     * T(camDelta) in camera-relative world space.
     *
     * <p>{@code hdrBackbuffer} selects the HDR path. Per the DLSS-FG programming guide's HDR section, scRGB is
     * explicitly unsupported as a DLSS-FG input ("not suitable as inputs to DLSS-FG" — it wants a
     * display-ready, EOTF-encoded [0,1] signal, recommending HDR10/ST.2084) — since the renderer's whole HDR
     * pipeline is natively PQ-encoded, every image fed to {@code RtDlssFg.evaluate} in HDR mode is already in
     * that format with no extra conversion needed: the backbuffer is the raw {@code backbufferView}/
     * {@code backbufferImage} the caller passed in ({@link #hdrBackbufferView()}, already PQ + UI-composited
     * by {@link #presentHdr}); the hudless resource is {@link #fgHdrHudlessImage} (copied by {@link
     * #presentHdr} <em>before</em> its own UI composite ran, mirroring {@link #captureFgHudless}'s pre-UI
     * timing); and DLSSG's own (also PQ-encoded) output is returned as-is, since the swapchain itself is
     * PQ-native and can blit it directly. The UI resource itself needs no HDR-specific handling — it's the
     * same combined {@link RtUiOverlay} texture used by both present paths (only the *compositing* math that
     * consumes it differs, done separately by {@code presentHdr}/{@code RtUiOverlay}, not here).
     */
    public RtImage fgInterpolate(VulkanCommandEncoder enc, long backbufferView, long backbufferImage,
            int swapW, int swapH, int index, int count, boolean hdrBackbuffer, int swapchainFormat) {
        if (failed || gDepth == null || gMotion == null || !frameCaptured || !rtRenderedThisFrame) {
            return null;
        }
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            return null;
        }
        final int fmt = hdrBackbuffer ? VK10.VK_FORMAT_R16G16B16A16_SFLOAT : VK10.VK_FORMAT_R8G8B8A8_UNORM;
        // BackbufferFormat must match the actual VkFormat of pBackbuffer and pOutputInterpFrame.
        final int nativeBackbufferFormat = fmt;
        if (index == 1) {
            if (!ensureFgFeature(ctx, swapW, swapH, renderW, renderH, nativeBackbufferFormat, count)) {
                throw new IllegalStateException("DLSSG feature not ready (ensureFgFeature failed)");
            }
            ensureFgInterp(ctx, count, swapW, swapH, fmt);
        }
        if (index < 1 || index > fgInterp.length || fgInterp[index - 1] == null) {
            throw new IllegalStateException(
                    "fgInterpolate index " + index + " out of range for fgInterp[" + fgInterp.length + "]");
        }
        RtImage out = fgInterp[index - 1];
        // Feed DLSSG the UI-free hudless world color whenever available and composite RtUiOverlay
        // onto each generated frame afterward. This guarantees UI/HUD elements are never interpolated
        // or warped by optical flow, and preserves exact PQ HDR UI color-space blending.
        RtImage hudlessSrc = hdrBackbuffer ? fgHdrHudlessImage : fgHudlessImage;
        boolean hudlessReady = hudlessSrc != null && hudlessSrc.width == swapW && hudlessSrc.height == swapH;
        long fgInputView = hudlessReady ? hudlessSrc.view : backbufferView;
        long fgInputImage = hudlessReady ? hudlessSrc.image : backbufferImage;
        boolean postCompositeUi = hudlessReady && fgUiPopulatedThisFrame
                && RtUiOverlay.overlayWidth() == swapW && RtUiOverlay.overlayHeight() == swapH
                && RtUiOverlay.overlayColorView() != 0L;
        long uiView = postCompositeUi ? RtUiOverlay.overlayColorView() : 0L;

        VkCommandBuffer cmd = enc.allocateAndBeginTransientCommandBuffer();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Make earlier writes to the hudless/backbuffer visible to DLSSG's reads.
            VulkanCommandEncoder.memoryBarrier(cmd, stack);
        }
        boolean ok = RtDlssFg.INSTANCE.evaluate(cmd.address(),
                fgInputView, fgInputImage, fmt,
                gDepth.view, gDepth.image, VK10.VK_FORMAT_R32_SFLOAT,
                gMotion.view, gMotion.image, VK10.VK_FORMAT_R16G16_SFLOAT,
                0L, 0L, 0,
                0L, 0L, 0,
                out.view, out.image, fmt,
                swapW, swapH, renderW, renderH, count, index, 1.0f, 1.0f,
                true /* depthInverted (reversed-Z) */, hdrBackbuffer /* colorBuffersHDR */,
                true /* cameraMotionIncluded (in mvecs) */, fgReset,
                fgBackbufferFrameId /* backbufferFrameId: one value per rendered frame */,
                fgViewToClip, fgClipToCameraView, fgClipToPrevClip, fgPrevClipToClip,
                fgCamPos.x, fgCamPos.y, fgCamPos.z,
                fgCamUp.x, fgCamUp.y, fgCamUp.z,
                fgCamRight.x, fgCamRight.y, fgCamRight.z,
                fgCamFwd.x, fgCamFwd.y, fgCamFwd.z,
                fgCameraNear, fgCameraFar, fgCameraFovRadians, fgCameraAspect);
        if (ok && postCompositeUi) {
            ensureHdrUiResources();
            if (hdrCompositePipeline != null) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    VkMemoryBarrier2.Buffer postFg = VkMemoryBarrier2.calloc(1, stack).sType$Default();
                    postFg.get(0).srcStageMask(65536L).srcAccessMask(65536L).dstStageMask(2048L).dstAccessMask(98304L);
                    VkDependencyInfo dep = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(postFg);
                    KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dep);
                }
                hdrCompositePipeline.setImages(index, out.view, uiView, hdrUiSampler);
                hdrCompositePipeline.dispatch(cmd, index, swapW, swapH, hdrBackbuffer,
                        CausticaConfig.Rt.Hdr.uiNits());
            }
        }
        if (VK10.vkEndCommandBuffer(cmd) != VK10.VK_SUCCESS) {
            throw new IllegalStateException("vkEndCommandBuffer(fg interpolate) failed");
        }
        fgReset = false;
        if (!ok) {
            throw new IllegalStateException("ngxshim_evaluate_dlssg failed (RtDlssFg.evaluate returned false)");
        }
        enc.execute(cmd);
        return out;
    }

    private boolean ensureFgFeature(RtContext ctx, int w, int h, int rw, int rh, int nativeBackbufferFormat,
            int multiFrameCount) {
        if (RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, nativeBackbufferFormat, multiFrameCount)) {
            return true;
        }
        // Create the feature in its own submit + wait (not folded into MC's frame submit).
        ctx.submitSync(c -> RtDlssFg.INSTANCE.ensureFeature(c.address(), w, h, rw, rh, nativeBackbufferFormat,
                multiFrameCount));
        fgReset = true; // fresh feature has no temporal history
        return RtDlssFg.INSTANCE.featureReadyFor(w, h, rw, rh, nativeBackbufferFormat, multiFrameCount);
    }

    private void ensureFgInterp(RtContext ctx, int count, int w, int h, int fmt) {
        if (fgInterp.length == count && fgInterpW == w && fgInterpH == h && fgInterpFormat == fmt
                && (count == 0 || fgInterp[0] != null)) {
            return;
        }
        ctx.waitIdle();
        for (RtImage img : fgInterp) {
            if (img != null) {
                img.destroy();
            }
        }
        fgInterp = new RtImage[count];
        for (int i = 0; i < count; i++) {
            fgInterp[i] = ctx.createStorageImage(w, h, fmt, "FG interp " + i + " " + w + "x" + h);
        }
        fgInterpW = w;
        fgInterpH = h;
        fgInterpFormat = fmt;
    }
}
