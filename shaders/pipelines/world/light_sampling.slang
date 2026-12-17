// Light selection and proposal-PDF helpers shared by the ray-tracing lighting code and the RIS
// tile-pool compute pass. Depends only on world_common and rng so the compute pass can evaluate the
// exact same proposal distribution without pulling in ray-tracing bindings.

module light_sampling;

import world_common;
import rng;

public struct LightSampleEnv {
    public uint64_t lightAliasAddr;
    public uint64_t lightLocalAliasAddr;
    public uint64_t lightGridCellAddr;
    public uint64_t lightGridSpanAddr;
    public float3 lightRebaseOffset;
    public float lightInvPowerSum;
    public float3 lightGridOrigin;
    public float lightGridCellSize;
    public int3 lightGridDims;
    public uint lightCount;
};

public LightSampleEnv makeLightSampleEnv(WorldPushConstants pc, WorldPush push) {
    LightSampleEnv env;
    env.lightAliasAddr = pc.lightAliasAddr;
    env.lightLocalAliasAddr = pc.lightLocalAliasAddr;
    env.lightGridCellAddr = pc.lightGridCellAddr;
    env.lightGridSpanAddr = pc.lightGridSpanAddr;
    env.lightRebaseOffset = push.lightRebase.xyz;
    env.lightInvPowerSum = push.lightRebase.w;
    env.lightGridOrigin = push.lightGridOrigin.xyz;
    env.lightGridCellSize = push.lightGridOrigin.w;
    env.lightGridDims = push.lightGridDims.xyz;
    env.lightCount = push.lightCount;
    return env;
}

public LightSampleEnv makeLightSampleEnv(RisPoolPush pc, WorldPush push) {
    LightSampleEnv env;
    env.lightAliasAddr = pc.lightAliasAddr;
    env.lightLocalAliasAddr = pc.lightLocalAliasAddr;
    env.lightGridCellAddr = pc.lightGridCellAddr;
    env.lightGridSpanAddr = pc.lightGridSpanAddr;
    env.lightRebaseOffset = push.lightRebase.xyz;
    env.lightInvPowerSum = push.lightRebase.w;
    env.lightGridOrigin = push.lightGridOrigin.xyz;
    env.lightGridCellSize = push.lightGridOrigin.w;
    env.lightGridDims = push.lightGridDims.xyz;
    env.lightCount = push.lightCount;
    return env;
}

// Select one light from the emitted-power distribution in O(1).
public void selectGlobalLight(LightSampleEnv env, inout uint proposalSeed, out uint lightIndex) {
    if (env.lightCount == 0u) {
        lightIndex = 0u;
        return;
    }
    float aliasSample = rndf(proposalSeed) * float(env.lightCount);
    uint column = min(uint(aliasSample), env.lightCount - 1u);
    if (env.lightAliasAddr != 0) {
        LightAlias a = ConstPtr<LightAlias>(env.lightAliasAddr)[column];
        bool self = aliasSample - float(column) < a.accept;
        lightIndex = self ? column : a.aliasIndex;
    } else {
        lightIndex = column;
    }
}

public bool findLightGridCell(LightSampleEnv env, float3 p, out LightGridCell cell, out int3 cellCoord) {
    cell.spanOffset = 0u;
    cell.spanCount = 0u;
    cell.invWeightSum = 0.0;
    cellCoord = int3(0, 0, 0);
    if (env.lightGridCellAddr == 0 || env.lightGridSpanAddr == 0) return false;
    int3 coord = int3(floor((p - env.lightGridOrigin) / env.lightGridCellSize));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= env.lightGridDims.x
            || coord.y >= env.lightGridDims.y
            || coord.z >= env.lightGridDims.z) return false;
    uint linear = (uint(coord.z) * uint(env.lightGridDims.y) + uint(coord.y))
            * uint(env.lightGridDims.x) + uint(coord.x);
    cell = ConstPtr<LightGridCell>(env.lightGridCellAddr)[linear];
    cellCoord = coord;
    return cell.spanCount > 0u;
}

public void selectSectionLight(LightSampleEnv env, uint firstLight, uint lightCount, inout uint proposalSeed,
                        out uint lightIndex) {
    if (lightCount == 0u) {
        lightIndex = firstLight;
        return;
    }
    float aliasSample = rndf(proposalSeed) * float(lightCount);
    uint column = min(uint(aliasSample), lightCount - 1u);
    LightAlias alias = ConstPtr<LightAlias>(env.lightLocalAliasAddr)[firstLight + column];
    bool self = aliasSample - float(column) < alias.accept;
    uint localIndex = self ? column : alias.aliasIndex;
    lightIndex = firstLight + localIndex;
}

public float unpackUnsignedFloat(uint bits, uint mantissaBits) {
    uint mantissaMask = (1u << mantissaBits) - 1u;
    uint mantissa = bits & mantissaMask;
    uint exponent = (bits >> mantissaBits) & 31u;
    if (exponent == 0u) {
        return float(mantissa) * exp2(float(1 - 15 - int(mantissaBits)));
    }
    return (1.0 + float(mantissa) / float(1u << mantissaBits))
            * exp2(float(int(exponent) - 15));
}

public float3 lightRadiance(Light light) {
    uint packed = light.le;
    return float3(unpackUnsignedFloat(packed & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 11u) & 0x7ffu, 6u),
            unpackUnsignedFloat((packed >> 22u) & 0x3ffu, 5u));
}

public int3 lightSectionCoord(Light light) {
    uint packed = light.section;
    return int3(int(packed & 0x3ffu), int((packed >> 10u) & 0x3ffu),
            int((packed >> 20u) & 0x3ffu));
}

// The half axes share three lanes two-at-a-time; see the Light record in world_common.
public float3 lightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

public float3 lightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

// U x V drives both the emitter normal and the rectangle area, so it is computed once and shared.
public float3 lightCrossUV(Light light) {
    return cross(lightHalfU(light), lightHalfV(light));
}

// The rect spans 2U x 2V, so its area is 4|U x V|.
public float lightArea(Light light) {
    return 4.0 * length(lightCrossUV(light));
}

public float3 lightGeometricNormal(Light light) {
    float3 normal = normalize(lightCrossUV(light));
    return (light.section & 0x40000000u) != 0u ? -normal : normal;
}

public float proposalPdf(LightSampleEnv env, Light light, float3 le, LightGridCell cell, int3 cellCoord,
                  float localProbability) {
    if (env.lightCount == 0u) {
        return 0.0;
    }
    float power = max(0.0, lightArea(light) * luminance(le));
    float globalPdf = env.lightAliasAddr != 0
            ? power * env.lightInvPowerSum : 1.0 / float(env.lightCount);
    float localPdf = 0.0;
    if (localProbability > 0.0 && power > 0.0) {
        int3 delta = lightSectionCoord(light) - cellCoord;
        int3 absDelta = abs(delta);
        int chebyshev = max(absDelta.x, max(absDelta.y, absDelta.z));
        if (chebyshev <= 3) {
            float shellTaper = chebyshev >= 3 ? 0.30 : (chebyshev == 2 ? 0.70 : 1.0);
            float3 deltaF = float3(delta);
            localPdf = power * shellTaper * cell.invWeightSum / max(1.0, dot(deltaF, deltaF));
        }
    }
    return localProbability * localPdf + (1.0 - localProbability) * globalPdf;
}

public void selectLightGridSpanLight(LightSampleEnv env, LightGridCell cell, inout uint proposalSeed,
                              out uint lightIndex) {
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(env.lightGridSpanAddr);
    float aliasSample = rndf(proposalSeed) * float(cell.spanCount);
    uint column = min(uint(aliasSample), cell.spanCount - 1u);
    LightGridSpan span = spans[cell.spanOffset + column];
    bool self = aliasSample - float(column) < span.accept;
    uint firstLight = self ? span.firstLight : span.aliasFirstLight;
    uint lightCount = self ? (span.packedLightCounts & 0xffffu)
            : (span.packedLightCounts >> 16u);
    selectSectionLight(env, firstLight, lightCount, proposalSeed, lightIndex);
}

// Sample the exact mixture q = alpha*qCell + (1-alpha)*qGlobal. qCell first selects a nearby section
// by emitted power and section distance, then its section-local power alias. Every light in
// the neighborhood is represented without a fixed cap; qGlobal gives distant lights full support.
// Alias spans make weighted local selection O(1). The mixture PDF is reconstructed after the single
// Light48 load: section power cancels with the section-local light PDF.
public void selectLightGridLight(LightSampleEnv env, LightGridCell cell, bool useLocal, inout uint proposalSeed,
                          out uint lightIndex) {
    if (useLocal) {
        selectLightGridSpanLight(env, cell, proposalSeed, lightIndex);
    } else {
        selectGlobalLight(env, proposalSeed, lightIndex);
    }
}
