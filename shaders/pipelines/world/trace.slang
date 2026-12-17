// Ray dispatch: SBT/cull constants, payload construction, ordinary/reordered radiance, guide probes,
// and shadow visibility. Depends on core.

// receiver billboards only. The first-person camera owner uses 0x01 (secondary only).

import world_common;
import world_core;
import bindings;
import math;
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
    float3 origin = rebasedPosition + float3(0.0, RAIN_EXPOSURE_BIAS, 0.0);
    VisibilityResult sky = visibility(origin, float3(0.0, 1.0, 0.0),
            RAIN_EXPOSURE_MAX_DISTANCE, cullMask);
    // An upward probe that crosses a water surface means the receiver is submerged; neither rain
    // wetness nor snow accumulation applies under water.
    if (sky.waterHitT > 0.0) {
        return 0.0;
    }
    float centerVis = clamp(dot(sky.transmittance, float3(1.0 / 3.0)), 0.0, 1.0);
    float centerHmOpen;
    float hmWeight;
    float softHmOpen = rainRoofHeightmapSoftOpen(rebasedPosition, rain, centerHmOpen, hmWeight);
    float combinedVis = centerVis;
    if (hmWeight > 1.0e-4) {
        // Preserve ray-traced shelter from geometry omitted from MOTION_BLOCKING_NO_LEAVES
        // (leaves, entities when enabled) while applying the temporally stable height-adaptive
        // heightmap penumbra wherever the heightmap and vertical ray agree on solid roofs/ledges.
        float nonHeightmapShadow = max(0.0, centerHmOpen - centerVis);
        float softVis = softHmOpen * (1.0 - nonHeightmapShadow);
        combinedVis = lerp(centerVis, softVis, hmWeight);
    } else if (rain.roofHeightmapAddr == 0u) {
        // Deterministic 4-tap upward cone fallback when no roof heightmap is bound.
        static const float CONE_TAN = 0.14;
        float3 d0 = normalize(float3( CONE_TAN, 1.0,  0.0));
        float3 d1 = normalize(float3(-CONE_TAN, 1.0,  0.0));
        float3 d2 = normalize(float3( 0.0,      1.0,  CONE_TAN));
        float3 d3 = normalize(float3( 0.0,      1.0, -CONE_TAN));
        float coneSum = centerVis;
        coneSum += clamp(dot(visibility(origin, d0, RAIN_EXPOSURE_MAX_DISTANCE, cullMask).transmittance,
                float3(1.0 / 3.0)), 0.0, 1.0);
        coneSum += clamp(dot(visibility(origin, d1, RAIN_EXPOSURE_MAX_DISTANCE, cullMask).transmittance,
                float3(1.0 / 3.0)), 0.0, 1.0);
        coneSum += clamp(dot(visibility(origin, d2, RAIN_EXPOSURE_MAX_DISTANCE, cullMask).transmittance,
                float3(1.0 / 3.0)), 0.0, 1.0);
        coneSum += clamp(dot(visibility(origin, d3, RAIN_EXPOSURE_MAX_DISTANCE, cullMask).transmittance,
                float3(1.0 / 3.0)), 0.0, 1.0);
        combinedVis = coneSum * 0.2;
    }
    return clamp(lerp(1.0, combinedVis, clamp(rain.occlusion.w, 0.0, 1.0)), 0.0, 1.0);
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

static const float SHADOW_ALPHA_CUTOFF = 0.5;
static const float SHADOW_ENTITY_ALPHA_CUTOFF = 0.1;
static const float SHADOW_TRANSLUCENT_NEUTRAL_EXTINCTION = 0.15;

float shadowAlphaDitherThreshold(uint salt) {
    float2 p = float2(DispatchRaysIndex().xy)
            + float2(float(salt & 63u) * 3.0, float((salt >> 6u) & 63u) * 5.0);
    float base = frac(52.9829189 * frac(dot(p, float2(0.06711056, 0.00583715))));
    return frac(base + float((pc.frameIndex + salt) & 255u) * 0.61803398875);
}

public VisibilityResult visibility(float3 origin, float3 dir, float tmax) {
    return visibility(origin, dir, tmax, CULL_SECONDARY);
}

// Inline RayQuery shadow traversal matching any_hit.rahit's cutout, translucent Beer-Lambert,
// water-crossing, and entity alpha/dielectric contracts without creating an RT pipeline
// continuation split or spilling raygen state across every shadow call site.
[noinline]
public VisibilityResult visibility(float3 origin, float3 dir, float tmax, uint cullMask) {
    VisibilityResult result;
    result.transmittance = float3(1.0, 1.0, 1.0);
    result.waterHitT = -1.0;
    RayQuery<RAY_FLAG_NONE> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE, cullMask,
            makeRay(origin, RAY_TMIN, dir, tmax));
    [loop]
    while (query.Proceed()) {
        if (query.CandidateType() != CANDIDATE_NON_OPAQUE_TRIANGLE) {
            continue;
        }
        uint pid = query.CandidatePrimitiveIndex();
        float2 attribs = query.CandidateTriangleBarycentrics();
        float3 bary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        uint instanceID = query.CandidateInstanceID();
        uint instanceKind = instanceID & (ENTITY_BIT | PARTICLE_BIT);
        if (instanceKind != 0u) {
            EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[instanceID & IDX_MASK];
            pid += g.triBase[query.CandidateGeometryIndex()];
            ConstPtr<uint> indices = ConstPtr<uint>(g.idxAddr);
            ConstPtr<float2> uvs = ConstPtr<float2>(g.uvAddr);
            uint i0 = indices[3u * pid + 0u];
            uint i1 = indices[3u * pid + 1u];
            uint i2 = indices[3u * pid + 2u];
            float2 uv = bary.x * uvs[i0] + bary.y * uvs[i1] + bary.z * uvs[i2];
            Prim epr = ConstPtr<Prim>(g.primAddr)[pid];
            int texSlot = int(epr.tint.w + 0.5);
            float4 texel = entityAlbedoTex[NonUniformResourceIndex(texSlot)].SampleLevel(uv, 0.0);
            bool stochasticAlpha = false;
            MaterialHeader materialHeader = {};
            if (instanceKind == ENTITY_BIT) {
                materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[epr.materialId];
                stochasticAlpha = (materialHeader.features & MATERIAL_FEATURE_STOCHASTIC_ALPHA) != 0u;
            }
            if (stochasticAlpha) {
                uint salt = pid * 1664525u
                        ^ (instanceID & IDX_MASK) * 1013904223u
                        ^ asuint(query.CandidateTriangleRayT());
                if (shadowAlphaDitherThreshold(salt) >= clamp(texel.a, 0.0, 1.0)) {
                    continue;
                }
            } else if (texel.a < SHADOW_ENTITY_ALPHA_CUTOFF) {
                continue;
            }
            if (instanceKind == ENTITY_BIT && materialHeader.model == MATERIAL_DIELECTRIC) {
                float3 tint709 = lerp(float3(1.0),
                        srgbToLinear(texel.rgb) * srgbToLinear(epr.tint.rgb), texel.a);
                float3 tint = bt709ToAcesCg(tint709);
                result.transmittance *= tint * clamp(materialHeader.params.w, 0.0, 1.0);
                continue;
            }
            if (instanceKind == ENTITY_BIT && materialHeader.model == MATERIAL_WATER) {
                float tHit = query.CandidateTriangleRayT();
                result.waterHitT = result.waterHitT < 0.0 ? tHit : min(result.waterHitT, tHit);
                continue;
            }
            result.transmittance = float3(0.0, 0.0, 0.0);
            return result;
        }
        if ((instanceID & LOD_BIT) != 0u) {
            if (pc.terrainLodAddr == 0) {
                continue;
            }
            if (query.CandidateGeometryIndex() == BUCKET_WATER) {
                float tHit = query.CandidateTriangleRayT();
                result.waterHitT = result.waterHitT < 0.0 ? tHit : min(result.waterHitT, tHit);
            }
            continue;
        }
        Section sec = ConstPtr<Section>(pc.tableAddr)[instanceID];
        uint bucket = query.CandidateGeometryIndex();
        uint tri = pid + sec.triBase[bucket];
        if (bucket == BUCKET_WATER) {
            float tHit = query.CandidateTriangleRayT();
            result.waterHitT = result.waterHitT < 0.0 ? tHit : min(result.waterHitT, tHit);
            continue;
        }
        if (bucket == BUCKET_TRANSLUCENT) {
            TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[tri];
            MaterialHeader materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[pr.materialId];
            float3 avgColor = max(bt709ToAcesCg(
                    materialHeader.average.rgb * srgbToLinear(pr.tint.rgb)), float3(1.0e-3));
            float3 colorExtinction = max(-log(avgColor), float3(0.0, 0.0, 0.0));
            result.transmittance *= exp(-colorExtinction * materialHeader.average.a
                    - SHADOW_TRANSLUCENT_NEUTRAL_EXTINCTION);
            continue;
        }
        ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
        float2 uv = bary.x * uvs[3u * tri + 0u] + bary.y * uvs[3u * tri + 1u]
                + bary.z * uvs[3u * tri + 2u];
        uint atlasW, atlasH;
        blockAlbedoAtlas.GetDimensions(atlasW, atlasH);
        float2 atlasSize = float2(atlasW, atlasH);
        float2 texelCenterUv = (floor(uv * atlasSize) + 0.5) / atlasSize;
        if (blockAlbedoAtlas.SampleLevel(texelCenterUv, 0.0).a < SHADOW_ALPHA_CUTOFF) {
            continue;
        }
        result.transmittance = float3(0.0, 0.0, 0.0);
        return result;
    }
    if (query.CommittedStatus() != COMMITTED_NOTHING) {
        result.transmittance = float3(0.0, 0.0, 0.0);
    }
    return result;
}

// `valid` is false when the point projects behind the previous camera, where the perspective divide
// would otherwise manufacture an arbitrarily large NDC. Mirror images reach that case easily: a virtual
// image sits as far behind the reflector as the source is in front, so a reflection seen at a grazing
