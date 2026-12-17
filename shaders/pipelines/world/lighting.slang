// Direct lighting: the emitter light grid, RIS reservoirs, and reservoir shading.
// INDIRECT PASS ONLY — the primary pass shades nothing. Depends on trace and math.

// contribution weight, M the effective sample count. wSum/phat are streaming scratch (not persisted).

import world_common;
import world_core;
import bindings;
import math;
import rng;
import light_sampling;
import trace;
import water;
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
public static const uint RESTIR_CONFIG_TILE_POOL = 1u << 4u;
public static const uint RESTIR_CONFIG_DISOCLUSION_BOOST = 1u << 5u;
public static const uint RESTIR_CONFIG_VISIBILITY_REUSE = 1u << 6u;
// Tile candidate pool geometry, mirrored by RtRisPool.
public static const uint RIS_TILE_SIZE = 16u;
public static const uint RIS_POOL_SIZE = 128u;
public static const uint RIS_MAX_CANDIDATES = 32u;
public static const uint RIS_DISOCLUSION_MIN_CANDIDATES = 16u;
// Spatial/temporal reuse is disabled across teleports and large camera cuts; reprojection
// validation rejects ordinary motion that leaves the view cone.
public static const float RESTIR_MAX_CAMERA_JUMP = 16.0;
public static const float RESTIR_TEMPORAL_NORMAL_COS = 0.85;
public static const float RESTIR_SPATIAL_NORMAL_COS = 0.9;
public static const float RESTIR_TEMPORAL_DEPTH_SCALE = 0.01;
public static const float RESTIR_SPATIAL_DEPTH_SCALE = 0.008;
public static const float RESTIR_MIN_SURFACE_TOLERANCE = 0.05;
// Reused candidates whose merge weight exceeds this fraction of the accumulated weight sum are
// visibility-tested before merging; lighter candidates skip the extra shadow ray.
public static const float RESTIR_VISIBILITY_REUSE_FRACTION = 0.25;
// Exposure-adaptive firefly ceiling on a single primary ReSTIR DI reservoir estimate. Keeping the
// cap proportional to 1 / preExposure bounds outlier variance under both daylight and dark-adapted
// night scenes without dimming direct-hit emitters or legitimate bright rooms.
public static const float RESTIR_MAX_EXPOSED_ESTIMATE = 16.0;
public static const float RESTIR_MAX_ESTIMATE_LUMINANCE = 4096.0;

public float restirMaxEstimateLuminance(float preExposure) {
    return min(RESTIR_MAX_ESTIMATE_LUMINANCE,
            RESTIR_MAX_EXPOSED_ESTIMATE / max(preExposure, 1.0e-6));
}

public struct RestirSettings {
    public bool enabled;
    public bool resetHistory;
    public bool disocclusionBoost;
    public bool visibilityReuse;
    public uint quality;
    public uint spatialRadius;
    public uint spatialSamples;
    public float reuseStrength;
    public float maxM;
    public float spatialNormalCos;
    public float spatialDepthScale;
};

public bool restirActive() {
    return (pc.restirConfig & RESTIR_CONFIG_ENABLED) != 0u && pc.reservoirCurrAddr != 0;
}

// Quality tiers mirror RtReservoirBuffer: Low = 4 cardinal taps, Medium = 8 taps at radius 1,
// High = 8 taps at radius 2; reuse strength and effective-M cap grow with quality. The effective-M
// cap stays in the 10-20 range so temporal history cannot ghost moving lights or stale visibility.
public RestirSettings restirSettings() {
    RestirSettings s;
    uint config = pc.restirConfig;
    s.enabled = (config & RESTIR_CONFIG_ENABLED) != 0u && pc.reservoirCurrAddr != 0;
    s.resetHistory = (config & RESTIR_CONFIG_RESET) != 0u || pc.reservoirPrevAddr == 0;
    s.disocclusionBoost = (config & RESTIR_CONFIG_DISOCLUSION_BOOST) != 0u;
    s.visibilityReuse = (config & RESTIR_CONFIG_VISIBILITY_REUSE) != 0u;
    s.spatialNormalCos = pc.restirSpatialNormalCos > 0.0
            ? pc.restirSpatialNormalCos : RESTIR_SPATIAL_NORMAL_COS;
    s.spatialDepthScale = pc.restirSpatialDepthScale > 0.0
            ? pc.restirSpatialDepthScale : RESTIR_SPATIAL_DEPTH_SCALE;
    s.quality = (config >> RESTIR_CONFIG_QUALITY_SHIFT) & 3u;
    if (s.quality == 0u) {
        s.spatialRadius = 1u;
        s.spatialSamples = 2u;
        s.reuseStrength = 0.5;
        s.maxM = 12.0;
    } else if (s.quality == 1u) {
        s.spatialRadius = 1u;
        s.spatialSamples = 4u;
        s.reuseStrength = 0.75;
        s.maxM = 20.0;
    } else {
        s.spatialRadius = 2u;
        s.spatialSamples = 6u;
        s.reuseStrength = 1.0;
        s.maxM = 24.0;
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

public RestirReservoir restirMakeRecordPush(Reservoir r, float3 hitCamRel, float3 n, uint frameTag,
                                            float visibility, float3 camOffset) {
    RestirReservoir rec;
    rec.lightCamRel = r.pos - camOffset;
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

public RestirReservoir restirMakeRecord(Reservoir r, float3 hitCamRel, float3 n, uint frameTag,
                                        float visibility) {
    return restirMakeRecordPush(r, hitCamRel, n, frameTag, visibility, worldPush.camOffset);
}

public float restirVisibilityWeight(float visibility) {
    return 0.25 + 0.75 * clamp(visibility, 0.0, 1.0);
}

// A reused record is valid only when it was written by the immediately preceding frame and its
// receiver surface matches the current hit in normal, plane distance, and tangential distance.
// Separating plane distance from tangential distance keeps oblique floors and walls near screen
// borders eligible for reuse while still rejecting depth discontinuities.
public bool restirSurfaceMatches(RestirReservoir rec, uint frameTag, float3 n,
                                 float3 currentHitRelPrevCam, float depth, float minNormalCos,
                                 float depthScale, float lateralScale) {
    if (rec.flags == 0u || !(rec.M > 0.0) || !(rec.W >= 0.0) || !isfinite(rec.W)) {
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
    float planeTol = max(RESTIR_MIN_SURFACE_TOLERANCE, depth * depthScale);
    float3 delta = rec.hitCamRel - currentHitRelPrevCam;
    float planeDist = abs(dot(delta, n));
    if (planeDist > planeTol) {
        return false;
    }
    float lateralTol = max(planeTol * 6.0, depth * lateralScale);
    return dot(delta, delta) <= lateralTol * lateralTol;
}

public bool restirSurfaceMatches(RestirReservoir rec, uint frameTag, float3 n,
                                 float3 currentHitRelPrevCam, float depth, float minNormalCos,
                                 float depthScale) {
    return restirSurfaceMatches(rec, frameTag, n, currentHitRelPrevCam, depth, minNormalCos,
            depthScale, max(depthScale * 6.0, 0.06));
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

// Per-pixel stratified disk offset for spatial reuse. Randomizing angle and radius breaks up
// grid-aligned correlation streaks near screen borders so DLSS-RR does not smear reuse patches.
public int2 restirSpatialOffsetJittered(uint index, uint count, uint radius, inout uint seed) {
    float angle = (float(index) + rndf(seed)) * ((2.0 * PI) / max(float(count), 1.0));
    float r = lerp(1.0, max(float(radius), 1.0), sqrt(rndf(seed)));
    int2 off = int2(round(float2(cos(angle), sin(angle)) * r));
    if (off.x == 0 && off.y == 0) {
        off = int2((index & 1u) != 0u ? 1 : -1, (index & 2u) != 0u ? 1 : -1);
    }
    return off;
}

// Mirror out-of-bounds spatial offsets inward across viewport edges so border pixels retain a full
// neighborhood of valid in-screen history reservoirs instead of losing half their spatial taps.
public int2 restirMirrorNeighborCoord(int2 center, int2 offset, int2 dims) {
    int2 p = center + offset;
    if (p.x < 0 || p.x >= dims.x) {
        p.x = center.x - offset.x;
    }
    if (p.y < 0 || p.y >= dims.y) {
        p.y = center.y - offset.y;
    }
    return p;
}

// Visibility test used by temporal and spatial reuse for high-contribution candidates. The ray
// origin and stop-short margin match shadeReservoirDetailed so the binary keep/reject result agrees
// with the visibility factor the winning sample receives at final shading.
public float3 restirSampleTransmittance(float3 sp, float3 hitPos, float3 n) {
    float side = dot(n, sp - hitPos) >= 0.0 ? 1.0 : -1.0;
    float3 origin = hitPos + side * n * SURF_BIAS;
    float3 toL = sp - origin;
    float dist = length(toL);
    if (!(dist > 1.0e-6)) {
        return float3(0.0, 0.0, 0.0);
    }
    return visibility(origin, toL / dist, dist * 0.999).transmittance;
}

public bool restirSampleVisible(float3 sp, float3 hitPos, float3 n) {
    float3 transmittance = restirSampleTransmittance(sp, hitPos, n);
    return max(transmittance.r, max(transmittance.g, transmittance.b)) > 0.0;
}

// Merge one reused reservoir sample into the current reservoir. The merge weight is the standard
// generalized-RIS/MIS weight phat * W * effectiveM; the candidate sample count is capped
// (M-capping) and scaled by the visibility/reuse factor in both the weight and the sample count so
// the combined estimator stays energy-conserving when targets agree. Visibility confidence and
// spatial reuse strength therefore reduce reuse correlation rather than dimming reused light.
//
// When visibilityReuse is enabled, high-contribution candidates (merge weight at least a quarter
// of the accumulated weight sum) trace a visibility ray before merging. An occluded candidate keeps
// its effectiveM in mTotal with zero weight, matching the binary visibility factor in the target
// while leaving the winner's final shadow ray to apply full transmittance, so the estimator stays
// unbiased and wall-occluded samples cannot dominate reuse. Candidates with zero target likewise
// still count toward mTotal.
public void restirMergeSamplePush(inout Reservoir r, inout float wSum, inout float mTotal,
                                  inout bool hasSample, inout bool winnerVisVerified,
                                  inout float3 winnerVisVec,
                                  RestirReservoir rec, float mEff,
                                  float visibilityWeight, float3 hitPos, float3 n, float3 v,
                                  float3 rd, float3 diffAlb, float3 F0, float rough, float sss,
                                  bool visibilityReuse, float preExposure,
                                  float3 camDelta, float3 camOffset,
                                  inout uint seed) {
    if (!(mEff > 0.0) || !(visibilityWeight > 0.0)) {
        return;
    }
    float effectiveM = mEff * visibilityWeight;
    if (!(effectiveM > 0.0) || !isfinite(effectiveM)) {
        return;
    }
    // Zero-weight records come from occluded or zero-contribution surfaces. Preserve their
    // effectiveM for unbiased MIS accounting without re-evaluating BRDF or visibility rays.
    if (!(rec.W > 0.0)) {
        mTotal += effectiveM;
        return;
    }
    float3 sp = rec.lightCamRel - camDelta + camOffset;
    float3 lnrm = restirUnpackNormal(rec.lightNormal);
    float3 leArea = rec.lightLeArea;
    float phat;
    evalSampleContrib(sp, lnrm, leArea, 1.0, hitPos, n, v, rd,
            diffAlb, F0, rough, false, sss, phat);
    if (!(phat > 0.0) || !isfinite(phat)) {
        mTotal += effectiveM;
        return;
    }
    float maxEstimate = restirMaxEstimateLuminance(preExposure);
    float clampedEstimate = min(phat * rec.W, maxEstimate);
    float mergeWeight = clampedEstimate * effectiveM;
    if (!(mergeWeight > 0.0) || !isfinite(mergeWeight)) {
        mTotal += effectiveM;
        return;
    }
    bool checkedVis = false;
    float3 sampleVis = float3(1.0, 1.0, 1.0);
    if (visibilityReuse
            && mergeWeight > wSum * RESTIR_VISIBILITY_REUSE_FRACTION
            && clampedEstimate * preExposure >= 1.0e-4) {
        sampleVis = restirSampleTransmittance(sp, hitPos, n);
        checkedVis = true;
        if (max(sampleVis.r, max(sampleVis.g, sampleVis.b)) <= 0.0) {
            mTotal += effectiveM;
            return;
        }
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
        winnerVisVerified = checkedVis;
        winnerVisVec = sampleVis;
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
    // Soften the area-light near-field geometry denominator symmetrically with dynamic-light
    // source radii so receivers touching emissive block seams cannot blow up 1/dist^2, while
    // capping the floor so merged multi-block area lights keep accurate near-field brightness.
    float soft2 = min(0.02 * area, 0.04);
    if (ndl > 0.0) {
        float G = ndl * cosL / max(dist2, soft2); // area-light geometry term (x area)
        float3 brdf = diffAlb * INV_PI;
        // twoSided callers are particle billboards, which pass rough=1/F0=0 and want diffuse-only
        // shading: fresnelSchlick still returns up to full white at grazing angles even with F0=0 (that
        // IS the Fresnel effect), so skipping the term here — not just zeroing F0 — is what keeps
        // billboards from picking up a rim highlight they were never meant to have.
        if (!twoSided && rough > SHARP_SPEC_ALPHA_MAX) {
            float3 hSum = wi + v;
            float hLen2 = dot(hSum, hSum);
            if (hLen2 > 1.0e-12) {
                float3 h = hSum * rsqrt(hLen2);
                float ndh = max(0.0, dot(n, h));
                float ndv = max(1.0e-4, dot(n, v));
                float vdh = max(0.0, dot(v, h));
                float D = ggxD(ndh, rough);
                float Gs = ggxG1(ndv, rough) * ggxG1(ndl, rough);
                float3 Fs = fresnelSchlick(vdh, F0);
                brdf += (D * Gs) * Fs / (4.0 * ndv * ndl);
            }
        }
        contrib = brdf * le * (G * area);
    } else if (sss > 0.0) {
        float backNdl = -ndl;
        float G = backNdl * cosL / max(dist2, soft2);
        float cosT = dot(wi, rd);
        contrib = diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * le * (G * area);
    }
    phat = luminance(contrib);
    return contrib;
}

// ---- RIS cost profile. The per-pixel fallback walks the light grid per candidate (span ->
// section alias -> light record). The presampled tile candidate pool removes that dependent load
// chain from the per-pixel loop by evaluating the same proposal distribution once per tile.

// Initial RIS over M power-weighted candidates -> one resampled sample, no shadow ray yet. The chosen
// sample's W = wSum / (M * p-hat); M counts every candidate, including zero-weight ones.
//
// Primary-surface callers pass allowTilePool=true so candidates are loaded from the presampled tile
// pool using a dithered 3x3 tile neighborhood (breaking 16x16 tile correlation while keeping every
// entry's stored proposalPdf exact and unbiased). Secondary hits, transmitted surfaces behind
// dielectrics, particles, and ReSTIR GI bounces pass allowTilePool=false so they evaluate independent
// per-pixel light-grid proposals at their actual 3D hit position.
public Reservoir risInitial(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     inout uint seed, inout uint proposalSeed) {
    return risInitialImpl(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            pixelCoord, dimensions, min(worldPush.risCandidates, RIS_MAX_CANDIDATES), false,
            seed, proposalSeed);
}

// Reduced-candidate unbiased RIS for deeper indirect bounces.
public Reservoir risInitialDeep(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     inout uint seed, inout uint proposalSeed) {
    return risInitialImpl(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            pixelCoord, dimensions, min(worldPush.risCandidates, 4u), false,
            seed, proposalSeed);
}

public Reservoir risInitialDeepBounce(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     inout uint seed, inout uint proposalSeed) {
    return risInitialImpl(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            pixelCoord, dimensions, min(worldPush.risCandidates, 2u), false,
            seed, proposalSeed);
}

public Reservoir risInitialPrimary(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     inout uint seed, inout uint proposalSeed) {
    return risInitialWithCandidates(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            pixelCoord, dimensions, min(worldPush.risCandidates, RIS_MAX_CANDIDATES), seed, proposalSeed);
}

public Reservoir risInitialWithCandidates(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     uint candidateCount, inout uint seed, inout uint proposalSeed) {
    return risInitialImpl(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            pixelCoord, dimensions, candidateCount, true, seed, proposalSeed);
}

struct RisLeafResult {
    Reservoir r;
    uint seed;
    uint proposalSeed;
};

// Separate pure-math [noinline] leaves (value-only parameters, no inout or bool specialization) so
// Slang keeps both RIS paths out-of-line instead of duplicating them at every bounce call site.
[noinline]
RisLeafResult risInitialPoolLeaf(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                                 float3 F0, float rough, bool twoSided, float sss,
                                 uint2 pixelCoord, uint2 dimensions, uint candidateCount,
                                 uint seed, uint proposalSeed) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    RisLeafResult outRes;
    outRes.r = resEmpty();
    outRes.seed = seed;
    outRes.proposalSeed = proposalSeed;
    candidateCount = min(candidateCount, RIS_MAX_CANDIDATES);
    outRes.r.M = float(candidateCount);
    if (candidateCount == 0u || push.lightCount == 0u || pc.lightBufAddr == 0 || pc.risPoolAddr == 0) {
        return outRes;
    }
    uint tilesX = (dimensions.x - 1u) / RIS_TILE_SIZE + 1u;
    uint tilesY = (dimensions.y - 1u) / RIS_TILE_SIZE + 1u;
    uint slotSeed = pixelCoord.x * 1973u + pixelCoord.y * 9277u + 26699u
            ^ push.frameIndex * 2654435761u ^ 0x9e3779b9u;
    slotSeed = pcg(slotSeed);
    int jitterX = int(slotSeed & (RIS_TILE_SIZE - 1u)) - int(RIS_TILE_SIZE / 2u);
    int jitterY = int((slotSeed >> 4u) & (RIS_TILE_SIZE - 1u)) - int(RIS_TILE_SIZE / 2u);
    int2 ditherPix = clamp(int2(pixelCoord) + int2(jitterX, jitterY),
            int2(0, 0), int2(int(dimensions.x) - 1, int(dimensions.y) - 1));
    int2 baseTile = ditherPix / int(RIS_TILE_SIZE);
    uint start = (slotSeed >> 8u) & (RIS_POOL_SIZE - 1u);
    uint stride = ((slotSeed >> 16u) | 1u) & (RIS_POOL_SIZE - 1u);
    uint tilePerm = slotSeed ^ 0x85ebca6bu;
    tilePerm = pcg(tilePerm);
    [loop]
    for (uint c = 0u; c < candidateCount; c++) {
        uint nIdx = (tilePerm + c * 5u) % 9u;
        int dx = int(nIdx % 3u) - 1;
        int dy = int(nIdx / 3u) - 1;
        uint2 tile = uint2(clamp(baseTile + int2(dx, dy),
                int2(0, 0), int2(int(tilesX) - 1, int(tilesY) - 1)));
        uint poolBase = (tile.y * tilesX + tile.x) * RIS_POOL_SIZE;
        // Independent per-candidate slot hash breaks up shared stride subsequences across
        // pixels in the same 16x16 tile so adjacent pixels do not clone identical emitters.
        uint candState = slotSeed ^ (c * 747796405u + 2891336453u)
                ^ (tile.x * 17u + tile.y * 31u);
        uint candHash = pcg(candState);
        uint slot = (start + c * stride + candHash) & (RIS_POOL_SIZE - 1u);
        RisPoolEntry entry = ConstPtr<RisPoolEntry>(pc.risPoolAddr)[poolBase + slot];
        if (!(entry.proposalPdf > 0.0) || !isfinite(entry.proposalPdf)) {
            continue;
        }
        uint li = min(entry.lightIndex, push.lightCount - 1u);
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        float s = rndf(outRes.seed) * 2.0 - 1.0;
        float t = rndf(outRes.seed) * 2.0 - 1.0;
        float3 sp = lg.pos + push.lightRebase.xyz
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
        float w = phat / max(entry.proposalPdf, 1.0e-20);
        outRes.r.wSum += w;
        if (rndf(outRes.seed) * outRes.r.wSum < w) {
            outRes.r.pos = sp;
            outRes.r.lnrm = lightNormal;
            outRes.r.le = le;
            outRes.r.area = area;
            outRes.r.phat = phat;
        }
    }
    outRes.r.W = outRes.r.phat > 0.0 ? (outRes.r.wSum / (outRes.r.M * outRes.r.phat)) : 0.0;
    return outRes;
}

[noinline]
RisLeafResult risInitialGridLeaf(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                                 float3 F0, float rough, bool twoSided, float sss,
                                 uint candidateCount, uint seed, uint proposalSeed) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    RisLeafResult outRes;
    outRes.r = resEmpty();
    outRes.seed = seed;
    outRes.proposalSeed = proposalSeed;
    candidateCount = min(candidateCount, RIS_MAX_CANDIDATES);
    outRes.r.M = float(candidateCount);
    if (candidateCount == 0u || push.lightCount == 0u || pc.lightBufAddr == 0) {
        return outRes;
    }
    LightSampleEnv env = makeLightSampleEnv(pc, push);
    LightGridCell gridCell;
    int3 gridCellCoord;
    float3 gridLookup = hitPos;
    if (pc.lightGridCellAddr != 0) {
        gridLookup += (float3(rndf(outRes.proposalSeed), rndf(outRes.proposalSeed),
                rndf(outRes.proposalSeed)) - 0.5) * push.lightGridOrigin.w;
    }
    bool hasGridCell = findLightGridCell(env, gridLookup, gridCell, gridCellCoord);
    uint globalCandidateCount = hasGridCell
            ? max(1u, (candidateCount + 2u) / 4u) : candidateCount;
    uint localCandidateCount = candidateCount - globalCandidateCount;
    float localProbability = float(localCandidateCount) / float(candidateCount);
    [loop]
    for (uint c = 0u; c < candidateCount; c++) {
        uint li;
        uint globalsBefore = (c * globalCandidateCount) / candidateCount;
        uint globalsAfter = ((c + 1u) * globalCandidateCount) / candidateCount;
        bool useLocal = hasGridCell && globalsAfter == globalsBefore;
        selectLightGridLight(env, gridCell, useLocal, outRes.proposalSeed, li);
        Light lg = ConstPtr<Light>(pc.lightBufAddr)[li];
        float s = rndf(outRes.seed) * 2.0 - 1.0;
        float t = rndf(outRes.seed) * 2.0 - 1.0;
        float3 sp = lg.pos + push.lightRebase.xyz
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
        float sourcePdf = proposalPdf(env, lg, le, gridCell, gridCellCoord, localProbability);
        float w = phat / max(sourcePdf, 1.0e-20);
        outRes.r.wSum += w;
        if (rndf(outRes.seed) * outRes.r.wSum < w) {
            outRes.r.pos = sp;
            outRes.r.lnrm = lightNormal;
            outRes.r.le = le;
            outRes.r.area = area;
            outRes.r.phat = phat;
        }
    }
    outRes.r.W = outRes.r.phat > 0.0 ? (outRes.r.wSum / (outRes.r.M * outRes.r.phat)) : 0.0;
    return outRes;
}

Reservoir risInitialImpl(float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb, float3 F0,
                     float rough, bool twoSided, float sss, uint2 pixelCoord, uint2 dimensions,
                     uint candidateCount, bool allowTilePool, inout uint seed, inout uint proposalSeed) {
    bool usePool = allowTilePool && (pc.restirConfig & RESTIR_CONFIG_TILE_POOL) != 0u && pc.risPoolAddr != 0;
    RisLeafResult res = usePool
            ? risInitialPoolLeaf(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
                    pixelCoord, dimensions, candidateCount, seed, proposalSeed)
            : risInitialGridLeaf(hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
                    candidateCount, seed, proposalSeed);
    seed = res.seed;
    proposalSeed = res.proposalSeed;
    return res.r;
}

// Shade a finalized reservoir: recompute the survivor's contribution at (hitPos,n,v), cast ONE shadow
// ray, and return throughput-free radiance contrib*vis*W. The one ray serves whichever term fired for
// the survivor (front BRDF, twoSided billboard, or SSS backscatter) — the origin is biased toward the
// sample's side of the surface.
public float3 shadeReservoirDetailed(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                      float3 F0, float rough, bool twoSided, float sss, out float3 visibilityOut) {
    return shadeReservoirDetailedUnderwater(s, hitPos, n, v, rd, diffAlb, F0, rough, twoSided,
            sss, visibilityOut, false, float3(0.0, 0.0, 0.0));
}

// Underwater receivers attenuate the shadow ray's in-water segment with the current medium
// extinction and apply the wave-refraction caustic when the ray crosses the water surface.
// visibilityOut carries the raw shadow-ray transmittance (water never blocks a shadow ray) for
// reservoir reuse weighting; the returned radiance uses the absorbed/caustic-modulated visibility.
float3 shadeReservoirDetailedPush(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd,
                      float3 diffAlb, float3 F0, float rough, bool twoSided, float sss,
                      out float3 visibilityOut, bool underwater, float3 waterExtinction,
                      WorldPush push) {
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
    float preExposure = max(push.preExposure, 1.0e-6);
    float maxW = restirMaxEstimateLuminance(preExposure) / max(phat, 1.0e-20);
    float effectiveW = min(s.W, maxW);
    // Skip shadow rays for emitters whose unshadowed display-referred contribution is below
    // visibility threshold (~1/40 of an 8-bit LSB). preExposure adapts automatically to caves/night.
    if (phat * effectiveW * preExposure < 1.0e-4) {
        return float3(0.0, 0.0, 0.0);
    }
    float side = dot(n, s.pos - hitPos) >= 0.0 ? 1.0 : -1.0;
    float3 origin = hitPos + side * n * SURF_BIAS;
    float3 toL = s.pos - origin;
    float dist = length(toL);
    if (!(dist > 1.0e-6)) {
        return float3(0.0, 0.0, 0.0);
    }
    float3 dir = toL / dist;
    VisibilityResult shadow = visibility(origin, dir, dist * 0.999);
    visibilityOut = shadow.transmittance;
    float3 vis = shadow.transmittance;
    if (underwater) {
        float inWaterDist = shadow.waterHitT > 0.0 ? shadow.waterHitT : dist;
        vis *= exp(-max(waterExtinction, float3(0.0)) * inWaterDist);
        if (shadow.waterHitT > 0.0 && (push.flags & 16u) != 0u) {
            vis *= waterCausticPush(origin + dir * shadow.waterHitT, dir, shadow.waterHitT, push);
        }
    }
    return contrib * vis * effectiveW;
}

public float3 shadeReservoirDetailedUnderwater(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd,
                      float3 diffAlb, float3 F0, float rough, bool twoSided, float sss,
                      out float3 visibilityOut, bool underwater, float3 waterExtinction) {
    return shadeReservoirDetailedPush(s, hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss,
            visibilityOut, underwater, waterExtinction, worldPush);
}

public float3 shadeReservoir(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd, float3 diffAlb,
                      float3 F0, float rough, bool twoSided, float sss) {
    float3 vis;
    return shadeReservoirDetailed(s, hitPos, n, v, rd, diffAlb, F0, rough, twoSided, sss, vis);
}

public float3 shadeReservoirUnderwater(Reservoir s, float3 hitPos, float3 n, float3 v, float3 rd,
                      float3 diffAlb, float3 F0, float rough, bool twoSided, float sss,
                      bool underwater, float3 waterExtinction) {
    float3 vis;
    return shadeReservoirDetailedUnderwater(s, hitPos, n, v, rd, diffAlb, F0, rough, twoSided,
            sss, vis, underwater, waterExtinction);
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
    shadeRestirPrimaryUnderwater(hitPos, n, v, rd, diffAlb, F0, rough, sss,
            dimensions, pixelIndex, seed, proposalSeed, false,
            float3(0.0, 0.0, 0.0), directRadiance);
}

public void shadeRestirPrimaryUnderwater(float3 hitPos, float3 n, float3 v, float3 rd,
                               float3 diffAlb, float3 F0, float rough, float sss,
                               uint2 dimensions, uint pixelIndex,
                               inout uint seed, inout uint proposalSeed,
                               bool underwater, float3 waterExtinction,
                               out float3 directRadiance) {
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    RestirSettings settings = restirSettings();
    uint frameTag = push.frameIndex;
    float3 hitCamRel = hitPos - push.camOffset;
    uint2 pixelCoord = uint2(pixelIndex % dimensions.x, pixelIndex / dimensions.x);
    float depth = length(hitCamRel);
    float3 currentHitRelPrevCam = hitCamRel + push.camDelta;

    bool canReuse = !settings.resetHistory && pc.reservoirPrevAddr != 0
            && all(isfinite(push.camDelta))
            && length(push.camDelta) <= RESTIR_MAX_CAMERA_JUMP;
    int2 prevPix = int2(0, 0);
    int2 clampedPrevPix = int2(pixelCoord);
    bool hasPrevClip = false;
    bool hasPrevPixel = false;
    RestirReservoir center = {};
    bool temporalValid = false;
    int2 dimsI = int2(dimensions);
    if (canReuse) {
        float4 prevClip = mul(push.prevViewProj, float4(currentHitRelPrevCam, 1.0));
        if (prevClip.w > 1.0e-6) {
            float2 prevNdc = prevClip.xy / prevClip.w;
            float2 prevUv = prevNdc * 0.5 + 0.5;
            int2 projectedPix = int2(floor(prevUv * float2(dimensions)));
            hasPrevClip = true;
            clampedPrevPix = clamp(projectedPix, int2(0, 0), dimsI - int2(1, 1));
            if (all(prevUv >= float2(0.0)) && all(prevUv < float2(1.0))) {
                prevPix = projectedPix;
                if (prevPix.x >= 0 && prevPix.y >= 0
                        && prevPix.x < dimsI.x && prevPix.y < dimsI.y) {
                    hasPrevPixel = true;
                    uint prevIndex = uint(prevPix.y) * dimensions.x + uint(prevPix.x);
                    center = restirLoadRecord(prevIndex);
                    temporalValid = restirSurfaceMatches(center, frameTag, n, currentHitRelPrevCam, depth,
                            RESTIR_TEMPORAL_NORMAL_COS, RESTIR_TEMPORAL_DEPTH_SCALE, 0.06);
                }
            }
        }
    }

    uint baseCandidates = min(push.risCandidates, RIS_MAX_CANDIDATES);
    uint candidateCount = baseCandidates;
    if (settings.disocclusionBoost && !temporalValid && baseCandidates > 0u) {
        candidateCount = min(max(baseCandidates * 2u, RIS_DISOCLUSION_MIN_CANDIDATES), RIS_MAX_CANDIDATES);
    }
    Reservoir r = risInitialWithCandidates(hitPos, n, v, rd, diffAlb, F0, rough, false, sss,
            pixelCoord, dimensions, candidateCount, seed, proposalSeed);
    float preExposure = max(push.preExposure, 1.0e-6);
    // Bound initial RIS weight sum symmetrically with reused neighbors so a single low-PDF fresh
    // outlier cannot outvote converged temporal/spatial history.
    float wSum = min(r.wSum, restirMaxEstimateLuminance(preExposure) * max(r.M, 1.0));
    float mTotal = r.M;
    bool hasSample = r.phat > 0.0 && r.W > 0.0;
    bool winnerVisVerified = false;
    float3 winnerVisVec = float3(1.0, 1.0, 1.0);

    if (canReuse) {
        if (hasPrevPixel && temporalValid) {
            float centerM = min(center.M, settings.maxM);
            // The temporal center is the same surface point whose visibility was already verified
            // on the previous frame; skip the redundant pre-merge visibility ray when it was open
            // and let the final winning-sample shadow ray verify current visibility.
            bool temporalVisReuse = settings.visibilityReuse && center.lastVisibility <= 0.5;
            restirMergeSamplePush(r, wSum, mTotal, hasSample, winnerVisVerified, winnerVisVec,
                    center, centerM,
                    restirVisibilityWeight(center.lastVisibility),
                    hitPos, n, v, rd, diffAlb, F0, rough, sss, temporalVisReuse,
                    preExposure, push.camDelta, push.camOffset, seed);
        }
        // Spatial reuse runs even when reprojection falls outside the previous viewport so
        // disoccluded walls on fast camera turns still gather valid screen-space neighbors.
        // Converged pixels cap spatial M tightly so one high-luminance emitter cannot clone
        // across flat coplanar walls into coherent multi-pixel color blotches.
        float temporalConf = temporalValid ? saturate(center.M / max(settings.maxM, 1.0)) : 0.0;
        float spatialMaxM = temporalValid
                ? max(2.5, settings.maxM * lerp(0.32, 0.22, temporalConf))
                : max(4.0, settings.maxM * 0.45);
        float spatialReuseScale = settings.reuseStrength * lerp(1.0, 0.62, temporalConf);
        uint spatialSamples = settings.spatialSamples;
        uint spatialRadius = hasPrevPixel
                ? settings.spatialRadius
                : max(settings.spatialRadius * 2u, 4u);
        float spatialLateralScale = hasPrevPixel ? 0.18 : 0.38;
        [loop]
        for (uint i = 0u; i < spatialSamples; ++i) {
            int2 spatialCenter = hasPrevPixel
                    ? prevPix
                    : ((hasPrevClip && (i & 1u) != 0u) ? clampedPrevPix : int2(pixelCoord));
            int2 offset = restirSpatialOffsetJittered(i, spatialSamples, spatialRadius, seed);
            int2 neighborPix = restirMirrorNeighborCoord(spatialCenter, offset, dimsI);
            if (neighborPix.x < 0 || neighborPix.y < 0
                    || neighborPix.x >= dimsI.x
                    || neighborPix.y >= dimsI.y) {
                continue;
            }
            uint neighborIndex = uint(neighborPix.y) * dimensions.x + uint(neighborPix.x);
            RestirReservoir neighbor = restirLoadRecord(neighborIndex);
            if (!restirSurfaceMatches(neighbor, frameTag, n, currentHitRelPrevCam, depth,
                    settings.spatialNormalCos, settings.spatialDepthScale, spatialLateralScale)) {
                continue;
            }
            float neighborM = min(neighbor.M, spatialMaxM);
            float misWeight = spatialReuseScale
                    * restirVisibilityWeight(neighbor.lastVisibility);
            restirMergeSamplePush(r, wSum, mTotal, hasSample, winnerVisVerified, winnerVisVec,
                    neighbor, neighborM,
                    misWeight, hitPos, n, v, rd, diffAlb, F0, rough, sss,
                    settings.visibilityReuse, preExposure, push.camDelta, push.camOffset, seed);
        }
    }

    if (hasSample && r.phat > 0.0 && wSum > 0.0 && mTotal > 0.0
            && isfinite(wSum) && isfinite(mTotal) && isfinite(r.phat)) {
        r.M = mTotal;
        r.W = wSum / (mTotal * r.phat);
        float maxW = restirMaxEstimateLuminance(preExposure) / max(r.phat, 1.0e-20);
        r.W = min(r.W, maxW);
        r.wSum = wSum;
        float3 visVec;
        if (winnerVisVerified && !underwater) {
            float finalPhat;
            float3 contrib = evalSampleContrib(r.pos, r.lnrm, r.le, r.area, hitPos, n, v, rd,
                    diffAlb, F0, rough, false, sss, finalPhat);
            visVec = finalPhat > 0.0 ? winnerVisVec : float3(0.0, 0.0, 0.0);
            directRadiance = finalPhat > 0.0 ? (contrib * visVec * r.W) : float3(0.0, 0.0, 0.0);
        } else {
            directRadiance = shadeReservoirDetailedPush(r, hitPos, n, v, rd, diffAlb, F0, rough,
                    false, sss, visVec, underwater, waterExtinction, push);
        }
        float visibility = clamp(max(visVec.r, max(visVec.g, visVec.b)), 0.0, 1.0);
        // Zero W on occluded winners when visibility reuse is active so next-frame temporal and
        // spatial neighbors keep unbiased M accounting without re-tracing blocked shadow rays.
        if (settings.visibilityReuse && visibility <= 0.0) {
            r.W = 0.0;
        }
        restirStoreRecord(pixelIndex, restirMakeRecordPush(r, hitCamRel, n, frameTag, visibility,
                push.camOffset));
    } else {
        directRadiance = float3(0.0, 0.0, 0.0);
        if (mTotal > 0.0 && isfinite(mTotal)) {
            Reservoir zeroRes = resEmpty();
            zeroRes.pos = hitPos;
            zeroRes.lnrm = n;
            zeroRes.M = mTotal;
            restirStoreRecord(pixelIndex, restirMakeRecordPush(zeroRes, hitCamRel, n, frameTag,
                    0.0, push.camOffset));
        } else {
            restirStoreRecord(pixelIndex, restirEmptyRecord(frameTag));
        }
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

// TLAS instance-mask bits (set on the Java side, ANDed against per-ray cull masks in trace.slang):
//   bit 0 (0x01) — secondary rays excluding local first-person self (held-light shadows).
//   bit 1 (0x02) — primary camera ray.
//   bit 2 (0x04) — local first-person player body (included in CULL_SECONDARY=0x05 for static
//                  lights, sun/moon shadows, GI, and reflections; excluded from primary & held-light).
