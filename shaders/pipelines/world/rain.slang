// Shared rain surface response. The world ray-tracing stages use this module so the DLSS-RR guides
// and the hit shader's transport response describe the same wet material. The rain composite has its
// own screen-space module; only the surface model lives here.
module rain;

import world_common;

// Payload.flags bits 0..8 are already owned by the material, celestial, dielectric, emission, emitter
// and far-LOD contracts in world_common. These two bits are input-only annotations for the rain
// response and therefore live above that range.
public static const uint PAYLOAD_RAIN_EXPOSURE = 1u << 9u;
public static const uint PAYLOAD_RAIN_PROBE = 1u << 10u;

// WorldPush.flags bit 10 is WEATHER_FLAG_SNOW. Snow keeps the atmospheric precipitation state and
// suppresses falling rain streaks and the water film, while rendering snow particles and upward
// surface snow accumulation through the snow flag and amount (see weatherSnowRenderAmount).
public static const uint RAIN_WORLD_FLAG_SNOW = 1u << 10u;
public static const float RAIN_PUDDLE_NORMAL_Y = 0.85;
public static const float RAIN_PUDDLE_ROUGHNESS = 0.012;
// Snow accumulation material targets in linear ACEScg (~sRGB 0.93/0.95/0.99 cool white).
public static const float3 SNOW_ALBEDO = float3(0.867, 0.886, 0.965);
public static const float SNOW_ROUGHNESS = 0.88;
public static const float3 SNOW_F0 = float3(0.035, 0.035, 0.035);
public static const float SNOW_ACCUMULATION_MAX = 0.90;

// Payload flags are input-only while a ray is in flight. The exposure is carried in f0.x, which the
// closest-hit shader overwrites with the surface F0 after reading it. This avoids growing the
// cross-stage payload ABI just to pass one scalar from raygen to the hit shader.
public static const uint PAYLOAD_RAIN_EXPOSURE_FLAG = PAYLOAD_RAIN_EXPOSURE;

// The small subset of WorldPush needed by the surface helper. Keeping this separate lets a closest-hit
// shader read only the rain cache lines instead of copying the whole 864-byte frame record.
public struct RainState {
    public uint flags;
    public float4 params;
    public float4 wind;
    public float4 response;
    public float4 occlusion;
    public float4 limits;
    public float precipitation;
    public float snowRender;
    public int precipQuality;
};

public RainState rainStateFromPush(ConstPtr<WorldPush> push) {
    RainState state;
    state.flags = push[0].flags;
    state.params = push[0].rainParams;
    state.wind = push[0].rainWind;
    state.response = push[0].rainResponse;
    state.occlusion = push[0].rainOcclusion;
    state.limits = push[0].rainLimits;
    state.precipitation = clamp(push[0].weatherMotion.w, 0.0, 1.0);
    state.snowRender = weatherSnowRenderAmount(push[0]);
    state.precipQuality = weatherPrecipitationQuality(push[0]);
    return state;
}

public RainState rainStateFromValues(uint flags, float4 params, float4 wind, float4 response,
                                     float4 occlusion, float4 limits, float precipitation) {
    RainState state;
    state.flags = flags;
    state.params = params;
    state.wind = wind;
    state.response = response;
    state.occlusion = occlusion;
    state.limits = limits;
    state.precipitation = clamp(precipitation, 0.0, 1.0);
    state.snowRender = (flags & RAIN_WORLD_FLAG_SNOW) != 0u ? 1.0 : 0.0;
    state.precipQuality = 1;
    return state;
}

public bool rainStreakActive(RainState rain) {
    return (rain.flags & WORLD_FLAG_REALISTIC_RAIN) != 0u
            && (rain.flags & RAIN_WORLD_FLAG_SNOW) == 0u
            && rain.params.x > 0.0;
}

public bool rainSnowActive(RainState rain) {
    return (rain.flags & WORLD_FLAG_REALISTIC_RAIN) != 0u
            && (rain.flags & RAIN_WORLD_FLAG_SNOW) != 0u
            && rain.snowRender > 0.5
            && rain.precipitation > 0.0;
}

public bool rainPrecipitationActive(RainState rain) {
    return rainStreakActive(rain) || rainSnowActive(rain);
}

public bool rainWetnessActive(RainState rain) {
    return (rain.flags & WORLD_FLAG_RAIN_WETNESS) != 0u
            && (rain.flags & RAIN_WORLD_FLAG_SNOW) == 0u
            && rain.params.y > 0.0;
}

public bool rainSurfaceResponseActive(RainState rain) {
    return rainWetnessActive(rain) || rainSnowActive(rain);
}

public bool rainExposureActive(RainState rain) {
    return rainSurfaceResponseActive(rain);
}

public float rainPayloadExposure(Payload payload) {
    if ((payload.flags & PAYLOAD_RAIN_EXPOSURE_FLAG) == 0u) {
        return 1.0;
    }
    return clamp(float(payload.f0.x), 0.0, 1.0);
}

public float rainHash21(float2 p) {
    float3 p3 = frac(p.xyx * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return frac((p3.x + p3.y) * p3.z);
}

public float rainValueNoise(float2 p) {
    float2 cell = floor(p);
    float2 f = frac(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    float a = rainHash21(cell);
    float b = rainHash21(cell + float2(1.0, 0.0));
    float c = rainHash21(cell + float2(0.0, 1.0));
    float d = rainHash21(cell + float2(1.0, 1.0));
    return lerp(lerp(a, b, u.x), lerp(c, d, u.x), u.y);
}

public float rainFbm(float2 p) {
    float value = 0.0;
    float amplitude = 0.55;
    float2 q = p;
    for (int octave = 0; octave < 3; ++octave) {
        value += rainValueNoise(q) * amplitude;
        q = q * 2.03 + float2(17.1, -9.7);
        amplitude *= 0.5;
    }
    return value;
}

public float rainSmoothstep(float edge0, float edge1, float value) {
    float t = clamp((value - edge0) / max(edge1 - edge0, 1.0e-6), 0.0, 1.0);
    return t * t * (3.0 - 2.0 * t);
}

public float rainPuddleMask(RainState rain, float3 hitPos, float3 geometricNormal,
                            float skyExposure) {
    if (geometricNormal.y <= RAIN_PUDDLE_NORMAL_Y) {
        return 0.0;
    }
    float coverage = clamp(rain.params.z, 0.0, 1.0);
    if (coverage <= 0.0) {
        return 0.0;
    }
    float2 worldXZ = hitPos.xz + rain.occlusion.xz;
    float field = rainFbm(worldXZ * 0.52 + float2(31.7, -17.3));
    float threshold = lerp(0.82, 0.16, coverage);
    float mask = rainSmoothstep(threshold, threshold + 0.10, field);
    return mask * clamp(skyExposure, 0.0, 1.0);
}

// Raindrop rings plus capillary waves. The returned gradient is a slope, not a displacement, so it
// can be evaluated at both the current and previous animation times for DLSS-RR specular motion.
// `puddle` already includes sky exposure; applying exposure again here would square the mask.
public float2 rainRippleGradient(RainState rain, float2 worldXZ, float time, float puddle) {
    float strength = clamp(rain.response.w, 0.0, 1.0)
            * clamp(rain.precipitation, 0.0, 1.0)
            * clamp(rain.params.y, 0.0, 1.0)
            * puddle;
    if (strength <= 0.0) {
        return float2(0.0, 0.0);
    }

    float2 gradient = float2(0.0, 0.0);
    float2 wind = normalize(float2(rain.wind.x, rain.wind.y) + float2(1.0e-4, 0.0));
    float2 crossWind = float2(-wind.y, wind.x);
    gradient += wind * cos(dot(worldXZ, wind) * 7.1 + time * 2.3) * 0.055;
    gradient += crossWind * cos(dot(worldXZ, crossWind) * 10.7 - time * 3.1) * 0.035;
    gradient += normalize(float2(0.73, 0.68)) * cos(dot(worldXZ, float2(0.73, 0.68)) * 16.3
            + time * 4.7) * 0.022;

    float cellSize = max(0.55, clamp(rain.limits.z, 0.05, 1.0) * 1.4);
    float2 baseCell = floor(worldXZ / cellSize);
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            float2 cell = baseCell + float2(float(x), float(y));
            float hash = rainHash21(cell + float2(5.3, 9.7));
            float2 center = (cell + float2(rainHash21(cell + float2(1.7, 3.1)),
                    rainHash21(cell + float2(9.1, 7.3)))) * cellSize;
            float age = frac(time * (0.75 + 0.5 * hash) + hash);
            float2 delta = worldXZ - center;
            float distance = length(delta);
            float radius = age * max(rain.limits.z, 0.05);
            float width = 0.025 + 0.035 * age;
            float ring = exp(-pow((distance - radius) / width, 2.0));
            ring *= (1.0 - age) * rainSmoothstep(0.0, 0.06, age);
            gradient += (delta / max(distance, 1.0e-4)) * ring;
        }
    }
    return clamp(gradient, float2(-1.5, -1.5), float2(1.5, 1.5)) * strength;
}

public struct RainSurface {
    public float3 albedo;
    public float3 f0;
    public float roughness;
    public float metalness;
    public float3 normal;
    public float3 previousNormal;
    public float wetness;
    public float puddle;
    public float snow;
};

public RainSurface rainApplySurfaceWetness(
        RainState rain,
        uint material,
        float3 albedo,
        float3 f0,
        float roughness,
        float metalness,
        float3 normal,
        float3 geometricNormal,
        float3 hitPos,
        float skyExposure,
        float labPorosity) {
    RainSurface surface;
    surface.albedo = albedo;
    surface.f0 = f0;
    surface.roughness = roughness;
    surface.metalness = clamp(metalness, 0.0, 1.0);
    surface.normal = normal;
    surface.previousNormal = normal;
    surface.wetness = 0.0;
    surface.puddle = 0.0;
    surface.snow = 0.0;

    if (material != MATERIAL_OPAQUE) {
        return surface;
    }

    float exposure = clamp(skyExposure, 0.0, 1.0);
    if (rainWetnessActive(rain)) {
        float wetness = clamp(rain.params.y * exposure, 0.0, 1.0);
        if (wetness > 0.0) {
            float puddle = rainPuddleMask(rain, hitPos, geometricNormal, exposure);
            float roughnessPorosity = rainSmoothstep(0.02, 0.65, clamp(roughness, 0.0, 1.0));
            float porousAmount = labPorosity >= 0.0
                    ? lerp(roughnessPorosity, saturate(labPorosity), 0.65)
                    : roughnessPorosity;
            float porous = (1.0 - surface.metalness) * porousAmount;
            float darkening = wetness * clamp(rain.response.x, 0.0, 1.0)
                    * (0.25 + 0.75 * porous) * (1.0 - 0.7 * surface.metalness);
            float3 wetAlbedo = albedo * max(0.0, 1.0 - darkening);
            wetAlbedo *= lerp(1.0, 0.55, puddle * 0.65);

            float wetRoughness = lerp(roughness,
                    roughness * clamp(rain.response.y, 0.05, 1.0),
                    wetness * (0.25 + 0.75 * porous));
            wetRoughness = lerp(wetRoughness, RAIN_PUDDLE_ROUGHNESS, puddle);

            float3 wetF0 = lerp(f0, float3(0.04, 0.04, 0.04),
                    wetness * (1.0 - surface.metalness) * 0.45 * porous);
            wetF0 = lerp(wetF0, float3(0.02, 0.02, 0.02), puddle);

            float previousTime = rain.limits.w;
            if (!(previousTime < rain.params.w && rain.params.w - previousTime <= 0.5)) {
                previousTime = rain.params.w;
            }
            float2 worldXZ = hitPos.xz + rain.occlusion.xz;
            float2 currentGradient = rainRippleGradient(rain, worldXZ, rain.params.w, puddle);
            float2 previousGradient = rainRippleGradient(rain, worldXZ, previousTime, puddle);
            float3 up = float3(0.0, 1.0, 0.0);
            // A water film on a vertical wall must not be bent toward the world up vector. Only upward-facing
            // geometry receives the broad wetness flattening; puddles already require a horizontal surface.
            float3 flattened = normalize(lerp(normal, up,
                    wetness * 0.08 * saturate(geometricNormal.y) + puddle * 0.90));
            float3 puddleNormal = normalize(float3(-currentGradient.x, 1.0, -currentGradient.y));
            float3 previousPuddleNormal = normalize(float3(-previousGradient.x, 1.0, -previousGradient.y));
            float3 wetNormal = normalize(lerp(flattened, puddleNormal, puddle * 0.90));
            float3 wetPreviousNormal = normalize(lerp(flattened, previousPuddleNormal, puddle * 0.90));

            surface.albedo = wetAlbedo;
            surface.f0 = wetF0;
            surface.roughness = clamp(wetRoughness, 0.0, 1.0);
            surface.normal = wetNormal;
            surface.previousNormal = wetPreviousNormal;
            surface.wetness = wetness;
            surface.puddle = puddle;
        }
        return surface;
    }

    // Snow accumulation: exposed upward-facing opaque surfaces blend toward cool white snow, become
    // rougher and less specular, and lose metalness so the snow contributes diffuse radiance. Snow
    // never accumulates on vertical/downward faces, beneath roofs (exposure 0), or underwater
    // (exposure is zeroed when the upward probe crosses water in rainSkyExposureFromPosition).
    if (rainSnowActive(rain) && exposure > 0.0) {
        float upFacing = rainSmoothstep(0.35, 0.85, geometricNormal.y);
        if (upFacing > 0.0) {
            float precipitation = clamp(rain.precipitation, 0.0, 1.0);
            float accumulation = saturate(upFacing * exposure * saturate(rain.snowRender)
                    * saturate(precipitation * 1.15) * SNOW_ACCUMULATION_MAX);
            accumulation *= 1.0 - 0.35 * surface.metalness;
            if (accumulation > 0.0) {
                surface.albedo = lerp(albedo, SNOW_ALBEDO, accumulation);
                surface.roughness = clamp(lerp(roughness,
                        max(roughness, SNOW_ROUGHNESS), accumulation), 0.0, 1.0);
                surface.f0 = lerp(f0, SNOW_F0, accumulation);
                surface.metalness *= (1.0 - accumulation);
                float3 up = float3(0.0, 1.0, 0.0);
                float3 snowNormalTarget = normalize(lerp(geometricNormal, up, 0.35));
                surface.normal = normalize(lerp(normal, snowNormalTarget, accumulation * 0.35));
                surface.previousNormal = surface.normal;
                surface.snow = accumulation;
            }
        }
    }
    return surface;
}
