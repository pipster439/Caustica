// Maps the display-res scene-linear ACEScg RT image to sRGB SDR and, when enabled, PQ/BT.2020 HDR,
// via baked ACES 2.0 display-transform LUTs (see tools/bake_display_lut.py). Tonemap seam: the path tracer and DLSS-RR use scene-linear
// ACEScg; exposure is applied from the compositor-owned 1x1 image right here, followed by the selected
// scene-referred ACES look (LMT), then the shared ACES 2.0 output transform for each display.

import display_common;
import bindings;

[[vk::push_constant]] DisplayPush pc;

// MUST exactly match SHAPER_LO_STOPS/SHAPER_HI_STOPS in tools/bake_display_lut.py -- these are the two
// halves of one shaper function, one run at bake time (Python), one at sample time (here); if they
// drift the LUT fetch reads the wrong shelf of the LUT everywhere, silently.
static const float LUT_SHAPER_LO_STOPS = -12.0;
static const float LUT_SHAPER_HI_STOPS = 12.0;

float3 shaperEncode(float3 linearColor) {
    float3 stops = log2(max(linearColor, float3(1.0e-6)));
    return clamp((stops - LUT_SHAPER_LO_STOPS) / (LUT_SHAPER_HI_STOPS - LUT_SHAPER_LO_STOPS), 0.0, 1.0);
}

float3 shaperDecode(float3 shaped) {
    return exp2(lerp(
            float3(LUT_SHAPER_LO_STOPS),
            float3(LUT_SHAPER_HI_STOPS),
            clamp(shaped, 0.0, 1.0)));
}

// Fast 8-tap hardware-trilinear tricubic B-spline 3D LUT fetch. Eliminates the C1 slope
// discontinuities of trilinear interpolation across the 0.375 EV knots of a 65^3 shaper LUT
// (preventing concentric Mach bands around point lights) while keeping non-negative, monotonic,
// unit-sum weights without overshoot.
float3 sampleLutTricubic(Sampler3D lut, float3 uvw, float size) {
    float3 coord = clamp(uvw, float3(0.0), float3(1.0)) * (size - 1.0);
    float3 idx = floor(coord);
    float3 f = coord - idx;
    float3 oneMinusF = 1.0 - f;
    float3 f2 = f * f;
    float3 om2 = oneMinusF * oneMinusF;

    float3 w0 = (1.0 / 6.0) * om2 * oneMinusF;
    float3 w1 = (2.0 / 3.0) - 0.5 * f2 * (2.0 - f);
    float3 w2 = (2.0 / 3.0) - 0.5 * om2 * (2.0 - oneMinusF);
    float3 w3 = (1.0 / 6.0) * f2 * f;

    float3 g0 = w0 + w1;
    float3 g1 = w2 + w3;
    float invSize = 1.0 / size;
    float3 tc0 = (idx - 0.5 + w1 / g0) * invSize;
    float3 tc1 = (idx + 1.5 + w3 / g1) * invSize;

    float3 c000 = lut.SampleLevel(float3(tc0.x, tc0.y, tc0.z), 0.0).rgb;
    float3 c100 = lut.SampleLevel(float3(tc1.x, tc0.y, tc0.z), 0.0).rgb;
    float3 c010 = lut.SampleLevel(float3(tc0.x, tc1.y, tc0.z), 0.0).rgb;
    float3 c110 = lut.SampleLevel(float3(tc1.x, tc1.y, tc0.z), 0.0).rgb;
    float3 c001 = lut.SampleLevel(float3(tc0.x, tc0.y, tc1.z), 0.0).rgb;
    float3 c101 = lut.SampleLevel(float3(tc1.x, tc0.y, tc1.z), 0.0).rgb;
    float3 c011 = lut.SampleLevel(float3(tc0.x, tc1.y, tc1.z), 0.0).rgb;
    float3 c111 = lut.SampleLevel(float3(tc1.x, tc1.y, tc1.z), 0.0).rgb;

    float3 c00 = c000 * g0.x + c100 * g1.x;
    float3 c10 = c010 * g0.x + c110 * g1.x;
    float3 c01 = c001 * g0.x + c101 * g1.x;
    float3 c11 = c011 * g0.x + c111 * g1.x;
    float3 c0 = c00 * g0.y + c10 * g1.y;
    float3 c1 = c01 * g0.y + c11 * g1.y;
    return c0 * g0.z + c1 * g1.z;
}

float3 applyLook(float3 exposedAcesCg) {
    if (pc.lookEnabled == 0) {
        return exposedAcesCg;
    }
    float3 uvw = shaperEncode(exposedAcesCg);
    float3 tc = uvw * ((pc.lookLutSize - 1.0) / pc.lookLutSize) + float3(0.5 / pc.lookLutSize);
    float3 shaped = lookLut.SampleLevel(tc, 0.0).rgb;
    return shaperDecode(shaped);
}

float3 sampleBloom(int2 outputPixel, uint outputWidth, uint outputHeight) {
    float2 uv = (float2(outputPixel) + 0.5) / float2(outputWidth, outputHeight);
    return bloomImage.SampleLevel(uv, 0.0).rgb;
}

// Artistic gamma after the view/display transform. Apply the curve to display luminance and scale
// RGB uniformly instead of exponentiating each channel: this lifts shadows/midtones without pulling
// chromaticities toward white. The uniform scale is limited at the display boundary so saturated
// colors preserve their channel ratios instead of clipping individual channels.
static const float3 BT709_LUMA = float3(0.2126, 0.7152, 0.0722);
static const float3 BT2020_LUMA = float3(0.2627, 0.6780, 0.0593);

float3 luminanceGamma(float3 linearDisplayColor, float3 lumaCoefficients) {
    float3 color = clamp(linearDisplayColor, 0.0, 1.0);
    float luminance = dot(color, lumaCoefficients);
    if (luminance <= 0.0) {
        return color;
    }

    float adjustedLuminance = pow(luminance, clamp(pc.gamma, 0.1, 5.0));
    float scale = adjustedLuminance / luminance;
    float maxChannel = max(color.r, max(color.g, color.b));
    float gamutLimitedScale = 1.0 / max(maxChannel, 1.0e-8);
    return color * min(scale, gamutLimitedScale);
}

float srgbDecodeChannel(float code) {
    return code <= 0.04045 ? code / 12.92 : pow((code + 0.055) / 1.055, 2.4);
}

float srgbEncodeChannel(float linearValue) {
    return linearValue <= 0.0031308
            ? 12.92 * linearValue
            : 1.055 * pow(linearValue, 1.0 / 2.4) - 0.055;
}

float3 srgbDecode(float3 code) {
    return float3(srgbDecodeChannel(code.r), srgbDecodeChannel(code.g), srgbDecodeChannel(code.b));
}

float3 srgbEncode(float3 linearColor) {
    return float3(
            srgbEncodeChannel(linearColor.r),
            srgbEncodeChannel(linearColor.g),
            srgbEncodeChannel(linearColor.b));
}

float3 displayGammaSdr(float3 displayColor) {
    float3 code = clamp(displayColor, 0.0, 1.0);
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return code;
    }
    return clamp(srgbEncode(luminanceGamma(srgbDecode(code), BT709_LUMA)), 0.0, 1.0);
}

static const float PQ_M1 = 0.1593017578125;
static const float PQ_M2 = 78.84375;
static const float PQ_C1 = 0.8359375;
static const float PQ_C2 = 18.8515625;
static const float PQ_C3 = 18.6875;

float3 pqDecode(float3 code) {
    float3 p = pow(clamp(code, 0.0, 1.0), float3(1.0 / PQ_M2));
    float3 y = max((p - PQ_C1) / max(PQ_C2 - PQ_C3 * p, float3(1.0e-6)), float3(0.0));
    return pow(y, float3(1.0 / PQ_M1)) * 10000.0;
}

float3 pqEncode(float3 nits) {
    float3 y = pow(max(nits, float3(0.0)) / 10000.0, float3(PQ_M1));
    return pow((PQ_C1 + PQ_C2 * y) / (1.0 + PQ_C3 * y), float3(PQ_M2));
}

float3 displayGammaHdr(float3 pqColor) {
    if (abs(pc.gamma - 1.0) < 1.0e-6) {
        return clamp(pqColor, 0.0, 1.0);
    }
    float peak = max(pc.hdrPeakNits, 1.0);
    float3 normalizedNits = clamp(pqDecode(pqColor) / peak, 0.0, 1.0);
    float3 adjustedNits = peak * luminanceGamma(normalizedNits, BT2020_LUMA);
    return clamp(pqEncode(adjustedNits), 0.0, 1.0);
}

// Exposure -> log2 shaper -> trilinear LUT fetch. The LUT already bakes in ACES 2.0's gamut mapping to
// BT.709 and the sRGB OETF, so its output goes straight to outputImage. Single mip (RtToneLut), so an
// explicit level-0 SampleLevel is exact, not an approximation.
float3 tonemap(float3 lookedAcesCg) {
    float3 uvw = shaperEncode(lookedAcesCg);
    return displayGammaSdr(sampleLutTricubic(toneLut, uvw, pc.lutSize));
}

// Same shaper as tonemap() but sampling the HDR LUT, whose range is already PQ-encoded BT.2020 -- no
// separate encode or UI-brightness mapping needed.
float3 tonemapHdr(float3 lookedAcesCg) {
    float3 uvw = shaperEncode(lookedAcesCg);
    return displayGammaHdr(sampleLutTricubic(hdrToneLut, uvw, pc.lutSize));
}

[shader("compute")]
[numthreads(16, 16, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    int2 pix = int2(dispatchId.xy);
    uint w, h;
    outputImage.GetDimensions(w, h);
    if (pix.x >= int(w) || pix.y >= int(h)) {
        return;
    }

    float4 rt = rtImage[pix];
    float exposure = max(exposureImage[int2(0, 0)], 0.0);
    float3 exposedAcesCg = max(rt.rgb * exposure, float3(0.0));
    exposedAcesCg += sampleBloom(pix, w, h) * max(pc.bloomStrength, 0.0);
    float3 lookedAcesCg = applyLook(exposedAcesCg);
    // Static spatial TPDF dither (two IGN draws, no frame index) prevents 8-bit sky/fog/bloom
    // banding without injecting temporal shimmer into DLSS-FG or static scenes.
    float2 ditherPos = float2(pix) + 0.5;
    float dither1 = frac(52.9829189 * frac(dot(ditherPos, float2(0.06711056, 0.00583715))));
    float dither2 = frac(52.9829189 * frac(dot(ditherPos + float2(5.588238, 5.588238),
            float2(0.06711056, 0.00583715))));
    float ditherTpdf = dither1 + dither2 - 1.0;
    float3 sdr = saturate(tonemap(lookedAcesCg) + ditherTpdf / 255.0);
    outputImage[pix] = float4(sdr, 1.0);

    if (pc.hdrEnabled != 0) {
        // Static spatial TPDF dither at 10-bit PQ precision (1/1023) suppresses dark/midtone
        // quantization banding on smooth gradients without injecting temporal shimmer.
        float3 hdr = saturate(tonemapHdr(lookedAcesCg) + ditherTpdf / 1023.0);
        hdrImage[pix] = float4(hdr, 1.0);
    }
}
