// Complete descriptor and push-constant interface for the world ray-tracing pipeline.
// Every world stage imports this module instead of redeclaring its own subset.

import world_common;

[[vk::push_constant]] public WorldPushConstants pc;

[[vk::binding(0, 0)]] public RaytracingAccelerationStructure topLevelAS;
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> outImage;

[[vk::binding(3, 0)]] [format("rgba16f")] public RWTexture2D<float4> gNormal;
[[vk::binding(4, 0)]] [format("rgba16f")] public RWTexture2D<float4> gAlbedo;
[[vk::binding(5, 0)]] [format("r32f")] public RWTexture2D<float> gDepth;
[[vk::binding(6, 0)]] [format("rg16f")] public RWTexture2D<float2> gMotion;
[[vk::binding(7, 0)]] [format("rgba16f")] public RWTexture2D<float4> gSpecAlbedo;
[[vk::binding(8, 0)]] [format("rg16f")] public RWTexture2D<float2> gSpecMotion;

[[vk::binding(2, 0)]] public Sampler2D blockAlbedoAtlas;
// Reserved descriptor slot. The miss shader draws procedural discs and does not sample this atlas.
[[vk::binding(9, 0)]] public Sampler2D celestialsAtlas;
[[vk::binding(10, 0)]] public Sampler2D skyViewLut;
[[vk::binding(11, 0)]] public Sampler2D transmittanceLut;
// Half-resolution camera fog/god-ray media (rgb pre-exposed ACEScg radiance, a fog transmittance)
// and its linear scene distance, produced by the fog_half_res compute pass before the indirect trace.
[[vk::binding(12, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfRes;
[[vk::binding(13, 0)]] [format("r32f")] public RWTexture2D<float> fogHalfResDepth;
// Per-frame top-down cloud transmittance map centered on the camera: rgb = (low deck, high deck,
// combined transmittance), produced by the cloud_map compute pass after the primary trace and
// before the half-resolution fog compute and indirect trace that consume it.
[[vk::binding(14, 0)]] public Sampler2D cloudTransmittanceMap;
// Representative surface normal (xyz, zero for sky) chosen with the half-res scene distance so the
// depth-aware bilateral upsample can also reject normal discontinuities across silhouette edges.
[[vk::binding(15, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfResNormal;

[[vk::binding(0, 1)]] public Sampler2D entityAlbedoTex[];
[[vk::binding(1, 1)]] public Sampler2D materialSurface0Tex[];
[[vk::binding(2, 1)]] public Sampler2D materialNormalAoTex[];
[[vk::binding(3, 1)]] public Sampler2D materialSurface1Tex[];
