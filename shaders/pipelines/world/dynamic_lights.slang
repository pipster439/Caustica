// Point-light NEE for dynamic emitters. Records are published in rebased world space and are
// independent of the static emitter hierarchy. After the capacity-sized light records, the
// publication buffer carries a Vose alias table and per-light proposal weights whose layout is
// mirrored by DynamicLightAliasLayout on the CPU.

module dynamic_lights;

import world_common;
import world_core;
import bindings;
import math;
import rng;
import trace;
import water;

public static const uint DYNAMIC_LIGHT_ACTIVE = 1u;
public static const uint DYNAMIC_LIGHT_WATER_SENSITIVE = 1u << 1u;
public static const uint DYNAMIC_LIGHT_FADING = 1u << 2u;
public static const uint DYNAMIC_LIGHT_SOURCE_HELD = 1u << 3u;

// Dynamic-light sampling quality carried in WorldPush.dynamicLightState.z bits 8..9.
public static const uint DYNAMIC_LIGHT_QUALITY_SHIFT = 8u;
public static const uint DYNAMIC_LIGHT_QUALITY_MASK = 3u;
// Aliased layout after the fixed-capacity DynamicLight records.
public static const uint DYNAMIC_LIGHT_ALIAS_HEADER_BYTES = 8u;
public static const uint DYNAMIC_LIGHT_ALIAS_ENTRY_BYTES = 8u;
public static const uint DYNAMIC_LIGHT_WEIGHT_BYTES = 4u;
public static const uint DYNAMIC_LIGHT_RIS_CANDIDATES = 4u;

public bool dynamicLightsActive() {
    uint count = min(worldPush.dynamicLightState.x, worldPush.dynamicLightState.y);
    return (worldPush.flags & WORLD_FLAG_DYNAMIC_LIGHTS) != 0u
            && count > 0u
            && pc.dynamicLightAddr != 0;
}

public uint dynamicLightAliasHeaderOffset(uint capacity) {
    return capacity * 32u;
}

public uint dynamicLightAliasEntryOffset(uint capacity, uint index) {
    return capacity * 32u + DYNAMIC_LIGHT_ALIAS_HEADER_BYTES
            + index * DYNAMIC_LIGHT_ALIAS_ENTRY_BYTES;
}

public uint dynamicLightWeightOffset(uint capacity, uint index) {
    return capacity * 32u + DYNAMIC_LIGHT_ALIAS_HEADER_BYTES
            + capacity * DYNAMIC_LIGHT_ALIAS_ENTRY_BYTES + index * DYNAMIC_LIGHT_WEIGHT_BYTES;
}

// Inverse total proposal weight from the alias header; 0 when no valid table is published.
public float dynamicLightInvWeightSum(uint capacity) {
    uint64_t addr = pc.dynamicLightAddr + dynamicLightAliasHeaderOffset(capacity);
    float inv = ConstPtr<float>(addr)[0];
    return isfinite(inv) && inv > 0.0 ? inv : 0.0;
}

public uint selectDynamicLightUniform(uint count, inout uint seed) {
    return min(uint(rndf(seed) * float(count)), count - 1u);
}

public uint selectDynamicLightAlias(uint count, uint capacity, inout uint seed) {
    float aliasSample = rndf(seed) * float(count);
    uint column = min(uint(aliasSample), count - 1u);
    uint64_t addr = pc.dynamicLightAddr + dynamicLightAliasEntryOffset(capacity, column);
    DynamicLightAlias alias = ConstPtr<DynamicLightAlias>(addr)[0];
    bool self = aliasSample - float(column) < alias.accept;
    return self ? column : min(alias.aliasIndex, count - 1u);
}

public float dynamicLightProposalPdf(uint index, uint capacity, float invWeightSum) {
    uint64_t addr = pc.dynamicLightAddr + dynamicLightWeightOffset(capacity, index);
    float weight = ConstPtr<float>(addr)[0];
    return max(weight * invWeightSum, 0.0);
}

// C2-continuous quartic range window: preserves inverse-square falloff in the interior while
// tapering with zero slope and curvature at radius so finite support never forms a hard ring.
public float dynamicLightWindow(float distance, float radius) {
    float ratio = saturate(distance / max(radius, 1.0e-6));
    float r2 = ratio * ratio;
    float w = saturate(1.0 - r2 * r2);
    return w * w;
}

struct DynamicLightCandidate {
    float3 contribution; // unshadowed brdf * irradiance * ndl
    float phat;          // luminance(contribution), the RIS target
    float3 origin;
    float3 shadowDelta;
    float shadowDistance;
    float sourceRadius;
    uint shadowCullMask;
    bool castShadow;
    bool valid;
};

// Evaluate one light's unshadowed contribution and shadow-ray parameters. Every sampling tier
// shares this function so the estimator's target and shadow geometry stay identical.
DynamicLightCandidate evaluateDynamicLight(DynamicLight light, float3 hitPos, float3 n, float3 v,
        float3 diffAlb, float3 F0, float rough, bool twoSided) {
    DynamicLightCandidate c = {};
    c.valid = false;
    if ((light.flags & DYNAMIC_LIGHT_ACTIVE) == 0u || !(light.radius > 0.0)) {
        return c;
    }
    // Bits 8..15 carry the emitter's own exclusion radius in 0.01-block units. The source point is
    // allowed to sit inside the rendered item/entity, so shadow rays must stop at that sphere rather
    // than treating the emitter geometry as an occluder.
    float sourceRadius = float((light.flags >> 8u) & 0xFFu) * 0.01;

    float3 toLight = light.pos - hitPos;
    float distanceSquared = dot(toLight, toLight);
    float radiusSquared = light.radius * light.radius;
    if (distanceSquared <= 1.0e-8 || distanceSquared >= radiusSquared) {
        return c;
    }
    float distance = sqrt(distanceSquared);
    float3 wi = toLight / distance;
    float signedNdl = dot(n, wi);
    float ndl = twoSided ? abs(signedNdl) : signedNdl;
    if (ndl <= 0.0) {
        return c;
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
    c.contribution = brdf * irradiance * ndl;
    c.phat = luminance(c.contribution);
    c.origin = hitPos + (signedNdl >= 0.0 ? n : -n) * SURF_BIAS;
    c.sourceRadius = sourceRadius;
    c.shadowDelta = light.pos - c.origin;
    c.shadowDistance = length(c.shadowDelta);
    c.shadowCullMask = (light.flags & DYNAMIC_LIGHT_SOURCE_HELD) != 0u
            ? CULL_SECONDARY_NO_SELF : CULL_SECONDARY;
    // No shadow ray is traced when either the hit or the biased origin lies inside the exclusion
    // sphere, matching the unshadowed interior response.
    c.castShadow = distance > sourceRadius && c.shadowDistance > sourceRadius;
    c.valid = true;
    return c;
}

float3 shadeDynamicLightCandidatePush(DynamicLightCandidate c, float estimatorScale,
                                      bool underwater, float3 waterExtinction, WorldPush push) {
    if (!c.valid || !(estimatorScale > 0.0) || !isfinite(estimatorScale)) {
        return float3(0.0, 0.0, 0.0);
    }
    if (c.phat * estimatorScale * max(push.preExposure, 1.0e-6) < 1.0e-4) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 vis = float3(1.0, 1.0, 1.0);
    float shadowT = max(c.shadowDistance - c.sourceRadius, 0.0);
    if (c.castShadow) {
        float3 dir = c.shadowDelta / c.shadowDistance;
        VisibilityResult shadow = visibility(c.origin, dir, shadowT, c.shadowCullMask);
        vis = shadow.transmittance;
        if (underwater) {
            float inWaterDist = shadow.waterHitT > 0.0 ? shadow.waterHitT : shadowT;
            vis *= exp(-max(waterExtinction, float3(0.0)) * inWaterDist);
            if (shadow.waterHitT > 0.0 && (push.flags & 16u) != 0u) {
                vis *= waterCausticPush(c.origin + dir * shadow.waterHitT, dir, shadow.waterHitT,
                        push);
            }
        }
    } else if (underwater) {
        float inWaterDist = shadowT;
        vis *= exp(-max(waterExtinction, float3(0.0)) * inWaterDist);
    }
    return c.contribution * (vis * estimatorScale);
}

// Dynamic point-light NEE. Quality 0 samples uniformly and scales by the light count. Quality 1
// samples from the published intensity/range/distance alias table and divides by its exact PDF.
// Quality 2 resamples up to four alias candidates with RIS (target = unshadowed contribution
// luminance) and traces one shadow ray for the winner; because visibility is applied only to the
// winner, the estimator remains unbiased for the shadowed sum over lights.
public float3 shadeDynamicLightsNee(float3 hitPos, float3 n, float3 v,
                                    float3 diffAlb, float3 F0, float rough,
                                    bool twoSided, inout uint seed) {
    return shadeDynamicLightsNeeUnderwater(hitPos, n, v, diffAlb, F0, rough, twoSided, seed,
            false, float3(0.0, 0.0, 0.0));
}

public float3 shadeDynamicLightsNeeUnderwater(float3 hitPos, float3 n, float3 v,
                                    float3 diffAlb, float3 F0, float rough,
                                    bool twoSided, inout uint seed,
                                    bool underwater, float3 waterExtinction) {
    return shadeDynamicLightsNeeInternal(hitPos, n, v, diffAlb, F0, rough, twoSided, seed,
            underwater, waterExtinction, 2u);
}

// Single-sample weighted alias NEE for deeper bounces (bounce >= 2): unbiased while avoiding
// multi-candidate RIS loops on attenuated indirect paths.
public float3 shadeDynamicLightsNeeDeepUnderwater(float3 hitPos, float3 n, float3 v,
                                    float3 diffAlb, float3 F0, float rough,
                                    bool twoSided, inout uint seed,
                                    bool underwater, float3 waterExtinction) {
    return shadeDynamicLightsNeeInternal(hitPos, n, v, diffAlb, F0, rough, twoSided, seed,
            underwater, waterExtinction, 1u);
}

float3 shadeDynamicLightsNeeInternal(float3 hitPos, float3 n, float3 v,
                                    float3 diffAlb, float3 F0, float rough,
                                    bool twoSided, inout uint seed,
                                    bool underwater, float3 waterExtinction,
                                    uint maxQuality) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    uint capacity = push.dynamicLightState.y;
    uint count = min(push.dynamicLightState.x, capacity);
    if ((push.flags & WORLD_FLAG_DYNAMIC_LIGHTS) == 0u || count == 0u || pc.dynamicLightAddr == 0) {
        return float3(0.0, 0.0, 0.0);
    }
    uint quality = min((push.dynamicLightState.z >> DYNAMIC_LIGHT_QUALITY_SHIFT)
            & DYNAMIC_LIGHT_QUALITY_MASK, maxQuality);
    float invWeightSum = dynamicLightInvWeightSum(capacity);
    bool useAlias = quality != 0u && invWeightSum > 0.0;
    ConstPtr<DynamicLight> lights = ConstPtr<DynamicLight>(pc.dynamicLightAddr);

    if (quality == 2u && useAlias) {
        uint candidateCount = min(DYNAMIC_LIGHT_RIS_CANDIDATES, count);
        float wSum = 0.0;
        float phatWinner = 0.0;
        DynamicLightCandidate winner = {};
        [loop]
        for (uint c = 0u; c < candidateCount; c++) {
            uint index = selectDynamicLightAlias(count, capacity, seed);
            DynamicLightCandidate candidate = evaluateDynamicLight(lights[index], hitPos, n, v,
                    diffAlb, F0, rough, twoSided);
            if (!candidate.valid || !(candidate.phat > 0.0) || !isfinite(candidate.phat)) {
                continue;
            }
            float pdf = dynamicLightProposalPdf(index, capacity, invWeightSum);
            if (!(pdf > 0.0) || !isfinite(pdf)) {
                continue;
            }
            float w = candidate.phat / pdf;
            if (!(w > 0.0) || !isfinite(w)) {
                continue;
            }
            wSum += w;
            if (rndf(seed) * wSum < w) { // weighted reservoir update
                winner = candidate;
                phatWinner = candidate.phat;
            }
        }
        if (!(phatWinner > 0.0) || !(wSum > 0.0) || !isfinite(wSum)) {
            return float3(0.0, 0.0, 0.0);
        }
        // (1/M) * wSum * f(winner) / phat(winner), with visibility folded into f(winner).
        float estimatorScale = wSum / (float(candidateCount) * phatWinner);
        return shadeDynamicLightCandidatePush(winner, estimatorScale, underwater, waterExtinction,
                push);
    }

    uint index;
    float estimatorScale;
    if (useAlias) {
        index = selectDynamicLightAlias(count, capacity, seed);
        float pdf = dynamicLightProposalPdf(index, capacity, invWeightSum);
        if (!(pdf > 0.0) || !isfinite(pdf)) {
            return float3(0.0, 0.0, 0.0);
        }
        estimatorScale = 1.0 / pdf;
    } else {
        index = selectDynamicLightUniform(count, seed);
        estimatorScale = float(count);
    }
    DynamicLightCandidate candidate = evaluateDynamicLight(lights[index], hitPos, n, v,
            diffAlb, F0, rough, twoSided);
    if (!candidate.valid) {
        return float3(0.0, 0.0, 0.0);
    }
    return shadeDynamicLightCandidatePush(candidate, estimatorScale, underwater, waterExtinction,
            push);
}
