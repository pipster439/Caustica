// Descriptor and push-constant interface for the half-resolution fog/god-ray compute pass.
import world_common;

[[vk::push_constant]] public WorldPushConstants pc;

[[vk::binding(0, 0)]] public RaytracingAccelerationStructure topLevelAS;
[[vk::binding(1, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfRes;
[[vk::binding(2, 0)]] [format("r32f")] public RWTexture2D<float> fogHalfResDepth;
[[vk::binding(3, 0)]] [format("r32f")] public RWTexture2D<float> gDepth;
[[vk::binding(4, 0)]] public Sampler2D blockAlbedoAtlas;
[[vk::binding(5, 0)]] public Sampler2D skyViewLut;
[[vk::binding(6, 0)]] public Sampler2D transmittanceLut;
[[vk::binding(7, 0)]] public Sampler2D cloudTransmittanceMap;
[[vk::binding(8, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfResNormal;
[[vk::binding(9, 0)]] [format("rgba16f")] public RWTexture2D<float4> gNormal;
[[vk::binding(10, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfResHistory;
[[vk::binding(11, 0)]] [format("r32f")] public RWTexture2D<float> fogHalfResHistoryDepth;
[[vk::binding(12, 0)]] [format("rgba16f")] public RWTexture2D<float4> fogHalfResHistoryNormal;
