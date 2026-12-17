// Primary/guide pass of the wavefront renderer.
//
// Traces one camera radiance ray, captures DLSS-RR guides, and writes one or two resumable
// continuations per pixel. At the first eligible dielectric it queues both post-interface branches and
// stops; every later radiance trace belongs to Pass B. Deterministic guide probes may continue through
// refraction, but Pass A does no NEE, RIS, SSS, or BSDF sampling.
//
// Perspective setup: invViewProj = inverse(proj * viewRot) maps clip to camera-relative world. Primary
// rays are reconstructed from two unprojected points (near and far plane) rather than assuming the eye
// is at the origin, because Minecraft bakes view bobbing into the projection, so the effective eye comes
// from the matrix. camOffset shifts camera-relative space into the terrain's rebased coordinates. Depth
// is reversed-Z (near=1, far=0).
//
// Pass A deliberately uses ordinary TraceRay. Its short, visually coherent direct/interface walk is
// latency-sensitive and does not amortize an SER reorder barrier.
import world_common;
import world_core;
import bindings;
import math;
import rng;
import medium;
import segment;
import water;
import trace;
import guides;
import rain;

// Primary dielectric interface emission consumed by Pass A and handed to Pass B through outImage's
// rgba16f scratch slot (Pass B reads it before overwriting outImage with the final pixel radiance).
public static float3 gv_primaryInterfaceEmission = float3(0.0, 0.0, 0.0);
// When an air primary camera ray misses geometry, Pass A preserves the evaluated sky.rmiss radiance
// directly in outImage so Pass B can composite cameraMedia without tracing the same sky ray again.
public static bool gv_primarySkyMiss = false;
public static float3 gv_primarySkyRadiance = float3(0.0, 0.0, 0.0);
// True when bounce 0 reached an eligible near opaque surface for the dedicated ReSTIR GI pass.
public static bool gv_primaryGiEligible = false;
// Cached air primary opaque hit handed to Pass B via PackedPathSegment + guide images so Pass B
// does not re-trace bounce 0 or re-run rain wetness.
public static bool gv_primaryOpaqueCached = false;
public static float3 gv_primaryHitPos = float3(0.0, 0.0, 0.0);
public static float3 gv_primaryF0 = float3(0.04, 0.04, 0.04);
public static float3 gv_primaryAlbedo = float3(0.0, 0.0, 0.0);
public static float gv_primaryEmission = 0.0;
public static float gv_primarySss = 0.0;
public static float gv_primaryHitT = 0.0;
public static bool gv_primaryFarLod = false;
public static bool gv_primaryEmitterInList = false;

// Pass A only needs the primary hit for guides. Closest-hit leaves the raw material in the payload;
// this stage applies the wet response exactly once after it knows the hit position and can cast the
// upward sky-visibility ray.
void tracePrimaryRadiance(uint cullMask, float3 ro, float tmin, float3 rd, float tmax,
                          bool showCelestial, float rayConeWidth, float rayConeSpread,
                          bool underwater) {
    payload = makeRadiancePayload(showCelestial ? PAYLOAD_SHOW_CELESTIAL : 0u,
            packHalf2(float2(rayConeWidth, rayConeSpread)), underwater);
    TraceRay(topLevelAS, RAY_FLAG_NONE, cullMask,
            SBT_RADIANCE, SBT_STRIDE_BUCKET, MISS_RADIANCE,
            makeRay(ro, tmin, rd, tmax), payload);
}

public PathSegment tracePrimary(PathSegment seg,
                                DevicePtr<PackedPathSegment> queue,
                                uint splitRecord,
                                out uint nextRecord) {
    float3 ro = seg.ro;
    float3 rd = seg.rd;
    float3 throughput = seg.throughput;
    MediumStack medium = seg.medium;
    float rayConeWidth = seg.rayConeWidth;
    float rayConeSpread = max(seg.rayConeSpread, RAY_CONE_MIN_SPREAD);
    uint seed = seg.seed;
    bool showCelestial = seg.showCelestial;
    bool waterWaves = (worldPush.flags & 16u) != 0u;
    nextRecord = PATH_NO_NEXT;

    {
        int bounce = seg.bounce;
        PathSegment terminal = makePathSegment(ro, rd, throughput, medium,
                                               rayConeWidth, rayConeSpread, seed, bounce,
                                               showCelestial);
        tracePrimaryRadiance(CULL_PRIMARY, ro, 1.0e-4, rd, 10000.0,
                             showCelestial, rayConeWidth, rayConeSpread,
                             medium.current.water);

        if (payload.hitT < 0.0) {
            if (bounce == 0) {
                gv_normal = float3(0.0, 0.0, 0.0);
                gv_albedo = SKY_DIFF_ALBEDO;
                gv_emissive = false;
                gv_rough = 1.0;
                gv_hitCamRel = rd * 1.0e6;
                gv_motionUseRefracted = false;
                gv_isSky = true;
                gv_motionObjDisp = float3(0.0, 0.0, 0.0);
                gv_spec = makeSpecSurface(gv_hitCamRel, gv_normal, 1.0, SKY_SPEC_ALBEDO);
                if (!medium.current.water) {
                    gv_primarySkyMiss = true;
                    gv_primarySkyRadiance = payloadSky();
                }
            }
            return terminal;
        }

        float3 n = payloadNormal();
        float3 hitPos = ro + rd * payload.hitT;
        uint material = payloadMaterial();
        RainState primaryRain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
        float primarySkyExposure = 1.0;
        if (rainExposureActive(primaryRain)) {
            primarySkyExposure = rainSkyExposureFromPosition(hitPos);
        }
        if (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC) {
            float rough = material == MATERIAL_PARTICLE
                    ? 1.0 : clamp(payloadRoughness(), 0.0, 1.0);
            bool exactSpecular = material == MATERIAL_OPAQUE && isDeltaAlpha(rough);
            rough = exactSpecular ? 0.0 : rough;
            float metal = material == MATERIAL_PARTICLE
                    ? 0.0 : clamp(payloadMetalness(), 0.0, 1.0);
            float3 hitAlbedo = payloadAlbedo();
            float3 hitF0 = float3(payload.f0);
            float3 rawGeometricNormal = float3(n.x, rainPayloadGeometricNormalY(payload), n.z);
            float3 geometricNormal = dot(rawGeometricNormal, rawGeometricNormal) > 1.0e-6
                    ? normalize(rawGeometricNormal) : n;
            RainSurface rainSurface;
            rainSurface.albedo = hitAlbedo;
            rainSurface.f0 = hitF0;
            rainSurface.roughness = rough;
            rainSurface.metalness = metal;
            rainSurface.normal = n;
            rainSurface.previousNormal = n;
            rainSurface.wetness = 0.0;
            rainSurface.puddle = 0.0;
            rainSurface.snow = 0.0;
            if (material == MATERIAL_OPAQUE && !medium.current.water
                    && rainSurfaceResponseActive(primaryRain)) {
                float rippleFootprint = clamp(
                        (rayConeWidth + payload.hitT * rayConeSpread) / max(abs(rd.y), 0.20),
                        0.0, 0.5);
                rainSurface = rainApplySurfaceWetness(primaryRain, material, hitAlbedo, hitF0, rough,
                        metal, n, rawGeometricNormal, hitPos, primarySkyExposure,
                        rainPayloadPorosity(payload), bounce == 0, rippleFootprint);
            }
            float3 diffAlb = material == MATERIAL_PARTICLE
                    ? rainSurface.albedo : rainSurface.albedo * (1.0 - rainSurface.metalness);
            if (bounce == 0) {
                gv_normal = rainSurface.normal;
                gv_hitCamRel = hitPos - worldPush.camOffset;
                gv_motionUseRefracted = false;
                gv_isSky = false;
                gv_motionObjDisp = payload.motionPrev;
                gv_emissive = payloadEmission() > 0.0;
                if (material == MATERIAL_PARTICLE) {
                    gv_albedo = hitAlbedo;
                    gv_rough = 1.0;
                    gv_spec = makeSpecSurface(gv_hitCamRel, rainSurface.normal, 1.0,
                                              float3(0.0, 0.0, 0.0));
                } else {
                    float3 v = -rd;
                    gv_albedo = diffAlb;
                    bool exactSpecular = isDeltaAlpha(rainSurface.roughness);
                    float guideRoughness = exactSpecular ? 0.0 : rainSurface.roughness;
                    gv_rough = guideRoughness;
                    gv_spec = makeSpecSurface(gv_hitCamRel, rainSurface.normal,
                            rainSurface.previousNormal, geometricNormal,
                            float3(payload.motionPrev), guideRoughness,
                            rrSpecularAlbedo(rainSurface.f0, guideRoughness,
                                    dot(rainSurface.normal, v)));
                    if (material == MATERIAL_OPAQUE
                            && luminance(diffAlb) > 1.0e-4 && !exactSpecular) {
                        gv_primaryGiEligible = true;
                    }
                    if (material == MATERIAL_OPAQUE && !medium.current.water) {
                        gv_primaryOpaqueCached = true;
                        gv_primaryHitPos = hitPos;
                        gv_primaryF0 = rainSurface.f0;
                        gv_primaryAlbedo = rainSurface.albedo;
                        gv_primaryEmission = payloadEmission();
                        gv_primarySss = payloadSss();
                        gv_primaryHitT = payload.hitT;
                        gv_primaryFarLod = payloadFarLod();
                        gv_primaryEmitterInList = payloadEmitterInList();
                    }
                }
            }

            return terminal;
        }

        // This hit is consumed in pass A, so carry its travelled-medium absorption and cone growth into
        // the record for the next trace. The terminal hit above is deliberately not consumed here.
        if (any(medium.current.extinction > 0.0)) {
            throughput *= exp(-medium.current.extinction * payload.hitT);
        }
        rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0),
                           RAY_CONE_MIN_WIDTH);

        if ((worldPush.flags & WORLD_FLAG_DIELECTRIC_EMISSION) != 0u) {
            float dielectricEmission = payloadEmission();
            if (dielectricEmission > 0.0) {
                gv_primaryInterfaceEmission = clamp(throughput * payloadAlbedo() * dielectricEmission,
                        float3(0.0), float3(HALF_MAX));
            }
        }

        bool isWater = material == MATERIAL_WATER;
        bool entering = payloadDielectricEntering();
        float3 geometricNormal = n;
        float3 previousNormal = n;
        if (isWater && waterWaves) {
            float2 waterDomain = hitPos.xz + worldPush.waterAnchor.xy;
            float waterFootprint = rayConeWidth / max(abs(dot(-rd, geometricNormal)), 0.2);
            if (bounce == 0 && abs(geometricNormal.y) >= 0.5) {
                float2 currentGrad;
                float2 previousGrad;
                waterWaveGradTemporal(waterDomain, worldPush.waterParams.w,
                                      worldPush.waterAnchor.z, waterFootprint, currentGrad, previousGrad);
                float orientation = geometricNormal.y >= 0.0 ? 1.0 : -1.0;
                n = orientation * normalize(float3(-currentGrad.x, 1.0, -currentGrad.y));
                previousNormal = orientation
                        * normalize(float3(-previousGrad.x, 1.0, -previousGrad.y));
            } else {
                n = applyWaterWaves(geometricNormal, waterDomain,
                                    worldPush.waterParams.w, waterFootprint);
            }
            // At grazing waterline angles a wave slope can face away from the incoming ray; blend
            // smoothly back toward the macro plane so reflection stays on the incident side.
            float waveNdv = dot(-rd, n);
            if (waveNdv < 0.05) {
                float blend = saturate((0.05 - waveNdv) / max(dot(-rd, geometricNormal) - waveNdv, 1.0e-4));
                n = normalize(lerp(n, geometricNormal, blend));
            }
        }
        // Wave-tilted refraction blurs the transmitted image: widen only the transmitted ray's cone
        // so underwater texture LOD softens with the wave slope while the reflected lobe keeps its
        // sharp mirror cone.
        float refractedConeSpread = rayConeSpread;
        if (isWater && waterWaves && weatherUnderwaterGodRaysEnabled(worldPush)) {
            float blurScale = 0.35 + 0.20 * clamp(worldPush.weatherGodRays.y, 0.0, 2.0);
            refractedConeSpread = max(refractedConeSpread,
                    (0.015 + length(n - geometricNormal) * 0.55) * blurScale);
        }

        float transmission = clamp(payloadTransmission(), 0.0, 1.0);
        Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0),
                                              payloadAlbedo(), transmission);
        float etaI = medium.current.ior;
        float etaT = entering ? entered.ior : medium.outer.ior;
        // Rough dielectric interfaces sample a GGX microfacet normal from the material's linear
        // roughness; smooth materials keep the deterministic macro normal so delta glass/water
        // stays noise-free.
        float dielectricRoughness = 0.0;
        if ((worldPush.flags & WORLD_FLAG_DIELECTRIC_GGX) != 0u) {
            dielectricRoughness = clamp(payloadRoughness(), 0.0, 1.0);
        }
        float3 interfaceNormal = n;
        if (dielectricRoughness > DIELECTRIC_GGX_MIN_ALPHA) {
            interfaceNormal = sampleGGXVNDF(n, -rd, dielectricRoughness, seed);
        }
        float3 reflectedDir = reflect(rd, interfaceNormal);
        if (dot(reflectedDir, n) <= 0.0) {
            reflectedDir = reflect(rd, n);
        }
        if (dot(reflectedDir, geometricNormal) <= 0.0) {
            reflectedDir = normalize(reflectedDir
                    - geometricNormal * (dot(reflectedDir, geometricNormal) - 0.02));
        }
        float F = fresnelDielectric(clamp(dot(-rd, interfaceNormal), 0.0, 1.0), etaI, etaT);
        float3 transmittedDir = refract(rd, interfaceNormal, etaI / etaT);
        if (dot(transmittedDir, n) > 0.0) {
            // A tilted microfacet cannot refract through the macro plane; keep the ray on the
            // reflection branch rather than crossing the medium stack in the wrong direction.
            transmittedDir = float3(0.0);
        }
        float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

        if (bounce == 0) {
            bool interfaceEmissive = payloadEmission() > 0.0;
            float guideRoughness = dielectricRoughness > DIELECTRIC_GGX_MIN_ALPHA
                    ? dielectricRoughness : 0.0;
            gv_normal = n;
            gv_rough = guideRoughness;
            gv_albedo = float3(0.0, 0.0, 0.0);
            gv_emissive = interfaceEmissive;
            gv_hitCamRel = hitPos - worldPush.camOffset;
            gv_motionUseRefracted = false;
            gv_isSky = false;
            gv_motionObjDisp = isWater ? float3(0.0, 0.0, 0.0) : payload.motionPrev;
            gv_spec = makeSpecSurface(gv_hitCamRel, n, previousNormal, geometricNormal,
                                      isWater ? float3(0.0, 0.0, 0.0) : float3(payload.motionPrev),
                                      guideRoughness, float3(F, F, F));
            if (dot(transmittedDir, transmittedDir) > 0.0) {
                MediumStack guideMedium = medium;
                if (entering) {
                    mediumPush(guideMedium, entered);
                } else {
                    mediumPop(guideMedium);
                }
                resolveTransmissionGuide(hitPos, transmittedDir, geometricNormal,
                        guideMedium, transmitBias, rayConeWidth, rayConeSpread,
                        !isWater && entering
                                ? payloadAlbedo() : float3(1.0, 1.0, 1.0));
                gv_emissive = gv_emissive || interfaceEmissive;
            }
        }

        // Split once, write both post-interface continuations, and stop Pass A radiance traversal.
        // Pass B owns every radiance trace after this point.
        bool splitEligible = dot(transmittedDir, transmittedDir) > 0.0
                && F > 0.0 && F < 1.0;
        if (splitEligible) {
            MediumStack transmittedMedium = medium;
            if (entering) {
                mediumPush(transmittedMedium, entered);
            } else {
                mediumPop(transmittedMedium);
            }
            float3 deferredDir = normalize(transmittedDir);
            PathSegment deferred = makePathSegment(
                    offsetSurfaceOrigin(hitPos, geometricNormal, deferredDir, transmitBias),
                    deferredDir, throughput * (1.0 - F), transmittedMedium,
                    rayConeWidth, refractedConeSpread, seed, bounce + 1,
                    true);
            queue[splitRecord] = packPathSegment(deferred, PATH_NO_NEXT);
            nextRecord = splitRecord;
            PathSegment reflected = makePathSegment(
                    offsetSurfaceOrigin(hitPos, geometricNormal, reflectedDir, SURF_BIAS),
                    reflectedDir, throughput * F, medium,
                    rayConeWidth, rayConeSpread, seed ^ 0xa511e9b3u, bounce + 1,
                    true);
            return reflected;
        }

        bool hasTransmission = dot(transmittedDir, transmittedDir) > 0.0;
        PathSegment continuation;
        if (!hasTransmission || F >= 1.0) {
            continuation = makePathSegment(
                    offsetSurfaceOrigin(hitPos, geometricNormal, reflectedDir, SURF_BIAS),
                    reflectedDir, throughput * F, medium,
                    rayConeWidth, rayConeSpread, seed, bounce + 1,
                    true);
        } else {
            float3 deferredDir = normalize(transmittedDir);
            if (entering) {
                mediumPush(medium, entered);
            } else {
                mediumPop(medium);
            }
            continuation = makePathSegment(
                    offsetSurfaceOrigin(hitPos, geometricNormal, deferredDir, transmitBias),
                    deferredDir, throughput * (1.0 - F), medium,
                    rayConeWidth, refractedConeSpread, seed, bounce + 1,
                    true);
        }
        return continuation;
    }
}

[shader("raygeneration")]
void main() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    int2 pix = int2(dispatchIndex);
    float2 size = float2(dimensions);
    float2 uv = (float2(pix) + 0.5) / size;
    float2 jndc = (uv + worldPush.jitter / size) * 2.0 - 1.0;
    float4 nearH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 1.0, 1.0));
    float4 farH = mul(worldPush.invViewProj, float4(jndc.x, jndc.y, 0.0, 1.0));
    float3 nearP = nearH.xyz / nearH.w;
    float3 farP = farH.xyz / farH.w;
    float3 origin = primaryCameraEye();
    float3 dir = normalize(farP - nearP);
    float rayConeSpread = primaryRayConeSpread(jndc, size, dir);
    uint seed = (dispatchIndex.x * 1973u + dispatchIndex.y * 9277u + 26699u)
            ^ (worldPush.frameIndex * 2654435761u);
    MediumStack cameraMedium = makeMediumStack((worldPush.flags & 1u) != 0u
            ? makeDielectricMedium(true, WATER_IOR, worldPush.waterParams.xyz, 1.0)
            : airMedium());
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    uint baseRecordCount = dimensions.x * dimensions.y;
    uint splitRecord = baseRecordCount + pixelIndex;
    DevicePtr<PackedPathSegment> queue = DevicePtr<PackedPathSegment>(pc.pathQueueAddr);

    seed = pcg(seed);
    PathSegment current = makePathSegment(origin, dir, float3(1.0, 1.0, 1.0),
            cameraMedium, 0.0, rayConeSpread, seed, 0, true);
    uint nextRecord;
    gv_primaryInterfaceEmission = float3(0.0, 0.0, 0.0);
    gv_primarySkyMiss = false;
    gv_primarySkyRadiance = float3(0.0, 0.0, 0.0);
    gv_primaryGiEligible = false;
    gv_primaryOpaqueCached = false;
    gv_primaryHitPos = float3(0.0, 0.0, 0.0);
    gv_primaryF0 = float3(0.04, 0.04, 0.04);
    gv_primaryAlbedo = float3(0.0, 0.0, 0.0);
    gv_primaryEmission = 0.0;
    gv_primarySss = 0.0;
    gv_primaryHitT = 0.0;
    gv_primaryFarLod = false;
    gv_primaryEmitterInList = false;
    PathSegment terminal = tracePrimary(
            current, queue, splitRecord, nextRecord);
    PackedPathSegment packedTerminal = packPathSegment(terminal, nextRecord);
    if (gv_primaryGiEligible) {
        packedTerminal.pathFlags |= PATH_FLAG_PRIMARY_OPAQUE_GI_ELIGIBLE;
    }
    if (gv_primaryOpaqueCached && nextRecord == PATH_NO_NEXT) {
        packedTerminal.ro = gv_primaryHitPos;
        packedTerminal.throughput = packRgb9e5(gv_primaryF0);
        packedTerminal.currentExtinction = packHalf2(float2(gv_primarySss, gv_primaryHitT));
        packedTerminal.outerExtinction = packRgb9e5(gv_primaryAlbedo);
        packedTerminal.mediumIors = asuint(gv_primaryEmission);
        float hitConeWidth = max(terminal.rayConeWidth
                + max(terminal.rayConeSpread, RAY_CONE_MIN_SPREAD) * max(gv_primaryHitT, 0.0),
                RAY_CONE_MIN_WIDTH);
        packedTerminal.rayCone = packHalf2(float2(hitConeWidth, terminal.rayConeSpread));
        packedTerminal.pathFlags |= PATH_FLAG_PRIMARY_OPAQUE_CACHED;
        if (gv_primaryFarLod) {
            packedTerminal.pathFlags |= PATH_FLAG_PRIMARY_FAR_LOD;
        }
        if (gv_primaryEmitterInList) {
            packedTerminal.pathFlags |= PATH_FLAG_PRIMARY_EMITTER_IN_LIST;
        }
    }
    if (gv_primarySkyMiss) {
        packedTerminal.pathFlags |= PATH_FLAG_PRIMARY_SKY_MISS;
        float preExposure = max(worldPush.preExposure, 1.0e-6);
        outImage[dispatchIndex] = float4(
                clamp(gv_primarySkyRadiance * preExposure, float3(0.0), float3(HALF_MAX)), 1.0);
    } else {
        outImage[dispatchIndex] = float4(gv_primaryInterfaceEmission, 1.0);
    }
    queue[pixelIndex] = packedTerminal;

    writeGuides(pix, dir, jndc, size, rayConeSpread, cameraMedium.current.water);
}
