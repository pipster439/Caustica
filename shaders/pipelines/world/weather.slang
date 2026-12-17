// Volumetric weather for the ray-traced world: two independently configured cloud decks plus a
// height-falloff aerosol layer. All radiance produced here is linear BT.709, matching the sky module;
// sky.rmiss converts the assembled sky once at the payload seam, and indirect.rgen converts fog
// in-scatter once at the ACEScg transport seam.
//
// Layer heights are camera-relative, while traced positions and ray origins are rebased by an integer
// terrain origin. Cloud noise reconstructs the camera's world XZ and wraps it to a 4096-block periodic
// domain, so a terrain rebase changes only the integer multiple folded away by the noise lattice.
module weather;

import world_common;
import world_core;
import sky;
import ambient_effects;

// Shadow visibility contract shared by the fog march's local-light shadow rays: raygen traces
// world SBT shadows, the half-resolution fog compute pass traces inline RayQuery shadows.
// excludeSelf selects the no-self cull mask for held dynamic lights so first-person geometry does
// not occlude its own cone.
public interface IWeatherShadowTracer {
    VisibilityResult traceWeatherShadow(float3 origin, float3 dir, float tmax, bool excludeSelf);
}

public float weatherLocalLightConesStrength(WorldPush push) {
    return max(push.sunUv.z, 0.0);
}

public bool weatherLocalLightConesEnabled(WorldPush push) {
    return weatherLocalLightConesStrength(push) > 1.0e-4;
}

public static const uint WEATHER_FLAG_CLOUDS = 1u << 8u;
public static const uint WEATHER_FLAG_FOG = 1u << 9u;
public static const uint WEATHER_FLAG_SNOW = 1u << 10u;

public static const int WEATHER_CLOUD_MAX_STEPS = 64;
public static const int WEATHER_CLOUD_LIGHT_MAX_STEPS = 16;
public static const int WEATHER_FOG_STEPS = 6;
public static const float WEATHER_PI = 3.14159265359;
public static const float WEATHER_INV_PI = 0.31830988618;
public static const float WEATHER_LOW_CLOUD_EXTINCTION = 0.11;
public static const float WEATHER_HIGH_CLOUD_EXTINCTION = 0.065;

public static const float WEATHER_WORLD_PERIOD_BLOCKS = 4096.0;
public static const float WEATHER_CLOUD_BASE_CELL_BLOCKS = 128.0;

public struct WeatherCloudSample {
    public float3 color;          // BT.709 in-scattered cloud radiance
    public float transmittance;   // fraction of the background reaching the camera through the deck
    public float entryDistance;   // near slab intersection distance
    public float exitDistance;    // far slab intersection distance
    public bool intersects;       // false when the ray never crosses the deck
};

public struct WeatherFogSample {
    public float3 color;          // BT.709 in-scattered fog radiance
    public float transmittance;   // fraction of the background reaching the camera through the fog
};

public struct WeatherMediaSample {
    public float3 color;          // BT.709 in-scattered radiance over the sampled segment
    public float transmittance;   // fraction of the background that survives the segment
};

// ACEScg transport-space media sample used when precomputed fog/god-ray media is merged with
// cloud-only media for the half-resolution camera fog path.
public struct WeatherMediaAces {
    public float3 color;          // ACEScg absolute in-scattered radiance
    public float transmittance;   // fraction of the background that survives the segment
};

public float weatherHash13(float3 p) {
    float3 p3 = frac(p * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return frac((p3.x + p3.y) * p3.z);
}

float weatherHash12(float2 p) {
    float3 p3 = frac(float3(p.x, p.y, p.x) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return frac((p3.x + p3.y) * p3.z);
}

int weatherWrapCell(int cell, int period) {
    int wrapped = cell % period;
    if (wrapped < 0) {
        wrapped += period;
    }
    return wrapped;
}

int weatherWrapStep(int wrapped, int delta, int period) {
    int value = wrapped + delta;
    if (value < 0) {
        value += period;
    } else if (value >= period) {
        value -= period;
    }
    return value;
}

float weatherHash12Periodic(int2 cell, int period) {
    return weatherHash12(float2(
            float(weatherWrapCell(cell.x, period)),
            float(weatherWrapCell(cell.y, period))));
}

// Three-dimensional value noise with independent XZ lattice periods. Y is intentionally not wrapped:
// cloud layers are bounded vertically and the camera remains inside the same finite altitude range.
float weatherHash13Periodic(int3 cell, int periodX, int periodZ, int salt) {
    return weatherHash13(float3(
            float(weatherWrapCell(cell.x, periodX)),
            float(cell.y) + float(salt) * 19.0,
            float(weatherWrapCell(cell.z, periodZ))));
}

// Fast integer lattice hashes used by periodic value and Worley noise to avoid per-corner
// int-to-float conversions and floating-point frac/dot chains inside cloud raymarching.
float weatherHashInt2(int x, int y) {
    uint h = uint(x) * 374761393u + uint(y) * 668265263u;
    h = (h ^ (h >> 13u)) * 1274126177u;
    return float((h ^ (h >> 16u)) & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

float weatherHashInt3(int x, int y, int z) {
    uint h = uint(x) * 374761393u + uint(y) * 668265263u + uint(z) * 2147483647u;
    h = (h ^ (h >> 13u)) * 1274126177u;
    return float((h ^ (h >> 16u)) & 0x00FFFFFFu) * (1.0 / 16777216.0);
}

// Periodic value noise wraps the base lattice cell once and steps the +1 neighbor with a compare,
// avoiding per-corner integer modulo in the cloud density and light-march hot loops. Keeping these
// helpers out-of-line avoids SPIR-V duplication while allowing branchless bilinear/trilinear lerps.
[noinline]
float weatherNoise2Periodic(float2 p, int period) {
    int pWrap = max(period, 1);
    int2 cell = int2(floor(p));
    float2 f = frac(p);
    f = f * f * (3.0 - 2.0 * f);
    int x0 = weatherWrapCell(cell.x, pWrap);
    int y0 = weatherWrapCell(cell.y, pWrap);
    int x1 = weatherWrapStep(x0, 1, pWrap);
    int y1 = weatherWrapStep(y0, 1, pWrap);
    float c00 = weatherHashInt2(x0, y0);
    float c10 = weatherHashInt2(x1, y0);
    float c01 = weatherHashInt2(x0, y1);
    float c11 = weatherHashInt2(x1, y1);
    return lerp(lerp(c00, c10, f.x), lerp(c01, c11, f.x), f.y);
}

[noinline]
float weatherNoise3Periodic(float3 p, int periodX, int periodZ, int salt) {
    int pX = max(periodX, 1);
    int pZ = max(periodZ, 1);
    int3 cell = int3(floor(p));
    float3 f = frac(p);
    f = f * f * (3.0 - 2.0 * f);
    int x0 = weatherWrapCell(cell.x, pX);
    int x1 = weatherWrapStep(x0, 1, pX);
    int z0 = weatherWrapCell(cell.z, pZ);
    int z1 = weatherWrapStep(z0, 1, pZ);
    int y0 = cell.y + salt * 19;
    int y1 = y0 + 1;
    float c000 = weatherHashInt3(x0, y0, z0);
    float c100 = weatherHashInt3(x1, y0, z0);
    float c010 = weatherHashInt3(x0, y1, z0);
    float c110 = weatherHashInt3(x1, y1, z0);
    float c001 = weatherHashInt3(x0, y0, z1);
    float c101 = weatherHashInt3(x1, y0, z1);
    float c011 = weatherHashInt3(x0, y1, z1);
    float c111 = weatherHashInt3(x1, y1, z1);
    float z0v = lerp(lerp(c000, c100, f.x), lerp(c010, c110, f.x), f.y);
    float z1v = lerp(lerp(c001, c101, f.x), lerp(c011, c111, f.x), f.y);
    return lerp(z0v, z1v, f.z);
}

float weatherFbm2PeriodicOctaves(float2 p, int period, int octaves) {
    float value = 0.0;
    float amplitude = 0.5;
    float weightSum = 0.0;
    float2 q = p;
    int octavePeriod = period;
    [loop]
    for (int i = 0; i < octaves; i++) {
        value += amplitude * weatherNoise2Periodic(q, octavePeriod);
        weightSum += amplitude;
        q = q * 2.0 + float2(17.1, -9.7);
        octavePeriod *= 2;
        amplitude *= 0.5;
    }
    return value / max(weightSum, 1.0e-5);
}

float weatherFbm2Periodic(float2 p, int period) {
    return weatherFbm2PeriodicOctaves(p, period, 3);
}

float weatherFbm3PeriodicOctaves(float3 p, int periodX, int periodZ, int salt, int octaves) {
    float value = 0.0;
    float amplitude = 0.5;
    float weightSum = 0.0;
    float3 q = p;
    int octaveX = periodX;
    int octaveZ = periodZ;
    [loop]
    for (int i = 0; i < octaves; i++) {
        value += amplitude * weatherNoise3Periodic(q, octaveX, octaveZ, salt + i * 17);
        weightSum += amplitude;
        q = q * 2.0 + float3(17.1, -9.7, 13.3);
        octaveX *= 2;
        octaveZ *= 2;
        amplitude *= 0.5;
    }
    return value / max(weightSum, 1.0e-5);
}

float weatherFbm3Periodic(float3 p, int periodX, int periodZ, int salt) {
    return weatherFbm3PeriodicOctaves(p, periodX, periodZ, salt, 3);
}

// Periodic 2D Worley F1 with one feature point per lattice cell. The 3x3 neighbourhood is
// sufficient for F1: no cell farther away can contain a closer feature point. The returned value
// is one at a feature centre and falls to zero at the cell boundary, so it is used as a rounded
// density shape rather than as an unnormalised distance field.
float weatherWorleyF1Periodic(float2 p, int period, int salt) {
    int pWrap = max(period, 1);
    int2 baseCell = int2(floor(p));
    float2 local = frac(p);
    int2 hashBase = int2(
            weatherWrapCell(baseCell.x + salt * 17, pWrap),
            weatherWrapCell(baseCell.y + salt * 31, pWrap));
    int2 hashBase2 = int2(
            weatherWrapCell(hashBase.x + 53, pWrap),
            weatherWrapCell(hashBase.y + 97, pWrap));
    float nearestSquared = 8.0;
    [loop]
    for (int y = -1; y <= 1; y++) {
        int hy0 = weatherWrapStep(hashBase.y, y, pWrap);
        int hy1 = weatherWrapStep(hashBase2.y, y, pWrap);
        [loop]
        for (int x = -1; x <= 1; x++) {
            int hx0 = weatherWrapStep(hashBase.x, x, pWrap);
            int hx1 = weatherWrapStep(hashBase2.x, x, pWrap);
            float2 feature = float2(
                    weatherHashInt2(hx0, hy0),
                    weatherHashInt2(hx1, hy1));
            float2 delta = local - (float2(x, y) + feature);
            nearestSquared = min(nearestSquared, dot(delta, delta));
        }
    }
    return 1.0 - saturate(sqrt(nearestSquared));
}

// Periodic Worley FBM over a parameterized octave count. Every octave doubles both the coordinate
// and the lattice period, preserving exact periodicity over the 4096-block weather domain.
float weatherWorleyFbmPeriodicOctaves(float2 p, int period, int salt, int octaves) {
    float value = 0.0;
    float amplitude = 0.5;
    float weightSum = 0.0;
    float2 q = p;
    int octavePeriod = period;
    [loop]
    for (int i = 0; i < octaves; i++) {
        value += amplitude * weatherWorleyF1Periodic(q, octavePeriod, salt + i * 19);
        weightSum += amplitude;
        q = q * 2.0 + float2(17.1, -9.7);
        octavePeriod *= 2;
        amplitude *= 0.5;
    }
    return value / max(weightSum, 1.0e-5);
}

float weatherWorleyFbmPeriodic(float2 p, int period, int salt) {
    return weatherWorleyFbmPeriodicOctaves(p, period, salt, 3);
}

int weatherCloudDetailPeriod(float detailScale, bool high) {
    float cells = WEATHER_WORLD_PERIOD_BLOCKS
            * clamp(detailScale, 0.05, 16.0)
            / (high ? WEATHER_CLOUD_BASE_CELL_BLOCKS * 1.55 : WEATHER_CLOUD_BASE_CELL_BLOCKS);
    // Keep the lattice period divisible by the quarter-scale warp and base/top noise periods.
    return clamp(int(round(cells / 4.0)) * 4, 8, 512);
}

public bool weatherLowCloudsEnabled(WorldPush push) {
    return (push.flags & WEATHER_FLAG_CLOUDS) != 0u
            && push.weatherClouds.x > 0.0
            && push.weatherClouds.y > 0.0
            && push.weatherClouds.w > 0.0;
}

public bool weatherHighCloudsEnabled(WorldPush push) {
    return (push.flags & WEATHER_FLAG_CLOUDS) != 0u
            && push.weatherHighClouds.x > 0.0
            && push.weatherHighClouds.y > 0.0
            && push.weatherHighClouds.w > 0.0;
}

public bool weatherCloudsEnabled(WorldPush push) {
    return weatherLowCloudsEnabled(push) || weatherHighCloudsEnabled(push);
}

/**
 * Resolved discrete cloud formation style: 1 cumulus, 2 stratus/overcast, 3 cumulonimbus. A non-zero
 * weatherStorm.w selects the style explicitly; Auto derives it from the current storm intensity.
 */
public int weatherCloudStyle(WorldPush push) {
    int configured = clamp(int(push.weatherStorm.w), 0, 3);
    if (configured >= 1) {
        return configured;
    }
    float storm = weatherStormAmount(push);
    if (storm >= 0.55) {
        return 3;
    }
    if (storm >= 0.18) {
        return 2;
    }
    return 1;
}

float3 weatherCloudStyleOneHot(int style) {
    if (style == 3) {
        return float3(0.0, 0.0, 1.0);
    }
    if (style == 2) {
        return float3(0.0, 1.0, 0.0);
    }
    return float3(1.0, 0.0, 0.0);
}

/**
 * Normalized continuous style weights (x cumulus, y stratus, z cumulonimbus) carried by the push.
 * Falls back to one-hot weights for the resolved discrete style when the push has no positive weights.
 */
public float3 weatherCloudStyleWeights(WorldPush push) {
    float3 weights = max(float3(push.weatherCloudStyle.x, push.weatherCloudStyle.y,
            push.weatherCloudStyle.z), float3(0.0));
    float sum = weights.x + weights.y + weights.z;
    if (sum > 1.0e-4) {
        return weights / sum;
    }
    return weatherCloudStyleOneHot(weatherCloudStyle(push));
}

/**
 * Style weights consumed by the density field. Continuous blending uses the normalized push weights;
 * discrete mode uses one-hot weights for the resolved style so both paths share the same blended
 * profile formulas for A/B comparison.
 */
public float3 weatherCloudStyleBlendWeights(WorldPush push) {
    if (push.weatherCloudStyle.w > 0.5) {
        return weatherCloudStyleWeights(push);
    }
    return weatherCloudStyleOneHot(weatherCloudStyle(push));
}

public bool weatherFogEnabled(WorldPush push) {
    return (push.flags & WEATHER_FLAG_FOG) != 0u
            && push.weatherFog.x > 0.0
            && push.weatherFog.w > 0.0;
}

public bool weatherAnyFogEnabled(WorldPush push) {
    return weatherFogEnabled(push) || push.weatherFogExtra.z > 0.0 || ambientMistActive(push);
}

/**
 * The terrain rebase origin modulo 4096, reconstructed from the camera anchor and the camera's offset
 * from that origin. `camOffset` is camera-minus-rebase-origin, so its floor is exactly the integer
 * difference between the camera floor and the rebase origin.
 */
float2 weatherRebaseOriginXZ(WorldPush push) {
    return push.weatherAnchor.xy - floor(push.camOffset.xz);
}

float2 weatherWrapWorldXZ(float2 worldXZ) {
    return worldXZ - floor(worldXZ * (1.0 / WEATHER_WORLD_PERIOD_BLOCKS))
            * WEATHER_WORLD_PERIOD_BLOCKS;
}

/**
 * Wind-advected world-XZ noise domain. Subtracting the CPU-prewrapped displacement translates the
 * pattern toward positive wind without losing phase to f32 time growth; the final wrap is exact
 * because the value-noise lattice repeats over this period.
 */
float2 weatherCloudDomainXZ(float3 rebasedP, WorldPush push) {
    float2 worldXZ = rebasedP.xz + weatherRebaseOriginXZ(push) - push.weatherAdvection.xy;
    return weatherWrapWorldXZ(worldXZ);
}

public float weatherLowCloudBaseY(WorldPush push) {
    return push.camOffset.y + push.weatherClouds.z;
}

public float weatherHighCloudBaseY(WorldPush push) {
    float base = push.camOffset.y + push.weatherHighClouds.z;
    // The two deck intervals must not overlap in height: weatherCompositeSky treats each deck as one
    // disjoint slab. Keep the high deck above the low deck's top even for a hand-edited TOML.
    if (weatherLowCloudsEnabled(push)) {
        base = max(base, weatherLowCloudBaseY(push) + push.weatherClouds.w + 2.0);
    }
    return base;
}

public float weatherFogBaseY(WorldPush push) {
    return push.camOffset.y + push.weatherFog.y;
}

static const int WEATHER_ROOF_HEIGHTMAP_SIZE = 256;
static const int WEATHER_ROOF_HEIGHTMAP_HALF = 128;
static const int WEATHER_ROOF_HEIGHTMAP_SNAP = 16;
static const int WEATHER_ROOF_HEIGHTMAP_EMPTY = 0x7FFFFFFF;

float weatherRoofSampleOpen(ConstPtr<int> grid, int2 cell, float worldY) {
    if (cell.x < 0 || cell.y < 0
            || cell.x >= WEATHER_ROOF_HEIGHTMAP_SIZE || cell.y >= WEATHER_ROOF_HEIGHTMAP_SIZE) {
        return 1.0;
    }
    int top = grid[uint(cell.y) * uint(WEATHER_ROOF_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == WEATHER_ROOF_HEIGHTMAP_EMPTY) {
        return 1.0;
    }
    return smoothstep(float(top) - 1.5, float(top), worldY);
}

/**
 * Sky openness from the 256x256 MOTION_BLOCKING_NO_LEAVES roof heightmap: 0 under any solid roof
 * or cave ceiling (single-tap early-out so exterior walls never leak outdoor fog into room
 * corners), 0 under narrow 2x2 roof openings (cardinal +/-2 ring lands on the surrounding roof),
 * and strictly 1 in open outdoors. Columns outside the grid fail open.
 */
public float weatherColumnOpen(float3 rebasedPos, WorldPush push) {
    if (push.roofHeightmapAddr == 0) {
        return 1.0;
    }
    float2 center = floor(push.camOffset.xz / float(WEATHER_ROOF_HEIGHTMAP_SNAP))
            * float(WEATHER_ROOF_HEIGHTMAP_SNAP);
    int2 baseCell = int2(floor(rebasedPos.xz)) - int2(center) + int2(WEATHER_ROOF_HEIGHTMAP_HALF);
    if (baseCell.x < 0 || baseCell.y < 0
            || baseCell.x >= WEATHER_ROOF_HEIGHTMAP_SIZE
            || baseCell.y >= WEATHER_ROOF_HEIGHTMAP_SIZE) {
        return 1.0;
    }
    ConstPtr<int> grid = ConstPtr<int>(push.roofHeightmapAddr);
    float worldY = rebasedPos.y + push.rainOcclusion.y;
    float centerOpen = weatherRoofSampleOpen(grid, baseCell, worldY);
    if (centerOpen <= 1.0e-3) {
        return 0.0;
    }
    float ringOpen = (weatherRoofSampleOpen(grid, baseCell + int2( 2,  0), worldY)
            + weatherRoofSampleOpen(grid, baseCell + int2(-2,  0), worldY)
            + weatherRoofSampleOpen(grid, baseCell + int2( 0,  2), worldY)
            + weatherRoofSampleOpen(grid, baseCell + int2( 0, -2), worldY)) * 0.25;
    return saturate(centerOpen * ringOpen);
}

/** Time-of-day and weather density multiplier applied to the surface fog layer. */
public float weatherFogTimeScale(WorldPush push, SkyState state) {
    if (state.skyMode != SKY_MODE_EARTH) {
        return 1.0;
    }
    float sunH = abs(state.sunDir.y);
    float twilight = 1.0 - smoothstep(0.0, 0.38, sunH);
    float night = 1.0 - smoothstep(-0.25, 0.05, state.sunDir.y);
    float snow = weatherSnowAmount(push);
    return 1.0 + 0.35 * twilight + 0.20 * night + 0.20 * snow;
}

// Mean-one animated rain-sheet modulation of the surface fog layer. Two periodic low-frequency
// waves in the wind-advected world-XZ domain create vertical rain curtains that drift and fall;
// the wave numbers and speeds are chosen so the pattern wraps seamlessly with the weather domain
// period and animation clock. Snow and clear weather leave the factor at one.
public float weatherRainCurtainFactor(float3 p, WorldPush push) {
    float rain = saturate(push.weatherMotion.w) * (1.0 - weatherSnowAmount(push));
    if (rain <= 1.0e-4) {
        return 1.0;
    }
    float2 worldXZ = p.xz + weatherRebaseOriginXZ(push) - push.weatherAdvection.xy;
    float worldY = p.y + push.rainOcclusion.y;
    float t = push.weatherMotion.z;
    float phaseA = worldXZ.x * 0.3926991 + worldXZ.y * 0.1963495 - t * 1.7 + worldY * 0.11;
    float phaseB = -worldXZ.x * 0.1963495 + worldXZ.y * 0.7853982 + t * 1.1 + worldY * 0.23;
    float sheet = 0.5 + 0.25 * sin(phaseA) + 0.25 * sin(phaseB * 2.0 + 1.7);
    float curtain = lerp(0.65, 1.35, smoothstep(0.2, 0.8, sheet));
    return lerp(1.0, curtain, rain * 0.9);
}

public void weatherFogSigmasWithOpen(float3 p, WorldPush push, float densityBase, float baseY, float falloff,
                                     float densityScale, out float open, out float surfaceSigma, out float caveSigma) {
    surfaceSigma = 0.0;
    caveSigma = 0.0;
    open = 1.0;
    float caveDensity = max(push.weatherFogExtra.z, 0.0);
    bool surfaceOn = weatherFogEnabled(push);
    if (!surfaceOn && caveDensity <= 0.0) {
        return;
    }
    float occlusion = saturate(push.weatherFogExtra.y);
    bool needsOpen = (surfaceOn && occlusion > 0.0) || caveDensity > 0.0;
    open = needsOpen ? weatherColumnOpen(p, push) : 1.0;
    if (surfaceOn) {
        float height = max(p.y - baseY, 0.0);
        float baseDensity = densityBase * exp(-min(falloff * height, 60.0)) * densityScale;
        surfaceSigma = baseDensity * lerp(1.0, open, occlusion) * weatherRainCurtainFactor(p, push);
    }
    if (caveDensity > 0.0) {
        caveSigma = caveDensity * (1.0 - open);
    }
}

public void weatherFogSigmas(float3 p, WorldPush push, float densityBase, float baseY, float falloff,
                             float densityScale, out float surfaceSigma, out float caveSigma) {
    float open;
    weatherFogSigmasWithOpen(p, push, densityBase, baseY, falloff, densityScale, open, surfaceSigma, caveSigma);
}

/** Sky-view atmosphere without the visible celestial sprites. Used as the cloud/fog/water ambient source. */
public float3 weatherSkyAmbient(Sampler2D skyViewLut, float3 dir, SkyState state) {
    if (state.skyMode != SKY_MODE_EARTH) {
        return clamp(dimensionSkyRadiance(dir, state), float3(0.0), float3(65504.0));
    }
    float2 sunUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.sunDir), SKY_VIEW_BODY_SUN);
    float2 moonUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.moonDir), SKY_VIEW_BODY_MOON);
    float3 color = skyViewLut.SampleLevel(sunUv, 0.0).rgb
            + skyViewLut.SampleLevel(moonUv, 0.0).rgb;
    return clamp(color + state.airglowLuminance, float3(0.0), float3(65504.0));
}

/**
 * Sky-view ambient aligned with sky.rmiss overcast neutralization and storm desaturation so fog,
 * cloud decks, and sky dome stay chromatically consistent in all weather states.
 */
public float3 weatherSkyAmbient(Sampler2D skyViewLut, float3 dir, SkyState state, WorldPush push) {
    if (state.skyMode != SKY_MODE_EARTH) {
        return clamp(dimensionSkyRadiance(dir, state), float3(0.0), float3(65504.0));
    }
    float directVis = weatherCelestialDirectVisibility(push);
    float3 color;
    if (directVis < 0.999) {
        float3 overcastDir = weatherOvercastDirection(dir, state.sunDir, state.moonDir);
        float3 overcast = weatherSkyAmbient(skyViewLut, overcastDir, state);
        color = directVis > 0.0
                ? lerp(overcast, weatherSkyAmbient(skyViewLut, dir, state), directVis)
                : overcast;
    } else {
        color = weatherSkyAmbient(skyViewLut, dir, state);
    }
    color = weatherStormSkyTint(color, weatherStormAmount(push));
    return clamp(color, float3(0.0), float3(65504.0));
}

float weatherPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denominator = pow(max(1.0 + g2 - 2.0 * g * cosTheta, 1.0e-4), 1.5);
    return (1.0 - g2) / (4.0 * WEATHER_PI * denominator);
}

// Three-lobe Henyey-Greenstein phase for cloud droplets: a strong forward silver-lining lobe, a
// medium forward lobe, and a weak back lobe. The lobe weights sum to one, so the phase function
// remains energy-normalised.
float weatherCloudPhase(float cosTheta) {
    return 0.58 * weatherPhase(cosTheta, 0.85)
            + 0.28 * weatherPhase(cosTheta, 0.45)
            + 0.14 * weatherPhase(cosTheta, -0.30);
}

// Multiple-scattering attenuation approximation. The three terms describe light that has crossed
// the cloud zero, one, and two or more times; the weights sum to one and preserve T = 0 and T = 1.
float weatherMultipleScatterTransmittance(float transmittance) {
    float t = saturate(transmittance);
    return 0.45 * t + 0.35 * sqrt(t) + 0.20 * sqrt(sqrt(t));
}

// Interleaved gradient noise dither with a golden-ratio temporal rotation. The salt shifts the
// temporal and fractional phase so the cloud march, light march, and two decks do not share one
// sample pattern without materializing a lookup table into per-thread local memory.
public float weatherBlueNoiseJitter(uint2 pixel, uint frameIndex, uint salt) {
    float ign = frac(52.9829189 * frac(dot(float2(pixel) + 0.5,
            float2(0.06711056, 0.00583715))));
    float temporal = frac(float(frameIndex & 1023u) * 0.61803398875
            + float(salt) * 0.271828);
    return frac(ign + temporal + float(salt & 7u) * 0.125);
}

// Two-octave variants used by the fast-high cloud path. They keep the same unit range and mean as
// their three-octave counterparts while dropping the smallest octave of detail noise.
float weatherFbm2PeriodicLow(float2 p, int period) {
    return weatherFbm2PeriodicOctaves(p, period, 2);
}

float weatherFbm3PeriodicLow(float3 p, int periodX, int periodZ, int salt) {
    return weatherFbm3PeriodicOctaves(p, periodX, periodZ, salt, 2);
}

float weatherWorleyFbmPeriodicLow(float2 p, int period, int salt) {
    return weatherWorleyFbmPeriodicOctaves(p, period, salt, 2);
}

// Per-deck cloud formation parameters shared by the visible density march, the light march, and
// the transmittance-map bake. Prepared once per deck per ray or texel so repeated density samples
// do not re-evaluate style, period, evolution, or base-height rules.
public struct WeatherCloudParams {
    bool high;
    bool valid;
    float coverage;
    float densityScale;
    float thickness;
    float baseY;
    int period;
    int warpPeriod;
    int basePeriod;
    int clusterPeriod;
    float2 domainScale;
    float2 rebaseOriginXZ;
    float2 advection;
    float verticalFrequency;
    float shapeEvolution;
    float fibreX;
    float fibreZ;
    int fibrePeriodX;
    int fibrePeriodZ;
    float warpSaltOffset;
    float baseOffsetConst;
    float baseOffsetAmp;
    float topOffsetConst;
    float topOffsetAmp;
    float topMinOffset;
    float mapShapeWeight;
    float mapClusterWeight;
    float thresholdStratus;
    float thresholdCumulonimbus;
    float bodyEdge0;
    float bodyEdge1;
    float verticalEdge0;
    float verticalEdge1;
    float billowFrequency;
    float billowContrast;
    float worleyTopEdge0;
    float worleyTopEdge1;
    float worleyStrength;
    float detailBody0;
    float detailBody1;
    float detailBody2;
    float cavityWeight;
    float fibreConst;
    float fibreAmp;
    float fibreFallback;
};

public WeatherCloudParams weatherMakeCloudParams(WorldPush push, bool high) {
    WeatherCloudParams p;
    p.high = high;
    float3 styleWeights = weatherCloudStyleBlendWeights(push);
    float rawCoverage = saturate(high ? push.weatherHighClouds.x : push.weatherClouds.x);
    float rawDensity = saturate(high ? push.weatherHighClouds.y : push.weatherClouds.y);
    float rawThickness = high ? push.weatherHighClouds.w : push.weatherClouds.w;
    p.valid = (push.flags & WEATHER_FLAG_CLOUDS) != 0u
            && rawCoverage > 0.0 && rawDensity > 0.0 && rawThickness > 0.0;
    p.coverage = rawCoverage;
    p.densityScale = rawDensity;
    p.thickness = max(rawThickness, 1.0e-3);
    p.baseY = high ? weatherHighCloudBaseY(push) : weatherLowCloudBaseY(push);
    p.rebaseOriginXZ = weatherRebaseOriginXZ(push);
    p.advection = push.weatherAdvection.xy;
    if (high) {
        p.coverage = saturate(p.coverage + dot(styleWeights, float3(0.0, 0.28, 0.18)));
        p.densityScale = saturate(p.densityScale * dot(styleWeights, float3(1.0, 1.25, 1.40)));
        float detailScale = clamp(push.weatherStorm.z, 0.05, 16.0);
        p.period = weatherCloudDetailPeriod(detailScale, true);
        float evolution = sin(push.weatherMotion.z * 0.009 + 0.7) * 0.45
                + sin(push.weatherMotion.z * 0.023 + 2.1) * 0.20;
        p.fibreX = dot(styleWeights, float3(2.0, 1.0, 3.0));
        p.fibreZ = 1.0;
        p.verticalFrequency = dot(styleWeights, float3(3.8, 2.2, 4.4));
        p.shapeEvolution = evolution * dot(styleWeights, float3(1.0, 0.60, 1.0));
        p.warpSaltOffset = 29.0 * 1.7;
        p.baseOffsetConst = 0.01;
        p.baseOffsetAmp = dot(styleWeights, float3(0.08, 0.04, 0.06));
        p.topOffsetConst = dot(styleWeights, float3(0.58, 0.74, 0.68));
        p.topOffsetAmp = dot(styleWeights, float3(0.34, 0.16, 0.26));
        p.topMinOffset = 0.20;
        p.mapShapeWeight = dot(styleWeights, float3(0.62, 0.50, 0.68));
        p.mapClusterWeight = dot(styleWeights, float3(0.50, 0.62, 0.48));
        p.thresholdStratus = 0.0;
        p.thresholdCumulonimbus = 0.0;
        p.bodyEdge0 = dot(styleWeights, float3(0.03, 0.06, 0.03));
        p.bodyEdge1 = dot(styleWeights, float3(0.18, 0.16, 0.18));
        p.verticalEdge0 = dot(styleWeights, float3(0.18, 0.12, 0.14));
        p.verticalEdge1 = dot(styleWeights, float3(0.55, 0.70, 0.66));
        p.billowFrequency = 0.0;
        p.billowContrast = 0.0;
        p.worleyTopEdge0 = 0.0;
        p.worleyTopEdge1 = 0.0;
        p.worleyStrength = 0.0;
        p.detailBody0 = 0.0;
        p.detailBody1 = 0.0;
        p.detailBody2 = 0.0;
        p.cavityWeight = 0.0;
        p.fibreConst = dot(styleWeights, float3(0.28, 0.72, 0.30));
        p.fibreAmp = dot(styleWeights, float3(0.72, 0.56, 0.90));
        p.fibreFallback = 1.0 - 0.25 * styleWeights.z;
    } else {
        float detailScale = clamp(push.weatherLight.w, 0.05, 16.0);
        p.period = weatherCloudDetailPeriod(detailScale, false);
        float evolution = sin(push.weatherMotion.z * 0.013) * 0.55
                + sin(push.weatherMotion.z * 0.031 + 1.7) * 0.25;
        p.fibreX = 1.0;
        p.fibreZ = 1.0;
        p.verticalFrequency = dot(styleWeights, float3(2.4, 1.35, 3.4));
        p.shapeEvolution = evolution * dot(styleWeights, float3(1.0, 0.55, 1.0));
        p.warpSaltOffset = 3.0 * 1.7;
        p.baseOffsetConst = dot(styleWeights, float3(0.015, 0.012, 0.015));
        p.baseOffsetAmp = dot(styleWeights, float3(0.14, 0.04, 0.10));
        p.topOffsetConst = dot(styleWeights, float3(0.62, 0.44, 0.84));
        p.topOffsetAmp = dot(styleWeights, float3(0.35, 0.12, 0.18));
        p.topMinOffset = dot(styleWeights, float3(0.18, 0.14, 0.18));
        p.mapShapeWeight = dot(styleWeights, float3(0.58, 0.46, 0.64));
        p.mapClusterWeight = dot(styleWeights, float3(0.55, 0.64, 0.50));
        p.thresholdStratus = styleWeights.y * 0.16;
        p.thresholdCumulonimbus = styleWeights.z * 0.26;
        p.bodyEdge0 = dot(styleWeights, float3(0.04, 0.05, 0.04));
        p.bodyEdge1 = dot(styleWeights, float3(0.20, 0.16, 0.20));
        p.verticalEdge0 = dot(styleWeights, float3(0.12, 0.08, 0.10));
        p.verticalEdge1 = dot(styleWeights, float3(0.70, 0.68, 0.84));
        p.billowFrequency = dot(styleWeights, float3(4.5, 2.1, 5.2));
        p.billowContrast = dot(styleWeights, float3(1.0, 0.40, 1.20));
        p.worleyTopEdge0 = dot(styleWeights, float3(0.18, 0.30, 0.12));
        p.worleyTopEdge1 = dot(styleWeights, float3(0.88, 0.92, 0.82));
        p.worleyStrength = dot(styleWeights, float3(1.0, 0.35, 1.0));
        p.detailBody0 = dot(styleWeights, float3(0.62, 0.70, 0.60));
        p.detailBody1 = dot(styleWeights, float3(0.55, 0.38, 0.68));
        p.detailBody2 = dot(styleWeights, float3(0.22, 0.10, 0.24));
        p.cavityWeight = dot(styleWeights, float3(0.16, 0.05, 0.20));
        p.fibreConst = 0.0;
        p.fibreAmp = 0.0;
        p.fibreFallback = 1.0;
    }
    p.domainScale = float(p.period) / WEATHER_WORLD_PERIOD_BLOCKS;
    p.fibrePeriodX = max(1, int(round(float(p.period) * p.fibreX)));
    p.fibrePeriodZ = p.period;
    p.warpPeriod = max(p.period / 2, 2);
    p.basePeriod = max(p.period / 4, 2);
    p.clusterPeriod = max(p.period / 4, 2);
    return p;
}

float2 weatherCloudDomainFromParams(float3 p, WeatherCloudParams params) {
    float2 worldXZ = p.xz + params.rebaseOriginXZ - params.advection;
    return weatherWrapWorldXZ(worldXZ) * params.domainScale;
}

void weatherCloudDomainWarpPrepared(float2 domain, WeatherCloudParams params, out float2 warped) {
    float saltOffset = params.warpSaltOffset;
    float wx = weatherNoise2Periodic(domain * 0.5 + float2(19.7 + saltOffset, -3.1), params.warpPeriod) - 0.5;
    float wy = weatherNoise2Periodic(domain * 0.5 + float2(-7.3, 11.9 - saltOffset), params.warpPeriod) - 0.5;
    warped = domain + float2(wx, wy) * 1.15;
}

/**
 * Unified cloud density evaluator for both the low deck (cumulus/stratus/cumulonimbus billows
 * plus Worley lobes) and the high deck (stretched cirrus/altostratus/anvil fibres). Sharing the
 * domain warp, base/top envelope, FBM shape/cluster queries, and detail noise keeps SPIR-V compact
 * while preserving deck-specific parameters and style blends.
 */
[noinline]
float weatherCloudDensityPrepared(float3 p, WeatherCloudParams params, bool detail, bool cheap) {
    if (!params.valid) {
        return 0.0;
    }
    float envelopeH = (p.y - params.baseY) / params.thickness;
    if (envelopeH <= -0.02 || envelopeH >= 1.02) {
        return 0.0;
    }

    float2 domain = weatherCloudDomainFromParams(p, params);
    float2 warped;
    weatherCloudDomainWarpPrepared(domain, params, warped);

    float2 envBaseOffset = params.high ? float2(-4.7, 7.3) : float2(7.7, 3.1);
    float env0 = weatherNoise2Periodic(warped * 0.25 + envBaseOffset, params.basePeriod);
    float env1 = saturate(1.0 - env0 * 0.65 + 0.15);
    float baseOffset = params.baseOffsetConst + params.baseOffsetAmp * env0;
    float topOffset = params.topOffsetConst + params.topOffsetAmp * env1;
    float baseY = params.baseY + params.thickness * baseOffset;
    float topY = params.baseY + params.thickness * topOffset;
    if (topY <= baseY + 1.0e-3) {
        topY = baseY + params.thickness * params.topMinOffset;
    }
    float h = (p.y - baseY) / (topY - baseY);
    if (h <= 0.0 || h >= 1.0) {
        return 0.0;
    }

    int octaves = cheap ? 2 : 3;
    float2 clusterOffset = params.high ? float2(-8.3, 3.9) : float2(5.1, 9.7);
    float cluster = weatherFbm2PeriodicOctaves(
            domain * 0.25 + clusterOffset, params.clusterPeriod, octaves);
    float threshold = 1.0 - params.coverage;
    if (!params.high) {
        threshold -= params.thresholdStratus
                + params.thresholdCumulonimbus * smoothstep(0.56, 0.92, h);
    }
    // Exact upper bound: 3D FBM shape is in [0, 1], so skip it whenever cluster alone proves zero density.
    if (params.mapShapeWeight + cluster * params.mapClusterWeight <= threshold - params.bodyEdge0) {
        return 0.0;
    }
    float2 shapeXZ = params.high
            ? float2(warped.x * params.fibreX, warped.y * params.fibreZ)
            : warped;
    int shapePeriodX = params.high ? params.fibrePeriodX : params.period;
    int shapePeriodZ = params.high ? params.fibrePeriodZ : params.period;
    float shapeZOffset = params.high ? 4.7 : 1.3;
    int shapeSalt = params.high ? 47 : 17;
    float shape = weatherFbm3PeriodicOctaves(
            float3(shapeXZ, h * params.verticalFrequency + shapeZOffset + params.shapeEvolution),
            shapePeriodX, shapePeriodZ, shapeSalt, octaves);
    float weatherMap = shape * params.mapShapeWeight + cluster * params.mapClusterWeight;
    float body = smoothstep(threshold - params.bodyEdge0, threshold + params.bodyEdge1, weatherMap);
    if (body <= 0.0) {
        return 0.0;
    }

    float vertical = smoothstep(0.0, params.verticalEdge0, h)
            * (1.0 - smoothstep(params.verticalEdge1, 1.0, h));
    if (vertical <= 0.0) {
        return 0.0;
    }
    float detailNoise = 0.5;
    if (detail) {
        float3 detailPos = params.high
                ? float3(shapeXZ * 3.0, h * 5.5 + 2.7)
                : float3(warped * 3.0, h * params.billowFrequency + 7.1);
        int detailSalt = params.high ? 89 : 41;
        detailNoise = weatherNoise3Periodic(detailPos, shapePeriodX * 3, shapePeriodZ * 3, detailSalt);
    }
    if (params.high) {
        float fibreShape = params.fibreFallback;
        if (detail) {
            float filament = 1.0 - abs(2.0 * detailNoise - 1.0);
            fibreShape = params.fibreConst + params.fibreAmp * filament;
        }
        return saturate(body * vertical * fibreShape * params.densityScale);
    }

    float billow = detail ? saturate(0.5 + (detailNoise - 0.5) * params.billowContrast) : 0.5;
    float worleyDetail = 0.5;
    float cavity = 0.0;
    if (detail) {
        float topMask = smoothstep(params.worleyTopEdge0, params.worleyTopEdge1, h);
        float edgeMask = 1.0 - smoothstep(0.25, 0.78, body);
        float detailMask = max(topMask, edgeMask) * params.worleyStrength;
        if (detailMask > 0.02) {
            int worleyOctaves = cheap ? 1 : 2;
            float worley = weatherWorleyFbmPeriodicOctaves(
                    warped * 2.0 + float2(11.3, -7.9), params.period * 2, 73, worleyOctaves);
            worleyDetail = lerp(0.5, worley, detailMask);
            cavity = (1.0 - worley) * detailMask;
        }
    }
    float detailBody = params.detailBody0 + params.detailBody1 * billow
            + params.detailBody2 * worleyDetail;
    float densityValue = body * vertical * detailBody - cavity * params.cavityWeight;
    return saturate(max(densityValue, 0.0) * params.densityScale);
}

public float weatherLowCloudDensity(float3 p, WorldPush push, bool detail) {
    return weatherCloudDensityPrepared(p, weatherMakeCloudParams(push, false), detail, false);
}

public float weatherHighCloudDensity(float3 p, WorldPush push, bool detail) {
    return weatherCloudDensityPrepared(p, weatherMakeCloudParams(push, true), detail, false);
}

float weatherCloudDensity(float3 p, WorldPush push, bool high, bool detail) {
    return weatherCloudDensityPrepared(p, weatherMakeCloudParams(push, high), detail, false);
}

/** Ray/slab interval for one deck; t0/t1 are clamped to the supplied valid segment. */
bool weatherDeckInterval(float3 ro, float3 rd, float baseY, float thickness,
                         float tMin, float tMax, out float t0, out float t1) {
    t0 = 0.0;
    t1 = 0.0;
    if (thickness <= 0.0) {
        return false;
    }
    float topY = baseY + thickness;
    float y0 = ro.y - baseY;
    float y1 = ro.y - topY;
    if (abs(rd.y) < 1.0e-5) {
        if (y0 >= 0.0 && y1 <= 0.0) {
            t0 = tMin;
            t1 = tMax;
            return t1 > t0;
        }
        return false;
    }

    float a = -y0 / rd.y;
    float b = -y1 / rd.y;
    t0 = max(min(a, b), tMin);
    t1 = min(max(a, b), tMax);
    return t1 > t0;
}

bool weatherDeckInterval(float3 ro, float3 rd, WorldPush push, bool high,
                         float tMin, float tMax, out float t0, out float t1) {
    if (high) {
        if (!weatherHighCloudsEnabled(push)) {
            t0 = 0.0;
            t1 = 0.0;
            return false;
        }
        return weatherDeckInterval(ro, rd, weatherHighCloudBaseY(push),
                push.weatherHighClouds.w, tMin, tMax, t0, t1);
    }
    if (!weatherLowCloudsEnabled(push)) {
        t0 = 0.0;
        t1 = 0.0;
        return false;
    }
    return weatherDeckInterval(ro, rd, weatherLowCloudBaseY(push),
            push.weatherClouds.w, tMin, tMax, t0, t1);
}

/**
 * Effective light-march sample budget for the frame. The configured count is scaled by the cloud
 * quality tier packed in weatherFogExtra.w: Low halves it (minimum 1), Medium uses it unchanged,
 * and High doubles it up to WEATHER_CLOUD_LIGHT_MAX_STEPS. The fast-high cloud path caps High
 * growth at 1.5x so the transmittance map and reduced local steps cover the rest of the budget.
 * Zero keeps the broad CPU shadow path.
 */
public int weatherCloudLightBudget(WorldPush push) {
    int base = clamp(int(push.weatherAnchor.w), 0, WEATHER_CLOUD_LIGHT_MAX_STEPS);
    if (base <= 0) {
        return 0;
    }
    int quality = clamp(int(push.weatherFogExtra.w), 0, 2);
    if (quality == 0) {
        return max(1, base / 2);
    }
    if (quality == 2) {
        if (weatherCloudFastHigh(push)) {
            return min(WEATHER_CLOUD_LIGHT_MAX_STEPS, max(base, (base * 3 + 1) / 2));
        }
        return min(WEATHER_CLOUD_LIGHT_MAX_STEPS, base * 2);
    }
    return base;
}

/**
 * Split the shared light budget across both decks so the lower deck receives roughly two thirds
 * of the samples and the thin upper deck keeps at least one. The total sample count stays at the
 * budget instead of spending half on each deck.
 */
void weatherDeckLightSteps(WorldPush push, int budget, out int lowSteps, out int highSteps) {
    lowSteps = 0;
    highSteps = 0;
    if (budget <= 0) {
        return;
    }
    bool lowOn = weatherLowCloudsEnabled(push);
    bool highOn = weatherHighCloudsEnabled(push);
    if (lowOn && highOn) {
        if (budget <= 1) {
            lowSteps = 1;
            return;
        }
        int low = (budget * 2 + 1) / 3;
        low = max(low, min(2, budget - 1));
        low = min(low, budget - 1);
        lowSteps = low;
        highSteps = budget - low;
    } else if (lowOn) {
        lowSteps = budget;
    } else if (highOn) {
        highSteps = budget;
    }
}

/** Optical depth through one prepared deck from a point toward the dominant celestial light. */
[noinline]
float weatherDeckLightTransmittancePrepared(float3 p, float3 lightDir, uint frameIndex,
                                            WeatherCloudParams params, int lightSteps, bool high,
                                            bool cheap, int budget, uint2 jitterPixel) {
    if (!params.valid || budget <= 0 || lightSteps <= 0) {
        return 1.0;
    }
    float t0;
    float t1;
    if (!weatherDeckInterval(p, lightDir, params.baseY, params.thickness, 0.0, 10000.0, t0, t1)) {
        return 1.0;
    }
    int steps = clamp(lightSteps, 1, min(budget, WEATHER_CLOUD_LIGHT_MAX_STEPS));
    float dt = max(t1 - t0, 0.0) / float(steps);
    if (dt <= 0.0) {
        return 1.0;
    }

    float jitter = weatherBlueNoiseJitter(jitterPixel, frameIndex, high ? 0xA7u : 0x5Bu);
    float opticalDepth = 0.0;
    float extinction = high ? WEATHER_HIGH_CLOUD_EXTINCTION : WEATHER_LOW_CLOUD_EXTINCTION;
    float3 lp = p + lightDir * (t0 + jitter * dt);
    float3 step = lightDir * dt;
    [loop]
    for (int i = 0; i < steps; i++) {
        opticalDepth += weatherCloudDensityPrepared(lp, params, false, cheap) * dt;
        if (cheap && opticalDepth * extinction > 12.0) {
            break;
        }
        lp += step;
    }
    return exp(-min(opticalDepth * extinction, 60.0));
}

/** Optical depth through one deck from a point toward the dominant celestial light. */
float weatherDeckLightTransmittanceAt(float3 p, float3 lightDir, WorldPush push,
                                      int lightSteps, bool high, uint2 jitterPixel) {
    WeatherCloudParams params = weatherMakeCloudParams(push, high);
    return weatherDeckLightTransmittancePrepared(p, lightDir, push.frameIndex, params, lightSteps, high,
            weatherCloudFastHigh(push), weatherCloudLightBudget(push), jitterPixel);
}

float weatherDeckLightTransmittance(float3 p, float3 lightDir, WorldPush push,
                                    int lightSteps, bool high) {
    return weatherDeckLightTransmittanceAt(p, lightDir, push, lightSteps, high,
            DispatchRaysIndex().xy);
}

float weatherCloudLightTransmittancePrepared(float3 p, float3 lightDir, uint frameIndex,
                                             float broadTransmittance,
                                             WeatherCloudParams lowParams,
                                             WeatherCloudParams highParams, int lowSteps,
                                             int highSteps, int budget, bool cheap,
                                             uint2 jitterPixel) {
    if (budget <= 0) {
        return broadTransmittance;
    }
    float transmittance = 1.0;
    [loop]
    for (int d = 0; d < 2; ++d) {
        bool isHigh = (d == 1);
        transmittance *= weatherDeckLightTransmittancePrepared(p, lightDir, frameIndex,
                isHigh ? highParams : lowParams, isHigh ? highSteps : lowSteps,
                isHigh, cheap, budget, jitterPixel);
    }
    return saturate(transmittance);
}

float weatherCloudLightTransmittanceAt(float3 p, float3 lightDir, WorldPush push,
                                       uint2 jitterPixel) {
    int budget = weatherCloudLightBudget(push);
    if (budget <= 0) {
        return weatherBroadCloudTransmittance(push);
    }
    int lowSteps;
    int highSteps;
    weatherDeckLightSteps(push, budget, lowSteps, highSteps);
    WeatherCloudParams lowParams = weatherMakeCloudParams(push, false);
    WeatherCloudParams highParams = weatherMakeCloudParams(push, true);
    return weatherCloudLightTransmittancePrepared(p, lightDir, push.frameIndex,
            weatherBroadCloudTransmittance(push), lowParams, highParams,
            lowSteps, highSteps, budget, weatherCloudFastHigh(push), jitterPixel);
}

[noinline]
float weatherCloudLightTransmittanceAddr(float3 p, float3 lightDir, uint64_t worldPushAddr,
                                         uint2 jitterPixel) {
    WorldPush push = ConstPtr<WorldPush>(worldPushAddr)[0];
    return weatherCloudLightTransmittanceAt(p, lightDir, push, jitterPixel);
}

public float weatherCloudLightTransmittance(float3 p, float3 lightDir, WorldPush push) {
    return weatherCloudLightTransmittanceAt(p, lightDir, push, DispatchRaysIndex().xy);
}

/**
 * The CPU's broad cloud transmittance carries the configured shadow strength. The deck optical depth
 * below uses the same coverage/density/thickness shape as the density field; inverting the broad
 * opacity recovers that strength. The local march then supplies spatial detail without attenuating
 * direct light twice.
 */
float weatherBroadShadowStrength(WorldPush push) {
    float lowDepth = saturate(push.weatherClouds.x) * saturate(push.weatherClouds.y)
            * max(push.weatherClouds.w, 0.0) * 0.05;
    float highDepth = saturate(push.weatherHighClouds.x) * saturate(push.weatherHighClouds.y)
            * max(push.weatherHighClouds.w, 0.0) * 0.05;
    float deckOpticalDepth = lowDepth + highDepth;
    if (deckOpticalDepth <= 1.0e-5) {
        return 0.0;
    }
    float broadTransmittance = max(saturate(push.weatherLight.x), 1.0e-4);
    float broadOpacity = 1.0 - exp(-deckOpticalDepth);
    return broadOpacity <= 1.0e-5
            ? 0.0
            : clamp((1.0 - broadTransmittance) / broadOpacity, 0.0, 1.0);
}

public float weatherBroadCloudTransmittance(WorldPush push) {
    // The CPU folds both decks into this single global transmittance; applying the high deck again
    // here would darken the broad-shadow path twice.
    return saturate(push.weatherLight.x);
}

/** Radius in blocks of the per-frame top-down cloud transmittance map, centered on the camera. */
public static const float WEATHER_CLOUD_MAP_RADIUS = 512.0;

// Low tier bakes a 128x128 map; Medium and High bake 256x256. The map stores deck transmittances
// from weatherCloudMapReferenceY along the dominant light direction: r = low deck, g = high deck,
// b = combined low * high, a = 1.
public int weatherCloudMapResolution(WorldPush push) {
    return weatherCloudMapQuality(push) <= 0 ? 128 : 256;
}

public float weatherCloudMapReferenceY(WorldPush push) {
    bool any = false;
    float refY = push.camOffset.y;
    if (weatherLowCloudsEnabled(push)) {
        refY = weatherLowCloudBaseY(push) - 4.0;
        any = true;
    }
    if (weatherHighCloudsEnabled(push)) {
        float highY = weatherHighCloudBaseY(push) - 4.0;
        refY = any ? min(refY, highY) : highY;
    }
    return refY;
}

// Texel-snapped map center in the 4096-block cloud domain so moving the camera does not slide the
// low-resolution cloud transmittance grid sub-texel per frame and shimmer baked cloud shadows.
public float2 weatherCloudMapCenterDomain(WorldPush push) {
    int resolution = weatherCloudMapResolution(push);
    float texel = (2.0 * WEATHER_CLOUD_MAP_RADIUS) / float(resolution);
    float2 raw = weatherCloudDomainXZ(push.camOffset, push);
    return floor(raw / texel) * texel;
}

// Inverse of weatherCloudDomainXZ's rebase/advection offset: a rebased point whose cloud domain
// XZ equals domainXZ (up to the exact 4096-block periodic wrap).
public float3 weatherCloudPointFromDomainXZ(float2 domainXZ, float y, WorldPush push) {
    float2 pXZ = domainXZ - weatherRebaseOriginXZ(push) + push.weatherAdvection.xy;
    return float3(pXZ.x, y, pXZ.y);
}

bool weatherCloudMapUv(float2 domainXZ, WorldPush push, out float2 uv) {
    int resolution = weatherCloudMapResolution(push);
    float2 delta = domainXZ - weatherCloudMapCenterDomain(push);
    delta -= round(delta * (1.0 / WEATHER_WORLD_PERIOD_BLOCKS)) * WEATHER_WORLD_PERIOD_BLOCKS;
    float limit = WEATHER_CLOUD_MAP_RADIUS - 2.0 * WEATHER_CLOUD_MAP_RADIUS / float(resolution);
    if (abs(delta.x) > limit || abs(delta.y) > limit) {
        uv = float2(0.5);
        return false;
    }
    uv = delta * (0.5 / WEATHER_CLOUD_MAP_RADIUS) + 0.5;
    return true;
}

public float3 weatherCloudMapSampleRefPoint(Sampler2D cloudTransmittanceMap, float3 refPoint,
                                            WorldPush push, out bool valid) {
    float2 uv;
    valid = weatherCloudMapUv(weatherCloudDomainXZ(refPoint, push), push, uv);
    if (!valid) {
        return float3(1.0);
    }
    return saturate(cloudTransmittanceMap.SampleLevel(uv, 0.0).rgb);
}

// Prepared map sampling terms: reference height, camera-centered domain offset, light-line slope,
// and texel limits are constant for a frame and light direction, so cloud self-shadowing samples
// pay only a few FMAs plus one bilinear lookup per cloud step.
public struct WeatherCloudMapParams {
    bool active;
    float refY;
    float2 centerDomain;
    float2 domainOffset;
    float2 lightSlopeXZ;
    float invLightY;
    float invRadius;
    float limit;
};

WeatherCloudMapParams weatherMakeCloudMapParams(WorldPush push, float3 lightDir) {
    WeatherCloudMapParams m;
    m.active = weatherCloudMapActive(push) && weatherCloudLightBudget(push) > 0
            && lightDir.y > 1.0e-3;
    int resolution = weatherCloudMapResolution(push);
    m.refY = weatherCloudMapReferenceY(push);
    m.centerDomain = weatherCloudMapCenterDomain(push);
    m.domainOffset = weatherRebaseOriginXZ(push) - push.weatherAdvection.xy;
    m.invLightY = 1.0 / max(lightDir.y, 1.0e-4);
    m.lightSlopeXZ = lightDir.xz * m.invLightY;
    m.invRadius = 0.5 / WEATHER_CLOUD_MAP_RADIUS;
    m.limit = WEATHER_CLOUD_MAP_RADIUS - 2.0 * WEATHER_CLOUD_MAP_RADIUS / float(resolution);
    return m;
}

float3 weatherCloudMapQueryPreparedWeighted(Sampler2D cloudTransmittanceMap, float3 p,
                                            WeatherCloudMapParams map, out float mapWeight) {
    mapWeight = 0.0;
    if (!map.active) {
        return float3(1.0);
    }
    float2 refDomain = p.xz + map.domainOffset + map.lightSlopeXZ * (map.refY - p.y);
    float2 delta = refDomain - map.centerDomain;
    delta -= round(delta * (1.0 / WEATHER_WORLD_PERIOD_BLOCKS)) * WEATHER_WORLD_PERIOD_BLOCKS;
    float maxDelta = max(abs(delta.x), abs(delta.y));
    if (maxDelta > map.limit) {
        return float3(1.0);
    }
    float2 uv = delta * map.invRadius + 0.5;
    mapWeight = 1.0 - smoothstep(map.limit * 0.85, map.limit, maxDelta);
    return saturate(cloudTransmittanceMap.SampleLevel(uv, 0.0).rgb);
}

float3 weatherCloudMapQueryPrepared(Sampler2D cloudTransmittanceMap, float3 p,
                                    WeatherCloudMapParams map, out bool valid) {
    float mapWeight;
    float3 mapT = weatherCloudMapQueryPreparedWeighted(cloudTransmittanceMap, p, map, mapWeight);
    valid = mapWeight > 0.0;
    return mapT;
}

float3 weatherCloudMapShadowQueryPrepared(Sampler2D cloudTransmittanceMap, float3 p,
                                          WeatherCloudMapParams map, out bool valid) {
    valid = false;
    if (p.y > map.refY + 4.0) {
        return float3(1.0);
    }
    return weatherCloudMapQueryPrepared(cloudTransmittanceMap, p, map, valid);
}

// Evaluates combined cloud transmittance above `p` from the top-down map with smooth radial edge
// fade and vertical extrapolation through the low/high cloud slabs so peaks and high fog above
// `lowBase` keep continuous cloud shadowing up to the top of the highest enabled deck.
float weatherCloudMapShadowTransmittanceWeighted(Sampler2D cloudTransmittanceMap, float3 p,
                                                 float3 lightDir, WorldPush push,
                                                 out float mapWeight) {
    mapWeight = 0.0;
    WeatherCloudMapParams map = weatherMakeCloudMapParams(push, lightDir);
    if (!map.active) {
        return 1.0;
    }
    bool lowEnabled = weatherLowCloudsEnabled(push);
    bool highEnabled = weatherHighCloudsEnabled(push);
    float lowBase = weatherLowCloudBaseY(push);
    float lowThick = max(push.weatherClouds.w, 1.0);
    float lowTop = lowBase + lowThick;
    float highBase = weatherHighCloudBaseY(push);
    float highThick = max(push.weatherHighClouds.w, 1.0);
    float highTop = highBase + highThick;
    float maxTop = highEnabled ? max(lowEnabled ? lowTop : highTop, highTop) : lowTop;
    if (p.y >= maxTop) {
        mapWeight = 1.0;
        return 1.0;
    }
    float3 mapT = weatherCloudMapQueryPreparedWeighted(cloudTransmittanceMap, p, map, mapWeight);
    if (mapWeight <= 0.0) {
        return 1.0;
    }
    if (p.y <= map.refY + 4.0) {
        return mapT.b;
    }
    float lowFrac = lowEnabled ? saturate((lowTop - p.y) / lowThick) : 0.0;
    float highFrac = highEnabled ? saturate((highTop - p.y) / highThick) : 0.0;
    float tLow = lowFrac > 0.0 ? pow(max(mapT.r, 1.0e-3), lowFrac) : 1.0;
    float tHigh = highFrac > 0.0 ? pow(max(mapT.g, 1.0e-3), highFrac) : 1.0;
    return saturate(tLow * tHigh);
}

// Query the top-down map along the light line through p. The line crosses the map reference
// height at refPoint, where the stored deck transmittances are evaluated. Requires the local light
// march path (weatherCloudLightBudget > 0) and a light direction above the horizon.
public float3 weatherCloudMapQuery(Sampler2D cloudTransmittanceMap, float3 p, float3 lightDir,
                                   WorldPush push, out bool valid) {
    WeatherCloudMapParams map = weatherMakeCloudMapParams(push, lightDir);
    return weatherCloudMapQueryPrepared(cloudTransmittanceMap, p, map, valid);
}

// Shadow query variant for terrain, fog, and shaft receivers: the map's combined transmittance is
// only valid for points at or below the lowest enabled cloud base, because the map marches upward
// from the reference height below that base. Points above the lowest deck fall back to the local
// light march so a cloud layer below a high receiver cannot shadow it.
public float3 weatherCloudMapShadowQuery(Sampler2D cloudTransmittanceMap, float3 p, float3 lightDir,
                                         WorldPush push, out bool valid) {
    WeatherCloudMapParams map = weatherMakeCloudMapParams(push, lightDir);
    return weatherCloudMapShadowQueryPrepared(cloudTransmittanceMap, p, map, valid);
}

// Cloud shadow transmittance at p for terrain, fog sun lighting, and shafts: blends the map's
// combined transmittance smoothly into the broad transmittance fallback across the map boundary
// and when the light is near/below the horizon, matching weatherCelestialTransmittance.
public float weatherCloudShadowTransmittanceAt(Sampler2D cloudTransmittanceMap, float3 p,
                                               float3 lightDir, WorldPush push) {
    if (!weatherCloudsEnabled(push)) {
        return 1.0;
    }
    float shadowStrength = weatherBroadShadowStrength(push);
    float broadShadow = 1.0 - (1.0 - weatherBroadCloudTransmittance(push)) * shadowStrength;
    if (!weatherCloudMapActive(push) || lightDir.y <= 1.0e-3) {
        return broadShadow;
    }
    float mapWeight;
    float mapTrans = weatherCloudMapShadowTransmittanceWeighted(cloudTransmittanceMap, p, lightDir,
            push, mapWeight);
    float mapShadow = 1.0 - (1.0 - mapTrans) * shadowStrength;
    return lerp(broadShadow, mapShadow, mapWeight);
}

// Bake-side deck optical depth march for the transmittance map. Midpoint sampling instead of
// screen-space blue noise keeps the map temporally stable and independent of dispatch index.
public float weatherCloudMapDeckTransmittancePrepared(float3 p, float3 lightDir, WorldPush push,
                                                      WeatherCloudParams params, bool high,
                                                      int quality) {
    if (!params.valid) {
        return 1.0;
    }
    float t0;
    float t1;
    if (!weatherDeckInterval(p, lightDir, params.baseY, params.thickness, 0.0, 10000.0, t0, t1)) {
        return 1.0;
    }
    int steps = quality <= 0 ? 4 : (quality == 1 ? 8 : 12);
    float dt = max(t1 - t0, 0.0) / float(steps);
    if (dt <= 0.0) {
        return 1.0;
    }
    // The map is a low-resolution top-down approximation; two-octave noise keeps the bake cheap
    // regardless of the fast-high toggle.
    bool cheap = true;
    float opticalDepth = 0.0;
    float extinction = high ? WEATHER_HIGH_CLOUD_EXTINCTION : WEATHER_LOW_CLOUD_EXTINCTION;
    float3 lp = p + lightDir * (t0 + 0.5 * dt);
    float3 step = lightDir * dt;
    [loop]
    for (int i = 0; i < steps; i++) {
        opticalDepth += weatherCloudDensityPrepared(lp, params, false, cheap) * dt;
        if (cheap && opticalDepth * extinction > 12.0) {
            break;
        }
        lp += step;
    }
    return exp(-min(opticalDepth * extinction, 60.0));
}

public float weatherCloudMapDeckTransmittance(float3 p, float3 lightDir, WorldPush push, bool high,
                                              int quality) {
    return weatherCloudMapDeckTransmittancePrepared(p, lightDir, push,
            weatherMakeCloudParams(push, high), high, quality);
}

/**
 * Celestial visibility at a terrain, particle, or SSS vertex. Storm attenuation applies even when the
 * volumetric cloud switches are off, so rain and thunder cannot leave full sunny illumination behind.
 * A zero quality-scaled light-step budget uses the CPU's broad cloud transmittance instead of
 * marching; otherwise the cloud transmittance map (when active and in range) or the local spatial
 * march is modulated by the configured shadow strength without applying the broad transmittance a
 * second time.
 */
public float weatherCelestialTransmittance(float3 p, float3 lightDir, WorldPush push,
                                           uint64_t worldPushAddr,
                                           Sampler2D cloudTransmittanceMap) {
    float stormTransmittance = weatherStormSunScale(push);
    if (!weatherCloudsEnabled(push)) {
        return stormTransmittance;
    }
    int lightSteps = weatherCloudLightBudget(push);
    float cloudTransmittance;
    if (lightSteps <= 0) {
        cloudTransmittance = weatherBroadCloudTransmittance(push);
    } else {
        float localTransmittance;
        if (weatherCloudMapActive(push)) {
            float mapWeight;
            float mapTrans = weatherCloudMapShadowTransmittanceWeighted(cloudTransmittanceMap, p,
                    lightDir, push, mapWeight);
            float broadFallback = weatherBroadCloudTransmittance(push);
            localTransmittance = lerp(broadFallback, mapTrans, mapWeight);
        } else {
            localTransmittance = weatherCloudLightTransmittanceAddr(p, lightDir, worldPushAddr,
                    DispatchRaysIndex().xy);
        }
        float effectiveShadowStrength = lerp(weatherBroadShadowStrength(push), 1.0,
                smoothstep(0.10, 0.60, weatherStormAmount(push)));
        cloudTransmittance = 1.0
                - (1.0 - localTransmittance) * effectiveShadowStrength;
    }
    return saturate(cloudTransmittance * stormTransmittance);
}

float3 weatherCloudAmbient(WorldPush push, SkyState state, float3 dir, Sampler2D skyViewLut) {
    float3 zenith = weatherSkyAmbient(skyViewLut, float3(0.0, 1.0, 0.0), state, push);
    float3 view = weatherSkyAmbient(skyViewLut, dir, state, push);
    float3 ground = weatherSkyAmbient(skyViewLut, float3(0.0, -1.0, 0.0), state, push);
    float3 ambient = zenith * 0.58 + view * 0.27 + ground * 0.15;
    float storm = weatherStormAmount(push);
    ambient *= weatherStormSkyScale(push);
    ambient *= lerp(1.0, 0.85, storm);
    float snow = weatherSnowAmount(push);
    return clamp(ambient * lerp(float3(1.0), float3(0.94, 0.98, 1.06), snow * 0.60),
            float3(0.0), float3(65504.0));
}

// Per-ray cloud shading terms hoisted out of the per-sample source loop. Phase, silver-lining
// forward lobe, storm/snow tints, deck height bounds, and lightning direction are constant along a
// ray and deck, so evaluating them once per deck march removes repeated pow/smoothstep work.
struct WeatherCloudShadingParams {
    float3 ambient;
    float3 illuminance;
    float3 lightDir;
    float phaseDirect;
    float forward8;
    float stormSun;
    float stormMul;
    float3 stormTintMul;
    float3 snowTintMul;
    float ambientScale;
    float deckBaseY;
    float deckThickness;
    bool flashActive;
    float3 flashIlluminance;
    float flashPhaseDirect;
    float flashQualityGain;
    WeatherCloudMapParams map;
    bool fastHigh;
    int budget;
    int lowSteps;
    int highSteps;
    uint frameIndex;
    float broadTransmittance;
};

WeatherCloudShadingParams weatherMakeCloudShading(WorldPush push, CelestialLight light, float3 rd,
                                                  float3 ambient, bool high) {
    WeatherCloudShadingParams s;
    s.ambient = ambient;
    s.illuminance = light.illuminance;
    s.lightDir = light.dir;
    float cosTheta = dot(rd, light.dir);
    s.phaseDirect = weatherCloudPhase(cosTheta) * 0.34 + 0.040;
    s.forward8 = pow(saturate(cosTheta), 8.0);
    s.stormSun = weatherStormSunScale(push);
    float storm = weatherStormAmount(push);
    float snow = weatherSnowAmount(push);
    s.stormMul = lerp(1.0, 0.72, storm * 0.55);
    s.stormTintMul = lerp(float3(1.0), float3(0.72, 0.78, 0.88), storm * 0.55);
    s.snowTintMul = lerp(float3(1.0), float3(0.93, 0.98, 1.07), snow * 0.55);
    s.ambientScale = high ? 0.60 : 0.72;
    s.deckBaseY = high ? weatherHighCloudBaseY(push) : weatherLowCloudBaseY(push);
    s.deckThickness = max(high ? push.weatherHighClouds.w : push.weatherClouds.w, 1.0e-3);
    s.flashActive = weatherLightningActive(push);
    s.flashIlluminance = float3(0.0);
    s.flashPhaseDirect = 0.0;
    s.flashQualityGain = 1.0;
    if (s.flashActive) {
        float3 flashDir = weatherLightningDirection(push);
        float flashCos = saturate(dot(rd, flashDir));
        float flashPhase = 0.30 + 0.70 * pow(flashCos, 4.0) + 0.25 * flashCos;
        s.flashIlluminance = weatherLightningIlluminance(push);
        s.flashPhaseDirect = flashPhase * 0.34 + 0.04;
        s.flashQualityGain = weatherLightningQuality(push) >= 2 ? 1.25 : 1.0;
    }
    s.map = weatherMakeCloudMapParams(push, light.dir);
    s.fastHigh = weatherCloudFastHigh(push);
    s.budget = weatherCloudLightBudget(push);
    s.lowSteps = 0;
    s.highSteps = 0;
    weatherDeckLightSteps(push, s.budget, s.lowSteps, s.highSteps);
    s.frameIndex = push.frameIndex;
    s.broadTransmittance = weatherBroadCloudTransmittance(push);
    return s;
}

float3 weatherCloudSourcePrepared(float3 p, float density, bool high,
                                  WeatherCloudShadingParams shading,
                                  WeatherCloudParams lowParams, WeatherCloudParams highParams,
                                  Sampler2D cloudTransmittanceMap, uint2 jitterPixel) {
    float slabH = saturate((p.y - shading.deckBaseY) / shading.deckThickness);
    float lightT;
    float ambientVisibility = 1.0;
    if (shading.budget <= 0) {
        lightT = shading.broadTransmittance;
    } else {
        if (shading.map.active) {
            float mapWeight = 0.0;
            float3 mapT = weatherCloudMapQueryPreparedWeighted(cloudTransmittanceMap, p,
                    shading.map, mapWeight);
            float broadAmb = lerp(0.86, 1.0, saturate(shading.broadTransmittance));
            float broadLightT;
            if (high) {
                broadLightT = saturate(lerp(shading.broadTransmittance, 1.0, slabH * 0.65));
            } else {
                float colT = pow(max(shading.broadTransmittance, 1.0e-3),
                        max(1.0 - slabH * 0.85, 0.08));
                float localSelf = exp(-min(density * 1.35 * (1.0 - slabH * 0.7), 6.0));
                broadLightT = saturate(lerp(colT, colT * localSelf, 0.35));
            }
            if (mapWeight > 0.0) {
                float mapAmb = lerp(0.86, 1.0, saturate(mapT.b));
                float mapLightT;
                if (high) {
                    mapLightT = saturate(lerp(mapT.g, 1.0, slabH * 0.65));
                } else {
                    float colT = pow(max(mapT.r, 1.0e-3), max(1.0 - slabH * 0.85, 0.08));
                    float localSelf = exp(-min(density * 1.35 * (1.0 - slabH * 0.7), 6.0));
                    mapLightT = saturate(mapT.g * lerp(colT, colT * localSelf, 0.35));
                }
                ambientVisibility = lerp(broadAmb, mapAmb, mapWeight);
                lightT = lerp(broadLightT, mapLightT, mapWeight);
            } else {
                ambientVisibility = broadAmb;
                lightT = broadLightT;
            }
        } else {
            int startDeck = high ? 1 : 0;
            int endDeck = high ? 1 : 1;
            float accumT = 1.0;
            [loop]
            for (int d = startDeck; d <= endDeck; ++d) {
                bool isHigh = (d == 1);
                int baseSteps = isHigh ? shading.highSteps : shading.lowSteps;
                int steps = min(baseSteps, isHigh ? 1 : 2);
                accumT *= weatherDeckLightTransmittancePrepared(p, shading.lightDir,
                        shading.frameIndex, isHigh ? highParams : lowParams, steps,
                        isHigh, true, shading.budget, jitterPixel);
            }
            lightT = saturate(accumT);
        }
    }
    float multipleScatter = weatherMultipleScatterTransmittance(lightT);
    float3 direct = shading.illuminance * (shading.phaseDirect * multipleScatter * shading.stormSun);

    // Thin cloud edges facing the light pick up an extra forward silver-lining glow. The term is
    // gated by density so only low-opacity rims brighten, and scales with the self-shadowed light
    // transmittance so occluded edges do not glow through the deck.
    float thinEdge = 1.0 - smoothstep(0.08, 0.62, max(density, 0.0));
    float silverRim = shading.forward8 * thinEdge;
    float silver = silverRim * multipleScatter * (0.45 + 0.55 * lightT);
    float3 silverGlow = shading.illuminance * (silver * 0.60 * shading.stormSun);

    float powder = 1.0 - exp(-2.5 * max(density, 0.0));

    // Height fraction within the deck slab drives a cooler, darker base and a brighter top. The
    // ambient gradient carries the bulk of the shading; direct light gets a milder gradient and a
    // slight multiple-scatter lift near the top so cloud tops read as sunlit volumes.
    float bottomLayer = smoothstep(0.0, 0.85, slabH);
    float ambientHeight = lerp(0.72, 1.32, bottomLayer);
    float3 coolBaseTint = lerp(float3(0.78, 0.86, 1.00), float3(1.0), bottomLayer);
    float directHeight = lerp(0.90, 1.10, bottomLayer);
    float heightScatter = lerp(0.92, 1.06, bottomLayer);

    float3 cloudAmbient = shading.ambient * shading.ambientScale
            * ambientHeight * coolBaseTint * ambientVisibility;
    float3 cloudDirect = direct * (0.55 + 0.45 * powder) * directHeight;
    silverGlow *= directHeight;
    float3 flashDirect = float3(0.0);
    if (shading.flashActive) {
        float flashBase = lerp(1.45, 0.65, bottomLayer);
        float flashT = weatherMultipleScatterTransmittance(saturate(1.0 - 0.55 * slabH));
        flashDirect = shading.flashIlluminance
                * (shading.flashPhaseDirect * flashT * flashBase * shading.flashQualityGain
                        * (0.65 + 0.35 * powder));
    }
    float3 color = (cloudDirect + silverGlow) * heightScatter + cloudAmbient;
    color *= shading.stormMul;
    color *= shading.stormTintMul;
    color *= shading.snowTintMul;
    color += flashDirect;
    return min(max(color, float3(0.0)), float3(HALF_MAX));
}

float3 weatherCloudSource(float3 p, float3 rd, float density, bool high, WorldPush push,
                          CelestialLight light, float3 ambient,
                          Sampler2D cloudTransmittanceMap, uint2 jitterPixel) {
    WeatherCloudShadingParams shading = weatherMakeCloudShading(push, light, rd, ambient, high);
    WeatherCloudParams lowParams = weatherMakeCloudParams(push, false);
    WeatherCloudParams highParams = weatherMakeCloudParams(push, true);
    return weatherCloudSourcePrepared(p, density, high, shading, lowParams, highParams,
            cloudTransmittanceMap, jitterPixel);
}

int weatherDeckSteps(WorldPush push, bool high, float rayConeSpread, float span) {
    int total = clamp(int(push.weatherAnchor.z), 1, WEATHER_CLOUD_MAX_STEPS);
    // Near-horizontal rays traverse long spans inside one slab; raise the shared budget up to a
    // bounded horizon cap so grazing rays avoid banding without exploding step counts.
    int horizonCap = min(max(total + 16, 36), 48);
    int adaptiveTotal = clamp(int(ceil(max(span, 0.0) / WEATHER_CLOUD_BASE_CELL_BLOCKS)),
            1, horizonCap);
    total = max(total, adaptiveTotal);
    // The quality tier scales the combined configured/adaptive budget before the two-deck split so
    // the horizon rule and deck proportions stay intact at every tier.
    int quality = clamp(int(push.weatherFogExtra.w), 0, 2);
    if (quality == 0) {
        total = clamp((total + 1) / 3, 6, 16);
    } else if (quality == 1) {
        total = clamp((total * 3 + 2) / 4, 14, 36);
    } else if (quality == 2) {
        total = weatherCloudFastHigh(push) ? min(total, 40) : min(48, (total * 3 + 1) / 2);
    }
    total = clamp(total, 1, WEATHER_CLOUD_MAX_STEPS);
    bool lowOn = weatherLowCloudsEnabled(push);
    bool highOn = weatherHighCloudsEnabled(push);
    int steps;
    if (high) {
        steps = highOn ? (lowOn ? max(2, total / 3) : total) : 0;
    } else {
        steps = lowOn ? (highOn ? max(2, total - max(2, total / 3)) : total) : 0;
    }
    if (rayConeSpread > 0.08) {
        steps = max(1, (steps + 1) / 2);
    }
    if (rayConeSpread > 0.30) {
        steps = max(1, (steps + 1) / 2);
    }
    return clamp(steps, 0, WEATHER_CLOUD_MAX_STEPS);
}

/**
 * Front-to-back march through one deck. The slab and step count are bounded; narrow primary or
 * specular cones receive the configured quality, while broad diffuse cones use a reduced budget.
 * Sample extinction is integrated exactly per step, so the returned transmittance is the
 * Beer-Lambert transmittance of the sampled field rather than an emission-only approximation.
 */
public WeatherCloudSample weatherMarchDeckAt(float3 ro, float3 rd, SkyState state,
                                             CelestialLight light, float rayConeSpread, float tMax,
                                             bool high, bool includeFog, Sampler2D skyViewLut,
                                             uint64_t dynamicLightAddr,
                                             Sampler2D cloudTransmittanceMap,
                                             uint64_t worldPushAddr, uint2 pixel) {
    return weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread, tMax, high, includeFog,
            false, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr, pixel);
}

[noinline]
WeatherCloudSample weatherMarchDeckInternalAt(float3 ro, float3 rd, SkyState state,
                                              CelestialLight light, float rayConeSpread, float tMax,
                                              bool high, bool includeFog, bool fastSecondary,
                                              Sampler2D skyViewLut,
                                              uint64_t dynamicLightAddr,
                                              Sampler2D cloudTransmittanceMap,
                                              uint64_t worldPushAddr, uint2 pixel) {
    WorldPush push = ConstPtr<WorldPush>(worldPushAddr)[0];
    WeatherCloudSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    result.entryDistance = 10000.0;
    result.exitDistance = 10000.0;
    result.intersects = false;
    if (high ? !weatherHighCloudsEnabled(push) : !weatherLowCloudsEnabled(push)) {
        return result;
    }

    float t0;
    float t1;
    if (!weatherDeckInterval(ro, rd, push, high, 0.0, max(tMax, 0.0), t0, t1)) {
        return result;
    }
    result.entryDistance = t0;
    result.exitDistance = t1;
    result.intersects = true;

    int steps = weatherDeckSteps(push, high, rayConeSpread, t1 - t0);
    if (fastSecondary) {
        steps = min(steps, 8);
    }
    if (steps <= 0) {
        return result;
    }
    float dt = max(t1 - t0, 0.0) / float(steps);
    if (dt <= 0.0) {
        return result;
    }

    float jitter = weatherBlueNoiseJitter(pixel, push.frameIndex, high ? 0x51u : 0x13u);
    float3 ambient = weatherCloudAmbient(push, state, rd, skyViewLut);
    WeatherCloudParams lowParams = weatherMakeCloudParams(push, false);
    WeatherCloudParams highParams = weatherMakeCloudParams(push, true);
    WeatherCloudParams cloudParams = high ? highParams : lowParams;
    bool cheap = fastSecondary || weatherCloudFastHigh(push);
    bool detail = !fastSecondary;
    WeatherCloudShadingParams shading = weatherMakeCloudShading(push, light, rd, ambient, high);
    bool fogOn = includeFog && weatherAnyFogEnabled(push);
    float fogLimit = max(push.weatherFog.w, 0.0);
    float fogDensityBase = max(push.weatherFog.x, 0.0);
    float fogFalloff = max(push.weatherFog.z, 0.0);
    float fogBaseY = weatherFogBaseY(push);
    float fogDensityScale = weatherFogTimeScale(push, state);
    bool surfaceOn = weatherFogEnabled(push);
    bool caveOn = push.weatherFogExtra.z > 0.0;
    float3 deckMid = ro + rd * ((t0 + t1) * 0.5);
    float3 fogSource = (fogOn && surfaceOn)
            ? weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, deckMid)
            : float3(0.0);
    float3 caveSource = (fogOn && caveOn)
            ? weatherCaveDustSource(push, state, rd, deckMid, dynamicLightAddr, true)
            : float3(0.0);
    bool mistOn = fogOn && ambientMistActive(push);
    float3 mistSource = float3(0.0);
    if (mistOn) {
        float3 baseMist = surfaceOn ? fogSource
                : weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, deckMid);
        mistSource = min(baseMist + weatherCaveDustSource(push, state, rd, deckMid, dynamicLightAddr, true) * 0.65,
                float3(HALF_MAX));
    }
    float extinction = high ? WEATHER_HIGH_CLOUD_EXTINCTION : WEATHER_LOW_CLOUD_EXTINCTION;
    float transmittance = 1.0;
    float3 color = float3(0.0);
    float t = t0 + jitter * dt;
    float3 p = ro + rd * t;
    float3 step = rd * dt;
    int emptyRun = 0;
    bool skippedStep = false;

    [loop]
    for (int i = 0; i < steps; i++) {
        float density = weatherCloudDensityPrepared(p, cloudParams, detail, cheap);
        float fogDensity = 0.0;
        float caveDensity = 0.0;
        float mistDensity = 0.0;
        if (fogOn && t <= fogLimit) {
            weatherFogSigmas(p, push, fogDensityBase, fogBaseY, fogFalloff, fogDensityScale,
                    fogDensity, caveDensity);
            if (mistOn) {
                mistDensity = ambientMistSigmaAt(p, push.flags, push.ambientEffectsAddr);
            }
        }
        if (density <= 1.0e-4 && fogDensity <= 1.0e-6 && caveDensity <= 1.0e-6 && mistDensity <= 1.0e-6) {
            emptyRun++;
            if (!fogOn && emptyRun >= 2 && dt <= 40.0 && i + 1 < steps) {
                p += step * 2.0;
                t += dt * 2.0;
                i++;
                skippedStep = true;
            } else {
                p += step;
                t += dt;
                skippedStep = false;
            }
            continue;
        }
        if (skippedStep && density > 1.0e-4) {
            float3 prevP = p - step;
            float prevDensity = weatherCloudDensityPrepared(prevP, cloudParams, detail, cheap);
            if (prevDensity > 1.0e-4) {
                float prevSigma = prevDensity * extinction;
                float prevStepT = exp(-min(prevSigma * dt, 60.0));
                float3 prevSrc = weatherCloudSourcePrepared(prevP, prevDensity, high, shading,
                        lowParams, highParams, cloudTransmittanceMap, pixel);
                color += transmittance * prevSrc * (1.0 - prevStepT);
                transmittance *= prevStepT;
                if (transmittance < 0.015) {
                    transmittance = 0.0;
                    break;
                }
            }
        }
        emptyRun = 0;
        skippedStep = false;
        float cloudSigma = density * extinction;
        float fogSigma = fogDensity + caveDensity + mistDensity;
        float sigma = cloudSigma + fogSigma;
        if (sigma <= 0.0) {
            p += step;
            t += dt;
            continue;
        }
        float stepT = exp(-min(sigma * dt, 60.0));
        float3 source = float3(0.0);
        if (cloudSigma > 0.0) {
            source += weatherCloudSourcePrepared(p, density, high, shading,
                    lowParams, highParams, cloudTransmittanceMap, pixel) * cloudSigma;
        }
        if (fogDensity > 0.0) {
            source += fogSource * fogDensity;
        }
        if (caveDensity > 0.0) {
            source += caveSource * caveDensity;
        }
        if (mistDensity > 0.0) {
            source += mistSource * mistDensity;
        }
        source /= sigma;
        color += transmittance * source * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.015) {
            transmittance = 0.0;
            break;
        }
        p += step;
        t += dt;
    }

    result.color = min(max(color, float3(0.0)), float3(HALF_MAX));
    result.transmittance = saturate(transmittance);
    return result;
}

float3 weatherFogAmbientSource(WorldPush push, SkyState state, float3 rd, Sampler2D skyViewLut) {
    float3 ambient = weatherSkyAmbient(skyViewLut, rd, state, push);
    if (state.skyMode != SKY_MODE_EARTH) {
        // Dimension skies have no terrestrial storm, snow, or twilight cycle; keep the same clear-sky
        // ambient balance as Earth's weatherless fog source.
        return min(max(ambient * 0.90, float3(0.0)), float3(HALF_MAX));
    }
    float storm = weatherStormAmount(push);
    ambient *= weatherStormSkyScale(push);
    float snow = weatherSnowAmount(push);
    float3 color = ambient * lerp(0.90, 0.72, storm);
    color *= lerp(float3(1.0), float3(0.94, 0.98, 1.06), snow * 0.65);
    float sunH = abs(state.sunDir.y);
    float twilightWarmth = (1.0 - smoothstep(0.0, 0.30, sunH)) * saturate(state.sunDir.y + 0.25);
    color *= lerp(float3(1.0), float3(1.16, 0.94, 0.78), twilightWarmth * 0.55);
    if (weatherLightningActive(push)) {
        float align = saturate(dot(rd, weatherLightningDirection(push)));
        float qualityGain = weatherLightningQuality(push) >= 2 ? 1.25 : 1.0;
        color += weatherLightningIlluminance(push)
                * ((0.025 + 0.060 * pow(align, 2.0)) * qualityGain);
    }
    return min(max(color, float3(0.0)), float3(HALF_MAX));
}

float3 weatherFogSource(WorldPush push, SkyState state, CelestialLight light, float3 rd,
                        Sampler2D skyViewLut, Sampler2D cloudTransmittanceMap, float3 p) {
    float3 color = weatherFogAmbientSource(push, state, rd, skyViewLut);
    float directVis = weatherCelestialDirectVisibility(push);
    float phase = weatherPhase(dot(rd, light.dir), 0.45) * directVis;
    float3 sun = light.illuminance * (WEATHER_INV_PI + phase * 0.24)
            * weatherStormSunScale(push);
    sun *= weatherCloudShadowTransmittanceAt(cloudTransmittanceMap, p, light.dir, push);
    color += sun * 0.22;
    if (weatherLightningActive(push)) {
        float flashPhase = weatherPhase(dot(rd, weatherLightningDirection(push)), 0.35);
        color += weatherLightningIlluminance(push)
                * (WEATHER_INV_PI + flashPhase * 0.24) * 0.22;
    }
    return min(max(color, float3(0.0)), float3(HALF_MAX));
}

/**
 * In-scattered radiance of the sheltered cave/indoor dust layer. It stays near black without a
 * local emitter and picks up nearby dynamic lights (held torches/glowstone), so dust reads around
 * the player's light instead of glowing from the unobstructed sky LUT.
 */
float3 weatherCaveDustSource(WorldPush push, SkyState state, float3 rd, float3 midPoint,
                             uint64_t dynamicLightAddr, bool includeDynamicLights) {
    float storm = weatherStormAmount(push);
    float3 local = float3(0.0);
    uint count = min(push.dynamicLightState.x, push.dynamicLightState.y);
    // The main fog march suppresses this midpoint dynamic-light sum while local light cones are
    // active because those lights are integrated along the march; cloud-deck slab integration
    // never evaluates local cones, so it keeps the midpoint sum to avoid losing local light.
    if (includeDynamicLights && dynamicLightAddr != 0
            && (push.flags & WORLD_FLAG_DYNAMIC_LIGHTS) != 0u && count > 0u) {
        ConstPtr<DynamicLight> lights = ConstPtr<DynamicLight>(dynamicLightAddr);
        uint maxLights = min(count, 16u);
        [loop]
        for (uint i = 0u; i < maxLights; ++i) {
            DynamicLight l = lights[i];
            if ((l.flags & 1u) == 0u || !(l.radius > 0.0)) {
                continue;
            }
            float3 d = l.pos - midPoint;
            float distSq = max(dot(d, d), 0.25);
            float radiusSq = max(l.radius * l.radius, 0.01);
            if (distSq >= radiusSq) {
                continue;
            }
            float window = 1.0 - smoothstep(0.64, 1.0, distSq / radiusSq);
            local += l.intensity * (window / distSq);
        }
    }
    float3 localBt709 = acesCgToBt709(local * (WEATHER_INV_PI * 1.4));
    float3 ambient = float3(0.0005, 0.00055, 0.00065) * lerp(1.0, 0.45, storm);
    if (weatherLightningActive(push)) {
        ambient += weatherLightningIlluminance(push) * 0.010;
    }
    return min(max(ambient + localBt709, float3(0.0)), float3(HALF_MAX));
}

public static const int WEATHER_LOCAL_LIGHT_STATIC_MAX = 3;
public static const int WEATHER_LOCAL_LIGHT_DYNAMIC_MAX = 2;
public static const int WEATHER_LOCAL_LIGHT_SPAN_MAX = 6;
public static const int WEATHER_LOCAL_LIGHT_VISITED_SPAN_MAX = 6;
public static const int WEATHER_LOCAL_LIGHT_QUERY_INTERVAL_MAX = 5;
public static const float WEATHER_LOCAL_LIGHT_RADIUS = 20.0;
public static const float WEATHER_LOCAL_LIGHT_QUERY_RADIUS = 32.0;
public static const float WEATHER_LOCAL_LIGHT_MAX_SEGMENT = 160.0;

static const uint WEATHER_LOCAL_FLAG_AREA = 1u << 30u;
static const uint WEATHER_LOCAL_FLAG_EXCLUDE_SELF = 1u << 31u;
static const uint WEATHER_LOCAL_VOXEL_MASK = 0x3FFFFFFFu;

// Device addresses for the static emitter light buffer and grid, published per dispatch by the
// world raygen and half-resolution fog passes from the same WorldPushConstants block.
public struct WeatherLocalLightBuffers {
    public uint64_t lightBufAddr;
    public uint64_t lightGridCellAddr;
    public uint64_t lightGridSpanAddr;
    public uint64_t lightLocalAliasAddr;
};
public static WeatherLocalLightBuffers weatherLocalLightBuffers = {};

public struct WeatherLocalLight {
    public float3 pos;         // terrain rebase space (power-weighted centroid for aggregated blocks)
    public float3 intensity;   // ACEScg luminous intensity (cd)
    public float3 normal;      // L1 directional bias vector (|normal| in [0, 1]) for static emitters
    public float radius;
    public float sourceRadius;
    public float weight;
    public uint voxelAndFlags; // bits 0..29 packed 10:10:10 voxel key; bit 30 areaLight; bit 31 excludeSelf
};

public struct WeatherLocalLightSet {
    public WeatherLocalLight staticLights[WEATHER_LOCAL_LIGHT_STATIC_MAX];
    public WeatherLocalLight dynamicLights[WEATHER_LOCAL_LIGHT_DYNAMIC_MAX];
    public int staticCount;
    public int dynamicCount;
};

uint weatherPackVoxelKey(int3 voxel) {
    return (uint(voxel.x) & 0x3FFu)
            | ((uint(voxel.y) & 0x3FFu) << 10u)
            | ((uint(voxel.z) & 0x3FFu) << 20u);
}

float weatherUnpackUnsignedFloat(uint bits, uint mantissaBits) {
    uint mantissaMask = (1u << mantissaBits) - 1u;
    uint mantissa = bits & mantissaMask;
    uint exponent = (bits >> mantissaBits) & 31u;
    if (exponent == 0u) {
        return float(mantissa) * exp2(float(1 - 15 - int(mantissaBits)));
    }
    return (1.0 + float(mantissa) / float(1u << mantissaBits))
            * exp2(float(int(exponent) - 15));
}

float3 weatherLightRadiance(Light light) {
    uint packed = light.le;
    return float3(weatherUnpackUnsignedFloat(packed & 0x7ffu, 6u),
            weatherUnpackUnsignedFloat((packed >> 11u) & 0x7ffu, 6u),
            weatherUnpackUnsignedFloat((packed >> 22u) & 0x3ffu, 5u));
}

float3 weatherLightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

float3 weatherLightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

// Aggregates emitter faces sharing the same block voxel into one L1-directional volumetric
// emitter so multi-face blocks (glowstone, lanterns) produce a continuous flux-conserving halo
// without top-K face-switching arcs or face-plane wedges.
void weatherInsertStaticLight(inout WeatherLocalLightSet set, WeatherLocalLight cand,
                              float candPower, float3 ro, float3 rd, float start, float end) {
    uint candVoxel = cand.voxelAndFlags & WEATHER_LOCAL_VOXEL_MASK;
    [loop]
    for (int i = 0; i < set.staticCount; ++i) {
        if ((set.staticLights[i].voxelAndFlags & WEATHER_LOCAL_VOXEL_MASK) == candVoxel) {
            WeatherLocalLight old = set.staticLights[i];
            float oldPower = max(dot(old.intensity, ACESCG_LUMA), 1.0e-6);
            float newPowerSum = oldPower + candPower;
            float invPower = 1.0 / max(newPowerSum, 1.0e-6);
            float3 newPos = (old.pos * oldPower + cand.pos * candPower) * invPower;
            float3 newNormal = (old.normal * oldPower + cand.normal * candPower) * invPower;
            float rOld = length(old.pos - newPos) + old.sourceRadius;
            float rCand = length(cand.pos - newPos) + cand.sourceRadius;
            old.pos = newPos;
            old.intensity += cand.intensity;
            old.normal = newNormal;
            old.sourceRadius = clamp(max(rOld, rCand), 0.15, 1.25);
            float segT = clamp(dot(newPos - ro, rd), start, end);
            float3 segDelta = newPos - (ro + rd * segT);
            float segDistSq = dot(segDelta, segDelta);
            float win = 1.0 - smoothstep(0.72, 1.0, sqrt(segDistSq) / old.radius);
            old.weight = newPowerSum * max(win, 0.0) / (segDistSq + 0.25);
            set.staticLights[i] = old;
            int posIdx = i;
            [loop]
            while (posIdx > 0 && set.staticLights[posIdx].weight > set.staticLights[posIdx - 1].weight) {
                WeatherLocalLight tmp = set.staticLights[posIdx - 1];
                set.staticLights[posIdx - 1] = set.staticLights[posIdx];
                set.staticLights[posIdx] = tmp;
                posIdx--;
            }
            return;
        }
    }
    if (set.staticCount >= WEATHER_LOCAL_LIGHT_STATIC_MAX
            && cand.weight <= set.staticLights[WEATHER_LOCAL_LIGHT_STATIC_MAX - 1].weight) {
        return;
    }
    int insertAt = min(set.staticCount, WEATHER_LOCAL_LIGHT_STATIC_MAX - 1);
    [loop]
    while (insertAt > 0 && cand.weight > set.staticLights[insertAt - 1].weight) {
        if (insertAt < WEATHER_LOCAL_LIGHT_STATIC_MAX) {
            set.staticLights[insertAt] = set.staticLights[insertAt - 1];
        }
        insertAt--;
    }
    set.staticLights[insertAt] = cand;
    if (set.staticCount < WEATHER_LOCAL_LIGHT_STATIC_MAX) {
        set.staticCount++;
    }
}

void weatherInsertDynamicLight(inout WeatherLocalLightSet set, WeatherLocalLight cand) {
    if (set.dynamicCount >= WEATHER_LOCAL_LIGHT_DYNAMIC_MAX
            && cand.weight <= set.dynamicLights[WEATHER_LOCAL_LIGHT_DYNAMIC_MAX - 1].weight) {
        return;
    }
    int insertAt = min(set.dynamicCount, WEATHER_LOCAL_LIGHT_DYNAMIC_MAX - 1);
    [loop]
    while (insertAt > 0 && cand.weight > set.dynamicLights[insertAt - 1].weight) {
        if (insertAt < WEATHER_LOCAL_LIGHT_DYNAMIC_MAX) {
            set.dynamicLights[insertAt] = set.dynamicLights[insertAt - 1];
        }
        insertAt--;
    }
    set.dynamicLights[insertAt] = cand;
    if (set.dynamicCount < WEATHER_LOCAL_LIGHT_DYNAMIC_MAX) {
        set.dynamicCount++;
    }
}

// Collects static emitter candidates around one query point. Each dense light-grid cell already
// aggregates all powered sections within +/-3 sections; lastCoord and visitedFirstLight skip
// duplicate cell and section scans across multi-query rays so voxel aggregation never double-counts.
[noinline]
void weatherGatherStaticLightsAt(inout WeatherLocalLightSet set,
                                 inout int3 lastCoord,
                                 inout uint visitedFirstLight[WEATHER_LOCAL_LIGHT_VISITED_SPAN_MAX],
                                 inout int visitedSpanCount,
                                 float3 query, float3 ro, float3 rd,
                                 float start, float end, float4 lightRebase, float4 lightGridOrigin,
                                 int4 lightGridDims, uint totalLightCount) {
    WeatherLocalLightBuffers buffers = weatherLocalLightBuffers;
    if (buffers.lightBufAddr == 0 || buffers.lightGridCellAddr == 0 || buffers.lightGridSpanAddr == 0
            || totalLightCount == 0u || lightGridOrigin.w <= 0.0
            || lightGridDims.x <= 0 || lightGridDims.y <= 0 || lightGridDims.z <= 0) {
        return;
    }
    int3 coord = int3(floor((query - lightGridOrigin.xyz) / lightGridOrigin.w));
    if (all(coord == lastCoord)) {
        return;
    }
    lastCoord = coord;
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= lightGridDims.x || coord.y >= lightGridDims.y
            || coord.z >= lightGridDims.z) {
        return;
    }
    uint linear = (uint(coord.z) * uint(lightGridDims.y) + uint(coord.y))
            * uint(lightGridDims.x) + uint(coord.x);
    LightGridCell cell = ConstPtr<LightGridCell>(buffers.lightGridCellAddr)[linear];
    if (cell.spanCount == 0u) {
        return;
    }
    float queryRadiusSq = WEATHER_LOCAL_LIGHT_QUERY_RADIUS * WEATHER_LOCAL_LIGHT_QUERY_RADIUS;
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(buffers.lightGridSpanAddr);
    ConstPtr<Light> lightBuf = ConstPtr<Light>(buffers.lightBufAddr);
    uint spanLimit = min(cell.spanCount, uint(WEATHER_LOCAL_LIGHT_SPAN_MAX));
    [loop]
    for (uint k = 0u; k < spanLimit; ++k) {
        uint si = min((k * cell.spanCount) / spanLimit, cell.spanCount - 1u);
        LightGridSpan spanEntry = spans[cell.spanOffset + si];
        uint firstLight = spanEntry.firstLight;
        uint lightCount = spanEntry.packedLightCounts & 0xFFFFu;
        if (lightCount == 0u || firstLight >= totalLightCount) {
            continue;
        }
        bool seen = false;
        [loop]
        for (int v = 0; v < visitedSpanCount; ++v) {
            if (visitedFirstLight[v] == firstLight) {
                seen = true;
                break;
            }
        }
        if (seen) {
            continue;
        }
        if (visitedSpanCount < WEATHER_LOCAL_LIGHT_VISITED_SPAN_MAX) {
            visitedFirstLight[visitedSpanCount++] = firstLight;
        }
        uint inspect = min(lightCount, 12u);
        [loop]
        for (uint li = 0u; li < inspect; ++li) {
            uint lightIndex = firstLight + li;
            if (lightIndex >= totalLightCount) {
                break;
            }
            Light l = lightBuf[lightIndex];
            float3 pos = l.pos + lightRebase.xyz;
            float3 delta = pos - query;
            float distSq = dot(delta, delta);
            if (distSq > queryRadiusSq) {
                continue;
            }
            float segT = clamp(dot(pos - ro, rd), start, end);
            float3 segDelta = pos - (ro + rd * segT);
            float segDistSq = dot(segDelta, segDelta);
            float radius = WEATHER_LOCAL_LIGHT_RADIUS;
            if (segDistSq >= radius * radius) {
                continue;
            }
            float window = 1.0 - smoothstep(0.72, 1.0, sqrt(segDistSq) / radius);
            if (window <= 0.0) {
                continue;
            }
            float3 le = weatherLightRadiance(l);
            float lum = dot(le, ACESCG_LUMA);
            if (!(lum > 1.0e-6)) {
                continue;
            }
            float3 halfU = weatherLightHalfU(l);
            float3 halfV = weatherLightHalfV(l);
            float3 crossUv = cross(halfU, halfV);
            float area = 4.0 * length(crossUv);
            if (!(area > 1.0e-5)) {
                continue;
            }
            float3 normal = crossUv * rsqrt(max(dot(crossUv, crossUv), 1.0e-12));
            if ((l.section & 0x40000000u) != 0u) {
                normal = -normal;
            }
            float power = lum * area;
            WeatherLocalLight cand;
            cand.pos = pos;
            cand.intensity = le * area;
            cand.normal = normal;
            cand.radius = radius;
            cand.sourceRadius = clamp(0.5 * sqrt(area), 0.15, 1.0);
            cand.weight = power * window / (segDistSq + 0.25);
            cand.voxelAndFlags = weatherPackVoxelKey(int3(floor(pos - normal * 0.05)))
                    | WEATHER_LOCAL_FLAG_AREA;
            weatherInsertStaticLight(set, cand, power, ro, rd, start, end);
        }
    }
}

// Collects nearby active dynamic lights once per fog march by distance to the ray segment, so a
// light near any sample along a 192-512 block segment is found regardless of static query points.
// Up to 64 entries (the default dynamic-light pool capacity) are inspected and the nearest two
// by intensity over squared segment distance are kept.
[noinline]
void weatherGatherDynamicLightsOnSegment(inout WeatherLocalLightSet set, float3 ro, float3 rd,
                                         float start, float end, uint count, bool dynamicLightsOn,
                                         uint64_t dynamicLightAddr) {
    if (dynamicLightAddr == 0 || !dynamicLightsOn || count == 0u) {
        return;
    }
    ConstPtr<DynamicLight> lights = ConstPtr<DynamicLight>(dynamicLightAddr);
    uint maxLights = min(count, 64u);
    [loop]
    for (uint i = 0u; i < maxLights; ++i) {
        DynamicLight l = lights[i];
        if ((l.flags & 1u) == 0u || !(l.radius > 0.0)) {
            continue;
        }
        float radius = min(l.radius, WEATHER_LOCAL_LIGHT_RADIUS);
        float segT = clamp(dot(l.pos - ro, rd), start, end);
        float3 segDelta = l.pos - (ro + rd * segT);
        float distSq = dot(segDelta, segDelta);
        if (distSq >= radius * radius) {
            continue;
        }
        float window = 1.0 - smoothstep(0.72, 1.0, sqrt(distSq) / radius);
        if (window <= 0.0) {
            continue;
        }
        float lum = dot(l.intensity, ACESCG_LUMA);
        if (!(lum > 1.0e-6)) {
            continue;
        }
        WeatherLocalLight cand;
        cand.pos = l.pos;
        cand.intensity = l.intensity;
        cand.normal = float3(0.0);
        cand.radius = radius;
        cand.sourceRadius = float((l.flags >> 8u) & 0xFFu) * 0.01;
        cand.weight = lum * window / (distSq + 0.25);
        cand.voxelAndFlags = (l.flags & (1u << 3u)) != 0u ? WEATHER_LOCAL_FLAG_EXCLUDE_SELF : 0u;
        weatherInsertDynamicLight(set, cand);
    }
}

// Gathers static candidates evenly along the near local-cone segment (capped at 160 blocks,
// where 20-block local light cones remain visible) and dynamic lights over the same range.
[noinline]
WeatherLocalLightSet weatherGatherLocalLights(float3 ro, float3 rd, float start, float end,
                                              float4 lightRebase, float4 lightGridOrigin,
                                              int4 lightGridDims, uint totalLightCount,
                                              uint dynamicCount, bool dynamicLightsOn,
                                              uint64_t dynamicLightAddr) {
    WeatherLocalLightSet set;
    set.staticCount = 0;
    set.dynamicCount = 0;
    float localEnd = min(end, start + WEATHER_LOCAL_LIGHT_MAX_SEGMENT);
    float span = max(localEnd - start, 0.0);
    bool hasStatic = totalLightCount > 0u && lightGridOrigin.w > 0.0
            && lightGridDims.x > 0 && lightGridDims.y > 0 && lightGridDims.z > 0;
    bool hasDynamic = dynamicLightsOn && dynamicCount > 0u && dynamicLightAddr != 0;
    if (span <= 0.0 || (!hasStatic && !hasDynamic)) {
        return set;
    }
    if (hasStatic) {
        int3 lastCoord = int3(-999999, -999999, -999999);
        uint visitedFirstLight[WEATHER_LOCAL_LIGHT_VISITED_SPAN_MAX];
        int visitedSpanCount = 0;
        int intervals = span <= 32.0 ? 0
                : min(int(ceil(span / 32.0)), WEATHER_LOCAL_LIGHT_QUERY_INTERVAL_MAX);
        int queryCount = intervals <= 0 ? 1 : (intervals + 1);
        [loop]
        for (int i = 0; i < queryCount; ++i) {
            float t = intervals <= 0 ? (start + span * 0.5)
                    : (start + span * float(i) / float(intervals));
            weatherGatherStaticLightsAt(set, lastCoord, visitedFirstLight, visitedSpanCount,
                    ro + rd * t, ro, rd, start, localEnd,
                    lightRebase, lightGridOrigin, lightGridDims, totalLightCount);
        }
    }
    if (hasDynamic) {
        weatherGatherDynamicLightsOnSegment(set, ro, rd, start, localEnd, dynamicCount,
                dynamicLightsOn, dynamicLightAddr);
    }
    return set;
}

// Integrates in-scattered BT.709 radiance from the gathered local lights along each light's
// bounded ray-sphere intersection chord [t0, t1] clipped to [start, end]. Equi-angular sampling
// cancels the inverse-square singularity analytically and decouples local-light scattering from
// the coarse full-range fog march step dt (which reaches hundreds of blocks on sky rays),
// eliminating stochastic dot noise on open sky and water reflections while preserving shadowed
// volumetric cones indoors.
public float3 weatherIntegrateLocalLights<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float start, float end, WorldPush push, WeatherLocalLightSet set,
        float densityBase, float baseY, float falloff, float densityScale,
        bool surfaceOn, bool mistOn, uint2 jitterPixel, int quality, T tracer) {
    float strength = weatherLocalLightConesStrength(push);
    if (strength <= 1.0e-4 || (set.staticCount <= 0 && set.dynamicCount <= 0)) {
        return float3(0.0);
    }
    int maxStatic = quality <= 0 ? 1 : 2;
    int maxDynamic = quality <= 0 ? 1 : (quality == 1 ? 1 : 2);
    int staticCount = min(set.staticCount, maxStatic);
    int dynamicCount = min(set.dynamicCount, maxDynamic);
    int count = staticCount + dynamicCount;
    if (count <= 0) {
        return float3(0.0);
    }
    int baseSamples = quality <= 0 ? 2 : (quality == 1 ? 3 : 4);
    float preExp = max(push.preExposure, 1.0e-6);
    float3 totalSum = float3(0.0);

    [loop]
    for (int li = 0; li < count; ++li) {
        WeatherLocalLight l = li < staticCount
                ? set.staticLights[li] : set.dynamicLights[li - staticCount];
        bool isAreaLight = (l.voxelAndFlags & WEATHER_LOCAL_FLAG_AREA) != 0u;
        bool isExcludeSelf = (l.voxelAndFlags & WEATHER_LOCAL_FLAG_EXCLUDE_SELF) != 0u;
        float radius = max(l.radius, 0.01);
        float3 oc = l.pos - ro;
        float tProj = dot(oc, rd);
        float perpSq = max(dot(oc, oc) - tProj * tProj, 0.0);
        float rSq = radius * radius;
        if (perpSq >= rSq) {
            continue;
        }
        float halfChord = sqrt(rSq - perpSq);
        float t0 = max(start, tProj - halfChord);
        float t1 = min(end, tProj + halfChord);
        // Skip the held-light near dead-zone (dist < 0.60) so samples concentrate where the
        // held-light fog halo actually contributes.
        if (isExcludeSelf && perpSq < 0.36) {
            float skipEnd = tProj + sqrt(0.36 - perpSq);
            t0 = max(t0, skipEnd);
        }
        if (!(t1 > t0 + 1.0e-3)) {
            continue;
        }

        // Smoothly regularized perpendicular distance so D^2 + (t - tProj)^2 = dist^2 + minDist^2
        // cancels the equi-angular Jacobian exactly without a close-range singularity.
        float sourceRadius = max(l.sourceRadius, 0.05);
        float minDist = isExcludeSelf ? max(sourceRadius, 1.35) : max(sourceRadius, 0.35);
        float D = sqrt(perpSq + minDist * minDist);
        float theta0 = atan((t0 - tProj) / D);
        float theta1 = atan((t1 - tProj) / D);
        int samples = isExcludeSelf ? max(baseSamples, 4) : baseSamples;
        float dTheta = (theta1 - theta0) / float(samples);
        if (!(dTheta > 1.0e-6)) {
            continue;
        }

        // Held lights sit at the camera eye, so deterministic midpoint equi-angular strata produce
        // a noise-free single-frame halo that never beats against moving cloud motion vectors.
        // Static and remote dynamic lights use screen-space blue-noise jitter to soften shadow
        // edges without creating ray-direction moire rings.
        float phaseG = isExcludeSelf ? 0.25 : 0.55;
        float lightJitter = isExcludeSelf
                ? 0.5
                : weatherBlueNoiseJitter(jitterPixel, push.frameIndex, 0x3Du + uint(li) * 7u);
        float occlusion = saturate(push.weatherFogExtra.y);

        [loop]
        for (int s = 0; s < samples; ++s) {
            float theta = theta0 + (float(s) + lightJitter) * dTheta;
            float tSample = clamp(tProj + D * tan(theta), t0, t1);
            float3 p = ro + rd * tSample;

            float open;
            float surfaceSigma;
            float caveSigma;
            weatherFogSigmasWithOpen(p, push, densityBase, baseY, falloff, densityScale,
                    open, surfaceSigma, caveSigma);
            float mistSigma = mistOn ? ambientMistSigma(p, push) : 0.0;
            float sigma = surfaceSigma + caveSigma + mistSigma;
            if (sigma <= 1.0e-7) {
                continue;
            }

            float3 toLight = l.pos - p;
            float distSq = dot(toLight, toLight);
            if (distSq <= 1.0e-6 || distSq >= rSq) {
                continue;
            }
            float dist = sqrt(distSq);
            float3 wi = toLight / dist;
            // Smooth L1 directional lobe: isotropic (0.25) when opposite cube faces cancel to zero
            // bias (preserving 6-face flux = 1.5 * le * area), tapering smoothly from 1.0 ahead to
            // 0.0 behind for single-sided recessed panels without a razor-sharp face-plane cut.
            float cosLight = 1.0;
            if (isAreaLight) {
                float dirDot = dot(l.normal, -wi);
                cosLight = saturate(0.25 + 0.50 * dirDot + 0.25 * max(dirDot, 0.0));
            }
            if (cosLight <= 0.0) {
                continue;
            }
            float ratio = saturate(dist / radius);
            float r2 = ratio * ratio;
            float wHalf = saturate(1.0 - r2 * r2);
            float window = wHalf * wHalf;
            if (window <= 0.0) {
                continue;
            }
            float heldNearAtten = isExcludeSelf ? (smoothstep(0.60, 2.80, dist) * 0.28) : 1.0;
            if (heldNearAtten <= 1.0e-5) {
                continue;
            }

            float phase = 0.35 * WEATHER_INV_PI + 0.65 * weatherPhase(dot(wi, rd), phaseG);
            float rEffSq = distSq + minDist * minDist;
            float dtEff = dTheta * rEffSq / D;
            float tauStep = min(sigma * dtEff, 60.0);
            float scatterWeight = tauStep > 1.0e-4
                    ? (1.0 - exp(-tauStep)) / rEffSq
                    : (sigma * dTheta / D);

            float shelterScale = lerp(1.0, open, occlusion);
            float tauToSample = (surfaceOn && surfaceSigma > 1.0e-7)
                    ? weatherAnalyticHeightFogOpticalDepth(ro, rd, start, tSample,
                            densityBase * densityScale * shelterScale, baseY, falloff)
                    : 0.0;
            tauToSample += (caveSigma + mistSigma) * max(tSample - start, 0.0);
            float transToSample = exp(-min(tauToSample, 60.0));
            float pathExtinction = exp(-min(sigma * max(dist, minDist), 20.0));

            float3 contribution = l.intensity
                    * (window * cosLight * phase * heldNearAtten
                            * pathExtinction * transToSample * scatterWeight * strength);
            float exposedLum = dot(contribution, ACESCG_LUMA) * preExp;
            float contribFade = smoothstep(1.0e-6, 1.5e-5, exposedLum);
            if (contribFade <= 0.0) {
                continue;
            }
            contribution *= contribFade;
            if (exposedLum > 1.0e-5) {
                float shadowMax = dist - sourceRadius - 0.05;
                if (shadowMax > 0.02) {
                    VisibilityResult vis = tracer.traceWeatherShadow(p + wi * 0.05, wi, shadowMax,
                            isExcludeSelf);
                    contribution *= vis.transmittance;
                }
            }
            totalSum += contribution;
        }
    }
    return min(max(acesCgToBt709(totalSum), float3(0.0)), float3(HALF_MAX));
}

public bool weatherGodRaysEnabled(WorldPush push) {
    return push.weatherGodRays.x > 0.5
            && push.weatherGodRays.z > 1.0e-4
            && push.weatherGodRays.y >= 0.0;
}

public float weatherShaftPhase(float cosTheta) {
    return 0.65 * weatherPhase(cosTheta, 0.65)
            + 0.25 * (0.25 * WEATHER_INV_PI)
            + 0.10 * weatherPhase(cosTheta, -0.25);
}

public float weatherShaftTransmittance(WorldPush push) {
    float transmittance = weatherStormSunScale(push) * weatherCelestialDirectVisibility(push);
    if (weatherCloudsEnabled(push)) {
        transmittance *= lerp(1.0, weatherBroadCloudTransmittance(push), 0.65);
    }
    return saturate(transmittance);
}

// Shaft transmittance with spatial cloud shadowing from the transmittance map when the query is in
// range, falling back to the CPU's broad cloud transmittance otherwise. The map shadow replaces
// the broad cloud factor rather than stacking on top of it, so dense clouds do not double-attenuate.
public float weatherShaftTransmittanceAt(Sampler2D cloudTransmittanceMap, float3 p,
                                         float3 lightDir, WorldPush push) {
    float transmittance = weatherStormSunScale(push) * weatherCelestialDirectVisibility(push);
    if (weatherCloudsEnabled(push)) {
        float broad = weatherBroadCloudTransmittance(push);
        float cloudFactor = broad;
        if (weatherCloudMapActive(push) && lightDir.y > 1.0e-3) {
            float mapWeight;
            float mapTrans = weatherCloudMapShadowTransmittanceWeighted(cloudTransmittanceMap, p,
                    lightDir, push, mapWeight);
            float mapShadow = 1.0 - (1.0 - mapTrans) * weatherBroadShadowStrength(push);
            cloudFactor = lerp(broad, mapShadow, mapWeight);
        }
        transmittance *= lerp(1.0, cloudFactor, 0.65);
    }
    return saturate(transmittance);
}

// Exact closed-form optical depth integral of the exponential height-fog density
// sigma(y) = sigma0 * exp(-falloff * max(y - baseY, 0)) along [tStart, tEnd]. Splitting at y=baseY
// when the ray crosses the base plane preserves continuity at all elevation angles and removes the
// abrupt discontinuity at fogMaxDistance beneath low cloud decks.
public float weatherAnalyticHeightFogOpticalDepth(float3 ro, float3 rd, float tStart, float tEnd,
                                                  float sigma0, float baseY, float falloff) {
    float len = tEnd - tStart;
    if (!(len > 0.0) || !(sigma0 > 1.0e-7)) {
        return 0.0;
    }
    if (falloff <= 1.0e-5) {
        return min(sigma0 * len, 60.0);
    }
    float y0 = ro.y + rd.y * tStart - baseY;
    float y1 = ro.y + rd.y * tEnd - baseY;
    float tau = 0.0;
    if (y0 <= 0.0 && y1 <= 0.0) {
        tau = sigma0 * len;
    } else if (y0 >= 0.0 && y1 >= 0.0) {
        float x = falloff * rd.y * len;
        float sigmaStart = sigma0 * exp(-min(falloff * y0, 60.0));
        float factor;
        if (abs(x) < 1.0e-3) {
            factor = 1.0 - 0.5 * x + (1.0 / 6.0) * x * x;
        } else {
            factor = (1.0 - exp(-clamp(x, -60.0, 60.0))) / x;
        }
        tau = sigmaStart * len * max(factor, 0.0);
    } else {
        float tCross = clamp((baseY - ro.y) / rd.y, tStart, tEnd);
        if (y0 < 0.0) {
            tau += sigma0 * (tCross - tStart);
            float expLen = tEnd - tCross;
            float x = falloff * rd.y * expLen;
            float factor = abs(x) < 1.0e-3
                    ? (1.0 - 0.5 * x + (1.0 / 6.0) * x * x)
                    : (1.0 - exp(-clamp(x, -60.0, 60.0))) / x;
            tau += sigma0 * expLen * max(factor, 0.0);
        } else {
            float expLen = tCross - tStart;
            float x = falloff * rd.y * expLen;
            float sigmaStart = sigma0 * exp(-min(falloff * y0, 60.0));
            float factor = abs(x) < 1.0e-3
                    ? (1.0 - 0.5 * x + (1.0 / 6.0) * x * x)
                    : (1.0 - exp(-clamp(x, -60.0, 60.0))) / x;
            tau += sigmaStart * expLen * max(factor, 0.0);
            tau += sigma0 * (tEnd - tCross);
        }
    }
    return min(max(tau, 0.0), 60.0);
}

// Nearest cloud-deck entry distance along [0, tMax] when the camera sits below the decks. Returns
// tMax when no active deck is intersected ahead of the ray.
public float weatherNearestCloudEntryDistance(float3 ro, float3 rd, float tMax, WorldPush push) {
    float entry = tMax;
    float t0;
    float t1;
    if (weatherLowCloudsEnabled(push) && ro.y <= weatherLowCloudBaseY(push)
            && weatherDeckInterval(ro, rd, push, false, 0.0, tMax, t0, t1)) {
        entry = min(entry, t0);
    }
    if (weatherHighCloudsEnabled(push) && ro.y <= weatherHighCloudBaseY(push)
            && weatherDeckInterval(ro, rd, push, true, 0.0, tMax, t0, t1)) {
        entry = min(entry, t0);
    }
    return entry;
}

// Analytic height-fog segment evaluated over [tStart, tEnd] for far atmospheric tail behind cloud
// gaps when foreground fog was split at the cloud-deck entry distance.
public WeatherFogSample weatherAnalyticFogSegment(float3 ro, float3 rd, float tStart, float tEnd,
                                                  WorldPush push, SkyState state,
                                                  CelestialLight light, Sampler2D skyViewLut,
                                                  Sampler2D cloudTransmittanceMap) {
    WeatherFogSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    if (!weatherFogEnabled(push) || !(tEnd > tStart + 1.0e-3)) {
        return result;
    }
    float fogMax = max(push.weatherFog.w, 0.0);
    float cappedEnd = (push.flags & WORLD_FLAG_FOG_TAIL) != 0u
            ? min(tEnd, max(fogMax, 512.0) + 4096.0)
            : min(tEnd, fogMax);
    if (!(cappedEnd > tStart + 1.0e-3)) {
        return result;
    }
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float baseY = weatherFogBaseY(push);
    float densityScale = weatherFogTimeScale(push, state);
    float tau = weatherAnalyticHeightFogOpticalDepth(ro, rd, tStart, cappedEnd,
            densityBase * densityScale, baseY, falloff);
    if (!(tau > 1.0e-6)) {
        return result;
    }
    float3 mid = ro + rd * ((tStart + cappedEnd) * 0.5);
    float3 fogSrc = weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, mid);
    float tr = exp(-tau);
    result.color = min(max(fogSrc * (1.0 - tr), float3(0.0)), float3(HALF_MAX));
    result.transmittance = saturate(tr);
    return result;
}

/**
 * Height-falloff aerosol march over [tMin, tMax], clipped to the configured maximum distance. Midpoint
 * sampling and scalar transmittance keep the result finite, energy-conserving, and cheap enough for the
 * per-bounce segment integration in indirect.rgen. When {@code allowGodRays} is true and the feature is
 * enabled, single scattering toward the dominant celestial light is shadow-traced in raygen so solid
 * terrain, leaf cutouts, cave mouths, and tinted glass shape visible light shafts.
 */
public WeatherFogSample weatherMarchFog<T : IWeatherShadowTracer>(float3 ro, float3 rd, float tMin, float tMax,
                                                                 WorldPush push, SkyState state, CelestialLight light,
                                                                 bool allowGodRays, Sampler2D skyViewLut,
                                                                 uint64_t dynamicLightAddr,
                                                                 Sampler2D cloudTransmittanceMap, T tracer) {
    return weatherMarchFogWithQuality(ro, rd, tMin, tMax, push, state, light, allowGodRays,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, -1, tracer);
}

public WeatherFogSample weatherMarchFogWithQuality<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float tMin, float tMax, WorldPush push,
        SkyState state, CelestialLight light, bool allowGodRays,
        Sampler2D skyViewLut, uint64_t dynamicLightAddr,
        Sampler2D cloudTransmittanceMap,
        int qualityOverride, T tracer) {
    return weatherMarchFogWithQualityAt(ro, rd, tMin, tMax, push, state, light, allowGodRays,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, qualityOverride,
            uint2(0u, 0u), tracer);
}

public WeatherFogSample weatherMarchFogWithQualityAt<T : IWeatherShadowTracer>(
        float3 ro, float3 rd, float tMin, float tMax, WorldPush push,
        SkyState state, CelestialLight light, bool allowGodRays,
        Sampler2D skyViewLut, uint64_t dynamicLightAddr,
        Sampler2D cloudTransmittanceMap,
        int qualityOverride, uint2 jitterPixel, T tracer) {
    WeatherFogSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    if (!weatherAnyFogEnabled(push)) {
        return result;
    }

    float fogLimit = max(push.weatherFog.w, 0.0);
    float start = clamp(tMin, 0.0, fogLimit);
    float end = min(max(tMax, 0.0), fogLimit);
    if (end <= start) {
        return result;
    }

    int quality = qualityOverride >= 0 ? clamp(qualityOverride, 0, 2)
            : clamp(int(push.weatherFogExtra.x), 0, 2);
    int steps = quality == 0 ? 4 : (quality == 1 ? 6 : 10);
    float dt = (end - start) / float(steps);
    float baseY = weatherFogBaseY(push);
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(push, state);
    bool surfaceOn = weatherFogEnabled(push);
    bool caveOn = push.weatherFogExtra.z > 0.0;
    bool mistOn = ambientMistActive(push);
    // When only indoor cave dust is active and an outdoor ray shoots upward into open sky,
    // skip the fog march and local-light gather completely.
    if (!surfaceOn && !mistOn && caveOn && rd.y > 0.05 && weatherColumnOpen(ro, push) > 0.99) {
        return result;
    }
    bool shafts = allowGodRays && weatherGodRaysEnabled(push)
            && dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) > 0.0;
    float jitter = quality > 0
            ? weatherBlueNoiseJitter(jitterPixel, push.frameIndex, 0x29u)
            : 0.5;
    float3 fogMid = ro + rd * ((start + end) * 0.5);
    float3 fogAmbient = float3(0.0);
    float3 fogSun = float3(0.0);
    float3 fogSource = float3(0.0);
    if (surfaceOn) {
        fogAmbient = weatherFogAmbientSource(push, state, rd, skyViewLut);
        float phase = weatherPhase(dot(rd, light.dir), 0.45)
                * weatherCelestialDirectVisibility(push);
        float sunScale = shafts ? 0.075 : 0.22;
        fogSun = light.illuminance * (WEATHER_INV_PI + phase * 0.24)
                * weatherStormSunScale(push) * sunScale;
        fogSun *= weatherCloudShadowTransmittanceAt(cloudTransmittanceMap, fogMid, light.dir, push);
        if (!shafts && weatherLightningActive(push)) {
            float flashPhase = weatherPhase(dot(rd, weatherLightningDirection(push)), 0.35);
            fogSun += weatherLightningIlluminance(push)
                    * (WEATHER_INV_PI + flashPhase * 0.24) * 0.22;
        }
        fogSource = min(max(fogAmbient + fogSun, float3(0.0)), float3(HALF_MAX));
    }
    float occlusion = saturate(push.weatherFogExtra.y);
    bool localCones = weatherLocalLightConesEnabled(push) && (surfaceOn || caveOn || mistOn);
    WeatherLocalLightSet localLights;
    localLights.staticCount = 0;
    localLights.dynamicCount = 0;
    if (localCones) {
        uint dynamicCount = min(push.dynamicLightState.x, push.dynamicLightState.y);
        bool dynamicOn = (push.flags & WORLD_FLAG_DYNAMIC_LIGHTS) != 0u;
        localLights = weatherGatherLocalLights(ro, rd, start, end,
                push.lightRebase, push.lightGridOrigin, push.lightGridDims, push.lightCount,
                dynamicCount, dynamicOn, dynamicLightAddr);
    }
    bool localLightActive = localCones
            && (localLights.staticCount > 0 || localLights.dynamicCount > 0);
    // Suppress the cave-dust midpoint dynamic sum only when dynamic lights were actually gathered
    // into local cones; with static-only cones (or no candidates) the midpoint dynamic sum remains
    // so long-segment held/entity lights are not lost from cave dust or mist.
    bool localDynamicActive = localCones && localLights.dynamicCount > 0;
    float3 caveSource = float3(0.0);
    bool caveSourceComputed = false;
    float3 mistSource = float3(0.0);
    bool mistSourceComputed = false;

    float transmittance = 1.0;
    float3 color = float3(0.0);

    [loop]
    for (int i = 0; i < steps; i++) {
        float t = start + (float(i) + jitter) * dt;
        float3 p = ro + rd * t;
        float open;
        float surfaceSigma;
        float caveSigma;
        weatherFogSigmasWithOpen(p, push, densityBase, baseY, falloff, densityScale,
                open, surfaceSigma, caveSigma);
        float mistSigma = mistOn ? ambientMistSigma(p, push) : 0.0;
        float sigma = surfaceSigma + caveSigma + mistSigma;
        if (sigma <= 1.0e-7) {
            continue;
        }
        if (caveSigma > 0.0 && !caveSourceComputed) {
            caveSource = weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr,
                    !localDynamicActive);
            caveSourceComputed = true;
        }
        if (mistSigma > 0.0 && !mistSourceComputed) {
            if (!caveSourceComputed) {
                caveSource = weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr,
                        !localDynamicActive);
                caveSourceComputed = true;
            }
            float3 baseMist = surfaceOn ? fogSource
                    : weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid);
            mistSource = min(baseMist + caveSource * 0.65, float3(HALF_MAX));
            mistSourceComputed = true;
        }
        float shelterScale = lerp(1.0, open, occlusion);
        float3 stepFogSource = min(max(
                fogAmbient * shelterScale + fogSun * (shelterScale * shelterScale),
                float3(0.0)), float3(HALF_MAX));
        float stepT = exp(-min(sigma * dt, 60.0));
        float3 source = (stepFogSource * surfaceSigma + caveSource * caveSigma + mistSource * mistSigma) / sigma;
        color += transmittance * source * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.01) {
            transmittance = 0.0;
            break;
        }
    }

    if (localLightActive) {
        color += weatherIntegrateLocalLights(ro, rd, start, end, push, localLights,
                densityBase, baseY, falloff, densityScale, surfaceOn, mistOn, jitterPixel, quality,
                tracer);
    }

    // Closed-form exponential tail past the marched range: extends smoothly to the cloud base or
    // horizon without any step discontinuity at weatherFog.w (fogMaxDistance).
    if (surfaceOn && (push.flags & WORLD_FLAG_FOG_TAIL) != 0u && tMax > fogLimit + 1.0e-3) {
        float tailEnd = min(tMax, fogLimit + 4096.0);
        float tau = weatherAnalyticHeightFogOpticalDepth(ro, rd, fogLimit, tailEnd,
                densityBase * densityScale, baseY, falloff);
        if (tau > 1.0e-6) {
            float tailT = exp(-tau);
            color += transmittance * fogSource * (1.0 - tailT);
            transmittance *= tailT;
        }
    }

    result.color = min(max(color, float3(0.0)), float3(HALF_MAX));
    result.transmittance = saturate(transmittance);
    return result;
}

// Secondary-ray height fog, cave dust, and mist march without local-light shadow traversal.
// Used for reflected and indirect segments so the ray-generation pipeline stays free of shadow
// ray tracing and light-grid scanning inside participating media.
[noinline]
WeatherFogSample weatherMarchFogSecondary(float3 ro, float3 rd, float tMin, float tMax,
                                          SkyState state, CelestialLight light,
                                          Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                          Sampler2D cloudTransmittanceMap,
                                          uint64_t worldPushAddr) {
    WorldPush push = ConstPtr<WorldPush>(worldPushAddr)[0];
    WeatherFogSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    if (!weatherAnyFogEnabled(push)) {
        return result;
    }

    float fogLimit = max(push.weatherFog.w, 0.0);
    float start = clamp(tMin, 0.0, fogLimit);
    float end = min(max(tMax, 0.0), fogLimit);
    if (end <= start) {
        return result;
    }

    int quality = clamp(int(push.weatherFogExtra.x), 0, 2);
    int steps = (end - start) < 64.0 ? 1 : 2;
    float dt = (end - start) / float(steps);
    float baseY = weatherFogBaseY(push);
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(push, state);
    bool surfaceOn = weatherFogEnabled(push);
    bool caveOn = push.weatherFogExtra.z > 0.0;
    bool mistOn = ambientMistActive(push);
    // When only indoor cave dust is active and an outdoor ray shoots upward into open sky,
    // skip the fog march and local-light gather completely.
    if (!surfaceOn && !mistOn && caveOn && rd.y > 0.05 && weatherColumnOpen(ro, push) > 0.99) {
        return result;
    }
    float jitter = quality > 0
            ? weatherHash13(ro * 0.37 + rd * 13.1 + float(push.frameIndex & 1023u) * 0.618)
            : 0.5;
    float3 fogMid = ro + rd * ((start + end) * 0.5);
    float3 fogSource = surfaceOn
            ? weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid)
            : float3(0.0);
    float3 caveSource = float3(0.0);
    bool caveSourceComputed = false;
    float3 mistSource = float3(0.0);
    bool mistSourceComputed = false;

    float transmittance = 1.0;
    float3 color = float3(0.0);

    [loop]
    for (int i = 0; i < steps; i++) {
        float t = start + (float(i) + jitter) * dt;
        float3 p = ro + rd * t;
        float surfaceSigma;
        float caveSigma;
        weatherFogSigmas(p, push, densityBase, baseY, falloff, densityScale,
                surfaceSigma, caveSigma);
        float mistSigma = mistOn ? ambientMistSigma(p, push) : 0.0;
        float sigma = surfaceSigma + caveSigma + mistSigma;
        if (sigma <= 1.0e-7) {
            continue;
        }
        if (caveSigma > 0.0 && !caveSourceComputed) {
            caveSource = weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, true);
            caveSourceComputed = true;
        }
        if (mistSigma > 0.0 && !mistSourceComputed) {
            if (!caveSourceComputed) {
                caveSource = weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, true);
                caveSourceComputed = true;
            }
            float3 baseMist = surfaceOn ? fogSource
                    : weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid);
            mistSource = min(baseMist + caveSource * 0.65, float3(HALF_MAX));
            mistSourceComputed = true;
        }
        float stepT = exp(-min(sigma * dt, 60.0));
        float3 source = (fogSource * surfaceSigma + caveSource * caveSigma + mistSource * mistSigma) / sigma;
        color += transmittance * source * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.01) {
            transmittance = 0.0;
            break;
        }
    }

    if (surfaceOn && (push.flags & WORLD_FLAG_FOG_TAIL) != 0u && tMax > fogLimit + 1.0e-3) {
        float tailEnd = min(tMax, fogLimit + 4096.0);
        float tau = weatherAnalyticHeightFogOpticalDepth(ro, rd, fogLimit, tailEnd,
                densityBase * densityScale, baseY, falloff);
        if (tau > 1.0e-6) {
            float tailT = exp(-tau);
            color += transmittance * fogSource * (1.0 - tailT);
            transmittance *= tailT;
        }
    }

    result.color = min(max(color, float3(0.0)), float3(HALF_MAX));
    result.transmittance = saturate(transmittance);
    return result;
}

WeatherMediaSample weatherApplyFog<T : IWeatherShadowTracer>(WeatherMediaSample media, float3 ro, float3 rd,
                                   float t0, float t1, WorldPush push, SkyState state,
                                   CelestialLight light, bool allowGodRays,
                                   Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                   Sampler2D cloudTransmittanceMap, T tracer) {
    if (t1 <= t0) {
        return media;
    }
    WeatherFogSample fog = weatherMarchFog(ro, rd, t0, t1, push, state, light, allowGodRays,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, tracer);
    media.color = fog.color + fog.transmittance * media.color;
    media.transmittance *= fog.transmittance;
    return media;
}

WeatherMediaSample weatherApplyFogSecondary(WeatherMediaSample media, float3 ro, float3 rd,
                                            float t0, float t1, WorldPush push, SkyState state,
                                            CelestialLight light, Sampler2D skyViewLut,
                                            uint64_t dynamicLightAddr,
                                            Sampler2D cloudTransmittanceMap,
                                            uint64_t worldPushAddr) {
    if (t1 <= t0 || !weatherAnyFogEnabled(push)) {
        return media;
    }
    WeatherFogSample fog = weatherMarchFogSecondary(ro, rd, t0, t1, state, light,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
    media.color = fog.color + fog.transmittance * media.color;
    media.transmittance *= fog.transmittance;
    return media;
}

WeatherMediaSample weatherApplyDeck(WeatherMediaSample media, WeatherCloudSample deck) {
    media.color = deck.color + deck.transmittance * media.color;
    media.transmittance *= deck.transmittance;
    return media;
}

// Fast cloud-slab approximation for broad diffuse secondary cones: evaluates transmittance from the
// precomputed cloud map (or broad coverage fallback) instead of marching 3D FBM along wide bounce
// cones, preserving sky-ambient tint and overcast darkening at minimal cost.
WeatherCloudSample weatherApproxDiffuseCloudDeck(float3 ro, float3 rd, float tMax, WorldPush push,
                                                 SkyState state, CelestialLight light, bool high,
                                                 Sampler2D skyViewLut,
                                                 Sampler2D cloudTransmittanceMap) {
    WeatherCloudSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    result.entryDistance = 10000.0;
    result.exitDistance = 10000.0;
    result.intersects = false;
    float t0;
    float t1;
    if (!weatherDeckInterval(ro, rd, push, high, 0.0, tMax, t0, t1)) {
        return result;
    }
    result.entryDistance = t0;
    result.exitDistance = t1;
    result.intersects = true;
    float3 mid = ro + rd * ((t0 + t1) * 0.5);
    float broadT = weatherBroadCloudTransmittance(push);
    float deckT = broadT;
    if (weatherCloudMapActive(push) && light.dir.y > 1.0e-3) {
        bool valid = false;
        float3 mapT = weatherCloudMapSampleRefPoint(cloudTransmittanceMap, mid, push, valid);
        if (valid) {
            // Reproject the light-direction optical depth stored in the cloud map onto the actual
            // secondary view ray path through the slab.
            float rawMapT = saturate(high ? mapT.g : mapT.r);
            float thickness = max(high ? push.weatherHighClouds.w : push.weatherClouds.w, 1.0);
            float pathFrac = clamp((t1 - t0) * abs(rd.y) / thickness, 0.0, 1.0);
            float exponent = clamp(light.dir.y * pathFrac / max(abs(rd.y), 0.08), 0.0, 6.0);
            deckT = pow(max(rawMapT, 1.0e-4), exponent);
        }
    }
    deckT = saturate(deckT);
    float opacity = 1.0 - deckT;
    if (opacity <= 1.0e-4) {
        return result;
    }
    float3 ambient = weatherCloudAmbient(push, state, rd, skyViewLut) * (high ? 0.60 : 0.72);
    float cosTheta = dot(rd, light.dir);
    float phaseDirect = weatherCloudPhase(cosTheta) * 0.34 + 0.040;
    float3 direct = light.illuminance * (phaseDirect
            * weatherMultipleScatterTransmittance(deckT) * weatherStormSunScale(push));
    float storm = weatherStormAmount(push);
    float snow = weatherSnowAmount(push);
    float3 src = (direct + ambient) * lerp(1.0, 0.72, storm * 0.55)
            * lerp(float3(1.0), float3(0.72, 0.78, 0.88), storm * 0.55)
            * lerp(float3(1.0), float3(0.93, 0.98, 1.07), snow * 0.55);
    result.color = min(max(src * opacity, float3(0.0)), float3(HALF_MAX));
    result.transmittance = deckT;
    return result;
}

/**
 * Secondary-ray weather composite (clouds + height fog + cave dust + mist, without shadowed local
 * light cones or shafts). Narrow specular reflections march volumetric decks with a bounded
 * secondary step cap; broad diffuse cones use the map-backed cloud approximation.
 */
public WeatherMediaSample weatherCompositeSecondarySegmentAt(float3 ro, float3 rd, float tMax,
                                                             WorldPush push, SkyState state,
                                                             CelestialLight light,
                                                             float rayConeSpread,
                                                             Sampler2D skyViewLut,
                                                             uint64_t dynamicLightAddr,
                                                             Sampler2D cloudTransmittanceMap,
                                                             uint64_t worldPushAddr,
                                                             uint2 jitterPixel) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    tMax = max(tMax, 0.0);
    float fogLimit = min(max(push.weatherFog.w, 0.0), tMax);
    WeatherCloudSample low = weatherApproxDiffuseCloudDeck(ro, rd, tMax, push, state, light, false,
            skyViewLut, cloudTransmittanceMap);
    WeatherCloudSample high = weatherApproxDiffuseCloudDeck(ro, rd, tMax, push, state, light, true,
            skyViewLut, cloudTransmittanceMap);

    if (low.intersects && high.intersects) {
        bool lowFirst = low.entryDistance <= high.entryDistance;
        WeatherCloudSample nearDeck = lowFirst ? low : high;
        WeatherCloudSample farDeck = lowFirst ? high : low;
        if (lowFirst) {
            media = weatherApplyDeck(media, farDeck);
            media = weatherApplyDeck(media, nearDeck);
            return weatherApplyFogSecondary(media, ro, rd, 0.0, min(fogLimit, nearDeck.entryDistance),
                    push, state, light, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
        }
        media = weatherApplyFogSecondary(media, ro, rd, farDeck.exitDistance, fogLimit, push, state,
                light, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
        media = weatherApplyDeck(media, farDeck);
        media = weatherApplyDeck(media, nearDeck);
        return weatherApplyFogSecondary(media, ro, rd, 0.0, min(fogLimit, nearDeck.entryDistance),
                push, state, light, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
    }
    if (low.intersects || high.intersects) {
        WeatherCloudSample deck = low.intersects ? low : high;
        if (deck.entryDistance > 0.0) {
            media = weatherApplyDeck(media, deck);
            return weatherApplyFogSecondary(media, ro, rd, 0.0, min(fogLimit, deck.entryDistance),
                    push, state, light, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
        }
        media = weatherApplyFogSecondary(media, ro, rd, deck.exitDistance, fogLimit, push, state,
                light, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
        return weatherApplyDeck(media, deck);
    }
    return weatherApplyFogSecondary(media, ro, rd, 0.0, fogLimit, push, state, light,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr);
}

/**
 * Composite only the volumetric cloud decks over a finite segment, leaving fog and cave dust to the
 * caller's precomputed half-resolution fog media. Decks are clipped to {@code tMax} and composited
 * far-to-near.
 */
// Lean cloud-only deck march for fog_half_res and camera_media. Omits all fog/cave/mist code and
// constructs only the active deck's WeatherCloudParams, avoiding 600+ bytes of stack allocation and
// per-step by-value struct copies.
[noinline]
WeatherCloudSample weatherMarchDeckCloudOnlyAt(float3 ro, float3 rd, SkyState state,
                                               CelestialLight light, float rayConeSpread, float tMax,
                                               bool high, bool fastSecondary,
                                               Sampler2D skyViewLut,
                                               Sampler2D cloudTransmittanceMap,
                                               uint64_t worldPushAddr, uint2 pixel) {
    WorldPush push = ConstPtr<WorldPush>(worldPushAddr)[0];
    WeatherCloudSample result;
    result.color = float3(0.0);
    result.transmittance = 1.0;
    result.entryDistance = 10000.0;
    result.exitDistance = 10000.0;
    result.intersects = false;
    if (high ? !weatherHighCloudsEnabled(push) : !weatherLowCloudsEnabled(push)) {
        return result;
    }

    float t0;
    float t1;
    if (!weatherDeckInterval(ro, rd, push, high, 0.0, max(tMax, 0.0), t0, t1)) {
        return result;
    }
    result.entryDistance = t0;
    result.exitDistance = t1;
    result.intersects = true;

    int steps = weatherDeckSteps(push, high, rayConeSpread, t1 - t0);
    if (fastSecondary) {
        steps = min(steps, 8);
    }
    if (steps <= 0) {
        return result;
    }
    float dt = max(t1 - t0, 0.0) / float(steps);
    if (dt <= 0.0) {
        return result;
    }

    float jitter = weatherBlueNoiseJitter(pixel, push.frameIndex, high ? 0x51u : 0x13u);
    float3 ambient = weatherCloudAmbient(push, state, rd, skyViewLut);
    WeatherCloudParams cloudParams = weatherMakeCloudParams(push, high);
    bool cheap = fastSecondary || weatherCloudFastHigh(push);
    bool detail = !fastSecondary;
    WeatherCloudShadingParams shading = weatherMakeCloudShading(push, light, rd, ambient, high);
    WeatherCloudParams highParams = (!high && !shading.map.active && weatherHighCloudsEnabled(push))
            ? weatherMakeCloudParams(push, true)
            : cloudParams;
    float extinction = high ? WEATHER_HIGH_CLOUD_EXTINCTION : WEATHER_LOW_CLOUD_EXTINCTION;
    float transmittance = 1.0;
    float3 color = float3(0.0);
    float t = t0 + jitter * dt;
    float3 p = ro + rd * t;
    float3 step = rd * dt;
    int emptyRun = 0;
    bool skippedStep = false;

    [loop]
    for (int i = 0; i < steps; i++) {
        float density = weatherCloudDensityPrepared(p, cloudParams, detail, cheap);
        if (density <= 1.0e-4) {
            emptyRun++;
            if (emptyRun >= 2 && dt <= 40.0 && i + 1 < steps) {
                p += step * 2.0;
                t += dt * 2.0;
                i++;
                skippedStep = true;
            } else {
                p += step;
                t += dt;
                skippedStep = false;
            }
            continue;
        }
        if (skippedStep) {
            float3 prevP = p - step;
            float prevDensity = weatherCloudDensityPrepared(prevP, cloudParams, detail, cheap);
            if (prevDensity > 1.0e-4) {
                float prevStepT = exp(-min(prevDensity * extinction * dt, 60.0));
                float3 prevSrc = weatherCloudSourcePrepared(prevP, prevDensity, high, shading,
                        cloudParams, highParams, cloudTransmittanceMap, pixel);
                color += transmittance * prevSrc * (1.0 - prevStepT);
                transmittance *= prevStepT;
                if (transmittance < 0.015) {
                    transmittance = 0.0;
                    break;
                }
            }
        }
        emptyRun = 0;
        skippedStep = false;
        float stepT = exp(-min(density * extinction * dt, 60.0));
        float3 source = weatherCloudSourcePrepared(p, density, high, shading,
                cloudParams, highParams, cloudTransmittanceMap, pixel);
        color += transmittance * source * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.015) {
            transmittance = 0.0;
            break;
        }
        p += step;
        t += dt;
    }

    result.color = min(max(color, float3(0.0)), float3(HALF_MAX));
    result.transmittance = saturate(transmittance);
    return result;
}

WeatherMediaSample weatherCompositeMediaCloudOnlyAt(WeatherMediaSample media, float3 ro, float3 rd,
                                                    float tMax, WorldPush push, SkyState state,
                                                    CelestialLight light, float rayConeSpread,
                                                    Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                                    Sampler2D cloudTransmittanceMap,
                                                    uint64_t worldPushAddr,
                                                    uint2 jitterPixel) {
    tMax = max(tMax, 0.0);
    WeatherCloudSample low = weatherMarchDeckCloudOnlyAt(ro, rd, state, light, rayConeSpread,
            tMax, false, false, skyViewLut, cloudTransmittanceMap, worldPushAddr, jitterPixel);
    WeatherCloudSample high = weatherMarchDeckCloudOnlyAt(ro, rd, state, light, rayConeSpread,
            tMax, true, false, skyViewLut, cloudTransmittanceMap, worldPushAddr, jitterPixel);
    if (!low.intersects && !high.intersects) {
        return media;
    }
    if (low.intersects && high.intersects) {
        if (low.entryDistance <= high.entryDistance) {
            media = weatherApplyDeck(media, high);
            return weatherApplyDeck(media, low);
        }
        media = weatherApplyDeck(media, low);
        return weatherApplyDeck(media, high);
    }
    return weatherApplyDeck(media, low.intersects ? low : high);
}

public WeatherMediaSample weatherCompositeSegmentCloudOnlyAt(float3 ro, float3 rd, float tMax,
                                                             WorldPush push, SkyState state,
                                                             CelestialLight light,
                                                             float rayConeSpread,
                                                             Sampler2D skyViewLut,
                                                             uint64_t dynamicLightAddr,
                                                             Sampler2D cloudTransmittanceMap,
                                                             uint64_t worldPushAddr,
                                                             uint2 jitterPixel) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    return weatherCompositeMediaCloudOnlyAt(media, ro, rd, tMax, push, state, light, rayConeSpread,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, worldPushAddr, jitterPixel);
}

// Fast cloud-only composite for rare full-resolution silhouette fallback pixels when half-res
// camera media is active. Uses the bounded fastSecondary deck budget without Worley erosion.
public WeatherMediaSample weatherCompositeSegmentCloudOnlyFastAt(float3 ro, float3 rd, float tMax,
                                                                 WorldPush push, SkyState state,
                                                                 CelestialLight light,
                                                                 float rayConeSpread,
                                                                 Sampler2D skyViewLut,
                                                                 uint64_t dynamicLightAddr,
                                                                 Sampler2D cloudTransmittanceMap,
                                                                 uint64_t worldPushAddr,
                                                                 uint2 jitterPixel) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    tMax = max(tMax, 0.0);
    WeatherCloudSample low = weatherMarchDeckCloudOnlyAt(ro, rd, state, light, rayConeSpread,
            tMax, false, true, skyViewLut, cloudTransmittanceMap, worldPushAddr, jitterPixel);
    WeatherCloudSample high = weatherMarchDeckCloudOnlyAt(ro, rd, state, light, rayConeSpread,
            tMax, true, true, skyViewLut, cloudTransmittanceMap, worldPushAddr, jitterPixel);
    if (!low.intersects && !high.intersects) {
        return media;
    }
    if (low.intersects && high.intersects) {
        if (low.entryDistance <= high.entryDistance) {
            media = weatherApplyDeck(media, high);
            return weatherApplyDeck(media, low);
        }
        media = weatherApplyDeck(media, low);
        return weatherApplyDeck(media, high);
    }
    return weatherApplyDeck(media, low.intersects ? low : high);
}

/**
 * Merge precomputed fog/god-ray media (ACEScg absolute radiance) with cloud-only media (BT.709).
 * When the camera is below the cloud decks, near fog sits in front of the clouds; when the camera
 * is above them, the cloud deck attenuates the fog behind it.
 */
public WeatherMediaAces weatherMergeFogCloudsAces(float3 fogColorAces, float fogTransmittance,
                                                  WeatherMediaSample clouds, float3 ro, WorldPush push) {
    float3 cloudAces = bt709ToAcesCg(clouds.color);
    float deckBaseY = 1.0e9;
    if (weatherLowCloudsEnabled(push)) {
        deckBaseY = min(deckBaseY, weatherLowCloudBaseY(push));
    }
    if (weatherHighCloudsEnabled(push)) {
        deckBaseY = min(deckBaseY, weatherHighCloudBaseY(push));
    }
    WeatherMediaAces result;
    bool fogInFront = deckBaseY > 1.0e8 || ro.y <= deckBaseY;
    if (fogInFront) {
        result.color = fogColorAces + fogTransmittance * cloudAces;
    } else {
        result.color = cloudAces + clouds.transmittance * fogColorAces;
    }
    result.transmittance = saturate(fogTransmittance * clouds.transmittance);
    return result;
}
