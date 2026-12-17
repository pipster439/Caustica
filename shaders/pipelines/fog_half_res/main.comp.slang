// Half-resolution camera-segment fog and god-ray pass.
//
// Reconstructs the primary camera ray for each half-resolution texel, reads the primary depth and
// normal guides to find the camera-to-scene distance and surface orientation, and evaluates the
// same height fog, cave dust, roof shelter, lightning, and shadow-traced shaft model as the
// full-resolution raygen path. Shadow rays use inline RayQuery with the terrain
// cutout/translucent/water contract of the world any-hit shader so foliage, tinted glass, and water
// behave identically. Output stores pre-exposed ACEScg fog+shaft radiance with fog transmittance in
// alpha, plus the representative linear scene distance and normal used by the full-resolution
// depth- and normal-aware bilateral upsample.
import world_common;
import world_core;
import bindings;
import math;
import sky;
import weather;
import godrays;

static const uint FOG_CULL_SECONDARY = 0x05u;
static const uint FOG_CULL_SECONDARY_NO_SELF = 0x01u;
static const float FOG_ALPHA_CUTOFF = 0.5;
static const float FOG_TRANSLUCENT_NEUTRAL_EXTINCTION = 0.15;

// Per-frame sky state shared with the out-of-line fog and shaft helpers so those calls do not copy
// the frame push or celestial structs into thread-local function storage.
static SkyState fogPathSky;
static CelestialLight fogPathCelestialLight;

struct FogShadowVisibility {
    float3 transmittance;
    float waterHitT;
};

// Shadow visibility matching the world pipeline's shadow ray any-hit contract for terrain and LOD
// buckets. Entity any-hit geometry is treated as an opaque blocker because entity textures are not
// bound to this pass; solid geometry is flagged opaque and committed by RayQuery itself.
[noinline]
FogShadowVisibility fogShadowVisibility(float3 origin, float3 dir, float tmax, bool excludeSelf) {
    FogShadowVisibility result;
    result.transmittance = float3(1.0);
    result.waterHitT = -1.0;
    RayDesc ray;
    ray.Origin = origin;
    ray.TMin = RAY_TMIN;
    ray.Direction = dir;
    ray.TMax = tmax;
    RayQuery<RAY_FLAG_NONE> query;
    query.TraceRayInline(topLevelAS, RAY_FLAG_NONE,
            excludeSelf ? FOG_CULL_SECONDARY_NO_SELF : FOG_CULL_SECONDARY, ray);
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
                    - FOG_TRANSLUCENT_NEUTRAL_EXTINCTION);
            continue;
        }
        ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
        float2 uv = bary.x * uvs[3u * tri + 0u] + bary.y * uvs[3u * tri + 1u]
                + bary.z * uvs[3u * tri + 2u];
        uint atlasW, atlasH;
        blockAlbedoAtlas.GetDimensions(atlasW, atlasH);
        float2 atlasSize = float2(atlasW, atlasH);
        float2 texelCenterUv = (floor(uv * atlasSize) + 0.5) / atlasSize;
        if (blockAlbedoAtlas.SampleLevel(texelCenterUv, 0.0).a < FOG_ALPHA_CUTOFF) {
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

public struct FogRayQueryShadowTracer : IWeatherShadowTracer {
    public VisibilityResult traceWeatherShadow(float3 origin, float3 dir, float tmax, bool excludeSelf) {
        FogShadowVisibility vis = fogShadowVisibility(origin, dir, tmax, excludeSelf);
        VisibilityResult result;
        result.transmittance = vis.transmittance;
        result.waterHitT = vis.waterHitT;
        return result;
    }
};

// Picks a representative depth and normal inside the 2x2 full-resolution block. When at least half
// of the block is sky, preserve sky so canopy leaf borders retain a balanced sky/foreground mix for
// half-resolution upsampling; otherwise pick the nearest solid surface (largest reversed-Z depth).
float representativeSceneDistanceAndNormal(uint2 halfPix, uint2 renderDims, float3 camOrigin,
                                            float3 camDir, out float3 sceneNormal) {
    sceneNormal = float3(0.0);
    int2 renderMax = int2(int(renderDims.x) - 1, int(renderDims.y) - 1);
    int2 fullBase = int2(halfPix * 2u);
    float nearestDepth = 1.0e-6;
    int2 nearestPixel = int2(-1, -1);
    int skyCount = 0;
    for (int dy = 0; dy < 2; dy++) {
        for (int dx = 0; dx < 2; dx++) {
            int2 fpix = min(fullBase + int2(dx, dy), renderMax);
            float depth = gDepth[fpix];
            if (depth <= 1.0e-6) {
                skyCount++;
            } else if (depth > nearestDepth) {
                nearestDepth = depth;
                nearestPixel = fpix;
            }
        }
    }
    if (nearestPixel.x < 0 || skyCount >= 2) {
        return 10000.0;
    }
    float2 fuv = (float2(nearestPixel) + 0.5) / float2(renderDims);
    float2 fndc = (fuv + worldPush.jitter / float2(renderDims)) * 2.0 - 1.0;
    float4 h = mul(worldPush.invViewProj, float4(fndc, nearestDepth, 1.0));
    if (abs(h.w) <= 1.0e-8) {
        return 10000.0;
    }
    float3 hitPos = h.xyz / h.w + worldPush.camOffset;
    float dist = max(dot(hitPos - camOrigin, camDir), 0.0);
    if (!isfinite(dist)) {
        return 10000.0;
    }
    float3 n = gNormal[nearestPixel].xyz;
    float nLen2 = dot(n, n);
    if (nLen2 > 1.0e-10) {
        sceneNormal = n * rsqrt(nLen2);
    }
    return dist;
}

// Keep the fog march and shadow-traced shaft loop out of the entry point so the compute kernel
// stays register-light and compiles quickly. Each helper reads WorldPush through BDA instead of
// referencing module-level static WorldPush across the noinline boundary.
[noinline]
WeatherFogSample fogHalfResMarch(float3 ro, float3 rd, float tMin, float tMax, bool allowShafts,
                                 int quality, uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    FogRayQueryShadowTracer tracer;
    return weatherMarchFogWithQualityAt(ro, rd, tMin, tMax, push, fogPathSky,
            fogPathCelestialLight, allowShafts, skyViewLut, pc.dynamicLightAddr,
            cloudTransmittanceMap, quality, jitterPixel, tracer);
}

[noinline]
float3 fogHalfResShafts(float3 ro, float3 rd, float tMin, float tMax, bool allowShafts, int quality,
                        uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    FogRayQueryShadowTracer tracer;
    return weatherGodRayShaftsImplAt(ro, rd, tMin, tMax, push, fogPathSky, fogPathCelestialLight,
            allowShafts, quality, cloudTransmittanceMap, jitterPixel, tracer);
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 groupId : SV_GroupID, uint3 lane : SV_GroupThreadID) {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    weatherLocalLightBuffers.lightBufAddr = pc.lightBufAddr;
    weatherLocalLightBuffers.lightGridCellAddr = pc.lightGridCellAddr;
    weatherLocalLightBuffers.lightGridSpanAddr = pc.lightGridSpanAddr;
    weatherLocalLightBuffers.lightLocalAliasAddr = pc.lightLocalAliasAddr;
    uint renderW, renderH, halfW, halfH;
    gDepth.GetDimensions(renderW, renderH);
    fogHalfRes.GetDimensions(halfW, halfH);
    uint2 halfPix = groupId.xy * uint2(8u, 8u) + lane.xy;
    if (halfPix.x >= halfW || halfPix.y >= halfH) {
        return;
    }
    uint2 renderDims = uint2(renderW, renderH);
    float2 uv = (float2(halfPix) + 0.5) / float2(halfW, halfH);
    float2 jndc = (uv + worldPush.jitter / float2(renderDims)) * 2.0 - 1.0;
    float3 camOrigin = primaryRayOrigin(jndc);
    float3 camDir = primaryRayDir(jndc);
    float rayConeSpread = primaryRayConeSpread(jndc, float2(renderDims), camDir);
    float3 sceneNormal;
    float tScene = representativeSceneDistanceAndNormal(halfPix, renderDims, camOrigin, camDir,
            sceneNormal);

    fogPathSky = skyState(worldPush);
    fogPathCelestialLight = dominantCelestialLight(fogPathSky, transmittanceLut);

    int halfQuality = weatherFogHalfResQuality(worldPush);
    int fogQuality = clamp(int(worldPush.weatherFogExtra.x), 0, 2);
    int godQuality = clamp(int(worldPush.weatherGodRays.y), 0, 2);
    int effectiveFogQuality = halfQuality == 0 ? max(0, fogQuality - 1) : fogQuality;
    int effectiveGodQuality = halfQuality == 0 ? max(0, godQuality - 1) : godQuality;
    bool allowShafts = rayConeSpread < 0.25;

    float3 fogRadianceAces = float3(0.0);
    float fogTransmittance = 1.0;
    bool cloudsOn = weatherCloudsEnabled(worldPush);
    float cloudEntry = cloudsOn
            ? weatherNearestCloudEntryDistance(camOrigin, camDir, tScene, worldPush)
            : tScene;
    if (weatherAnyFogEnabled(worldPush)) {
        // Integrate foreground fog up to the cloud base (without clamping to weatherFog.w) so the
        // closed-form analytic tail seamlessly bridges fogMaxDistance up to grazing low cloud bases.
        WeatherFogSample fog = fogHalfResMarch(camOrigin, camDir, 0.0, cloudEntry,
                allowShafts, effectiveFogQuality, halfPix);
        float3 shafts = fogHalfResShafts(camOrigin, camDir, 0.0, cloudEntry,
                allowShafts, effectiveGodQuality, halfPix);
        fogRadianceAces = bt709ToAcesCg(fog.color + shafts);
        fogTransmittance = fog.transmittance;
    }
    WeatherMediaAces merged;
    if (cloudsOn) {
        WeatherMediaSample clouds = weatherCompositeSegmentCloudOnlyAt(camOrigin, camDir, tScene,
                worldPush, fogPathSky, fogPathCelestialLight, rayConeSpread, skyViewLut,
                pc.dynamicLightAddr, cloudTransmittanceMap, pc.worldPushAddr, halfPix);
        if (cloudEntry < tScene - 1.0e-3 && clouds.transmittance > 0.01) {
            WeatherFogSample backFog = weatherAnalyticFogSegment(camOrigin, camDir, cloudEntry,
                    tScene, worldPush, fogPathSky, fogPathCelestialLight, skyViewLut,
                    cloudTransmittanceMap);
            clouds.color += clouds.transmittance * backFog.color;
            clouds.transmittance *= backFog.transmittance;
        }
        merged = weatherMergeFogCloudsAces(fogRadianceAces, fogTransmittance, clouds,
                camOrigin, worldPush);
    } else {
        merged.color = fogRadianceAces;
        merged.transmittance = fogTransmittance;
    }
    float preExposure = max(worldPush.preExposure, 1.0e-6);
    float4 currentVal = float4(
            clamp(merged.color * preExposure, float3(0.0), float3(HALF_MAX)),
            saturate(merged.transmittance));
    float4 resolvedVal = currentVal;
    float resolvedAge = 1.0;

    // Reproject and accumulate half-res participating media across frames. All history reads are
    // strictly gated on a valid positive previous pre-exposure in sunUv.w (zero on reset/first
    // frame) so uninitialized VRAM never leaks NaNs, and exposure rescaling keeps radiance exact
    // across dark-to-bright auto-exposure transitions.
    float prevPreExp = worldPush.sunUv.w;
    if (isfinite(prevPreExp) && prevPreExp > 1.0e-7 && all(isfinite(worldPush.camDelta))) {
        float camMove = length(worldPush.camDelta);
        float expRatio = preExposure / prevPreExp;
        if (camMove <= 4.0 && isfinite(expRatio) && expRatio >= 0.25 && expRatio <= 4.0) {
            bool curSky = dot(sceneNormal, sceneNormal) <= 1.0e-8 || tScene >= 9000.0;
            float3 reprojRelPrev;
            float expectedPrevT = tScene;
            if (curSky) {
                reprojRelPrev = camDir * 1.0e6 + worldPush.camDelta;
            } else {
                float3 hitWorld = camOrigin + camDir * tScene;
                reprojRelPrev = (hitWorld - worldPush.camOffset) + worldPush.camDelta;
                expectedPrevT = length(hitWorld - (camOrigin - worldPush.camDelta));
            }
            float4 prevClip = mul(worldPush.prevViewProj, float4(reprojRelPrev, 1.0));
            if (prevClip.w > 1.0e-5) {
                float2 prevNdc = prevClip.xy / prevClip.w;
                float2 motionUv = (prevNdc - jndc) * 0.5;
                float2 prevUv = uv + motionUv;
                if (all(isfinite(prevUv))
                        && prevUv.x >= 0.0 && prevUv.x <= 1.0
                        && prevUv.y >= 0.0 && prevUv.y <= 1.0) {
                    float2 halfDims = float2(halfW, halfH);
                    float2 prevCoord = prevUv * halfDims - 0.5;
                    int2 base = int2(floor(prevCoord));
                    float2 f = prevCoord - float2(base);
                    int2 maxCoord = int2(int(halfW) - 1, int(halfH) - 1);

                    float4 histAccum = float4(0.0);
                    float ageAccum = 0.0;
                    float wSum = 0.0;
                    [unroll]
                    for (int dy = 0; dy <= 1; dy++) {
                        [unroll]
                        for (int dx = 0; dx <= 1; dx++) {
                            int2 tap = clamp(base + int2(dx, dy), int2(0), maxCoord);
                            float bw = (dx == 0 ? (1.0 - f.x) : f.x)
                                    * (dy == 0 ? (1.0 - f.y) : f.y);
                            if (bw <= 1.0e-5) {
                                continue;
                            }
                            float4 prevNormAge = fogHalfResHistoryNormal[tap];
                            float prevT = fogHalfResHistoryDepth[tap];
                            bool prevSky = dot(prevNormAge.xyz, prevNormAge.xyz) <= 1.0e-8
                                    || prevT >= 9000.0;
                            if (curSky != prevSky) {
                                continue;
                            }
                            float depthW = 1.0;
                            if (!curSky) {
                                float depthDiff = abs(prevT - expectedPrevT);
                                float maxDiff = max(0.15 * min(expectedPrevT, prevT), 1.5);
                                if (depthDiff > maxDiff) {
                                    continue;
                                }
                                depthW = exp(-depthDiff / max(0.06 * min(expectedPrevT, prevT), 0.6));
                            }
                            float4 hCol = fogHalfResHistory[tap];
                            if (!all(isfinite(hCol)) || !isfinite(prevNormAge.w)) {
                                continue;
                            }
                            float w = bw * depthW;
                            histAccum += hCol * w;
                            ageAccum += max(prevNormAge.w, 1.0) * w;
                            wSum += w;
                        }
                    }
                    if (wSum > 1.0e-4) {
                        float4 histVal = histAccum / wSum;
                        float prevAge = ageAccum / wSum;
                        histVal.rgb = clamp(histVal.rgb * expRatio, float3(0.0), float3(HALF_MAX));
                        histVal.a = saturate(histVal.a);

                        float velTexels = length(motionUv * halfDims);
                        float rotCap = lerp(10.0, 2.0, smoothstep(0.5, 10.0, velTexels));
                        float moveCap = lerp(10.0, 3.0, smoothstep(0.05, 0.35, camMove));
                        float transDiff = abs(histVal.a - currentVal.a);
                        float transCap = lerp(10.0, 2.5, smoothstep(0.08, 0.35, transDiff));
                        float expShift = abs(log2(expRatio));
                        float expCap = lerp(10.0, 2.5, smoothstep(0.15, 1.0, expShift));
                        float maxAge = min(min(rotCap, moveCap), min(transCap, expCap));

                        resolvedAge = min(prevAge + 1.0, maxAge);
                        float alpha = clamp(1.0 / max(resolvedAge, 1.0), 0.10, 1.0);
                        resolvedVal = lerp(histVal, currentVal, alpha);
                        resolvedVal.rgb = clamp(resolvedVal.rgb, float3(0.0), float3(HALF_MAX));
                        resolvedVal.a = saturate(resolvedVal.a);
                    }
                }
            }
        }
    }
    fogHalfRes[halfPix] = resolvedVal;
    fogHalfResDepth[halfPix] = tScene;
    fogHalfResNormal[halfPix] = float4(sceneNormal, resolvedAge);
}
