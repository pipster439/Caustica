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

// 32x32 void-and-cluster blue-noise ranks, quantised to bytes and packed four ranks per uint. The
// tile is sampled modulo 32 in screen space and offset by a per-frame golden-ratio rotation, so the
// cloud and light marches get a low-discrepancy temporal sequence without another descriptor.
static const uint WEATHER_BLUE_NOISE_32[256] = {
    0xD205745Eu, 0x43BE8E33u, 0xD0EE60FDu, 0x9FFAB77Bu, 0x7E62D114u, 0x3CCB31ADu,
    0x622FD896u, 0x803593F8u, 0x833EE3B9u, 0xE2119EE9u, 0x4C219880u, 0x1E576692u,
    0x22EBB36Fu, 0xE75574D9u, 0xCE70FCB7u, 0x47D40B42u, 0x56A8961Du, 0x2C6948FFu,
    0xAE17D7B3u, 0xBFF1DA0Du, 0x488F0B40u, 0x12879D03u, 0xBF904B1Eu, 0xFDA15A23u,
    0x29D70F6Au, 0x00CF78B6u, 0x86703D55u, 0x8BA73929u, 0x5AA430E6u, 0x6AC22BF5u,
    0xAC067FA9u, 0xC98975F4u, 0x618AF533u, 0x8921EFC5u, 0x5DEBA2C2u, 0x5177F8C9u,
    0x6CDD7DC7u, 0xE441B0CEu, 0xD95F38D2u, 0x4EB6E72Cu, 0x07437BABu, 0x65AA9339u,
    0xBA0A31DFu, 0x24039A47u, 0x19BA0E63u, 0x10518119u, 0x50FEA029u, 0xDD013E99u,
    0xA1EABF57u, 0x461354D4u, 0x1C8E74FAu, 0xD3B468DCu, 0x3D9A4CEDu, 0x9764F092u,
    0x86B8EA77u, 0x228268C4u, 0x1A6790CDu, 0x2883F373u, 0xF4529BCCu, 0x8D3E1580u,
    0x7214AE34u, 0xCABC31DCu, 0x1C6D4007u, 0x179DED0Du, 0xE10E2DF5u, 0x05BE33AEu,
    0xA9D33BB1u, 0xA556C62Fu, 0x58C882FEu, 0x22AC4A01u, 0xDECF8F5Au, 0x73365C49u,
    0x864EB542u, 0x6A975BCAu, 0x0C5FE67Bu, 0x76EA956Eu, 0x29E5671Fu, 0xEE85D4A1u,
    0xF934A818u, 0xA5D5BCADu, 0xED9B5FDEu, 0x4CDAFC3Fu, 0x44C12115u, 0xBD0526DFu,
    0x8DB543D9u, 0x6B3C78FAu, 0x947F52E0u, 0x088A286Fu, 0x0270C720u, 0x2DA57E24u,
    0xF69F8BEEu, 0x5D4BB082u, 0x380A9BF0u, 0x9A11C360u, 0x4109BF2Bu, 0x7D4FE715u,
    0xAC361393u, 0xD00C63C2u, 0x36B87159u, 0x318ED765u, 0xF351CB7Au, 0xB54D1CACu,
    0xCE2165D5u, 0xF767C39Fu, 0x8A57D4B9u, 0x91B547E3u, 0x5001C83Cu, 0xABF9CB14u,
    0x71872310u, 0x0481E6D0u, 0xEF79F78Cu, 0x3DAE2E5Bu, 0x9E28EE4Cu, 0xF21D78F9u,
    0x9727DEA2u, 0x993F1B75u, 0x30E2B968u, 0x325AFB94u, 0x4BB2A23Fu, 0x72E3038Fu,
    0x6B1780A3u, 0x1354D638u, 0xB2FA7D68u, 0xC15887E7u, 0xA4024918u, 0xCCA76A45u,
    0x37135EDFu, 0x0F1B7CDBu, 0xB2D1325Cu, 0x2F87C509u, 0x345D45BDu, 0xF1DBA60Au,
    0xD9618237u, 0xB71827C2u, 0xC4EB2072u, 0xCA96BA69u, 0x488FBEE1u, 0xAFE99B5Fu,
    0xC5D58D07u, 0x79266B4Du, 0xF81FB1CFu, 0x4A7E0E8Cu, 0x9D840B95u, 0x40FC4F2Au,
    0xF31F0070u, 0x6F40277Cu, 0xE49920F0u, 0x93FBBB81u, 0x719CE952u, 0xE8CF3756u,
    0xD355BD2Eu, 0x88E8A906u, 0xD8A053AFu, 0xC9E0AA16u, 0xF465A450u, 0x600F432Cu,
    0x42C00832u, 0x61A0B0EFu, 0xF2426CFDu, 0x26643B78u, 0xC33D79F7u, 0x32845569u,
    0x023B7A10u, 0xE49DD2B4u, 0xD32884AAu, 0x7A1A0491u, 0x228BA7DBu, 0x11D892C6u,
    0x2DEC94CCu, 0xF69505B6u, 0x59ABD8BFu, 0x6E1D8973u, 0x75124DC7u, 0xC84EE25Cu,
    0xB1E4093Au, 0x35BA59FEu, 0x8B0B6146u, 0x601AD149u, 0xF9238D45u, 0x19DA4BC4u,
    0xA6B8F13Au, 0xB485FC30u, 0x725D2A94u, 0xA1800C4Au, 0xDD23B8E5u, 0xB3E99E73u,
    0x97DE166Eu, 0x5BB10934u, 0xDC66987Fu, 0x116DBE40u, 0x9CBDF646u, 0x6E1CDF30u,
    0xAB831556u, 0x7E0D37FBu, 0x7C53CD2Eu, 0xEC9E64E5u, 0x8C20002Du, 0xD5259CF4u,
    0xEDCD8163u, 0xF5A8D089u, 0x673FC82Fu, 0x924ECE58u, 0x41A304BBu, 0x458827B7u,
    0xCA57E2BCu, 0xE8530777u, 0x54011EA6u, 0x9008663Au, 0xC099DB76u, 0xE6A526F0u,
    0x6CF31F5Eu, 0x740CC917u, 0x47FFA2D1u, 0x8EC539B2u, 0xB4754114u, 0xB344C3FBu,
    0x021E104Fu, 0xC4196F88u, 0x91D6793Au, 0x50A9EF35u, 0x2B836938u, 0x2E7C62ECu,
    0x2A9FE1B9u, 0xE3247D95u, 0x36AA6285u, 0x8444DAB6u, 0xC14AB00Eu, 0xDC1B7F58u,
    0xA70A91F6u, 0xD29A0FD6u, 0xD7186B59u, 0xFEA3EC5Eu, 0x7BEBD63Bu, 0x662C9651u,
    0xE025F89Cu, 0xC0639812u, 0xBC5B25AFu, 0x46E51D71u, 0xC63985F7u, 0xCB6D0448u,
    0x1649A090u, 0xDD08F1C7u, 0x6D8853CDu, 0x0344E8A4u, 0x3EFDE176u, 0xC0A38A4Fu,
    0x8C0DAF25u, 0x2A54BB1Au, 0x6C24C1F2u, 0x761B5CADu, 0x06BB35A8u, 0x86CC2B3Cu,
    0xC698334Du, 0x066416F2u, 0xA6EA527Au, 0x12ADE077u
};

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

// Periodic value noise wraps the base lattice cell once and steps the +1 neighbor with a compare,
// avoiding per-corner integer modulo in the cloud density and light-march hot loops.
float weatherNoise2Periodic(float2 p, int period) {
    int pWrap = max(period, 1);
    int2 cell = int2(floor(p));
    float2 f = frac(p);
    f = f * f * (3.0 - 2.0 * f);
    int x0 = weatherWrapCell(cell.x, pWrap);
    int y0 = weatherWrapCell(cell.y, pWrap);
    int x1 = weatherWrapStep(x0, 1, pWrap);
    int y1 = weatherWrapStep(y0, 1, pWrap);
    float fx0 = float(x0);
    float fx1 = float(x1);
    float fy0 = float(y0);
    float fy1 = float(y1);
    float sum = 0.0;
    [loop]
    for (int corner = 0; corner < 4; ++corner) {
        bool ox = (corner & 1) != 0;
        bool oy = (corner & 2) != 0;
        float wx = ox ? f.x : (1.0 - f.x);
        float wy = oy ? f.y : (1.0 - f.y);
        sum += weatherHash12(float2(ox ? fx1 : fx0, oy ? fy1 : fy0)) * (wx * wy);
    }
    return sum;
}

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
    float fx0 = float(x0);
    float fx1 = float(x1);
    float fz0 = float(z0);
    float fz1 = float(z1);
    float y0 = float(cell.y) + float(salt) * 19.0;
    float y1 = y0 + 1.0;
    float sum = 0.0;
    [loop]
    for (int corner = 0; corner < 8; ++corner) {
        bool ox = (corner & 1) != 0;
        bool oy = (corner & 2) != 0;
        bool oz = (corner & 4) != 0;
        float wx = ox ? f.x : (1.0 - f.x);
        float wy = oy ? f.y : (1.0 - f.y);
        float wz = oz ? f.z : (1.0 - f.z);
        sum += weatherHash13(float3(ox ? fx1 : fx0, oy ? y1 : y0, oz ? fz1 : fz0))
                * (wx * wy * wz);
    }
    return sum;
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
                    weatherHash12(float2(float(hx0), float(hy0))),
                    weatherHash12(float2(float(hx1), float(hy1))));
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

bool weatherRoofHeightAt(float3 rebasedPos, WorldPush push, out float topY) {
    topY = 0.0;
    if (push.roofHeightmapAddr == 0) {
        return false;
    }
    float2 center = floor(push.camOffset.xz / float(WEATHER_ROOF_HEIGHTMAP_SNAP))
            * float(WEATHER_ROOF_HEIGHTMAP_SNAP);
    int2 cell = int2(floor(rebasedPos.xz)) - int2(center) + int2(WEATHER_ROOF_HEIGHTMAP_HALF);
    if (cell.x < 0 || cell.y < 0
            || cell.x >= WEATHER_ROOF_HEIGHTMAP_SIZE || cell.y >= WEATHER_ROOF_HEIGHTMAP_SIZE) {
        return false;
    }
    int top = ConstPtr<int>(push.roofHeightmapAddr)[
            uint(cell.y) * uint(WEATHER_ROOF_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == WEATHER_ROOF_HEIGHTMAP_EMPTY) {
        return false;
    }
    topY = float(top);
    return true;
}

/**
 * Sky openness of one column: 0 below a solid roof or cave ceiling and 1 in an open column.
 * The grid ignores leaves, so tree canopies stay open and keep fog and god rays; columns outside
 * the published grid fail open so distant terrain keeps its normal surface fog.
 */
public float weatherColumnOpen(float3 rebasedPos, WorldPush push) {
    float topY;
    if (!weatherRoofHeightAt(rebasedPos, push, topY)) {
        return 1.0;
    }
    float worldY = rebasedPos.y + push.rainOcclusion.y;
    return smoothstep(topY - 1.0, topY, worldY);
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
        return max(dimensionSkyRadiance(dir, state), float3(0.0));
    }
    float2 sunUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.sunDir), SKY_VIEW_BODY_SUN);
    float2 moonUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.moonDir), SKY_VIEW_BODY_MOON);
    float3 color = skyViewLut.SampleLevel(sunUv, 0.0).rgb
            + skyViewLut.SampleLevel(moonUv, 0.0).rgb;
    return max(color + state.airglowLuminance, float3(0.0));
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

// Blue-noise dither with a golden-ratio temporal rotation. The salt shifts the tile phase so the
// cloud march, the light march, and the two decks do not share one sample pattern. The tile is a
// resource-free constant, so this adds no descriptor or binding to the weather pass.
float weatherBlueNoiseJitter(uint2 pixel, uint frameIndex, uint salt) {
    uint2 p = pixel + uint2(salt * 13u, salt * 29u);
    uint index = ((p.y & 31u) << 5u) | (p.x & 31u);
    uint packed = WEATHER_BLUE_NOISE_32[index >> 2u];
    float blue = float((packed >> ((index & 3u) * 8u)) & 0xFFu) * (1.0 / 255.0);
    float temporal = frac(float(frameIndex & 1023u) * 0.61803398875
            + float(salt) * 0.271828);
    return frac(blue + temporal);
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
    float samples[4] = {};
    [loop]
    for (int i = 0; i < 4; ++i) {
        float2 samplePos;
        int samplePeriod;
        if (i == 0) {
            samplePos = domain * 0.5 + float2(19.7 + saltOffset, -3.1);
            samplePeriod = params.warpPeriod;
        } else if (i == 1) {
            samplePos = domain * 0.5 + float2(-7.3, 11.9 - saltOffset);
            samplePeriod = params.warpPeriod;
        } else if (i == 2) {
            samplePos = domain * 0.25 + float2(5.1, 9.7 + saltOffset);
            samplePeriod = params.clusterPeriod;
        } else {
            samplePos = domain * 0.25 + float2(-13.7, 3.3);
            samplePeriod = params.clusterPeriod;
        }
        samples[i] = weatherNoise2Periodic(samplePos, samplePeriod) - 0.5;
    }
    warped = domain + float2(samples[0], samples[1]) * 0.72 + float2(samples[2], samples[3]) * 1.45;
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

    float2 baseOffsets[2];
    baseOffsets[0] = params.high ? float2(-4.7, 7.3) : float2(7.7, 3.1);
    baseOffsets[1] = params.high ? float2(8.8, -2.1) : float2(-4.2, 9.3);
    float envNoises[2] = {};
    [loop]
    for (int i = 0; i < 2; ++i) {
        envNoises[i] = weatherNoise2Periodic(warped * 0.25 + baseOffsets[i], params.basePeriod);
    }
    float baseOffset = params.baseOffsetConst + params.baseOffsetAmp * envNoises[0];
    float topOffset = params.topOffsetConst + params.topOffsetAmp * envNoises[1];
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
    float2 clusterOffset = params.high ? float2(-8.3, 3.9) : float2(5.1, 9.7);
    float cluster = weatherFbm2PeriodicOctaves(
            domain * 0.25 + clusterOffset, params.clusterPeriod, octaves);
    float weatherMap = shape * params.mapShapeWeight + cluster * params.mapClusterWeight;
    float threshold = 1.0 - params.coverage;
    if (!params.high) {
        threshold -= params.thresholdStratus
                + params.thresholdCumulonimbus * smoothstep(0.56, 0.92, h);
    }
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
        float worley = weatherWorleyFbmPeriodicOctaves(
                warped * 2.0 + float2(11.3, -7.9), params.period * 2, 73, octaves);
        float topMask = smoothstep(params.worleyTopEdge0, params.worleyTopEdge1, h);
        float edgeMask = 1.0 - smoothstep(0.25, 0.78, body);
        float detailMask = max(topMask, edgeMask);
        worleyDetail = lerp(0.5, worley, detailMask * params.worleyStrength);
        cavity = (1.0 - worley) * detailMask * params.worleyStrength;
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

float weatherBroadCloudTransmittance(WorldPush push) {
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

public float2 weatherCloudMapCenterDomain(WorldPush push) {
    return weatherCloudDomainXZ(push.camOffset, push);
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

float3 weatherCloudMapSampleRefPoint(Sampler2D cloudTransmittanceMap, float3 refPoint,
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

float3 weatherCloudMapQueryPrepared(Sampler2D cloudTransmittanceMap, float3 p,
                                    WeatherCloudMapParams map, out bool valid) {
    valid = false;
    if (!map.active) {
        return float3(1.0);
    }
    float2 refDomain = p.xz + map.domainOffset + map.lightSlopeXZ * (map.refY - p.y);
    float2 delta = refDomain - map.centerDomain;
    delta -= round(delta * (1.0 / WEATHER_WORLD_PERIOD_BLOCKS)) * WEATHER_WORLD_PERIOD_BLOCKS;
    if (abs(delta.x) > map.limit || abs(delta.y) > map.limit) {
        return float3(1.0);
    }
    float2 uv = delta * map.invRadius + 0.5;
    valid = true;
    return saturate(cloudTransmittanceMap.SampleLevel(uv, 0.0).rgb);
}

float3 weatherCloudMapShadowQueryPrepared(Sampler2D cloudTransmittanceMap, float3 p,
                                          WeatherCloudMapParams map, out bool valid) {
    valid = false;
    if (p.y > map.refY + 4.0) {
        return float3(1.0);
    }
    return weatherCloudMapQueryPrepared(cloudTransmittanceMap, p, map, valid);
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

// Cloud shadow transmittance at p for terrain, fog sun lighting, and shafts: the map's combined
// transmittance scaled by the configured broad shadow strength, matching weatherCelestialTransmittance.
public float weatherCloudShadowTransmittanceAt(Sampler2D cloudTransmittanceMap, float3 p,
                                               float3 lightDir, WorldPush push) {
    if (!weatherCloudMapActive(push) || lightDir.y <= 1.0e-3) {
        return 1.0;
    }
    bool valid;
    float3 mapT = weatherCloudMapShadowQuery(cloudTransmittanceMap, p, lightDir, push, valid);
    if (!valid) {
        return 1.0;
    }
    return 1.0 - (1.0 - mapT.b) * weatherBroadShadowStrength(push);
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
public float weatherCelestialTransmittanceWorld(float3 p, float3 lightDir,
                                                Sampler2D cloudTransmittanceMap) {
    float stormTransmittance = weatherStormSunScale(worldPush);
    if (!weatherCloudsEnabled(worldPush)) {
        return stormTransmittance;
    }
    int lightSteps = weatherCloudLightBudget(worldPush);
    float cloudTransmittance;
    if (lightSteps <= 0) {
        cloudTransmittance = weatherBroadCloudTransmittance(worldPush);
    } else {
        bool mapValid = false;
        float3 mapT = float3(1.0);
        if (weatherCloudMapActive(worldPush)) {
            mapT = weatherCloudMapShadowQuery(cloudTransmittanceMap, p, lightDir, worldPush, mapValid);
        }
        float localTransmittance = mapValid
                ? mapT.b
                : weatherCloudLightTransmittance(p, lightDir, worldPush);
        cloudTransmittance = 1.0
                - (1.0 - localTransmittance) * weatherBroadShadowStrength(worldPush);
    }
    return saturate(cloudTransmittance * stormTransmittance);
}

public float weatherCelestialTransmittance(float3 p, float3 lightDir, WorldPush push,
                                           Sampler2D cloudTransmittanceMap) {
    return weatherCelestialTransmittanceWorld(p, lightDir, cloudTransmittanceMap);
}

float3 weatherCloudAmbient(WorldPush push, SkyState state, float3 dir, Sampler2D skyViewLut) {
    float3 zenith = weatherSkyAmbient(skyViewLut, float3(0.0, 1.0, 0.0), state);
    float3 view = weatherSkyAmbient(skyViewLut, dir, state);
    float3 ground = weatherSkyAmbient(skyViewLut, float3(0.0, -1.0, 0.0), state);
    float3 ambient = zenith * 0.58 + view * 0.27 + ground * 0.15;
    float storm = weatherStormAmount(push);
    ambient *= weatherStormSkyScale(push);
    ambient *= lerp(1.0, 0.58, storm);
    float snow = weatherSnowAmount(push);
    return ambient * lerp(float3(1.0), float3(0.94, 0.98, 1.06), snow * 0.60);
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
    float lightT;
    float ambientVisibility = 1.0;
    if (shading.budget <= 0) {
        lightT = shading.broadTransmittance;
    } else {
        bool mapValid = false;
        float3 mapT = float3(1.0);
        if (shading.map.active) {
            mapT = weatherCloudMapQueryPrepared(cloudTransmittanceMap, p, shading.map, mapValid);
        }
        if (mapValid) {
            ambientVisibility = lerp(0.86, 1.0, saturate(mapT.b));
        }
        int startDeck = (mapValid && high) ? 1 : 0;
        int endDeck = (mapValid && !high) ? 0 : 1;
        float accumT = (mapValid && !high) ? mapT.g : 1.0;
        [loop]
        for (int d = startDeck; d <= endDeck; ++d) {
            bool isHigh = (d == 1);
            int baseSteps = isHigh ? shading.highSteps : shading.lowSteps;
            int steps = (mapValid && shading.fastHigh)
                    ? min(baseSteps, isHigh ? 2 : 3)
                    : baseSteps;
            accumT *= weatherDeckLightTransmittancePrepared(p, shading.lightDir,
                    shading.frameIndex, isHigh ? highParams : lowParams, steps,
                    isHigh, shading.fastHigh, shading.budget, jitterPixel);
        }
        lightT = saturate(accumT);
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
    float slabH = saturate((p.y - shading.deckBaseY) / shading.deckThickness);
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
    // A near-horizontal ray can spend thousands of blocks inside one slab. Raising the shared budget to
    // roughly one base-noise cell per sample prevents the fixed vertical-ray budget from turning the
    // horizon into aliased bands. The split below keeps the two-deck total at this budget.
    int adaptiveTotal = clamp(int(ceil(max(span, 0.0) / WEATHER_CLOUD_BASE_CELL_BLOCKS)),
            1, WEATHER_CLOUD_MAX_STEPS);
    total = max(total, adaptiveTotal);
    // The quality tier scales the combined configured/adaptive budget before the two-deck split so
    // the horizon rule and deck proportions stay intact at every tier.
    int quality = clamp(int(push.weatherFogExtra.w), 0, 2);
    if (quality == 0) {
        total = max(8, (total + 1) / 2);
    } else if (quality == 2) {
        // Fast-high trades the doubled High sample count for map-assisted lighting and two-octave
        // noise so High stays close to the Medium march cost.
        total = weatherCloudFastHigh(push) ? total : min(WEATHER_CLOUD_MAX_STEPS, total * 2);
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
                                             Sampler2D cloudTransmittanceMap, uint2 pixel) {
    return weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread, tMax, high, includeFog,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, pixel);
}

public WeatherCloudSample weatherMarchDeck(float3 ro, float3 rd, WorldPush push, SkyState state,
                                           CelestialLight light, float rayConeSpread, float tMax,
                                           bool high, Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                           Sampler2D cloudTransmittanceMap) {
    return weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread, tMax, high, true,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, DispatchRaysIndex().xy);
}

[noinline]
WeatherCloudSample weatherMarchDeckInternalAt(float3 ro, float3 rd, SkyState state,
                                              CelestialLight light, float rayConeSpread, float tMax,
                                              bool high, bool includeFog, Sampler2D skyViewLut,
                                              uint64_t dynamicLightAddr,
                                              Sampler2D cloudTransmittanceMap, uint2 pixel) {
    WorldPush push = worldPush;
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
    bool cheap = weatherCloudFastHigh(push);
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

    [loop]
    for (int i = 0; i < steps; i++) {
        float density = weatherCloudDensityPrepared(p, cloudParams, true, cheap);
        float fogDensity = 0.0;
        float caveDensity = 0.0;
        float mistDensity = 0.0;
        if (fogOn && t <= fogLimit) {
            weatherFogSigmas(p, worldPush, fogDensityBase, fogBaseY, fogFalloff, fogDensityScale,
                    fogDensity, caveDensity);
            if (mistOn) {
                mistDensity = ambientMistSigmaAt(p, worldPush.flags, worldPush.ambientEffectsAddr);
            }
        }
        if (density <= 1.0e-4 && fogDensity <= 1.0e-6 && caveDensity <= 1.0e-6 && mistDensity <= 1.0e-6) {
            p += step;
            t += dt;
            continue;
        }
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

/** Low-deck convenience wrapper retained for callers that only need the main cumulus layer. */
public WeatherCloudSample weatherMarchClouds(float3 ro, float3 rd, WorldPush push, SkyState state,
                                             CelestialLight light, float rayConeSpread,
                                             Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                             Sampler2D cloudTransmittanceMap) {
    return weatherMarchDeck(ro, rd, push, state, light, rayConeSpread, 10000.0, false,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap);
}

float3 weatherFogAmbientSource(WorldPush push, SkyState state, float3 rd, Sampler2D skyViewLut) {
    float3 ambient = weatherSkyAmbient(skyViewLut, rd, state);
    if (state.skyMode != SKY_MODE_EARTH) {
        // Dimension skies have no terrestrial storm, snow, or twilight cycle; keep the same clear-sky
        // ambient balance as Earth's weatherless fog source.
        return min(max(ambient * 0.90, float3(0.0)), float3(HALF_MAX));
    }
    float storm = weatherStormAmount(push);
    ambient *= weatherStormSkyScale(push);
    ambient *= lerp(1.0, 0.60, storm);
    float snow = weatherSnowAmount(push);
    float3 color = ambient * (0.42 + 0.48 * weatherStormSunScale(push));
    color *= lerp(1.0, 0.72, storm * 0.55);
    color = weatherStormTint(push, color);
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
    float phase = weatherPhase(dot(rd, light.dir), 0.45);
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
    float3 localBt709 = acesCgToBt709(local * (WEATHER_INV_PI * 2.5));
    float3 ambient = float3(0.0022, 0.0024, 0.0028) * lerp(1.0, 0.45, storm);
    if (weatherLightningActive(push)) {
        ambient += weatherLightningIlluminance(push) * 0.012;
    }
    return min(max(ambient + localBt709, float3(0.0)), float3(HALF_MAX));
}

public static const int WEATHER_LOCAL_LIGHT_STATIC_MAX = 3;
public static const int WEATHER_LOCAL_LIGHT_DYNAMIC_MAX = 5;
public static const int WEATHER_LOCAL_LIGHT_SPAN_MAX = 16;
public static const int WEATHER_LOCAL_LIGHT_SPAN_PER_CELL = 2;
public static const int WEATHER_LOCAL_LIGHT_QUERY_INTERVAL_MAX = 11;
public static const float WEATHER_LOCAL_LIGHT_RADIUS = 20.0;
public static const float WEATHER_LOCAL_LIGHT_QUERY_RADIUS = 36.0;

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
    public float3 pos;         // terrain rebase space
    public float3 intensity;   // ACEScg luminous intensity (cd)
    public float3 normal;      // emitter normal for static rectangle lights; zero for isotropic points
    public float radius;
    public float sourceRadius;
    public float weight;
    public bool areaLight;
    public bool excludeSelf;   // held dynamic lights use the no-self shadow cull mask
};

public struct WeatherLocalLightSet {
    public WeatherLocalLight staticLights[WEATHER_LOCAL_LIGHT_STATIC_MAX];
    public WeatherLocalLight dynamicLights[WEATHER_LOCAL_LIGHT_DYNAMIC_MAX];
    public int staticCount;
    public int dynamicCount;
};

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

void weatherInsertStaticLight(inout WeatherLocalLightSet set, WeatherLocalLight cand) {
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

// Collects static emitter rectangle candidates around one query point. The dense light grid cell
// at the query coordinate only covers sections within +/-2 sections, which misses lights in the
// outer 32..36 block shell near a cell boundary; querying the 2x2x2 cells at offsets {-1,+1} on
// each axis covers +/-3 sections in every direction. Section spans are de-duplicated by their
// first light index; each cell contributes at most WEATHER_LOCAL_LIGHT_SPAN_PER_CELL spans and the
// total is capped at WEATHER_LOCAL_LIGHT_SPAN_MAX unique spans, each inspecting up to eight lights,
// so one dense cell cannot starve the other neighbor cells and per-query cost stays bounded.
// Selection weight uses distance to the fog ray segment so multi-point queries remain comparable
// across the march.
[noinline]
void weatherGatherStaticLightsAt(inout WeatherLocalLightSet set, float3 query, float3 ro, float3 rd,
                                 float start, float end, float4 lightRebase, float4 lightGridOrigin,
                                 int4 lightGridDims, uint totalLightCount) {
    WeatherLocalLightBuffers buffers = weatherLocalLightBuffers;
    if (buffers.lightBufAddr == 0 || buffers.lightGridCellAddr == 0 || buffers.lightGridSpanAddr == 0
            || totalLightCount == 0u || lightGridOrigin.w <= 0.0
            || lightGridDims.x <= 0 || lightGridDims.y <= 0 || lightGridDims.z <= 0) {
        return;
    }
    float queryRadiusSq = WEATHER_LOCAL_LIGHT_QUERY_RADIUS * WEATHER_LOCAL_LIGHT_QUERY_RADIUS;
    int3 baseCoord = int3(floor((query - lightGridOrigin.xyz) / lightGridOrigin.w));
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(buffers.lightGridSpanAddr);
    ConstPtr<Light> lightBuf = ConstPtr<Light>(buffers.lightBufAddr);
    uint seenFirst[WEATHER_LOCAL_LIGHT_SPAN_MAX] = {};
    int seenCount = 0;
    [loop]
    for (int corner = 0; corner < 8; ++corner) {
        int cx = (corner & 1) != 0 ? 1 : -1;
        int cy = (corner & 2) != 0 ? 1 : -1;
        int cz = (corner & 4) != 0 ? 1 : -1;
        int3 coord = baseCoord + int3(cx, cy, cz);
        if (coord.x < 0 || coord.y < 0 || coord.z < 0
                || coord.x >= lightGridDims.x || coord.y >= lightGridDims.y
                || coord.z >= lightGridDims.z) {
            continue;
        }
        uint linear = (uint(coord.z) * uint(lightGridDims.y) + uint(coord.y))
                * uint(lightGridDims.x) + uint(coord.x);
        LightGridCell cell = ConstPtr<LightGridCell>(buffers.lightGridCellAddr)[linear];
        if (cell.spanCount == 0u) {
            continue;
        }
        uint spanLimit = min(cell.spanCount, uint(WEATHER_LOCAL_LIGHT_SPAN_PER_CELL));
        [loop]
        for (uint k = 0u; k < spanLimit; ++k) {
            if (seenCount >= WEATHER_LOCAL_LIGHT_SPAN_MAX) {
                break;
            }
            uint si = min((k * cell.spanCount) / spanLimit, cell.spanCount - 1u);
            LightGridSpan spanEntry = spans[cell.spanOffset + si];
            uint firstLight = spanEntry.firstLight;
            uint lightCount = spanEntry.packedLightCounts & 0xFFFFu;
            if (lightCount == 0u || firstLight >= totalLightCount) {
                continue;
            }
            bool alreadySeen = false;
            [loop]
            for (int s = 0; s < seenCount; ++s) {
                if (seenFirst[s] == firstLight) {
                    alreadySeen = true;
                    break;
                }
            }
            if (alreadySeen) {
                continue;
            }
            seenFirst[seenCount] = firstLight;
            seenCount++;
            uint inspect = min(lightCount, 8u);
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
                float segT = clamp(dot(pos - ro, rd), start, end);
                float3 segDelta = pos - (ro + rd * segT);
                float segDistSq = dot(segDelta, segDelta);
                WeatherLocalLight cand;
                cand.pos = pos;
                cand.intensity = le * area;
                cand.normal = normal;
                cand.radius = WEATHER_LOCAL_LIGHT_RADIUS;
                cand.sourceRadius = clamp(0.5 * sqrt(area), 0.15, 1.0);
                cand.weight = lum * area / max(segDistSq, 1.0);
                cand.areaLight = true;
                cand.excludeSelf = false;
                weatherInsertStaticLight(set, cand);
            }
        }
    }
}

// Collects nearby active dynamic lights once per fog march by distance to the ray segment, so a
// light near any sample along a 192-512 block segment is found regardless of static query points.
// Up to 64 entries (the default dynamic-light pool capacity) are inspected and the nearest five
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
    float queryRadiusSq = WEATHER_LOCAL_LIGHT_QUERY_RADIUS * WEATHER_LOCAL_LIGHT_QUERY_RADIUS;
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
        if (distSq > queryRadiusSq) {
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
        cand.weight = lum / max(distSq, 1.0);
        cand.areaLight = false;
        cand.excludeSelf = (l.flags & (1u << 3u)) != 0u;
        weatherInsertDynamicLight(set, cand);
    }
}

// Gathers static candidates evenly along the whole fog segment with query spacing at most
// 2 * sqrt(queryRadius^2 - lightRadius^2) (~59.9 blocks for a 36-block query radius and 20-block
// light radius), so every light within range of the segment is covered by at least one query.
// Twelve query points cover up to ~658 blocks, including the default 512-block fog range and the
// 648-block range; longer configured ranges are capped at 12 points. Segments up to 32 blocks use
// one midpoint query. Dynamic lights are gathered once by distance to the full segment.
[noinline]
WeatherLocalLightSet weatherGatherLocalLights(float3 ro, float3 rd, float start, float end,
                                              float4 lightRebase, float4 lightGridOrigin,
                                              int4 lightGridDims, uint totalLightCount,
                                              uint dynamicCount, bool dynamicLightsOn,
                                              uint64_t dynamicLightAddr) {
    WeatherLocalLightSet set;
    set.staticCount = 0;
    set.dynamicCount = 0;
    float span = max(end - start, 0.0);
    float spacing = 2.0 * sqrt(max(WEATHER_LOCAL_LIGHT_QUERY_RADIUS * WEATHER_LOCAL_LIGHT_QUERY_RADIUS
            - WEATHER_LOCAL_LIGHT_RADIUS * WEATHER_LOCAL_LIGHT_RADIUS, 1.0));
    int intervals = span <= 32.0 ? 0
            : min(int(ceil(span / spacing)), WEATHER_LOCAL_LIGHT_QUERY_INTERVAL_MAX);
    int queryCount = intervals <= 0 ? 1 : (intervals + 1);
    [loop]
    for (int i = 0; i < queryCount; ++i) {
        float t = intervals <= 0 ? (start + span * 0.5)
                : (start + span * float(i) / float(intervals));
        weatherGatherStaticLightsAt(set, ro + rd * t, ro, rd, start, end,
                lightRebase, lightGridOrigin, lightGridDims, totalLightCount);
    }
    weatherGatherDynamicLightsOnSegment(set, ro, rd, start, end, dynamicCount, dynamicLightsOn,
            dynamicLightAddr);
    return set;
}

// In-scattered BT.709 radiance from the gathered local lights at one fog sample. Each light is
// modulated by its range window, emitter-normal cosine for area emitters, a forward-scattering
// phase function, and endpoint extinction over the light-to-sample distance. Every accepted
// candidate traces a shadow ray (held dynamic lights with the no-self cull mask) so occluded
// lights never contribute unshadowed; only samples inside a light's source-exclusion sphere skip
// the ray, matching the dynamic-light NEE exclusion contract. Candidate counts are 2 (Low),
// 3 (Medium), and 4 (High) split across the nearest static and dynamic lights.
public float3 weatherLocalLightSource<T : IWeatherShadowTracer>(
        float3 p, float3 rd, WorldPush push, WeatherLocalLightSet set,
        float sigma, int quality, T tracer) {
    float strength = weatherLocalLightConesStrength(push);
    if (strength <= 1.0e-4 || (set.staticCount <= 0 && set.dynamicCount <= 0)) {
        return float3(0.0);
    }
    int maxStatic = quality <= 0 ? 1 : 2;
    int maxDynamic = quality <= 0 ? 1 : (quality == 1 ? 1 : 2);
    int staticCount = min(set.staticCount, maxStatic);
    int dynamicCount = min(set.dynamicCount, maxDynamic);
    int count = staticCount + dynamicCount;
    float3 sum = float3(0.0);
    [loop]
    for (int i = 0; i < count; ++i) {
        WeatherLocalLight l = i < staticCount
                ? set.staticLights[i] : set.dynamicLights[i - staticCount];
        float3 toLight = l.pos - p;
        float distSq = dot(toLight, toLight);
        float radius = max(l.radius, 0.01);
        if (distSq <= 1.0e-6 || distSq >= radius * radius) {
            continue;
        }
        float dist = sqrt(distSq);
        float3 wi = toLight / dist;
        float cosLight = l.areaLight ? saturate(dot(l.normal, -wi)) : 1.0;
        if (cosLight <= 0.0) {
            continue;
        }
        float window = 1.0 - smoothstep(0.72, 1.0, dist / radius);
        if (window <= 0.0) {
            continue;
        }
        float phase = 0.35 * WEATHER_INV_PI + 0.65 * weatherPhase(dot(wi, rd), 0.55);
        float sourceRadius = max(l.sourceRadius, 0.05);
        float scatterDist = max(dist, sourceRadius);
        float pathExtinction = exp(-min(sigma * scatterDist, 20.0));
        float3 contribution = l.intensity
                * (window * cosLight * phase * pathExtinction / (scatterDist * scatterDist));
        float lum = dot(contribution, ACESCG_LUMA);
        if (!(lum > 1.0e-4)) {
            continue;
        }
        float shadowMax = dist - sourceRadius - 0.05;
        if (shadowMax > 0.02) {
            VisibilityResult vis = tracer.traceWeatherShadow(p + wi * 0.05, wi, shadowMax,
                    l.excludeSelf);
            contribution *= vis.transmittance;
        }
        sum += contribution;
    }
    sum *= strength;
    return min(max(acesCgToBt709(sum), float3(0.0)), float3(HALF_MAX));
}

public bool weatherGodRaysEnabled(WorldPush push) {
    return push.weatherGodRays.x > 0.5
            && push.weatherGodRays.z > 1.0e-4
            && push.weatherGodRays.y >= 0.0;
}

public float weatherShaftPhase(float cosTheta) {
    return 0.82 * weatherPhase(cosTheta, 0.68) + 0.18 * weatherPhase(cosTheta, -0.25);
}

public float weatherShaftTransmittance(WorldPush push) {
    float transmittance = weatherStormSunScale(push);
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
    float transmittance = weatherStormSunScale(push);
    if (weatherCloudsEnabled(push)) {
        float shadow = 1.0;
        bool mapValid = false;
        if (weatherCloudMapActive(push) && lightDir.y > 1.0e-3) {
            float3 mapT = weatherCloudMapShadowQuery(cloudTransmittanceMap, p, lightDir, push, mapValid);
            if (mapValid) {
                shadow = 1.0 - (1.0 - mapT.b) * weatherBroadShadowStrength(push);
            }
        }
        transmittance *= mapValid
                ? lerp(1.0, shadow, 0.65)
                : lerp(1.0, weatherBroadCloudTransmittance(push), 0.65);
    }
    return saturate(transmittance);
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
    int steps = 4 + quality * 4;
    float dt = (end - start) / float(steps);
    float baseY = weatherFogBaseY(push);
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(push, state);
    bool surfaceOn = weatherFogEnabled(push);
    bool caveOn = push.weatherFogExtra.z > 0.0;
    bool shafts = allowGodRays && weatherGodRaysEnabled(push)
            && dot(light.illuminance, float3(0.2126, 0.7152, 0.0722)) > 0.0;
    float jitter = quality > 0
            ? weatherHash13(ro * 0.37 + rd * 13.1 + float(push.frameIndex & 1023u) * 0.618)
            : 0.5;
    float3 fogMid = ro + rd * ((start + end) * 0.5);
    float3 fogSource = float3(0.0);
    if (surfaceOn) {
        if (shafts) {
            // The shadowed shaft march supplies single scattering; a fraction of the directional sun
            // term remains as isotropic multiple-scatter fill so canopy shadows keep readable ambient
            // instead of collapsing to the sky-only floor.
            float phase = weatherPhase(dot(rd, light.dir), 0.45);
            float3 sunFill = light.illuminance * (WEATHER_INV_PI + phase * 0.24)
                    * weatherStormSunScale(push) * 0.075;
            sunFill *= weatherCloudShadowTransmittanceAt(cloudTransmittanceMap, fogMid, light.dir,
                    push);
            fogSource = min(weatherFogAmbientSource(push, state, rd, skyViewLut) + sunFill, float3(HALF_MAX));
        } else {
            fogSource = weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap,
                    fogMid);
        }
    }
    bool mistOn = ambientMistActive(push);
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
    float3 caveSource = caveOn
            ? weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, !localDynamicActive)
            : float3(0.0);
    float3 mistSource = float3(0.0);
    if (mistOn) {
        float3 baseMist = surfaceOn ? fogSource
                : weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid);
        mistSource = min(baseMist + weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, !localDynamicActive) * 0.65,
                float3(HALF_MAX));
    }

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
        float stepT = exp(-min(sigma * dt, 60.0));
        float3 source = (fogSource * surfaceSigma + caveSource * caveSigma + mistSource * mistSigma) / sigma;
        if (localLightActive) {
            source += weatherLocalLightSource(p, rd, push, localLights, sigma, quality, tracer);
        }
        color += transmittance * source * (1.0 - stepT);
        transmittance *= stepT;
        if (transmittance < 0.01) {
            transmittance = 0.0;
            break;
        }
    }

    // Analytic exponential tail past the marched range: keeps distant terrain fading into the same
    // surface haze instead of ending fog abruptly at weatherFog.w. Sample count follows fog quality.
    if (surfaceOn && (push.flags & WORLD_FLAG_FOG_TAIL) != 0u && tMax > fogLimit + 1.0e-3) {
        float tailLimit = max(fogLimit, 512.0);
        float tailEnd = min(tMax, fogLimit + tailLimit);
        float tailLen = tailEnd - fogLimit;
        int tailSamples = 2 + quality * 2;
        float tailDt = tailLen / float(tailSamples);
        [loop]
        for (int j = 0; j < tailSamples; j++) {
            float t = fogLimit + (float(j) + 0.5) * tailDt;
            float3 p = ro + rd * t;
            float surfaceSigma;
            float caveSigma;
            weatherFogSigmas(p, push, densityBase, baseY, falloff, densityScale,
                    surfaceSigma, caveSigma);
            if (surfaceSigma <= 1.0e-7) {
                continue;
            }
            float stepT = exp(-min(surfaceSigma * tailDt, 60.0));
            color += transmittance * fogSource * (1.0 - stepT);
            transmittance *= stepT;
            if (transmittance < 0.01) {
                transmittance = 0.0;
                break;
            }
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
                                          Sampler2D cloudTransmittanceMap) {
    WorldPush push = worldPush;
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
    int steps = 4 + quality * 4;
    float dt = (end - start) / float(steps);
    float baseY = weatherFogBaseY(push);
    float densityBase = max(push.weatherFog.x, 0.0);
    float falloff = max(push.weatherFog.z, 0.0);
    float densityScale = weatherFogTimeScale(push, state);
    bool surfaceOn = weatherFogEnabled(push);
    bool caveOn = push.weatherFogExtra.z > 0.0;
    float jitter = quality > 0
            ? weatherHash13(ro * 0.37 + rd * 13.1 + float(push.frameIndex & 1023u) * 0.618)
            : 0.5;
    float3 fogMid = ro + rd * ((start + end) * 0.5);
    float3 fogSource = surfaceOn
            ? weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid)
            : float3(0.0);
    bool mistOn = ambientMistActive(push);
    float3 caveSource = caveOn
            ? weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, true)
            : float3(0.0);
    float3 mistSource = float3(0.0);
    if (mistOn) {
        float3 baseMist = surfaceOn ? fogSource
                : weatherFogSource(push, state, light, rd, skyViewLut, cloudTransmittanceMap, fogMid);
        mistSource = min(baseMist + weatherCaveDustSource(push, state, rd, fogMid, dynamicLightAddr, true) * 0.65,
                float3(HALF_MAX));
    }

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
        float tailLimit = max(fogLimit, 512.0);
        float tailEnd = min(tMax, fogLimit + tailLimit);
        float tailLen = tailEnd - fogLimit;
        int tailSamples = 2 + quality * 2;
        float tailDt = tailLen / float(tailSamples);
        [loop]
        for (int j = 0; j < tailSamples; j++) {
            float t = fogLimit + (float(j) + 0.5) * tailDt;
            float3 p = ro + rd * t;
            float surfaceSigma;
            float caveSigma;
            weatherFogSigmas(p, push, densityBase, baseY, falloff, densityScale,
                    surfaceSigma, caveSigma);
            if (surfaceSigma <= 1.0e-7) {
                continue;
            }
            float stepT = exp(-min(surfaceSigma * tailDt, 60.0));
            color += transmittance * fogSource * (1.0 - stepT);
            transmittance *= stepT;
            if (transmittance < 0.01) {
                transmittance = 0.0;
                break;
            }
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
                                            Sampler2D cloudTransmittanceMap) {
    if (t1 <= t0) {
        return media;
    }
    WeatherFogSample fog = weatherMarchFogSecondary(ro, rd, t0, t1, state, light,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap);
    media.color = fog.color + fog.transmittance * media.color;
    media.transmittance *= fog.transmittance;
    return media;
}

WeatherMediaSample weatherApplyDeck(WeatherMediaSample media, WeatherCloudSample deck) {
    media.color = deck.color + deck.transmittance * media.color;
    media.transmittance *= deck.transmittance;
    return media;
}

/**
 * Composite the two decks and the height fog over one camera-to-background segment. Decks are clipped
 * to {@code tMax}; a finite segment therefore lets cloud and fog in-scatter occlude terrain as well as
 * sky. Fog inside a deck interval is integrated by the deck march itself, while the segments around the
 * decks are filled here in far-to-near order so no height range is counted twice or skipped.
 */
WeatherMediaSample weatherCompositeMediaAt<T : IWeatherShadowTracer>(
                                         WeatherMediaSample media, float3 ro, float3 rd, float tMax,
                                         WorldPush push, SkyState state, CelestialLight light,
                                         float rayConeSpread, bool allowGodRays,
                                         Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                         Sampler2D cloudTransmittanceMap, uint2 jitterPixel,
                                         T tracer) {
    tMax = max(tMax, 0.0);
    float fogLimit = min(max(push.weatherFog.w, 0.0), tMax);
    WeatherCloudSample rawDecks[2] = {};
    [loop]
    for (int d = 0; d < 2; ++d) {
        rawDecks[d] = weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread,
                tMax, d == 1, true, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, jitterPixel);
    }
    WeatherCloudSample low = rawDecks[0];
    WeatherCloudSample high = rawDecks[1];

    WeatherCloudSample decks[2] = { low, high };
    int deckCount = 0;
    if (low.intersects && high.intersects) {
        deckCount = 2;
        if (low.entryDistance <= high.entryDistance) {
            decks[0] = low;
            decks[1] = high;
        } else {
            decks[0] = high;
            decks[1] = low;
        }
    } else if (low.intersects) {
        deckCount = 1;
        decks[0] = low;
    } else if (high.intersects) {
        deckCount = 1;
        decks[0] = high;
    }

    [loop]
    for (int step = deckCount; step >= 0; --step) {
        float segStart = step > 0 ? decks[step - 1].exitDistance : 0.0;
        float segEnd = step == deckCount ? fogLimit : decks[step].entryDistance;
        media = weatherApplyFog(media, ro, rd, segStart, segEnd, push, state, light,
                allowGodRays, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, tracer);
        if (step > 0) {
            media = weatherApplyDeck(media, decks[step - 1]);
        }
    }
    return media;
}

/**
 * Composite weather over a finite segment that ends at a surface. The returned in-scattered color and
 * transmittance multiply the surface contribution in the caller's path throughput.
 */
public WeatherMediaSample weatherCompositeSegmentAt<T : IWeatherShadowTracer>(
                                                  float3 ro, float3 rd, float tMax, WorldPush push,
                                                  SkyState state, CelestialLight light,
                                                  float rayConeSpread, bool allowGodRays,
                                                  Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                                  Sampler2D cloudTransmittanceMap,
                                                  uint2 jitterPixel, T tracer) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    return weatherCompositeMediaAt(media, ro, rd, tMax, push, state, light, rayConeSpread,
            allowGodRays, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, jitterPixel, tracer);
}

public WeatherMediaSample weatherCompositeSegment<T : IWeatherShadowTracer>(
                                                  float3 ro, float3 rd, float tMax, WorldPush push,
                                                  SkyState state, CelestialLight light,
                                                  float rayConeSpread, bool allowGodRays,
                                                  Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                                  Sampler2D cloudTransmittanceMap, T tracer) {
    return weatherCompositeSegmentAt(ro, rd, tMax, push, state, light, rayConeSpread, allowGodRays,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, DispatchRaysIndex().xy, tracer);
}

/**
 * Secondary-ray weather composite (clouds + height fog + cave dust + mist, without shadowed local
 * light cones or shafts). Keeps reflected and indirect segments visually consistent with primary
 * clouds and fog while keeping shadow traversal out of secondary media evaluation.
 */
public WeatherMediaSample weatherCompositeSecondarySegmentAt(float3 ro, float3 rd, float tMax,
                                                             WorldPush push, SkyState state,
                                                             CelestialLight light,
                                                             float rayConeSpread,
                                                             Sampler2D skyViewLut,
                                                             uint64_t dynamicLightAddr,
                                                             Sampler2D cloudTransmittanceMap,
                                                             uint2 jitterPixel) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    tMax = max(tMax, 0.0);
    float fogLimit = min(max(push.weatherFog.w, 0.0), tMax);
    WeatherCloudSample rawDecks[2] = {};
    [loop]
    for (int d = 0; d < 2; ++d) {
        rawDecks[d] = weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread,
                tMax, d == 1, true, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, jitterPixel);
    }
    WeatherCloudSample low = rawDecks[0];
    WeatherCloudSample high = rawDecks[1];

    WeatherCloudSample decks[2] = { low, high };
    int deckCount = 0;
    if (low.intersects && high.intersects) {
        deckCount = 2;
        if (low.entryDistance <= high.entryDistance) {
            decks[0] = low;
            decks[1] = high;
        } else {
            decks[0] = high;
            decks[1] = low;
        }
    } else if (low.intersects) {
        deckCount = 1;
        decks[0] = low;
    } else if (high.intersects) {
        deckCount = 1;
        decks[0] = high;
    }

    [loop]
    for (int step = deckCount; step >= 0; --step) {
        float segStart = step > 0 ? decks[step - 1].exitDistance : 0.0;
        float segEnd = step == deckCount ? fogLimit : decks[step].entryDistance;
        media = weatherApplyFogSecondary(media, ro, rd, segStart, segEnd, push, state, light,
                skyViewLut, dynamicLightAddr, cloudTransmittanceMap);
        if (step > 0) {
            media = weatherApplyDeck(media, decks[step - 1]);
        }
    }
    return media;
}

/**
 * Composite only the volumetric cloud decks over a finite segment, leaving fog and cave dust to the
 * caller's precomputed half-resolution fog media. Decks are clipped to {@code tMax} and composited
 * far-to-near exactly like {@link #weatherCompositeMediaAt}.
 */
WeatherMediaSample weatherCompositeMediaCloudOnlyAt(WeatherMediaSample media, float3 ro, float3 rd,
                                                    float tMax, WorldPush push, SkyState state,
                                                    CelestialLight light, float rayConeSpread,
                                                    Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                                    Sampler2D cloudTransmittanceMap,
                                                    uint2 jitterPixel) {
    tMax = max(tMax, 0.0);
    WeatherCloudSample rawDecks[2] = {};
    [loop]
    for (int d = 0; d < 2; ++d) {
        rawDecks[d] = weatherMarchDeckInternalAt(ro, rd, state, light, rayConeSpread,
                tMax, d == 1, false, skyViewLut, dynamicLightAddr, cloudTransmittanceMap, jitterPixel);
    }
    WeatherCloudSample low = rawDecks[0];
    WeatherCloudSample high = rawDecks[1];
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
                                                             uint2 jitterPixel) {
    WeatherMediaSample media;
    media.color = float3(0.0);
    media.transmittance = 1.0;
    return weatherCompositeMediaCloudOnlyAt(media, ro, rd, tMax, push, state, light, rayConeSpread,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, jitterPixel);
}

public WeatherMediaSample weatherCompositeSegmentCloudOnly(float3 ro, float3 rd, float tMax, WorldPush push,
                                                           SkyState state, CelestialLight light,
                                                           float rayConeSpread, Sampler2D skyViewLut,
                                                           uint64_t dynamicLightAddr,
                                                           Sampler2D cloudTransmittanceMap) {
    return weatherCompositeSegmentCloudOnlyAt(ro, rd, tMax, push, state, light, rayConeSpread,
            skyViewLut, dynamicLightAddr, cloudTransmittanceMap, DispatchRaysIndex().xy);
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

/**
 * Composite the two decks and the height fog in camera-to-background order. The caller has already
 * attenuated the clear sky by weatherStormSkyScale() and the celestial discs by
 * weatherStormSunScale(); this function owns only the participating media. Building from the far side
 * backward keeps opacity energy-conserving even when the camera sits between or inside the decks.
 */
public float3 weatherCompositeSky<T : IWeatherShadowTracer>(
                                  float3 background, float3 ro, float3 rd, WorldPush push,
                                  SkyState state, CelestialLight light, float rayConeSpread,
                                  bool allowGodRays, Sampler2D skyViewLut, uint64_t dynamicLightAddr,
                                  Sampler2D cloudTransmittanceMap, T tracer) {
    WeatherMediaSample media;
    media.color = background;
    media.transmittance = 1.0;
    media = weatherCompositeMediaAt(media, ro, rd, 10000.0, push, state, light, rayConeSpread,
            allowGodRays, skyViewLut, dynamicLightAddr, cloudTransmittanceMap,
            DispatchRaysIndex().xy, tracer);
    return media.color;
}
