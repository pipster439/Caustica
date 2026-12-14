// Point-light NEE for dynamic emitters. Records are published in rebased world space and are
// independent of the static emitter hierarchy.

module dynamic_lights;

import world_common;
import world_core;
import bindings;
import math;
import rng;
import trace;

public static const uint DYNAMIC_LIGHT_ACTIVE = 1u;
public static const uint DYNAMIC_LIGHT_WATER_SENSITIVE = 1u << 1u;
public static const uint DYNAMIC_LIGHT_FADING = 1u << 2u;
public static const uint DYNAMIC_LIGHT_SOURCE_HELD = 1u << 3u;

public bool dynamicLightsActive() {
    uint count = min(worldPush.dynamicLightState.x, worldPush.dynamicLightState.y);
    return (worldPush.flags & WORLD_FLAG_DYNAMIC_LIGHTS) != 0u
            && count > 0u
            && pc.dynamicLightAddr != 0;
}

public uint selectDynamicLight(inout uint seed) {
    uint count = min(worldPush.dynamicLightState.x, worldPush.dynamicLightState.y);
    return min(uint(rndf(seed) * float(count)), count - 1u);
}

// A C1 window makes the light reach exactly zero at its published radius without changing the
// inverse-square field over the interior.
public float dynamicLightWindow(float distance, float radius) {
    return 1.0 - smoothstep(0.80, 1.0, distance / radius);
}

// One uniformly selected light per vertex. The estimator multiplies by the full count, so lights
// outside the selected emitter's finite support contribute zero without biasing the result.
public float3 shadeDynamicLightsNee(float3 hitPos, float3 n, float3 v,
                                    float3 diffAlb, float3 F0, float rough,
                                    bool twoSided, inout uint seed) {
    if (!dynamicLightsActive()) {
        return float3(0.0, 0.0, 0.0);
    }
    uint count = min(worldPush.dynamicLightState.x, worldPush.dynamicLightState.y);
    uint index = selectDynamicLight(seed);
    DynamicLight light = ConstPtr<DynamicLight>(pc.dynamicLightAddr)[index];
    if ((light.flags & DYNAMIC_LIGHT_ACTIVE) == 0u || !(light.radius > 0.0)) {
        return float3(0.0, 0.0, 0.0);
    }
    // Bits 8..15 carry the emitter's own exclusion radius in 0.01-block units. The source point is
    // allowed to sit inside the rendered item/entity, so shadow rays must stop at that sphere rather
    // than treating the emitter geometry as an occluder.
    float sourceRadius = float((light.flags >> 8u) & 0xFFu) * 0.01;

    float3 toLight = light.pos - hitPos;
    float distanceSquared = dot(toLight, toLight);
    float radiusSquared = light.radius * light.radius;
    if (distanceSquared <= 1.0e-8 || distanceSquared >= radiusSquared) {
        return float3(0.0, 0.0, 0.0);
    }
    float distance = sqrt(distanceSquared);
    float3 wi = toLight / distance;
    float signedNdl = dot(n, wi);
    float ndl = twoSided ? abs(signedNdl) : signedNdl;
    if (ndl <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }

    float3 brdf = diffAlb * INV_PI;
    if (!twoSided) {
        float3 h = normalize(wi + v);
        float ndh = max(0.0, dot(n, h));
        float ndv = max(1.0e-4, dot(n, v));
        float vdh = max(0.0, dot(v, h));
        float D = ggxD(ndh, rough);
        float G = ggxG1(ndv, rough) * ggxG1(ndl, rough);
        float3 F = fresnelSchlick(vdh, F0);
        brdf += (D * G) * F / (4.0 * ndv * ndl);
    }

    // The exclusion sphere models the emitter's finite size; it must not become a dark disk when a
    // receiver lies inside it. Clamp the inverse-square falloff at the source radius instead.
    float irradianceDistance = max(distance, sourceRadius);
    float3 irradiance = light.intensity
            * (dynamicLightWindow(distance, light.radius)
                    / (irradianceDistance * irradianceDistance));
    float3 origin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
    float3 vis = float3(1.0, 1.0, 1.0);
    if (distance > sourceRadius) {
        float3 shadowDelta = light.pos - origin;
        float shadowDistance = length(shadowDelta);
        if (shadowDistance <= sourceRadius) {
            return brdf * irradiance * ndl * vis * float(count);
        }
        uint shadowCullMask = (light.flags & DYNAMIC_LIGHT_SOURCE_HELD) != 0u
                ? CULL_SECONDARY_NO_SELF : CULL_SECONDARY;
        vis = visibility(origin, shadowDelta / shadowDistance,
                shadowDistance - sourceRadius, shadowCullMask).transmittance;
    }
    return brdf * irradiance * ndl * vis * float(count);
}
