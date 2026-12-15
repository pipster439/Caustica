// Ray dispatch: SBT/cull constants, payload construction, ordinary/reordered radiance, guide probes,
// and shadow visibility. Depends on core.

// receiver billboards only. The first-person camera owner uses 0x01 (secondary only).

import world_common;
import world_core;
import bindings;
import rain;

// The local first-person body carries only CULL_SELF (bit 2). CULL_SECONDARY includes it for ordinary
// shadows, GI and reflections; CULL_SECONDARY_NO_SELF omits it for held-light NEE.
public static const uint CULL_SECONDARY = 0x05u;
public static const uint CULL_PRIMARY = 0x02u;
public static const uint CULL_SECONDARY_NO_SELF = 0x01u;
// Terrain-only rain sky-visibility mask: bit 3 is set on terrain/LOD instances and cleared on
// dynamic entities, block entities, particles, and the first-person body. An upward wetness probe
// from ground beneath an entity therefore ignores the entity standing on it; enabling the
// rain-entity-shelter toggle switches the probe to the secondary-ray mask so entities block it.
public static const uint CULL_RAIN_SKY = 0x08u;
public static const uint TERRAIN_BUCKETS = 4u;
public static const uint SBT_RADIANCE = 0u;
public static const uint SBT_SHADOW = TERRAIN_BUCKETS;
public static const uint SBT_STRIDE_BUCKET = 1u;
public static const uint MISS_RADIANCE = 0u;
public static const uint MISS_GUIDE = 1u;
static const float RAIN_EXPOSURE_BIAS = 0.005;
// A cave ceiling can be hundreds of blocks above its floor. The upward probe must reach the actual
// opening, not a fixed near-roof distance, or deep interiors would incorrectly accumulate wetness.
static const float RAIN_EXPOSURE_MAX_DISTANCE = 256.0;

// The rain response probes sky visibility per hit in raygen after the hit position is known. Primary
// hits probe their own hit position; bounce-0 indirect hits and the probe-disabled path reuse the
// guide-depth probe through this per-invocation cache; secondary hits call
// rainSkyExposureFromPosition directly so each reflected/indirect surface probes its own shelter.
static float rainTraceExposureCache = -1.0;

public RayDesc makeRay(float3 origin, float tmin, float3 dir, float tmax) {
    RayDesc r;
    r.Origin = origin;
    r.TMin = tmin;
    r.Direction = dir;
    r.TMax = tmax;
    return r;
}

public float3 offsetSurfaceOrigin(float3 position, float3 surfaceNormal,
                           float3 outgoingDirection, float bias) {
    float3 sideNormal = dot(surfaceNormal, outgoingDirection) >= 0.0
            ? surfaceNormal : -surfaceNormal;
    return position + sideNormal * bias;
}

// A radiance payload carrying only the two words the invoked hit/miss shader READS: `flags`
// (show-celestial gate, consumed by world.rmiss) and the packed ray cone (consumed by world.rchit for
// texture LOD). Every other member is an OUTPUT that world.rchit/world.rmiss write, so it carries no
// information into a trace and is initialized to a neutral value here.
public float rainSkyExposureFromPosition(float3 rebasedPosition) {
    RainState rain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
    if (!rainExposureActive(rain)) {
        return 1.0;
    }
    uint cullMask = rainEntityShelterEnabled(rain) ? CULL_SECONDARY : CULL_RAIN_SKY;
    VisibilityResult sky = visibility(rebasedPosition + float3(0.0, RAIN_EXPOSURE_BIAS, 0.0),
            float3(0.0, 1.0, 0.0), RAIN_EXPOSURE_MAX_DISTANCE, cullMask);
    // An upward probe that crosses a water surface means the receiver is submerged; neither rain
    // wetness nor snow accumulation applies under water.
    if (sky.waterHitT > 0.0) {
        return 0.0;
    }
    float visibility = clamp(dot(sky.transmittance, float3(1.0 / 3.0)), 0.0, 1.0);
    return clamp(lerp(1.0, visibility, clamp(rain.occlusion.w, 0.0, 1.0)), 0.0, 1.0);
}

public float rainSkyExposureFromGuideDepth() {
    if (rainTraceExposureCache >= 0.0) {
        return rainTraceExposureCache;
    }
    rainTraceExposureCache = 1.0;

    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    RainState rain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
    if (!rainExposureActive(rain)) {
        return rainTraceExposureCache;
    }

    uint2 dimensions = DispatchRaysDimensions().xy;
    int2 pixel = int2(DispatchRaysIndex().xy);
    float depth = gDepth[pixel];
    // Reversed-Z far is zero. A miss has no surface from which to cast the upward ray.
    if (!(depth > 1.0e-6)) {
        return rainTraceExposureCache;
    }

    float2 uv = (float2(pixel) + 0.5) / float2(dimensions);
    float2 ndc = (uv + push.jitter / float2(dimensions)) * 2.0 - 1.0;
    float4 homogeneous = mul(push.invViewProj, float4(ndc, depth, 1.0));
    if (abs(homogeneous.w) <= 1.0e-8) {
        return rainTraceExposureCache;
    }
    float3 cameraRelative = homogeneous.xyz / homogeneous.w;
    rainTraceExposureCache = rainSkyExposureFromPosition(cameraRelative + push.camOffset);
    return rainTraceExposureCache;
}

public Payload makeRadiancePayload(uint flags, uint rayCone, bool underwater) {
    Payload p;
    // Zeroes the packed albedo/normal words directly: both the hit and the miss view read zero out of
    // them (half 0 and float 0 are the same bit pattern), so this is neutral for either case.
    p.surface0 = 0u;
    p.surface1 = 0u;
    p.surface2 = 0u;
    p.hitT = -1.0; // miss sentinel: world.rmiss writes only the surface words, so a miss leaves this negative
    p.motionPrev = half3(0.0h, 0.0h, 0.0h);
    p.f0 = half3(0.0h, 0.0h, 0.0h);
    p.flags = flags | (underwater ? PAYLOAD_UNDERWATER : 0u);
    p.roughMetal = 0u;
    p.emissionSss = 0u;
    p.iorTransmission = 0u;
    p.rayCone = rayCone;
    return p;
}

// Ordinary radiance trace for latency-sensitive, coherent work such as Pass A. It invokes hit/miss
// shaders directly and therefore requires no invocation-reorder capability.
public void traceRadiance(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                    bool showCelestial, float rayConeWidth, float rayConeSpread,
                    bool underwater) {
    payload = makeRadiancePayload(showCelestial ? PAYLOAD_SHOW_CELESTIAL : 0u,
            packHalf2(float2(rayConeWidth, rayConeSpread)), underwater);
    TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_RADIANCE,
            makeRay(ro, tmin, rd, tmax), payload);
}

// Auxiliary RR probes deliberately use ordinary TraceRay. They are one-off, incoherent rays whose
// result is consumed immediately, so paying a reorder barrier and carrying guide state across it only
// adds latency. The dedicated miss record also avoids the atmosphere march: guides need hit-vs-miss,
// not sky radiance.
public void traceGuide(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                float rayConeWidth, float rayConeSpread, bool underwater) {
    payload = makeRadiancePayload(0u, packHalf2(float2(rayConeWidth, rayConeSpread)),
            underwater);
    TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask, SBT_RADIANCE, SBT_STRIDE_BUCKET,
            MISS_GUIDE, makeRay(ro, tmin, rd, tmax), payload);
}

public Payload makeShadowPayload() {
    Payload shadowPayload;
    shadowPayload.surface0 = 0u;
    shadowPayload.surface1 = 0u;
    shadowPayload.surface2 = 0u;
    // The albedo view is this ray's accumulated transmittance; cutout/translucent any-hits multiply into
    // it. Water any-hits record only the nearest crossing distance in hitT and leave transmittance
    // untouched because the underwater receiver's medium owns Beer-Lambert absorption.
    packAlbedo(shadowPayload, float3(1.0, 1.0, 1.0));
    shadowPayload.hitT = -1.0; // water-crossing sentinel, filled by the water any-hit
    shadowPayload.motionPrev = half3(0.0h, 0.0h, 0.0h);
    shadowPayload.f0 = half3(0.0h, 0.0h, 0.0h);
    // world_guide.rmiss clears this sentinel. An accepted opaque hit skips closest-hit and therefore
    // leaves it set, while ignored translucent/water hits continue until either a later opaque hit or miss.
    shadowPayload.flags = 1u;
    shadowPayload.roughMetal = 0u;
    shadowPayload.emissionSss = 0u;
    shadowPayload.iorTransmission = 0u;
    shadowPayload.rayCone = 0u;
    return shadowPayload;
}

public VisibilityResult visibility(float3 origin, float3 dir, float tmax) {
    return visibility(origin, dir, tmax, CULL_SECONDARY);
}

public VisibilityResult visibility(float3 origin, float3 dir, float tmax, uint cullMask) {
    // Vulkan requires an identical payload structure for every stage reachable by this trace. The shadow
    // path uses only the albedo view as accumulated transmittance and hitT as the nearest-water crossing.
    Payload shadowPayload = makeShadowPayload();
    // Shadow SBT records run any-hit only for cutout/translucent/water. Cutout alpha-tests; translucent
    // tints transmittance; water records its nearest crossing in hitT (absorption is applied by the
    // submerged receiver's medium). Solid blocks terminate traversal. There is no closest shader worth
    // executing. The lightweight guide miss clears the flags sentinel so this path needs only ordinary
    // TraceRay and no invocation-reorder capability.
    TraceRay(topLevelAS,
            RAY_FLAG_ACCEPT_FIRST_HIT_AND_END_SEARCH | RAY_FLAG_SKIP_CLOSEST_HIT_SHADER,
            cullMask, SBT_SHADOW, SBT_STRIDE_BUCKET, MISS_GUIDE,
            makeRay(origin, RAY_TMIN, dir, tmax), shadowPayload);
    VisibilityResult result;
    result.transmittance = shadowPayload.flags == 0u
            ? unpackAlbedo(shadowPayload) : float3(0.0, 0.0, 0.0);
    result.waterHitT = shadowPayload.hitT;
    return result;
}

// `valid` is false when the point projects behind the previous camera, where the perspective divide
// would otherwise manufacture an arbitrarily large NDC. Mirror images reach that case easily: a virtual
// image sits as far behind the reflector as the source is in front, so a reflection seen at a grazing
