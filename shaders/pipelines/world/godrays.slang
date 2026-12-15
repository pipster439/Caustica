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

public static const float GODRAY_SHADOW_DISTANCE = 256.0;

public interface IWeatherShadowTracer {
    VisibilityResult traceWeatherShadow(float3 origin, float3 dir, float tmax);
}

public float3 weatherGodRayShaftsImpl<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float tMin, float tMax, SkyState sky,
        CelestialLight light, bool allowShafts, int qualityOverride,
        Sampler2D cloudTransmittanceMap, T tracer) {
    if (!allowShafts || !weatherAnyFogEnabled(worldPush) || !weatherGodRaysEnabled(worldPush)
            || dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) <= 0.0) {
        return float3(0.0);
    }
    float fogLimit = min(max(worldPush.weatherFog.w, 0.0), 192.0);
    float start = clamp(tMin, 0.0, fogLimit);
    float end = min(max(tMax, 0.0), fogLimit);
    if (end <= start) {
        return float3(0.0);
    }
    int quality = qualityOverride >= 0 ? clamp(qualityOverride, 0, 2)
            : clamp(int(worldPush.weatherGodRays.y), 0, 2);
    int samples = quality == 0 ? 2 : (quality == 1 ? 4 : 8);
    float span = end - start;
    float baseY = weatherFogBaseY(worldPush);
    float densityBase = max(worldPush.weatherFog.x, 0.0);
    float falloff = max(worldPush.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(worldPush, sky);
    float3 shaftMid = ro + rd * ((start + end) * 0.5);
    float3 shaftGain = light.illuminance * (weatherShaftPhase(dot(rd, light.dir)) * 0.42)
            * weatherShaftTransmittanceAt(cloudTransmittanceMap, shaftMid, light.dir, worldPush)
            * max(worldPush.weatherGodRays.z, 0.0);
    bool flashActive = weatherLightningActive(worldPush);
    float3 flashDir = flashActive ? weatherLightningDirection(worldPush) : float3(0.0, 1.0, 0.0);
    float3 flashGain = flashActive
            ? weatherLightningIlluminance(worldPush)
                    * (weatherShaftPhase(dot(rd, flashDir)) * 0.42)
                    * max(worldPush.weatherGodRays.z, 0.0)
            : float3(0.0);
    int flashQuality = weatherLightningQuality(worldPush);
    float3 shaftT = normalize(cross(light.dir, abs(light.dir.y) < 0.99
            ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));
    float3 shaftB = cross(light.dir, shaftT);
    float shaftCone = tan(min(light.halfAngle, 0.35)) * 0.6;
    float frameJitter = weatherHash13(ro * 0.73 + rd * 9.17
            + float(worldPush.frameIndex & 1023u) * 0.618);
    float transmittance = 1.0;
    float3 result = float3(0.0);
    for (int i = 0; i < samples; i++) {
        float frac = (float(i) + frameJitter) / float(samples);
        float t = start + span * frac;
        float3 p = ro + rd * t;
        float surfaceSigma;
        float caveSigma;
        weatherFogSigmas(p, worldPush, densityBase, baseY, falloff, densityScale,
                surfaceSigma, caveSigma);
        float sigma = surfaceSigma + caveSigma;
        float dt = span / float(samples);
        if (sigma > 1.0e-7) {
            float2 rnd = float2(
                    weatherHash13(p * 0.173 + float(worldPush.frameIndex & 1023u) * 0.618 + rd * 1.31),
                    weatherHash13(p * 0.119 + float(worldPush.frameIndex & 1023u) * 0.414
                            + light.dir * 2.17));
            float radius = sqrt(rnd.x) * shaftCone;
            float angle = rnd.y * 6.2831853;
            float3 sampleDir = normalize(light.dir + shaftT * (cos(angle) * radius)
                    + shaftB * (sin(angle) * radius));
            float3 vis = tracer.traceWeatherShadow(p + sampleDir * 0.05, sampleDir,
                    GODRAY_SHADOW_DISTANCE).transmittance;
            float stepT = exp(-min(sigma * dt, 60.0));
            result += transmittance * shaftGain * vis * (1.0 - stepT);
            if (flashActive && max(flashGain.r, max(flashGain.g, flashGain.b)) > 0.0) {
                float3 flashVis = float3(0.65);
                if (flashQuality >= 1) {
                    float3 flashT = normalize(cross(flashDir, abs(flashDir.y) < 0.99
                            ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));
                    float3 flashB = cross(flashDir, flashT);
                    float2 flashRnd = float2(
                            weatherHash13(p * 0.211 + float(worldPush.frameIndex & 1023u) * 0.618
                                    + rd * 1.73),
                            weatherHash13(p * 0.157 + float(worldPush.frameIndex & 1023u) * 0.414
                                    + flashDir * 2.31));
                    float flashRadius = sqrt(flashRnd.x) * shaftCone;
                    float flashAngle = flashRnd.y * 6.2831853;
                    float3 flashSampleDir = normalize(flashDir
                            + flashT * (cos(flashAngle) * flashRadius)
                            + flashB * (sin(flashAngle) * flashRadius));
                    flashVis = tracer.traceWeatherShadow(p + flashSampleDir * 0.05, flashSampleDir,
                            GODRAY_SHADOW_DISTANCE).transmittance;
                }
                result += transmittance * flashGain * flashVis * (1.0 - stepT);
            }
            transmittance *= stepT;
        }
        if (transmittance < 0.01) {
            break;
        }
    }
    return min(max(result, float3(0.0)), float3(HALF_MAX));
}
