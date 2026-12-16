// Scene-linear HDR first-person hand lighting and compositing pass.
//
// Runs at display resolution after DLSS-RR/rain and auto-exposure, and before Bloom and ACES
// display mapping. Reads the rasterized full-bright first-person hand (RGBA8 albedo with vanilla
// 3D face shading) and its D32F reversed-Z depth buffer, reconstructs world-space surface normals,
// evaluates world sky/sun/moon/storm/underwater lighting plus nearby static and dynamic lights in
// physical ACEScg radiance, pushes held emissive item pixels into HDR so they drive RtBloomPipeline
// and ACES filmic highlights, and composites the result into the pre-exposed linear scene image.
import world_common;
import sky;

struct HandCompositePush {
    uint64_t worldPushAddr;
    uint64_t dynamicLightAddr;
    uint64_t lightBufAddr;
    uint64_t lightGridCellAddr;
    uint64_t lightGridSpanAddr;
    uint64_t _padAddr;
    // x = smoothed eye sky openness [0,1], y = smoothed static block-light floor [0,1],
    // z = right-side held item emission cd, w = left-side held item emission cd.
    float4 handLightParams;
    // xyz = ACEScg emission tint, w = linear-signal mask threshold for partial vs full emitters.
    float4 rightEmissiveInfo;
    float4 leftEmissiveInfo;
    uint flags;
    uint handWidth;
    uint handHeight;
    uint _pad0;
};

[[vk::push_constant]] HandCompositePush pc;

[[vk::binding(0, 0)]] [format("rgba16f")] RWTexture2D<float4> sceneImage;
[[vk::binding(1, 0)]] Texture2D<float4> handColor;
[[vk::binding(2, 0)]] Texture2D<float> handDepth;
[[vk::binding(3, 0)]] Sampler2D skyViewLut;
[[vk::binding(4, 0)]] Sampler2D transmittanceLut;
[[vk::binding(5, 0)]] Texture2D<float> exposureImage;

static const uint HAND_FLAG_SKY_LUT = 1u << 0u;
static const uint HAND_FLAG_TRANSMITTANCE_LUT = 1u << 1u;
static const uint HAND_WORLD_FLAG_CLOUDS = 1u << 8u;
static const uint HAND_DYNAMIC_LIGHT_ACTIVE = 1u;
static const uint HAND_DYNAMIC_LIGHT_HELD = 1u << 3u;
static const float HAND_PI = 3.14159265359;
static const float HAND_INV_PI = 0.31830988618;
static const float HAND_HALF_MAX = 65504.0;
static const float HAND_TAN_HALF_FOV = 0.700207538; // tan(35 deg), Minecraft hand projection FOV = 70 deg

float3 handUnpackUnsignedFloat3(uint packed) {
    float3 mantissa = float3(
            float(packed & 0x3Fu),
            float((packed >> 11u) & 0x3Fu),
            float((packed >> 22u) & 0x1Fu));
    float3 exponent = float3(
            float((packed >> 6u) & 0x1Fu),
            float((packed >> 17u) & 0x1Fu),
            float((packed >> 27u) & 0x1Fu));
    float3 result;
    result.x = exponent.x == 0.0
            ? mantissa.x * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.x / 64.0) * exp2(exponent.x - 15.0);
    result.y = exponent.y == 0.0
            ? mantissa.y * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.y / 64.0) * exp2(exponent.y - 15.0);
    result.z = exponent.z == 0.0
            ? mantissa.z * exp2(float(1 - 15 - 5))
            : (1.0 + mantissa.z / 32.0) * exp2(exponent.z - 15.0);
    return result;
}

float3 handLightHalfU(Light l) {
    return float3(unpackHalf2(l.halfUxy), unpackHalf2(l.halfUzVx).x);
}

float3 handLightHalfV(Light l) {
    return float3(unpackHalf2(l.halfUzVx).y, unpackHalf2(l.halfVyz));
}

float3 handUnproject(WorldPush push, float2 ndc, float depth) {
    float4 h = mul(push.invViewProj, float4(ndc, depth, 1.0));
    return h.xyz / max(abs(h.w), 1.0e-8) * (h.w >= 0.0 ? 1.0 : -1.0);
}

float handViewZ(float depth) {
    // Reversed-Z near=0.05; clamp far denominator to avoid division blowup on grazing edges.
    return 0.05 / max(depth, 1.0e-4);
}

float3 handViewPos(int2 pix, float depth, float2 invHandSize, float aspect,
                   float3 camForward, float3 camRight, float3 camDown) {
    float2 uv = (float2(pix) + 0.5) * invHandSize;
    float z = handViewZ(depth);
    float2 ndc = uv * 2.0 - 1.0;
    return camForward * z
            + camRight * (ndc.x * aspect * HAND_TAN_HALF_FOV * z)
            + camDown * (ndc.y * HAND_TAN_HALF_FOV * z);
}

float3 handReconstructNormal(int2 handPix, float d0, int2 handSize, float3 camForward,
                             float3 camRight, float3 camDown) {
    float3 fallback = normalize(-camForward + float3(0.0, 0.30, 0.0));
    if (d0 <= 1.0e-5) {
        return fallback;
    }
    float2 invHandSize = 1.0 / float2(handSize);
    float aspect = float(handSize.x) / max(float(handSize.y), 1.0);
    float z0 = handViewZ(d0);
    float3 p0 = handViewPos(handPix, d0, invHandSize, aspect, camForward, camRight, camDown);

    int2 pixR = int2(min(handPix.x + 1, handSize.x - 1), handPix.y);
    int2 pixL = int2(max(handPix.x - 1, 0), handPix.y);
    int2 pixD = int2(handPix.x, min(handPix.y + 1, handSize.y - 1));
    int2 pixU = int2(handPix.x, max(handPix.y - 1, 0));

    float dR = handColor.Load(int3(pixR, 0)).a > 0.05 ? handDepth.Load(int3(pixR, 0)) : 0.0;
    float dL = handColor.Load(int3(pixL, 0)).a > 0.05 ? handDepth.Load(int3(pixL, 0)) : 0.0;
    float dD = handColor.Load(int3(pixD, 0)).a > 0.05 ? handDepth.Load(int3(pixD, 0)) : 0.0;
    float dU = handColor.Load(int3(pixU, 0)).a > 0.05 ? handDepth.Load(int3(pixU, 0)) : 0.0;

    bool validR = dR > 1.0e-5 && pixR.x != handPix.x;
    bool validL = dL > 1.0e-5 && pixL.x != handPix.x;
    bool validD = dD > 1.0e-5 && pixD.y != handPix.y;
    bool validU = dU > 1.0e-5 && pixU.y != handPix.y;
    if ((!validR && !validL) || (!validD && !validU)) {
        return fallback;
    }

    float zR = validR ? handViewZ(dR) : 1.0e6;
    float zL = validL ? handViewZ(dL) : 1.0e6;
    float zD = validD ? handViewZ(dD) : 1.0e6;
    float zU = validU ? handViewZ(dU) : 1.0e6;

    bool pickR = validR && (!validL || abs(zR - z0) <= abs(zL - z0));
    bool pickD = validD && (!validU || abs(zD - z0) <= abs(zU - z0));
    float dzX = pickR ? abs(zR - z0) : abs(zL - z0);
    float dzY = pickD ? abs(zD - z0) : abs(zU - z0);
    if (dzX > 0.08 * z0 || dzY > 0.08 * z0) {
        return fallback;
    }

    float3 dPdx = pickR
            ? (handViewPos(pixR, dR, invHandSize, aspect, camForward, camRight, camDown) - p0)
            : (p0 - handViewPos(pixL, dL, invHandSize, aspect, camForward, camRight, camDown));
    float3 dPdy = pickD
            ? (handViewPos(pixD, dD, invHandSize, aspect, camForward, camRight, camDown) - p0)
            : (p0 - handViewPos(pixU, dU, invHandSize, aspect, camForward, camRight, camDown));
    float3 n = cross(dPdx, dPdy);
    float len2 = dot(n, n);
    if (len2 <= 1.0e-12) {
        return fallback;
    }
    n *= rsqrt(len2);
    if (dot(n, -camForward) < 0.0) {
        n = -n;
    }
    return n;
}

float3 handSkySample709(float3 dir, SkyState sky, WorldPush push) {
    if (sky.skyMode != SKY_MODE_EARTH) {
        return clamp(dimensionSkyRadiance(dir, sky), float3(0.0), float3(HAND_HALF_MAX));
    }
    float3 color;
    if ((pc.flags & HAND_FLAG_SKY_LUT) != 0u) {
        float directVis = weatherCelestialDirectVisibility(push);
        if (directVis < 0.999) {
            float3 overcastDir = weatherOvercastDirection(dir, sky.sunDir, sky.moonDir);
            float3 overcast = skyViewRadiance(skyViewLut, overcastDir, sky);
            color = directVis > 0.0
                    ? lerp(overcast, skyViewRadiance(skyViewLut, dir, sky), directVis)
                    : overcast;
        } else {
            color = skyViewRadiance(skyViewLut, dir, sky);
        }
    } else {
        float sunAbove = saturate(sky.sunDir.y * 2.0 + 0.12);
        float moonAbove = saturate(sky.moonDir.y * 2.0 + 0.12);
        color = float3(0.11, 0.16, 0.25) * sky.sunIlluminance * 0.00012 * sunAbove
                + float3(0.012, 0.020, 0.035) * sky.moonIlluminance * 0.02 * moonAbove;
    }
    color += sky.airglowLuminance;
    color *= weatherStormSkyScale(push);
    color = weatherStormSkyTint(color, weatherStormAmount(push));
    return clamp(color, float3(0.0), float3(HAND_HALF_MAX));
}

CelestialLight handCelestialLight(SkyState sky) {
    if ((pc.flags & HAND_FLAG_TRANSMITTANCE_LUT) != 0u) {
        return dominantCelestialLight(sky, transmittanceLut);
    }
    float3 sunLux = float3(sky.sunIlluminance)
            * smoothstep(-sky.sunAngularRadius, sky.sunAngularRadius, sky.sunDir.y);
    float3 moonLux = float3(sky.moonIlluminance)
            * smoothstep(-sky.moonAngularRadius, sky.moonAngularRadius, sky.moonDir.y);
    CelestialLight light;
    if (sunLux.x >= moonLux.x) {
        light.dir = sky.sunDir;
        light.illuminance = sunLux;
        light.halfAngle = sky.sunAngularRadius;
        light.isMoon = false;
        light.moonPhaseAngle = 0.0;
        light.moonEarthshine = 0.0;
        light.moonPhaseFactor = 1.0;
    } else {
        light.dir = sky.moonDir;
        light.illuminance = moonLux;
        light.halfAngle = sky.moonAngularRadius;
        light.isMoon = true;
        light.moonPhaseAngle = sky.moonPhaseAngle;
        light.moonEarthshine = sky.moonEarthshine;
        light.moonPhaseFactor = sky.moonPhaseFactor;
    }
    return light;
}

float handGgxSpec(float3 n, float3 v, float3 l, float rough) {
    float ndl = max(dot(n, l), 0.0);
    float ndv = max(dot(n, v), 1.0e-3);
    if (ndl <= 0.0) {
        return 0.0;
    }
    float3 h = normalize(l + v);
    float ndh = max(dot(n, h), 0.0);
    float vdh = max(dot(v, h), 0.0);
    float a = rough * rough;
    float a2 = a * a;
    float dDen = ndh * ndh * (a2 - 1.0) + 1.0;
    float D = a2 / max(HAND_PI * dDen * dDen, 1.0e-6);
    float k = (rough + 1.0) * (rough + 1.0) * 0.125;
    float gV = ndv / (ndv * (1.0 - k) + k);
    float gL = ndl / (ndl * (1.0 - k) + k);
    float F = 0.04 + 0.96 * pow(saturate(1.0 - vdh), 5.0);
    return (D * gV * gL * F) / (4.0 * ndv * ndl) * ndl;
}

float3 handStaticLightIrradiance(float3 handPos, float3 n, float3 v, float3 albedo, WorldPush push) {
    if (pc.lightBufAddr == 0 || pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0
            || push.lightCount == 0u || push.lightGridOrigin.w <= 0.0
            || push.lightGridDims.x <= 0 || push.lightGridDims.y <= 0 || push.lightGridDims.z <= 0) {
        return float3(0.0);
    }
    int3 coord = int3(floor((handPos - push.lightGridOrigin.xyz) / push.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= push.lightGridDims.x || coord.y >= push.lightGridDims.y
            || coord.z >= push.lightGridDims.z) {
        return float3(0.0);
    }
    uint linear = (uint(coord.z) * uint(push.lightGridDims.y) + uint(coord.y))
            * uint(push.lightGridDims.x) + uint(coord.x);
    LightGridCell cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    if (cell.spanCount == 0u) {
        return float3(0.0);
    }
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    ConstPtr<Light> lightBuf = ConstPtr<Light>(pc.lightBufAddr);
    uint spanLimit = min(cell.spanCount, 5u);
    float spanWeight = min(float(cell.spanCount) / float(spanLimit), 3.0);
    float3 total = float3(0.0);
    [loop]
    for (uint k = 0u; k < spanLimit; ++k) {
        uint si = min((k * cell.spanCount) / spanLimit, cell.spanCount - 1u);
        LightGridSpan spanEntry = spans[cell.spanOffset + si];
        uint firstLight = spanEntry.firstLight;
        uint lightCount = spanEntry.packedLightCounts & 0xFFFFu;
        if (lightCount == 0u || firstLight >= push.lightCount) {
            continue;
        }
        uint inspect = min(lightCount, 6u);
        float lightWeight = min(float(lightCount) / float(inspect), 4.0) * spanWeight;
        [loop]
        for (uint li = 0u; li < inspect; ++li) {
            uint lightIndex = firstLight + (li * lightCount) / inspect;
            if (lightIndex >= push.lightCount) {
                continue;
            }
            Light l = lightBuf[lightIndex];
            float3 pos = l.pos + push.lightRebase.xyz;
            float3 toL = pos - handPos;
            float distSq = dot(toL, toL);
            if (distSq > 256.0 || distSq <= 1.0e-6) {
                continue;
            }
            float3 le = handUnpackUnsignedFloat3(l.le);
            float3 crossUv = cross(handLightHalfU(l), handLightHalfV(l));
            float area = 4.0 * length(crossUv);
            if (area <= 1.0e-5) {
                continue;
            }
            float3 lightNormal = crossUv * rsqrt(max(dot(crossUv, crossUv), 1.0e-12));
            if ((l.section & 0x40000000u) != 0u) {
                lightNormal = -lightNormal;
            }
            float dist = sqrt(distSq);
            float3 wi = toL / dist;
            float cosL = saturate(dot(lightNormal, -wi));
            if (cosL <= 0.0) {
                continue;
            }
            float rangeFade = 1.0 - smoothstep(10.0, 16.0, dist);
            float effDistSq = max(distSq, 0.35);
            float ndl = 0.22 + 0.78 * saturate(dot(n, wi));
            float3 irrad = le * (area * cosL * rangeFade * lightWeight / effDistSq);
            total += (albedo * HAND_INV_PI * ndl + handGgxSpec(n, v, wi, 0.46) * 0.5) * irrad;
        }
    }
    return total;
}

float3 handDynamicLightRadiance(float3 handPos, float3 n, float3 v, float3 albedo, WorldPush push) {
    uint count = min(push.dynamicLightState.x, push.dynamicLightState.y);
    if (pc.dynamicLightAddr == 0 || count == 0u) {
        return float3(0.0);
    }
    count = min(count, 16u);
    ConstPtr<DynamicLight> lights = ConstPtr<DynamicLight>(pc.dynamicLightAddr);
    float3 total = float3(0.0);
    [loop]
    for (uint i = 0u; i < count; ++i) {
        DynamicLight l = lights[i];
        if ((l.flags & HAND_DYNAMIC_LIGHT_ACTIVE) == 0u || !(l.radius > 0.0)) {
            continue;
        }
        float3 toL = l.pos - handPos;
        float distSq = dot(toL, toL);
        if (distSq <= 1.0e-6) {
            continue;
        }
        float dist = sqrt(distSq);
        if (dist >= l.radius) {
            continue;
        }
        float window = 1.0 - smoothstep(0.75, 1.0, dist / l.radius);
        float3 wi = toL / dist;
        bool isHeld = (l.flags & HAND_DYNAMIC_LIGHT_HELD) != 0u;
        float sourceR = max(float((l.flags >> 8u) & 0xFFu) * 0.01, 0.22);
        // Keep held-item self-illumination warm and sculpted without blowing out at dist -> 0.
        float effDist = max(dist, isHeld ? 0.54 : max(sourceR, 0.28));
        float ndl = isHeld ? (0.35 + 0.65 * saturate(dot(n, wi)))
                           : (0.18 + 0.82 * saturate(dot(n, wi)));
        float3 irrad = l.intensity * (window / (effDist * effDist));
        float spec = handGgxSpec(n, v, wi, 0.44) * (isHeld ? 0.35 : 0.70);
        total += (albedo * HAND_INV_PI * ndl + spec) * irrad;
    }
    return total;
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint w, h;
    sceneImage.GetDimensions(w, h);
    if (tid.x >= w || tid.y >= h || pc.worldPushAddr == 0 || pc.handWidth == 0u || pc.handHeight == 0u) {
        return;
    }

    int2 pix = int2(tid.xy);
    float2 uv = (float2(pix) + 0.5) / float2(w, h);
    int2 handSize = int2(int(pc.handWidth), int(pc.handHeight));
    int2 handPix = clamp(int2(uv * float2(handSize)), int2(0, 0), handSize - int2(1, 1));
    float4 hand = handColor.Load(int3(handPix, 0));
    float alpha = saturate(hand.a);
    if (alpha <= 1.0e-4) {
        return;
    }

    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    SkyState sky = skyState(push);
    float3 straightSrgb = clamp(hand.rgb / alpha, float3(0.0), float3(1.0));
    float3 albedo709 = srgbToLinear(straightSrgb);
    float3 albedo = bt709ToAcesCg(albedo709);

    float3 eye = handUnproject(push, float2(0.0, 0.0), 1.0);
    float3 camForward = normalize(handUnproject(push, float2(0.0, 0.0), 0.0) - eye);
    float3 dirR = normalize(handUnproject(push, float2(0.5, 0.0), 0.0) - eye);
    float3 camRight = normalize(dirR - camForward * dot(dirR, camForward));
    float3 dirD = normalize(handUnproject(push, float2(0.0, 0.5), 0.0) - eye);
    float3 camDown = normalize(dirD - camForward * dot(dirD, camForward));

    float d0 = handDepth.Load(int3(handPix, 0));
    float3 n = handReconstructNormal(handPix, d0, handSize, camForward, camRight, camDown);
    float3 v = -camForward;
    float3 handPos = eye + camForward * 0.55
            + camRight * ((uv.x - 0.5) * 0.65)
            + camDown * ((uv.y - 0.5) * 0.45)
            + push.camOffset;

    float skyOpen = saturate(pc.handLightParams.x);
    float blockFloor = saturate(pc.handLightParams.y);
    float waterDepth = max(push.waterAnchor.w, 0.0);
    float3 waterAtten = waterDepth > 0.0
            ? exp(-float3(0.18, 0.06, 0.04) * min(waterDepth, 24.0))
            : float3(1.0);

    // 1. Hemisphere sky ambient & ground bounce matched to the active sky/dimension and storm state.
    float3 skyN = handSkySample709(n, sky, push);
    float3 skyUp = handSkySample709(float3(0.0, 1.0, 0.0), sky, push);
    float3 skyDown = handSkySample709(float3(0.0, -1.0, 0.0), sky, push);
    float3 skyAvgAces = bt709ToAcesCg(skyN * 0.48 + skyUp * 0.34 + skyDown * 0.18);
    float skyAmbientScale = sky.skyMode == SKY_MODE_EARTH ? (skyOpen * 0.72) : 0.42;
    float3 handRadiance = albedo * skyAvgAces * skyAmbientScale * waterAtten;

    // 2. Direct sun / moon illumination and subtle specular glint (Earth sky only).
    if (sky.skyMode == SKY_MODE_EARTH && skyOpen > 0.005) {
        CelestialLight cel = handCelestialLight(sky);
        float cloudT = (push.flags & HAND_WORLD_FLAG_CLOUDS) != 0u ? saturate(push.weatherLight.x) : 1.0;
        float3 celIrrad = bt709ToAcesCg(cel.illuminance)
                * (weatherStormSunScale(push) * cloudT * skyOpen) * waterAtten;
        float ndl = max(dot(n, cel.dir), 0.0);
        float wrapNdl = lerp(ndl, saturate((dot(n, cel.dir) + 0.12) / 1.12), 0.15);
        float spec = handGgxSpec(n, v, cel.dir, 0.42) * weatherCelestialDirectVisibility(push);
        handRadiance += (albedo * HAND_INV_PI * wrapNdl + spec) * celIrrad;

        if (weatherLightningActive(push)) {
            float3 flashDir = weatherLightningDirection(push);
            float flashNdl = max(dot(n, flashDir), 0.0);
            float3 flashIrrad = bt709ToAcesCg(weatherLightningIlluminance(push))
                    * skyOpen * waterAtten;
            handRadiance += (albedo * HAND_INV_PI * flashNdl
                    + handGgxSpec(n, v, flashDir, 0.38)) * flashIrrad;
        }
    }

    // 3. Nearby static world emitters (torches, lanterns, lava, glowstone) and dynamic point lights.
    handRadiance += handStaticLightIrradiance(handPos, n, v, albedo, push);
    handRadiance += handDynamicLightRadiance(handPos, n, v, albedo, push);

    // 4. Soft indoor indirect bounce floor from static block-light level plus cave dark floor.
    float3 indirectFloor = float3(1.0, 0.78, 0.56) * (blockFloor * blockFloor * 14.0)
            + float3(0.0022, 0.0024, 0.0028);
    handRadiance += albedo * indirectFloor;

    // 5. Underwater ambient scatter tint when the camera is submerged.
    if (waterDepth > 0.0) {
        float3 waterTint = float3(0.04, 0.14, 0.22) * skyAvgAces * 0.25;
        handRadiance += albedo * waterTint * (1.0 - exp(-waterDepth * 0.25));
    }

    // 6. Held emissive item HDR push so glowing parts (torch flame, glowstone crystals, lantern
    //    core, lava) naturally cross the bloom threshold and receive ACES filmic highlight rolloff.
    bool isRightSide = uv.x >= 0.5;
    float emitCd = isRightSide ? pc.handLightParams.z : pc.handLightParams.w;
    if (emitCd > 0.0) {
        float4 emitInfo = isRightSide ? pc.rightEmissiveInfo : pc.leftEmissiveInfo;
        float maxC = max(albedo709.r, max(albedo709.g, albedo709.b));
        float luma709 = dot(albedo709, float3(0.2126, 0.7152, 0.0722));
        float signal = lerp(luma709, maxC, 0.55);
        float thresh = emitInfo.w;
        float emitMask = smoothstep(thresh, min(thresh + 0.32, 0.96), signal);
        if (emitMask > 0.0) {
            float residualExp = max(exposureImage[int2(0, 0)], 1.0e-6);
            float totalExp = max(push.preExposure * residualExp, 1.0e-8);
            float minExposed = clamp(emitCd * 0.008, 1.4, 3.2);
            float maxExposed = clamp(4.0 + sqrt(emitCd) * 0.55, 6.0, 15.0);
            float targetExposed = clamp(emitCd * 2.5 * totalExp, minExposed, maxExposed);
            float3 emitColor = lerp(albedo, emitInfo.xyz * max(albedo, float3(0.15)), 0.45);
            float emitLuma = max(dot(emitColor, ACESCG_LUMA), 0.05);
            float3 hdrEmission = (emitColor / emitLuma) * (targetExposed / totalExp);
            handRadiance += hdrEmission * emitMask;
        }
    }

    float3 handPreExposed = clamp(handRadiance * max(push.preExposure, 0.0),
            float3(0.0), float3(HAND_HALF_MAX));
    float3 scene = max(sceneImage[pix].rgb, float3(0.0));
    float3 composited = scene * (1.0 - alpha) + handPreExposed * alpha;
    sceneImage[pix] = float4(clamp(composited, float3(0.0), float3(HAND_HALF_MAX)), 1.0);
}
