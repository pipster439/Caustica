// Composites the sRGB-authored, premultiplied UI overlay over an SDR rgba8 backbuffer in place.
import bindings;

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint width, height;
    outputImage.GetDimensions(width, height);
    if (tid.x >= width || tid.y >= height) return;

    int2 pix = int2(tid.xy);
    float4 ui = sourceImage.Load(int3(pix, 0));
    float alpha = ui.a;
    if (alpha > 0.0) {
        float3 dst = outputImage[pix].rgb;
        outputImage[pix] = float4(saturate(ui.rgb + dst * (1.0 - alpha)), 1.0);
    }
}
