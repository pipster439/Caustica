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
import rain;
import godrays;

// The moon enters through a narrow refracted cone and is multiply scattered before it reaches a
// submerged receiver. The single-scatter hemisphere conversion omits that concentration and the
// multiple-scattering tail, so the direct term uses a bounded gain to keep the water ambient visible.
static const float WATER_MOON_AMBIENT_GAIN = 8.0;
static const float WATER_SHAFT_MAX_DISTANCE = 48.0;
static const float WATER_SHAFT_GAIN = 0.14;
static const float WATER_DIRECT_FILL = 0.03;

/**
 * Underwater light shafts: shadow-traced single scattering of the wave-refracted celestial light
 * along a water segment. The wave field bends each sample's light direction, and at High quality a
 * finite-difference landing focus concentrates the beam under wave crests. Each sample attenuates
 * through the water column above it with the biome's per-channel extinction, tinting deep shafts.
 * The result is ACEScg in-scattered radiance integrated over the segment.
 */
[noinline]
float3 waterGodRayShafts(float3 ro, float3 rd, float tMin, float tMax, float surfaceY,
                         bool surfaceValid, CelestialLight light, float3 extinction,
                         bool allowShafts) {
    if (!allowShafts || !surfaceValid || !weatherUnderwaterGodRaysEnabled(worldPush)
            || dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) <= 0.0
            || light.dir.y <= 0.02) {
        return float3(0.0);
    }
    float start = max(tMin, 0.0);
    float end = min(max(tMax, 0.0), start + WATER_SHAFT_MAX_DISTANCE);
    if (end <= start) {
        return float3(0.0);
    }
    int quality = clamp(int(worldPush.weatherGodRays.y), 0, 2);
    int samples = quality == 0 ? 2 : (quality == 1 ? 4 : 8);
    float span = end - start;
    float dt = span / float(samples);
    float strength = max(worldPush.weatherGodRays.z, 0.0);
    float3 shaftGain = bt709ToAcesCg(light.illuminance)
            * (weatherShaftTransmittance(worldPush) * strength * WATER_SHAFT_GAIN);
    float3 sigmaT = max(extinction, float3(0.0));
    float sigmaShaft = max((sigmaT.r + sigmaT.g + sigmaT.b) * (1.0 / 3.0), 1.0e-4) * 0.65;
    float tWave = worldPush.waterParams.w;
    float frameJitter = weatherHash13(ro * 0.73 + rd * 9.17
            + float(worldPush.frameIndex & 1023u) * 0.618);
    float transmittance = 1.0;
    float3 result = float3(0.0);
    for (int i = 0; i < samples; i++) {
        float frac = (float(i) + frameJitter) / float(samples);
        float t = start + span * frac;
        float3 p = ro + rd * t;
        float depth = max(surfaceY - p.y, 0.0);
        float2 xz = p.xz + worldPush.waterAnchor.xy;
        float3 sampleDir;
        float focus = 1.0;
        if (quality == 0) {
            sampleDir = waterRefractedLightDir(light.dir, float3(0.0, 1.0, 0.0));
        } else {
            float2 grad = waterWaveGrad(xz, tWave, 0.35);
            float3 waveNormal = normalize(float3(-grad.x, 1.0, -grad.y));
            sampleDir = waterRefractedLightDir(light.dir, waveNormal);
            if (quality >= 2 && depth > 0.05) {
                float eps = 0.25;
                float2 gx = waterWaveGrad(xz + float2(eps, 0.0), tWave, 0.35);
                float2 gz = waterWaveGrad(xz + float2(0.0, eps), tWave, 0.35);
                float2 p0 = causticLandingFromGrad(xz, -light.dir, depth, WATER_IOR, grad);
                float2 px = causticLandingFromGrad(xz + float2(eps, 0.0), -light.dir, depth,
                        WATER_IOR, gx);
                float2 pz = causticLandingFromGrad(xz + float2(0.0, eps), -light.dir, depth,
                        WATER_IOR, gz);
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

public struct WorldWeatherShadowTracer : IWeatherShadowTracer {
    public VisibilityResult traceWeatherShadow(float3 origin, float3 dir, float tmax, bool excludeSelf) {
        return visibility(origin, dir, tmax,
                excludeSelf ? CULL_SECONDARY_NO_SELF : CULL_SECONDARY);
    }
};

[noinline]
float3 weatherGodRayShafts(float3 ro, float3 rd, float tMin, float tMax, SkyState sky,
                           CelestialLight light, bool allowShafts) {
    WorldWeatherShadowTracer tracer;
    return weatherGodRayShaftsImpl(ro, rd, tMin, tMax, sky, light, allowShafts, -1,
            cloudTransmittanceMap, tracer);
}

// Depth- and normal-aware bilateral upsample of the half-resolution camera fog/god-ray buffer.
// Full-resolution pixels weight neighboring half-resolution texels by bilinear (or 3x3 tent at High)
// coverage, by depth similarity to the pixel's own camera-segment distance, and by surface-normal
// agreement, so foreground silhouettes do not bleed fog or shafts onto background pixels. Returns
// valid=false when no neighbor matches the pixel's depth and normal (a silhouette hole); the caller
// then evaluates that pixel on the full-resolution path instead of accepting a mismatched tap.
WeatherMediaAces sampleHalfResFogMedia(uint2 pix, float tFull, out bool valid) {
    WeatherMediaAces result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    valid = false;
    uint renderW, renderH, halfW, halfH;
    gDepth.GetDimensions(renderW, renderH);
    fogHalfRes.GetDimensions(halfW, halfH);
    if (renderW == 0u || renderH == 0u || halfW == 0u || halfH == 0u) {
        return result;
    }
    float3 fullN = gNormal[pix].xyz;
    float fullNLen2 = dot(fullN, fullN);
    bool fullSky = fullNLen2 <= 1.0e-8;
    if (!fullSky) {
        fullN *= rsqrt(fullNLen2);
    }
    float2 uv = (float2(pix) + 0.5) / float2(renderW, renderH);
    float2 hcoord = uv * float2(halfW, halfH) - 0.5;
    int halfQuality = weatherFogHalfResQuality(worldPush);
    int2 maxCoord = int2(int(halfW) - 1, int(halfH) - 1);
    float4 accum = float4(0.0);
    float weightSum = 0.0;
    float bestWeight = 0.0;
    if (halfQuality >= 2) {
        int2 center = int2(floor(hcoord + 0.5));
        for (int dy = -1; dy <= 1; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                int2 coord = clamp(center + int2(dx, dy), int2(0), maxCoord);
                float2 tc = float2(center) + float2(dx, dy);
                float2 dist = abs(tc - hcoord);
                float bw = max(0.0, 1.0 - dist.x) * max(0.0, 1.0 - dist.y);
                if (bw <= 0.0) {
                    continue;
                }
                float tSample = fogHalfResDepth[coord];
                float sigma = max(0.02 * max(min(tFull, tSample), 1.0), 0.25);
                float depthW = saturate(1.0 - abs(tSample - tFull) / sigma * 0.25);
                depthW *= depthW;
                if (depthW <= 0.0) {
                    continue;
                }
                float3 halfN = fogHalfResNormal[coord].xyz;
                float halfNLen2 = dot(halfN, halfN);
                bool halfSky = halfNLen2 <= 1.0e-8;
                float normalW;
                if (fullSky && halfSky) {
                    normalW = 1.0;
                } else if (fullSky != halfSky) {
                    normalW = 0.0;
                } else {
                    normalW = smoothstep(0.65, 0.95, dot(fullN, halfN * rsqrt(halfNLen2)));
                }
                float w = bw * depthW * normalW;
                if (w > 0.0) {
                    accum += fogHalfRes[coord] * w;
                    weightSum += w;
                    bestWeight = max(bestWeight, w);
                }
            }
        }
    } else {
        int2 base = int2(floor(hcoord));
        float2 f = frac(hcoord);
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                int2 coord = clamp(base + int2(dx, dy), int2(0), maxCoord);
                float bw = (dx == 0 ? 1.0 - f.x : f.x) * (dy == 0 ? 1.0 - f.y : f.y);
                if (bw <= 0.0) {
                    continue;
                }
                float tSample = fogHalfResDepth[coord];
                float sigma = max(0.02 * max(min(tFull, tSample), 1.0), 0.25);
                float depthW = saturate(1.0 - abs(tSample - tFull) / sigma * 0.25);
                depthW *= depthW;
                if (depthW <= 0.0) {
                    continue;
                }
                float3 halfN = fogHalfResNormal[coord].xyz;
                float halfNLen2 = dot(halfN, halfN);
                bool halfSky = halfNLen2 <= 1.0e-8;
                float normalW;
                if (fullSky && halfSky) {
                    normalW = 1.0;
                } else if (fullSky != halfSky) {
                    normalW = 0.0;
                } else {
                    normalW = smoothstep(0.65, 0.95, dot(fullN, halfN * rsqrt(halfNLen2)));
                }
                float w = bw * depthW * normalW;
                if (w > 0.0) {
                    accum += fogHalfRes[coord] * w;
                    weightSum += w;
                    bestWeight = max(bestWeight, w);
                }
            }
        }
    }
    if (weightSum > 1.0e-5 && bestWeight > 1.0e-3) {
        accum /= weightSum;
        float preExposure = max(worldPush.preExposure, 1.0e-6);
        result.color = accum.rgb / preExposure;
        result.transmittance = saturate(accum.a);
        valid = true;
    }
    return result;
}

// Full-resolution camera fog/shaft evaluation for the few silhouette pixels whose half-resolution
// neighborhood contains no depth- and normal-compatible tap. Kept out of line so the common
// half-resolution branch does not carry the fog march's register pressure.
[noinline]
WeatherMediaAces fullResFogFallback(float3 ro, float3 rd, float tScene, SkyState sky,
                                    CelestialLight light, bool allowShafts) {
    int quality = clamp(int(worldPush.weatherFogExtra.x), 0, 2);
    float fogLimit = min(max(worldPush.weatherFog.w, 0.0), tScene);
    WorldWeatherShadowTracer tracer;
    WeatherFogSample fog = weatherMarchFogWithQuality(ro, rd, 0.0, fogLimit, worldPush, sky, light,
            allowShafts, skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap, quality, tracer);
    float3 shafts = weatherGodRayShafts(ro, rd, 0.0, tScene, sky, light, allowShafts);
    WeatherMediaAces result;
    result.color = bt709ToAcesCg(fog.color + shafts);
    result.transmittance = fog.transmittance;
    return result;
}

// Atmospheric transmittance LUT (RtSkyLut), also bound to world.rmiss at the same binding: raygen reads it
// to colour the NEE sun/moonlight, the miss shader reads it to tint the visible discs and stars.
public float3 tracePath(PathSegment seg, uint2 pix, uint2 dimensions, uint pixelIndex,
                        uint sampleIndex, SkyState pathSky,
                        CelestialLight pathCelestialLight, float3 waterSkyRadiance,
                        float3 prefixRadiance,
                        float prefixTransmittance,
                        inout bool restirWritten,
                        inout bool restirGiWritten,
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
    int rrStart = maxBounces <= 3 ? 1 : 2;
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
    float3 waterDirectFill = weatherUnderwaterGodRaysEnabled(worldPush)
            ? bt709ToAcesCg(pathCelestialLight.illuminance)
                    * (weatherShaftTransmittance(worldPush) * WATER_DIRECT_FILL)
            : float3(0.0);
    // Sky-disc gate (see world.rmiss): the sun/moon disc is shown to the primary ray and to rays spawned
    // by a specular/dielectric bounce (mirror reflections + refractions of the sun/moon), but hidden from
    // diffuse-sampled continuation rays — those are already covered by the sun NEE, so the tiny disc
    // would be a double-counted firefly. Reset true on every specular/water bounce, false on a diffuse one.
    bool showCelestial = seg.showCelestial;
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
    for (int bounce = seg.bounce; bounce <= maxBounces; bounce++) {
        // Radiance SBT records run any-hit only for true alpha cutout. Translucent/water go straight to
        // closest-hit for dielectric handling. Geometry is double-sided; the chit flips the normal.
        // Primary (bounce 0) is the camera ray (CULL_PRIMARY): sees particles but not the first-person
        // player. Bounce rays are secondary (CULL_SECONDARY): exclude particles, include the player.
#ifdef CAUSTICA_ENABLE_EXT_SER
        // SER lifetime phase: keep paths that are not roulette-eligible, paths that may terminate via
        // roulette, and paths guaranteed to end at the bounce cap in separate coherence groups.
        uint pathPhaseHint = bounce >= maxBounces ? 2u : (bounce >= rrStart ? 1u : 0u);
        traceRadianceReordered(bounce == 0 ? CULL_PRIMARY : CULL_SECONDARY, ro, 0.0, rd, 10000.0,
                               showCelestial, rayConeWidth, rayConeSpread, pathPhaseHint,
                               medium.current.water);
#else
        traceRadiance(bounce == 0 ? CULL_PRIMARY : CULL_SECONDARY, ro, 0.0, rd, 10000.0,
                      showCelestial, rayConeWidth, rayConeSpread, medium.current.water);
#endif

        bool miss = payload.hitT < 0.0;
        bool skipDirectLighting = bounce == giSkipDirectBounce;
        bool skyFillRay = underwaterSkyFill;
        underwaterSkyFill = false;
        if (miss && medium.current.water) {
            // A ray still in water should leave through a water interface. A miss instead means the
            // streamed/open volume has no known exit; do not reinterpret that unknown region as air
            // and reveal sky. Fill the unknown depth with the same bounded in-scatter the visible
            // medium uses, so deep water stays blue-green instead of collapsing to black.
            float missDistance = WATER_MISS_SCATTER_DISTANCE;
            if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                float depth = waterSurfaceValid
                        ? waterDepthAtSurface(ro, rd, missDistance, waterSurfaceY) : 0.0;
                L += throughput * (waterInScatterDepth(waterSkyRadiance, waterDirectFill,
                        medium.current.extinction, depth, missDistance)
                        + waterGodRayShafts(ro, rd, 0.0, missDistance, waterSurfaceY,
                                waterSurfaceValid, pathCelestialLight,
                                medium.current.extinction, bounce <= 1));
            } else {
                L += throughput * waterInScatter(waterSkyRadiance, medium.current.extinction,
                        waterDepthAtMidpoint(ro, rd, missDistance), missDistance);
            }
            break;
        }

        float segmentT = miss ? 10000.0 : payload.hitT;
        if (!miss) {
            // A segment inside water gains isotropic in-scattered sky light before its throughput is
            // attenuated. This is the term that keeps unlit underwater geometry readable; it is bounded by
            // the ambient radiance and disappears outside a participating medium.
            if (medium.current.water) {
                if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                    float depth = waterSurfaceValid
                            ? waterDepthAtSurface(ro, rd, payload.hitT, waterSurfaceY) : 0.0;
                    L += throughput * (waterInScatterDepth(waterSkyRadiance, waterDirectFill,
                            medium.current.extinction, depth, payload.hitT)
                            + waterGodRayShafts(ro, rd, 0.0, payload.hitT, waterSurfaceY,
                                    waterSurfaceValid, pathCelestialLight,
                                    medium.current.extinction, bounce <= 1));
                } else {
                    L += throughput * waterInScatter(waterSkyRadiance, medium.current.extinction,
                            waterDepthAtMidpoint(ro, rd, payload.hitT), payload.hitT);
                }
            }
            // Beer-Lambert: attenuate along the segment just travelled by the medium it lay inside. Applies
            // to every hit reached while inside a volume dielectric (its own exit face, or whatever content
            // lies within it), shifting the transmitted radiance with distance. Air's extinction is zero, so
            // the ordinary case costs one comparison.
            if (any(medium.current.extinction > 0.0)) {
                throughput *= exp(-medium.current.extinction * payload.hitT);
            }
        }

        // Volumetric clouds, height fog, and cave dust occupy the air segment that ended at this hit
        // or escaped to the sky. world.rmiss returns clear-sky radiance only; compositing media here in
        // raygen lets the single-scattering shaft term trace shadow rays through the scene.
        if (!medium.current.water
                && (weatherCloudsEnabled(worldPush) || weatherAnyFogEnabled(worldPush))) {
            bool allowShafts = bounce == 0 && rayConeSpread < 0.25;
            bool cameraHalfRes = bounce == 0 && weatherFogHalfResActive(worldPush)
                    && weatherAnyFogEnabled(worldPush);
            if (cameraHalfRes) {
                bool fogValid = false;
                WeatherMediaAces fog = sampleHalfResFogMedia(pix, segmentT, fogValid);
                if (!fogValid) {
                    fog = fullResFogFallback(ro, rd, segmentT, pathSky, pathCelestialLight,
                            allowShafts);
                }
                WeatherMediaSample clouds = weatherCompositeSegmentCloudOnly(ro, rd, segmentT,
                        worldPush, pathSky, pathCelestialLight, rayConeSpread,
                        skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap);
                WeatherMediaAces merged = weatherMergeFogCloudsAces(fog.color, fog.transmittance,
                        clouds, ro, worldPush);
                float3 weatherRadiance = merged.color;
                if (miss) {
                    float3 sky = skipDirectLighting ? float3(0.0) : payloadSky();
                    L += throughput * (weatherRadiance + merged.transmittance * sky);
                    break;
                }
                L += throughput * weatherRadiance;
                throughput *= merged.transmittance;
            } else {
                WorldWeatherShadowTracer weatherTracer;
                WeatherMediaSample weather = weatherCompositeSegment(
                        ro, rd, segmentT, worldPush, pathSky, pathCelestialLight, rayConeSpread,
                        allowShafts, skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap,
                        weatherTracer);
                float3 weatherRadiance = bt709ToAcesCg(weather.color
                        + weatherGodRayShafts(ro, rd, 0.0, segmentT, pathSky, pathCelestialLight,
                                allowShafts));
                if (miss) {
                    float3 sky = skipDirectLighting ? float3(0.0) : payloadSky();
                    L += throughput * (weatherRadiance + weather.transmittance * sky);
                    break;
                }
                L += throughput * weatherRadiance;
                throughput *= weather.transmittance;
            }
        }
        if (miss) {
            // world.rmiss writes clear-sky radiance (gradient + sun/moon disc + stars) into the payload's
            // surface words as a full float3, so this is absolute scene units with nothing to undo. The
            // packed show-celestial flag decides whether this path segment may see the bright disc.
            // GI already includes sky misses (attenuated by the same weather transmittance when weather
            // media are active), so the main path skips the duplicate sky term there; weather media
            // still adds its in-scatter and breaks above.
            if (!skipDirectLighting) {
                L += throughput * payloadSky();
            }
            break;
        }

        float3 n = payloadNormal(); // oriented toward the incoming ray by the closest-hit
        float3 hitPos = ro + rd * payload.hitT;
        rayConeWidth = max(rayConeWidth + rayConeSpread * max(payload.hitT, 0.0), RAY_CONE_MIN_WIDTH);
        uint material = payloadMaterial();
        int hitDepth = indirectDepth++;
        bool farLod = payloadFarLod();

        // ---- Dielectric interface: water, stained glass, ice. ONE handler and one behaviour — every
        // dielectric is a volume. Fresnel from the relative index across the face, then reflect or
        // refract; no diffuse response and no sun NEE, because the surface is specular. Transmission
        // pushes or pops a participating medium, and the segment travelled inside it is attenuated by
        // that medium's extinction rather than by a tint multiply at the interface.
        //
        // Water is the only material that adds anything: the animated wave normal, and a medium marked
        // for the caustic term. Which side of the face we are on comes from the geometry
        // (payloadDielectricEntering), so a stray or missing face cannot desync the medium for the rest
        // of the path.
        if (material == MATERIAL_WATER || material == MATERIAL_DIELECTRIC) {
            if ((worldPush.flags & WORLD_FLAG_DIELECTRIC_EMISSION) != 0u) {
                float dielectricEmission = payloadEmission();
                if (dielectricEmission > 0.0) {
                    L += throughput * payloadAlbedo() * dielectricEmission;
                }
            }
            // A dielectric has no local shading term. At the path cap its continuation cannot be traced,
            // so avoid computing an unused Fresnel choice, medium update, and roulette step.
            if (bounce >= maxBounces) {
                break;
            }
            bool isWater = material == MATERIAL_WATER;
            bool entering = payloadDielectricEntering();
            float3 tint = payloadAlbedo();
            float transmission = clamp(payloadTransmission(), 0.0, 1.0);

            // Ripple the (near-flat) surface normal before any Fresnel/guide use → glints, broken
            // reflections, wobbling refraction. The wave domain is world-stable: rebased hit XZ plus the
            // pushed anchor (terrain origin mod 4096) survives the per-move terrain rebase.
            float3 geometricNormal = n; // unrippled; ray origins offset along this
            if (isWater && waterWaves) {
                float2 waterDomain = hitPos.xz + worldPush.waterAnchor.xy;
                float waterFootprint = rayConeWidth / max(abs(dot(-rd, geometricNormal)), 0.2);
                n = applyWaterWaves(geometricNormal, waterDomain,
                                    worldPush.waterParams.w, waterFootprint);
            }
            // Wave-tilted refraction blurs the transmitted image: widen only the transmitted ray's
            // cone so underwater texture LOD softens with the wave slope while the reflected lobe
            // keeps its sharp mirror cone.
            float refractedConeSpread = rayConeSpread;
            if (isWater && waterWaves && weatherUnderwaterGodRaysEnabled(worldPush)) {
                float blurScale = 0.35 + 0.20 * clamp(worldPush.weatherGodRays.y, 0.0, 2.0);
                refractedConeSpread = max(refractedConeSpread,
                        (0.015 + length(n - geometricNormal) * 0.55) * blurScale);
            }

            // The medium this face opens into, and the one it returns to on the way out — which is what
            // the stack remembers.
            Medium entered = makeDielectricMedium(isWater, max(payloadIor(), 1.0), tint, transmission);
            float etaI = medium.current.ior;
            float etaT = entering ? entered.ior : medium.outer.ior;

            // Rough dielectric interfaces sample a GGX microfacet normal from the material's linear
            // roughness; smooth materials keep the macro normal as a delta interface.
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

            float cosI = clamp(dot(-rd, interfaceNormal), 0.0, 1.0);
            float F = fresnelDielectric(cosI, etaI, etaT);
            float3 transmittedDir = refract(rd, interfaceNormal, etaI / etaT);
            if (dot(transmittedDir, n) > 0.0) {
                transmittedDir = float3(0.0);
            }
            // A dielectric still reflects nearby point emitters. NEE is evaluated once at the
            // interface, before the stochastic reflection/transmission branch, so the reflected
            // highlight does not depend on which continuation was sampled. The finite GGX width
            // keeps a smooth water surface from producing a delta-light firefly. Far LOD water skips
            // this local-light pass and keeps only celestial/sky/weather lighting.
            if ((!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u)
                    && dynamicLightsActive()) {
                float specularRoughness = max(payloadRoughness(), isWater ? 0.03 : 0.02);
                L += throughput * shadeDynamicLightsNeeUnderwater(hitPos, n, -rd,
                        float3(0.0), float3(F), specularRoughness, false, seed,
                        medium.current.water, medium.current.extinction);
            }
            // Lightning specular glint on water/puddles: wet and water interfaces use a tight GGX lobe
            // so a flash produces a crisp transient highlight while the reflection ray also sees the
            // flashing storm sky and lightning-lit terrain.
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
            // The translucent terrain layer is recessed by TRANSLUCENT_INSET (RtTerrainMesher), so a
            // glass/ice face touching a slab or stair sits a hair behind that neighbour's surface. A full
            // SURF_BIAS would restart the transmitted ray past the neighbour and see through it. Water
            // comes from the fluid mesher, which applies no inset, so it takes the ordinary bias.
            float transmitBias = isWater ? SURF_BIAS : INSET_TRANSMIT_BIAS;

            bool chooseReflection = dot(transmittedDir, transmittedDir) <= 0.0 || rndf(seed) < F;
            float3 incidentDir = rd;
            if (chooseReflection) {
                // A forced reflection (microfacet TIR) samples the branch with probability 1 instead
                // of F, so weight it by F to keep the estimator unbiased.
                if (dot(transmittedDir, transmittedDir) <= 0.0) {
                    throughput *= F;
                }
                rd = reflectedDir;
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, SURF_BIAS);
            } else {
                rd = normalize(transmittedDir);
                ro = offsetSurfaceOrigin(hitPos, geometricNormal, rd, transmitBias);
                rayConeSpread = refractedConeSpread;
                // Sky fill from an underwater diffuse receiver leaves through the wave surface: focus
                // it once at the exit point with the chromatic caustic field. Celestial direct light
                // already carries its own caustic through NEE and the sun disc is hidden on diffuse
                // rays, so this term never double-counts the direct sun. waterCaustic expects the
                // direction and distance from the underwater receiver to the surface, which are the
                // incoming ray and segmentT before refraction overwrites rd.
                if (skyFillRay && isWater && !entering && medium.current.water) {
                    if (waterWaves) {
                        throughput *= waterCaustic(hitPos, incidentDir, segmentT);
                    }
                }
                // Crossing into or out of the volume. Absorption is the medium's job from here, so the
                // tint is NOT also multiplied into the throughput — that would double-count it.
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
                // Specular interface: the continuation ray may see the sun/moon disc. A diffuse
                // sky-fill ray from an underwater receiver keeps the disc hidden because the
                // receiver's NEE already accounted for direct celestial light through the surface.
                showCelestial = true;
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

        // Particles (material == 2): camera-facing receiver billboard. The instance mask keeps particles
        // off secondary rays, so this only fires at bounce 0; they receive direct light and one diffuse
        // path continuation into the scene, and emissive fireflies add their HDR emitter luminance
        // directly while the dynamic light pool carries the scene illumination they cast.
        if (material == MATERIAL_PARTICLE) {
            float3 albedo = payloadAlbedo();
            float particleEmission = payloadEmission();
            if (particleEmission > 0.0) {
                L += throughput * albedo * particleEmission;
            }

            float3 lightDir = celestialLight.dir;
            float lightHalfAngle = celestialLight.halfAngle;
            if (lightHalfAngle > 0.0) {
                lightDir = sampleCelestialDisc(lightDir, lightHalfAngle, seed);
            }
            float radianceWeight = celestialRadianceWeight(celestialLight, lightDir);
            // Billboards are effectively two-sided receivers. Bias from the side facing the light; shadow
            // rays exclude particles anyway, but this keeps the origin sane when the light is behind the
            // camera side.
            float signedNdl = dot(n, lightDir);
            float ndl = abs(signedNdl);
            if (hasCelestialLight && ndl > 0.0 && radianceWeight > 0.0) {
                float3 shadowOrigin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
                VisibilityResult shadow = visibility(shadowOrigin, lightDir, 10000.0);
                float3 vis = shadow.transmittance;
                // Water absorption is owned exclusively by the dielectric medium's Beer-Lambert
                // extinction; the water any-hit records only the crossing distance. Apply the same
                // depth attenuation and chromatic caustics to underwater particle receivers as to
                // underwater opaque surfaces.
                if (medium.current.water && shadow.waterHitT > 0.0) {
                    if (waterWaves) {
                        vis *= waterCaustic(shadowOrigin + lightDir * shadow.waterHitT,
                                lightDir, shadow.waterHitT);
                    }
                    vis *= exp(-medium.current.extinction * shadow.waterHitT);
                }
                vis *= weatherCelestialTransmittance(shadowOrigin, lightDir, worldPush,
                        cloudTransmittanceMap);
                vis *= radianceWeight;
                if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                    L += throughput * albedo * INV_PI * celestialLight.illuminance * ndl * vis;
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
                        L += throughput * albedo * INV_PI
                                * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                                * flashNdl * flashVis;
                    }
                }
            }

            // RIS direct lighting from block emitters (lava, glowstone, torches, ...) — same reservoir
            // sampler as terrain/entities, but two-sided: a billboard has no back face, so light
            // striking either side of the quad should still land (matches the sun/moon NEE above).
            if (risOn) {
                float3 v = -rd;
                Reservoir r = risInitial(hitPos, n, v, rd, albedo, float3(0.0, 0.0, 0.0), 1.0,
                                         true, 0.0, pix, dimensions, seed, proposalSeed);
                L += throughput * shadeReservoirUnderwater(r, hitPos, n, v, rd, albedo,
                                                 float3(0.0, 0.0, 0.0), 1.0, true, 0.0,
                                                 medium.current.water, medium.current.extinction);
            }
            L += throughput * shadeDynamicLightsNeeUnderwater(hitPos, n, -rd, albedo,
                    float3(0.0, 0.0, 0.0), 1.0, true, seed,
                    medium.current.water, medium.current.extinction);

            if (bounce >= maxBounces) {
                break;
            }
            throughput *= albedo;
            ro = hitPos + n * SURF_BIAS;
            rd = cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse receiver: direct sun/moon was handled by NEE above
            underwaterSkyFill = medium.current.water;
            continue;
        }

        float3 albedo = payloadAlbedo();
        float sss = payloadSss(); // LabPBR SSS strength (0 when absent)
        float rough = clamp(payloadRoughness(), 0.0, 1.0);
        float metal = clamp(payloadMetalness(), 0.0, 1.0);
        float3 F0 = payload.f0;

        // Rain wetness and snow accumulation are applied here in raygen, after the hit position is
        // known. Secondary hits probe their own upward sky visibility so reflected/indirect surfaces
        // under roofs stay dry while open-sky surfaces stay wet; disabling the probe falls back to
        // reusing the primary guide exposure for every hit.
        if (!medium.current.water) {
            RainState rain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
            if (rainSurfaceResponseActive(rain)) {
                bool perHitProbe = (worldPush.flags & WORLD_FLAG_WETNESS_SECONDARY_PROBE) != 0u;
                bool primaryHit = bounce == 0 && hitDepth == 0;
                float skyExposure = (perHitProbe && !primaryHit)
                        ? rainSkyExposureFromPosition(hitPos)
                        : rainSkyExposureFromGuideDepth();
                float3 geometricNormal = normalize(float3(n.x, rainPayloadGeometricNormalY(payload), n.z));
                if (dot(geometricNormal, geometricNormal) <= 1.0e-6) {
                    geometricNormal = n;
                }
                RainSurface wet = rainApplySurfaceWetness(rain, MATERIAL_OPAQUE, albedo, F0, rough,
                        metal, n, geometricNormal, hitPos, skyExposure, rainPayloadPorosity(payload));
                albedo = wet.albedo;
                F0 = wet.f0;
                rough = wet.roughness;
                metal = wet.metalness;
                n = wet.normal;
            }
        }

        float3 p = hitPos + n * SURF_BIAS;
        float3 v = -rd; // view direction (toward the camera / incoming ray)

        // Material split. Metals tint F0 by albedo and have no diffuse lobe; dielectrics use a fixed
        // 0.04 F0, sourced from the chit (LabPBR custom/metal F0, or the dielectric default it applies).
        // Unresolvably tight lobes become exact delta mirrors; everything else keeps its authored value.
        // Snapping to 0 also propagates into the guide buffers, which is what tells RR to hold the
        // reflection sharp instead of accumulating it as a glossy lobe.
        bool exactSpecular = isDeltaAlpha(rough);
        rough = exactSpecular ? 0.0 : rough;
        float3 diffAlb = albedo * (1.0 - metal);

        // Emissive surfaces (lava, glowstone, torches, ...) add radiance directly, colored by albedo.
        // RIS emitter NEE: the direct-hit emission term is gated only for emitters RIS actually samples
        // (payload emitter-in-list bit) — and then only off diffuse continuation rays (showCelestial
        // false), which the previous vertex's RIS already accounted for; the primary ray and
        // specular/dielectric bounces (showCelestial true) still add it, since no emitter NEE happened
        // along those. Emitters NOT in the light buffer (sparse/sub-threshold footprints, entities) are
        // never NEE-sampled, so they always gather — bit-identical to the no-NEE path, no energy lost.
        // Emission is already the full HDR luminance (look-package baseline or absolute cd/m² override
        // multiplier baked in Java at material-compile time — see MaterialHeader.features packing).
        float emission = payloadEmission();
        // One gate drives both the RIS call below and the direct-hit emission suppression here. They must
        // agree: gateEmitter exists only because RIS already accounted for this emitter, so a bounce where
        // RIS is skipped must also gather emission directly or that light is lost outright.
        bool localRisOn = risOn && !farLod;
        bool gateEmitter = localRisOn && payloadEmitterInList();
        if (!skipDirectLighting && emission > 0.0 && (!gateEmitter || showCelestial)) {
            L += throughput * albedo * emission;
        }

        // NEE: direct light from the dominant celestial body (sun by day, moon by night) — Lambert
        // diffuse + GGX specular, one shadow ray. The sample is uniform inside the same spherical cap
        // world.rmiss draws, so the visible disc and the reflected highlight share one angular size.
        // celestialRadianceWeight carries the sun's limb darkening and the moon's phase mask; its mean
        // over the disc is one, so the look package's total irradiance remains the energy anchor.
        float3 lightDir = celestialLight.dir;
        float lightHalfAngle = celestialLight.halfAngle;
        if (lightHalfAngle > 0.0) {
            lightDir = sampleCelestialDisc(lightDir, lightHalfAngle, seed);
        }
        float radianceWeight = celestialRadianceWeight(celestialLight, lightDir);
        float ndl = max(0.0, dot(n, lightDir));
        if (!skipDirectLighting && hasCelestialLight && ndl > 0.0 && radianceWeight > 0.0) {
            VisibilityResult shadow = visibility(p, lightDir, 10000.0);
            float3 vis = shadow.transmittance;
            // Underwater receiver whose shadow ray crossed the water surface. The water any-hit only
            // records the nearest crossing distance (waterHitT) and never multiplies a tint into the
            // shadow transmittance, so this single Beer-Lambert term carries the full per-channel
            // absorption of the traversed water column. Chromatic caustics focus the refracted light
            // through the same wave field before attenuation.
            if (medium.current.water && shadow.waterHitT > 0.0) {
                if (waterWaves) {
                    vis *= waterCaustic(p + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
                }
                vis *= exp(-medium.current.extinction * shadow.waterHitT);
            }
            // Cloud shadows belong only to the celestial NEE term. RIS/local emitters are sampled below
            // with their own visibility and are intentionally unaffected.
            vis *= weatherCelestialTransmittance(p, lightDir, worldPush, cloudTransmittanceMap);
            vis *= radianceWeight;
            if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
                float3 brdf = diffAlb * INV_PI; // Lambertian diffuse (f = albedo/PI)
                float3 h = normalize(lightDir + v);
                float ndh = max(0.0, dot(n, h));
                float ndv = max(1.0e-4, dot(n, v));
                float vdh = max(0.0, dot(v, h));
                float D = ggxD(ndh, rough);
                float G = ggxG1(ndv, rough) * ggxG1(ndl, rough); // separable Smith masking
                float3 F = fresnelSchlick(vdh, F0);
                brdf += (D * G) * F / (4.0 * ndv * ndl); // Cook–Torrance specular
                L += throughput * brdf * celestialLight.illuminance * ndl * vis;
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
                    L += throughput * flashBrdf
                            * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                            * flashNdl * flashVis;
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
                Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, false, activeSss,
                                         pix, dimensions, seed, proposalSeed);
                L += throughput * shadeReservoirUnderwater(r, hitPos, n, v, rd, diffAlb, F0,
                                                 rough, false, activeSss,
                                                 medium.current.water, medium.current.extinction);
            }
        }
        // Dynamic point lights use the same Cook–Torrance split as celestial NEE, with one uniformly
        // selected light per vertex and a finite support radius. Their shadow rays go through the same
        // TLAS, so held items and burning mobs cast real ray-traced shadows.
        if (!skipDirectLighting && (!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u)) {
            L += throughput * shadeDynamicLightsNeeUnderwater(hitPos, n, v, diffAlb, F0, rough,
                    false, seed, medium.current.water, medium.current.extinction);
        }

        // Thin-surface SSS transmission. Light entering from the back face scatters through toward the
        // viewer via a forward-biased HG phase (leaves/grass backlit by the sun glow when you look
        // through them toward the light source). Shadow ray fires from the back face to avoid
        // self-occlusion. cosT = dot(lightDir, rd): rd tracks the ray toward the sun when the sun is
        // behind the slab, giving cosT ≈ 1 → forward-scatter peak.
        if (!skipDirectLighting && sss > 0.0 && !farLod && hitDepth <= MAX_SSS_INDIRECT_DEPTH) {
            float backNdl = max(0.0, dot(-n, lightDir));
            if (hasCelestialLight && backNdl > 0.0) {
                VisibilityResult shadowBack = visibility(hitPos - n * SURF_BIAS, lightDir, 10000.0);
                float3 visB = shadowBack.transmittance;
                // Same single-source Beer-Lambert absorption and chromatic caustic as the front-face
                // NEE so underwater kelp/seagrass transmission flickers with the same light bands.
                if (medium.current.water && shadowBack.waterHitT > 0.0) {
                    if (waterWaves) {
                        visB *= waterCaustic(hitPos + lightDir * shadowBack.waterHitT,
                                lightDir, shadowBack.waterHitT);
                    }
                    visB *= exp(-medium.current.extinction * shadowBack.waterHitT);
                }
                visB *= weatherCelestialTransmittance(hitPos - n * SURF_BIAS, lightDir, worldPush,
                        cloudTransmittanceMap);
                visB *= radianceWeight;
                if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
                    float cosT = dot(lightDir, rd);
                    L += throughput * diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * backNdl * celestialLight.illuminance * visB;
                }
            }
        }

        // ReSTIR GI resamples the diffuse lobe's first bounce direct lighting and sky fill across
        // pixels and frames. Owner pixels compute/write the reservoir once per frame and scale the
        // estimate by spp; non-owner half-resolution pixels validate the previous owner record once
        // at sampleIndex 0, cache its coverage for the remaining samples of the pixel, and add the
        // estimate once. Invalid non-owner records fall back to the main-path bounce-1 direct lighting
        // below instead of darkening silhouettes or freshly reset frames.
        bool giCoveredDiffuse = false;
        if (restirGiActive() && bounce == 0 && hitDepth == 0 && !farLod && maxBounces >= 1
                && luminance(diffAlb) > 1.0e-4 && !exactSpecular) {
            RestirGiSettings giSettings = restirGiSettings();
            uint2 giRes = restirGiResolution(dimensions, giSettings);
            uint2 giCoord = restirGiCoord(pix, giSettings);
            if (giSettings.enabled && giRes.x > 0u && giRes.y > 0u
                    && giCoord.x < giRes.x && giCoord.y < giRes.y) {
                bool owner = restirGiOwner(pix, giSettings);
                bool giCovered = false;
                float3 giRadiance = float3(0.0);
                if (sampleIndex == 0u) {
                    giRadiance = shadeRestirGi(hitPos, n, medium.current,
                            rayConeWidth, rayConeSpread, pix, dimensions,
                            restirGiWritten, giCovered);
                    if (!owner) {
                        restirGiNonOwnerCached = true;
                        restirGiNonOwnerCovered = giCovered;
                    }
                } else if (owner) {
                    giCovered = true;
                } else if (restirGiNonOwnerCached) {
                    giCovered = restirGiNonOwnerCovered;
                }
                giCoveredDiffuse = giCovered;
                if (giCovered && sampleIndex == 0u) {
                    L += throughput * diffAlb * giRadiance * float(max(worldPush.spp, 1u));
                }
            }
        }

        // Preserve all local lighting at the terminal hit, but do not sample a continuation that the
        // bounce loop cannot trace.
        if (bounce >= maxBounces) {
            break;
        }

        // Indirect continuation: importance-sample the diffuse OR the GGX specular lobe, chosen by their
        // relative reflectance.
        float ps = exactSpecular && luminance(diffAlb) <= 1.0e-6
                       ? 1.0
                       : clamp(luminance(F0) / (luminance(F0) + luminance(diffAlb) + 1.0e-4), 0.1, 0.9);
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
            showCelestial = true; // specular lobe: this ray is a (glossy) mirror — show the disc
        } else {
            throughput *= diffAlb / (1.0 - ps);
            ro = p;
            rd = cosineDir(n, seed);
            rayConeSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
            showCelestial = false; // diffuse lobe: disc covered by NEE, hide it (anti-firefly)
            underwaterSkyFill = medium.current.water;
            if (giCoveredDiffuse) {
                giSkipDirectBounce = bounce + 1;
            }
        }

        // Russian roulette on deeper bounces: survive with prob = max channel, rescale survivors.
        if (bounce >= rrStart) {
            float q = clamp(max(throughput.r, max(throughput.g, throughput.b)), 0.02, 1.0);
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
    weatherLocalLightBuffers.lightBufAddr = pc.lightBufAddr;
    weatherLocalLightBuffers.lightGridCellAddr = pc.lightGridCellAddr;
    weatherLocalLightBuffers.lightGridSpanAddr = pc.lightGridSpanAddr;
    weatherLocalLightBuffers.lightLocalAliasAddr = pc.lightLocalAliasAddr;
    // Derive this dispatch's directional light once. The same transmittance LUT drives terrain lighting
    // and the visible sun/moon, keeping atmospheric tint consistent across both consumers.
    SkyState pathSky = skyState(worldPush);
    CelestialLight pathCelestialLight = dominantCelestialLight(pathSky, transmittanceLut);
    celestialLight = pathCelestialLight;
    // The path integral is ACEScg end to end; sky.slang works in linear BT.709, so this is the one seam.
    celestialLight.illuminance = bt709ToAcesCg(celestialLight.illuminance);
    // Water in-scatter uses the same upper-hemisphere sky radiance as the visible sky. Earth samples the
    // sky-view LUT once per dispatch; Nether and End take their dimension sky ambient directly from
    // weatherSkyAmbient, with a small starfield floor in the End to keep deep water readable.
    float3 waterSkyRadiance;
    if (pathSky.skyMode == SKY_MODE_EARTH) {
        waterSkyRadiance = bt709ToAcesCg(
                (skyViewRadiance(skyViewLut, float3(0.0, 1.0, 0.0), pathSky)
                        + pathSky.airglowLuminance) * weatherStormSkyScale(worldPush));
        // The sky LUT contains scattered moonlight but not the moon's direct irradiance. Underwater
        // geometry receives that irradiance through the surface, and its scattered fill is what keeps a
        // moonlit water column blue-green instead of taking the warm direct-light colour of the surfaces
        // around it. The water extinction still supplies the depth-dependent colour shift.
        if (pathCelestialLight.isMoon) {
            waterSkyRadiance += bt709ToAcesCg(pathCelestialLight.illuminance)
                    * (WATER_MOON_AMBIENT_GAIN * INV_PI);
        }
        // Starlight and airglow are present even at new moon, when the dominant-light branch has no
        // direct moon term. Treat the look package's star anchor as a weak hemispherical ambient so the
        // water column retains a readable blue-green floor instead of collapsing to black.
        waterSkyRadiance += bt709ToAcesCg(
                float3(pathSky.starLuminance * 0.25 + pathSky.airglowLuminance));
    } else {
        float3 ambientUp = weatherSkyAmbient(skyViewLut, float3(0.0, 1.0, 0.0), pathSky);
        if (pathSky.skyMode == SKY_MODE_END) {
            ambientUp += float3(END_STAR_LUMINANCE_CDM2 * 0.10);
        }
        waterSkyRadiance = bt709ToAcesCg(ambientUp);
    }
    uint2 dispatchIndex = DispatchRaysIndex().xy;
    uint2 dimensions = DispatchRaysDimensions().xy;
    int2 pix = int2(dispatchIndex);
    // Pass A stores any primary dielectric interface emission here before Pass B overwrites outImage.
    float3 primaryInterfaceEmission = outImage.Load(pix).rgb;
    uint spp = max(worldPush.spp, 1u);
    uint pixelIndex = dispatchIndex.y * dimensions.x + dispatchIndex.x;
    ConstPtr<PackedPathSegment> queue = ConstPtr<PackedPathSegment>(pc.pathQueueAddr);
    float3 frameRadiance = float3(0.0, 0.0, 0.0);
    bool restirWritten = false;
    bool restirGiWritten = false;
    float3 prefixRadiance = float3(0.0, 0.0, 0.0);
    float prefixTransmittance = 1.0;
    float pixelPrefixTransmittance = 1.0;
    bool prefixComputed = false;
    uint recordIndex = pixelIndex;
    for (uint leaf = 0u; leaf < MAX_PATH_SEGMENTS; ++leaf) {
        PackedPathSegment packed = queue[recordIndex];
        PathSegment segment = unpackPathSegment(packed);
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
                    if (weatherFogHalfResActive(worldPush) && weatherAnyFogEnabled(worldPush)) {
                        bool fogValid = false;
                        WeatherMediaAces fog = sampleHalfResFogMedia(dispatchIndex, prefixDistance,
                                fogValid);
                        if (!fogValid) {
                            fog = fullResFogFallback(camOrigin, camDir, prefixDistance, pathSky,
                                    pathCelestialLight, true);
                        }
                        WeatherMediaSample clouds = weatherCompositeSegmentCloudOnly(camOrigin, camDir,
                                prefixDistance, worldPush, pathSky, pathCelestialLight,
                                segment.rayConeSpread, skyViewLut, pc.dynamicLightAddr,
                                cloudTransmittanceMap);
                        WeatherMediaAces merged = weatherMergeFogCloudsAces(fog.color, fog.transmittance,
                                clouds, camOrigin, worldPush);
                        prefixRadiance = merged.color;
                        prefixTransmittance = merged.transmittance;
                        pixelPrefixTransmittance = prefixTransmittance;
                    } else {
                        WorldWeatherShadowTracer prefixTracer;
                        WeatherMediaSample prefix = weatherCompositeSegment(
                                camOrigin, camDir, prefixDistance, worldPush, pathSky,
                                pathCelestialLight, segment.rayConeSpread, true,
                                skyViewLut, pc.dynamicLightAddr, cloudTransmittanceMap,
                                prefixTracer);
                        prefixRadiance = bt709ToAcesCg(prefix.color
                                + weatherGodRayShafts(camOrigin, camDir, 0.0, prefixDistance, pathSky,
                                        pathCelestialLight, true));
                        prefixTransmittance = prefix.transmittance;
                        pixelPrefixTransmittance = prefixTransmittance;
                    }
                }
                if (submerged) {
                    float3 waterExt = waterExtinction(worldPush.waterParams.xyz);
                    if (weatherUnderwaterGodRaysEnabled(worldPush)) {
                        float surfaceY = worldPush.camOffset.y
                                + max(worldPush.waterAnchor.w, 0.0);
                        float depth = waterDepthAtSurface(camOrigin, camDir, prefixDistance, surfaceY);
                        float3 directFill = bt709ToAcesCg(pathCelestialLight.illuminance)
                                * (weatherShaftTransmittance(worldPush) * WATER_DIRECT_FILL);
                        prefixRadiance += waterInScatterDepth(waterSkyRadiance, directFill, waterExt,
                                depth, prefixDistance);
                        prefixRadiance += waterGodRayShafts(camOrigin, camDir, 0.0, prefixDistance,
                                surfaceY, true, pathCelestialLight, waterExt, true);
                    } else {
                        prefixRadiance += waterInScatter(waterSkyRadiance, waterExt,
                                waterDepthAtMidpoint(camOrigin, camDir, prefixDistance),
                                prefixDistance);
                    }
                }
            }
        }
        bool restirGiNonOwnerCached = false;
        bool restirGiNonOwnerCovered = false;
        for (uint s = 0u; s < spp; ++s) {
            frameRadiance += tracePath(segment, uint2(pix), dimensions, pixelIndex,
                    s + leaf * spp, pathSky, pathCelestialLight, waterSkyRadiance,
                    hasPrefix ? prefixRadiance : float3(0.0),
                    hasPrefix ? prefixTransmittance : 1.0, restirWritten, restirGiWritten,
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
    if (restirGiActive() && !restirGiWritten) {
        RestirGiSettings giSettings = restirGiSettings();
        if (restirGiOwner(dispatchIndex, giSettings)) {
            uint2 giRes = restirGiResolution(dimensions, giSettings);
            uint2 giCoord = restirGiCoord(dispatchIndex, giSettings);
            if (giCoord.x < giRes.x && giCoord.y < giRes.y) {
                restirGiStoreRecord(giCoord.y * giRes.x + giCoord.x,
                        restirGiEmptyRecord(worldPush.frameIndex));
            }
        }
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
