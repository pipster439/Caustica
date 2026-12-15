// Descriptor and push-constant interface for the cloud transmittance map compute pass.
import world_common;

[[vk::push_constant]] public WorldPushConstants pc;

[[vk::binding(0, 0)]] [format("rgba16f")] public RWTexture2D<float4> cloudMapOut;
[[vk::binding(1, 0)]] public Sampler2D transmittanceLut;
