// Copies the path tracer's reversed-Z guide depth into the main target's D32 attachment before the
// vanilla weather fallback runs. The guide image is render-resolution; sourceScale maps each display
// pixel to the nearest guide texel so the weather pass can depth-test against the RT scene.
struct DepthCopyPush {
    float2 sourceScale;
};

[[vk::push_constant]] DepthCopyPush pc;
[[vk::binding(0, 0)]] public Texture2D<float> sourceDepth;

[shader("fragment")]
void main(float4 position : SV_Position, out float depth : SV_Depth) {
    uint sourceWidth;
    uint sourceHeight;
    sourceDepth.GetDimensions(sourceWidth, sourceHeight);
    int2 sourcePixel = int2(floor(position.xy * pc.sourceScale));
    sourcePixel = clamp(sourcePixel, int2(0, 0),
            int2(max(int(sourceWidth) - 1, 0), max(int(sourceHeight) - 1, 0)));
    depth = sourceDepth.Load(int3(sourcePixel, 0));
}
