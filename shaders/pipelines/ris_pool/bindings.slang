// Descriptor and push-constant interface for the tile RIS candidate pool compute pass.
import world_common;

[[vk::push_constant]] public RisPoolPush pc;

[[vk::binding(0, 0)]] [format("r32f")] public RWTexture2D<float> gDepth;
