// Ambient micro-ecology shader data and field helpers: cave-drip water ripples and volumetric
// waterfall mist sources published each frame through WorldPush.ambientEffectsAddr. The fixed
// capacities and std430 layout mirror RtAmbientEffectsBuffer on the CPU.
module ambient_effects;

import world_common;
import world_core;

public static const uint AMBIENT_MAX_RIPPLES = 32u;
public static const uint AMBIENT_MAX_MIST = 24u;
public static const float AMBIENT_RIPPLE_LIFETIME = 2.4;

public struct AmbientRipple {
    public float4 centerAge; // xy world-anchored XZ (column-based, no Y filter), z age seconds, w strength
    public float4 params;    // x max radius blocks, y ring width, z seed reserved, w reserved
};

public struct AmbientMist {
    public float4 centerRadius; // xyz terrain-rebased center, w radius blocks
    public float4 params;       // x density per block, y upward falloff, z vertical bias, w reserved
};

public struct AmbientEffects {
    public float4 header; // x ripple count, y mist count, z current wave time, w previous wave time
    public AmbientRipple ripples[32];
    public AmbientMist mist[24];
};

public bool ambientEffectsPresent(WorldPush push) {
    return (push.flags & WORLD_FLAG_AMBIENT_EFFECTS) != 0u && push.ambientEffectsAddr != 0;
}

public bool ambientMistActive(WorldPush push) {
    if (!ambientEffectsPresent(push)) {
        return false;
    }
    ConstPtr<AmbientEffects> fx = ConstPtr<AmbientEffects>(push.ambientEffectsAddr);
    return fx.header.y > 0.5;
}

/**
 * Concentric drip-ripple slope gradient in the world-anchored water domain. Ripple age is rewound
 * by the difference between the published current wave time and {@code sampleTime} so the
 * temporal reflection normal can evaluate both the current and previous phase of the same event.
 */
public float2 ambientRippleGradientAtPush(float2 worldXZ, float sampleTime, float footprint,
                                          uint worldFlags, uint64_t ambientEffectsAddr) {
    if ((worldFlags & WORLD_FLAG_AMBIENT_EFFECTS) == 0u || ambientEffectsAddr == 0) {
        return float2(0.0, 0.0);
    }
    ConstPtr<AmbientEffects> fx = ConstPtr<AmbientEffects>(ambientEffectsAddr);
    float4 header = fx.header;
    uint count = min(uint(max(header.x, 0.0)), AMBIENT_MAX_RIPPLES);
    if (count == 0u) {
        return float2(0.0, 0.0);
    }
    float rewind = max(header.z - sampleTime, 0.0);
    float2 gradient = float2(0.0, 0.0);
    [loop]
    for (uint i = 0u; i < count; ++i) {
        AmbientRipple ripple = fx.ripples[i];
        float age = ripple.centerAge.z - rewind;
        if (age <= 0.0 || age >= AMBIENT_RIPPLE_LIFETIME) {
            continue;
        }
        float2 delta = worldXZ - ripple.centerAge.xy;
        // Ripple centers and sample positions share the 4096-block periodic water domain; take the
        // shortest wrapped difference so events near x/z == 0 mod 4096 do not split across the seam.
        delta -= 4096.0 * floor(delta / 4096.0 + 0.5);
        float distance = length(delta);
        float2 radial = delta / max(distance, 1.0e-4);
        float tNorm = saturate(age / AMBIENT_RIPPLE_LIFETIME);
        // Ease-out radial growth: the crest expands quickly then slows while amplitude decays.
        float growth = 1.0 - (1.0 - tNorm) * (1.0 - tNorm);
        float maxRadius = max(ripple.params.x, 0.05);
        float ringRadius = maxRadius * growth;
        float width = max(ripple.params.y + 0.028 * age, 0.008);
        float xNorm = (distance - ringRadius) / width;
        float envelope = exp(-xNorm * xNorm);
        float slope = -2.0 * xNorm * envelope;
        float amplitude = pow(saturate(1.0 - tNorm), 1.6) * max(ripple.centerAge.w, 0.0);
        float lod = 1.0 - smoothstep(0.35, 0.85, footprint / max(width * 6.0, 0.02));
        gradient += radial * slope * amplitude * 0.55 * lod;
    }
    return clamp(gradient, float2(-1.5, -1.5), float2(1.5, 1.5));
}

public float2 ambientRippleGradientAt(float2 worldXZ, float sampleTime, float footprint) {
    return ambientRippleGradientAtPush(worldXZ, sampleTime, footprint,
            worldPush.flags, worldPush.ambientEffectsAddr);
}

/** Extinction density (per block) of all active waterfall mist volumes at a rebased point. */
public float ambientMistSigmaAt(float3 p, uint worldFlags, uint64_t ambientEffectsAddr) {
    if ((worldFlags & WORLD_FLAG_AMBIENT_EFFECTS) == 0u || ambientEffectsAddr == 0) {
        return 0.0;
    }
    ConstPtr<AmbientEffects> fx = ConstPtr<AmbientEffects>(ambientEffectsAddr);
    if (!(fx.header.y > 0.5)) {
        return 0.0;
    }
    uint count = min(uint(max(fx.header.y, 0.0)), AMBIENT_MAX_MIST);
    float sigma = 0.0;
    [loop]
    for (uint i = 0u; i < count; ++i) {
        AmbientMist m = fx.mist[i];
        float radius = m.centerRadius.w;
        if (!(radius > 0.01)) {
            continue;
        }
        float3 d = p - m.centerRadius.xyz;
        float verticalScale = lerp(1.0, 0.70, saturate(m.params.z));
        d.y *= verticalScale;
        float distSq = dot(d, d);
        if (distSq >= radius * radius) {
            continue;
        }
        float radial = 1.0 - smoothstep(0.15, 1.0, sqrt(distSq) / radius);
        float rise = max(d.y / verticalScale, 0.0);
        float vertical = exp(-rise * max(m.params.y, 0.05));
        sigma += max(m.params.x, 0.0) * radial * radial * vertical;
    }
    return min(sigma, 6.0);
}

public float ambientMistSigma(float3 p, WorldPush push) {
    return ambientMistSigmaAt(p, push.flags, push.ambientEffectsAddr);
}
