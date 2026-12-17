// Shadow-traced single scattering (Tyndall shafts) through fog and cave dust. The sample loop,
// phase, lightning flash, and extinction math are shared between the full-resolution world ray
// generation path (which traces shadow rays through the RT pipeline) and the half-resolution fog
// compute pass (which traces inline RayQuery shadows), so both paths produce the same shafts.
module godrays;

import world_common;
import world_core;
import sky;
import math;
import weather;
import ambient_effects;

public static const float GODRAY_SHADOW_DISTANCE = 256.0;

public float3 weatherGodRayShaftsImpl<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float tMin, float tMax, WorldPush push, SkyState sky,
        CelestialLight light, bool allowShafts, int qualityOverride,
        Sampler2D cloudTransmittanceMap, T tracer) {
    return weatherGodRayShaftsImplAt(ro, rd, tMin, tMax, push, sky, light, allowShafts,
            qualityOverride, cloudTransmittanceMap, uint2(0u, 0u), tracer);
}

public float3 weatherGodRayShaftsImplAt<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float tMin, float tMax, WorldPush push, SkyState sky,
        CelestialLight light, bool allowShafts, int qualityOverride,
        Sampler2D cloudTransmittanceMap, uint2 jitterPixel, T tracer) {
    if (!allowShafts || !weatherAnyFogEnabled(push) || !weatherGodRaysEnabled(push)
            || dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) <= 0.0) {
        return float3(0.0);
    }
    if (!weatherFogEnabled(push) && !ambientMistActive(push) && push.weatherFogExtra.z > 0.0
            && rd.y > 0.05 && weatherColumnOpen(ro, push) > 0.99) {
        return float3(0.0);
    }
    float fogLimit = min(max(push.weatherFog.w, 0.0), 192.0);
    float start = clamp(tMin, 0.0, fogLimit);
    float end = min(max(tMax, 0.0), fogLimit);
    if (end <= start) {
        return float3(0.0);
    }
    int quality = qualityOverride >= 0 ? clamp(qualityOverride, 0, 2)
            : clamp(int(push.weatherGodRays.y), 0, 2);
    float span = end - start;
    // Short interior spans cast cheap local shadow rays and cross narrow 1-2 block skylight shafts;
    // use finer strata there while keeping long outdoor rays on the baseline 2/3/6 budget.
    bool shortSpan = span < 36.0;
    bool shelteredShort = shortSpan && weatherColumnOpen(ro, push) < 0.85;
    int samples = shelteredShort
            ? (quality == 0 ? 4 : (quality == 1 ? 6 : 10))
            : (shortSpan
                    ? (quality == 0 ? 3 : (quality == 1 ? 4 : 8))
                    : (quality == 0 ? 2 : (quality == 1 ? 3 : 6)));
    // Concentrate strata near the camera on long outdoor spans using exact bin widths [t0, t1]
    // so foreground canopy/building shafts get finer sampling while preserving total span energy.
    float depthWarp = 0.55 * smoothstep(20.0, 80.0, span);
    float baseY = weatherFogBaseY(push);
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(push, sky);
    float3 shaftMid = ro + rd * ((start + end) * 0.5);
    float3 shaftGain = light.illuminance * (weatherShaftPhase(dot(rd, light.dir)) * 0.42)
            * weatherShaftTransmittanceAt(cloudTransmittanceMap, shaftMid, light.dir, push)
            * max(push.weatherGodRays.z, 0.0);
    bool flashActive = weatherLightningActive(push);
    float3 flashDir = flashActive ? weatherLightningDirection(push) : float3(0.0, 1.0, 0.0);
    float3 flashGain = flashActive
            ? weatherLightningIlluminance(push)
                    * (weatherShaftPhase(dot(rd, flashDir)) * 0.42)
                    * max(push.weatherGodRays.z, 0.0)
            : float3(0.0);
    int flashQuality = weatherLightningQuality(push);
    float3 shaftT = normalize(cross(light.dir, abs(light.dir.y) < 0.99
            ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));
    float3 shaftB = cross(light.dir, shaftT);
    float shaftCone = tan(min(light.halfAngle, 0.35)) * 0.6;
    float temporalPhase = float(push.frameIndex & 1023u) * 0.61803398875;
    uint pixelHashBase = jitterPixel.x * 1664525u ^ jitterPixel.y * 1013904223u ^ 0x9E3779B9u;
    float preExp = max(push.preExposure, 1.0e-6);
    float shaftGainLuma = dot(shaftGain, float3(0.2126, 0.7152, 0.0722)) * preExp;
    float flashGainLuma = flashActive ? dot(flashGain, float3(0.2126, 0.7152, 0.0722)) * preExp : 0.0;
    float transmittance = 1.0;
    float3 result = float3(0.0);
    float invSamples = 1.0 / float(samples);
    [loop]
    for (int i = 0; i < samples; i++) {
        float u0 = float(i) * invSamples;
        float u1 = float(i + 1) * invSamples;
        float t0 = start + span * lerp(u0, u0 * u0, depthWarp);
        float t1 = start + span * lerp(u1, u1 * u1, depthWarp);
        float dt = max(t1 - t0, 0.0);
        // Per-stratum hash-seeded golden-ratio sequence breaks up diagonal IGN stripe aliasing
        // along oblique shafts while converging smoothly under half-res temporal accumulation.
        uint h = pixelHashBase ^ (uint(i) * 374761393u);
        h ^= h >> 16u;
        h *= 0x7FEB352Du;
        h ^= h >> 15u;
        h *= 0x846CA68Bu;
        h ^= h >> 16u;
        float stratumJitter = frac(float(h & 0x00FFFFFFu) * (1.0 / 16777216.0) + temporalPhase);
        float t = t0 + dt * stratumJitter;
        float3 p = ro + rd * t;
        float surfaceSigma;
        float caveSigma;
        weatherFogSigmas(p, push, densityBase, baseY, falloff, densityScale,
                surfaceSigma, caveSigma);
        float mistSigma = ambientMistSigma(p, push);
        float sigma = surfaceSigma + caveSigma + mistSigma;
        if (sigma > 1.0e-7 && dt > 0.0) {
            float stepT = exp(-min(sigma * dt, 60.0));
            // Sheltered dust motes scatter Tyndall beams slightly more visibly at side angles than
            // outdoor haze; apply a moderate scattering-only lift without over-contrasting beam edges.
            float dustBoost = 1.0 + 0.30 * (caveSigma / sigma);
            float stepWeight = transmittance * (1.0 - stepT) * dustBoost;
            if (shaftGainLuma * stepWeight > 1.0e-5) {
                uint hDir = h * 1664525u + 1013904223u;
                float2 rnd = float2(
                        frac(float(hDir & 0xFFFFu) * (1.0 / 65536.0) + temporalPhase * 1.324717957),
                        frac(float(hDir >> 16u) * (1.0 / 65536.0) + temporalPhase * 1.754877666));
                float radius = sqrt(rnd.x) * shaftCone;
                float angle = rnd.y * 6.2831853;
                float3 sampleDir = normalize(light.dir + shaftT * (cos(angle) * radius)
                        + shaftB * (sin(angle) * radius));
                float3 vis = tracer.traceWeatherShadow(p + sampleDir * 0.05, sampleDir,
                        GODRAY_SHADOW_DISTANCE, false).transmittance;
                result += shaftGain * vis * stepWeight;
            }
            if (flashActive && flashGainLuma * stepWeight > 1.0e-5) {
                float3 flashVis = float3(0.65);
                if (flashQuality >= 1) {
                    float3 flashT = normalize(cross(flashDir, abs(flashDir.y) < 0.99
                            ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));
                    float3 flashB = cross(flashDir, flashT);
                    float2 flashRnd = float2(
                            weatherBlueNoiseJitter(jitterPixel, push.frameIndex, 0x5Du + uint(i) * 19u),
                            weatherBlueNoiseJitter(jitterPixel, push.frameIndex, 0xE7u + uint(i) * 23u));
                    float flashRadius = sqrt(flashRnd.x) * shaftCone;
                    float flashAngle = flashRnd.y * 6.2831853;
                    float3 flashSampleDir = normalize(flashDir
                            + flashT * (cos(flashAngle) * flashRadius)
                            + flashB * (sin(flashAngle) * flashRadius));
                    flashVis = tracer.traceWeatherShadow(p + flashSampleDir * 0.05, flashSampleDir,
                            GODRAY_SHADOW_DISTANCE, false).transmittance;
                }
                result += flashGain * flashVis * stepWeight;
            }
            transmittance *= stepT;
        }
        if (transmittance < 0.01) {
            break;
        }
    }
    return min(max(result, float3(0.0)), float3(HALF_MAX));
}
