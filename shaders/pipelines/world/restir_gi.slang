// ReSTIR GI: spatiotemporal resampling of the first diffuse indirect bounce. A candidate is a
// cosine-weighted secondary ray from the primary surface; its sample value is the secondary vertex's
// outgoing radiance (direct lighting plus emission, or clear-sky radiance on a miss in clear air).
// The reservoir target is luminance(p_cur * L_o) with cosine-weighted pdf p_cur = cos(theta)/pi.
// Fresh samples drawn from p_cur cancel the pdf in the weight, while reused samples from another
// primary normal multiply by p_cur/p_src = cos_cur/cos_src. Stored W is normalized by luminance(L_o)
// so the finalized estimate is L_o * W; half-resolution non-owner pixels apply the same cosine-pdf
// ratio between their receiver and the owner record. Dielectric secondary hits contribute zero here
// because the main path continues through dielectrics for their reflection/refraction radiance.
// In air, sky misses are resampled with the same approximate weather segment transmittance as the
// main path; underwater sky misses stay with the main path's dielectric/caustic compositing so sky
// fill is counted once.
module restir_gi;

import world_common;
import world_core;
import bindings;
import dynamic_lights;
import math;
import rng;
import medium;
import rain;
import sky;
import trace;
import water;
import weather;
import lighting;

public struct RestirGiReservoir {
    public float3 secondaryCamRel; // secondary vertex (or sky point) relative to the frame camera
    public float  M;               // effective sample count represented by this reservoir
    public float3 radiance;        // outgoing radiance at the secondary vertex toward the primary
    public float  W;               // unbiased weight relative to the stored winner target
    public float3 primaryHitCamRel;// primary receiver point relative to the frame camera
    public uint   secondaryNormal; // oct-encoded secondary surface normal
    public uint   primaryNormal;   // oct-encoded primary receiver normal
    public uint   frameTag;        // worldPush.frameIndex that wrote this record
    public uint   flags;           // bit0 valid, bit1 sky sample
    public float  lastVisibility;  // shadow-ray transmittance scalar for visibility weighting
};

public static const uint RESTIR_GI_CONFIG_ENABLED = 1u;
public static const uint RESTIR_GI_CONFIG_QUALITY_SHIFT = 1u;
public static const uint RESTIR_GI_CONFIG_RESET = 1u << 3u;
public static const uint RESTIR_GI_CONFIG_FULL_RES = 1u << 4u;
public static const uint RESTIR_GI_CONFIG_DISOCLUSION_BOOST = 1u << 5u;
public static const uint RESTIR_GI_CONFIG_VISIBILITY_REUSE = 1u << 6u;
public static const uint RESTIR_GI_RECORD_VALID = 1u;
public static const uint RESTIR_GI_RECORD_SKY = 1u << 1u;
public static const uint RESTIR_GI_MAX_CANDIDATES = 4u;
public static const float RESTIR_GI_MAX_CAMERA_JUMP = 16.0;
public static const float RESTIR_GI_TEMPORAL_NORMAL_COS = 0.85;
public static const float RESTIR_GI_SPATIAL_NORMAL_COS = 0.9;
public static const float RESTIR_GI_TEMPORAL_DEPTH_SCALE = 0.01;
public static const float RESTIR_GI_SPATIAL_DEPTH_SCALE = 0.008;
public static const float RESTIR_GI_MIN_SURFACE_TOLERANCE = 0.05;
public static const float RESTIR_GI_VISIBILITY_REUSE_FRACTION = 0.25;
// Exposure-adaptive firefly ceiling on a single ReSTIR GI reservoir estimate, matching ReSTIR DI's
// preExposure-scaled cap so dark high-exposure interiors cannot amplify outlier indirect bounces.
public static const float RESTIR_GI_MAX_EXPOSED_ESTIMATE = 12.0;
public static const float RESTIR_GI_MAX_ESTIMATE_LUMINANCE = 4096.0;
public static const float RESTIR_GI_MAX_PDF_RATIO = 4.0;
public static const float RESTIR_GI_MIN_SHIFT_COS = 0.01;
public static const float RESTIR_GI_SECONDARY_MIN_ROUGHNESS = 0.25;
public static const float RESTIR_GI_SKY_DISTANCE = 128.0;

public float restirGiMaxEstimateLuminance(float preExposure) {
    return min(RESTIR_GI_MAX_ESTIMATE_LUMINANCE,
            RESTIR_GI_MAX_EXPOSED_ESTIMATE / max(preExposure, 1.0e-6));
}

float3 restirGiClampEstimate(float3 radiance, float maxEstimate) {
    float lum = luminance(radiance);
    if (lum > maxEstimate && lum > 1.0e-20) {
        return radiance * (maxEstimate / lum);
    }
    return radiance;
}

public struct RestirGiSettings {
    public bool enabled;
    public bool resetHistory;
    public bool fullRes;
    public bool disocclusionBoost;
    public bool visibilityReuse;
    public uint quality;
    public uint candidateCount;
    public uint spatialRadius;
    public uint spatialSamples;
    public float reuseStrength;
    public float maxM;
    public float spatialNormalCos;
    public float spatialDepthScale;
};

public bool restirGiActive() {
    return (pc.restirGiConfig & RESTIR_GI_CONFIG_ENABLED) != 0u && pc.restirGiCurrAddr != 0;
}

// Quality tiers: Low = half-res, 1 candidate, 2 spatial taps radius 1;
// Medium = half-res, 1 steady-state candidate (2 while converging/disoccluded), 6 taps radius 2;
// High = full-res, 2 candidates, 6 taps radius 2.
// The full-res override bit forces full-resolution reservoirs at any quality tier.
public RestirGiSettings restirGiSettings() {
    RestirGiSettings s;
    uint config = pc.restirGiConfig;
    s.enabled = (config & RESTIR_GI_CONFIG_ENABLED) != 0u && pc.restirGiCurrAddr != 0;
    s.resetHistory = (config & RESTIR_GI_CONFIG_RESET) != 0u || pc.restirGiPrevAddr == 0;
    s.disocclusionBoost = (config & RESTIR_GI_CONFIG_DISOCLUSION_BOOST) != 0u;
    s.visibilityReuse = (config & RESTIR_GI_CONFIG_VISIBILITY_REUSE) != 0u;
    s.spatialNormalCos = pc.restirSpatialNormalCos > 0.0
            ? pc.restirSpatialNormalCos : RESTIR_GI_SPATIAL_NORMAL_COS;
    s.spatialDepthScale = pc.restirSpatialDepthScale > 0.0
            ? pc.restirSpatialDepthScale : RESTIR_GI_SPATIAL_DEPTH_SCALE;
    s.quality = (config >> RESTIR_GI_CONFIG_QUALITY_SHIFT) & 3u;
    if (s.quality == 0u) {
        s.candidateCount = 1u;
        s.spatialRadius = 1u;
        s.spatialSamples = 2u;
        s.reuseStrength = 0.5;
        s.maxM = 8.0;
    } else if (s.quality == 1u) {
        s.candidateCount = 1u;
        s.spatialRadius = 2u;
        s.spatialSamples = 4u;
        s.reuseStrength = 0.75;
        s.maxM = 16.0;
    } else {
        s.candidateCount = 2u;
        s.spatialRadius = 2u;
        s.spatialSamples = 6u;
        s.reuseStrength = 1.0;
        s.maxM = 20.0;
    }
    s.fullRes = (config & RESTIR_GI_CONFIG_FULL_RES) != 0u || s.quality >= 2u;
    return s;
}

public uint2 restirGiResolution(uint2 dimensions, RestirGiSettings s) {
    if (s.fullRes) {
        return dimensions;
    }
    return uint2((dimensions.x + 1u) / 2u, (dimensions.y + 1u) / 2u);
}

public bool restirGiOwner(uint2 pix, RestirGiSettings s) {
    return s.fullRes || ((pix.x & 1u) == 0u && (pix.y & 1u) == 0u);
}

public uint2 restirGiCoord(uint2 pix, RestirGiSettings s) {
    return s.fullRes ? pix : (pix >> 1u);
}

public RestirGiReservoir restirGiEmptyRecord(uint frameTag) {
    RestirGiReservoir rec = {};
    rec.frameTag = frameTag;
    rec.flags = 0u;
    rec.M = 0.0;
    rec.W = 0.0;
    rec.lastVisibility = 0.0;
    return rec;
}

public RestirGiReservoir restirGiLoadRecord(uint index) {
    RestirGiReservoir rec = {};
    if (pc.restirGiPrevAddr == 0) {
        return rec;
    }
    return ConstPtr<RestirGiReservoir>(pc.restirGiPrevAddr)[index];
}

public RestirGiReservoir restirGiLoadCurrentRecord(uint index) {
    RestirGiReservoir rec = {};
    if (pc.restirGiCurrAddr == 0) {
        return rec;
    }
    return ConstPtr<RestirGiReservoir>(pc.restirGiCurrAddr)[index];
}

public void restirGiStoreRecord(uint index, RestirGiReservoir rec) {
    if (pc.restirGiCurrAddr != 0) {
        DevicePtr<RestirGiReservoir>(pc.restirGiCurrAddr)[index] = rec;
    }
}

public RestirGiReservoir restirGiZeroRecord(float3 primaryRel, float3 primaryNormal,
                                            float mTotal, uint frameTag) {
    RestirGiReservoir rec = {};
    uint packedNormal = restirPackNormal(primaryNormal);
    rec.secondaryCamRel = primaryRel;
    rec.M = mTotal;
    rec.radiance = float3(0.0);
    rec.W = 0.0;
    rec.primaryHitCamRel = primaryRel;
    rec.secondaryNormal = packedNormal;
    rec.primaryNormal = packedNormal;
    rec.frameTag = frameTag;
    rec.flags = RESTIR_GI_RECORD_VALID;
    rec.lastVisibility = 0.0;
    return rec;
}

public bool restirGiRecordFinite(RestirGiReservoir rec) {
    return rec.flags != 0u && rec.M > 0.0 && rec.W >= 0.0 && isfinite(rec.W)
            && all(isfinite(rec.secondaryCamRel)) && all(isfinite(rec.radiance))
            && all(isfinite(rec.primaryHitCamRel));
}

public bool restirGiPrimaryMatches(RestirGiReservoir rec, uint frameTag, float3 primaryNormal,
                                   float3 currentPrimaryRelPrevCam, float depth,
                                   float minNormalCos, float depthScale, float lateralScale,
                                   out float3 previousNormalOut) {
    previousNormalOut = float3(0.0);
    if (!restirGiRecordFinite(rec)) {
        return false;
    }
    if (rec.frameTag != (frameTag - 1u)) {
        return false;
    }
    float3 previousNormal = restirUnpackNormal(rec.primaryNormal);
    if (dot(previousNormal, primaryNormal) < minNormalCos) {
        return false;
    }
    float planeTol = max(RESTIR_GI_MIN_SURFACE_TOLERANCE, depth * depthScale);
    float3 delta = rec.primaryHitCamRel - currentPrimaryRelPrevCam;
    float planeDist = abs(dot(delta, primaryNormal));
    if (planeDist > planeTol) {
        return false;
    }
    float lateralTol = max(planeTol * 6.0, depth * lateralScale);
    if (dot(delta, delta) > lateralTol * lateralTol) {
        return false;
    }
    previousNormalOut = previousNormal;
    return true;
}

public bool restirGiPrimaryMatches(RestirGiReservoir rec, uint frameTag, float3 primaryNormal,
                                   float3 currentPrimaryRelPrevCam, float depth,
                                   float minNormalCos, float depthScale, float lateralScale) {
    float3 unusedNormal;
    return restirGiPrimaryMatches(rec, frameTag, primaryNormal, currentPrimaryRelPrevCam, depth,
            minNormalCos, depthScale, lateralScale, unusedNormal);
}

public bool restirGiPrimaryMatches(RestirGiReservoir rec, uint frameTag, float3 primaryNormal,
                                   float3 currentPrimaryRelPrevCam, float depth,
                                   float minNormalCos, float depthScale) {
    return restirGiPrimaryMatches(rec, frameTag, primaryNormal, currentPrimaryRelPrevCam, depth,
            minNormalCos, depthScale, max(depthScale * 6.0, 0.06));
}

float restirGiCloudDeckTransmittancePush(float3 ro, float3 rd, float tMax, bool high,
                                         float lightDirY, WorldPush push) {
    bool enabled = high ? weatherHighCloudsEnabled(push) : weatherLowCloudsEnabled(push);
    if (!enabled) {
        return 1.0;
    }
    float baseY = high ? weatherHighCloudBaseY(push) : weatherLowCloudBaseY(push);
    float thickness = high ? push.weatherHighClouds.w : push.weatherClouds.w;
    if (!(thickness > 0.0)) {
        return 1.0;
    }
    float topY = baseY + thickness;
    float y0 = ro.y - baseY;
    float y1 = ro.y - topY;
    float t0;
    float t1;
    if (abs(rd.y) < 1.0e-5) {
        if (y0 >= 0.0 && y1 <= 0.0) {
            t0 = 0.0;
            t1 = tMax;
        } else {
            return 1.0;
        }
    } else {
        float a = -y0 / rd.y;
        float b = -y1 / rd.y;
        t0 = max(min(a, b), 0.0);
        t1 = min(max(a, b), tMax);
    }
    if (!(t1 > t0)) {
        return 1.0;
    }
    if (weatherCloudMapActive(push) && lightDirY > 1.0e-3) {
        float3 mid = ro + rd * ((t0 + t1) * 0.5);
        bool valid = false;
        float3 mapT = weatherCloudMapSampleRefPoint(cloudTransmittanceMap, mid, push, valid);
        if (valid) {
            float rawMapT = saturate(high ? mapT.g : mapT.r);
            float pathFrac = clamp((t1 - t0) * abs(rd.y) / max(thickness, 1.0), 0.0, 1.0);
            float exponent = clamp(lightDirY * pathFrac / max(abs(rd.y), 0.08), 0.0, 6.0);
            return saturate(pow(max(rawMapT, 1.0e-4), exponent));
        }
    }
    return weatherBroadCloudTransmittance(push);
}

float3 restirGiWeatherTransmittancePush(float3 primaryHit, float3 secondaryPos, bool sky,
                                        WorldPush push) {
    if (!weatherCloudsEnabled(push) && !weatherAnyFogEnabled(push)) {
        return float3(1.0);
    }
    float3 delta = secondaryPos - primaryHit;
    float dist2 = dot(delta, delta);
    if (!(dist2 > 1.0e-12)) {
        return float3(1.0);
    }
    // Short non-sky interior hops below the cloud decks need only scalar cave/fog Beer-Lambert
    // extinction without reconstructing SkyState or intersecting cloud slabs.
    if (!sky && dist2 < 24.0 * 24.0
            && push.weatherFog.x <= 5.0e-4
            && (!weatherLowCloudsEnabled(push)
                    || primaryHit.y < weatherLowCloudBaseY(push) - 24.0)
            && (!weatherHighCloudsEnabled(push)
                    || primaryHit.y < weatherHighCloudBaseY(push) - 24.0)) {
        float caveSigma = max(push.weatherFogExtra.z, 0.0);
        if (caveSigma <= 1.0e-6) {
            return float3(1.0);
        }
        return float3(saturate(exp(-min(caveSigma * sqrt(dist2), 60.0))));
    }
    float dist = sqrt(dist2);
    float3 rd = delta / dist;
    float tMax = sky ? 10000.0 : dist;
    SkyState state = skyState(push);
    float transmittance = 1.0;
    if (weatherAnyFogEnabled(push)) {
        float fogLimit = max(push.weatherFog.w, 0.0);
        float end = min(tMax, fogLimit);
        if (end > 0.0) {
            float baseY = weatherFogBaseY(push);
            float densityBase = max(push.weatherFog.x, 0.0);
            float falloff = max(push.weatherFog.z, 0.0);
            float densityScale = weatherFogTimeScale(push, state);
            float3 mid = primaryHit + rd * (end * 0.5);
            float surfaceSigma;
            float caveSigma;
            weatherFogSigmas(mid, push, densityBase, baseY, falloff, densityScale,
                    surfaceSigma, caveSigma);
            float opticalDepth = min((surfaceSigma + caveSigma) * end, 60.0);
            if (weatherFogEnabled(push) && (push.flags & WORLD_FLAG_FOG_TAIL) != 0u
                    && tMax > fogLimit + 1.0e-3) {
                float tailLen = min(tMax - fogLimit, max(fogLimit, 512.0));
                float3 tailMid = primaryHit + rd * (fogLimit + tailLen * 0.5);
                float tailSurface;
                float tailCave;
                weatherFogSigmas(tailMid, push, densityBase, baseY, falloff, densityScale,
                        tailSurface, tailCave);
                opticalDepth += min(tailSurface * tailLen, 60.0);
            }
            transmittance *= exp(-min(opticalDepth, 60.0));
        }
    }
    if (weatherCloudsEnabled(push)) {
        float lightDirY = state.sunDir.y > -0.02
                ? max(state.sunDir.y, 0.0) : max(state.moonDir.y, 0.0);
        transmittance *= restirGiCloudDeckTransmittancePush(primaryHit, rd, tMax, false,
                lightDirY, push);
        transmittance *= restirGiCloudDeckTransmittancePush(primaryHit, rd, tMax, true,
                lightDirY, push);
    }
    return float3(saturate(transmittance));
}

public float3 restirGiSegmentRadiancePush(float3 rawRadiance, bool sky, float3 primaryHit,
                                          float3 secondaryPos, Medium medium, WorldPush push) {
    if (max(rawRadiance.r, max(rawRadiance.g, rawRadiance.b)) <= 0.0) {
        return float3(0.0);
    }
    float3 result = rawRadiance;
    if (!sky && any(medium.extinction > 0.0)) {
        float dist = length(secondaryPos - primaryHit);
        result *= exp(-medium.extinction * dist);
    }
    if (!medium.water) {
        result *= restirGiWeatherTransmittancePush(primaryHit, secondaryPos, sky, push);
    }
    // Exposure-relative C1 soft knee on GI secondary radiance compresses extreme near-emitter and
    // glossy NEE spikes before temporal/spatial reservoir reuse spreads them as fireflies
    // (asymptote matches RESTIR_GI_MAX_EXPOSED_ESTIMATE).
    float lum = luminance(result);
    float knee = (0.5 * RESTIR_GI_MAX_EXPOSED_ESTIMATE) / max(push.preExposure, 1.0e-6);
    if (lum > knee) {
        float excess = lum / knee - 1.0;
        result *= (knee * (1.0 + excess / (1.0 + excess))) / lum;
    }
    return result;
}

public float3 restirGiSegmentRadiance(float3 rawRadiance, bool sky, float3 primaryHit,
                                      float3 secondaryPos, Medium medium) {
    return restirGiSegmentRadiancePush(rawRadiance, sky, primaryHit, secondaryPos, medium,
            worldPush);
}

// Cosine-weighted source pdf numerator cos(theta) of the stored record: its primary normal against
// the previous camera-space direction from the stored primary hit to its secondary vertex.
public float restirGiSourceCosine(RestirGiReservoir rec) {
    float3 delta = rec.secondaryCamRel - rec.primaryHitCamRel;
    float len2 = dot(delta, delta);
    if (!(len2 > 1.0e-12)) {
        return 0.0;
    }
    float3 sourceDir = delta / sqrt(len2);
    return dot(restirUnpackNormal(rec.primaryNormal), sourceDir);
}

// Ratio of the current receiver's cosine pdf numerator to the source receiver's. Cosine sampling has
// p(omega) = cos(theta)/pi, so reusing a sample from another primary normal scales its target weight
// by cos_cur/cos_src; the pi factors cancel.
public float restirGiCosinePdfRatio(float cosCurrent, float cosSource) {
    if (!(cosCurrent > RESTIR_GI_MIN_SHIFT_COS) || !(cosSource > RESTIR_GI_MIN_SHIFT_COS)) {
        return 0.0;
    }
    return min(cosCurrent / cosSource, RESTIR_GI_MAX_PDF_RATIO);
}

// Fast ReSTIR GI shift Jacobian reusing already-decoded primary/secondary normals and receiver-to-
// secondary geometry so temporal, spatial, and half-res non-owner paths never unpack octahedral
// normals or compute rsqrt twice.
float restirGiShiftJacobianFast(RestirGiReservoir rec, float3 prevPrimaryNormal,
                                float3 secondaryNormal, float distCur2, float cosCurrent,
                                float cosSecCur, bool sky) {
    float3 deltaSrc = rec.secondaryCamRel - rec.primaryHitCamRel;
    float distSrc2 = dot(deltaSrc, deltaSrc);
    if (!(distSrc2 > 1.0e-8)) {
        return 0.0;
    }
    float3 dirSrc = deltaSrc * rsqrt(distSrc2);
    float cosSource = dot(prevPrimaryNormal, dirSrc);
    if (!(cosCurrent > RESTIR_GI_MIN_SHIFT_COS) || !(cosSource > RESTIR_GI_MIN_SHIFT_COS)) {
        return 0.0;
    }
    float ratio = cosCurrent / cosSource;
    if (!sky) {
        float cosSecSrc = dot(secondaryNormal, -dirSrc);
        if (!(cosSecSrc > RESTIR_GI_MIN_SHIFT_COS) || !(cosSecCur > RESTIR_GI_MIN_SHIFT_COS)) {
            return 0.0;
        }
        ratio *= (cosSecCur / cosSecSrc) * (distSrc2 / distCur2);
    }
    return (ratio > 0.0 && isfinite(ratio)) ? min(ratio, RESTIR_GI_MAX_PDF_RATIO) : 0.0;
}

// Validate a stored secondary vertex against the current primary receiver. Returns the secondary
// point in the current rebased space, its segment-attenuated outgoing radiance, and the geometry
// quantities needed to evaluate the shift Jacobian without re-unpacking normals.
public bool restirGiResolveSecondary(RestirGiReservoir rec, float3 primaryHit, float3 primaryNormal,
                                     Medium medium, bool skyAllowed,
                                     out float3 secondaryPos, out float3 radianceEff,
                                     out float cosCurrent, out float3 secondaryNormalOut,
                                     out float distCur2Out, out float cosSecCurOut) {
    secondaryPos = rec.secondaryCamRel - worldPush.camDelta + worldPush.camOffset;
    radianceEff = float3(0.0);
    cosCurrent = 0.0;
    secondaryNormalOut = float3(0.0);
    distCur2Out = 0.0;
    cosSecCurOut = 1.0;
    float3 toSec = secondaryPos - primaryHit;
    float dist2 = dot(toSec, toSec);
    if (dist2 <= 1.0e-8) {
        return false;
    }
    float3 dir = toSec * rsqrt(dist2);
    float cosCur = dot(primaryNormal, dir);
    if (cosCur <= RESTIR_GI_MIN_SHIFT_COS) {
        return false;
    }
    bool sky = (rec.flags & RESTIR_GI_RECORD_SKY) != 0u;
    if (sky && !skyAllowed) {
        return false;
    }
    if (!sky) {
        float3 secNormal = restirUnpackNormal(rec.secondaryNormal);
        float cosSecCur = dot(secNormal, -dir);
        if (cosSecCur <= RESTIR_GI_MIN_SHIFT_COS) {
            return false;
        }
        secondaryNormalOut = secNormal;
        cosSecCurOut = cosSecCur;
    }
    cosCurrent = cosCur;
    distCur2Out = dist2;
    radianceEff = restirGiSegmentRadiance(rec.radiance, sky, primaryHit, secondaryPos, medium);
    return all(isfinite(radianceEff));
}

public float3 restirGiSampleTransmittance(float3 primaryHit, float3 primaryNormal, float3 secondaryPos) {
    float side = dot(primaryNormal, secondaryPos - primaryHit) >= 0.0 ? 1.0 : -1.0;
    float3 origin = primaryHit + side * primaryNormal * SURF_BIAS;
    float3 toSec = secondaryPos - origin;
    float dist = length(toSec);
    if (!(dist > 1.0e-6)) {
        return float3(0.0, 0.0, 0.0);
    }
    return visibility(origin, toSec / dist, dist * 0.999).transmittance;
}

public bool restirGiVisible(float3 primaryHit, float3 primaryNormal, float3 secondaryPos) {
    float3 transmittance = restirGiSampleTransmittance(primaryHit, primaryNormal, secondaryPos);
    return max(transmittance.r, max(transmittance.g, transmittance.b)) > 0.0;
}

public struct RestirGiCandidate {
    public float3 secondaryPos;
    public float3 normal;
    public float3 radiance;
    public bool sky;
};

// Direct outgoing radiance at an opaque secondary vertex toward the primary receiver. Mirrors the
// bounce-1 NEE terms of the main path tracer (emission, celestial, lightning, RIS block emitters,
// dynamic point lights, and thin-surface SSS backlighting) so replacing the diffuse bounce-1 direct
// term with ReSTIR GI preserves the same transport model.
float3 restirGiSecondaryDirectRadiance(float3 hitPos, float3 n, float3 rd, float3 albedo,
        float3 F0, float rough, float metal, float sss, float emission, bool emitterInList,
        bool farLod, float porosity, float geoNormalY, Medium medium,
        uint2 pixelCoord, uint2 dimensions,
        inout uint seed, inout uint proposalSeed) {
    if (!medium.water) {
        RainState rain = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
        if (rainSurfaceResponseActive(rain)) {
            bool perHitProbe = (worldPush.flags & WORLD_FLAG_WETNESS_SECONDARY_PROBE) != 0u;
            float skyExposure = perHitProbe ? rainSkyExposureFromPosition(hitPos)
                    : rainSkyExposureFromGuideDepth();
            float3 rawGeometricNormal = float3(n.x, geoNormalY, n.z);
            RainSurface wet = rainApplySurfaceWetness(rain, MATERIAL_OPAQUE, albedo, F0, rough,
                    metal, n, rawGeometricNormal, hitPos, skyExposure, porosity, false, 0.08);
            albedo = wet.albedo;
            F0 = wet.f0;
            rough = wet.roughness;
            metal = wet.metalness;
            n = wet.normal;
        }
    }
    bool exactSpecular = isDeltaAlpha(rough);
    rough = exactSpecular ? 0.0 : rough;
    // Regularize glossy roughness on diffuse bounce-1 NEE so narrow specular highlights near
    // emitters cannot inject high-variance fireflies into ReSTIR GI reservoirs.
    float neeRough = max(rough, RESTIR_GI_SECONDARY_MIN_ROUGHNESS);
    float3 diffAlb = albedo * (1.0 - metal);
    float3 v = -rd;
    float3 p = hitPos + n * SURF_BIAS;
    bool waterWaves = (worldPush.flags & 16u) != 0u;

    bool risOn = worldPush.risCandidates > 0u && worldPush.lightCount > 0u && pc.lightBufAddr != 0;
    bool localRisOn = risOn && !farLod;
    bool gateEmitter = localRisOn && emitterInList;

    float3 L = float3(0.0);
    if (emission > 0.0 && !gateEmitter) {
        L += albedo * emission;
    }

    bool hasCelestialLight = max(celestialLight.illuminance.r,
            max(celestialLight.illuminance.g, celestialLight.illuminance.b)) > 0.0;
    float3 lightDir = celestialLight.dir;
    float lightHalfAngle = celestialLight.halfAngle;
    if (lightHalfAngle > 0.0) {
        lightDir = sampleCelestialDisc(lightDir, lightHalfAngle, seed);
    }
    float radianceWeight = celestialRadianceWeight(celestialLight, lightDir);
    float ndl = max(0.0, dot(n, lightDir));
    float backNdl = max(0.0, dot(-n, lightDir));
    bool evalFrontCelestial = hasCelestialLight && ndl > 0.0 && radianceWeight > 0.0;
    bool evalBackCelestial = sss > 0.0 && !farLod && hasCelestialLight && backNdl > 0.0
            && radianceWeight > 0.0;
    float celestialCloudT = (evalFrontCelestial || evalBackCelestial)
            ? weatherCelestialTransmittance(evalFrontCelestial ? p : (hitPos - n * SURF_BIAS),
                    lightDir, worldPush, pc.worldPushAddr, cloudTransmittanceMap)
            : 1.0;
    if (evalFrontCelestial) {
        VisibilityResult shadow = visibility(p, lightDir, 10000.0);
        float3 vis = shadow.transmittance;
        if (medium.water && shadow.waterHitT > 0.0) {
            if (waterWaves) {
                vis *= waterCaustic(p + lightDir * shadow.waterHitT, lightDir, shadow.waterHitT);
            }
            vis *= exp(-medium.extinction * shadow.waterHitT);
        }
        vis *= celestialCloudT;
        vis *= radianceWeight;
        if (max(vis.r, max(vis.g, vis.b)) > 0.0) {
            float3 brdf = diffAlb * INV_PI;
            if (!exactSpecular) {
                float3 hSum = lightDir + v;
                float hLen2 = dot(hSum, hSum);
                if (hLen2 > 1.0e-12) {
                    float3 h = hSum * rsqrt(hLen2);
                    float ndh = max(0.0, dot(n, h));
                    float ndv = max(1.0e-4, dot(n, v));
                    float vdh = max(0.0, dot(v, h));
                    float D = ggxD(ndh, neeRough);
                    float G = ggxG1(ndv, neeRough) * ggxG1(ndl, neeRough);
                    float3 F = fresnelSchlick(vdh, F0);
                    brdf += ((D * G) * F / (4.0 * ndv * ndl))
                            * weatherCelestialDirectVisibility(worldPush);
                }
            }
            L += brdf * celestialLight.illuminance * ndl * vis;
        }
    }

    if (weatherLightningActive(worldPush)) {
        float3 flashDir = weatherLightningDirection(worldPush);
        float flashNdl = max(0.0, dot(n, flashDir));
        if (flashNdl > 0.0) {
            VisibilityResult flashShadow = visibility(p, flashDir, 10000.0);
            float3 flashVis = flashShadow.transmittance;
            if (medium.water && flashShadow.waterHitT > 0.0) {
                if (waterWaves) {
                    flashVis *= waterCaustic(p + flashDir * flashShadow.waterHitT,
                            flashDir, flashShadow.waterHitT);
                }
                flashVis *= exp(-medium.extinction * flashShadow.waterHitT);
            }
            if (max(flashVis.r, max(flashVis.g, flashVis.b)) > 0.0) {
                float3 flashBrdf = diffAlb * INV_PI;
                if (!exactSpecular) {
                    float3 flashHSum = flashDir + v;
                    float flashHLen2 = dot(flashHSum, flashHSum);
                    if (flashHLen2 > 1.0e-12) {
                        float3 flashH = flashHSum * rsqrt(flashHLen2);
                        float flashNdh = max(0.0, dot(n, flashH));
                        float flashNdv = max(1.0e-4, dot(n, v));
                        float flashVdh = max(0.0, dot(v, flashH));
                        float flashD = ggxD(flashNdh, neeRough);
                        float flashG = ggxG1(flashNdv, neeRough) * ggxG1(flashNdl, neeRough);
                        float3 flashF = fresnelSchlick(flashVdh, F0);
                        flashBrdf += (flashD * flashG) * flashF / (4.0 * flashNdv * flashNdl);
                    }
                }
                L += flashBrdf * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                        * flashNdl * flashVis;
            }
        }
    }

    if (localRisOn) {
        Reservoir r = risInitialDeep(hitPos, n, v, rd, diffAlb, F0, neeRough, false, sss,
                pixelCoord, dimensions, seed, proposalSeed);
        L += shadeReservoirUnderwater(r, hitPos, n, v, rd, diffAlb, F0, neeRough, false, sss,
                medium.water, medium.extinction);
    }

    if ((!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u)
            && dynamicLightsActive()) {
        L += shadeDynamicLightsNeeUnderwater(hitPos, n, v, diffAlb, F0, neeRough, false, seed,
                medium.water, medium.extinction);
    }

    if (evalBackCelestial) {
        VisibilityResult shadowBack = visibility(hitPos - n * SURF_BIAS, lightDir, 10000.0);
        float3 visB = shadowBack.transmittance;
        if (medium.water && shadowBack.waterHitT > 0.0) {
            if (waterWaves) {
                visB *= waterCaustic(hitPos + lightDir * shadowBack.waterHitT,
                        lightDir, shadowBack.waterHitT);
            }
            visB *= exp(-medium.extinction * shadowBack.waterHitT);
        }
        visB *= celestialCloudT;
        visB *= radianceWeight;
        if (max(visB.r, max(visB.g, visB.b)) > 0.0) {
            float cosT = dot(lightDir, rd);
            L += diffAlb * sss * SSS_STRENGTH * hg(cosT, SSS_G) * backNdl
                    * celestialLight.illuminance * visB;
        }
    }
    return L;
}

RestirGiCandidate restirGiTraceCandidate(float3 origin, float3 dir, Medium medium,
        bool skyAllowed, uint2 pixelCoord, uint2 dimensions,
        float coneWidth, float coneSpread, inout uint seed, inout uint proposalSeed) {
    RestirGiCandidate cand;
    cand.secondaryPos = origin + dir * RESTIR_GI_SKY_DISTANCE;
    cand.normal = -dir;
    cand.radiance = float3(0.0);
    cand.sky = false;
    traceRadiance(CULL_SECONDARY, origin, 0.0, dir, 10000.0, false,
            coneWidth, coneSpread, medium.water);
    if (payload.hitT < 0.0) {
        if (skyAllowed) {
            cand.radiance = payloadSky();
            cand.sky = true;
        }
        return cand;
    }
    cand.sky = false;
    float3 hitPos = origin + dir * payload.hitT;
    cand.secondaryPos = hitPos;
    uint material = payloadMaterial();
    bool farLod = payloadFarLod();
    float3 n = payloadNormal();
    cand.normal = n;
    if (material != MATERIAL_OPAQUE) {
        cand.radiance = float3(0.0);
        return cand;
    }
    float3 albedo = payloadAlbedo();
    float sss = payloadSss();
    float rough = clamp(payloadRoughness(), 0.0, 1.0);
    float metal = clamp(payloadMetalness(), 0.0, 1.0);
    float3 F0 = payload.f0;
    float emission = payloadEmission();
    bool emitterInList = payloadEmitterInList();
    float porosity = rainPayloadPorosity(payload);
    float geoNormalY = rainPayloadGeometricNormalY(payload);
    cand.radiance = restirGiSecondaryDirectRadiance(hitPos, n, dir, albedo, F0, rough,
            metal, sss, emission, emitterInList, farLod, porosity, geoNormalY, medium,
            pixelCoord, dimensions, seed, proposalSeed);
    return cand;
}

// Evaluate one same-frame ReSTIR GI non-owner neighbor reservoir at primaryHit. Returns true when
// surface compatibility, hemisphere orientation, and visibility pass; when traceVisibilityIfNeeded
// is false, neighbors that fail the coplanar small-parallax trust check are rejected without rays.
bool restirGiEvalNonOwner(RestirGiReservoir rec,
                          float3 primaryHit, float3 primaryRel, float3 primaryNormal,
                          float depth, float planeTol, float lateralTol2, float maxEstimate,
                          Medium medium, WorldPush push, bool traceVisibilityIfNeeded,
                          out float3 outRadiance) {
    outRadiance = float3(0.0);
    if (rec.flags == 0u || !(rec.M > 0.0) || !(rec.W >= 0.0) || !isfinite(rec.W)
            || rec.frameTag != push.frameIndex) {
        return false;
    }
    if (!all(isfinite(rec.primaryHitCamRel)) || !all(isfinite(rec.secondaryCamRel))
            || !all(isfinite(rec.radiance))) {
        return false;
    }
    bool sky = (rec.flags & RESTIR_GI_RECORD_SKY) != 0u;
    if (sky && medium.water) {
        return false;
    }
    float3 prevNormal = restirUnpackNormal(rec.primaryNormal);
    float normalDot = dot(prevNormal, primaryNormal);
    if (normalDot < RESTIR_GI_SPATIAL_NORMAL_COS) {
        return false;
    }
    float3 delta = rec.primaryHitCamRel - primaryRel;
    float planeDist = abs(dot(delta, primaryNormal));
    if (planeDist > planeTol) {
        return false;
    }
    float delta2 = dot(delta, delta);
    if (delta2 > lateralTol2) {
        return false;
    }
    // Valid zero-weight owner on the same coplanar surface contributes zero radiance to the
    // bilinear blend without falling back to raw un-resampled bounce-1 path tracing.
    if (!(rec.W > 0.0)) {
        outRadiance = float3(0.0);
        return true;
    }
    float3 secondaryPos = rec.secondaryCamRel + push.camOffset;
    float3 toSec = secondaryPos - primaryHit;
    float dist2 = dot(toSec, toSec);
    if (dist2 <= 1.0e-8) {
        return false;
    }
    float3 dir = toSec * rsqrt(dist2);
    float cosCurrent = dot(primaryNormal, dir);
    if (cosCurrent <= RESTIR_GI_MIN_SHIFT_COS) {
        return false;
    }
    float3 secondaryNormal = float3(0.0);
    float cosSecCur = 1.0;
    if (!sky) {
        secondaryNormal = restirUnpackNormal(rec.secondaryNormal);
        cosSecCur = dot(secondaryNormal, -dir);
        if (cosSecCur <= RESTIR_GI_MIN_SHIFT_COS) {
            return false;
        }
    }
    // Coplanar same-face neighbors inherit owner visibility when angular parallax to the secondary
    // hit is small (< ~14 deg); corners, edges, slopes, and near-contact hits either trace exact
    // visibility or decline to blend.
    float maxLat = max(0.15, depth * 0.04);
    bool trustOwnerVisibility = normalDot >= 0.96
            && planeDist <= max(0.02, depth * 0.008)
            && delta2 <= maxLat * maxLat
            && dist2 > max(delta2 * 16.0, 2.25);
    if (!trustOwnerVisibility) {
        if (!traceVisibilityIfNeeded || !restirGiVisible(primaryHit, primaryNormal, secondaryPos)) {
            return false;
        }
    }
    float pdfRatio = restirGiShiftJacobianFast(rec, prevNormal, secondaryNormal, dist2, cosCurrent,
            cosSecCur, sky);
    if (!(pdfRatio > 0.0) || !isfinite(pdfRatio)) {
        return false;
    }
    float3 radianceEff = restirGiSegmentRadiancePush(rec.radiance, sky, primaryHit,
            secondaryPos, medium, push);
    if (!all(isfinite(radianceEff))) {
        return false;
    }
    outRadiance = restirGiClampEstimate(radianceEff * rec.W * pdfRatio, maxEstimate);
    return true;
}

// Lightweight consumer called by indirect.rgen after restir_gi.rgen populates restirGiCurrAddr.
// Half-resolution mode bilaterally blends the 2x2 surrounding same-frame owners to eliminate coarse
// 2x2 block magnification while rejecting silhouette/corner mismatches; newly disoccluded low-M
// regions also fold in coplanar zero-ray radius-2 current-frame neighbors to suppress single-sample
// grain on fast camera turns.
public float3 shadeRestirGiPrecomputed(float3 primaryHit, float3 primaryNormal, Medium medium,
                                       uint2 pix, uint2 dimensions, out bool giCovered) {
    giCovered = false;
    RestirGiSettings settings = restirGiSettings();
    if (!settings.enabled) {
        return float3(0.0);
    }
    uint2 giRes = restirGiResolution(dimensions, settings);
    uint2 baseCoord = restirGiCoord(pix, settings);
    if (giRes.x == 0u || giRes.y == 0u || baseCoord.x >= giRes.x || baseCoord.y >= giRes.y) {
        return float3(0.0);
    }
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    bool isOwner = restirGiOwner(pix, settings);
    float maxEstimate = restirGiMaxEstimateLuminance(push.preExposure);
    float3 primaryRel = primaryHit - push.camOffset;
    float depth = length(primaryRel);
    float planeTol = max(RESTIR_GI_MIN_SURFACE_TOLERANCE, depth * 0.02);

    RestirGiReservoir baseRec = restirGiLoadCurrentRecord(baseCoord.y * giRes.x + baseCoord.x);
    float baseM = (baseRec.flags != 0u && baseRec.frameTag == push.frameIndex) ? baseRec.M : 0.0;

    float3 accum = float3(0.0);
    float weightSum = 0.0;

    if (isOwner) {
        // Exact owners (all pixels in fullRes, 1/4 of pixels in half-res where fracW == 0) evaluate
        // their own record directly without running the 2x2 non-owner bilinear loop.
        bool sky = (baseRec.flags & RESTIR_GI_RECORD_SKY) != 0u;
        if (baseRec.flags != 0u && baseRec.M > 0.0 && baseRec.W >= 0.0 && isfinite(baseRec.W)
                && baseRec.frameTag == push.frameIndex && !(sky && medium.water)
                && all(isfinite(baseRec.secondaryCamRel)) && all(isfinite(baseRec.radiance))) {
            if (!(baseRec.W > 0.0)) {
                weightSum = 1.0;
            } else {
                float3 secondaryPos = baseRec.secondaryCamRel + push.camOffset;
                float3 radianceEff = restirGiSegmentRadiancePush(baseRec.radiance, sky, primaryHit,
                        secondaryPos, medium, push);
                if (all(isfinite(radianceEff))) {
                    accum = restirGiClampEstimate(radianceEff * baseRec.W, maxEstimate);
                    weightSum = 1.0;
                }
            }
        }
    } else {
        float lateralTol = max(planeTol * 6.0, depth * 0.14);
        float lateralTol2 = lateralTol * lateralTol;
        // Bilinear footprint centered on the pixel in half-res GI space (owner texel (gx,gy) sits at
        // render pixel (2*gx, 2*gy)). (dx=0, dy=0) always equals baseCoord and runs first so
        // corners/contact regions trace exact visibility on the base owner while remaining corners
        // use zero-ray coplanar checks unless no valid sample was found yet.
        float2 giPos = float2(pix) * 0.5;
        int2 b0 = int2(baseCoord);
        float2 fracW = saturate(giPos - float2(b0));
        int2 maxGi = int2(giRes) - int2(1, 1);

        bool baseEvaluated = false;
        bool baseValid = false;
        float3 baseRad = float3(0.0);
        [loop]
        for (int dy = 0; dy <= 1; ++dy) {
            float wy = dy == 0 ? (1.0 - fracW.y) : fracW.y;
            [loop]
            for (int dx = 0; dx <= 1; ++dx) {
                float wx = dx == 0 ? (1.0 - fracW.x) : fracW.x;
                float w = wx * wy;
                if (w <= 1.0e-4) {
                    continue;
                }
                uint2 c = uint2(clamp(b0 + int2(dx, dy), int2(0, 0), maxGi));
                bool isBase = all(c == baseCoord);
                if (isBase && baseEvaluated) {
                    if (baseValid) {
                        accum += baseRad * w;
                        weightSum += w;
                    }
                    continue;
                }
                RestirGiReservoir rec = isBase
                        ? baseRec
                        : restirGiLoadCurrentRecord(c.y * giRes.x + c.x);
                float3 sampleRad;
                bool ok = restirGiEvalNonOwner(rec, primaryHit, primaryRel, primaryNormal,
                        depth, planeTol, lateralTol2, maxEstimate, medium, push,
                        weightSum <= 0.0, sampleRad);
                if (isBase) {
                    baseEvaluated = true;
                    baseValid = ok;
                    baseRad = sampleRad;
                }
                if (ok) {
                    accum += sampleRad * w;
                    weightSum += w;
                }
            }
        }
    }

    // Disoccluded low-M surfaces fold in up to 4 coplanar zero-ray radius-2 current-frame owners
    // to immediately raise effective GI sample count on newly revealed walls without extra rays.
    if (weightSum > 0.0 && baseM < 4.5) {
        uint h = pix.x * 1664525u ^ pix.y * 1013904223u ^ push.frameIndex * 2246822519u;
        h = pcg(h);
        int2 maxGi = int2(giRes) - int2(1, 1);
        float extraLateralTol = max(planeTol * 8.0, depth * 0.24);
        float extraLateralTol2 = extraLateralTol * extraLateralTol;
        float blendW = (1.0 - saturate((baseM - 1.0) / 3.5)) * 0.35;
        int2 offsets[4] = { int2(2, 0), int2(-2, 0), int2(0, 2), int2(0, -2) };
        int rot = int(h & 1u);
        [loop]
        for (int k = 0; k < 4; ++k) {
            int2 off = offsets[k];
            if (rot != 0) {
                off = int2(off.x + off.y, off.y - off.x);
            }
            int2 cand = clamp(int2(baseCoord) + off, int2(0, 0), maxGi);
            if (all(uint2(cand) == baseCoord)) {
                continue;
            }
            RestirGiReservoir rec = restirGiLoadCurrentRecord(uint(cand.y) * giRes.x + uint(cand.x));
            float3 sampleRad;
            if (restirGiEvalNonOwner(rec, primaryHit, primaryRel, primaryNormal,
                    depth, planeTol, extraLateralTol2, maxEstimate, medium, push, false, sampleRad)) {
                accum += sampleRad * blendW;
                weightSum += blendW;
            }
        }
    }

    if (weightSum <= 0.0) {
        return float3(0.0);
    }
    giCovered = true;
    return accum / weightSum;
}

// Compute and store one owner texel's ReSTIR GI reservoir. Invoked exclusively by restir_gi.rgen
// at GI reservoir resolution (half-res for Low/Medium, full-res for High/fullRes) so every warp
// lane is an active owner instead of idling 75% of threads inside the full-resolution indirect pass.
public void computeRestirGiOwner(float3 primaryHit, float3 primaryNormal, Medium medium,
                                 float rayConeWidth, float rayConeSpread,
                                 uint2 pix, uint2 dimensions, uint2 giRes, uint2 giCoord) {
    RestirGiSettings settings = restirGiSettings();
    uint giIndex = giCoord.y * giRes.x + giCoord.x;
    uint frameTag = worldPush.frameIndex;
    if (!settings.enabled || giRes.x == 0u || giRes.y == 0u
            || giCoord.x >= giRes.x || giCoord.y >= giRes.y) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }
    float3 primaryRel = primaryHit - worldPush.camOffset;
    float depth = length(primaryRel);
    float3 currentRelPrevCam = primaryRel + worldPush.camDelta;
    bool skyAllowed = !medium.water;

    bool canReuse = !settings.resetHistory && pc.restirGiPrevAddr != 0
            && all(isfinite(worldPush.camDelta))
            && length(worldPush.camDelta) <= RESTIR_GI_MAX_CAMERA_JUMP;

    int2 prevPix = int2(0, 0);
    uint2 prevGiCoord = uint2(0u, 0u);
    int2 giResI = int2(giRes);
    int2 clampedPrevGiCoord = int2(giCoord);
    bool hasPrevClip = false;
    bool hasPrevPixel = false;
    RestirGiReservoir center = {};
    float3 centerPrimaryNormal = float3(0.0);
    bool temporalValid = false;
    if (canReuse) {
        float4 prevClip = mul(worldPush.prevViewProj, float4(currentRelPrevCam, 1.0));
        if (prevClip.w > 1.0e-6) {
            float2 prevNdc = prevClip.xy / prevClip.w;
            float2 prevUv = prevNdc * 0.5 + 0.5;
            int2 projectedPix = int2(floor(prevUv * float2(dimensions)));
            int2 clampedPix = clamp(projectedPix, int2(0, 0), int2(dimensions) - int2(1, 1));
            clampedPrevGiCoord = clamp(
                    int2(restirGiCoord(uint2(uint(clampedPix.x), uint(clampedPix.y)), settings)),
                    int2(0, 0), giResI - int2(1, 1));
            hasPrevClip = true;
            if (all(prevUv >= float2(0.0)) && all(prevUv < float2(1.0))) {
                prevPix = projectedPix;
                if (prevPix.x >= 0 && prevPix.y >= 0
                        && prevPix.x < int(dimensions.x) && prevPix.y < int(dimensions.y)) {
                    prevGiCoord = restirGiCoord(
                            uint2(uint(prevPix.x), uint(prevPix.y)), settings);
                    if (prevGiCoord.x < giRes.x && prevGiCoord.y < giRes.y) {
                        hasPrevPixel = true;
                        uint prevIndex = prevGiCoord.y * giRes.x + prevGiCoord.x;
                        center = restirGiLoadRecord(prevIndex);
                        temporalValid = restirGiPrimaryMatches(center, frameTag, primaryNormal,
                                currentRelPrevCam, depth, RESTIR_GI_TEMPORAL_NORMAL_COS,
                                RESTIR_GI_TEMPORAL_DEPTH_SCALE, 0.06, centerPrimaryNormal);
                    }
                }
            }
        }
    }

    uint candidateCount = min(settings.candidateCount, RESTIR_GI_MAX_CANDIDATES);
    if (settings.disocclusionBoost && (!temporalValid || center.M < 8.0)) {
        candidateCount = min(candidateCount * 2u, RESTIR_GI_MAX_CANDIDATES);
    }

    uint giSeed = pix.x * 1973u + pix.y * 9277u + 26699u
            ^ worldPush.frameIndex * 2654435761u ^ 0x517cc1b7u;
    giSeed = pcg(giSeed);
    uint seed = giSeed;
    uint proposalSeed = giSeed ^ 0x9e3779b9u;
    proposalSeed = pcg(proposalSeed);
    float wSum = 0.0;
    float mTotal = 0.0;
    float phatWinner = 0.0;
    float3 winnerRadiance = float3(0.0);
    float3 winnerSecondaryPos = float3(0.0);
    float3 winnerNormal = float3(0.0);
    bool winnerSky = false;
    bool hasWinner = false;
    bool winnerVisVerified = false;
    float3 winnerVisVec = float3(1.0);
    float coneSpread = max(rayConeSpread, RAY_CONE_DIFFUSE_SPREAD);
    float coneWidth = max(rayConeWidth, RAY_CONE_MIN_WIDTH);
    [loop]
    for (uint c = 0u; c < candidateCount; ++c) {
        float3 dir = cosineDir(primaryNormal, seed);
        float3 origin = primaryHit + primaryNormal * SURF_BIAS;
        RestirGiCandidate cand = restirGiTraceCandidate(origin, dir, medium, skyAllowed,
                pix, dimensions, coneWidth, coneSpread, seed, proposalSeed);
        mTotal += 1.0;
        float3 radianceEff = restirGiSegmentRadiance(cand.radiance, cand.sky, primaryHit,
                cand.secondaryPos, medium);
        float phat = luminance(radianceEff);
        if (!(phat > 0.0) || !isfinite(phat)) {
            continue;
        }
        wSum += phat;
        if (rndf(seed) * wSum < phat) {
            hasWinner = true;
            phatWinner = phat;
            winnerRadiance = cand.radiance;
            winnerSecondaryPos = cand.secondaryPos;
            winnerNormal = cand.normal;
            winnerSky = cand.sky;
            // Fresh candidate was just traced directly from primaryHit.
            winnerVisVerified = true;
            winnerVisVec = float3(1.0);
        }
    }

    float preExposure = max(worldPush.preExposure, 1.0e-6);
    float maxEstimate = restirGiMaxEstimateLuminance(preExposure);

    if (canReuse) {
        if (hasPrevPixel && temporalValid) {
            float centerM = min(center.M, settings.maxM);
            float effectiveM = centerM * restirVisibilityWeight(center.lastVisibility);
            if (effectiveM > 0.0 && isfinite(effectiveM)) {
                if (!(center.W > 0.0)) {
                    mTotal += effectiveM;
                } else {
                    float3 secondaryPos;
                    float3 radianceEff;
                    float cosCurrent;
                    float3 secNormal;
                    float distCur2;
                    float cosSecCur;
                    if (restirGiResolveSecondary(center, primaryHit, primaryNormal, medium,
                            skyAllowed, secondaryPos, radianceEff, cosCurrent, secNormal,
                            distCur2, cosSecCur)) {
                        float phat = luminance(radianceEff);
                        bool centerSky = (center.flags & RESTIR_GI_RECORD_SKY) != 0u;
                        float pdfRatio = restirGiShiftJacobianFast(center, centerPrimaryNormal,
                                secNormal, distCur2, cosCurrent, cosSecCur, centerSky);
                        float clampedEstimate = min(phat * pdfRatio * center.W, maxEstimate);
                        float mergeWeight = clampedEstimate * effectiveM;
                        if (phat > 0.0 && pdfRatio > 0.0 && isfinite(pdfRatio)
                                && mergeWeight > 0.0 && isfinite(mergeWeight)) {
                            // Temporal center already verified visibility last frame when open;
                            // skip the redundant pre-merge visibility ray when lastVisibility > 0.5
                            // and let the final winning-sample ray verify current visibility.
                            bool temporalVisReuse = settings.visibilityReuse
                                    && center.lastVisibility <= 0.5;
                            float3 tempVis = float3(1.0);
                            bool occluded = false;
                            if (temporalVisReuse) {
                                tempVis = restirGiSampleTransmittance(primaryHit, primaryNormal,
                                        secondaryPos);
                                occluded = max(tempVis.r, max(tempVis.g, tempVis.b)) <= 0.0;
                            }
                            mTotal += effectiveM;
                            if (!occluded) {
                                wSum += mergeWeight;
                                if (rndf(seed) * wSum < mergeWeight) {
                                    hasWinner = true;
                                    phatWinner = phat;
                                    winnerRadiance = center.radiance;
                                    winnerSecondaryPos = secondaryPos;
                                    winnerNormal = secNormal;
                                    winnerSky = centerSky;
                                    winnerVisVerified = temporalVisReuse;
                                    winnerVisVec = tempVis;
                                }
                            }
                        } else {
                            mTotal += effectiveM;
                        }
                    } else {
                        mTotal += effectiveM;
                    }
                }
            }
        }
        // Spatial reuse runs even when reprojection falls outside the previous viewport so
        // disoccluded surfaces still gather screen-space neighbors on fast camera turns.
        // Converged pixels cap spatial M and reuse scale tightly so a single bright bounce cannot
        // clone across coplanar walls into coherent blotches or firefly clusters.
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
                    ? int2(prevGiCoord)
                    : ((hasPrevClip && (i & 1u) != 0u) ? clampedPrevGiCoord : int2(giCoord));
            int2 offset = restirSpatialOffsetJittered(i, spatialSamples, spatialRadius, seed);
            int2 neighborPix = restirMirrorNeighborCoord(spatialCenter, offset, giResI);
            if (neighborPix.x < 0 || neighborPix.y < 0
                    || neighborPix.x >= giResI.x || neighborPix.y >= giResI.y) {
                continue;
            }
            uint neighborIndex = uint(neighborPix.y) * giRes.x + uint(neighborPix.x);
            RestirGiReservoir neighbor = restirGiLoadRecord(neighborIndex);
            float3 neighborPrimaryNormal;
            if (!restirGiPrimaryMatches(neighbor, frameTag, primaryNormal, currentRelPrevCam,
                    depth, settings.spatialNormalCos, settings.spatialDepthScale,
                    spatialLateralScale, neighborPrimaryNormal)) {
                continue;
            }
            bool neighborSky = (neighbor.flags & RESTIR_GI_RECORD_SKY) != 0u;
            if (neighborSky && !skyAllowed) {
                continue;
            }
            float neighborM = min(neighbor.M, spatialMaxM);
            float effectiveM = neighborM * spatialReuseScale
                    * restirVisibilityWeight(neighbor.lastVisibility);
            if (!(effectiveM > 0.0) || !isfinite(effectiveM)) {
                continue;
            }
            if (!(neighbor.W > 0.0)) {
                mTotal += effectiveM;
                continue;
            }
            float3 secondaryPos;
            float3 radianceEff;
            float cosCurrent;
            float3 secNormal;
            float distCur2;
            float cosSecCur;
            if (!restirGiResolveSecondary(neighbor, primaryHit, primaryNormal, medium, skyAllowed,
                    secondaryPos, radianceEff, cosCurrent, secNormal, distCur2, cosSecCur)) {
                mTotal += effectiveM;
                continue;
            }
            float phat = luminance(radianceEff);
            float pdfRatio = restirGiShiftJacobianFast(neighbor, neighborPrimaryNormal, secNormal,
                    distCur2, cosCurrent, cosSecCur, neighborSky);
            if (!(phat > 0.0) || !(pdfRatio > 0.0) || !isfinite(pdfRatio)) {
                mTotal += effectiveM;
                continue;
            }
            float clampedEstimate = min(phat * pdfRatio * neighbor.W, maxEstimate);
            float mergeWeight = clampedEstimate * effectiveM;
            if (!(mergeWeight > 0.0) || !isfinite(mergeWeight)) {
                mTotal += effectiveM;
                continue;
            }
            bool checkedSpatialVis = false;
            float3 spatialVis = float3(1.0);
            if (settings.visibilityReuse
                    && mergeWeight > wSum * RESTIR_GI_VISIBILITY_REUSE_FRACTION
                    && clampedEstimate * preExposure >= 1.0e-4) {
                spatialVis = restirGiSampleTransmittance(primaryHit, primaryNormal, secondaryPos);
                checkedSpatialVis = true;
                if (max(spatialVis.r, max(spatialVis.g, spatialVis.b)) <= 0.0) {
                    mTotal += effectiveM;
                    continue;
                }
            }
            mTotal += effectiveM;
            wSum += mergeWeight;
            if (rndf(seed) * wSum < mergeWeight) {
                hasWinner = true;
                phatWinner = phat;
                winnerRadiance = neighbor.radiance;
                winnerSecondaryPos = secondaryPos;
                winnerNormal = secNormal;
                winnerSky = neighborSky;
                winnerVisVerified = checkedSpatialVis;
                winnerVisVec = spatialVis;
            }
        }
    }

    if (!hasWinner || !(phatWinner > 0.0) || !(wSum > 0.0) || !(mTotal > 0.0)
            || !isfinite(wSum) || !isfinite(mTotal) || !isfinite(phatWinner)) {
        if (mTotal > 0.0 && isfinite(mTotal)) {
            restirGiStoreRecord(giIndex,
                    restirGiZeroRecord(primaryRel, primaryNormal, mTotal, frameTag));
        } else {
            restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        }
        return;
    }
    float W = wSum / (mTotal * phatWinner);
    float maxW = maxEstimate / max(phatWinner, 1.0e-20);
    W = min(W, maxW);
    if (!(W > 0.0) || !isfinite(W)) {
        restirGiStoreRecord(giIndex,
                restirGiZeroRecord(primaryRel, primaryNormal, mTotal, frameTag));
        return;
    }
    float3 winnerVisibility = winnerVisVerified
            ? winnerVisVec
            : restirGiSampleTransmittance(primaryHit, primaryNormal, winnerSecondaryPos);
    if (max(winnerVisibility.r, max(winnerVisibility.g, winnerVisibility.b)) <= 0.0) {
        restirGiStoreRecord(giIndex,
                restirGiZeroRecord(primaryRel, primaryNormal, mTotal, frameTag));
        return;
    }
    RestirGiReservoir outRec;
    outRec.secondaryCamRel = winnerSecondaryPos - worldPush.camOffset;
    outRec.M = mTotal;
    outRec.radiance = winnerRadiance;
    outRec.W = W;
    outRec.primaryHitCamRel = primaryRel;
    outRec.secondaryNormal = restirPackNormal(winnerSky
            ? -normalize(winnerSecondaryPos - primaryHit) : winnerNormal);
    outRec.primaryNormal = restirPackNormal(primaryNormal);
    outRec.frameTag = frameTag;
    outRec.flags = RESTIR_GI_RECORD_VALID | (winnerSky ? RESTIR_GI_RECORD_SKY : 0u);
    outRec.lastVisibility = clamp(max(winnerVisibility.r,
            max(winnerVisibility.g, winnerVisibility.b)), 0.0, 1.0);
    restirGiStoreRecord(giIndex, outRec);
}
