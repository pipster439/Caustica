// Indirect pass of the wavefront renderer.
//
// Resumes the continuations the primary pass queued and runs the bounce loop: NEE toward the sun, RIS
// emitter lighting, thin-surface SSS, BSDF continuation and Russian roulette. It captures no guides and
// owns no motion vectors — guides and primary are deliberately absent from the include list
// below, so guide state cannot leak into this pass by accident.
//
// Lighting is iterative here rather than recursive from closest-hit, so maxRayRecursionDepth stays 1.
// At each surface vertex:
//   * NEE toward the sun — a single analytic directional light, gated by one hit-object visibility
//     query (TerminateOnFirstHit | SkipClosestHit). Lambertian BRDF = albedo/PI.
//   * a cosine-weighted Lambertian continuation ray (throughput *= albedo; the PI and cos cancel).
// Sky / ambient light needs no separate AO pass: continuation rays that escape land in world.rmiss,
// which returns sky radiance — so soft sky fill and contact AO both fall out of the path integral.
//
// Each frame emits a single SPP-averaged (still noisy) estimate; temporal convergence is the denoiser's
// job. With RR disabled the output is the raw noisy path trace — a reference view, not a converged
// image. Output is scene-linear ACEScg HDR (R16G16B16A16_SFLOAT); display mapping happens afterward.
//
// The build emits an ordinary TraceRay fallback and an optional EXT SER variant from this source.
import world_common;
import world_core;
import math;
import rng;
import medium;
import segment;
import water;
import trace;
import dynamic_lights;
#ifdef CAUSTICA_ENABLE_EXT_SER
import trace_ser;
#endif
import lighting;
import restir_gi;
import sky;
import bindings;
import weather;
import ambient_effects;
import rain;

// The moon enters through a narrow refracted cone and scatters modestly in clear water; keep the
// gain conservative so moonlit water does not glow brighter than surrounding night terrain.
static const float WATER_MOON_AMBIENT_GAIN = 0.45;
static const float WATER_SHAFT_MAX_DISTANCE = 48.0;
static const float WATER_SHAFT_GAIN = 0.14;
static const float WATER_DIRECT_FILL = 0.03;

// Local sky visibility above a water segment midpoint. Roofed and subterranean water bodies
// attenuate zenith sky scattering while open oceans and lakes keep full sky transmission.
float waterSegmentSkyVisibility(float3 ro, float3 rd, float dist, bool surfaceValid, float surfaceY) {
    if (worldPush.roofHeightmapAddr == 0u) {
        return 1.0;
    }
    float3 mid = ro + rd * (max(dist, 0.0) * 0.5);
    float probeY = surfaceValid ? max(surfaceY, mid.y) + 0.5 : (mid.y + 0.5);
    return lerp(0.10, 1.0, weatherColumnOpen(float3(mid.x, probeY, mid.z), worldPush));
}

/**
 * Underwater light shafts: shadow-traced single scattering of the wave-refracted celestial light
 * along a water segment. The wave field bends each sample's light direction, and at High quality a
 * finite-difference landing focus concentrates the beam under wave crests. Each sample attenuates
 * through the water column above it with the biome's per-channel extinction, tinting deep shafts.
 * The result is ACEScg in-scattered radiance integrated over the segment.
 */
float3 waterGodRayShafts(float3 ro, float3 rd, float tMin, float tMax, float surfaceY,
                         bool surfaceValid, CelestialLight light, float3 extinction,
                         bool allowShafts) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    if (!allowShafts || !surfaceValid || !weatherUnderwaterGodRaysEnabled(push)
            || dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) <= 0.0
            || light.dir.y <= 0.02) {
        return float3(0.0);
    }
    float start = max(tMin, 0.0);
    float end = min(max(tMax, 0.0), start + WATER_SHAFT_MAX_DISTANCE);
    if (end <= start) {
        return float3(0.0);
    }
    int quality = clamp(int(push.weatherGodRays.y), 0, 2);
    int samples = quality == 0 ? 2 : (quality == 1 ? 4 : 8);
    float span = end - start;
    float dt = span / float(samples);
    float strength = max(push.weatherGodRays.z, 0.0);
    float3 shaftGain = bt709ToAcesCg(light.illuminance)
            * (weatherShaftTransmittance(push) * strength * WATER_SHAFT_GAIN);
    float3 sigmaT = max(extinction, float3(0.0));
    float sigmaShaft = max((sigmaT.r + sigmaT.g + sigmaT.b) * (1.0 / 3.0), 1.0e-4) * 0.65;
    float tWave = push.waterParams.w;
    float frameJitter = weatherHash13(ro * 0.73 + rd * 9.17
            + float(push.frameIndex & 1023u) * 0.618);
    float transmittance = 1.0;
    float3 result = float3(0.0);
    [loop]
    for (int i = 0; i < samples; i++) {
        float frac = (float(i) + frameJitter) / float(samples);
        float t = start + span * frac;
        float3 p = ro + rd * t;
        float depth = max(surfaceY - p.y, 0.0);
        float2 xz = p.xz + push.waterAnchor.xy;
        float3 sampleDir;
        float focus = 1.0;
        if (quality == 0) {
            sampleDir = waterRefractedLightDir(light.dir, float3(0.0, 1.0, 0.0));
        } else {
            float eps = 0.25;
            int gradSamples = (quality >= 2 && depth > 0.05) ? 3 : 1;
            float2 grad = float2(0.0);
            float2 gradX = float2(0.0);
            float2 gradZ = float2(0.0);
            [loop]
            for (int k = 0; k < gradSamples; ++k) {
                float2 offset = k == 1 ? float2(eps, 0.0) : (k == 2 ? float2(0.0, eps) : float2(0.0, 0.0));
                float2 g = waterWaveGradPush(xz + offset, tWave, 0.35,
                        push.flags, push.ambientEffectsAddr);
                if (k == 0) {
                    grad = g;
                } else if (k == 1) {
                    gradX = g;
                } else {
                    gradZ = g;
                }
            }
            float3 waveNormal = normalize(float3(-grad.x, 1.0, -grad.y));
            sampleDir = waterRefractedLightDir(light.dir, waveNormal);
            if (gradSamples == 3) {
                float2 p0 = causticLandingFromGrad(xz, -light.dir, depth, WATER_IOR, grad);
                float2 px = causticLandingFromGrad(xz + float2(eps, 0.0), -light.dir, depth,
                        WATER_IOR, gradX);
                float2 pz = causticLandingFromGrad(xz + float2(0.0, eps), -light.dir, depth,
                        WATER_IOR, gradZ);
                float det = abs((px.x - p0.x) * (pz.y - p0.y) - (px.y - p0.y) * (pz.x - p0.x));
                focus = clamp((eps * eps) / max(det, 1.0e-5), 0.3, 3.0);
            }
        }
        float toSurface = depth / max(sampleDir.y, 0.08);
        float shadowDistance = clamp(toSurface + 64.0, 48.0, 192.0);
        float3 vis = visibility(p + sampleDir * 0.05, sampleDir, shadowDistance).transmittance;
        float3 depthTint = exp(-sigmaT * toSurface);
        float phase = waterShaftPhase(dot(sampleDir, -rd));
        float stepT = exp(-min(sigmaShaft * dt, 60.0));
        result += transmittance * shaftGain * (phase * focus) * depthTint * vis * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.01) {
            break;
        }
    }
    return min(max(result, float3(0.0)), float3(HALF_MAX));
}

WeatherMediaAces sampleCameraMedia(uint2 pix) {
    float4 encoded = cameraMedia[pix];
    float preExposure = max(worldPush.preExposure, 1.0e-6);
    WeatherMediaAces result;
    result.color = encoded.rgb / preExposure;
    result.transmittance = saturate(encoded.a);
    return result;
}

// Secondary-ray participating media (clouds + height fog + cave dust + mist) evaluated out of line
// so reflected and indirect bounces stay consistent with primary clouds and fog without duplicating
// the march across call sites. Pure math + texture fetches (no RayQuery).
[noinline]
WeatherMediaAces evaluateSecondaryMedia(float3 ro, float3 rd, float segmentT, float rayConeSpread,
                                        SkyState sky, CelestialLight light, uint2 pix) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    WeatherMediaSample sample = weatherCompositeSecondarySegmentAt(ro, rd, segmentT, push,
            sky, light, rayConeSpread, skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap,
            pc.worldPushAddr, pix);
    WeatherMediaAces result;
    result.color = bt709ToAcesCg(sample.color);
    result.transmittance = sample.transmittance;
    return result;
}

// Water in-scatter uses the same upper-hemisphere sky radiance as the visible sky. Kept out of
// line so dry/indoor paths neither execute the sky-view LUT fetch nor pay VGPR/code-size overhead
// inside tracePath's bounce loop.
[noinline]
float3 computeWaterSkyRadiance(SkyState pathSky, CelestialLight pathCelestialLight) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    if (pathSky.skyMode == SKY_MODE_EARTH) {
        // Attenuate night zenith/airglow transmission into water in-scatter so dark night water
        // matches the surrounding terrain instead of glowing blue while land is dark.
        float dayWeight = smoothstep(-0.08, 0.12, pathSky.sunDir.y);
        float nightWaterScale = lerp(0.22, 1.0, dayWeight);
        float3 waterSky = bt709ToAcesCg(
                (skyViewRadiance(skyViewLut, float3(0.0, 1.0, 0.0), pathSky)
                        + pathSky.airglowLuminance) * weatherStormSkyScale(push))
                * nightWaterScale;
        if (pathCelestialLight.isMoon) {
            waterSky += bt709ToAcesCg(pathCelestialLight.illuminance)
                    * (WATER_MOON_AMBIENT_GAIN * INV_PI * weatherStormSkyScale(push));
        }
        return waterSky;
    }
    float3 ambientUp = weatherSkyAmbient(skyViewLut, float3(0.0, 1.0, 0.0), pathSky, push);
    if (pathSky.skyMode == SKY_MODE_END) {
        ambientUp += float3(END_STAR_LUMINANCE_CDM2 * 0.10);
    }
    return bt709ToAcesCg(ambientUp);
}

// Exposure-adaptive firefly cap applied immediately at indirect diffuse/rough-glossy add sites so
// Russian-roulette rescaling cannot turn a single near-emitter bounce hit into a bright speckle
// without keeping an extra live float3 accumulator across NEE shadow queries.
float3 clampIndirectContrib(float3 contrib, bool clampIndirect) {
    if (!clampIndirect) {
        return contrib;
    }
    float maxBounceLum = restirGiMaxEstimateLuminance(worldPush.preExposure);
    float bounceLum = luminance(contrib);
    if (bounceLum > maxBounceLum && bounceLum > 1.0e-20) {
        return contrib * (maxBounceLum / bounceLum);
    }
    return contrib;
}

// Atmospheric transmittance LUT (RtSkyLut), also bound to world.rmiss at the same binding: raygen reads it
// to colour the NEE sun/moonlight, the miss shader reads it to tint the visible discs and stars.
public float3 tracePath(PathSegment seg, PackedPathSegment rawFirstPacked,
                        bool primaryOpaqueCached,
                        uint2 pix, uint2 dimensions, uint pixelIndex,
                        uint sampleIndex, SkyState pathSky,
                        CelestialLight pathCelestialLight,
                        float3 prefixRadiance,
                        float prefixTransmittance,
                        inout bool restirWritten,
                        inout bool restirGiNonOwnerCached,
                        inout bool restirGiNonOwnerCovered) {
    // The primary pass consumes the camera-to-dielectric interface and queues the post-interface
    // branches. The media in front of that interface is therefore not part of any segment traced here,
    // so the caller integrates it once and hands in the in-scatter and transmittance. Both Fresnel
    // branches carry complementary weights, so adding this to each branch reconstructs the single
    // camera-prefix contribution after the branches are summed.
    float3 L = seg.throughput * prefixRadiance;
    float3 ro = seg.ro;
    float3 rd = seg.rd;
    float3 throughput = seg.throughput * prefixTransmittance;
    // Pass A is fixed at one sample per pixel. Decorrelate each Pass B resample here so configured SPP
    // produces independent lighting/BSDF paths from the shared terminal continuation.
    uint seed = seg.seed ^ sampleIndex * 2246822519u;
    seed = pcg(seed);
    float rayConeWidth = seg.rayConeWidth;
    float rayConeSpread = max(seg.rayConeSpread, RAY_CONE_MIN_SPREAD);
    int maxBounces = int(worldPush.maxBounces);
    int rrStart = 1;
    // RIS emitter NEE: direct lighting from block emitters is active when lights are published and the
    // candidate count is non-zero. Otherwise emitters contribute only when a path hits them.
    bool risOn = worldPush.risCandidates > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0;
    // Independent light-proposal RNG for the per-pixel fallback path. The presampled tile pool
    // shares the proposal pool across a tile rather than the seed, so each pixel still resamples
    // from the pool with its own permutation and its own emitter-rectangle samples.
    uint proposalSeed = pix.x * 1973u + pix.y * 9277u + 26699u
            ^ worldPush.frameIndex * 2654435761u ^ sampleIndex * 2246822519u;
    proposalSeed = pcg(proposalSeed);
    // The medium the segment starts in. For the camera segment that is water when the eye is submerged
    // (so the first ray already carries the right relative index and absorption); for a segment split off
    // a dielectric it is whatever the parent was travelling through.
    MediumStack medium = seg.medium;
    bool waterWaves = (worldPush.flags & 16u) != 0u; // animated wave-normal perturbation
    // Water column state for depth-tinted fill and underwater shafts. The surface Y is the eye's
    // surface when the camera is submerged, otherwise the first water interface the ray enters; it
    // updates on every dielectric water crossing so refracted paths through stacked water bodies
    // keep a valid column height.
    bool waterSurfaceValid = medium.current.water;
    float waterSurfaceY = waterSurfaceValid
            ? (((worldPush.flags & 1u) != 0u)
                    ? worldPush.camOffset.y + max(worldPush.waterAnchor.w, 0.0) : ro.y)
            : 0.0;
    // Sky-disc gate (see world.rmiss): the sun/moon disc is shown to the primary ray and to rays spawned
    // by a specular/dielectric bounce (mirror reflections + refractions of the sun/moon), but hidden from
    // diffuse-sampled continuation rays — those are already covered by the sun NEE, so the tiny disc
    // would be a double-counted firefly. Reset true on every specular/water bounce, false on a diffuse one.
    bool showCelestial = seg.showCelestial;
    // Allow direct-hit light-list emission on primary rays, dielectrics, and near-mirror specular
    // continuations (<= SHARP_SPEC_ALPHA_MAX) whose RIS specular term was skipped.
    bool allowDirectEmitter = seg.showCelestial;
    // True while the current path segment was spawned as a diffuse continuation from an underwater
    // receiver. If that segment refracts out through the water surface, its sky/above-water radiance
    // is focused by the same wave caustic as direct light (the non-sun sky fill term).
    bool underwaterSkyFill = false;
    bool hasCelestialLight = max(celestialLight.illuminance.r,
            max(celestialLight.illuminance.g, celestialLight.illuminance.b)) > 0.0;
    // Pass B treats every hit it sees as one indirect-depth step, regardless of material or selected
    // continuation lobe. Deliberately start at zero instead of seg.bounce: the first hit of either
    // queued split branch is still the primary-terminal shading point. Hits 0 and 1 retain SSS; RIS
    // remains active with its full configured candidate count at every hit. Pass A's primary/interface
    // prefix is outside this SSS quality budget.
    int indirectDepth = 0;
    int giSkipDirectBounce = -1;
    [loop]
    for (int bounce = seg.bounce; bounce <= maxBounces; bounce++) {
        bool useCachedPrimary = primaryOpaqueCached && bounce == 0;
        float3 n;
        float3 hitPos;
        float3 albedo;
        float3 diffAlb;
        float3 F0;
        float rough;
        float sss;
        float emission;
        bool farLod;
        bool emitterInList;
        bool exactSpecular;
        int hitDepth;
        bool skipDirectLighting = bounce == giSkipDirectBounce;
        bool skyFillRay = underwaterSkyFill;
        underwaterSkyFill = false;

        if (useCachedPrimary) {
            // Pass A already traced bounce 0, ran closest-hit, applied rain wetness, and packed the
            // hit attributes into rawFirstPacked + gNormal/gAlbedo. Skip the redundant bounce-0
            // TraceRay and wetness pass completely.
            hitPos = rawFirstPacked.ro;
            float2 sssHitT = unpackHalf2(rawFirstPacked.currentExtinction);
            sss = sssHitT.x;
            float segmentT = max(sssHitT.y, 0.0);
            if (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush)) {
                WeatherMediaAces media = weatherCameraMediaActive(worldPush)
                        ? sampleCameraMedia(pix)
                        : evaluateSecondaryMedia(hitPos - rd * segmentT, rd, segmentT,
                                rayConeSpread, pathSky, pathCelestialLight, pix);
                L += throughput * media.color;
                throughput *= media.transmittance;
            }
            float4 gn = gNormal[int2(pix)];
            float nLen2 = dot(gn.xyz, gn.xyz);
            n = nLen2 > 1.0e-10 ? gn.xyz * rsqrt(nLen2) : -rd;
            rough = clamp(gn.w, 0.0, 1.0);
            exactSpecular = isDeltaAlpha(rough);
            rough = exactSpecular ? 0.0 : rough;
            diffAlb = max(gAlbedo[int2(pix)].rgb, float3(0.0));
            F0 = unpackRgb9e5(rawFirstPacked.throughput);
            albedo = unpackRgb9e5(rawFirstPacked.outerExtinction);
            emission = asfloat(rawFirstPacked.mediumIors);
            farLod = (rawFirstPacked.pathFlags & PATH_FLAG_PRIMARY_FAR_LOD) != 0u;
            emitterInList = (rawFirstPacked.pathFlags & PATH_FLAG_PRIMARY_EMITTER_IN_LIST) != 0u;
            hitDepth = indirectDepth++;
        } else {
            // Radiance SBT records run any-hit only for true alpha cutout. Translucent/water go straight to
            // closest-hit for dielectric handling. Geometry is double-sided; the chit flips the normal.
            // Primary (bounce 0) is the camera ray (CULL_PRIMARY): sees particles but not the first-person
            // player. Bounce rays are secondary (CULL_SECONDARY): exclude particles, include the player.
#ifdef CAUSTICA_ENABLE_EXT_SER
            if (bounce == 0) {
                // Primary camera rays are already spatially coherent; skip SER reorder overhead.
                traceRadiance(CULL_PRIMARY, ro, 1.0e-4, rd, 10000.0,
                              showCelestial, rayConeWidth, rayConeSpread, medium.current.water);
            } else {
                // A primary water/glass interface within the first-person body volume (~0.65 blocks
                // of the camera eye) intersects the local player mesh. Skip MASK_SELF on that immediate
                // bounce-1 reflection/refraction so waterline views do not slam into the dark hollow
                // interior of the player's own head/torso.
                float3 roCamRel = ro - worldPush.camOffset;
                uint secondaryMask = (bounce == 1 && dot(roCamRel, roCamRel) < 0.65 * 0.65)
                        ? CULL_SECONDARY_NO_SELF : CULL_SECONDARY;
                uint pathPhaseHint = bounce >= maxBounces ? 2u : (bounce >= rrStart ? 1u : 0u);
                traceRadianceReordered(secondaryMask, ro, 0.0, rd, 10000.0,
                                       showCelestial, rayConeWidth, rayConeSpread, pathPhaseHint,
                                       medium.current.water);
            }
#else
            float3 roCamRel = ro - worldPush.camOffset;
            uint rayMask = bounce == 0 ? CULL_PRIMARY
                    : ((bounce == 1 && dot(roCamRel, roCamRel) < 0.65 * 0.65)
                            ? CULL_SECONDARY_NO_SELF : CULL_SECONDARY);
            traceRadiance(rayMask, ro,
                          bounce == 0 ? 1.0e-4 : 0.0, rd, 10000.0,
                          showCelestial, rayConeWidth, rayConeSpread, medium.current.water);
#endif

            bool miss = payload.hitT < 0.0;
            if (skipDirectLighting && miss && !medium.current.water) {
                // ReSTIR GI already integrated bounce-1 sky radiance attenuated by weather
                // transmittance, but cloud and fog in-scatter along the miss ray is added here.
                if (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush)) {
                    WeatherMediaAces media = evaluateSecondaryMedia(ro, rd, 10000.0, rayConeSpread,
                            pathSky, pathCelestialLight, pix);
                    L += throughput * media.color;
                }
                break;
            }
            if (skipDirectLighting && !miss && bounce >= maxBounces) {
                // Terminal bounce whose direct lighting is already covered by ReSTIR GI.
                break;
            }
            if (miss && medium.current.water) {
                float missDistance = WATER_MISS_SCATTER_DISTANCE;
                float skyVis = waterSegmentSkyVisibility(ro, rd, missDistance, waterSurfaceValid, waterSurfaceY);
                float3 localWaterSky = computeWaterSkyRadiance(pathSky, pathCelestialLight) * skyVis;
                if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                    float depth = waterSurfaceValid
                            ? waterDepthAtSurface(ro, rd, missDistance, waterSurfaceY) : 0.0;
                    float3 directFill = bt709ToAcesCg(pathCelestialLight.illuminance)
                            * (weatherShaftTransmittance(worldPush) * WATER_DIRECT_FILL * skyVis);
                    L += throughput * (waterInScatterDepth(localWaterSky, directFill,
                            medium.current.extinction, depth, missDistance)
                            + waterGodRayShafts(ro, rd, 0.0, missDistance, waterSurfaceY,
                                    waterSurfaceValid, pathCelestialLight,
                                    medium.current.extinction, bounce <= 1));
                } else {
                    L += throughput * waterInScatter(localWaterSky, medium.current.extinction,
                            waterDepthAtMidpoint(ro, rd, missDistance), missDistance);
                }
                break;
            }

            float segmentT = miss ? 10000.0 : payload.hitT;
            if (!miss) {
                if (medium.current.water) {
                    float skyVis = waterSegmentSkyVisibility(ro, rd, payload.hitT, waterSurfaceValid, waterSurfaceY);
                    float3 localWaterSky = computeWaterSkyRadiance(pathSky, pathCelestialLight) * skyVis;
                    if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                        float depth = waterSurfaceValid
                                ? waterDepthAtSurface(ro, rd, payload.hitT, waterSurfaceY) : 0.0;
                        float3 directFill = bt709ToAcesCg(pathCelestialLight.illuminance)
                                * (weatherShaftTransmittance(worldPush) * WATER_DIRECT_FILL * skyVis);
                        L += throughput * (waterInScatterDepth(localWaterSky, directFill,
                                medium.current.extinction, depth, payload.hitT)
                                + waterGodRayShafts(ro, rd, 0.0, payload.hitT, waterSurfaceY,
                                        waterSurfaceValid, pathCelestialLight,
                                        medium.current.extinction, bounce <= 1));
                    } else {
                        L += throughput * waterInScatter(localWaterSky, medium.current.extinction,
                                waterDepthAtMidpoint(ro, rd, payload.hitT), payload.hitT);
                    }
                }
                if (any(medium.current.extinction > 0.0)) {
                    throughput *= exp(-medium.current.extinction * payload.hitT);
                }
            }

            if (!medium.current.water
                    && (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush))) {
                bool primaryCameraMedia = bounce == 0 && weatherCameraMediaActive(worldPush);
                bool shortDeepBounce = !primaryCameraMedia && !miss && bounce >= 2 && segmentT < 48.0;
                bool skipNegligibleSecondary = shortDeepBounce
                        || (!primaryCameraMedia && !miss && segmentT < 32.0
                                && !ambientMistActive(worldPush)
                                && worldPush.weatherFog.x <= 5.0e-4
                                && (worldPush.weatherFogExtra.z <= 0.0
                                        || weatherColumnOpen(ro, worldPush) > 0.99)
                                && (!weatherLowCloudsEnabled(worldPush)
                                        || ro.y < weatherLowCloudBaseY(worldPush) - 32.0)
                                && (!weatherHighCloudsEnabled(worldPush)
                                        || ro.y < weatherHighCloudBaseY(worldPush) - 32.0));
                if (!skipNegligibleSecondary) {
                    WeatherMediaAces media = primaryCameraMedia
                            ? sampleCameraMedia(pix)
                            : evaluateSecondaryMedia(ro, rd, segmentT, rayConeSpread, pathSky,
                                    pathCelestialLight, pix);
                    if (miss) {
                        float3 sky = skipDirectLighting ? float3(0.0) : payloadSky();
                        L += throughput * (media.color + media.transmittance * sky);
                        break;
                    }
                    L += throughput * media.color;
                    throughput *= media.transmittance;
                }
            }
            if (miss) {
                if (!skipDirectLighting) {
                    L += throughput * payloadSky();
                }
                break;
            }

            n = payloadNormal();
            hitPos = ro + rd * payload.hitT;
            rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
            uint material = payloadMaterial();
            hitDepth = indirectDepth++;
            farLod = payloadFarLod();

            if (material == MATERIAL_WATER || material == MATERIAL_DIELECTRIC) {
                if ((worldPush.flags & WORLD_FLAG_DIELECTRIC_EMISSION) != 0u) {
                    float dielectricEmission = payloadEmission();
                    if (dielectricEmission > 0.0) {
                        L += throughput * payloadAlbedo() * dielectricEmission;
                    }
                }
                if (bounce >= maxBounces) {
                    break;
                }
                bool isWater = material == MATERIAL_WATER;
                bool entering = payloadDielectricEntering();
                float3 tint = payloadAlbedo();
                float transmission = clamp(payloadTransmission(), 0.0, 1.0);

                float3 geometricNormal = n;
                if (isWater && waterWaves) {
                    float2 waterDomain = hitPos.xz + worldPush.waterAnchor.xy;
                    float waterFootprint = rayConeWidth / max(abs(dot(-rd, geometricNormal)), 0.2);
                    n = applyWaterWaves(geometricNormal, waterDomain,
                                        worldPush.waterParams.w, waterFootprint);
                    float waveNdv = dot(-rd, n);
                    if (waveNdv < 0.05) {
                        float blend = saturate((0.05 - waveNdv)
                                / max(dot(-rd, geometricNormal) - waveNdv, 1.0e-4));
                        n = normalize(lerp(n, geometricNormal, blend));
                    }
                }
                float refractedConeSpread = rayConeSpread;
                if (isWater && waterWaves && weatherUnderwaterGodRaysEnabled(worldPush)) {
                    float blurScale = 0.35 + 0.20 * clamp(worldPush.weatherGodRays.y, 0.0, 2.0);
                    refractedConeSpread = max(refractedConeSpread,
                            (0.015 + length(n - geometricNormal) * 0.55) * blurScale);
                }

                Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0), tint, transmission);
                float etaI = medium.current.ior;
                float etaT = entering ? entered.ior : medium.outer.ior;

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

                float cosI = clamp(dot(-rd, interfaceNormal), 0.0, 1.0);
                float F = fresnelDielectric(cosI, etaI, etaT);
                float3 transmittedDir = refract(rd, interfaceNormal, etaI / etaT);
                if (dot(transmittedDir, n) > 0.0) {
                    transmittedDir = float3(0.0);
                }
                if ((!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u)
                        && dynamicLightsActive()) {
                    float specularRoughness = max(payloadRoughness(), isWater ? 0.03 : 0.02);
                    L += throughput * shadeDynamicLightsNeeUnderwater(hitPos, n, -rd,
                            float3(0.0), float3(F), specularRoughness, false, seed,
                            medium.current.water, medium.current.extinction);
                }
                if (isWater && weatherLightningActive(worldPush)) {
                    float3 flashDir = weatherLightningDirection(worldPush);
                    float flashNdl = max(0.0, dot(n, flashDir));
                    if (flashNdl > 0.0) {
                        float3 vdir = -rd;
                        float3 flashH = normalize(flashDir + vdir);
                        float flashNdh = max(0.0, dot(n, flashH));
                        float flashNdv = max(1.0e-4, dot(n, vdir));
                        float flashVdh = max(0.0, dot(vdir, flashH));
                        float flashRough = max(isWater ? 0.03 : payloadRoughness(), 0.02);
                        float flashD = ggxD(flashNdh, flashRough);
                        float flashG = ggxG1(flashNdv, flashRough) * ggxG1(flashNdl, flashRough);
                        float3 flashF = fresnelSchlick(flashVdh, float3(F));
                        float3 flashSpecBrdf = (flashD * flashG) * flashF
                                / (4.0 * flashNdv * flashNdl);
                        VisibilityResult flashShadow = visibility(hitPos + geometricNormal * SURF_BIAS,
                                flashDir, 10000.0);
                        L += throughput * flashSpecBrdf
                                * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                                * flashNdl * flashShadow.transmittance;
                    }
                }
                float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

                bool chooseReflection = dot(transmittedDir, transmittedDir) <= 0.0 || rndf(seed) < F;
                float3 incidentDir = rd;
                if (chooseReflection) {
                    if (dot(transmittedDir, transmittedDir) <= 0.0) {
                        throughput *= F;
                    }
                    rd = reflectedDir;
                    ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, SURF_BIAS);
                } else {
                    rd = normalize(transmittedDir);
                    ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, transmitBias);
                    rayConeSpread = refractedConeSpread;
                    if (skyFillRay && isWater && !entering && medium.current.water) {
                        if (waterWaves) {
                            throughput *= waterCaustic(hitPos, incidentDir, segmentT);
                        }
                    }
                    if (entering) {
                        mediumPush(medium, entered);
                    } else {
                        mediumPop(medium);
                    }
                    if (isWater) {
                        if (entering) {
                            waterSurfaceY = hitPos.y;
                            waterSurfaceValid = true;
                        } else {
                            waterSurfaceValid = false;
                        }
                    }
                }
                if (!skyFillRay) {
                    showCelestial = true;
                    allowDirectEmitter = true;
                }
                if (bounce >= rrStart) {
                    float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
                    if (rndf(seed) > q) {
                        break;
                    }
                    throughput /= q;
                }
                continue;
            }

            if (material == MATERIAL_PARTICLE) {
                float3 particleAlb = payloadAlbedo();
                float particleEmission = payloadEmission();
                if (particleEmission > 0.0) {
                    float3 emitRad = particleAlb * particleEmission;
                    // Exposure-adaptive C1 knee keeps emissive particles (e.g. fireflies) delicate
                    // under dark-adapted night exposure without triggering bloom orbs or bright
                    // reflection squares.
                    float preExp = max(worldPush.preExposure, 1.0e-6);
                    float lum = luminance(emitRad);
                    float knee = 0.65 / preExp;
                    if (lum > knee && lum > 1.0e-6) {
                        float excess = lum / knee - 1.0;
                        emitRad *= (knee * (1.0 + excess / (1.0 + excess))) / lum;
                    }
                    L += throughput * emitRad;
                }

                float3 lightDir = celestialLight.dir;
                float lightHalfAngle = celestialLight.halfAngle;
                if (lightHalfAngle > 0.0) {
                    lightDir = sampleCelestialDisc(lightDir, lightHalfAngle, seed);
                }
                float radianceWeight = celestialRadianceWeight(celestialLight, lightDir);
                float signedNdl = dot(n, lightDir);
                float ndl = abs(signedNdl);
                if (hasCelestialLight && ndl > 0.0 && radianceWeight > 0.0) {
                    float3 shadowOrigin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
                    VisibilityResult shadow = visibility(shadowOrigin, lightDir, 10000.0);
                    float3 vis = shadow.transmittance;
                    if (medium.current.water && shadow.waterHitT > 0.0) {
                        if (waterWaves && bounce <= 1) {
                            vis *= waterCaustic(shadowOrigin + lightDir * shadow.waterHitT,
                                    lightDir, shadow.waterHitT);
                        }
                        vis *= exp(-medium.current.extinction * shadow.waterHitT);
                    }
                    vis *= weatherCelestialTransmittance(shadowOrigin, lightDir, worldPush,
                            pc.worldPushAddr, cloudTransmittanceMap);
                    vis *= radianceWeight;
                    if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                        L += throughput * particleAlb * INV_PI * celestialLight.illuminance * ndl * vis;
                    }
                }

                if (weatherLightningActive(worldPush)) {
                    float3 flashDir = weatherLightningDirection(worldPush);
                    float signedFlashNdl = dot(n, flashDir);
                    float flashNdl = abs(signedFlashNdl);
                    if (flashNdl > 0.0) {
                        float3 flashOrigin = hitPos + (signedFlashNdl >= 0.0 ? n : -n) * SURF_BIAS;
                        VisibilityResult flashShadow = visibility(flashOrigin, flashDir, 10000.0);
                        float3 flashVis = flashShadow.transmittance;
                        if (medium.current.water && flashShadow.waterHitT > 0.0) {
                            if (waterWaves) {
                                flashVis *= waterCaustic(flashOrigin + flashDir * flashShadow.waterHitT,
                                        flashDir, flashShadow.waterHitT);
                            }
                            flashVis *= exp(-medium.current.extinction * flashShadow.waterHitT);
                        }
                        if (max(flashVis.r, max(flashVis.g, flashVis.b)) > 0.0) {
                            L += throughput * particleAlb * INV_PI
                                    * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                                    * flashNdl * flashVis;
                        }
                    }
                }

                if (risOn) {
                    float3 v = -rd;
                    Reservoir r = risInitial(hitPos, n, v, rd, particleAlb, float3(0.0, 0.0, 0.0), 1.0,
                                             true, 0.0, pix, dimensions, seed, proposalSeed);
                    L += throughput * shadeReservoirUnderwater(r, hitPos, n, v, rd, particleAlb,
                                                     float3(0.0, 0.0, 0.0), 1.0, true, 0.0,
                                                     medium.current.water, medium.current.extinction);
                }
                L += throughput * shadeDynamicLightsNeeUnderwater(hitPos, n, -rd, particleAlb,
                        float3(0.0, 0.0, 0.0), 1.0, true, seed,
                        medium.current.water, medium.current.extinction);

                if (bounce >= maxBounces) {
                    break;
                }
                throughput *= particleAlb;
                ro = hitPos + n * SURF_BIAS;
                rd = cosineDir(n, seed);
                rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
                showCelestial = false;
                allowDirectEmitter = false;
                underwaterSkyFill = medium.current.water;
                continue;
            }

            albedo = payloadAlbedo();
            sss = payloadSss();
            rough = clamp(payloadRoughness(), 0.0, 1.0);
            float metal = clamp(payloadMetalness(), 0.0, 1.0);
            F0 = payload.f0;

            if (!medium.current.water && (bounce == 0 || (bounce == 1 && rayConeSpread < 0.25))) {
                RainState rain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
                if (rainSurfaceResponseActive(rain)) {
                    bool perHitProbe = (worldPush.flags & WORLD_FLAG_WETNESS_SECONDARY_PROBE) != 0u;
                    bool primaryHit = bounce == 0 && hitDepth == 0;
                    bool probeThisHit = perHitProbe && !primaryHit && !skipDirectLighting;
                    float skyExposure = probeThisHit
                            ? (worldPush.roofHeightmapAddr != 0
                                    ? weatherColumnOpen(hitPos, worldPush)
                                    : rainSkyExposureFromPosition(hitPos))
                            : rainSkyExposureFromGuideDepth();
                    float3 rawGeometricNormal = float3(n.x, rainPayloadGeometricNormalY(payload), n.z);
                    float rippleFootprint = clamp(
                            (rayConeWidth + payload.hitT * rayConeSpread) / max(abs(rd.y), 0.20),
                            0.0, 0.5);
                    RainSurface wet = rainApplySurfaceWetness(rain, MATERIAL_OPAQUE, albedo, F0, rough,
                            metal, n, rawGeometricNormal, hitPos, skyExposure,
                            rainPayloadPorosity(payload), false, rippleFootprint);
                    albedo = wet.albedo;
                    F0 = wet.f0;
                    rough = wet.roughness;
                    metal = wet.metalness;
                    n = wet.normal;
                }
            }

            exactSpecular = isDeltaAlpha(rough);
            rough = exactSpecular ? 0.0 : rough;
            diffAlb = albedo * (1.0 - metal);
            emission = payloadEmission();
            emitterInList = payloadEmitterInList();
        }

        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        bool clampIndirect = bounce >= 1 && !showCelestial && !allowDirectEmitter;
        bool localRisOn = risOn && (!farLod || (bounce == 0 && hitDepth == 0));
        bool gateEmitter = localRisOn && emitterInList;
        if (!skipDirectLighting && emission > 0.0 && (!gateEmitter || allowDirectEmitter)) {
            L += clampIndirectContrib(throughput * albedo * emission, clampIndirect);
        }

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) — Lambert
        // diffuse + GGX specular, one shadow ray. The sample is uniform inside the same spherical cap
        // world.rmiss draws, so the visible disc and the reflected highlight share one angular size.
        // celestialRadianceWeight carries the sun's limb darkening and the moon's phase mask; its mean
        // over the disc is one, so the look package's total irradiance remains the energy anchor.
        float3 lightDir = celestialLight.dir;
        float radianceWeight = 0.0;
        float ndl = 0.0;
        float backNdl = 0.0;
        if (!skipDirectLighting && hasCelestialLight) {
            float lightHalfAngle = celestialLight.halfAngle;
            if (lightHalfAngle > 0.0) {
                lightDir = sampleCelestialDisc(lightDir, lightHalfAngle, seed);
            }
            radianceWeight = celestialRadianceWeight(celestialLight, lightDir);
            ndl = max(0.0, dot(n, lightDir));
            backNdl = max(0.0, dot(-n, lightDir));
        }
        bool evalFrontCelestial = !skipDirectLighting && hasCelestialLight && ndl > 0.0
                && radianceWeight > 0.0;
        bool evalBackCelestial = !skipDirectLighting && sss > 0.0 && !farLod
                && hitDepth <= MAX_SSS_INDIRECT_DEPTH && hasCelestialLight && backNdl > 0.0
                && radianceWeight > 0.0;
        float celestialCloudT = (evalFrontCelestial || evalBackCelestial)
                ? weatherCelestialTransmittance(evalFrontCelestial ? p : (hitPos - n * SURF_BIAS),
                        lightDir, worldPush, pc.worldPushAddr, cloudTransmittanceMap)
                : 1.0;
        if (evalFrontCelestial) {
            float3 brdf = diffAlb * INV_PI; // Lambertian diffuse (f = albedo/PI)
            if (!exactSpecular) {
                float3 h = normalize(lightDir + v);
                float ndh = max(0.0, dot(n, h));
                float ndv = max(1.0e-4, dot(n, v));
                float vdh = max(0.0, dot(v, h));
                float D = ggxD(ndh, rough);
                float G = ggxG1(ndv, rough) * ggxG1(ndl, rough); // separable Smith masking
                float3 F = fresnelSchlick(vdh, F0);
                brdf += ((D * G) * F / (4.0 * ndv * ndl))
                        * weatherCelestialDirectVisibility(worldPush); // Cook–Torrance specular
            }
            float3 unshadowedSun = throughput * brdf * celestialLight.illuminance
                    * (ndl * celestialCloudT * radianceWeight);
            if (luminance(unshadowedSun) * max(worldPush.preExposure, 1.0e-6) >= 1.0e-4) {
                VisibilityResult shadow = visibility(p, lightDir, 10000.0);
                float3 vis = shadow.transmittance;
                if (medium.current.water && shadow.waterHitT > 0.0) {
                    if (waterWaves && bounce <= 1) {
                        vis *= waterCaustic(p + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
                    }
                    vis *= exp(-medium.current.extinction * shadow.waterHitT);
                }
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    L += clampIndirectContrib(unshadowedSun * vis, clampIndirect);
                }
            }
        }

        // Transient lightning direct light: a blue-white directional flash from the cloud-base strike
        // with full diffuse + GGX specular response, so wet surfaces and puddles pick up bright glints.
        if (!skipDirectLighting && weatherLightningActive(worldPush)) {
            float3 flashDir = weatherLightningDirection(worldPush);
            float flashNdl = max(0.0, dot(n, flashDir));
            if (flashNdl > 0.0) {
                VisibilityResult flashShadow = visibility(p, flashDir, 10000.0);
                float3 flashVis = flashShadow.transmittance;
                if (medium.current.water && flashShadow.waterHitT > 0.0) {
                    if (waterWaves) {
                        flashVis *= waterCaustic(p + flashDir * flashShadow.waterHitT,
                                flashDir, flashShadow.waterHitT);
                    }
                    flashVis *= exp(-medium.current.extinction * flashShadow.waterHitT);
                }
                if (max(flashVis.r, max(flashVis.g, flashVis.b)) > 0.0) {
                    float3 flashBrdf = diffAlb * INV_PI;
                    float3 flashH = normalize(flashDir + v);
                    float flashNdh = max(0.0, dot(n, flashH));
                    float flashNdv = max(1.0e-4, dot(n, v));
                    float flashVdh = max(0.0, dot(v, flashH));
                    float flashD = ggxD(flashNdh, rough);
                    float flashG = ggxG1(flashNdv, rough) * ggxG1(flashNdl, rough);
                    float3 flashF = fresnelSchlick(flashVdh, F0);
                    flashBrdf += (flashD * flashG) * flashF / (4.0 * flashNdv * flashNdl);
                    L += clampIndirectContrib(throughput * flashBrdf
                            * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                            * flashNdl * flashVis, clampIndirect);
                }
            }
        }

        // RIS direct lighting from block emitters. Primary opaque hits use ReSTIR DI temporal +
        // spatial reservoir reuse when enabled; secondary hits and particle billboards retain the
        // single-frame RIS path. Front lobe + SSS backlighting are resampled together and share ONE
        // shadow ray — a light can only be in front of n or behind it, never both, so combining them
        // into one target function is exact, not an approximation. The SSS term is gated off past
        // MAX_SSS_INDIRECT_DEPTH by passing sss=0 there (falls back to plain front-only RIS).
        if (!skipDirectLighting && localRisOn) {
            float activeSss = hitDepth <= MAX_SSS_INDIRECT_DEPTH ? sss : 0.0;
            bool primaryRestir = restirActive() && bounce == 0 && hitDepth == 0 && sampleIndex == 0u;
            if (primaryRestir) {
                float3 directRadiance;
                shadeRestirPrimaryUnderwater(hitPos, n, v, rd, diffAlb, F0, rough, activeSss,
                        dimensions, pixelIndex, seed, proposalSeed,
                        medium.current.water, medium.current.extinction, directRadiance);
                // One reservoir per pixel replaces the per-sample primary emitter RIS estimate;
                // scale by spp so the final /spp store preserves the direct-light energy.
                L += throughput * directRadiance * float(max(worldPush.spp, 1u));
                restirWritten = true;
            } else if (!(restirActive() && bounce == 0 && hitDepth == 0)) {
                Reservoir r;
                if (bounce == 0 && hitDepth == 0) {
                    r = risInitialPrimary(hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                            pix, dimensions, seed, proposalSeed);
                } else if (bounce >= 2) {
                    r = risInitialDeepBounce(hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                            pix, dimensions, seed, proposalSeed);
                } else {
                    r = risInitialDeep(hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                            pix, dimensions, seed, proposalSeed);
                }
                L += clampIndirectContrib(throughput * shadeReservoirUnderwater(r, hitPos, n, v, rd,
                        diffAlb, F0, rough, false, activeSss,
                        medium.current.water, medium.current.extinction), clampIndirect);
            }
        }
        // Dynamic point lights use the same Cook–Torrance split as celestial NEE, with one uniformly
        // selected light per vertex and a finite support radius. Their shadow rays go through the same
        // TLAS, so held items and burning mobs cast real ray-traced shadows.
        if (!skipDirectLighting && dynamicLightsActive()
                && (!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u)) {
            L += clampIndirectContrib(throughput * (bounce >= 2
                    ? shadeDynamicLightsNeeDeepUnderwater(hitPos, n, v, diffAlb, F0, rough,
                            false, seed, medium.current.water, medium.current.extinction)
                    : shadeDynamicLightsNeeUnderwater(hitPos, n, v, diffAlb, F0, rough,
                            false, seed, medium.current.water, medium.current.extinction)),
                    clampIndirect);
        }

        // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
        // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
        // through them toward the light source). Shadow ray fires from the back face to avoid
        // self-occlusion. cosT = dot(lightDir, rd): rd tracks the ray toward the sun when the sun is
        // behind the slab, giving cosT ≈ 1 → forward-scatter peak.
        if (evalBackCelestial) {
            VisibilityResult shadowBack = visibility(hitPos - n * SURF_BIAS, lightDir, 10000.0);
            float3 visB = shadowBack.transmittance;
            // Same single-source Beer-Lambert absorption and chromatic caustic as the front-face
            // NEE so underwater kelp/seagrass transmission flickers with the same light bands.
            if (medium.current.water && shadowBack.waterHitT > 0.0) {
                if (waterWaves && bounce <= 1) {
                    visB *= waterCaustic(hitPos + lightDir * shadowBack.waterHitT,
                            lightDir, shadowBack.waterHitT);
                }
                visB *= exp(-medium.current.extinction * shadowBack.waterHitT);
            }
            visB *= celestialCloudT;
            visB *= radianceWeight;
            if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
                float cosT = dot(lightDir, rd);
                L += clampIndirectContrib(throughput * diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G)
                        * backNdl * celestialLight.illuminance * visB, clampIndirect);
            }
        }

        // ReSTIR GI resamples the diffuse lobe's first bounce direct lighting and sky fill across
        // pixels and frames. Owner pixels compute/write the reservoir once per frame and scale the
        // estimate by spp; non-owner half-resolution pixels validate the previous owner record once
        // at sampleIndex 0, cache its coverage for the remaining samples of the pixel, and add the
        // estimate once. Invalid non-owner records fall back to the main-path bounce-1 direct lighting
        // below instead of darkening silhouettes or freshly reset frames.
        bool giCoveredDiffuse = false;
        if (restirGiActive() && bounce == 0 && hitDepth == 0 && maxBounces >= 1
                && luminance(diffAlb) > 1.0e-4 && !exactSpecular) {
            bool giCovered = false;
            float3 giRadiance = float3(0.0);
            if (sampleIndex == 0u) {
                giRadiance = shadeRestirGiPrecomputed(hitPos, n, medium.current,
                        pix, dimensions, giCovered);
                restirGiNonOwnerCached = true;
                restirGiNonOwnerCovered = giCovered;
            } else if (restirGiNonOwnerCached) {
                giCovered = restirGiNonOwnerCovered;
            }
            giCoveredDiffuse = giCovered;
            if (giCovered && sampleIndex == 0u) {
                L += throughput * diffAlb * giRadiance * float(max(worldPush.spp, 1u));
            }
        }

        // Preserve all local lighting at the terminal hit, but do not sample a continuation that the
        // bounce loop cannot trace.
        if (bounce >= maxBounces) {
            break;
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe using
        // view-angle Fresnel so grazing dielectric puddles and wet surfaces allocate adequate
        // specular rays instead of starving at F0 = 0.02. When ReSTIR GI already covers bounce-1
        // diffuse on a smooth reflector, bias sampling further toward the specular reflection lobe
        // while keeping both continuation weights unbiased via 1/ps and 1/(1-ps).
        float3 viewF = fresnelSchlick(clamp(dot(n, v), 0.0, 1.0), F0);
        float specLobeW = luminance(viewF);
        float diffLobeW = luminance(diffAlb) * (giCoveredDiffuse && rough <= 0.12 ? 0.25 : 1.0);
        float ps = exactSpecular && luminance(diffAlb) <= 1.0e-6
                       ? 1.0
                       : clamp(specLobeW / (specLobeW + diffLobeW + 1.0e-4), 0.15, 0.90);
        if (rndf(seed) < ps) {
            float3 l;
            if (exactSpecular) {
                // Authored zero is a delta distribution, not a narrow finite GGX lobe. This avoids the
                // degenerate VNDF at alpha=0 and preserves a genuinely sharp reflection without a floor.
                l = reflect(rd, n);
                throughput *= fresnelSchlick(clamp(dot(n, v), 0.0, 1.0), F0) / ps;
            } else {
                float3 h = sampleGGXVNDF(n, v, rough, seed);
                l = reflect(rd, h); // rd = -v: reflect the incoming ray about the microfacet normal
                float ndl2 = dot(n, l);
                if (ndl2 <= 0.0) {
                    break; // microfacet reflects below the surface: terminate this path
                }
                // VNDF + separable Smith ⇒ weight = F · G2/G1(v) = F · G1(l); divide by the lobe pdf ps.
                float3 F = fresnelSchlick(max(0.0, dot(v, h)), F0);
                throughput *= F * ggxG1(ndl2, rough) / ps;
                rayConeSpread = max(rayConeSpread, rough * RAY_CONE_GLOSSY_SPREAD_SCALE);
            }
            ro = p;
            rd = l;
            // Exact mirrors resolve celestial discs on miss; near-mirror surfaces (<= SHARP_SPEC_ALPHA_MAX)
            // keep analytic celestial NEE and resolve light-list emitters via this BSDF reflection ray.
            showCelestial = exactSpecular;
            allowDirectEmitter = exactSpecular || rough <= SHARP_SPEC_ALPHA_MAX;
        } else {
            throughput *= diffAlb / (1.0 - ps);
            ro = p;
            rd = cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse lobe: disc covered by NEE, hide it (anti-firefly)
            allowDirectEmitter = false;
            underwaterSkyFill = medium.current.water;
            if (giCoveredDiffuse) {
                if (bounce + 1 >= maxBounces) {
                    // Bounce 1 direct lighting and sky fill are already covered by ReSTIR GI and
                    // no deeper bounce can follow; terminate without tracing a discarded bounce.
                    break;
                }
                giSkipDirectBounce = bounce + 1;
                float qGi = clamp(max(throughput.r, max(throughput.g, throughput.b)) * 0.40, 0.15, 0.50);
                if (rndf(seed) > qGi) {
                    break;
                }
                throughput /= qGi;
            }
        }

        // Russian roulette on deeper bounces: survive with prob = max channel, rescale survivors.
        if (bounce >= rrStart) {
            float maxSurvival = bounce >= 2 ? 0.85 : 0.95;
            float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.05, maxSurvival);
            if (rndf(seed) > q) {
                break;
            }
            throughput /= q;
        }
    }
    return L;
}

[shader("raygeneration")]
void main() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    int2 pix = int2(dispatchIndex);
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    ConstPtr<PackedPathSegment> queue = ConstPtr<PackedPathSegment>(pc.pathQueueAddr);
    PackedPathSegment firstPacked = queue[pixelIndex];
    if ((firstPacked.pathFlags & PATH_FLAG_PRIMARY_SKY_MISS) != 0u) {
        // Pass A already evaluated sky.rmiss and stored pre-exposed sky radiance in outImage.
        // Composite precomputed cameraMedia and clear ReSTIR history without re-tracing the sky.
        float3 skyPreExposed = outImage.Load(pix).rgb;
        float3 stored = skyPreExposed;
        if (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush)) {
            if (weatherCameraMediaActive(worldPush)) {
                float4 encoded = cameraMedia[pix];
                stored = encoded.rgb + saturate(encoded.a) * skyPreExposed;
            } else {
                SkyState missSky = skyState(worldPush);
                CelestialLight missLight = dominantCelestialLight(missSky, transmittanceLut);
                PathSegment missSeg = unpackPathSegment(firstPacked);
                WeatherMediaAces media = evaluateSecondaryMedia(missSeg.ro, missSeg.rd, 10000.0,
                        max(missSeg.rayConeSpread, RAY_CONE_MIN_SPREAD), missSky, missLight,
                        dispatchIndex);
                float preExposure = max(worldPush.preExposure, 1.0e-6);
                stored = media.color * preExposure + media.transmittance * skyPreExposed;
            }
        }
        if (restirActive()) {
            restirStoreRecord(pixelIndex, restirEmptyRecord(worldPush.frameIndex));
        }
        outImage[pix] = float4(clamp(stored, float3(0.0), float3(HALF_MAX)), 1.0);
        return;
    }
    // Derive this dispatch's directional light once. The same transmittance LUT drives terrain lighting
    // and the visible sun/moon, keeping atmospheric tint consistent across both consumers.
    SkyState pathSky = skyState(worldPush);
    CelestialLight pathCelestialLight = dominantCelestialLight(pathSky, transmittanceLut);
    celestialLight = pathCelestialLight;
    // The path integral is ACEScg end to end; sky.slang works in linear BT.709, so this is the one seam.
    celestialLight.illuminance = bt709ToAcesCg(celestialLight.illuminance);
    // Pass A stores any primary dielectric interface emission here before Pass B overwrites outImage.
    float3 primaryInterfaceEmission = outImage.Load(pix).rgb;
    uint spp = max(worldPush.spp, 1u);
    float3 frameRadiance = float3(0.0, 0.0, 0.0);
    bool restirWritten = false;
    float3 prefixRadiance = float3(0.0, 0.0, 0.0);
    float prefixTransmittance = 1.0;
    float pixelPrefixTransmittance = 1.0;
    bool prefixComputed = false;
    uint recordIndex = pixelIndex;
    [loop]
    for (uint leaf = 0u; leaf < MAX_PATH_SEGMENTS; ++leaf) {
        PackedPathSegment packed = (leaf == 0u) ? firstPacked : queue[recordIndex];
        bool primaryOpaqueCached = (leaf == 0u)
                && ((packed.pathFlags & PATH_FLAG_PRIMARY_OPAQUE_CACHED) != 0u);
        PathSegment segment;
        if (primaryOpaqueCached) {
            float2 cone = unpackHalf2(packed.rayCone);
            segment = makePathSegment(packed.ro, octDecode(unpackUnorm16x2(packed.rd)),
                    float3(1.0, 1.0, 1.0), makeMediumStack(airMedium()),
                    cone.x, cone.y, packed.seed, 0, true);
        } else {
            segment = unpackPathSegment(packed);
        }
        // The primary pass queues only the two bounce-1 branches from the first dielectric. Both start
        // at that interface, so the camera-to-interface prefix is the one segment neither branch traces.
        // Reconstruct the camera ray from this pixel and composite the weather media over that prefix
        // once per pixel; deeper bounce records must not receive it again.
        bool hasPrefix = segment.bounce == 1;
        if (hasPrefix && !prefixComputed) {
            prefixComputed = true;
            float2 size = float2(dimensions);
            float2 uv = (float2(dispatchIndex) + 0.5) / size;
            float2 ndc = (uv + worldPush.jitter / size) * 2.0 - 1.0;
            float3 camOrigin = primaryRayOrigin(ndc);
            float3 camDir = primaryRayDir(ndc);
            float prefixDistance = max(dot(segment.ro - camOrigin, camDir), 0.0);
            if (prefixDistance > 0.0) {
                bool submerged = (worldPush.flags & 1u) != 0u;
                if (!submerged && (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush))) {
                    WeatherMediaAces prefixMedia = weatherCameraMediaActive(worldPush)
                            ? sampleCameraMedia(dispatchIndex)
                            : evaluateSecondaryMedia(camOrigin, camDir, prefixDistance,
                                    segment.rayConeSpread, pathSky, pathCelestialLight,
                                    dispatchIndex);
                    prefixRadiance = prefixMedia.color;
                    prefixTransmittance = prefixMedia.transmittance;
                    pixelPrefixTransmittance = prefixTransmittance;
                }
                if (submerged) {
                    float3 waterExt = waterExtinction(worldPush.waterParams.xyz);
                    float surfaceY = worldPush.camOffset.y + max(worldPush.waterAnchor.w, 0.0);
                    float skyVis = waterSegmentSkyVisibility(camOrigin, camDir, prefixDistance,
                            true, surfaceY);
                    float3 localWaterSky = computeWaterSkyRadiance(pathSky, pathCelestialLight) * skyVis;
                    if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                        float depth = waterDepthAtSurface(camOrigin, camDir, prefixDistance, surfaceY);
                        float3 directFill = bt709ToAcesCg(pathCelestialLight.illuminance)
                                * (weatherShaftTransmittance(worldPush) * WATER_DIRECT_FILL * skyVis);
                        prefixRadiance += waterInScatterDepth(localWaterSky, directFill, waterExt,
                                depth, prefixDistance);
                        prefixRadiance += waterGodRayShafts(camOrigin, camDir, 0.0, prefixDistance,
                                surfaceY, true, pathCelestialLight, waterExt, true);
                    } else {
                        prefixRadiance += waterInScatter(localWaterSky, waterExt,
                                waterDepthAtMidpoint(camOrigin, camDir, prefixDistance),
                                prefixDistance);
                    }
                }
            }
        }
        bool restirGiNonOwnerCached = false;
        bool restirGiNonOwnerCovered = false;
        [loop]
        for (uint s = 0u; s < spp; ++s) {
            frameRadiance += tracePath(segment, packed, primaryOpaqueCached,
                    uint2(pix), dimensions, pixelIndex,
                    s + leaf * spp, pathSky, pathCelestialLight,
                    hasPrefix ? prefixRadiance : float3(0.0),
                    hasPrefix ? prefixTransmittance : 1.0, restirWritten,
                    restirGiNonOwnerCached, restirGiNonOwnerCovered);
        }
        if (packed.nextRecord == PATH_NO_NEXT) {
            break;
        }
        recordIndex = packed.nextRecord;
    }
    // Add any primary dielectric interface emission carried from Pass A once per pixel, attenuated
    // by the camera-to-interface weather prefix and scaled so the final /spp store preserves energy.
    if (max(primaryInterfaceEmission.r, max(primaryInterfaceEmission.g, primaryInterfaceEmission.b)) > 0.0) {
        frameRadiance += primaryInterfaceEmission * pixelPrefixTransmittance * float(spp);
    }
    // Pixels whose primary segment did not reach an eligible opaque hit (sky, dielectrics, particles,
    // far LOD, or emitter NIS disabled) clear their history slot so stale reservoirs are never reused.
    if (restirActive() && !restirWritten) {
        restirStoreRecord(pixelIndex, restirEmptyRecord(worldPush.frameIndex));
    }
    // Pre-exposure is applied here and nowhere else: the entire path-traced result above is in absolute
    // scene units, and only the fp16 store is normalized.
    //
    // outImage is rgba16f, so anything over 65504 would round to +inf and propagate as NaN
    // through the denoiser. Pre-exposed, it only bites when a pixel would render >65504x mid-grey — the
    // sun mid-transition, a firefly off a tiny emitter — and ACES 2.0 renders anything a few EV over
    // white as white, so it costs nothing visible.
    float3 stored = frameRadiance * (worldPush.preExposure / float(spp));
    outImage[pix] = float4(clamp(stored, float3(0.0), float3(HALF_MAX)), 1.0);
}
