// Post-RR precipitation composite. It runs at display resolution, reads the denoised scene, and uses
// the render-resolution reversed-Z depth and normal guides to reject particles behind geometry and
// place rain splash rings on upward-facing surfaces. Rain streaks and snow particles are procedural:
// no TLAS geometry is added for precipitation.
import world_common;
import rain;
import rain_common;
import sky;
import bindings;

static const uint RAIN_FLAG_SKY_LUT = 1u << 31u;
static const uint RAIN_FLAG_TRANSMITTANCE_LUT = 1u << 30u;
static const uint RAIN_WORLD_FLAG_CLOUDS = 1u << 8u;
static const uint DYNAMIC_LIGHT_ACTIVE = 1u;
static const uint DYNAMIC_LIGHT_SOURCE_HELD = 1u << 3u;
static const float RAIN_HALF_MAX = 65504.0;
static const int RAIN_HEIGHTMAP_SIZE = 256;
static const int RAIN_HEIGHTMAP_HALF = 128;
static const int RAIN_HEIGHTMAP_SNAP = 16;
static const int RAIN_HEIGHTMAP_EMPTY = 0x7FFFFFFF;
static const int RAIN_STREAK_INTERIOR_SAMPLES = 3;
static const int RAIN_STATIC_LIGHT_SAMPLES_LOW = 4;
static const int RAIN_STATIC_LIGHT_SAMPLES_MEDIUM = 6;
static const int RAIN_STATIC_LIGHT_SAMPLES_HIGH = 8;
// The light grid stores emitter centres in the hierarchy's rebased space. WorldPush.lightRebase
// moves that hierarchy into the terrain rebase used by hit positions, so every static-light lookup
// must apply it before measuring distance. DynamicLight positions are already published in the
// terrain rebase and must not receive the offset a second time.
static const float RAIN_LIGHT_MIN_DISTANCE_SQ = 0.0625;
// The static and dynamic estimators return irradiance. A water filament scatters only a small part
// of that irradiance, so use the diffuse water albedo divided by pi instead of treating the drop as
// a white emitter. Ambient is a radiance term and uses the albedo without the pi denominator.
static const float RAIN_LIGHT_RESPONSE = 0.0127;
static const float RAIN_AMBIENT_RESPONSE = 0.22;
// Snowflakes scatter local light softly near lanterns/torches without blowing out into glaring
// bokeh discs across the night sky; sky ambient and subtle celestial glint remain restrained
// under dark-adapted night exposure.
static const float SNOW_LIGHT_RESPONSE = 0.008;
static const float SNOW_AMBIENT_RESPONSE = 0.24;
static const float SNOW_CELESTIAL_RESPONSE = 0.014;
static const float RAIN_CELESTIAL_RESPONSE = 0.012;
static const float3 SNOW_PARTICLE_TINT = float3(0.93, 0.96, 1.0);
// Exposure-relative C1 soft-knee thresholds (in pre-exposed display-linear units) applied to total
// precipitation lighting (sky ambient + celestial + flash + local lights).
static const float RAIN_TOTAL_KNEE_EXPOSED = 0.22;
static const float SNOW_TOTAL_KNEE_EXPOSED = 0.12;
static const float SPLASH_TOTAL_KNEE_EXPOSED = 0.35;
// Streaks overlap across bands and screen-space cells. Normalising their accumulated coverage and
// applying this single response keeps the final composite below the local scene radiance while still
// making the thin filaments readable.
static const float RAIN_STREAK_RESPONSE = 0.90;
static const float RAIN_SPLASH_RESPONSE = 0.11;
static const float SNOW_PARTICLE_RESPONSE = 0.84;
// A streak below a few pixels reads as noise instead of motion-blurred rain. The physical
// projection is preserved above this floor; only near-parallel view/velocity pairs are widened.
static const float RAIN_STREAK_MIN_PIXELS = 14.0;

float rainHash22Component(float2 p, float salt) {
    return rainHash21(p + float2(salt, salt * 1.61803398875));
}

float3 rainUnpackUnsignedFloat3(uint packed) {
    uint mantissaMaskR = 0x3Fu;
    uint mantissaMaskG = 0x3Fu;
    uint mantissaMaskB = 0x1Fu;
    uint exponentMask = 0x1Fu;
    float3 mantissa = float3(
            float(packed & mantissaMaskR),
            float((packed >> 11u) & mantissaMaskG),
            float((packed >> 22u) & mantissaMaskB));
    float3 exponent = float3(
            float((packed >> 6u) & exponentMask),
            float((packed >> 17u) & exponentMask),
            float((packed >> 27u) & exponentMask));
    float3 result;
    result.x = exponent.x == 0.0
            ? mantissa.x * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.x / 64.0) * exp2(exponent.x - 15.0);
    result.y = exponent.y == 0.0
            ? mantissa.y * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.y / 64.0) * exp2(exponent.y - 15.0);
    result.z = exponent.z == 0.0
            ? mantissa.z * exp2(float(1 - 15 - 5))
            : (1.0 + mantissa.z / 32.0) * exp2(exponent.z - 15.0);
    return result;
}

float3 rainLightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

float3 rainLightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

float3 rainLightRadiance(Light light) {
    return rainUnpackUnsignedFloat3(light.le);
}

float rainLightArea(Light light) {
    return 4.0 * length(cross(rainLightHalfU(light), rainLightHalfV(light)));
}

int3 rainLightSectionCoord(Light light) {
    return int3(int(light.section & 0x3FFu),
            int((light.section >> 10u) & 0x3FFu),
            int((light.section >> 20u) & 0x3FFu));
}

float rainRandom(float2 seed, float salt) {
    return rainHash22Component(seed, salt);
}

int rainStaticLightSamples(int quality) {
    return quality <= 0 ? RAIN_STATIC_LIGHT_SAMPLES_LOW
            : (quality == 1 ? RAIN_STATIC_LIGHT_SAMPLES_MEDIUM : RAIN_STATIC_LIGHT_SAMPLES_HIGH);
}

int rainShadowSteps(int quality) {
    return quality <= 0 ? 3 : (quality == 1 ? 5 : 7);
}

bool rainHeightmapTop(float3 rebasedPosition, WorldPush push, out float topY) {
    if (pc.heightmapAddr == 0) {
        topY = 0.0;
        return false;
    }
    float2 center = floor(push.camOffset.xz / float(RAIN_HEIGHTMAP_SNAP))
            * float(RAIN_HEIGHTMAP_SNAP);
    int2 cell = int2(floor(rebasedPosition.xz)) - int2(center) + int2(RAIN_HEIGHTMAP_HALF);
    if (cell.x < 0 || cell.y < 0 || cell.x >= RAIN_HEIGHTMAP_SIZE || cell.y >= RAIN_HEIGHTMAP_SIZE) {
        topY = 0.0;
        return false;
    }
    int top = ConstPtr<int>(pc.heightmapAddr)[
            uint(cell.y) * uint(RAIN_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == RAIN_HEIGHTMAP_EMPTY) {
        topY = 0.0;
        return false;
    }
    topY = float(top);
    return true;
}

float rainColumnOpenCellWeight(int2 cell, float worldY) {
    if (cell.x < 0 || cell.y < 0 || cell.x >= RAIN_HEIGHTMAP_SIZE || cell.y >= RAIN_HEIGHTMAP_SIZE) {
        return 1.0;
    }
    int top = ConstPtr<int>(pc.heightmapAddr)[
            uint(cell.y) * uint(RAIN_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == RAIN_HEIGHTMAP_EMPTY) {
        return 1.0;
    }
    return smoothstep(-0.35, 0.65, worldY - float(top));
}

// Continuous bilinear + vertical roof openness in [0, 1] so precipitation fades smoothly across
// eaves and roof edges instead of snapping off at hard 1-block grid boundaries.
float rainColumnOpenWeight(float3 rebasedPosition, RainState weather, WorldPush push) {
    if (pc.heightmapAddr == 0) {
        return 1.0;
    }
    float2 center = floor(push.camOffset.xz / float(RAIN_HEIGHTMAP_SNAP))
            * float(RAIN_HEIGHTMAP_SNAP);
    float2 gridPos = rebasedPosition.xz - center + float(RAIN_HEIGHTMAP_HALF) - 0.5;
    int2 baseCell = int2(floor(gridPos));
    float2 f = saturate(gridPos - float2(baseCell));
    float worldY = rebasedPosition.y + weather.occlusion.y;
    float w00 = rainColumnOpenCellWeight(baseCell + int2(0, 0), worldY);
    float w10 = rainColumnOpenCellWeight(baseCell + int2(1, 0), worldY);
    float w01 = rainColumnOpenCellWeight(baseCell + int2(0, 1), worldY);
    float w11 = rainColumnOpenCellWeight(baseCell + int2(1, 1), worldY);
    return lerp(lerp(w00, w10, f.x), lerp(w01, w11, f.x), f.y);
}

// Smooth bilinear heightmap checks at the light and midpoint so lights sealed indoors behind
// roofs/walls do not flood outdoor snow/rain while fading smoothly across doorways and eaves.
float rainLocalLightVisibility(float3 lightRebasedPos, float3 particleRebasedPos,
                               RainState weather, WorldPush push) {
    if (pc.heightmapAddr == 0) {
        return 1.0;
    }
    float lightOpen = rainColumnOpenWeight(lightRebasedPos + float3(0.0, 0.35, 0.0), weather, push);
    if (lightOpen <= 1.0e-4) {
        return 0.0;
    }
    float3 midPos = lerp(lightRebasedPos, particleRebasedPos, 0.45);
    return min(lightOpen, rainColumnOpenWeight(midPos, weather, push));
}

float3 rainStaticLightAt(float3 rebasedPosition, float3 viewDir, RainState weather, WorldPush push,
                         float2 seedCell, int samples, float response, bool softParticleFalloff) {
    float3 result = float3(0.0);
    if (pc.lightBufAddr == 0 || pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0
            || pc.lightLocalAliasAddr == 0
            || push.lightCount == 0u || push.lightGridOrigin.w <= 0.0
            || push.lightGridDims.x <= 0 || push.lightGridDims.y <= 0 || push.lightGridDims.z <= 0) {
        return result;
    }

    int3 coord = int3(floor((rebasedPosition - push.lightGridOrigin.xyz) / push.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= push.lightGridDims.x || coord.y >= push.lightGridDims.y
            || coord.z >= push.lightGridDims.z) {
        return result;
    }

    uint linear = (uint(coord.z) * uint(push.lightGridDims.y) + uint(coord.y))
            * uint(push.lightGridDims.x) + uint(coord.x);
    LightGridCell cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    if (cell.spanCount == 0u) {
        return result;
    }

    // The grid's span alias table selects a lit section by power and section distance. The
    // section-local alias table then selects a light by its emitted power. Stratifying the span
    // draw and driving the remaining draws with low-discrepancy increments from one cell-level
    // seed keeps every pixel on a streak or flake illuminated consistently while cutting hash work.
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    ConstPtr<LightAlias> localAliases = ConstPtr<LightAlias>(pc.lightLocalAliasAddr);
    int sampleCount = max(samples, 1);
    float baseSpan = rainRandom(seedCell, 3.0);
    float baseAliasSpan = rainRandom(seedCell, 5.0);
    float baseLocal = rainRandom(seedCell, 7.0);
    float baseAliasLocal = rainRandom(seedCell, 11.0);
    [loop]
    for (int sample = 0; sample < sampleCount; ++sample) {
        float fs = float(sample);
        float uSpan = frac(baseSpan + (fs + 0.5) / float(sampleCount));
        float uAliasSpan = frac(baseAliasSpan + fs * 0.61803398875);
        float uLocal = frac(baseLocal + fs * 0.75487766625);
        float uAliasLocal = frac(baseAliasLocal + fs * 0.56984029099);
        uint column = min(uint(uSpan * float(cell.spanCount)),
                cell.spanCount - 1u);
        LightGridSpan span = spans[cell.spanOffset + column];
        bool aliasSpan = uAliasSpan >= span.accept;
        uint firstLight = aliasSpan ? span.aliasFirstLight : span.firstLight;
        uint count = aliasSpan ? (span.packedLightCounts >> 16u)
                : (span.packedLightCounts & 0xFFFFu);
        if (count == 0u) {
            continue;
        }
        uint local = min(uint(uLocal * float(count)), count - 1u);
        LightAlias lightAlias = localAliases[firstLight + local];
        uint lightIndex = uAliasLocal < lightAlias.accept
                ? firstLight + local : firstLight + lightAlias.aliasIndex;
        if (lightIndex >= push.lightCount) {
            continue;
        }
        Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
        float3 le = rainLightRadiance(light);
        float luminanceValue = max(dot(le, ACESCG_LUMA), 1.0e-6);
        float area = rainLightArea(light);
        if (area <= 1.0e-5) {
            continue;
        }
        float3 crossUv = cross(rainLightHalfU(light), rainLightHalfV(light));
        float3 lightNormal = normalize(crossUv);
        if ((light.section & 0x40000000u) != 0u) {
            lightNormal = -lightNormal;
        }
        float3 lightPos = light.pos + push.lightRebase.xyz;
        float3 toLight = lightPos - rebasedPosition;
        float distanceSquared = dot(toLight, toLight);
        if (distanceSquared <= 1.0e-6) {
            continue;
        }
        float3 wi = toLight * rsqrt(distanceSquared);
        float cosLight = saturate(dot(lightNormal, -wi));
        if (cosLight <= 0.0) {
            continue;
        }
        int3 deltaI = rainLightSectionCoord(light) - coord;
        int3 absDelta = abs(deltaI);
        int chebyshev = max(absDelta.x, max(absDelta.y, absDelta.z));
        if (chebyshev > 3) {
            continue;
        }
        float shellTaper = chebyshev >= 3 ? 0.30 : (chebyshev == 2 ? 0.70 : 1.0);
        float3 delta = float3(deltaI);
        float sectionDistanceSquared = max(1.0, dot(delta, delta));
        float proposalPdf = area * luminanceValue * shellTaper * cell.invWeightSum
                / sectionDistanceSquared;
        if (proposalPdf <= 1.0e-20) {
            continue;
        }
        float vis = softParticleFalloff
                ? rainLocalLightVisibility(lightPos, rebasedPosition, weather, push) : 1.0;
        if (vis <= 1.0e-4) {
            continue;
        }
        float forward = softParticleFalloff
                ? (0.45 + 0.35 * saturate(dot(-wi, viewDir)))
                : (0.25 + 0.75 * saturate(dot(-wi, viewDir)));
        float minDistSq = softParticleFalloff ? 1.5 : RAIN_LIGHT_MIN_DISTANCE_SQ;
        float falloffDistanceSquared = max(distanceSquared, minDistSq);
        float distFade = softParticleFalloff
                ? exp(-sqrt(distanceSquared) * 0.14) : 1.0;
        float3 sampleContrib = le * (area * cosLight * forward * vis * distFade / falloffDistanceSquared)
                / proposalPdf;
        if (softParticleFalloff) {
            // Bound individual alias-sample outliers so one lucky draw cannot make a single
            // streak or flake spike far brighter than neighboring precipitation.
            float sampleLum = dot(sampleContrib, ACESCG_LUMA);
            float sampleCap = 0.85 / max(push.preExposure * max(response, 1.0e-5), 1.0e-6);
            if (sampleLum > sampleCap && sampleLum > 1.0e-6) {
                sampleContrib *= sampleCap / sampleLum;
            }
        }
        result += sampleContrib;
    }
    return result * response / float(sampleCount);
}

float3 rainDynamicLightAt(float3 rebasedPosition, float3 viewDir, RainState weather, WorldPush push,
                          float response, bool softParticleFalloff) {
    float3 result = float3(0.0);
    uint count = min(push.dynamicLightState.x, push.dynamicLightState.y);
    if (pc.dynamicLightAddr == 0 || count == 0u) {
        return result;
    }
    count = min(count, 8u);
    [loop]
    for (uint index = 0u; index < count; ++index) {
        DynamicLight light = ConstPtr<DynamicLight>(pc.dynamicLightAddr)[index];
        if ((light.flags & DYNAMIC_LIGHT_ACTIVE) == 0u || !(light.radius > 0.0)) {
            continue;
        }
        float3 toLight = light.pos - rebasedPosition;
        float distanceSquared = dot(toLight, toLight);
        if (distanceSquared <= 1.0e-6) {
            continue;
        }
        float distance = sqrt(distanceSquared);
        if (distance >= light.radius) {
            continue;
        }
        float ratio = saturate(distance / light.radius);
        float r2 = ratio * ratio;
        float wHalf = saturate(1.0 - r2 * r2);
        float window = wHalf * wHalf;
        float3 wi = toLight / distance;
        bool isHeld = (light.flags & DYNAMIC_LIGHT_SOURCE_HELD) != 0u;
        float vis = softParticleFalloff
                ? rainLocalLightVisibility(light.pos, rebasedPosition, weather, push) : 1.0;
        if (vis <= 1.0e-4) {
            continue;
        }
        float minDistSq = softParticleFalloff ? (isHeld ? 2.5 : 1.25) : RAIN_LIGHT_MIN_DISTANCE_SQ;
        float falloffDistanceSquared = max(distanceSquared, minDistSq);
        float forward = (softParticleFalloff || isHeld)
                ? (0.45 + 0.25 * saturate(dot(-wi, viewDir)))
                : (0.25 + 0.75 * saturate(dot(-wi, viewDir)));
        // Attenuate distant held-light glare on snow/rain so offhand glowstone does not light up
        // flakes across the entire night sky into bright bokeh orbs.
        float distanceAtten = softParticleFalloff
                ? exp(-distance * (isHeld ? 0.48 : 0.18)) * (isHeld ? 0.16 : 1.0)
                : 1.0;
        result += light.intensity * (window * forward * vis * distanceAtten / falloffDistanceSquared)
                * response;
    }
    return result;
}

float3 rainSkyAmbient(float3 direction, SkyState state, WorldPush push) {
    float3 color;
    if ((pc.flags & RAIN_FLAG_SKY_LUT) != 0u) {
        color = skyViewRadiance(skyViewLut, direction, state);
    } else {
        float sunAbove = saturate(state.sunDir.y * 2.0 + 0.12);
        float moonAbove = saturate(state.moonDir.y * 2.0 + 0.12);
        color = float3(0.11, 0.16, 0.25) * state.sunIlluminance * 0.00012 * sunAbove;
        color += float3(0.012, 0.020, 0.035) * state.moonIlluminance * 0.02 * moonAbove;
    }
    color += state.airglowLuminance;
    color *= saturate(push.weatherStorm.y);
    if (weatherLightningActive(push)) {
        float align = saturate(dot(direction, weatherLightningDirection(push)));
        color += WEATHER_LIGHTNING_COLOR
                * (weatherLightningFlash(push) * 1400.0 * (0.15 + 0.85 * pow(align, 3.0)));
    }
    // skyViewRadiance and the analytic fallback are linear BT.709; the rain composite adds into the
    // ACEScg scene, so this is the single color-space seam for rain ambient.
    return bt709ToAcesCg(clamp(color, float3(0.0), float3(RAIN_HALF_MAX)));
}

float3 rainApplyExposureKnee(float3 radiance, float preExposure, float kneeExposed) {
    float lum = dot(radiance, ACESCG_LUMA);
    float knee = kneeExposed / max(preExposure, 1.0e-6);
    if (lum > knee && lum > 1.0e-6) {
        float excess = lum / knee - 1.0;
        radiance *= (knee * (1.0 + excess / (1.0 + excess))) / lum;
    }
    return radiance;
}

float3 rainLightAt(float3 cameraRelative, float3 viewDir, RainState weather, WorldPush push,
                   float3 sharedAmbient, float3 sharedFlashBase, float3 directLight,
                   float2 seedCell, int staticSamples, float ambientResponse,
                   float localResponse, bool softParticleFalloff, float totalKneeExposed) {
    float3 rebasedPosition = cameraRelative + push.camOffset;
    float3 localLight = rainStaticLightAt(rebasedPosition, viewDir, weather, push, seedCell,
            staticSamples, localResponse, softParticleFalloff)
            + rainDynamicLightAt(rebasedPosition, viewDir, weather, push, localResponse,
                    softParticleFalloff);
    if (softParticleFalloff) {
        localLight = rainApplyExposureKnee(localLight, push.preExposure, totalKneeExposed);
    }
    float3 totalLight = sharedAmbient * ambientResponse + sharedFlashBase * localResponse
            + localLight + directLight;
    return rainApplyExposureKnee(totalLight, push.preExposure, totalKneeExposed);
}

// Direct sun/moon irradiance for particle glint. When the transmittance LUT is bound, reuse the
// path tracer's dominant-celestial-light derivation so rain/snow highlights share its direction,
// atmospheric extinction, and colour. The fallback keeps the same choice with a horizon fade.
CelestialLight rainCelestialLight(SkyState sky) {
    if ((pc.flags & RAIN_FLAG_TRANSMITTANCE_LUT) != 0u) {
        return dominantCelestialLight(sky, transmittanceLut);
    }
    float3 sunLux = float3(sky.sunIlluminance)
            * smoothstep(-sky.sunAngularRadius, sky.sunAngularRadius, sky.sunDir.y);
    float3 moonLux = float3(sky.moonIlluminance)
            * smoothstep(-sky.moonAngularRadius, sky.moonAngularRadius, sky.moonDir.y);
    float sunLum = dot(sunLux, float3(0.2126, 0.7152, 0.0722));
    float moonLum = dot(moonLux, float3(0.2126, 0.7152, 0.0722));
    CelestialLight light;
    if (sunLum >= moonLum) {
        light.dir = sky.sunDir;
        light.illuminance = sunLux;
        light.halfAngle = sky.sunAngularRadius;
        light.isMoon = false;
        light.moonPhaseAngle = 0.0;
        light.moonEarthshine = 0.0;
        light.moonPhaseFactor = 1.0;
    } else {
        light.dir = sky.moonDir;
        light.illuminance = moonLux;
        light.halfAngle = sky.moonAngularRadius;
        light.isMoon = true;
        light.moonPhaseAngle = sky.moonPhaseAngle;
        light.moonEarthshine = sky.moonEarthshine;
        light.moonPhaseFactor = sky.moonPhaseFactor;
    }
    return light;
}

// Broad storm and cloud transmittance matching weatherCelestialTransmittance's light-steps=0 path.
float rainCelestialTransmittance(WorldPush push) {
    float storm = saturate(push.weatherStorm.x);
    bool clouds = (push.flags & RAIN_WORLD_FLAG_CLOUDS) != 0u;
    return saturate(storm * (clouds ? saturate(push.weatherLight.x) : 1.0));
}

bool rainProject(WorldPush push, float3 cameraRelative, float2 displaySize,
                 out float2 screen) {
    float4 clip = mul(push.curViewProj, float4(cameraRelative, 1.0));
    if (clip.w <= 1.0e-6) {
        screen = float2(0.0);
        return false;
    }
    float2 ndc = clip.xy / clip.w;
    screen = (ndc * 0.5 + 0.5) * displaySize;
    return true;
}

float rainCapsuleDistance(float2 point, float2 a, float2 b, out float alongT) {
    float2 pa = point - a;
    float2 ba = b - a;
    float denominator = max(dot(ba, ba), 1.0e-6);
    alongT = saturate(dot(pa, ba) / denominator);
    return length(pa - ba * alongT);
}

float rainCapsuleCoverage(float distance, float radius) {
    float aa = max(0.75, radius * 0.40);
    return 1.0 - smoothstep(radius - aa, radius + aa, distance);
}

// A falling streak is occluded while it is below the first open Y of its column.
bool rainColumnOpen(float3 rebasedPosition, RainState weather, WorldPush push) {
    return rainColumnOpenWeight(rebasedPosition, weather, push) > 0.01;
}

// Cheap heightmap sun/moon visibility for particle glints. Marches a few samples along the light
// direction and checks whether the ray dips below any column's MOTION_BLOCKING top, so roofs,
// overhangs, and tree canopies shadow direct glint without tracing rays from the compute pass.
// Columns outside the published 256x256 grid fail open.
float rainCelestialVisibility(float3 rebasedPosition, float3 lightDir, RainState weather,
                              WorldPush push, int quality) {
    if (lightDir.y <= 0.03) {
        return 0.0;
    }
    if (pc.heightmapAddr == 0) {
        return 1.0;
    }
    if (!rainColumnOpen(rebasedPosition, weather, push)) {
        return 0.0;
    }
    int steps = rainShadowSteps(quality);
    float marchDistance = min(max(weather.limits.y, 8.0) * 0.55, 40.0);
    float stepDistance = marchDistance / float(steps);
    float3 samplePoint = rebasedPosition;
    float visibility = 1.0;
    [loop]
    for (int sample = 0; sample < steps; ++sample) {
        samplePoint += lightDir * stepDistance;
        float topY;
        if (rainHeightmapTop(samplePoint, push, topY)) {
            float clearance = samplePoint.y + weather.occlusion.y - topY;
            visibility = min(visibility, smoothstep(-0.35, 0.35, clearance));
            if (visibility <= 0.0) {
                break;
            }
        }
    }
    return visibility;
}

// Continuous roof openness along a falling streak. Anchoring on the primary streak sample keeps
// roofed interiors dry while averaging smooth bilinear samples along the trailing segment prevents
// a single grazed eave or branch column from wiping out an entire depth band.
float rainStreakColumnOpenWeight(float3 head, float3 tail, float streakLength, RainState weather,
                                 WorldPush push) {
    float headOpen = rainColumnOpenWeight(head, weather, push);
    if (headOpen <= 1.0e-4) {
        return 0.0;
    }
    float sumOpen = headOpen + rainColumnOpenWeight(tail, weather, push);
    int sampleCount = 2;
    int interiorSamples = clamp(int(ceil(streakLength * 0.5)) - 1, 1, RAIN_STREAK_INTERIOR_SAMPLES);
    [loop]
    for (int sample = 1; sample <= interiorSamples; ++sample) {
        float t = float(sample) / float(interiorSamples + 1);
        float3 point = head + (tail - head) * t;
        sumOpen += rainColumnOpenWeight(point, weather, push);
        sampleCount += 1;
    }
    float avgOpen = sumOpen / float(sampleCount);
    return headOpen * (0.35 + 0.65 * avgOpen);
}

// Splash rings sit on the hit surface. The height map is an integer column top, while slabs, snow
// layers, carpets, and other partial blocks can expose a surface up to 0.9 blocks below that integer
// top. A floor under a roof is at least a full block below the column top and must stay dry.
// Bilinear interpolation softens splash cutoffs across roof eaves while keeping interiors dry.
float rainSurfaceOpenCellWeight(int2 cell, float worldY) {
    if (cell.x < 0 || cell.y < 0 || cell.x >= RAIN_HEIGHTMAP_SIZE || cell.y >= RAIN_HEIGHTMAP_SIZE) {
        return 1.0;
    }
    int top = ConstPtr<int>(pc.heightmapAddr)[
            uint(cell.y) * uint(RAIN_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == RAIN_HEIGHTMAP_EMPTY) {
        return 1.0;
    }
    return smoothstep(-1.15, -0.80, worldY - float(top));
}

float rainSurfaceOpenWeight(float3 rebasedPosition, RainState weather, WorldPush push) {
    if (pc.heightmapAddr == 0) {
        return 1.0;
    }
    float2 center = floor(push.camOffset.xz / float(RAIN_HEIGHTMAP_SNAP))
            * float(RAIN_HEIGHTMAP_SNAP);
    float2 gridPos = rebasedPosition.xz - center + float(RAIN_HEIGHTMAP_HALF) - 0.5;
    int2 baseCell = int2(floor(gridPos));
    float2 f = saturate(gridPos - float2(baseCell));
    float worldY = rebasedPosition.y + weather.occlusion.y;
    float w00 = rainSurfaceOpenCellWeight(baseCell + int2(0, 0), worldY);
    float w10 = rainSurfaceOpenCellWeight(baseCell + int2(1, 0), worldY);
    float w01 = rainSurfaceOpenCellWeight(baseCell + int2(0, 1), worldY);
    float w11 = rainSurfaceOpenCellWeight(baseCell + int2(1, 1), worldY);
    return lerp(lerp(w00, w10, f.x), lerp(w01, w11, f.x), f.y);
}

[noinline]
float rainSplashAt(RainState weather, float3 rebasedPosition, float upWeight,
                   float time, float intensity, float puddle, float viewDistance,
                   float footprint) {
    int rippleQuality = rainRippleQuality(weather);
    if (rippleQuality < 0 || upWeight <= 0.0 || puddle <= 0.02) {
        return 0.0;
    }
    float strength = clamp(weather.response.z, 0.0, 1.0) * clamp(intensity, 0.0, 1.0);
    if (strength <= 0.0) {
        return 0.0;
    }
    float radius = clamp(weather.limits.z, 0.05, 1.0);
    float cellSize = rainRippleCellSize(weather);
    float2 worldXz = rebasedPosition.xz + weather.occlusion.xz;
    float2 baseCell = floor(worldXz / cellSize);
    int ringCount = rippleQuality <= 0 ? 2 : (rippleQuality == 1 ? 3 : 4);
    float fpTerm = 0.6 * footprint;
    float fpSq = fpTerm * fpTerm;
    float rings = 0.0;
    [loop]
    for (int y = -1; y <= 1; ++y) {
        [loop]
        for (int x = -1; x <= 1; ++x) {
            float2 cell = baseCell + float2(float(x), float(y));
            RainRippleDrop drop = rainRippleSampleDrop(weather, cell, time);
            if (!drop.active) {
                continue;
            }
            float2 delta = worldXz - drop.center;
            float maxReach = radius * drop.scale + 0.14 + footprint;
            float distSq = dot(delta, delta);
            if (distSq > maxReach * maxReach) {
                continue;
            }
            float distance = sqrt(distSq);
            float birthFade = rainSmoothstep(0.0, 0.05, drop.age);
            [loop]
            for (int ring = 0; ring < ringCount; ++ring) {
                float ringT = float(ring);
                float ringAge = drop.age - drop.ringLag * ringT;
                if (ringAge <= 0.0) {
                    continue;
                }
                float ringScale = rainRippleRingScale(ring, ringCount);
                float growth = 1.0 - (1.0 - ringAge) * (1.0 - ringAge);
                float ringRadius = radius * drop.scale * ringScale * growth;
                float w = (0.014 + 0.024 * (1.0 - ringAge))
                        * lerp(1.0, 0.62, ringT / float(max(ringCount - 1, 1)));
                float wEff = max(sqrt(w * w + fpSq), 0.005);
                float ringArg = (distance - ringRadius) / wEff;
                if (abs(ringArg) > 3.5) {
                    continue;
                }
                float rem = saturate(1.0 - ringAge);
                float ringVal = exp(-ringArg * ringArg) * (w / wEff)
                        * (rem * sqrt(rem)) * (1.0 - 0.18 * ringT) * birthFade;
                rings += ringVal;
            }
            if (drop.age < 0.34) {
                float coreW = max(radius * drop.scale * (0.10 + 0.16 * drop.age), 0.04);
                float coreWEff = sqrt(coreW * coreW + fpSq);
                float coreArg = distance / coreWEff;
                if (coreArg < 3.5) {
                    float coreFade = (1.0 - saturate(drop.age * 3.0))
                            * rainSmoothstep(0.0, 0.03, drop.age);
                    rings += 0.65 * exp(-coreArg * coreArg) * (coreW / coreWEff) * coreFade;
                }
            }
        }
    }
    float distanceFade = saturate(1.0 - viewDistance / max(weather.limits.y * 0.35, 8.0));
    return clamp(rings, 0.0, 2.0) * strength * distanceFade * puddle * upWeight;
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint outputWidth;
    uint outputHeight;
    rainOutput.GetDimensions(outputWidth, outputHeight);
    int2 pixel = int2(dispatchId.xy);
    if (pixel.x >= int(outputWidth) || pixel.y >= int(outputHeight)) {
        return;
    }

    float2 displaySize = float2(float(outputWidth), float(outputHeight));
    float2 uv = (float2(pixel) + 0.5) / displaySize;
    float4 scene = sceneImage.SampleLevel(uv, 0.0);
    rainOutput[pixel] = float4(max(scene.rgb, float3(0.0)), 1.0);
    if (pc.worldPushAddr == 0 || pc.renderWidth == 0u || pc.renderHeight == 0u) {
        return;
    }

    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    // Skip air-side rain streaks, splashes, and snow when the camera eye is submerged underwater.
    if ((push.flags & 1u) != 0u) {
        return;
    }
    RainState weather = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
    bool rainActive = rainStreakActive(weather);
    bool rainStreaks = rainActive && rainStreakQuality(weather) >= 0;
    bool rainSplashes = rainActive && rainRippleQuality(weather) >= 0;
    bool snowFlakes = rainSnowActive(weather);
    if (!rainStreaks && !rainSplashes && !snowFlakes) {
        return;
    }

    int quality = weather.precipQuality;
    float intensity = clamp(weather.params.x, 0.0, 1.0);
    float wetness = clamp(weather.params.y, 0.0, 1.0);
    float precipitation = clamp(weather.precipitation, 0.0, 1.0);
    float density = clamp(weather.limits.x, 0.0, 2.0);
    float coverage = rainActive ? saturate(intensity * density) : saturate(precipitation * density);
    if (coverage <= 0.0) {
        return;
    }

    float2 renderSize = float2(float(pc.renderWidth), float(pc.renderHeight));
    // Sample the nearest render texel. A half-texel offset would blend two depth/normal samples at
    // display-resolution edges and manufacture a surface between unrelated pixels.
    float2 guideTexel = clamp(floor(uv * renderSize), float2(0.0), renderSize - float2(1.0));
    float2 guideUv = (guideTexel + 0.5) / renderSize;
    float depth = depthImage.SampleLevel(guideUv, 0.0).r;
    float3 guideNormal = normalImage.SampleLevel(guideUv, 0.0).xyz;
    float normalLength = length(guideNormal);
    bool isSky = !(depth > 1.0e-6) || normalLength <= 1.0e-5;
    if (normalLength > 1.0e-5) {
        guideNormal /= normalLength;
    } else {
        guideNormal = float3(0.0, 1.0, 0.0);
    }

    // Reconstruct the jittered render-texel ray only to recover scene view-space depth matching
    // the guide buffer. Particle lattices and splash coordinates use the unjittered display-pixel
    // ray below so DLSS upscaling and sub-pixel jitter do not quantize or shake precipitation.
    float2 guideNdc = (guideUv + push.jitter / renderSize) * 2.0 - 1.0;
    float4 guideNearHomogeneous = mul(push.invViewProj, float4(guideNdc, 1.0, 1.0));
    if (abs(guideNearHomogeneous.w) <= 1.0e-8) {
        return;
    }
    float3 guideEye = guideNearHomogeneous.xyz / guideNearHomogeneous.w;

    float4 eyeHomogeneous = mul(push.invViewProj, float4(0.0, 0.0, 1.0, 0.0));
    float3 centerEye = abs(eyeHomogeneous.w) > 1.0e-8
            ? (eyeHomogeneous.xyz / eyeHomogeneous.w)
            : float3(0.0, 0.0, 0.0);

    float4 centerNearHomogeneous = mul(push.invViewProj, float4(0.0, 0.0, 1.0, 1.0));
    float4 centerFarHomogeneous = mul(push.invViewProj, float4(0.0, 0.0, 0.0, 1.0));
    float3 forward = normalize(centerFarHomogeneous.xyz / centerFarHomogeneous.w
            - centerNearHomogeneous.xyz / centerNearHomogeneous.w);
    float3 right = normalize(cross(forward,
            abs(forward.y) < 0.95 ? float3(0.0, 1.0, 0.0) : float3(1.0, 0.0, 0.0)));

    float sceneDepth = 1.0e6;
    if (!isSky) {
        float4 sceneHomogeneous = mul(push.invViewProj, float4(guideNdc, depth, 1.0));
        if (abs(sceneHomogeneous.w) <= 1.0e-8) {
            return;
        }
        float3 sceneGuideCamRel = sceneHomogeneous.xyz / sceneHomogeneous.w;
        sceneDepth = max(dot(sceneGuideCamRel - centerEye, forward), 0.0);
    }

    float2 displayNdc = uv * 2.0 - 1.0;
    float4 nearHomogeneous = mul(push.invViewProj, float4(displayNdc, 1.0, 1.0));
    float4 farHomogeneous = mul(push.invViewProj, float4(displayNdc, 0.0, 1.0));
    if (abs(nearHomogeneous.w) <= 1.0e-8 || abs(farHomogeneous.w) <= 1.0e-8) {
        return;
    }
    float3 nearPoint = nearHomogeneous.xyz / nearHomogeneous.w;
    float3 farPoint = farHomogeneous.xyz / farHomogeneous.w;
    float3 eye = centerEye;
    float3 rayDir = normalize(farPoint - nearPoint);

    // Display pixels per world block at unit forward distance, derived directly from the active
    // projection so worldScroll perspective compensation adapts to any FOV and resolution.
    float focalPx = displaySize.y * 0.72;
    float2 focalScreen0;
    float2 focalScreen1;
    float3 focalProbe = eye + forward * 4.0;
    if (rainProject(push, focalProbe, displaySize, focalScreen0)
            && rainProject(push, focalProbe + right, displaySize, focalScreen1)) {
        focalPx = max(length(focalScreen1 - focalScreen0) * 4.0, 1.0);
    }

    SkyState skyStateValue = skyState(push);
    CelestialLight celestialLight = rainCelestialLight(skyStateValue);
    float3 celestialIrradiance = bt709ToAcesCg(celestialLight.illuminance)
            * rainCelestialTransmittance(push);
    float3 sharedSkyAmbient = rainSkyAmbient(float3(0.0, 1.0, 0.0), skyStateValue, push) * 0.65
            + rainSkyAmbient(rayDir, skyStateValue, push) * 0.35;
    float3 sharedFlashBase = float3(0.0);
    if (weatherLightningActive(push)) {
        float flashCos = saturate(dot(rayDir, weatherLightningDirection(push)));
        sharedFlashBase = bt709ToAcesCg(weatherLightningIlluminance(push))
                * ((0.20 + 0.80 * pow(flashCos, 6.0)) * 0.25);
    }
    int staticSamples = rainStaticLightSamples(quality);
    float3 rainRadiance = float3(0.0);
    float time = max(weather.params.w, 0.0);

    if (!isSky && rainSplashes && wetness > 0.0) {
        float splashUp = rainSmoothstep(0.60, 0.88, guideNormal.y);
        if (splashUp > 0.0) {
            float surfaceRayDist = sceneDepth / max(dot(rayDir, forward), 1.0e-3);
            float3 surfaceCameraRelative = eye + rayDir * surfaceRayDist;
            float3 surfaceRebased = surfaceCameraRelative + push.camOffset;
            // Compensate bounded puddle ripple tilt so guideNormal stays continuous across puddles
            // while still gating out steep slopes and vertical walls.
            float3 upProxy = float3(guideNormal.x, clamp(guideNormal.y / 0.95, 0.0, 1.0),
                    guideNormal.z);
            float splashPuddle = rainPuddleMask(weather, surfaceRebased, upProxy, 1.0);
            float surfaceOpen = rainSurfaceOpenWeight(surfaceRebased, weather, push);
            if (splashPuddle > 0.02 && surfaceOpen > 0.01) {
                float splashFootprint = clamp(
                        surfaceRayDist / (focalPx * max(abs(rayDir.y), 0.20)), 0.0, 0.5);
                float splash = rainSplashAt(weather, surfaceRebased, splashUp,
                        time, intensity, splashPuddle, surfaceRayDist, splashFootprint)
                        * surfaceOpen;
                if (splash > 0.005) {
                    float2 splashCell = floor(
                            (surfaceRebased.xz + weather.occlusion.xz) / rainRippleCellSize(weather));
                    float3 splashLight = rainLightAt(surfaceCameraRelative, rayDir, weather, push,
                            sharedSkyAmbient, sharedFlashBase, float3(0.0), splashCell,
                            staticSamples, RAIN_AMBIENT_RESPONSE, RAIN_LIGHT_RESPONSE, false,
                            SPLASH_TOTAL_KNEE_EXPOSED);
                    rainRadiance += splashLight * splash * RAIN_SPLASH_RESPONSE;
                }
            }
        }
    }

    float maxDistance = clamp(weather.limits.y, 8.0, 128.0);
    float2 pixelCenter = float2(pixel) + 0.5;

    if (rainStreaks) {
        float3 velocity = float3(weather.wind.x, -max(weather.wind.z, 4.0), weather.wind.y);
        float speed = max(length(velocity), 1.0e-3);
        float3 velocityDir = velocity / speed;
        float streakLength = clamp(weather.wind.w, 0.1, 8.0);
        int streakQuality = rainStreakQuality(weather);
        float streakDistance = min(rainStreakDistance(weather), maxDistance);
        int streakBands = streakQuality <= 0 ? 3 : (streakQuality == 1 ? 4 : 5);
        float cellPixels = lerp(102.0, 40.0, saturate(coverage * 0.75));
        cellPixels *= quality <= 0 ? 1.22 : (quality == 1 ? 1.0 : 0.84);
        cellPixels *= streakQuality <= 0 ? 1.16 : (streakQuality == 1 ? 1.0 : 0.86);
        float2 baseCellSize = float2(cellPixels, cellPixels * 1.35);
        float resScale = clamp(displaySize.y / 1080.0, 0.75, 2.0);
        float minHorizontalPx = RAIN_STREAK_MIN_PIXELS * resScale;
        float minAxialPx = 5.5 * resScale;
        float3 streakRadiance = float3(0.0);
        float streakCoverage = 0.0;

        [loop]
        for (int band = 0; band < streakBands; ++band) {
            // Near-to-mid dense power distribution keeps multiple open bands visible when looking
            // out from under overhangs and avoids wasting the outer band beyond streakDistance.
            float bandT = float(band) / float(max(streakBands - 1, 1));
            float bandDistance = lerp(1.6, max(streakDistance * 0.74, 2.0), pow(bandT, 1.6));
            float depthSoftness = max(0.85, bandDistance * 0.30);
            float depthFade = smoothstep(0.0, depthSoftness, sceneDepth - bandDistance);
            if (depthFade <= 1.0e-4) {
                continue;
            }
            float denominator = max(dot(rayDir, forward), 0.18);
            float bandRayDistance = bandDistance / denominator;
            // Crisp streaks fade smoothly to zero before streakDistance; capping the view-angle
            // stretch prevents wide-FOV screen edges from prematurely clipping the outer band.
            float fadeDist = min(bandRayDistance, bandDistance * 1.15);
            float distanceFade = 1.0 - smoothstep(streakDistance * 0.65, streakDistance, fadeDist);
            if (distanceFade <= 0.0) {
                continue;
            }
            float3 bandPoint = eye + rayDir * bandRayDistance;
            float3 tailPoint = bandPoint - velocityDir * streakLength;
            float shelterWeight = rainStreakColumnOpenWeight(bandPoint + push.camOffset,
                    tailPoint + push.camOffset, streakLength, weather, push);
            if (shelterWeight <= 1.0e-4) {
                continue;
            }
            float2 headScreen;
            if (!rainProject(push, bandPoint, displaySize, headScreen)) {
                continue;
            }
            // Project a bounded forward tangent step rather than the full tail point so looking
            // downward cannot place the tail behind the camera and drop or invert the streak.
            float probeStep = min(streakLength, max(bandRayDistance * 0.25, 0.15));
            float2 probeScreen;
            float2 screenDelta = float2(0.0, 0.0);
            if (rainProject(push, bandPoint + velocityDir * probeStep, displaySize, probeScreen)) {
                screenDelta = (probeScreen - headScreen) * (streakLength / probeStep);
            }

            float2 cellSize = baseCellSize * (1.0 + 0.13 * float(band))
                    * float2(1.0 + 0.07 * sin(float(band) * 2.1), 1.0);

            // Per-band reference projection at screen centre gives a stable screen-space fall
            // velocity and band-uniform worldScroll parallax without per-pixel perspective warp.
            float2 referenceDelta = float2(0.0, baseCellSize.y * 0.55);
            float3 referenceHead = eye + forward * bandDistance;
            float refProbeStep = min(streakLength, max(bandDistance * 0.25, 0.15));
            float2 referenceHeadScreen;
            float2 referenceProbeScreen;
            if (rainProject(push, referenceHead, displaySize, referenceHeadScreen)
                    && rainProject(push, referenceHead + velocityDir * refProbeStep,
                            displaySize, referenceProbeScreen)) {
                referenceDelta = (referenceProbeScreen - referenceHeadScreen)
                        * (streakLength / refProbeStep);
            }
            float referenceLength = length(referenceDelta);
            if (referenceLength <= 1.0e-3) {
                referenceDelta = float2(0.0, 1.0);
                referenceLength = baseCellSize.y * 0.55;
            }
            float2 bandLineDir = referenceDelta / max(referenceLength, 1.0e-4);
            float bandStreakPixels = clamp(referenceLength, minHorizontalPx,
                    baseCellSize.y * 1.45);
            float2 fallRate = bandLineDir * bandStreakPixels
                    * (speed / max(streakLength, 0.1)) / cellSize;

            float alignVel = abs(dot(rayDir, velocityDir));
            float perpFactor = sqrt(saturate(1.0 - alignVel * alignVel));
            float minStreakPx = lerp(minAxialPx, minHorizontalPx,
                    smoothstep(0.08, 0.38, perpFactor));
            float screenLength = length(screenDelta);
            float2 lineDir = bandLineDir;
            float streakPixels = max(bandStreakPixels, minStreakPx);
            if (screenLength > 1.0e-3) {
                lineDir = screenDelta / max(screenLength, 1.0e-4);
                streakPixels = clamp(screenLength, minStreakPx, baseCellSize.y * 1.45);
            }
            // Keep half-length strictly inside the 3x3 cell neighborhood so diagonal streaks never
            // clip at cell borders even at cell-edge phases.
            float maxLen = 1.75 * min(cellSize.x / max(abs(lineDir.x), 1.0e-3),
                    cellSize.y / max(abs(lineDir.y), 1.0e-3));
            streakPixels = min(streakPixels, maxLen);

            float bandAttenuation = exp(-bandRayDistance / maxDistance * 1.25)
                    * lerp(0.95, 0.55, bandT) * distanceFade * depthFade * shelterWeight;
            float bandWidth = lerp(1.35, 0.58, saturate(bandRayDistance / max(streakDistance, 1.0)));
            float2 worldScroll = (referenceHead.xz + push.camOffset.xz + weather.occlusion.xz) * 42.0;
            // Decorrelate the depth bands' lattices so they do not beat against one another as
            // regular grids at distance.
            float2 bandSeed = float2(float(band) * 13.7 + 1.3, float(band) * 7.9 + 5.1);
            float2 bandGridOffset = float2(rainHash21(bandSeed),
                    rainHash21(bandSeed + float2(3.7, 8.1))) * cellSize;
            float2 gridOrigin = worldScroll + bandGridOffset;
            float2 gridPos = pixelCenter + gridOrigin;
            float baseRowY = floor(gridPos.y / cellSize.y);
            float wrapFadeXWeight = smoothstep(0.02, 0.25, abs(fallRate.x));

            float bandAlpha = 0.0;
            float dominantAlpha = 0.0;
            float2 dominantCell = floor(gridPos / cellSize);
            [loop]
            for (int offsetY = -1; offsetY <= 1; ++offsetY) {
                float rowY = baseRowY + float(offsetY);
                // Golden-ratio row stagger breaks vertical column alignment even when near bands
                // are sheltered and only a single depth band survives.
                float rowStagger = frac(rowY * 0.381966011 + float(band) * 0.27182818) * cellSize.x;
                float rowCenterX = floor((gridPos.x - rowStagger) / cellSize.x);
                [loop]
                for (int offsetX = -1; offsetX <= 1; ++offsetX) {
                    float2 cell = float2(rowCenterX + float(offsetX), rowY);
                    // Hash-based random XZ offsets and independent fall-phase/speed/length jitter
                    // break the regular cell lattice instead of locking streaks to grid slots.
                    float2 randomXZ = float2(
                            rainHash22Component(cell, float(band) * 13.0 + 1.0),
                            rainHash22Component(cell, float(band) * 17.0 + 5.0));
                    float2 fallPhaseJitter = float2(
                            rainHash22Component(cell, float(band) * 19.0 + 9.0),
                            rainHash22Component(cell, float(band) * 23.0 + 13.0));
                    float fallRateJitter = 0.80 + 0.40
                            * rainHash22Component(cell, float(band) * 29.0 + 17.0);
                    float lengthJitter = 0.72 + 0.56
                            * rainHash22Component(cell, float(band) * 31.0 + 21.0);
                    float2 phase = frac(fallPhaseJitter + (randomXZ - 0.5) * 0.45
                            + time * fallRate * fallRateJitter);
                    float2 center = float2((cell.x + phase.x) * cellSize.x + rowStagger,
                            (cell.y + phase.y) * cellSize.y) - gridOrigin;
                    float edgeFadeY = smoothstep(0.0, 0.08, phase.y)
                            * (1.0 - smoothstep(0.92, 1.0, phase.y));
                    float rawEdgeFadeX = smoothstep(0.0, 0.08, phase.x)
                            * (1.0 - smoothstep(0.92, 1.0, phase.x));
                    float edgeFade = edgeFadeY * lerp(1.0, rawEdgeFadeX, wrapFadeXWeight);
                    float cellStreakPixels = min(streakPixels * lengthJitter, maxLen);
                    float2 a = center - lineDir * (cellStreakPixels * 0.5);
                    float2 b = center + lineDir * (cellStreakPixels * 0.5);
                    float alongT;
                    float lineDistance = rainCapsuleDistance(pixelCenter, a, b, alongT);
                    // Energy-conserving AA floor prevents sub-pixel vertical aliasing scratches
                    // while keeping distant filaments delicate and soft.
                    float rawWidth = bandWidth * (0.80 + 0.40 * randomXZ.x);
                    float filterWidth = max(rawWidth, 0.95);
                    float widthEnergy = rawWidth / filterWidth;
                    float taperProfile = 0.35 + 0.65 * smoothstep(0.0, 0.85, alongT);
                    float coveragePixels = rainCapsuleCoverage(lineDistance, filterWidth)
                            * widthEnergy * taperProfile;
                    float streakAlpha = coveragePixels * edgeFade * bandAttenuation * intensity
                            * (0.45 + 0.55 * density) * (0.65 + 0.35 * randomXZ.y);
                    bandAlpha += streakAlpha;
                    if (streakAlpha > dominantAlpha) {
                        dominantAlpha = streakAlpha;
                        dominantCell = cell;
                    }
                }
            }
            if (bandAlpha > 1.0e-4) {
                float3 directLight = float3(0.0);
                if (max(celestialIrradiance.r, max(celestialIrradiance.g, celestialIrradiance.b)) > 0.0) {
                    float cosTheta = saturate(dot(rayDir, celestialLight.dir));
                    float phase = pow(cosTheta, 24.0) + 0.35 * pow(cosTheta, 4.0);
                    if (phase > 1.0e-4) {
                        float shadow = rainCelestialVisibility(bandPoint + push.camOffset,
                                celestialLight.dir, weather, push, quality);
                        directLight = celestialIrradiance
                                * (phase * shadow * RAIN_CELESTIAL_RESPONSE);
                    }
                }
                // Seed static-light draws by the winning streak's own cell ID rather than the
                // pixel's screen tile so tilted streaks stay uniformly lit across tile borders.
                float3 bandLight = rainLightAt(bandPoint, rayDir, weather, push,
                        sharedSkyAmbient, sharedFlashBase, directLight,
                        dominantCell + float2(float(band) * 19.0, float(band) * 7.0),
                        staticSamples, RAIN_AMBIENT_RESPONSE, RAIN_LIGHT_RESPONSE, true,
                        RAIN_TOTAL_KNEE_EXPOSED);
                streakRadiance += bandLight * bandAlpha;
                streakCoverage += bandAlpha;
            }
        }

        if (streakCoverage > 0.0) {
            float normalizedCoverage = 1.0 - exp(-streakCoverage * 1.25);
            rainRadiance += (streakRadiance / streakCoverage) * normalizedCoverage
                    * RAIN_STREAK_RESPONSE;
        }
    }

    if (snowFlakes) {
        // Wind-drifted soft flakes across quality-scaled depth bands. Flakes are circular and never
        // elongated; near-band flakes widen into soft bokeh while far flakes stay small and dim.
        float3 snowVelocity = float3(weather.wind.x * 0.55,
                -max(weather.wind.z * 0.30, 1.6), weather.wind.y * 0.55);
        float snowSpeed = max(length(snowVelocity), 0.1);
        int snowBands = quality <= 0 ? 3 : (quality == 1 ? 4 : 5);
        float snowMaxDist = min(maxDistance, 38.0);
        float cellPixels = lerp(120.0, 66.0, saturate(coverage * 0.75));
        cellPixels *= quality <= 0 ? 1.35 : (quality == 1 ? 1.0 : 0.86);
        float2 baseSnowCellSize = float2(cellPixels, cellPixels * 1.15);
        float3 snowRadiance = float3(0.0);
        float snowCoverage = 0.0;

        [loop]
        for (int band = 0; band < snowBands; ++band) {
            float bandT = float(band) / float(max(snowBands - 1, 1));
            float bandDistance = lerp(1.4, max(snowMaxDist * 0.74, 2.0), pow(bandT, 1.55));
            float depthSoftness = max(0.75, bandDistance * 0.30);
            float depthFade = smoothstep(0.0, depthSoftness, sceneDepth - bandDistance);
            if (depthFade <= 1.0e-4) {
                continue;
            }
            float denominator = max(dot(rayDir, forward), 0.18);
            float bandRayDistance = bandDistance / denominator;
            float3 bandPoint = eye + rayDir * bandRayDistance;
            float shelterWeight = rainColumnOpenWeight(bandPoint + push.camOffset, weather, push);
            if (shelterWeight <= 1.0e-4) {
                continue;
            }
            float2 headScreen;
            if (!rainProject(push, bandPoint, displaySize, headScreen)) {
                continue;
            }
            // Derive flake screen-space drift from a bounded tangent step at the band-uniform
            // centre reference point so looking straight up cannot project futureScreen behind
            // the camera and time * velocityPixelsPerSecond stays identical across every pixel.
            float3 referenceSnowHead = centerEye + forward * bandDistance;
            float snowProbeTime = min(1.0, max(bandDistance * 0.25 / snowSpeed, 0.05));
            float2 referenceHeadScreen;
            float2 futureScreen;
            float2 velocityPixelsPerSecond = float2(0.0, snowSpeed * 6.0);
            if (rainProject(push, referenceSnowHead, displaySize, referenceHeadScreen)
                    && rainProject(push, referenceSnowHead + snowVelocity * snowProbeTime,
                            displaySize, futureScreen)) {
                velocityPixelsPerSecond = (futureScreen - referenceHeadScreen) / snowProbeTime;
            }
            velocityPixelsPerSecond = clamp(velocityPixelsPerSecond,
                    float2(-2000.0, -2000.0), float2(2000.0, 2000.0));
            float2 cellSize = baseSnowCellSize * (1.0 + 0.12 * float(band));
            float fadeDist = min(bandRayDistance, bandDistance * 1.15);
            float distanceFade = 1.0 - smoothstep(snowMaxDist * 0.65, snowMaxDist, fadeDist);
            float bandAttenuation = exp(-bandRayDistance / snowMaxDist * 1.15)
                    * lerp(0.95, 0.45, bandT) * distanceFade * depthFade * shelterWeight;
            if (bandAttenuation <= 1.0e-4) {
                continue;
            }
            float2 worldScroll = (referenceSnowHead.xz + push.camOffset.xz + weather.occlusion.xz) * 32.0;
            float2 snowBandSeed = float2(float(band) * 11.3 + 2.7, float(band) * 5.9 + 9.1);
            float2 snowGridOffset = float2(rainHash21(snowBandSeed),
                    rainHash21(snowBandSeed + float2(4.1, 6.3))) * cellSize;
            float2 snowGridOrigin = worldScroll + snowGridOffset;
            float2 snowGridPos = pixelCenter + snowGridOrigin;
            float baseSnowRowY = floor(snowGridPos.y / cellSize.y);
            float depthFactor = saturate(bandRayDistance / snowMaxDist);

            float bandAlpha = 0.0;
            float dominantAlpha = 0.0;
            float2 dominantCell = floor(snowGridPos / cellSize);
            [loop]
            for (int offsetY = -1; offsetY <= 1; ++offsetY) {
                float rowY = baseSnowRowY + float(offsetY);
                float rowStagger = frac(rowY * 0.381966011 + float(band) * 0.191357) * cellSize.x;
                float rowCenterX = floor((snowGridPos.x - rowStagger) / cellSize.x);
                [loop]
                for (int offsetX = -1; offsetX <= 1; ++offsetX) {
                    float2 cell = float2(rowCenterX + float(offsetX), rowY);
                    float2 random = float2(
                            rainHash22Component(cell, float(band) * 23.0 + 7.0),
                            rainHash22Component(cell, float(band) * 29.0 + 13.0));
                    float2 phase = frac(random + time * velocityPixelsPerSecond
                            * (0.72 + 0.56 * random.y) / cellSize);
                    float2 center = float2((cell.x + phase.x) * cellSize.x + rowStagger,
                            (cell.y + phase.y) * cellSize.y) - snowGridOrigin;
                    float edgeFade = smoothstep(0.0, 0.10, phase.y)
                            * (1.0 - smoothstep(0.90, 1.0, phase.y));
                    edgeFade *= smoothstep(0.0, 0.10, phase.x)
                            * (1.0 - smoothstep(0.90, 1.0, phase.x));
                    // Slow turbulent drift: per-flake sinusoidal sway plus vertical wobble.
                    float swayPhase = time * (0.55 + 0.75 * random.x) + random.y * 6.2831853;
                    float swayPixels = lerp(1.5, 5.5, random.y) * lerp(1.0, 0.40, depthFactor);
                    float2 sway = float2(
                            sin(swayPhase) * 0.75 + sin(swayPhase * 2.13 + 1.7) * 0.25,
                            cos(swayPhase * 0.83 + 0.6) * 0.55) * swayPixels;
                    center += sway;
                    float nearBokeh = lerp(1.15, 1.0, smoothstep(1.5, 4.0, bandRayDistance));
                    float rawRadius = lerp(0.85, 2.0, random.x * random.x)
                            * lerp(1.05, 0.42, depthFactor) * nearBokeh;
                    float radius = max(rawRadius, 1.05);
                    float energy = (rawRadius * rawRadius) / (radius * radius);
                    float2 delta = pixelCenter - center;
                    float normalized = length(delta) / radius;
                    if (normalized >= 1.0) {
                        continue;
                    }
                    float softness = lerp(0.35, 0.75, saturate(1.0 - depthFactor));
                    float disc = 1.0 - smoothstep(softness, 1.0, normalized);
                    float core = exp(-normalized * normalized * 2.5);
                    float shape = disc * (0.45 + 0.55 * core);
                    if (quality >= 2) {
                        shape *= 1.0 + 0.30 * core * core * (0.35 + 0.65 * random.y)
                                * saturate(1.0 - depthFactor * 1.4);
                    }
                    float alpha = shape * energy * edgeFade * bandAttenuation * coverage
                            * (0.50 + 0.50 * density) * (0.50 + 0.50 * random.y);
                    if (alpha > 0.0) {
                        bandAlpha += alpha;
                        if (alpha > dominantAlpha) {
                            dominantAlpha = alpha;
                            dominantCell = cell;
                        }
                    }
                }
            }
            if (bandAlpha > 1.0e-4) {
                float3 directLight = float3(0.0);
                if (max(celestialIrradiance.r, max(celestialIrradiance.g, celestialIrradiance.b)) > 0.0) {
                    float cosTheta = saturate(dot(rayDir, celestialLight.dir));
                    float phase = 0.22 + 0.55 * pow(cosTheta, 6.0) + 0.45 * pow(cosTheta, 32.0);
                    float shadow = rainCelestialVisibility(bandPoint + push.camOffset,
                            celestialLight.dir, weather, push, quality);
                    directLight = celestialIrradiance
                            * (phase * shadow * SNOW_CELESTIAL_RESPONSE);
                }
                float3 bandLight = rainLightAt(bandPoint, rayDir, weather, push,
                        sharedSkyAmbient, sharedFlashBase, directLight,
                        dominantCell + float2(float(band) * 23.0, 5.0),
                        staticSamples, SNOW_AMBIENT_RESPONSE, SNOW_LIGHT_RESPONSE, true,
                        SNOW_TOTAL_KNEE_EXPOSED) * SNOW_PARTICLE_TINT;
                snowRadiance += bandLight * bandAlpha;
                snowCoverage += bandAlpha;
            }
        }

        if (snowCoverage > 0.0) {
            float normalizedCoverage = 1.0 - exp(-snowCoverage * 1.30);
            rainRadiance += (snowRadiance / snowCoverage) * normalizedCoverage
                    * SNOW_PARTICLE_RESPONSE;
        }
    }

    float3 storedRain = rainRadiance * max(push.preExposure, 0.0);
    float3 finalColor = max(scene.rgb, float3(0.0)) + storedRain;
    rainOutput[pixel] = float4(clamp(finalColor, float3(0.0), float3(RAIN_HALF_MAX)), 1.0);
}
