// Patches render-resolution depth and motion guides for pixels covered by the rasterized
// first-person hand so DLSS-FG interpolates the hand in world space without camera-reprojection
// ghosting. Dispatched after DLSS-RR has already consumed the world guides and before DLSS-FG.

struct HandFgGuidePush {
    float2 handMotionPixels;
    uint handWidth;
    uint handHeight;
};

[[vk::push_constant]] HandFgGuidePush pc;

[[vk::binding(0, 0)]] [format("r32f")] RWTexture2D<float> gDepth;
[[vk::binding(1, 0)]] [format("rg16f")] RWTexture2D<float2> gMotion;
[[vk::binding(2, 0)]] Texture2D<float4> handColor;
[[vk::binding(3, 0)]] Texture2D<float> handDepth;

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint rw, rh;
    gDepth.GetDimensions(rw, rh);
    if (tid.x >= rw || tid.y >= rh || pc.handWidth == 0u || pc.handHeight == 0u) {
        return;
    }

    int hw = int(pc.handWidth);
    int hh = int(pc.handHeight);
    float sx = float(hw) / float(rw);
    float sy = float(hh) / float(rh);
    int x0 = clamp(int(floor(float(tid.x) * sx)), 0, hw - 1);
    int y0 = clamp(int(floor(float(tid.y) * sy)), 0, hh - 1);
    int x1 = clamp(max(x0 + 1, int(ceil(float(tid.x + 1u) * sx))), x0 + 1, min(hw, x0 + 4));
    int y1 = clamp(max(y0 + 1, int(ceil(float(tid.y + 1u) * sy))), y0 + 1, min(hh, y0 + 4));

    bool covered = false;
    float maxHandDepth = 0.0;
    for (int y = y0; y < y1; ++y) {
        for (int x = x0; x < x1; ++x) {
            float4 c = handColor.Load(int3(x, y, 0));
            float d = handDepth.Load(int3(x, y, 0));
            if (c.a > 0.05 || d > 0.0) {
                covered = true;
                maxHandDepth = max(maxHandDepth, d);
            }
        }
    }

    if (!covered) {
        return;
    }

    int2 pix = int2(tid.xy);
    // Map the hand's reversed-Z depth into the near foreground band [0.95, 0.9999] so DLSS-FG
    // cleanly separates the hand from world geometry while preserving internal hand depth order.
    float fgDepth = 0.95 + 0.0499 * saturate(maxHandDepth);
    gDepth[pix] = max(gDepth[pix], fgDepth);
    gMotion[pix] = pc.handMotionPixels;
}
