// Post-DLSS rain composite. The scene is display resolution; depth and normals remain at render
// resolution and are sampled with normalized UV remapping by main.comp.slang.
import world_common;
import rain_common;

[[vk::push_constant]] public RainPush pc;

[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> rainOutput;
[[vk::binding(1, 0)]] public Sampler2D sceneImage;
[[vk::binding(2, 0)]] public Sampler2D depthImage;
[[vk::binding(3, 0)]] public Sampler2D normalImage;
// Optional: when the host binds the per-frame sky-view LUT, rain ambient uses the same atmosphere
// radiance as the path tracer. Bit 31 of pc.flags advertises that the descriptor is a real LUT rather
// than the scene-image fallback.
[[vk::binding(4, 0)]] public Sampler2D skyViewLut;
// Optional: transmittance LUT used to derive the same direct sun/moon illuminance and direction as
// terrain NEE. Bit 30 of pc.flags advertises that the descriptor is a real LUT rather than the
// scene-image fallback.
[[vk::binding(5, 0)]] public Sampler2D transmittanceLut;
