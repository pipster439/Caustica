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
public static const float RESTIR_GI_MAX_ESTIMATE_LUMINANCE = HALF_MAX;
public static const float RESTIR_GI_MAX_PDF_RATIO = 16.0;
public static const float RESTIR_GI_SKY_DISTANCE = 128.0;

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

// Quality tiers mirror RtGiReservoirBuffer: Low = half-res, 1 candidate, 4 spatial taps radius 1;
// Medium = half-res, 2 candidates, 8 taps radius 1; High = full-res, 2 candidates, 8 taps radius 2.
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
        s.spatialSamples = 4u;
        s.reuseStrength = 0.5;
        s.maxM = 8.0;
    } else if (s.quality == 1u) {
        s.candidateCount = 2u;
        s.spatialRadius = 1u;
        s.spatialSamples = 8u;
        s.reuseStrength = 0.75;
        s.maxM = 16.0;
    } else {
        s.candidateCount = 2u;
        s.spatialRadius = 2u;
        s.spatialSamples = 8u;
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

public void restirGiStoreRecord(uint index, RestirGiReservoir rec) {
    if (pc.restirGiCurrAddr != 0) {
        DevicePtr<RestirGiReservoir>(pc.restirGiCurrAddr)[index] = rec;
    }
}

public bool restirGiRecordFinite(RestirGiReservoir rec) {
    return rec.flags != 0u && rec.M > 0.0 && rec.W > 0.0 && isfinite(rec.W)
            && all(isfinite(rec.secondaryCamRel)) && all(isfinite(rec.radiance))
            && all(isfinite(rec.primaryHitCamRel));
}

public bool restirGiPrimaryMatches(RestirGiReservoir rec, uint frameTag, float3 primaryNormal,
                                   float3 currentPrimaryRelPrevCam, float depth,
                                   float minNormalCos, float depthScale) {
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
    float tolerance = max(RESTIR_GI_MIN_SURFACE_TOLERANCE, depth * depthScale);
    float3 delta = rec.primaryHitCamRel - currentPrimaryRelPrevCam;
    return dot(delta, delta) <= tolerance * tolerance;
}

// Cloud-deck transmittance over one slab-crossing segment. Only invoked when the segment actually
// intersects the deck; two midpoint density samples approximate the deck optical depth used by the
// main path's cloud march while keeping reservoir validation cheap.
float restirGiCloudDeckTransmittance(float3 ro, float3 rd, float tMax, bool high) {
    bool enabled = high ? weatherHighCloudsEnabled(worldPush) : weatherLowCloudsEnabled(worldPush);
    if (!enabled) {
        return 1.0;
    }
    float baseY = high ? weatherHighCloudBaseY(worldPush) : weatherLowCloudBaseY(worldPush);
    float thickness = high ? worldPush.weatherHighClouds.w : worldPush.weatherClouds.w;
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
    float extinction = high ? WEATHER_HIGH_CLOUD_EXTINCTION : WEATHER_LOW_CLOUD_EXTINCTION;
    float dt = (t1 - t0) * 0.5;
    float opticalDepth = 0.0;
    [loop]
    for (int i = 0; i < 2; ++i) {
        float t = t0 + (float(i) + 0.5) * dt;
        float3 p = ro + rd * t;
        float density = high ? weatherHighCloudDensity(p, worldPush, true)
                             : weatherLowCloudDensity(p, worldPush, true);
        if (density > 0.0) {
            opticalDepth += density * extinction * dt;
        }
    }
    return exp(-min(opticalDepth, 60.0));
}

// Approximate weather transmittance (height fog, cave dust, and cloud decks) along the segment from
// the primary receiver to a secondary vertex or sky point. Mirrors the main path's
// weatherCompositeSegment transmittance: fog uses the same density field and tail rule with two
// samples for short secondary segments and four samples plus a two-sample tail for sky rays; cloud
// decks add slab optical depth only when the segment crosses them.
float3 restirGiWeatherTransmittance(float3 primaryHit, float3 secondaryPos, bool sky) {
    if (!weatherCloudsEnabled(worldPush) && !weatherAnyFogEnabled(worldPush)) {
        return float3(1.0);
    }
    float3 delta = secondaryPos - primaryHit;
    float dist2 = dot(delta, delta);
    if (!(dist2 > 1.0e-12)) {
        return float3(1.0);
    }
    float dist = sqrt(dist2);
    float3 rd = delta / dist;
    float tMax = sky ? 10000.0 : dist;
    float transmittance = 1.0;
    if (weatherAnyFogEnabled(worldPush)) {
        float fogLimit = max(worldPush.weatherFog.w, 0.0);
        float start = 0.0;
        float end = min(tMax, fogLimit);
        if (end > start) {
            int steps = sky ? 4 : 2;
            float dt = (end - start) / float(steps);
            float baseY = weatherFogBaseY(worldPush);
            float densityBase = max(worldPush.weatherFog.x, 0.0);
            float falloff = max(worldPush.weatherFog.z, 0.0);
            float densityScale = weatherFogTimeScale(worldPush, skyState(worldPush));
            float opticalDepth = 0.0;
            [loop]
            for (int i = 0; i < steps; ++i) {
                float t = start + (float(i) + 0.5) * dt;
                float3 p = primaryHit + rd * t;
                float surfaceSigma;
                float caveSigma;
                weatherFogSigmas(p, worldPush, densityBase, baseY, falloff, densityScale,
                        surfaceSigma, caveSigma);
                float sigma = surfaceSigma + caveSigma;
                if (sigma > 0.0) {
                    opticalDepth += min(sigma * dt, 60.0);
                }
            }
            if (weatherFogEnabled(worldPush)
                    && (worldPush.flags & WORLD_FLAG_FOG_TAIL) != 0u
                    && tMax > fogLimit + 1.0e-3) {
                float tailLimit = max(fogLimit, 512.0);
                float tailEnd = min(tMax, fogLimit + tailLimit);
                float tailLen = tailEnd - fogLimit;
                if (tailLen > 0.0) {
                    int tailSamples = 2;
                    float tailDt = tailLen / float(tailSamples);
                    [loop]
                    for (int j = 0; j < tailSamples; ++j) {
                        float t = fogLimit + (float(j) + 0.5) * tailDt;
                        float3 p = primaryHit + rd * t;
                        float surfaceSigma;
                        float caveSigma;
                        weatherFogSigmas(p, worldPush, densityBase, baseY, falloff, densityScale,
                                surfaceSigma, caveSigma);
                        if (surfaceSigma > 0.0) {
                            opticalDepth += min(surfaceSigma * tailDt, 60.0);
                        }
                    }
                }
            }
            transmittance *= exp(-min(opticalDepth, 60.0));
        }
    }
    if (weatherCloudsEnabled(worldPush)) {
        transmittance *= restirGiCloudDeckTransmittance(primaryHit, rd, tMax, false);
        transmittance *= restirGiCloudDeckTransmittance(primaryHit, rd, tMax, true);
    }
    return float3(saturate(transmittance));
}

public float3 restirGiSegmentRadiance(float3 rawRadiance, bool sky, float3 primaryHit,
                                      float3 secondaryPos, Medium medium) {
    if (max(rawRadiance.r, max(rawRadiance.g, rawRadiance.b)) <= 0.0) {
        return float3(0.0);
    }
    float3 result = rawRadiance;
    if (!sky && any(medium.extinction > 0.0)) {
        float dist = length(secondaryPos - primaryHit);
        result *= exp(-medium.extinction * dist);
    }
    if (!medium.water) {
        result *= restirGiWeatherTransmittance(primaryHit, secondaryPos, sky);
    }
    return result;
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
    if (!(cosCurrent > 0.0) || !(cosSource > 1.0e-4)) {
        return 0.0;
    }
    return min(cosCurrent / cosSource, RESTIR_GI_MAX_PDF_RATIO);
}

// Validate a stored secondary vertex against the current primary receiver. Returns the secondary
// point in the current rebased space, its segment-attenuated outgoing radiance, and the current
// receiver's cosine pdf numerator.
public bool restirGiResolveSecondary(RestirGiReservoir rec, float3 primaryHit, float3 primaryNormal,
                                     Medium medium, bool skyAllowed,
                                     out float3 secondaryPos, out float3 radianceEff,
                                     out float cosCurrent) {
    secondaryPos = rec.secondaryCamRel - worldPush.camDelta + worldPush.camOffset;
    radianceEff = float3(0.0);
    cosCurrent = 0.0;
    float3 toSec = secondaryPos - primaryHit;
    float dist2 = dot(toSec, toSec);
    if (dist2 <= 1.0e-8) {
        return false;
    }
    float dist = sqrt(dist2);
    float3 dir = toSec / dist;
    float cosCur = dot(primaryNormal, dir);
    if (cosCur <= 1.0e-4) {
        return false;
    }
    bool sky = (rec.flags & RESTIR_GI_RECORD_SKY) != 0u;
    if (sky && !skyAllowed) {
        return false;
    }
    if (!sky) {
        float3 secondaryNormal = restirUnpackNormal(rec.secondaryNormal);
        if (dot(secondaryNormal, -dir) <= 0.0) {
            return false;
        }
    }
    cosCurrent = cosCur;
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
            float3 geometricNormal = normalize(float3(n.x, geoNormalY, n.z));
            if (dot(geometricNormal, geometricNormal) <= 1.0e-6) {
                geometricNormal = n;
            }
            RainSurface wet = rainApplySurfaceWetness(rain, MATERIAL_OPAQUE, albedo, F0, rough,
                    metal, n, geometricNormal, hitPos, skyExposure, porosity);
            albedo = wet.albedo;
            F0 = wet.f0;
            rough = wet.roughness;
            metal = wet.metalness;
            n = wet.normal;
        }
    }
    bool exactSpecular = isDeltaAlpha(rough);
    rough = exactSpecular ? 0.0 : rough;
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
                    lightDir, worldPush, cloudTransmittanceMap)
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
            float3 h = normalize(lightDir + v);
            float ndh = max(0.0, dot(n, h));
            float ndv = max(1.0e-4, dot(n, v));
            float vdh = max(0.0, dot(v, h));
            float D = ggxD(ndh, rough);
            float G = ggxG1(ndv, rough) * ggxG1(ndl, rough);
            float3 F = fresnelSchlick(vdh, F0);
            brdf += (D * G) * F / (4.0 * ndv * ndl);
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
                float3 flashH = normalize(flashDir + v);
                float flashNdh = max(0.0, dot(n, flashH));
                float flashNdv = max(1.0e-4, dot(n, v));
                float flashVdh = max(0.0, dot(v, flashH));
                float flashD = ggxD(flashNdh, rough);
                float flashG = ggxG1(flashNdv, rough) * ggxG1(flashNdl, rough);
                float3 flashF = fresnelSchlick(flashVdh, F0);
                flashBrdf += (flashD * flashG) * flashF / (4.0 * flashNdv * flashNdl);
                L += flashBrdf * bt709ToAcesCg(weatherLightningIlluminance(worldPush))
                        * flashNdl * flashVis;
            }
        }
    }

    if (localRisOn) {
        Reservoir r = risInitial(hitPos, n, v, rd, diffAlb, F0, rough, false, sss,
                pixelCoord, dimensions, seed, proposalSeed);
        L += shadeReservoirUnderwater(r, hitPos, n, v, rd, diffAlb, F0, rough, false, sss,
                medium.water, medium.extinction);
    }

    if (!farLod || (worldPush.flags & WORLD_FLAG_LOD_DYNAMIC_LIGHTS) != 0u) {
        L += shadeDynamicLightsNeeUnderwater(hitPos, n, v, diffAlb, F0, rough, false, seed,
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

// Compute this primary pixel's ReSTIR GI indirect diffuse radiance (cosine-weighted average of the
// secondary outgoing radiance, before multiplying by the primary diffuse albedo). Half-resolution
// mode simulates the reservoir only on even pixel coordinates and lets the other pixels shade the
// previous frame's reservoir for the same GI texel, keeping the shading at full resolution without
// cross-pixel write races. giCovered reports whether GI produced a valid estimate for this pixel;
// when false the caller must keep the main path's bounce-1 direct lighting so invalid non-owner
// records never darken silhouettes or the first frame after a reset.
public float3 shadeRestirGi(float3 primaryHit, float3 primaryNormal, Medium medium,
                            float rayConeWidth, float rayConeSpread,
                            uint2 pix, uint2 dimensions, inout bool giWritten,
                            out bool giCovered) {
    giCovered = false;
    RestirGiSettings settings = restirGiSettings();
    if (!settings.enabled) {
        return float3(0.0);
    }
    uint2 giRes = restirGiResolution(dimensions, settings);
    if (giRes.x == 0u || giRes.y == 0u) {
        return float3(0.0);
    }
    uint2 giCoord = restirGiCoord(pix, settings);
    if (giCoord.x >= giRes.x || giCoord.y >= giRes.y) {
        return float3(0.0);
    }
    uint frameTag = worldPush.frameIndex;
    float3 primaryRel = primaryHit - worldPush.camOffset;
    float depth = length(primaryRel);
    float3 currentRelPrevCam = primaryRel + worldPush.camDelta;
    // Sky fill is resampled in air with the same approximate weather segment transmittance as the
    // main path; underwater sky fill stays with the main path's dielectric/caustic compositing.
    bool skyAllowed = !medium.water;

    if (!restirGiOwner(pix, settings)) {
        uint giIndex = giCoord.y * giRes.x + giCoord.x;
        RestirGiReservoir rec = restirGiLoadRecord(giIndex);
        if (!restirGiRecordFinite(rec) || rec.frameTag != (frameTag - 1u)) {
            return float3(0.0);
        }
        float3 previousNormal = restirUnpackNormal(rec.primaryNormal);
        if (dot(previousNormal, primaryNormal) < RESTIR_GI_SPATIAL_NORMAL_COS) {
            return float3(0.0);
        }
        float tolerance = max(RESTIR_GI_MIN_SURFACE_TOLERANCE * 2.0, depth * 0.02);
        float3 delta = rec.primaryHitCamRel - currentRelPrevCam;
        if (dot(delta, delta) > tolerance * tolerance) {
            return float3(0.0);
        }
        float3 secondaryPos;
        float3 radianceEff;
        float cosCurrent;
        if (!restirGiResolveSecondary(rec, primaryHit, primaryNormal, medium, skyAllowed,
                secondaryPos, radianceEff, cosCurrent)) {
            return float3(0.0);
        }
        if (!restirGiVisible(primaryHit, primaryNormal, secondaryPos)) {
            return float3(0.0);
        }
        float pdfRatio = restirGiCosinePdfRatio(cosCurrent, restirGiSourceCosine(rec));
        if (!(pdfRatio > 0.0) || !isfinite(pdfRatio)) {
            return float3(0.0);
        }
        giCovered = true;
        return radianceEff * rec.W * pdfRatio;
    }
    giCovered = true;

    uint giIndex = giCoord.y * giRes.x + giCoord.x;
    bool canReuse = !settings.resetHistory && pc.restirGiPrevAddr != 0
            && all(isfinite(worldPush.camDelta))
            && length(worldPush.camDelta) <= RESTIR_GI_MAX_CAMERA_JUMP;
    int2 prevPix = int2(0, 0);
    uint2 prevGiCoord = uint2(0u, 0u);
    bool hasPrevPixel = false;
    RestirGiReservoir center = {};
    bool temporalValid = false;
    if (canReuse) {
        float4 prevClip = mul(worldPush.prevViewProj, float4(currentRelPrevCam, 1.0));
        if (prevClip.w > 1.0e-6) {
            float2 prevNdc = prevClip.xy / prevClip.w;
            float2 prevUv = prevNdc * 0.5 + 0.5;
            if (all(prevUv >= float2(0.0)) && all(prevUv < float2(1.0))) {
                prevPix = int2(prevUv * float2(dimensions));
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
                                RESTIR_GI_TEMPORAL_DEPTH_SCALE);
                    }
                }
            }
        }
    }

    uint candidateCount = min(settings.candidateCount, RESTIR_GI_MAX_CANDIDATES);
    if (settings.disocclusionBoost && !temporalValid) {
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
        }
    }

    if (hasPrevPixel) {
        if (temporalValid) {
            float3 secondaryPos;
            float3 radianceEff;
            float cosCurrent;
            if (restirGiResolveSecondary(center, primaryHit, primaryNormal, medium, skyAllowed,
                    secondaryPos, radianceEff, cosCurrent)) {
                float phat = luminance(radianceEff);
                float centerM = min(center.M, settings.maxM);
                float effectiveM = centerM * restirVisibilityWeight(center.lastVisibility);
                float pdfRatio = restirGiCosinePdfRatio(cosCurrent, restirGiSourceCosine(center));
                if (phat > 0.0 && effectiveM > 0.0 && isfinite(effectiveM)
                        && pdfRatio > 0.0 && isfinite(pdfRatio)) {
                    float mergeWeight = phat * pdfRatio * center.W * effectiveM;
                    bool occluded = settings.visibilityReuse
                            && !restirGiVisible(primaryHit, primaryNormal, secondaryPos);
                    mTotal += effectiveM;
                    if (!occluded && mergeWeight > 0.0 && isfinite(mergeWeight)) {
                        wSum += mergeWeight;
                        if (rndf(seed) * wSum < mergeWeight) {
                            hasWinner = true;
                            phatWinner = phat;
                            winnerRadiance = center.radiance;
                            winnerSecondaryPos = secondaryPos;
                            winnerNormal = restirUnpackNormal(center.secondaryNormal);
                            winnerSky = (center.flags & RESTIR_GI_RECORD_SKY) != 0u;
                        }
                    }
                } else {
                    mTotal += centerM * restirVisibilityWeight(center.lastVisibility);
                }
            } else {
                mTotal += min(center.M, settings.maxM) * restirVisibilityWeight(center.lastVisibility);
            }
        }
        uint spatialSamples = settings.spatialSamples;
        [loop]
        for (uint i = 0u; i < spatialSamples; ++i) {
            int2 offset = restirSpatialOffset(i, settings.spatialRadius);
            int2 neighborPix = int2(prevGiCoord) + offset;
            if (neighborPix.x < 0 || neighborPix.y < 0
                    || neighborPix.x >= int(giRes.x) || neighborPix.y >= int(giRes.y)) {
                continue;
            }
            uint neighborIndex = uint(neighborPix.y) * giRes.x + uint(neighborPix.x);
            RestirGiReservoir neighbor = restirGiLoadRecord(neighborIndex);
            if (!restirGiPrimaryMatches(neighbor, frameTag, primaryNormal, currentRelPrevCam,
                    depth, settings.spatialNormalCos, settings.spatialDepthScale)) {
                continue;
            }
            float3 secondaryPos;
            float3 radianceEff;
            float cosCurrent;
            if (!restirGiResolveSecondary(neighbor, primaryHit, primaryNormal, medium, skyAllowed,
                    secondaryPos, radianceEff, cosCurrent)) {
                continue;
            }
            float phat = luminance(radianceEff);
            float neighborM = min(neighbor.M, settings.maxM);
            float effectiveM = neighborM * settings.reuseStrength
                    * restirVisibilityWeight(neighbor.lastVisibility);
            float pdfRatio = restirGiCosinePdfRatio(cosCurrent, restirGiSourceCosine(neighbor));
            if (!(phat > 0.0) || !(effectiveM > 0.0) || !isfinite(effectiveM)
                    || !(pdfRatio > 0.0) || !isfinite(pdfRatio)) {
                mTotal += max(neighborM, 0.0);
                continue;
            }
            float mergeWeight = phat * pdfRatio * neighbor.W * effectiveM;
            if (!(mergeWeight > 0.0) || !isfinite(mergeWeight)) {
                mTotal += effectiveM;
                continue;
            }
            if (settings.visibilityReuse
                    && mergeWeight > wSum * RESTIR_GI_VISIBILITY_REUSE_FRACTION) {
                if (!restirGiVisible(primaryHit, primaryNormal, secondaryPos)) {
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
                winnerNormal = restirUnpackNormal(neighbor.secondaryNormal);
                winnerSky = (neighbor.flags & RESTIR_GI_RECORD_SKY) != 0u;
            }
        }
    }

    if (!hasWinner || !(phatWinner > 0.0) || !(wSum > 0.0) || !(mTotal > 0.0)
            || !isfinite(wSum) || !isfinite(mTotal) || !isfinite(phatWinner)) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        giWritten = true;
        return float3(0.0);
    }
    float W = wSum / (mTotal * phatWinner);
    float maxW = RESTIR_GI_MAX_ESTIMATE_LUMINANCE / max(phatWinner, 1.0e-20);
    W = min(W, maxW);
    if (!(W > 0.0) || !isfinite(W)) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        giWritten = true;
        return float3(0.0);
    }
    float3 winnerVisibility = restirGiSampleTransmittance(primaryHit, primaryNormal, winnerSecondaryPos);
    if (max(winnerVisibility.r, max(winnerVisibility.g, winnerVisibility.b)) <= 0.0) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        giWritten = true;
        return float3(0.0);
    }
    float3 radianceEff = restirGiSegmentRadiance(winnerRadiance, winnerSky, primaryHit,
            winnerSecondaryPos, medium);
    if (!all(isfinite(radianceEff))) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        giWritten = true;
        return float3(0.0);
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
    giWritten = true;
    return radianceEff * W;
}
