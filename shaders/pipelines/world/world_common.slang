// Shared definitions for all ray-tracing stages. The generateShaderRecords task generates typed Java
// records and serializers from Slang reflection.
module world_common;

// Read-only device pointer with explicit std430 layout. The layout parameter is LOAD-BEARING: a bare
// Ptr<T> gets Slang's "natural" layout (no vec4 16-byte alignment → e.g. WorldPush.sunDir lands at 200
// instead of the Java writer's 208, silently reading garbage) and additionally requires the
// scalarBlockLayout device feature. Keep std430 unless RtDeviceBringup explicitly enables that feature;
// this alias is the single layout switch and generated Java serialization stays in lock-step.
public typealias ConstPtr<T> = Ptr<T, Access.Read, AddressSpace.Device, Std430DataLayout>;
public typealias DevicePtr<T> = Ptr<T, Access.ReadWrite, AddressSpace.Device, Std430DataLayout>;

// Push constant block. The hot inline lanes avoid dereferencing WorldPush for values that are read in
// hit shaders or used for raygen control flow — every 64-bit device address lives here for exactly that
// reason, rather than behind the worldPushAddr indirection. tableAddr/entityTableAddr/materialTableAddr
// are read in world.rahit/world.rchit, which never load WorldPush at all; the light-buffer addresses are
// only read in world.rgen, which loads WorldPush anyway, but keeping every Addr in one place means there
// is exactly one struct to check when adding a new device buffer, instead of two.
public struct WorldPushConstants {
    public uint64_t worldPushAddr;
    public uint64_t tableAddr;
    public uint64_t entityTableAddr;
    public uint64_t materialTableAddr;
    public uint64_t lightBufAddr;        // RIS emitter-NEE global light buffer (0 = none published)
    public uint64_t lightAliasAddr;      // power-weighted O(1) alias table (0 = uniform fallback)
    public uint64_t lightLocalAliasAddr; // power aliases relative to each section's range
    public uint64_t lightGridCellAddr;   // dense light grid cell headers (0 = global proposals only)
    public uint64_t lightGridSpanAddr;   // packed weighted section spans referenced by cell headers
    public uint64_t pathQueueAddr;       // packed primary -> indirect continuation records
    public uint frameIndex;
    public uint64_t dynamicLightAddr;    // packed DynamicLight records (0 = dynamic lights disabled)
    public uint64_t terrainLodAddr;      // packed Section records for far-LOD instances (0 = no LOD)
    public uint64_t reservoirPrevAddr;   // ReSTIR DI ping-pong history reservoirs (0 = no history)
    public uint64_t reservoirCurrAddr;   // ReSTIR DI ping-pong current-frame reservoirs (0 = disabled)
    // bit0 enabled, bits1..2 quality (0 Low / 1 Medium / 2 High), bit3 reset history,
    // bit4 tile candidate pool active, bit5 disocclusion candidate boost,
    // bit6 spatial visibility reuse check
    public uint     restirConfig;
    public uint64_t risPoolAddr;         // tile RIS candidate pool entries (0 = per-pixel proposal path)
    public float    restirSpatialNormalCos;  // spatial reuse normal dot threshold (0..1)
    public float    restirSpatialDepthScale; // spatial reuse relative depth tolerance
    public uint64_t restirGiPrevAddr;    // ReSTIR GI ping-pong history reservoirs (0 = no history)
    public uint64_t restirGiCurrAddr;    // ReSTIR GI ping-pong current-frame reservoirs (0 = disabled)
    // bit0 enabled, bits1..2 quality (0 Low / 1 Medium / 2 High), bit3 reset history,
    // bit4 full-resolution GI reservoirs, bit5 disocclusion candidate boost,
    // bit6 spatial/temporal visibility ray validation
    public uint     restirGiConfig;
};

// Minimal push block for the compute passes that only need to dereference the frame's WorldPush: the sky
// LUT bakes read sun/moon/look state from the same BDA slot the trace does, so there is exactly one
// per-frame source of sky state and no way for the LUT and the frame it shades to disagree.
public struct PushAddr {
    public uint64_t worldPushAddr;
};

// Block-breaking overlay entry: xyz = breaking block position (rebased, same space as gl_WorldRay*),
// w = bindless entityAlbedoTex slot of the destroy-stage texture.
public struct BreakEntry {
    public int4 posSlot;
};

// Per-frame world data, read through a 64-bit device address. WorldPushData.java is generated from this
// reflected type, including its serializer, byte size, vector/matrix types, and fixed-array capacities.
public struct WorldPush {
    public float4x4 invViewProj;
    public float3   camOffset;
    public uint     frameIndex;
    public float4x4 prevViewProj;
    public float3   camDelta;
    public uint     spp;
    public float2   jitter;
    // bit0 submerged, bit4 waves, bit8 clouds, bit9 fog, bit10 snow, bit11 realistic rain,
    // bit12 rain wetness, bit13 dynamic lights, bit14 terrain LOD, bit15 dynamic-light fade active,
    // bit16 analytic fog tail past weatherFog.w, bit17 underwater shafts/refraction blur/depth fill,
    // bit18 per-hit sky-visibility probe for secondary wetness, bit19 per-sprite tail mip atlas,
    // bit20 dielectric emission, bit21 dielectric GGX, bit22 water material page,
    // bit23 cutout ray-cone LOD, bit24 AO separated from specular/emission, bit25 half-res camera fog/god-rays,
    // bit26 cloud transmittance map active, bit27 fast-high cloud lighting path,
    // bit28 LOD dynamic-light NEE, bit29 ambient effects buffer published (waterfall mist / cave-drip ripples).
    public uint     flags;
    public uint     maxBounces;
    // ---- Sky state. Only what the CPU alone can know: Minecraft's four eased celestial angles (the
    // 26.2 timeline drives them through a cubic-bezier ease and a datapack may replace the track, so
    // they are read from the attribute probe rather than re-derived from the tick), its star brightness,
    // the moon phase, and the look package's immutable constants. Every direction, colour, level and
    // transmittance is derived in sky.slang from these — no atmosphere maths runs on the CPU any more.
    public float4   celestial;        // x sun angle (rad), y moon angle, z star angle, w MC star brightness 0..1
    // x sun illuminance (lux, top of atmosphere), y full-moon illuminance (lux), z night airglow
    // (cd/m²), w star luminance anchor (cd/m²).
    public float4   skyLook0;
    // x noon south tilt (rad), y sun angular radius (rad), z moon angular radius (rad),
    // w moon earthshine fraction.
    public float4   skyLook1;
    // x sky mode (0 earth, 1 nether, 2 end), y precipitation particle quality 0..2 (Low/Medium/High;
    // see weatherPrecipitationQuality), z viewer altitude (km), w moon phase index (0 full .. 4 new).
    public float4   skyLook2;
    public float4   skyLook3;         // x ground albedo, y horizon soften, z sun corona quality 0..2, w sun corona strength
    // xyz = previous frame's sun/moon/star angles (rad), w = previous cloud animation seconds. Rendering uses the current
    // angles above; the guide pass uses this history to reproject the moving celestial sphere and clouds.
    public float4   skyPrev;
    // x rain streak control (0 disabled, else 1 + quality 0..2; see rainStreakQuality), y rain
    // streak fade distance in blocks (16..48), z local light cone scattering strength (0 disables
    // volumetric local-light scattering), w reserved.
    public float4   sunUv;
    public float4   moonUv;           // reserved atlas rect; procedural discs do not sample it
    // Volumetric weather. The CPU anchors the cloud domain to the camera's world XZ modulo 4096 so
    // terrain rebasing cannot move the cloud field; all layer heights are relative to the camera so a
    // rebase only changes the shared origin, not the layer geometry.
    public float4   weatherClouds;    // x coverage 0..1, y density 0..1, z base relative camera blocks, w thickness blocks
    public float4   weatherFog;       // x density at base 1/block, y base relative camera blocks, z falloff 1/block, w max distance blocks
    public float4   weatherMotion;    // x wind x blocks/s, y wind z blocks/s, z wrapped animation seconds, w precipitation 0..1 (non-zero for snow)
    public float4   weatherLight;     // x global sun transmittance 0..1, y thunder 0..1, z snow 0..1, w detail scale
    public float4   weatherAnchor;    // x camera world X mod 4096, y world Z mod 4096, z cloud steps, w light steps
    public float4   weatherHighClouds; // x coverage 0..1, y density 0..1, z base relative camera blocks, w thickness blocks
    public float4   weatherStorm;      // x storm sun transmittance 0..1, y storm sky luminance scale 0..1, z high-cloud detail, w cloud type 0..3
    public float4   waterParams;      // xyz linear ACEScg camera-biome water tint, w wave time (s)
    // xy world-stable wave-domain anchor, z previous wave time, w camera depth below the water surface
    // in blocks (0 when the camera is not submerged).
    public float4   waterAnchor;
    public float4x4 curViewProj;      // forward camera-relative view-projection
    public uint     breakCount;
    public BreakEntry breaking[8];    // Java capacity and breakCount serialization are generated from this
    public float4   lightRebase;      // xyz hierarchy-to-current rebase, w inverse total light power
    public float4   lightGridOrigin;     // xyz minimum cell origin in rebased blocks, w cell size
    public int4     lightGridDims;       // xyz dense grid dimensions, w reserved
    public uint     lightCount;       // packed Light records in pc.lightBufAddr
    public uint     risCandidates;    // RIS candidate count M per diffuse vertex (0 = emitter NEE off)
    // Pre-exposure scalar applied to radiance at the outImage write
    // ONLY, so all light transport above stays in absolute scene units. Keeps stored fp16 values
    // near mid-grey at any scene brightness; the display pass divides it back out, so the two cancel
    // exactly and this cannot change the image. 1.0 disables it.
    public float    preExposure;

    // Realistic rain and wetness. rainParams.w is the current animation time and rainLimits.w the
    // previous sample time, so puddle ripples can produce a temporal normal for DLSS-RR.
    public float4   rainParams;       // x intensity 0..1, y wetness 0..1, z puddle coverage 0..1, w time (s)
    public float4   rainWind;         // x wind x blocks/s, y wind z blocks/s, z fall speed, w streak length
    public float4   rainResponse;     // x albedo darkening, y roughness multiplier, z splash strength, w ripple strength
    public float4   rainOcclusion;    // x/z world-stable XZ anchor, y terrain rebase Y, w sky-visibility strength
    public float4   rainLimits;       // x density scale, y max distance, z splash radius, w previous time (s)
    public uint4    dynamicLightState; // x count, y capacity, z flags (bit0 fade, bits8..9 quality), w generation
    // x fog quality 0..2 (Low/Medium/High), y shelter occlusion strength 0..1, z cave dust density
    // per block (0 disables the sheltered dust layer), w cloud quality 0..2 (Low/Medium/High).
    public float4   weatherFogExtra;
    // x god-ray enable 0/1, y quality 0..2 (Low/Medium/High), z strength multiplier,
    // w caustic control: 0 disables wave-refraction caustics, otherwise 1 + quality (0..2;
    // see weatherCausticQuality).
    public float4   weatherGodRays;
    // xy wrapped horizontal wind advection offset in blocks (folded modulo the 4096-block periodic
    // cloud domain in double precision on the CPU); z = fog half-res control (0 disables, else
    // 1 + quality 0..2; see weatherFogHalfResQuality); w = cloud transmittance map control (0
    // disables, else 1 + quality 0..2; see weatherCloudMapQuality).
    public float4   weatherAdvection;
    // x lightning flash intensity 0..2, yz horizontal unit direction toward the strike, w quality 0..2.
    public float4   weatherLightning;
    // x wetness detail packed as 0 disabled or 1 + quality (0..2), y residual snow/slush 0..1,
    // z rain ripple control (0 disabled, otherwise 1 + quality 0..2; see rainRippleQuality),
    // w entity rain shelter (1 lets entities block the upward rain sky probe, 0 ignores entities).
    public float4   weatherWetness;
    // x parallax control: 0 disables height-based parallax occlusion mapping, otherwise
    // 1 + quality (0..2; see materialParallaxQuality). y parallax depth in local UV units
    // (fraction of a block face). z/w reserved.
    public float4   materialParams;
    // 256x256 MOTION_BLOCKING_NO_LEAVES column grid in rebased space (same grid as the rain
    // heightmap); 0 means unavailable and the weather march treats every column as open sky.
    public uint64_t roofHeightmapAddr;
    // x cumulus weight, y stratus weight, z cumulonimbus weight (normalized, sum 1), w continuous
    // style blend enable (1 = blend weights continuously, 0 = discrete style switch).
    public float4   weatherCloudStyle;
    // Ambient effects ring slot: AmbientEffects header + drip ripple events + waterfall mist
    // sources (0 = none published).
    public uint64_t ambientEffectsAddr;
};

// Dynamic point light emitted by a held/dropped item, burning entity, or emissive mob. Positions are
// rebased into the same space as world hit positions. intensity is luminous intensity (cd) in ACEScg;
// radius is the finite support used by the NEE estimator.
public struct DynamicLight {
    public float3 pos;
    public float  radius;
    public float3 intensity;
    public uint   flags;
};

// Eight-byte Vose alias column for the dynamic-light proposal distribution. The table, its
// header ({float invWeightSum; uint reserved;}), and the per-light weights follow the fixed
// capacity light records in pc.dynamicLightAddr (see DynamicLightAliasLayout).
public struct DynamicLightAlias {
    public uint  aliasIndex;
    public float accept;
};

public static const uint WORLD_FLAG_REALISTIC_RAIN = 1u << 11u;
public static const uint WORLD_FLAG_RAIN_WETNESS = 1u << 12u;
public static const uint WORLD_FLAG_DYNAMIC_LIGHTS = 1u << 13u;
public static const uint WORLD_FLAG_TERRAIN_LOD = 1u << 14u;
public static const uint WORLD_FLAG_DYNAMIC_LIGHT_FADE = 1u << 15u;
public static const uint WORLD_FLAG_FOG_TAIL = 1u << 16u;
public static const uint WORLD_FLAG_UNDERWATER_GOD_RAYS = 1u << 17u;
public static const uint WORLD_FLAG_WETNESS_SECONDARY_PROBE = 1u << 18u;
public static const uint WORLD_FLAG_MATERIAL_TAIL_MIPS = 1u << 19u;
public static const uint WORLD_FLAG_DIELECTRIC_EMISSION = 1u << 20u;
public static const uint WORLD_FLAG_DIELECTRIC_GGX = 1u << 21u;
public static const uint WORLD_FLAG_WATER_MATERIAL = 1u << 22u;
public static const uint WORLD_FLAG_CUTOUT_LOD = 1u << 23u;
public static const uint WORLD_FLAG_AO_SEPARATION = 1u << 24u;
public static const uint WORLD_FLAG_FOG_HALF_RES = 1u << 25u;
public static const uint WORLD_FLAG_CLOUD_MAP = 1u << 26u;
public static const uint WORLD_FLAG_CLOUD_FAST_HIGH = 1u << 27u;
public static const uint WORLD_FLAG_LOD_DYNAMIC_LIGHTS = 1u << 28u;
public static const uint WORLD_FLAG_AMBIENT_EFFECTS = 1u << 29u;
public static const uint WORLD_FLAG_CAMERA_MEDIA = 1u << 30u;
public static const uint WORLD_FLAG_SNOW = 1u << 10u;

// Underwater light shafts, wave refraction blur, and depth-tinted water fill are enabled by the
// per-feature flag and still require the shared light-shaft enable/quality/strength controls.
public bool weatherUnderwaterGodRaysEnabled(WorldPush push) {
    return (push.flags & WORLD_FLAG_UNDERWATER_GOD_RAYS) != 0u
            && push.weatherGodRays.x > 0.5
            && push.weatherGodRays.y >= 0.0
            && push.weatherGodRays.z > 1.0e-4;
}

public float weatherSnowAmount(WorldPush push) {
    if ((push.flags & WORLD_FLAG_SNOW) == 0u) {
        return 0.0;
    }
    return saturate(push.weatherLight.z);
}

// weatherGodRays.w: caustic control. 0 disables wave-refraction caustics; otherwise
// floor(w + 0.5) - 1 is the quality tier 0..2 (Low/Medium/High). Returns -1 when disabled.
public int weatherCausticQuality(WorldPush push) {
    int packed = int(push.weatherGodRays.w + 0.5);
    return packed <= 0 ? -1 : clamp(packed - 1, 0, 2);
}

// weatherAdvection.z: fog half-res control. 0 disables the half-resolution camera fog/god-ray
// buffer; otherwise floor(z + 0.5) - 1 is the quality tier 0..2 (Low/Medium/High). Returns -1
// when disabled.
public int weatherFogHalfResQuality(WorldPush push) {
    if ((push.flags & WORLD_FLAG_FOG_HALF_RES) == 0u) {
        return -1;
    }
    int packed = int(push.weatherAdvection.z + 0.5);
    return packed <= 0 ? -1 : clamp(packed - 1, 0, 2);
}

public bool weatherFogHalfResActive(WorldPush push) {
    return weatherFogHalfResQuality(push) >= 0;
}

public bool weatherCameraMediaActive(WorldPush push) {
    return (push.flags & WORLD_FLAG_CAMERA_MEDIA) != 0u;
}

// weatherAdvection.w: cloud transmittance map control. 0 disables the per-frame top-down map;
// otherwise floor(w + 0.5) - 1 is the quality tier 0..2 (Low/Medium/High). Returns -1 when disabled.
public int weatherCloudMapQuality(WorldPush push) {
    if ((push.flags & WORLD_FLAG_CLOUD_MAP) == 0u) {
        return -1;
    }
    int packed = int(push.weatherAdvection.w + 0.5);
    return packed <= 0 ? -1 : clamp(packed - 1, 0, 2);
}

public bool weatherCloudMapActive(WorldPush push) {
    return weatherCloudMapQuality(push) >= 0;
}

// High-tier cloud lighting optimization: capped High light-step growth, transmittance-map-assisted
// reduced local light steps, and two-octave noise fields for cloud and light-march density.
public bool weatherCloudFastHigh(WorldPush push) {
    return (push.flags & WORLD_FLAG_CLOUD_FAST_HIGH) != 0u;
}

// materialParams.x: parallax control. 0 disables height-based parallax; otherwise
// floor(x + 0.5) - 1 is the quality tier 0..2 (Low/Medium/High). Returns -1 when disabled.
public int materialParallaxQuality(float4 materialParams) {
    int packed = int(materialParams.x + 0.5);
    return packed <= 0 ? -1 : clamp(packed - 1, 0, 2);
}

// skyLook2.y: precipitation particle quality 0..2 (Low/Medium/High).
public int weatherPrecipitationQuality(WorldPush push) {
    return clamp(int(push.skyLook2.y + 0.5), 0, 2);
}

// Snow particle rendering and upward-surface accumulation follow the snow flag and amount.
public float weatherSnowRenderAmount(WorldPush push) {
    return weatherSnowAmount(push);
}

public float weatherStormAmount(WorldPush push) {
    return saturate(max(push.weatherMotion.w, push.weatherLight.y * 0.9));
}

public float weatherStormSunScale(WorldPush push) {
    return saturate(push.weatherStorm.x);
}

public float weatherStormSkyScale(WorldPush push) {
    return saturate(push.weatherStorm.y);
}

// Direct celestial disc, solar corona, and crisp mirror specular visibility under precipitation.
// Clear weather keeps 1.0; sustained rain/snow smoothly removes direct sun/moon highlights so wet
// ground and water reflect overcast sky/clouds rather than the sun.
public float weatherCelestialDirectVisibility(WorldPush push) {
    return 1.0 - smoothstep(0.08, 0.55, weatherStormAmount(push));
}

public float3 weatherStormTint(WorldPush push, float3 color) {
    float storm = weatherStormAmount(push);
    float3 overcast = float3(0.72, 0.78, 0.88);
    return color * lerp(float3(1.0), overcast, storm * 0.55);
}

// Desaturate Rayleigh-blue clear sky toward a neutral cool-grey overcast dome during storms so the
// sky dome, height fog, and cloud decks share one chromaticity.
public float3 weatherStormSkyTint(float3 color, float storm) {
    float y = dot(color, float3(0.2126, 0.7152, 0.0722));
    return lerp(color, y * float3(0.92, 0.96, 1.02), saturate(storm) * 0.75);
}

// Azimuth-neutral sky direction perpendicular to the active celestial body (sun by day, moon by
// night) so overcast sky, fog, and cloud ambient drop solar and lunar Mie aureoles consistently.
public float3 weatherOvercastDirection(float3 dir, float3 sunDir, float3 moonDir) {
    float3 refDir = sunDir.y > 0.0 ? sunDir : moonDir;
    float2 horiz = float2(-refDir.z, refDir.x);
    float hLen = length(horiz);
    float2 perpHoriz = hLen > 1.0e-4 ? (horiz / hLen) : float2(1.0, 0.0);
    float dirHoriz = sqrt(max(1.0 - dir.y * dir.y, 0.0));
    return float3(perpHoriz.x * dirHoriz, dir.y, perpHoriz.y * dirHoriz);
}

// Lightning flash helpers. The flash intensity and horizontal strike azimuth are computed
// deterministically on the CPU from world time and thunder so all stages (clouds, fog, sky, terrain
// NEE, water, and rain particles) observe the same transient flash in the same frame.
public static const float WEATHER_LIGHTNING_ILLUMINANCE = 12000.0;
public static const float3 WEATHER_LIGHTNING_COLOR = float3(0.72, 0.82, 1.0);

public bool weatherLightningActive(WorldPush push) {
    return push.weatherLightning.x > 1.0e-4;
}

public float weatherLightningFlash(WorldPush push) {
    return max(push.weatherLightning.x, 0.0);
}

public float3 weatherLightningDirection(WorldPush push) {
    float2 horizontal = float2(push.weatherLightning.y, push.weatherLightning.z);
    float lengthSq = dot(horizontal, horizontal);
    horizontal = lengthSq > 1.0e-8 ? horizontal * rsqrt(lengthSq) : float2(1.0, 0.0);
    // Points from the scene toward the cloud-base strike so upward surfaces and puddles catch the flash.
    return normalize(float3(horizontal.x * 0.75, 0.65, horizontal.y * 0.75));
}

public float3 weatherLightningIlluminance(WorldPush push) {
    return WEATHER_LIGHTNING_COLOR * (weatherLightningFlash(push) * WEATHER_LIGHTNING_ILLUMINANCE);
}

public int weatherLightningQuality(WorldPush push) {
    return clamp(int(push.weatherLightning.w + 0.5), 0, 2);
}

// 32-byte hot area-light record. Linear ACEScg radiance uses packed R11G11B10; the
// grid-relative owner section uses three unsigned 10-bit coordinates; the geometric normal is
// reconstructed from the half axes.
//
// 32 divides the 64-byte cache line, so a record never straddles one. RIS fetches random records M times
// per shading vertex, making this alignment important. float3 forces 16-byte struct alignment and 32 is
// a multiple of it, so this lands with no tail padding.
//
// The rectangle spans 2U x 2V, so its area is derived as 4*|U x V|. lightGeometricNormal already
// needs that cross product, allowing the compiler to share the length with normalization.
public struct Light {
    public float3 pos;      // rebased world centre, f32 (the RIS target divides by distance to it)
    public uint   le;       // bitcast R11G11B10 radiance
    public uint   halfUxy;  // half2(U.x, U.y)
    public uint   halfUzVx; // half2(U.z, V.x)
    public uint   halfVyz;  // half2(V.y, V.z)
    public uint   section;  // 10:10:10 grid-relative section coord + bit 30 normal-flip
};

// Eight-byte Vose alias-table column. PDFs are reconstructed from the selected Light.
public struct LightAlias {
    public uint  aliasIndex;
    public float accept;
};

// Dense light grid cell entry. Empty coordinates have spanCount=0; populated section cells point into
// an immutable list of weighted section light ranges built and published alongside this grid.
public struct LightGridCell {
    public uint spanOffset;
    public uint spanCount;
    public float invWeightSum;
};

// One 16-byte Vose alias column for a cell's section distribution. The two light counts are uint16s.
public struct LightGridSpan {
    public uint firstLight;
    public uint aliasFirstLight;
    public uint packedLightCounts; // low16 self, high16 alias
    public float accept;
};

// One presampled RIS candidate in a tile's candidate pool: the selected light plus the exact
// mixture proposal PDF q(light) used when the tile sampled it. Pixels resample from the pool using
// the stored PDF so the RIS weight stays unbiased without per-pixel grid traversal.
public struct RisPoolEntry {
    public uint lightIndex;
    public float proposalPdf;
};

// Push block for the tile RIS candidate pool compute pass. Mirrors the world trace's light
// addresses plus the frame's WorldPush slot so pool proposals use the same light distribution.
public struct RisPoolPush {
    public uint64_t worldPushAddr;
    public uint64_t lightBufAddr;
    public uint64_t lightAliasAddr;
    public uint64_t lightLocalAliasAddr;
    public uint64_t lightGridCellAddr;
    public uint64_t lightGridSpanAddr;
    public uint64_t risPoolAddr;
    public uint renderWidth;
    public uint renderHeight;
    public uint tileSize;
    public uint poolSize;
};

// TerrainPrim.flags bit 0: this emissive quad is in the light buffer (RtLightCollector membership).
// TerrainPrim.flags bit 1: waving-foliage geometry; closest-hit derives the shading normal from the
// deformed triangle positions instead of the rest-pose material normal.
public static const uint TERRAIN_PRIM_IN_LIGHT_BUFFER = 1u;
public static const uint TERRAIN_PRIM_FOLIAGE = 2u;

// Largest finite half. Producers of fp16 HDR storage clamp to this instead of letting the conversion
// round up to +inf and propagate as NaN — world.rgen's rgba16f outImage store most of all, which is the
// one place the whole path integral's absolute radiance meets a half.
public static const float HALF_MAX = 65504.0;

// Radiance-ray payload (location 0). Member order and types are a cross-stage ABI.
//
// Three-component quantities are packed into half pairs rather than declared as float3: they cost 6 bytes
// instead of 12, and payload storage is reserved per trace call site, so every byte here is paid twice per
// radiance trace (once for TraceRay, once for Invoke) and is preserved across the SER reorder. hitT stays
// f32 — it reaches 10000 blocks and the hit position is reconstructed from it, where half's ~4-block
// spacing at that magnitude would be visible.
public struct Payload {
    // surface0..2 are a hand-packed UNION of the two things a radiance ray can come back with. Reach them
    // only through unpackAlbedo/packAlbedo, unpackNormal/packNormal, unpackSky/packSky — the raw words
    // have no meaning without knowing which case you are in.
    //
    //   hit  — half3 albedo + half3 normal
    //   miss — float3 sky radiance, full fp32
    //
    // The miss case is the entire reason these are hand-packed. Sky is in absolute photometric units and
    // the sun disc alone is ~3.6e5 cd/m², well past half's 65504 ceiling — a
    // half3 could not carry it without first normalising by the frame's exposure, which made a storage
    // format's limitation into a dependency on the exposure controller. A hit has no sky and a miss has
    // neither albedo nor normal, so reinterpreting the same twelve bytes buys the range for free and keeps
    // the payload exactly the size it was.
    //
    // The albedo lane doubles as the shadow ray's accumulated transmittance (see makeShadowPayload).
    public uint   surface0;    // hit: half2(albedo.r, albedo.g) | miss: asuint(sky.r)
    public uint   surface1;    // hit: half2(albedo.b, normal.x) | miss: asuint(sky.g)
    public uint   surface2;    // hit: half2(normal.y, normal.z) | miss: asuint(sky.b)
    public float  hitT;        // >= 0 on hit, < 0 on miss.
    public half3  motionPrev;  // per-vertex world displacement since last frame.
    public half3  f0;          // specular F0.
    public uint   flags;       // bits 0..1 material, bit 2 celestial, bit 3 water-entering, bits 4..6 emission source.
    public uint   roughMetal;  // packHalf2x16(roughness, metalness)
    public uint   emissionSss; // packHalf2x16(emission, sss)
    public uint   iorTransmission; // packHalf2x16(IOR, transmission factor)
    public uint   rayCone;     // packHalf2x16(width, spread)
};

public static const uint PAYLOAD_SHOW_CELESTIAL = 4u;
// Set by world.rchit on a terrain hit whose prim carries TERRAIN_PRIM_IN_LIGHT_BUFFER: this emitter is
// RIS-sampled, so raygen gates its direct-hit emission on diffuse continuation rays (no double count).
public static const uint PAYLOAD_EMITTER_IN_LIST = 128u;
// Set by the far-LOD hit path. Far tiles deliberately skip local light-grid RIS, dynamic-light NEE,
// and SSS; celestial NEE, sky fill, and weather remain so the tile still sits in the same atmosphere.
public static const uint PAYLOAD_FAR_LOD = 256u;
// Input-only annotation set by raygen when the traced segment starts inside water so closest-hit
// skips rain wetness and snow accumulation on submerged receivers.
public static const uint PAYLOAD_UNDERWATER = 1u << 11u;
// Set by world.rchit on any dielectric hit (water or glass/ice): true when the incoming ray travels
// against the prim's outward face normal (entering the volume), false when it exits. Derived from face
// orientation rather than toggled, so a stray or missing face cannot corrupt the medium for the rest of
// the path — each crossing re-derives which side it is on. Bit 2 (PAYLOAD_SHOW_CELESTIAL) is only
// meaningful on a miss and this bit only on a hit, so they never need to be read together, but they get
// distinct bits anyway to keep the two concerns unambiguous.
public static const uint PAYLOAD_DIELECTRIC_ENTERING = 8u;
public static const uint PAYLOAD_EMISSION_SOURCE_SHIFT = 4u;
public static const uint PAYLOAD_EMISSION_SOURCE_MASK = 7u;
public static const uint EMISSION_SOURCE_NONE = 0u;
public static const uint EMISSION_SOURCE_UNIFORM = 1u;
public static const uint EMISSION_SOURCE_HEURISTIC = 2u;
public static const uint EMISSION_SOURCE_LAB_PBR = 3u;

public static const uint PAYLOAD_MATERIAL_MASK = 3u;
public static const uint MATERIAL_OPAQUE = 0u;
// Both dielectrics are volumes: they refract and push a participating medium. They stay distinct ids
// because water owns behaviour nothing else has — an animated wave surface, the caustic term, biome-tint
// absorption calibrated per block of depth, and a chit path fed by the fluid mesher rather than the
// (inset) translucent terrain layer. MATERIAL_DIELECTRIC is everything else transparent: glass, ice, and
// any solid transparent block a pack defines.
public static const uint MATERIAL_WATER = 1u;
public static const uint MATERIAL_PARTICLE = 2u;
public static const uint MATERIAL_DIELECTRIC = 3u;

// Entity per-triangle record (48 B). The final lane mirrors TerrainPrim's integer material metadata.
public struct Prim {
    public float4 normal; // xyz = geometric normal, w = per-primitive emission strength
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0;
    public uint aux1;
};

// Terrain per-triangle record (48 B). The final 16-byte lane contains integer geometry-local metadata;
// shared surface parameters live once in MaterialHeader instead of being copied into every triangle.
public struct TerrainPrim {
    public float4 normal;
    public float4 tint;
    public uint materialId;
    public uint flags;
    public uint aux0;
    public uint aux1;
};

// Compiled material record (80 B). Source-format data has already been decoded into canonical pages;
// texturePage indexes the dedicated canonical page arrays. materialUv maps sprite-local UV into the packed
// page, while albedoUv maps the vanilla atlas rectangle back to sprite-local UV.
public struct MaterialHeader {
    public uint model;
    public uint features;        // low feature bits; bits 24..31 = full maximum valid material-page LOD
    public uint texturePage;
    public uint tailInfo;        // packed per-sprite tail mip atlas location; 0 when main mips suffice
    public float4 materialUv; // packed-page uvMin.xy + uvExtent.xy
    public float4 albedoUv;   // vanilla atlas uvMin.xy + inverse uvExtent.xy
    public float4 params;  // roughness, metalness, IOR, transmission
    public float4 average; // whole-sprite linear-input average RGBA for translucent shadow filtering
};

// Per-sprite tail mip atlas packed into MaterialHeader.tailInfo: bit 31 = present, bits 23..30 =
// page delta to the tail page bundle, bits 14..22 = strip X in tail-page texels, bits 5..13 =
// strip Y, bits 0..4 = log2 of the level-4 block size B. Levels 4..maxLod are packed left-to-right
// as square blocks of side max(1, B >> (level - 4)), each resampled to fill its block in normalized
// sprite UV space and sampled at mip 0 with clamped UV so bilinear taps never cross block edges.
public static const uint MATERIAL_TAIL_PRESENT = 1u << 31u;
public static const uint MATERIAL_TAIL_PAGE_SHIFT = 23u;
public static const uint MATERIAL_TAIL_PAGE_MASK = 0xFFu;
public static const uint MATERIAL_TAIL_X_SHIFT = 14u;
public static const uint MATERIAL_TAIL_X_MASK = 0x1FFu;
public static const uint MATERIAL_TAIL_Y_SHIFT = 5u;
public static const uint MATERIAL_TAIL_Y_MASK = 0x1FFu;
public static const uint MATERIAL_TAIL_LOG2B_MASK = 0x1Fu;
public static const float MATERIAL_MAIN_MAX_LOD = 3.0;
public static const float MATERIAL_TAIL_PAGE_SIZE = 512.0;

public static const uint MATERIAL_FEATURE_SPEC = 1u;
public static const uint MATERIAL_FEATURE_NORMAL = 2u;
public static const uint MATERIAL_FEATURE_HEURISTIC_EMISSION = 4u;
// Normal-map alpha carries LabPBR height with real variation; height-based parallax is gated on this.
public static const uint MATERIAL_FEATURE_HEIGHT = 8u;
public static const uint MATERIAL_FEATURE_STOCHASTIC_ALPHA = 16u;
// Explicit JSON base overrides: when set, the header's params.x/params.y roughness/metalness are
// authoritative and the canonical page's corresponding channel is ignored.
public static const uint MATERIAL_FEATURE_OVERRIDE_ROUGHNESS = 32u;
public static const uint MATERIAL_FEATURE_OVERRIDE_METALNESS = 64u;
// Final HDR emitting-surface luminance (look-package baseline or absolute JSON cd/m² override), baked in Java
// at material-compile time (RtMaterialRegistry) and packed here as a 16-bit fraction of the max — every
// emissive material carries a value (0 for non-emissive), not just resource-pack-overridden ones, so the
// full features word's spare 16 bits (8..23) hold the encoded value.
public static const uint MATERIAL_EMISSION_STRENGTH_SHIFT = 8u;
public static const uint MATERIAL_EMISSION_STRENGTH_MASK = 65535u;
// Mirrors RtMaterialRegistry.MAX_EMISSION_STRENGTH — HALF_MAX, the ceiling emission can survive through
// Payload.emissionSss (half2) and Light.le (R11G11B10). Emission is measured in cd/m².
public static const float MATERIAL_MAX_EMISSION_STRENGTH = 65504.0;
public static const uint MATERIAL_MAX_LOD_SHIFT = 24u;
public static const uint MATERIAL_MAX_LOD_MASK = 255u;

// Per-section geometry record: packed buffer addresses + per-bucket triangle offsets
// (gl_PrimitiveID restarts at 0 per geometry, so hit shaders re-add triBase[geometryIndex]).
public struct Section {
    public uint64_t primAddr;
    public uint64_t uvAddr;
    public uint triBase[4]; // fixed bucket order: solid/cutout/translucent/water
};

// Far-terrain LOD records. The TLAS custom-index LOD_BIT selects this table instead of Section; the
// table entry points at a packed array of LodPrim records for one far-terrain tile meshed from the
// per-chunk multi-level voxel octree hierarchy. The tile uses the same fixed geometry order as near
// terrain: solid geometry 0 is opaque, water geometry 3 carries the water any-hit for shadow
// transmission, and the water triangles begin at waterTriBase in the packed prim array.
public struct LodSection {
    public uint64_t primAddr;
    public uint waterTriBase;
    public uint reserved;
};

// One coarse voxel-proxy terrain triangle. albedo is linear BT.709 (converted to ACEScg in the hit
// shader). flags bits 0..7 carry LOD material flags (bit 0 marks water, bit 1 lava, bit 2 emissive);
// bits 8..15 carry metalness quantized to 0..255; bits 16..31 carry emission luminance in cd/m²
// encoded with the same 16-bit fixed-point range as MaterialHeader.features. The hit shader expands
// the lanes back to [0,1] and cd/m² for F0 and payload shading.
public struct LodPrim {
    public float3 normal;
    public float  roughness;
    public float3 albedo;
    public uint   flags;
};

public static const uint LOD_PRIM_WATER = 1u;
public static const uint LOD_PRIM_LAVA = 2u;
public static const uint LOD_PRIM_EMISSIVE = 4u;
public static const uint LOD_PRIM_METALNESS_SHIFT = 8u;
public static const uint LOD_PRIM_METALNESS_MASK = 0x0000FF00u;
public static const uint LOD_PRIM_EMISSION_SHIFT = 16u;
public static const uint LOD_PRIM_EMISSION_MASK = 0xFFFF0000u;

// Entity geometry record: packed buffer addresses, motion, and per-geometry triangle bases. Entity BLAS
// geometry order is opaque/any-hit; PrimitiveIndex restarts at zero for each geometry.
public struct EntityGeom {
    public uint64_t primAddr;
    public uint64_t idxAddr;
    public uint64_t uvAddr;
    public uint64_t dispAddr;
    public float4 rigidDisp;
    public uint triBase[2];
    public uint2 reserved;
};

// TLAS instance-custom-index encoding + terrain geometry buckets (shared by rahit/rchit).
public static const uint ENTITY_BIT = 0x800000u;
public static const uint PARTICLE_BIT = 0x400000u; // particles share the entity cutout path
public static const uint LOD_BIT = 0x200000u;      // far-LOD instance; low bits index pc.terrainLodAddr
public static const uint IDX_MASK = 0x1FFFFFu;     // low 21 bits = geometry/table index
public static const uint BUCKET_CUTOUT = 1u;
public static const uint BUCKET_TRANSLUCENT = 2u;
public static const uint BUCKET_WATER = 3u;

// packHalf2x16 equivalent (Slang core module has no GLSL pack builtin; f32tof16 returns the half
// bit-pattern in the low 16 bits).
public uint packHalf2(float2 v) {
    return (f32tof16(v.y) << 16) | (f32tof16(v.x) & 0xFFFFu);
}

public float2 unpackHalf2(uint p) {
    return float2(f16tof32(p & 0xFFFFu), f16tof32(p >> 16));
}

// ---- Payload.surface0..2 accessors. Two views of the same twelve bytes; see the struct for why.
//
// The hit view straddles surface1 (albedo.b in its low half, normal.x in its high half), so the two
// setters are read-modify-write on that word. That is a couple of ALU ops on a value already in
// registers, and it buys a payload that did not have to grow. Each setter touches only its own halves,
// so writing one before the other is initialised is safe — nothing here does arithmetic on the half it
// is preserving.
public float3 unpackAlbedo(Payload p) {
    return float3(unpackHalf2(p.surface0), unpackHalf2(p.surface1).x);
}

public void packAlbedo(inout Payload p, float3 albedo) {
    p.surface0 = packHalf2(albedo.xy);
    p.surface1 = (p.surface1 & 0xFFFF0000u) | (f32tof16(albedo.z) & 0xFFFFu);
}

public float3 unpackNormal(Payload p) {
    return float3(unpackHalf2(p.surface1).y, unpackHalf2(p.surface2));
}

public void packNormal(inout Payload p, float3 normal) {
    p.surface1 = (p.surface1 & 0x0000FFFFu) | (f32tof16(normal.x) << 16);
    p.surface2 = packHalf2(normal.yz);
}

// Miss view: full fp32, so absolute photometric sky needs no pre-exposure round trip through the payload
// and no clamp to keep it finite. The fp16 ceiling still applies at the outImage store in world.rgen,
// where the finite-half clamp guards every radiance source.
public float3 unpackSky(Payload p) {
    return float3(asfloat(p.surface0), asfloat(p.surface1), asfloat(p.surface2));
}

public void packSky(inout Payload p, float3 sky) {
    p.surface0 = asuint(sky.x);
    p.surface1 = asuint(sky.y);
    p.surface2 = asuint(sky.z);
}

// The ray tracer's transport contract is scene-linear ACEScg (AP1/D60). Minecraft assets and
// captured vertex colours are authored as sRGB/BT.709 (D65), so colour inputs cross this OCIO-derived
// chromatic-adaptation + primary-conversion seam exactly once before they enter any BRDF, throughput,
// medium, light, guide, or radiance calculation.
public static const float3 ACESCG_LUMA = float3(0.27222872, 0.67408177, 0.05368952);
public static const float3 BT709_TO_ACESCG_R = float3(0.61309743, 0.33952314, 0.04737945);
public static const float3 BT709_TO_ACESCG_G = float3(0.07019372, 0.91635388, 0.01345240);
public static const float3 BT709_TO_ACESCG_B = float3(0.02061559, 0.10956977, 0.86981463);

public float3 bt709ToAcesCg(float3 color) {
    return float3(
            dot(color, BT709_TO_ACESCG_R),
            dot(color, BT709_TO_ACESCG_G),
            dot(color, BT709_TO_ACESCG_B));
}

// Exact inverse of the BT.709 -> ACEScg matrix above, used where ACEScg light records (dynamic
// lights) are folded into the BT.709 weather/sky radiance space before the single conversion seam.
public static const float3 ACESCG_TO_BT709_R = float3(1.70505, -0.62179, -0.08326);
public static const float3 ACESCG_TO_BT709_G = float3(-0.13026, 1.14080, -0.01055);
public static const float3 ACESCG_TO_BT709_B = float3(-0.02400, -0.12897, 1.15297);

public float3 acesCgToBt709(float3 color) {
    return float3(
            dot(color, ACESCG_TO_BT709_R),
            dot(color, ACESCG_TO_BT709_G),
            dot(color, ACESCG_TO_BT709_B));
}

public float3 srgbToLinear(float3 color) {
    float3 lo = color / 12.92;
    float3 hi = pow((color + 0.055) / 1.055, float3(2.4));
    return lerp(lo, hi, step(float3(0.04045), color));
}
