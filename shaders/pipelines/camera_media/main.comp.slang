// Render-resolution camera-segment participating media compute pass.
//
// Evaluates camera-segment height fog, cave dust, mist, local light cones, shadow-traced light
// shafts, and volumetric cloud decks outside the ray-tracing pipeline. When half-resolution fog
// is active, full-resolution pixels bilaterally upsample fogHalfRes by depth and normal and fall
// back to an inline full-resolution fog/shaft march only on silhouette discontinuities; when
// half-resolution fog is disabled, the full-resolution fog/cloud/shaft integration runs directly
// here using inline RayQuery shadows matching the world any-hit contract. Output stores
// pre-exposed ACEScg radiance in rgb and combined transmittance in a, read once per pixel by
// indirect.rgen for primary and dielectric-prefix segments.
import world_common;
import world_core;
import bindings;
import math;
import medium;
import segment;
import sky;
import weather;
import godrays;

static const uint MEDIA_CULL_SECONDARY = 0x05u;
static const uint MEDIA_CULL_SECONDARY_NO_SELF = 0x01u;
static const float MEDIA_ALPHA_CUTOFF = 0.5;
static const float MEDIA_TRANSLUCENT_NEUTRAL_EXTINCTION = 0.15;

// Per-frame sky state shared with the out-of-line media helpers so calls do not copy large
// structs into thread-local function storage.
static SkyState mediaPathSky;
static CelestialLight mediaPathCelestialLight;

struct MediaShadowVisibility {
    float3 transmittance;
    float waterHitT;
};

// Shadow visibility matching the world pipeline's shadow ray any-hit contract for terrain and LOD
// buckets. Entity any-hit geometry is treated as an opaque blocker because entity textures are not
// bound to this pass; solid geometry is flagged opaque and committed by RayQuery itself.
MediaShadowVisibility mediaShadowVisibility(float3 origin, float3 dir, float tmax, bool excludeSelf) {
    MediaShadowVisibility result;
    result.transmittance = float3(1.0);
    result.waterHitT = -1.0;
    RayDesc ray;
    ray.Origin = origin;
    ray.TMin = RAY_TMIN;
    ray.Direction = dir;
    ray.TMax = tmax;
    RayQuery<RAY_FLAG_NONE> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE,
            excludeSelf ? MEDIA_CULL_SECONDARY_NO_SELF : MEDIA_CULL_SECONDARY, ray);
    [loop]
    while (query.Proceed()) {
        if (query.CandidateType() != CANDIDATE_NON_OPAQUE_TRIANGLE) {
            continue;
        }
        uint pid = query.CandidatePrimitiveIndex();
        float2 attribs = query.CandidateTriangleBarycentrics();
        float3 bary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        uint instanceID = query.CandidateInstanceID();
        if ((instanceID & (ENTITY_BIT | PARTICLE_BIT)) != 0u) {
            result.transmittance = float3(0.0);
            return result;
        }
        if ((instanceID & LOD_BIT) != 0u) {
            if (pc.terrainLodAddr == 0) {
                continue;
            }
            uint lodBucket = query.CandidateGeometryIndex();
            if (lodBucket == BUCKET_WATER) {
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
                    - MEDIA_TRANSLUCENT_NEUTRAL_EXTINCTION);
            continue;
        }
        ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
        float2 uv = bary.x * uvs[3u * tri + 0u] + bary.y * uvs[3u * tri + 1u]
                + bary.z * uvs[3u * tri + 2u];
        uint atlasW, atlasH;
        blockAlbedoAtlas.GetDimensions(atlasW, atlasH);
        float2 atlasSize = float2(atlasW, atlasH);
        float2 texelCenterUv = (floor(uv * atlasSize) + 0.5) / atlasSize;
        if (blockAlbedoAtlas.SampleLevel(texelCenterUv, 0.0).a < MEDIA_ALPHA_CUTOFF) {
            continue;
        }
        result.transmittance = float3(0.0);
        return result;
    }
    if (query.CommittedStatus() != COMMITTED_NOTHING) {
        result.transmittance = float3(0.0);
    }
    return result;
}

public struct MediaRayQueryShadowTracer : IWeatherShadowTracer {
    public VisibilityResult traceWeatherShadow(float3 origin, float3 dir, float tmax, bool excludeSelf) {
        MediaShadowVisibility vis = mediaShadowVisibility(origin, dir, tmax, excludeSelf);
        VisibilityResult result;
        result.transmittance = vis.transmittance;
        result.waterHitT = vis.waterHitT;
        return result;
    }
};

// Depth- and sky-aware bilateral upsample of the half-resolution camera fog/god-ray buffer.
// Participating media depends on ray segment length and sky/geometry separation rather than endpoint
// surface normals, so normal-mapped foliage and bark reuse half-resolution fog without falling back
// to full-resolution RayQuery traversal except across genuine large depth discontinuities.
WeatherMediaAces sampleHalfResFogMedia(uint2 pix, uint2 renderDims, float tFull, out bool valid) {
    WeatherMediaAces result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    valid = false;
    uint halfW, halfH;
    fogHalfRes.GetDimensions(halfW, halfH);
    if (renderDims.x == 0u || renderDims.y == 0u || halfW == 0u || halfH == 0u) {
        return result;
    }
    float3 fullN = gNormal[pix].xyz;
    bool fullSky = dot(fullN, fullN) <= 1.0e-8;
    float2 uv = (float2(pix) + 0.5) / float2(renderDims);
    float2 hcoord = uv * float2(halfW, halfH) - 0.5;
    int halfQuality = weatherFogHalfResQuality(worldPush);
    int2 maxCoord = int2(int(halfW) - 1, int(halfH) - 1);
    float4 accum = float4(0.0);
    float weightSum = 0.0;
    float4 closestSample = float4(0.0);
    float closestDiff = 1.0e30;
    float closestT = 0.0;
    if (halfQuality >= 2) {
        int2 center = int2(floor(hcoord + 0.5));
        [loop]
        for (int dy = -1; dy <= 1; dy++) {
            [loop]
            for (int dx = -1; dx <= 1; dx++) {
                int2 coord = clamp(center + int2(dx, dy), int2(0), maxCoord);
                float2 tc = float2(center) + float2(dx, dy);
                float2 dist = tc - hcoord;
                float bw = exp(-0.5 * dot(dist, dist) / (0.85 * 0.85));
                float3 halfN = fogHalfResNormal[coord].xyz;
                bool halfSky = dot(halfN, halfN) <= 1.0e-8;
                if (fullSky != halfSky) {
                    continue;
                }
                float tSample = fogHalfResDepth[coord];
                float diff = abs(tSample - tFull);
                float4 sampleVal = fogHalfRes[coord];
                if (diff < closestDiff) {
                    closestDiff = diff;
                    closestT = tSample;
                    closestSample = sampleVal;
                }
                float sigma = max(0.08 * max(min(tFull, tSample), 1.0), 1.0);
                float depthW = exp(-min(diff / sigma, 12.0));
                float w = bw * depthW;
                if (w > 1.0e-5) {
                    accum += sampleVal * w;
                    weightSum += w;
                }
            }
        }
    } else {
        int2 base = int2(floor(hcoord));
        float2 f = frac(hcoord);
        [loop]
        for (int dy = 0; dy <= 1; dy++) {
            [loop]
            for (int dx = 0; dx <= 1; dx++) {
                int2 coord = clamp(base + int2(dx, dy), int2(0), maxCoord);
                float bw = (dx == 0 ? 1.0 - f.x : f.x) * (dy == 0 ? 1.0 - f.y : f.y);
                if (bw <= 0.0) {
                    continue;
                }
                float3 halfN = fogHalfResNormal[coord].xyz;
                bool halfSky = dot(halfN, halfN) <= 1.0e-8;
                if (fullSky != halfSky) {
                    continue;
                }
                float tSample = fogHalfResDepth[coord];
                float diff = abs(tSample - tFull);
                float4 sampleVal = fogHalfRes[coord];
                if (diff < closestDiff) {
                    closestDiff = diff;
                    closestT = tSample;
                    closestSample = sampleVal;
                }
                float sigma = max(0.08 * max(min(tFull, tSample), 1.0), 1.0);
                float depthW = exp(-min(diff / sigma, 12.0));
                float w = bw * depthW;
                if (w > 1.0e-5) {
                    accum += sampleVal * w;
                    weightSum += w;
                }
            }
        }
    }
    float maxAcceptableDiff = max(0.25 * max(min(tFull, closestT), 1.0), 4.0);
    bool usedRingProbe = false;
    if (closestDiff > maxAcceptableDiff) {
        // Thin foliage pinholes against sky have no half-res sky texel in the immediate 2x2 block
        // because fog_half_res selects the nearest foreground depth. Probe a wider radius-2 ring
        // for a same-side half-res neighbor before falling back to full-resolution raymarching.
        int2 center = int2(floor(hcoord + 0.5));
        [loop]
        for (int k = 0; k < 8; ++k) {
            int2 off = k == 0 ? int2(2, 0) : (k == 1 ? int2(-2, 0)
                    : (k == 2 ? int2(0, 2) : (k == 3 ? int2(0, -2)
                    : (k == 4 ? int2(2, 2) : (k == 5 ? int2(-2, 2)
                    : (k == 6 ? int2(2, -2) : int2(-2, -2)))))));
            int2 coord = clamp(center + off, int2(0), maxCoord);
            float3 halfN = fogHalfResNormal[coord].xyz;
            bool halfSky = dot(halfN, halfN) <= 1.0e-8;
            if (fullSky != halfSky) {
                continue;
            }
            float tSample = fogHalfResDepth[coord];
            float diff = abs(tSample - tFull);
            float4 sampleVal = fogHalfRes[coord];
            if (diff < closestDiff) {
                closestDiff = diff;
                closestT = tSample;
                closestSample = sampleVal;
                usedRingProbe = true;
            }
        }
        maxAcceptableDiff = max(0.25 * max(min(tFull, closestT), 1.0), 4.0);
    }
    if (closestDiff <= maxAcceptableDiff) {
        float4 resolved = (!usedRingProbe && weightSum > 1.0e-5)
                ? (accum / weightSum) : closestSample;
        float preExposure = max(worldPush.preExposure, 1.0e-6);
        result.color = resolved.rgb / preExposure;
        result.transmittance = saturate(resolved.a);
        valid = true;
    }
    return result;
}

[noinline]
WeatherFogSample mediaMarchFog(float3 ro, float3 rd, float tMin, float tMax, bool allowShafts,
                               int quality, uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    MediaRayQueryShadowTracer tracer;
    return weatherMarchFogWithQualityAt(ro, rd, tMin, tMax, push, mediaPathSky,
            mediaPathCelestialLight, allowShafts, skyViewLut, pc.dynamicLightAddr,
            cloudTransmittanceMap, quality, jitterPixel, tracer);
}

[noinline]
float3 mediaGodRayShafts(float3 ro, float3 rd, float tMin, float tMax, bool allowShafts,
                         int qualityOverride, uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    MediaRayQueryShadowTracer tracer;
    return weatherGodRayShaftsImplAt(ro, rd, tMin, tMax, push, mediaPathSky,
            mediaPathCelestialLight, allowShafts, qualityOverride, cloudTransmittanceMap,
            jitterPixel, tracer);
}

[noinline]
WeatherMediaAces fullResFogFallback(float3 ro, float3 rd, float tMax, bool allowShafts,
                                    bool silhouetteFast, uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    int quality = silhouetteFast ? 0 : clamp(int(push.weatherFogExtra.x), 0, 2);
    WeatherFogSample fog = mediaMarchFog(ro, rd, 0.0, tMax, allowShafts, quality, jitterPixel);
    float3 shafts = mediaGodRayShafts(ro, rd, 0.0, tMax, allowShafts, silhouetteFast ? 0 : -1,
            jitterPixel);
    WeatherMediaAces result;
    result.color = bt709ToAcesCg(fog.color + shafts);
    result.transmittance = fog.transmittance;
    return result;
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint renderW, renderH;
    cameraMedia.GetDimensions(renderW, renderH);
    uint2 pix = tid.xy;
    if (pix.x >= renderW || pix.y >= renderH) {
        return;
    }
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    bool submerged = (worldPush.flags & 1u) != 0u;
    if (submerged || (!weatherCloudsEnabled(worldPush) && !weatherAnyFogEnabled(worldPush))) {
        cameraMedia[pix] = float4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    weatherLocalLightBuffers.lightBufAddr = pc.lightBufAddr;
    weatherLocalLightBuffers.lightGridCellAddr = pc.lightGridCellAddr;
    weatherLocalLightBuffers.lightGridSpanAddr = pc.lightGridSpanAddr;
    weatherLocalLightBuffers.lightLocalAliasAddr = pc.lightLocalAliasAddr;

    uint2 renderDims = uint2(renderW, renderH);
    float2 size = float2(renderDims);
    float2 uv = (float2(pix) + 0.5) / size;
    float2 jndc = (uv + worldPush.jitter / size) * 2.0 - 1.0;
    float3 camOrigin = primaryRayOrigin(jndc);
    float3 camDir = primaryRayDir(jndc);
    float rayConeSpread = primaryRayConeSpread(jndc, size, camDir);

    uint pixelIndex = pix.y * renderW + pix.x;
    PackedPathSegment packed = ConstPtr<PackedPathSegment>(pc.pathQueueAddr)[pixelIndex];
    bool hasPrefix = (packed.pathFlags & 15u) == 1u;
    float tScene = 10000.0;
    if (hasPrefix) {
        tScene = max(dot(packed.ro - camOrigin, camDir), 0.0);
    } else {
        float depth = gDepth[pix];
        if (depth > 1.0e-6) {
            float4 h = mul(worldPush.invViewProj, float4(jndc, depth, 1.0));
            if (abs(h.w) > 1.0e-8) {
                float3 hitPos = h.xyz / h.w + worldPush.camOffset;
                float dist = max(dot(hitPos - camOrigin, camDir), 0.0);
                if (isfinite(dist)) {
                    tScene = dist;
                }
            }
        }
    }
    if (tScene <= 0.0
            || (hasPrefix && tScene < 0.5
                    && (!weatherLowCloudsEnabled(worldPush)
                            || camOrigin.y < weatherLowCloudBaseY(worldPush) - 8.0))) {
        cameraMedia[pix] = float4(0.0, 0.0, 0.0, 1.0);
        return;
    }

    WeatherMediaAces merged;
    merged.color = float3(0.0);
    merged.transmittance = 1.0;
    bool halfResValid = false;
    if (weatherFogHalfResActive(worldPush)) {
        merged = sampleHalfResFogMedia(pix, renderDims, tScene, halfResValid);
    }
    if (!halfResValid) {
        mediaPathSky = skyState(worldPush);
        mediaPathCelestialLight = dominantCelestialLight(mediaPathSky, transmittanceLut);
        bool allowShafts = hasPrefix || rayConeSpread < 0.25;
        bool silhouetteFast = weatherFogHalfResActive(worldPush);

        WeatherMediaAces fog;
        fog.color = float3(0.0);
        fog.transmittance = 1.0;
        bool cloudsOn = weatherCloudsEnabled(worldPush);
        float cloudEntry = cloudsOn
                ? weatherNearestCloudEntryDistance(camOrigin, camDir, tScene, worldPush)
                : tScene;
        if (weatherAnyFogEnabled(worldPush)) {
            fog = fullResFogFallback(camOrigin, camDir, cloudEntry, allowShafts, silhouetteFast, pix);
        }
        if (cloudsOn) {
            WeatherMediaSample clouds = silhouetteFast
                    ? weatherCompositeSegmentCloudOnlyFastAt(camOrigin, camDir, tScene,
                            worldPush, mediaPathSky, mediaPathCelestialLight, rayConeSpread,
                            skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap,
                            pc.worldPushAddr, pix)
                    : weatherCompositeSegmentCloudOnlyAt(camOrigin, camDir, tScene,
                            worldPush, mediaPathSky, mediaPathCelestialLight, rayConeSpread,
                            skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap,
                            pc.worldPushAddr, pix);
            if (cloudEntry < tScene - 1.0e-3 && clouds.transmittance > 0.01) {
                WeatherFogSample backFog = weatherAnalyticFogSegment(camOrigin, camDir, cloudEntry,
                        tScene, worldPush, mediaPathSky, mediaPathCelestialLight, skyViewLut,
                        cloudTransmittanceMap);
                clouds.color += clouds.transmittance * backFog.color;
                clouds.transmittance *= backFog.transmittance;
            }
            merged = weatherMergeFogCloudsAces(fog.color, fog.transmittance, clouds,
                    camOrigin, worldPush);
        } else {
            merged = fog;
        }
    }

    float preExposure = max(worldPush.preExposure, 1.0e-6);
    cameraMedia[pix] = float4(
            clamp(merged.color * preExposure, float3(0.0), float3(HALF_MAX)),
            saturate(merged.transmittance));
}
