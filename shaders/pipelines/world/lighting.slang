// Direct lighting: the emitter light grid, RIS reservoirs, and reservoir shading.
// INDIRECT PASS ONLY — the primary pass shades nothing. Depends on trace and math.

// contribution weight, M the effective sample count. wSum/phat are streaming scratch (not persisted).

import world_common;
import world_core;
import bindings;
import math;
import trace;
import dynamic_lights;

public struct Reservoir {
    public float3 pos;  // light sample point (rebased world space)
    public float3 lnrm; // emitter outward normal
    public float3 le;   // emitter radiance
    public float area;  // emitter rectangle area (the area-light pdf factor)
    public float M;
    public float W;
    public float wSum;
    public float phat;
};

public Reservoir resEmpty() {
    Reservoir r;
    r.pos = float3(0.0, 0.0, 0.0);
    r.lnrm = float3(0.0, 0.0, 0.0);
    r.le = float3(0.0, 0.0, 0.0);
    r.area = 0.0;
    r.M = 0.0;
    r.W = 0.0;
    r.wSum = 0.0;
    r.phat = 0.0;
    return r;
}

// ---- ReSTIR DI reservoir history. One 64-byte record per render pixel, double-buffered by
// RtReservoirBuffer. A record carries the selected light sample (geometry and radiance), the
// receiver surface identity used to validate reprojection, and the frame tag that rejects stale or
// cross-resolution history. Light positions are camera-relative so terrain rebasing never moves a
// stored emitter; leArea folds the emitter rectangle area into radiance, matching evalSampleContrib.
public struct RestirReservoir {
    public float3 lightCamRel;   // selected emitter point relative to the frame's camera
    public float  M;             // effective sample count represented by this reservoir
    public float3 lightLeArea;   // emitter radiance * emitter area
    public float  W;             // unbiased contribution weight relative to stored phat
    public float3 hitCamRel;     // receiver surface point relative to the frame's camera
    public uint   lightNormal;   // oct-encoded emitter geometric normal
    public uint   surfaceNormal; // oct-encoded receiver normal
    public uint   frameTag;      // worldPush.frameIndex that wrote this record
    public float  lastVisibility; // shadow-ray transmittance scalar for visibility weighting
    public uint   flags;         // bit0 = valid primary-surface reservoir
};

public static const uint RESTIR_RECORD_VALID = 1u;
public static const uint RESTIR_CONFIG_ENABLED = 1u;
public static const uint RESTIR_CONFIG_QUALITY_SHIFT = 1u;
public static const uint RESTIR_CONFIG_RESET = 1u << 3u;
// Spatial/temporal reuse is disabled across teleports and large camera cuts; reprojection
// validation rejects ordinary motion that leaves the view cone.
public static const float RESTIR_MAX_CAMERA_JUMP = 16.0;
public static const float RESTIR_TEMPORAL_NORMAL_COS = 0.85;
public static const float RESTIR_SPATIAL_NORMAL_COS = 0.85;
public static const float RESTIR_TEMPORAL_DEPTH_SCALE = 0.01;
public static const float RESTIR_SPATIAL_DEPTH_SCALE = 0.015;
public static const float RESTIR_MIN_SURFACE_TOLERANCE = 0.05;
// Final estimator luminance cap (absolute scene units) prevents a stale or mismatched light
// sample from carrying unbounded weight across frames.
public static const float RESTIR_MAX_ESTIMATE_LUMINANCE = HALF_MAX;

public struct RestirSettings {
    public bool enabled;
    public bool resetHistory;
    public uint quality;
    public uint spatialRadius;
    public uint spatialSamples;
    public float reuseStrength;
    public float maxM;
};

public bool restirActive() {
    return (pc.restirConfig & RESTIR_CONFIG_ENABLED) != 0u && pc.reservoirCurrAddr != 0;
}

// Quality tiers mirror RtReservoirBuffer: Low = 4 cardinal taps, Medium = 8 taps at radius 1,
// High = 8 taps at radius 2; reuse strength and effective-M cap grow with quality.
public RestirSettings restirSettings() {
    RestirSettings s;
    uint config = pc.restirConfig;
    s.enabled = (config & RESTIR_CONFIG_ENABLED) != 0u && pc.reservoirCurrAddr != 0;
    s.resetHistory = (config & RESTIR_CONFIG_RESET) != 0u || pc.reservoirPrevAddr == 0;
    s.quality = (config >> RESTIR_CONFIG_QUALITY_SHIFT) & 3u;
    if (s.quality == 0u) {
        s.spatialRadius = 1u;
        s.spatialSamples = 4u;
        s.reuseStrength = 0.5;
        s.maxM = 16.0;
    } else if (s.quality == 1u) {
        s.spatialRadius = 1u;
        s.spatialSamples = 8u;
        s.reuseStrength = 0.75;
        s.maxM = 32.0;
    } else {
        s.spatialRadius = 2u;
        s.spatialSamples = 8u;
        s.reuseStrength = 1.0;
        s.maxM = 64.0;
    }
    return s;
}

public uint restirPackNormal(float3 direction) {
    float3 n = direction / max(abs(direction.x) + abs(direction.y) + abs(direction.z), 1.0e-20);
    float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
    float2 oct = n.z >= 0.0 ? n.xy : (1.0 - abs(n.yx)) * signNotZero;
    float2 encoded = oct * 0.5 + 0.5;
    uint2 q = uint2(round(clamp(encoded, float2(0.0), float2(1.0)) * 65535.0));
    return q.x | (q.y << 16u);
}

public float3 restirUnpackNormal(uint packed) {
    float2 encoded = float2(float(packed & 0xffffu), float(packed >> 16u)) / 65535.0;
    float2 oct = encoded * 2.0 - 1.0;
    float3 n = float3(oct, 1.0 - abs(oct.x) - abs(oct.y));
    if (n.z < 0.0) {
        float2 signNotZero = float2(n.x >= 0.0 ? 1.0 : -1.0, n.y >= 0.0 ? 1.0 : -1.0);
        n.xy = (1.0 - abs(n.yx)) * signNotZero;
    }
    return normalize(n);
}

public RestirReservoir restirEmptyRecord(uint frameTag) {
    RestirReservoir rec = {};
    rec.frameTag = frameTag;
    rec.flags = 0u;
    return rec;
}

public RestirReservoir restirLoadRecord(uint pixelIndex) {
    RestirReservoir rec = {};
    if (pc.reservoirPrevAddr == 0) {
        return rec;
    }
    return ConstPtr<RestirReservoir>(pc.reservoirPrevAddr)[pixelIndex];
}

public void restirStoreRecord(uint pixelIndex, RestirReservoir rec) {
    if (pc.reservoirCurrAddr != 0) {
        DevicePtr<RestirReservoir>(pc.reservoirCurrAddr)[pixelIndex] = rec;
    }
}

public RestirReservoir restirMakeRecord(Reservoir r, float3 hitCamRel, float3 n, uint frameTag,
                                        float visibility) {
    RestirReservoir rec;
    rec.lightCamRel = r.pos - worldPush.camOffset;
    rec.M = r.M;
    rec.lightLeArea = r.le * r.area;
    rec.W = r.W;
    rec.hitCamRel = hitCamRel;
    rec.lightNormal = restirPackNormal(r.lnrm);
    rec.surfaceNormal = restirPackNormal(n);
    rec.frameTag = frameTag;
    rec.lastVisibility = clamp(visibility, 0.0, 1.0);
    rec.flags = RESTIR_RECORD_VALID;
    return rec;
}

public float restirVisibilityWeight(float visibility) {
    return 0.25 + 0.75 * clamp(visibility, 0.0, 1.0);
}

// A reused record is valid only when it was written by the immediately preceding frame and its
// receiver surface matches the current hit in normal and position. Depth-relative tolerance keeps
// the check stable at distance and across resolution jitter.
public bool restirSurfaceMatches(RestirReservoir rec, uint frameTag, float3 n,
                                 float3 currentHitRelPrevCam, float depth, float minNormalCos,
                                 float depthScale) {
    if (rec.flags == 0u || !(rec.M > 0.0) || !(rec.W > 0.0) || !isfinite(rec.W)) {
        return false;
    }
    if (rec.frameTag != (frameTag - 1u)) {
        return false;
    }
    if (!all(isfinite(rec.hitCamRel)) || !all(isfinite(rec.lightCamRel))
            || !all(isfinite(rec.lightLeArea))) {
        return false;
    }
    float3 previousNormal = restirUnpackNormal(rec.surfaceNormal);
    if (dot(previousNormal, n) < minNormalCos) {
        return false;
    }
    float tolerance = max(RESTIR_MIN_SURFACE_TOLERANCE, depth * depthScale);
    float3 delta = rec.hitCamRel - currentHitRelPrevCam;
    return dot(delta, delta) <= tolerance * tolerance;
}

public int2 restirSpatialOffset(uint index, uint radius) {
    int2 direction;
    if (index < 4u) {
        direction = index == 0u ? int2(1, 0)
                : (index == 1u ? int2(0, 1)
                : (index == 2u ? int2(-1, 0) : int2(0, -1)));
    } else {
        uint j = index - 4u;
        int sx = (j == 0u || j == 3u) ? 1 : -1;
        int sy = (j == 0u || j == 1u) ? 1 : -1;
        direction = int2(sx, sy);
    }
    return direction * int(radius);
}

// Merge one reused reservoir sample into the current reservoir. The merge weight is the standard
// generalized-RIS/MIS weight phat * W * effectiveM; the candidate sample count is capped
// (M-capping) and scaled by the visibility/reuse factor in both the weight and the sample count so
// the combined estimator stays energy-conserving when targets agree. Visibility confidence and
// spatial reuse strength therefore reduce reuse correlation rather than dimming reused light.
public void restirMergeSample(inout Reservoir r, inout float wSum, inout float mTotal,
                              inout bool hasSample, RestirReservoir rec, float mEff,
                              float visibilityWeight, float3 hitPos, float3 n, float3 v,
                              float3 rd, float3 diffAlb, float3 F0, float rough, float sss,
                              inout uint seed) {
    if (!(mEff > 0.0) || !(rec.W > 0.0) || !(visibilityWeight > 0.0)) {
        return;
    }
    float effectiveM = mEff * visibilityWeight;
    if (!(effectiveM > 0.0) || !isfinite(effectiveM)) {
        return;
    }
    float3 sp = rec.lightCamRel - worldPush.camDelta + worldPush.camOffset;
    float3 lnrm = restirUnpackNormal(rec.lightNormal);
    float3 leArea = rec.lightLeArea;
    float phat;
    evalSampleContrib(sp, lnrm, leArea, 1.0, hitPos, n, v, rd,
            diffAlb, F0, rough, false, sss, phat);
    if (!(phat > 0.0) || !isfinite(phat)) {
        return;
    }
    float mergeWeight = phat * rec.W * effectiveM;
    if (!(mergeWeight > 0.0) || !isfinite(mergeWeight)) {
        return;
    }
    mTotal += effectiveM;
    wSum += mergeWeight;
    if (rndf(seed) * wSum < mergeWeight) {
        r.pos = sp;
        r.lnrm = lnrm;
        r.le = leArea;
        r.area = 1.0;
        r.phat = phat;
        hasSample = true;
    }
}

// Unshadowed contribution of a fixed light sample point at surface (hitPos,n,v); out p-hat = its
// luminance (the resampling target). Evaluated from the UNBIASED hitPos — SURF_BIAS is applied only to
// the shadow-ray origin in shadeReservoir, on whichever side the survivor sample lands. Three receiver
// modes share one target function because they are mutually exclusive per candidate:
//   - front hemisphere (ndl>0): the same Lambert(+GGX) BRDF split the sun NEE uses;
//   - twoSided (particles): billboards have no back face, ndl=abs(ndl) folds both sides into the front;
//   - back hemisphere with sss>0 (LabPBR leaves/grass): HG transmission phase — cosT = dot(wi,rd) peaks
//     when the ray points from the light through the slab toward the camera (same as the sun SSS term).
public float3 evalSampleContrib(float3 sp, float3 lnrm, float3 le, float area, float3 hitPos, float3 n,
                         float3 v, float3 rd, float3 diffAlb, float3 F0, float rough,
                         bool twoSided, float sss, out float phat) {
    phat = 0.0;
    float3 toL = sp - hitPos;
    float dist2 = dot(toL, toL);
    if (dist2 < 1.0e-6) {
        return float3(0.0, 0.0, 0.0);
    }
    float dist = sqrt(dist2);
    float3 wi = toL / dist;
    float cosL = max(0.0, dot(lnrm, -wi));
    if (cosL <= 0.0) {
        return float3(0.0, 0.0, 0.0); // receiver behind the emitter face
    }
    float ndl = dot(n, wi);
    if (twoSided) {
        ndl = abs(ndl);
    }
    float3 contrib = float3(0.0, 0.0, 0.0);
    if (ndl > 0.0) {
        float G = ndl * cosL / dist2; // area-light geometry term (x area)
        float3 brdf = diffAlb * INV_PI;
        // twoSided callers are particle billboards, which pass rough=1/F0=0 and want diffuse-only
        // shading: fresnelSchlick still returns up to full white at grazing angles even with F0=0 (that
        // IS the Fresnel effect), so skipping the term here — not just zeroing F0 — is what keeps
        // billboards from picking up a rim highlight they were never meant to have.
        if (!twoSided) {
            float3 h = normalize(wi + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            float D = ggxD(ndh, rough);
            float Gs = ggxG1(ndv, rough) * ggxG1(ndl, rough);
            float3 Fs = fresnelSchlick(vdh, F0);
            brdf += (D * Gs) * Fs / (4.0 * ndv * ndl);
        }
        contrib = brdf * le * (G * area);
    } else if (sss > 0.0) {
        float backNdl = -ndl;
        float G = backNdl * cosL / dist2;
        float cosT = dot(wi, rd);
        contrib = diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * le * (G * area);
    }
    phat = luminance(contrib);
    return contrib;
}

// Select one light from the emitted-power distribution in O(1).
public void selectGlobalLight(inout uint proposalSeed, out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(worldPush.lightCount);
    uint column = min(uint(aliasSample), worldPush.lightCount - 1u);
    if (pc.lightAliasAddr != 0) {
        LightAlias a = ConstPtr<LightAlias>(pc.lightAliasAddr)[column];
        bool self = aliasSample - float(column) < a.accept;
        lightIndex = self ? column : a.aliasIndex;
    } else {
        lightIndex = column;
    }
}

public bool findLightGridCell(float3 p, out LightGridCell cell, out int3 cellCoord) {
    cell.spanOffset = 0u;
    cell.spanCount = 0u;
    cell.invWeightSum = 0.0;
    cellCoord = int3(0, 0, 0);
    if (pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0) return false;
    int3 coord = int3(floor((p - worldPush.lightGridOrigin.xyz) / worldPush.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= worldPush.lightGridDims.x
            || coord.y >= worldPush.lightGridDims.y
            || coord.z >= worldPush.lightGridDims.z) return false;
    uint linear = (uint(coord.z) * uint(worldPush.lightGridDims.y) + uint(coord.y))
            * uint(worldPush.lightGridDims.x) + uint(coord.x);
    cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    cellCoord = coord;
    return cell.spanCount > 0u;
}

public void selectSectionLight(uint firstLight, uint lightCount, inout uint proposalSeed,
                        out uint lightIndex) {
    float aliasSample = rndf(proposalSeed) * float(lightCount);
    uint column = min(uint(aliasSample), lightCount - 1u);
    LightAlias alias = ConstPtr<LightAlias>(pc.lightLocalAliasAddr)[firstLight + column];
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

public float proposalPdf(Light light, float3 le, LightGridCell cell, int3 cellCoord,
                  float localProbability) {
    float power = max(0.0, lightArea(light) * luminance(le));
    float globalPdf = pc.lightAliasAddr != 0
            ? power * worldPush.lightRebase.w : 1.0 / float(worldPush.lightCount);
    float localPdf = 0.0;
    if (localProbability > 0.0 && power > 0.0) {
        int3 delta = lightSectionCoord(light) - cellCoord;
        if (all(abs(delta) <= int3(2, 2, 2))) {
            float3 deltaF = float3(delta);
            localPdf = power * cell.invWeightSum / max(1.0, dot(deltaF, deltaF));
        }
    }
    return localProbability * localPdf + (1.0 - localProbability) * globalPdf;
}

public void selectLightGridSpanLight(LightGridCell cell, inout uint proposalSeed,
                              out uint lightIndex) {
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    float aliasSample = rndf(proposalSeed) * float(cell.spanCount);
    uint column = min(uint(aliasSample), cell.spanCount - 1u);
    LightGridSpan span = spans[cell.spanOffset + column];
    bool self = aliasSample - float(column) < span.accept;
    uint firstLight = self ? span.firstLight : span.aliasFirstLight;
    uint lightCount = self ? (span.packedLightCounts & 0xffffu)
            : (span.packedLightCounts >> 16u);
    selectSectionLight(firstLight, lightCount, proposalSeed, lightIndex);
}

// Sample the exact mixture q = alpha*qCell + (1-alpha)*qGlobal. qCell first selects a nearby section
// by emitted power and section distance, then its section-local power alias. Every light in
// the neighborhood is represented without a fixed cap; qGlobal gives distant lights full support.
// Alias spans make weighted local selection O(1). The mixture PDF is reconstructed after the single
// Light48 load: section power cancels with the section-local light PDF.
public void selectLightGridLight(LightGridCell cell, bool useLocal, inout uint proposalSeed,
                          out uint lightIndex) {
    if (useLocal) {
        selectLightGridSpanLight(cell, proposalSeed, lightIndex);
    } else {
        selectGlobalLight(proposalSeed, lightIndex);
    }
}

// ---- RIS cost profile. Temporary probes pinned the candidate walk out of the shader to bound what
// memory-side RIS work could ever be worth. Against an
// 18.0ms frame at M=8, removing every dependent load (span -> alias -> record) and all lane divergence
// saved 5.9ms — a third of the frame. Split by vertex that was ~4.3ms at secondary vertices against
// ~1.1ms at the primary hit, and forcing coherent selection recovered at most 1.3ms of it. So the cost
// was chasing depth, not divergence, and it lived at secondary vertices. A presampled candidate pool
// would attack the same 5.9ms structurally, but see the note on
// proposalSeed in tracePath for why it should share the pool rather than the seed.

// Initial RIS over M power-weighted candidates -> one resampled sample, no shadow ray yet. The chosen
// sample's W = wSum / (M * p-hat); M counts every candidate, including zero-weight ones.
public Reservoir risInitial(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, inout uint seed, inout uint proposalSeed) {
    Reservoir r = resEmpty();
    LightGridCell gridCell;
    int3 gridCellCoord;
    float3 gridLookup = hitPos;
    if (pc.lightGridCellAddr != 0) {
        // Stochastically blend across hard section boundaries. Every cell proposal retains full global
        // support, so conditioning on this independently jittered lookup remains unbiased.
        gridLookup += (float3(rndf(proposalSeed), rndf(proposalSeed), rndf(proposalSeed)) - 0.5)
                * worldPush.lightGridOrigin.w;
    }
    bool hasGridCell = findLightGridCell(gridLookup, gridCell, gridCellCoord);
    uint candidateCount = worldPush.risCandidates;
    r.M = float(candidateCount);
    // Deterministically stratify the proposal mixture. At the default M=8 this schedules exactly six
    // local and two global candidates, with every lane taking the same branch for a given candidate.
    // Counts that are not divisible by four use the nearest practical split with at least one global
    // candidate; M=1 is global-only so the estimator retains full support.
    uint globalCandidateCount = hasGridCell
            ? max(1u, (candidateCount + 2u) / 4u) : candidateCount;
    uint localCandidateCount = candidateCount - globalCandidateCount;
    float localProbability = float(localCandidateCount) / float(candidateCount);
    for (uint c = 0u; c < candidateCount; c++) {
        uint li;
        uint globalsBefore = (c * globalCandidateCount) / candidateCount;
        uint globalsAfter = ((c + 1u) * globalCandidateCount) / candidateCount;
        bool useLocal = hasGridCell && globalsAfter == globalsBefore;
        selectLightGridLight(gridCell, useLocal, proposalSeed, li);
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        // Soft shadows: uniform point on the emitter rectangle ((s,t) in [-1,1]^2, pdf 1/area).
        float s = rndf(seed) * 2.0 - 1.0;
        float t = rndf(seed) * 2.0 - 1.0;
        float3 sp = lg.pos + worldPush.lightRebase.xyz
                + s * lightHalfU(lg) + t * lightHalfV(lg);
        float3 le = lightRadiance(lg);
        float3 lightNormal = lightGeometricNormal(lg);
        float area = lightArea(lg);
        float phat;
        evalSampleContrib(sp, lightNormal, le, area, hitPos, n, v, rd,
                diffAlb, F0, rough, twoSided, sss, phat);
        if (phat <= 0.0) {
            continue;
        }
        float sourcePdf = proposalPdf(lg, le, gridCell, gridCellCoord, localProbability);
        float w = phat / max(sourcePdf, 1.0e-20);
        r.wSum += w;
        if (rndf(seed) * r.wSum < w) { // weighted reservoir update
            r.pos = sp;
            r.lnrm = lightNormal;
            r.le = le;
            r.area = area;
            r.phat = phat;
        }
    }
    r.W = r.phat > 0.0 ? (r.wSum / (r.M * r.phat)) : 0.0;
    return r;
}

// Shade a finalized reservoir: recompute the survivor's contribution at (hitPos,n,v), cast ONE shadow
// ray, and return throughput-free radiance contrib*vis*W. The one ray serves whichever term fired for
// the survivor (front BRDF, twoSided billboard, or SSS backscatter) — the origin is biased toward the
// sample's side of the surface.
public float3 shadeReservoirDetailed(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                      float3 F0, float rough, bool twoSided, float sss, out float3 visibilityOut) {
    visibilityOut = float3(0.0, 0.0, 0.0);
    if (s.W <= 0.0 || s.phat <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    float phat;
    float3 contrib = evalSampleContrib(s.pos, s.lnrm, s.le, s.area, hitPos, n, v, rd,
            diffAlb, F0, rough, twoSided, sss, phat);
    if (phat <= 0.0) {
        return float3(0.0, 0.0, 0.0);
    }
    // Pick the shadow-ray origin on the sample's side of the surface FIRST, then measure the ray from
    // that origin — measuring dist from hitPos while tracing from the biased origin shifts the ray tip
    // up to SURF_BIAS*ndl toward the emitter plane, beating the 0.001*dist stop-short margin for lights
    // closer than ~SURF_BIAS/0.001 blocks -> shadow ray hits the emitter's own face -> per-texel black.
    float side = dot(n, s.pos - hitPos) >= 0.0 ? 1.0 : -1.0;
    float3 origin = hitPos + side * n * SURF_BIAS;
    float3 toL = s.pos - origin;
    float dist = length(toL);
    // Stop just short of the sample point so the ray doesn't self-occlude on the emitter's own face.
    VisibilityResult shadow = visibility(origin, toL / dist, dist * 0.999);
    float3 vis = shadow.transmittance;
    visibilityOut = vis;
    return contrib * vis * s.W;
}

public float3 shadeReservoir(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                      float3 F0, float rough, bool twoSided, float sss) {
    float3 vis;
    return shadeReservoirDetailed(s, hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss, vis);
}

// Primary-hit ReSTIR DI. Generates the initial RIS reservoir, reuses the reprojected previous-frame
// reservoir plus a small neighborhood of validated previous-frame reservoirs with MIS/visibility
// weighting, shades the winner with one shadow ray, and writes the finalized reservoir for the next
// frame. The returned radiance is unscaled by throughput/spp; the caller scales it to replace the
// primary direct-lighting estimate for every configured sample of this pixel.
public void shadeRestirPrimary(float3 hitPos, float3 n, float3 v, float3 rd,
                               float3 diffAlb, float3 F0, float rough, float sss,
                               uint2 dimensions, uint pixelIndex,
                               inout uint seed, inout uint proposalSeed,
                               out float3 directRadiance) {
    RestirSettings settings = restirSettings();
    uint frameTag = worldPush.frameIndex;
    float3 hitCamRel = hitPos - worldPush.camOffset;

    Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, false, sss, seed, proposalSeed);
    float wSum = r.wSum;
    float mTotal = r.M;
    bool hasSample = r.phat > 0.0 && r.W > 0.0;

    float depth = length(hitCamRel);
    float3 currentHitRelPrevCam = hitCamRel + worldPush.camDelta;
    bool canReuse = !settings.resetHistory && pc.reservoirPrevAddr != 0
            && all(isfinite(worldPush.camDelta))
            && length(worldPush.camDelta) <= RESTIR_MAX_CAMERA_JUMP;
    if (canReuse) {
        float4 prevClip = mul(worldPush.prevViewProj, float4(currentHitRelPrevCam, 1.0));
        if (prevClip.w > 1.0e-6) {
            float2 prevNdc = prevClip.xy / prevClip.w;
            float2 prevUv = prevNdc * 0.5 + 0.5;
            if (all(prevUv >= float2(0.0)) && all(prevUv < float2(1.0))) {
                int2 prevPix = int2(prevUv * float2(dimensions));
                if (prevPix.x >= 0 && prevPix.y >= 0
                        && prevPix.x < int(dimensions.x) && prevPix.y < int(dimensions.y)) {
                    uint prevIndex = uint(prevPix.y) * dimensions.x + uint(prevPix.x);
                    RestirReservoir center = restirLoadRecord(prevIndex);
                    if (restirSurfaceMatches(center, frameTag, n, currentHitRelPrevCam, depth,
                            RESTIR_TEMPORAL_NORMAL_COS, RESTIR_TEMPORAL_DEPTH_SCALE)) {
                        float centerM = min(center.M, settings.maxM);
                        restirMergeSample(r, wSum, mTotal, hasSample, center, centerM,
                                restirVisibilityWeight(center.lastVisibility),
                                hitPos, n, v, rd, diffAlb, F0, rough, sss, seed);
                    }
                    uint spatialSamples = settings.spatialSamples;
                    for (uint i = 0u; i < spatialSamples; ++i) {
                        int2 offset = restirSpatialOffset(i, settings.spatialRadius);
                        int2 neighborPix = prevPix + offset;
                        if (neighborPix.x < 0 || neighborPix.y < 0
                                || neighborPix.x >= int(dimensions.x)
                                || neighborPix.y >= int(dimensions.y)) {
                            continue;
                        }
                        uint neighborIndex = uint(neighborPix.y) * dimensions.x + uint(neighborPix.x);
                        RestirReservoir neighbor = restirLoadRecord(neighborIndex);
                        if (!restirSurfaceMatches(neighbor, frameTag, n, currentHitRelPrevCam, depth,
                                RESTIR_SPATIAL_NORMAL_COS, RESTIR_SPATIAL_DEPTH_SCALE)) {
                            continue;
                        }
                        float neighborM = min(neighbor.M, settings.maxM);
                        float misWeight = settings.reuseStrength
                                * restirVisibilityWeight(neighbor.lastVisibility);
                        restirMergeSample(r, wSum, mTotal, hasSample, neighbor, neighborM,
                                misWeight, hitPos, n, v, rd, diffAlb, F0, rough, sss, seed);
                    }
                }
            }
        }
    }

    if (hasSample && r.phat > 0.0 && wSum > 0.0 && mTotal > 0.0
            && isfinite(wSum) && isfinite(mTotal) && isfinite(r.phat)) {
        r.M = mTotal;
        r.W = wSum / (mTotal * r.phat);
        float maxW = RESTIR_MAX_ESTIMATE_LUMINANCE / max(r.phat, 1.0e-20);
        r.W = min(r.W, maxW);
        r.wSum = wSum;
        float3 visVec;
        directRadiance = shadeReservoirDetailed(r, hitPos, n, v, rd, diffAlb, F0, rough,
                false, sss, visVec);
        float visibility = clamp(max(visVec.r, max(visVec.g, visVec.b)), 0.0, 1.0);
        restirStoreRecord(pixelIndex, restirMakeRecord(r, hitCamRel, n, frameTag, visibility));
    } else {
        directRadiance = float3(0.0, 0.0, 0.0);
        restirStoreRecord(pixelIndex, restirEmptyRecord(frameTag));
    }
}

// Dynamic point-light NEE. The one sample is uniformly selected from the published set and the
// implementation multiplies by that set's count, so this is unbiased even when the selected light's
// finite radius excludes the receiver.
public float3 shadeDynamicLights(float3 hitPos, float3 n, float3 v,
                                 float3 diffAlb, float3 F0, float rough,
                                 bool twoSided, inout uint seed) {
    return shadeDynamicLightsNee(hitPos, n, v, diffAlb, F0, rough, twoSided, seed);
}

// TLAS instance-mask bits (set on the Java side, ANDed against these per-ray cull masks):
//   bit 0 (0x01) — secondary rays: shadows, GI bounces, reflections.
//   bit 1 (0x02) — the primary camera ray.
// Terrain / entities / block entities keep 0xFF (both bits). Particles use 0x02: primary-visible
