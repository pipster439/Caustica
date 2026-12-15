// Physically based sky: Hillaire 2020, "A Scalable and Production Ready Sky and Atmosphere Rendering
// Technique" (EGSR). Three LUTs, all produced by compute passes in this directory:
//
//   sky_transmittance.comp  256x64   static  transmittance from a point to space, by (altitude, cos zenith)
//   sky_multiscatter.comp    32x32   static  second-and-higher-order scattering, by (altitude, cos sun zenith)
//   sky_view.comp           192x216  per-frame  the sky dome itself, one 192x108 slice per celestial body
//
// This module holds everything the three passes and world.rmiss/world.rgen share, so the LUT and the
// shaded result can never be computed from different physics.
//
// The multiple-scattering LUT supplies twilight and anti-solar illumination directly, so the sky needs no
// authored fill or crossfade between lighting states.
//
// Everything is photometric: illuminance in lux goes in and luminance in cd/m² comes out. Colour is
// linear BT.709 inside this module and crosses to ACEScg exactly
// once, at the consumer's output.
//
// Lengths are KILOMETRES and coefficients 1/km throughout. The LUT parameterisations take square roots of
// differences of radii around 6360 vs 6460; in metres those differences lose most of their fp32
// significand and the horizon row of the sky-view LUT visibly quantises.
module sky;

import world_common;

public static const float SKY_PI = 3.14159265359;

// ---- Medium. Rayleigh/Mie/ozone coefficients are Hillaire's Earth reference values.
public static const float ATMOS_BOTTOM_KM = 6360.0;
public static const float ATMOS_TOP_KM    = 6460.0;
public static const float3 RAYLEIGH_SCATTERING = float3(0.005802, 0.013558, 0.033100);
public static const float  RAYLEIGH_SCALE_H_KM = 8.0;
public static const float  MIE_SCATTERING      = 0.003996;
public static const float  MIE_EXTINCTION      = 0.004440;   // scattering + absorption
public static const float  MIE_SCALE_H_KM      = 1.2;
public static const float  MIE_G               = 0.8;
// Ozone absorbs without scattering, in a tent peaking at 25 km. Its green-heavy absorption is what keeps
// a noon zenith deep blue and turns twilight through purple rather than straight from orange to grey.
public static const float3 OZONE_ABSORPTION = float3(0.000650, 0.001881, 0.000085);
public static const float  OZONE_CENTER_KM  = 25.0;
public static const float  OZONE_WIDTH_KM   = 15.0;

// ---- LUT dimensions. Mirrored in RtSkyLut.java; the two must agree exactly (each pass hard-codes its
// own extent for the bounds check, and the parameterisations below apply the half-texel correction).
public static const int TRANSMITTANCE_LUT_W = 256;
public static const int TRANSMITTANCE_LUT_H = 64;
public static const int MULTISCATTER_LUT_W  = 32;
public static const int MULTISCATTER_LUT_H  = 32;
public static const int SKY_VIEW_LUT_W      = 192;
public static const int SKY_VIEW_LUT_H      = 108;
// The sky-view image stacks one slice per celestial body: rows [0,108) are the sun's contribution and
// rows [108,216) the moon's. Two independent slices let moonlight and sunlight scatter through the same
// atmosphere without crossfading between the lighting solutions.
public static const int SKY_VIEW_BODY_COUNT = 2;
public static const int SKY_VIEW_LUT_TOTAL_H = SKY_VIEW_LUT_H * SKY_VIEW_BODY_COUNT;
public static const int SKY_VIEW_BODY_SUN  = 0;
public static const int SKY_VIEW_BODY_MOON = 1;

// Raymarch step counts. The sky-view LUT is amortised over the whole frame, so it can afford a count that
// leaves no visible banding at the horizon, which is where the parameterisation concentrates its texels.
public static const int TRANSMITTANCE_STEPS = 40;
public static const int SKY_VIEW_STEPS      = 32;
public static const int MULTISCATTER_STEPS  = 20;
public static const int MULTISCATTER_DIRS   = 64; // 8x8 sphere directions per texel

public struct MediumSample {
    public float3 scattering;  // Rayleigh + Mie (the part that redirects light)
    public float3 extinction;  // scattering + absorption (Mie absorption + ozone)
    public float3 rayleigh;
    public float  mie;
};

public MediumSample sampleMedium(float altitudeKm) {
    float rayleighDensity = exp(-max(altitudeKm, 0.0) / RAYLEIGH_SCALE_H_KM);
    float mieDensity = exp(-max(altitudeKm, 0.0) / MIE_SCALE_H_KM);
    float ozoneDensity = max(0.0, 1.0 - abs(altitudeKm - OZONE_CENTER_KM) / OZONE_WIDTH_KM);

    MediumSample m;
    m.rayleigh = RAYLEIGH_SCATTERING * rayleighDensity;
    m.mie = MIE_SCATTERING * mieDensity;
    m.scattering = m.rayleigh + float3(m.mie);
    m.extinction = m.rayleigh + float3(MIE_EXTINCTION * mieDensity)
                 + OZONE_ABSORPTION * ozoneDensity;
    return m;
}

public float rayleighPhase(float cosTheta) {
    return 3.0 / (16.0 * SKY_PI) * (1.0 + cosTheta * cosTheta);
}

// Cornette-Shanks, the phase function Hillaire's coefficients are fitted against.
public float miePhase(float cosTheta) {
    float g = MIE_G;
    float k = 3.0 / (8.0 * SKY_PI) * (1.0 - g * g) / (2.0 + g * g);
    return k * (1.0 + cosTheta * cosTheta) / pow(max(1.0 + g * g - 2.0 * g * cosTheta, 1.0e-4), 1.5);
}

public static const float ISOTROPIC_PHASE = 1.0 / (4.0 * SKY_PI);

/** Nearest non-negative ray/sphere (centred at the origin) intersection distance, or -1 for a miss. */
public float raySphereNearest(float3 origin, float3 dir, float radius) {
    float b = dot(origin, dir);
    float c = dot(origin, origin) - radius * radius;
    float disc = b * b - c;
    if (disc < 0.0) {
        return -1.0;
    }
    disc = sqrt(disc);
    float t0 = -b - disc;
    float t1 = -b + disc;
    if (t1 < 0.0) {
        return -1.0;
    }
    return t0 < 0.0 ? t1 : t0;
}

/** Farthest ray/sphere intersection distance (the exit point), or -1 when the ray misses entirely. */
public float raySphereFarthest(float3 origin, float3 dir, float radius) {
    float b = dot(origin, dir);
    float c = dot(origin, origin) - radius * radius;
    float disc = b * b - c;
    if (disc < 0.0) {
        return -1.0;
    }
    return -b + sqrt(disc);
}

// ---- Transmittance LUT parameterisation (Bruneton). The mapping is by DISTANCE to the top of the
// atmosphere rather than by the angle itself, which is what keeps texels dense exactly where the optical
// depth changes fastest: the grazing directions around the horizon.
public float2 transmittanceLutUv(float radiusKm, float cosZenith) {
    float h = sqrt(max(ATMOS_TOP_KM * ATMOS_TOP_KM - ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM, 0.0));
    float rho = sqrt(max(radiusKm * radiusKm - ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM, 0.0));
    float discriminant = radiusKm * radiusKm * (cosZenith * cosZenith - 1.0) + ATMOS_TOP_KM * ATMOS_TOP_KM;
    float d = max(0.0, -radiusKm * cosZenith + sqrt(max(discriminant, 0.0)));
    float dMin = ATMOS_TOP_KM - radiusKm;
    float dMax = rho + h;
    return float2((d - dMin) / max(dMax - dMin, 1.0e-6), rho / max(h, 1.0e-6));
}

public void transmittanceLutParams(float2 uv, out float radiusKm, out float cosZenith) {
    float h = sqrt(max(ATMOS_TOP_KM * ATMOS_TOP_KM - ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM, 0.0));
    float rho = h * uv.y;
    radiusKm = sqrt(rho * rho + ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM);
    float dMin = ATMOS_TOP_KM - radiusKm;
    float dMax = rho + h;
    float d = dMin + uv.x * (dMax - dMin);
    cosZenith = d == 0.0 ? 1.0
            : (h * h - rho * rho - d * d) / (2.0 * radiusKm * d);
    cosZenith = clamp(cosZenith, -1.0, 1.0);
}

// Sampling any of these LUTs must address texel CENTRES: the parameterisations above are defined on the
// closed [0,1] range, while a sampler's [0,1] spans centre-to-centre of the outermost texels.
public float2 unitToSubUv(float2 uv, float2 size) {
    return (uv * (size - 1.0) + 0.5) / size;
}

public float2 subUvToUnit(float2 uv, float2 size) {
    return (uv * size - 0.5) / (size - 1.0);
}

public float3 sampleTransmittance(Sampler2D lut, float radiusKm, float cosZenith) {
    float2 uv = transmittanceLutUv(radiusKm, cosZenith);
    uv = unitToSubUv(saturate(uv), float2(float(TRANSMITTANCE_LUT_W), float(TRANSMITTANCE_LUT_H)));
    return lut.SampleLevel(uv, 0.0).rgb;
}

/**
 * Transmittance from the viewer to space along a world direction (world up = +Y), zero below the local
 * horizon.
 *
 * <p>The horizon gate is NOT redundant with the LUT. The transmittance parameterisation runs from
 * straight up to the ground-tangent ray and stops there, so every direction below the horizon clamps to
 * that last column — about 5% in red at sea level, not zero. Sampling the raw LUT for a set sun therefore
 * hands back ~6,000 lux of deep red light that never goes away, which would leave the world lit from
 * below all night and keep the sun's disc drawn under the ground. (The raymarch has no such problem: its
 * per-sample `lightVisibility` already gates on the same geometry.)
 *
 * <p>{@code angularRadius} is the light's own angular size, so a body sets over its own width instead of
 * switching off at a mathematical line.
 */
public float3 transmittanceToSpace(Sampler2D lut, float viewerRadiusKm, float3 dir, float angularRadius) {
    // cos of the zenith angle of the ground-tangent ray: the viewer's horizon, which dips further below
    // horizontal the higher the viewer is.
    float horizonCos = horizonZenithCos(viewerRadiusKm);
    float softness = max(sin(angularRadius), 1.0e-4);
    float aboveHorizon = smoothstep(horizonCos - softness, horizonCos + softness, dir.y);
    return sampleTransmittance(lut, viewerRadiusKm, dir.y) * aboveHorizon;
}

// ---- Multiple-scattering LUT parameterisation: linear in cos(sun zenith) and in altitude. The stored
// quantity is per unit illuminance, so one LUT serves the sun and the moon alike.
public float2 multiScatterLutUv(float radiusKm, float cosSunZenith) {
    float2 uv = float2(cosSunZenith * 0.5 + 0.5,
                       (radiusKm - ATMOS_BOTTOM_KM) / max(ATMOS_TOP_KM - ATMOS_BOTTOM_KM, 1.0e-6));
    return saturate(uv);
}

public void multiScatterLutParams(float2 uv, out float radiusKm, out float cosSunZenith) {
    cosSunZenith = clamp(uv.x * 2.0 - 1.0, -1.0, 1.0);
    radiusKm = lerp(ATMOS_BOTTOM_KM, ATMOS_TOP_KM, uv.y);
    // Keep off the exact boundaries: a sample sitting precisely on the ground or on the outer shell makes
    // the ray/sphere tests degenerate. The bottom uses the same fp32-derived floor as the viewer — a
    // smaller nudge would be lost to the cancellation in `r*r - bottom*bottom` (see
    // MIN_VIEWER_ALTITUDE_KM), leaving the LUT's ground row as garbage rather than as ground.
    radiusKm = clamp(radiusKm, ATMOS_BOTTOM_KM + MIN_VIEWER_ALTITUDE_KM,
                     ATMOS_TOP_KM - MIN_VIEWER_ALTITUDE_KM);
}

public float3 sampleMultiScatter(Sampler2D lut, float radiusKm, float cosSunZenith) {
    float2 uv = multiScatterLutUv(radiusKm, cosSunZenith);
    uv = unitToSubUv(uv, float2(float(MULTISCATTER_LUT_W), float(MULTISCATTER_LUT_H)));
    return lut.SampleLevel(uv, 0.0).rgb;
}

// Smallest viewer altitude the fp32 geometry can actually resolve, and the floor every consumer of a
// radius here clamps to.
//
// At radius == ATMOS_BOTTOM_KM the model degenerates: the horizon collapses onto the horizontal, the
// ray/ground test returns its tangent root at t == 0 so `tGround > 0` reads false, and the march runs
// straight through the planet instead of stopping at it.
//
// The floor has to be far larger than it looks, for two reasons that both come from working in km at
// planet scale:
//
//   * one fp32 ULP at 6360 km is 0.488 m, so any altitude below half a metre is not representable at all
//     — `6360.0001f` IS `6360.0f`, and a floor of a tenth of a metre silently does nothing;
//   * every horizon test computes `r*r - bottom*bottom`, a subtraction of two numbers near 4.0e7 where
//     the ULP is 4 km². The exact value is `2*bottom*h`, so at 0.5 m altitude that difference carries 26%
//     error, at 5 m 0.6%, and only past a few tens of metres does it stop mattering.
//
// 50 m is ~100 ULP of margin, leaves the horizon dip accurate to 0.001 degrees, and costs nothing: it is
// 0.05% of the 100 km shell, and with RtComposite's 100-blocks-per-km scale it only raises cameras below
// about y = 68 — which it moves by a fifth of a degree of horizon dip, well under the width of the
// drawn sun. The alternative is reformulating every ray/sphere test to take altitude instead of radius
// (the exact `2*bottom*h + h*h` form); that is worth doing only if the viewer ever needs to sit within
// metres of the shell, which nothing here does.
public static const float MIN_VIEWER_ALTITUDE_KM = 0.05;

/** Cosine of the zenith angle of the ground-tangent direction: the viewer's geometric horizon. */
public float horizonZenithCos(float viewerRadiusKm) {
    return -sqrt(max(1.0 - (ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM)
            / (viewerRadiusKm * viewerRadiusKm), 0.0));
}

// ---- Sky-view LUT parameterisation (Hillaire). Azimuth is measured FROM the light, which the dome is
// symmetric about, so two angles describe the whole sphere. The elevation mapping is split at the
// geometric horizon and squared on each side, putting the most texels exactly where the sky's gradient is
// steepest, keeping the horizon continuous and well resolved.
public float2 skyViewLutUv(float viewerRadiusKm, float viewZenithCos, float lightViewCos, int body) {
    float horizonSin = sqrt(max(viewerRadiusKm * viewerRadiusKm
            - ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM, 0.0)) / max(viewerRadiusKm, 1.0e-6);
    float horizonAngle = acos(clamp(horizonSin, -1.0, 1.0)); // angle from the DOWN axis to the horizon
    float zenithHorizonAngle = SKY_PI - horizonAngle;        // angle from the UP axis to the horizon
    float viewZenithAngle = acos(clamp(viewZenithCos, -1.0, 1.0));

    float v;
    if (viewZenithAngle < zenithHorizonAngle) {
        float coord = viewZenithAngle / max(zenithHorizonAngle, 1.0e-6);
        coord = 1.0 - sqrt(max(1.0 - coord, 0.0));
        v = coord * 0.5;
    } else {
        float coord = (viewZenithAngle - zenithHorizonAngle) / max(horizonAngle, 1.0e-6);
        v = sqrt(max(coord, 0.0)) * 0.5 + 0.5;
    }
    float u = sqrt(max(0.5 - 0.5 * lightViewCos, 0.0));

    float2 uv = unitToSubUv(float2(u, saturate(v)),
            float2(float(SKY_VIEW_LUT_W), float(SKY_VIEW_LUT_H)));
    // Fold the slice offset in after the half-texel correction so a body's rows never bleed into its
    // neighbour's: v is already inside [0.5/108, 1-0.5/108] of its own slice.
    return float2(uv.x, (uv.y + float(body)) / float(SKY_VIEW_BODY_COUNT));
}

public void skyViewLutParams(float2 uv, float viewerRadiusKm,
                             out float viewZenithCos, out float lightViewCos) {
    float2 unit = subUvToUnit(saturate(uv), float2(float(SKY_VIEW_LUT_W), float(SKY_VIEW_LUT_H)));
    float horizonSin = sqrt(max(viewerRadiusKm * viewerRadiusKm
            - ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM, 0.0)) / max(viewerRadiusKm, 1.0e-6);
    float horizonAngle = acos(clamp(horizonSin, -1.0, 1.0));
    float zenithHorizonAngle = SKY_PI - horizonAngle;

    float viewZenithAngle;
    if (unit.y < 0.5) {
        float coord = 1.0 - unit.y * 2.0;
        viewZenithAngle = zenithHorizonAngle * (1.0 - coord * coord);
    } else {
        float coord = unit.y * 2.0 - 1.0;
        viewZenithAngle = zenithHorizonAngle + horizonAngle * coord * coord;
    }
    viewZenithCos = cos(viewZenithAngle);
    lightViewCos = clamp(1.0 - 2.0 * unit.x * unit.x, -1.0, 1.0);
}

/**
 * The canonical frame the sky-view LUT is baked in: world up is +Y and the light's azimuth is placed on
 * +X. Any world configuration maps onto it, because the dome is rotationally symmetric about up and
 * mirror-symmetric about the light's meridian.
 */
public void skyViewLocalDirections(float lightZenithCos, float viewZenithCos, float lightViewCos,
                                   out float3 viewDir, out float3 lightDir) {
    float lightZenithSin = sqrt(max(1.0 - lightZenithCos * lightZenithCos, 0.0));
    lightDir = float3(lightZenithSin, lightZenithCos, 0.0);
    float viewZenithSin = sqrt(max(1.0 - viewZenithCos * viewZenithCos, 0.0));
    float lightViewSin = sqrt(max(1.0 - lightViewCos * lightViewCos, 0.0));
    viewDir = float3(viewZenithSin * lightViewCos, viewZenithCos, viewZenithSin * lightViewSin);
}

/** Cosine of the azimuth between a view direction and a light, both in world space (up = +Y). */
public float lightViewCosine(float3 viewDir, float3 lightDir) {
    float2 viewAzimuth = viewDir.xz;
    float2 lightAzimuth = lightDir.xz;
    float viewLen = length(viewAzimuth);
    float lightLen = length(lightAzimuth);
    if (viewLen < 1.0e-5 || lightLen < 1.0e-5) {
        return 1.0; // straight up/down, or a light at the zenith: azimuth is undefined and irrelevant
    }
    return clamp(dot(viewAzimuth / viewLen, lightAzimuth / lightLen), -1.0, 1.0);
}

public struct ScatteringResult {
    public float3 luminance;      // cd/m²
    public float3 multiScatAs1;   // per-unit-illuminance response used to build the multiscatter LUT
};

/**
 * Single-scattering raymarch with an optional multiple-scattering lookup, following Hillaire's
 * IntegrateScatteredLuminance.
 *
 * <p>{@code lightAngularRadius} softens the planet's shadow on the atmosphere over the light's finite
 * angular size instead of switching it per sample, preventing the transition from landing on the
 * primary march's sample lattice.
 *
 * <p>{@code clipGround} false marches straight past the planet to the far side of the shell and adds no
 * ground bounce. Evaluated exactly along the ground-tangent direction that is the limit of the
 * above-horizon sky, which is what {@code sky_view.comp} blends the below-horizon rows toward.
 */
public ScatteringResult integrateScatteredLuminance(
        float3 originKm, float3 dir, float3 lightDir, float3 illuminance,
        float lightAngularRadius, int steps, bool applyPhase,
        bool useMultiScatter, Sampler2D transmittanceLut, Sampler2D multiScatterLut,
        float groundAlbedo, bool clipGround) {
    ScatteringResult result;
    result.luminance = float3(0.0);
    result.multiScatAs1 = float3(0.0);

    float tTop = raySphereFarthest(originKm, dir, ATMOS_TOP_KM);
    if (tTop <= 0.0) {
        return result; // outside the atmosphere looking away from it
    }
    float tGround = raySphereNearest(originKm, dir, ATMOS_BOTTOM_KM);
    bool hitGround = clipGround && tGround > 0.0;
    float tMax = hitGround ? tGround : tTop;

    float cosTheta = dot(dir, lightDir);
    float phaseR = applyPhase ? rayleighPhase(cosTheta) : ISOTROPIC_PHASE;
    float phaseM = applyPhase ? miePhase(cosTheta) : ISOTROPIC_PHASE;
    float shadowSoftness = max(sin(lightAngularRadius), 1.0e-4);

    float3 throughput = float3(1.0);
    float dt = tMax / float(steps);
    [loop]
    for (int i = 0; i < steps; i++) {
        float t = (float(i) + 0.5) * dt;
        float3 p = originKm + dir * t;
        float radius = length(p);
        float3 up = p / max(radius, 1.0e-6);
        float altitude = radius - ATMOS_BOTTOM_KM;
        MediumSample medium = sampleMedium(altitude);
        float3 stepTransmittance = exp(-medium.extinction * dt);

        // Planet shadow, softened over the light's angular radius: `clearance` is how far the light sits
        // above this sample's own geometric horizon, which rises as the sample does — so high-altitude
        // samples stay lit well after the ground below them is in shadow. That altitude dependence is
        // what makes a real twilight glow, and it is the reason no artificial fill term is needed.
        float horizonDipSin = sqrt(max(1.0 - (ATMOS_BOTTOM_KM * ATMOS_BOTTOM_KM) / (radius * radius), 0.0));
        float clearance = dot(up, lightDir) + horizonDipSin;
        float lightVisibility = smoothstep(-shadowSoftness, shadowSoftness, clearance);

        float cosLightZenith = dot(up, lightDir);
        float3 transmittanceToLight = sampleTransmittance(transmittanceLut, radius, cosLightZenith);
        float3 inScatter = lightVisibility * transmittanceToLight
                * (medium.rayleigh * phaseR + medium.mie * phaseM);
        if (useMultiScatter) {
            // Multiple scattering arrives from every direction, so it couples to the total scattering
            // coefficient rather than to a phase function.
            inScatter += sampleMultiScatter(multiScatterLut, radius, cosLightZenith) * medium.scattering;
        }

        // Analytic integration of the constant-medium segment (Hillaire): exact for the step rather than
        // a midpoint sample, which is what lets this run at 32 steps without banding.
        float3 safeExtinction = max(medium.extinction, float3(1.0e-9));
        float3 scattered = illuminance * inScatter;
        result.luminance += throughput * (scattered - scattered * stepTransmittance) / safeExtinction;

        float3 msIntegral = (medium.scattering - medium.scattering * stepTransmittance) / safeExtinction;
        result.multiScatAs1 += throughput * msIntegral;

        throughput *= stepTransmittance;
    }

    if (hitGround && groundAlbedo > 0.0) {
        // Lambertian ground bounce. Almost always hidden behind terrain in a Minecraft world, but it is
        // what keeps a below-horizon direction (over a void, or through the world edge) a plausible dim
        // colour instead of black, with no separate below-horizon code path to seam against.
        float3 p = originKm + dir * tMax;
        float3 up = p / max(length(p), 1.0e-6);
        float cosLightZenith = dot(up, lightDir);
        float3 transmittanceToLight = sampleTransmittance(transmittanceLut, ATMOS_BOTTOM_KM, cosLightZenith);
        float ndl = max(cosLightZenith, 0.0);
        result.luminance += throughput * illuminance * transmittanceToLight * ndl
                * (groundAlbedo / SKY_PI);
    }
    return result;
}

// ---- Celestial geometry ------------------------------------------------------------------------

/**
 * World direction of a celestial body from Minecraft's own eased angle (EnvironmentAttributes.SUN_ANGLE /
 * MOON_ANGLE, radians) and the look package's noon tilt toward south. Angle 0 puts the body at its
 * highest point. Matches vanilla's arc: east-west travel, tilted toward +Z at its peak.
 */
public float3 celestialDirection(float angleRad, float noonTiltRad) {
    float peak = cos(angleRad);
    return float3(-sin(angleRad), cos(noonTiltRad) * peak, sin(noonTiltRad) * peak);
}

/** The pole the sun/moon arc about, and the axis the starfield wheels on. */
public float3 celestialAxis(float noonTiltRad) {
    return float3(0.0, -sin(noonTiltRad), cos(noonTiltRad));
}

/**
 * Tangent frame for a celestial body, kept level with the horizon: {@code right} is horizontal and
 * {@code up} lies in the vertical plane through the body. This keeps the sun and moon from rolling
 * about their own centres as they cross the sky. The same frame builds the visible disc and the NEE
 * light sample in math.slang, so the sampled light and the drawn body stay identical.
 */
public void celestialTangentFrame(float3 bodyDir, out float3 right, out float3 up) {
    // Near the zenith the horizontal reference degenerates; the arc's tilt keeps the sun/moon well away
    // from it in practice, so any stable fallback will do.
    float3 reference = abs(bodyDir.y) > 0.9995 ? float3(0.0, 0.0, 1.0) : float3(0.0, 1.0, 0.0);
    right = normalize(cross(reference, bodyDir));
    up = cross(bodyDir, right);
}

/**
 * Project {@code dir} into a body's tangent frame. {@code local} is the tangent-plane displacement
 * normalised by {@code sin(halfAngle)}, so {@code length(local) == 1} is the spherical-cap rim.
 * {@code normal} is the outward surface normal of the visible hemisphere, pointing toward the viewer
 * at the centre. The small margin outside the rim lets the caller antialias the edge with a narrow
 * smoothstep without clipping it.
 */
public bool celestialDiscLocal(float3 dir, float3 bodyDir, float halfAngle,
                               out float2 local, out float3 normal) {
    local = float2(0.0);
    normal = -bodyDir;
    if (halfAngle <= 1.0e-6) {
        return dot(dir, bodyDir) > 0.0;
    }
    float c = dot(dir, bodyDir);
    if (c <= 1.0e-4) {
        return false;
    }
    float3 right;
    float3 up;
    celestialTangentFrame(bodyDir, right, up);
    float sinHalf = max(sin(halfAngle), 1.0e-8);
    float2 tangent = float2(dot(dir, right), dot(dir, up)) / sinHalf;
    float radius = length(tangent);
    if (radius > 1.10) {
        return false;
    }
    float radial = min(radius, 1.0);
    float2 tangentDir = radius > 1.0e-8 ? tangent / radius : float2(0.0);
    normal = normalize(-bodyDir * sqrt(max(1.0 - radial * radial, 0.0))
            + right * tangentDir.x * radial + up * tangentDir.y * radial);
    local = tangent;
    return true;
}

/** Narrow antialiased coverage of the disc; {@code coneSpread} is one ray's angular footprint. */
public float celestialDiscCoverage(float2 local, float halfAngle, float coneSpread) {
    float edge = clamp(coneSpread / max(sin(halfAngle), 1.0e-5), 0.002, 0.12);
    return 1.0 - smoothstep(1.0 - edge, 1.0 + edge, length(local));
}

/** The direction from the moon toward the sun that produces Minecraft's 0..7 phase sequence. */
public float3 moonPhaseLightDirection(float3 moonDir, float phaseAngle) {
    float3 right;
    float3 up;
    celestialTangentFrame(moonDir, right, up);
    return normalize(-cos(phaseAngle) * moonDir + sin(phaseAngle) * right);
}

/**
 * Illuminated fraction of the visible lunar disc. A sphere lit from angle {@code phaseAngle} has a
 * projected lit fraction of (1 + cos(phaseAngle)) / 2; using that exact fraction keeps the visible
 * phase and the phase-weighted NEE irradiance on the same energy budget.
 */
public float moonLitFraction(float moonPhaseIndex) {
    float phaseAngle = clamp(moonPhaseIndex, 0.0, 8.0) * (SKY_PI / 4.0);
    return 0.5 * (1.0 + cos(phaseAngle));
}

/**
 * Lunar phase mask on the visible hemisphere. The terminator is narrow but not a hard step: the
 * smoothstep represents the finite angular size of the solar source and keeps the mask stable under
 * temporal accumulation. {@code earthshine} is the unlit-side floor.
 */
public float moonPhaseMask(float3 normal, float3 phaseLightDir, float phaseAngle, float earthshine) {
    // The projected terminator is widest at quarter phase. At full and new moon it collapses to the
    // limb, so the tiny floor keeps the mask numerically smooth without lighting a visible ring there.
    float sinPhase = sin(phaseAngle);
    if (abs(sinPhase) < 1.0e-5) {
        // At the two discrete end states the terminator is exactly on the limb. A symmetric soft
        // threshold would put a half-lit ring around the disc there, so resolve the end states
        // directly: full moon is entirely lit and new moon is entirely earthshine.
        return cos(phaseAngle) > 0.0 ? 1.0 : saturate(earthshine);
    }
    float width = 0.02 * abs(sinPhase);
    float lit = smoothstep(-width, width, dot(normal, phaseLightDir));
    return lerp(saturate(earthshine), 1.0, lit);
}

// ---- Per-frame sky state ------------------------------------------------------------------------
//
// WorldPush carries only what the CPU alone can know: Minecraft's four eased celestial angles, its star
// brightness, the moon phase, the sky mode selected from the dimension, and the immutable look-package
// constants. Every direction, colour, level, and transmittance is derived here so atmospheric physics
// has one implementation.

public static const int SKY_MODE_EARTH  = 0;
public static const int SKY_MODE_NETHER = 1;
public static const int SKY_MODE_END    = 2;

// Boosted starfield radiance for the End void: bright enough to read against the indigo background
// under night-adapted auto exposure without clipping the densest star cores.
public static const float END_STAR_LUMINANCE_CDM2 = 36.0;

public struct SkyState {
    public int    skyMode;            // 0 Earth/other, 1 Nether, 2 End
    public float3 sunDir;
    public float3 moonDir;
    public float  sunIlluminance;      // lux, top of atmosphere
    public float  moonFullIlluminance; // lux, top of atmosphere at full moon
    public float  moonIlluminance;     // lux, scaled by phase and earthshine
    public float  viewerRadiusKm;      // planet centre to viewer
    public float  sunAngularRadius;    // visible/NEE half-angle, also the planet-shadow softness
    public float  moonAngularRadius;
    public float  starAngle;
    public float  starLuminance;       // cd/m², MC's star brightness times the look package's anchor
    public float  airglowLuminance;    // cd/m², the real moonless-night floor (airglow + unresolved stars)
    public float  noonTilt;
    public float  groundAlbedo;
    public float  horizonSoften;       // radians below the horizon over which the ground fades in
    public float  moonPhaseIndex;      // 0 full .. 4 new .. 7 waxing gibbous
    public float  moonPhaseAngle;      // radians, 0 full .. π new
    public float  moonEarthshine;      // unlit-side radiance fraction
    public float  moonPhaseFactor;     // mean visible radiance / full-moon radiance
    public float  sunQuality;          // 0 Low, 1 Medium, 2 High corona lobes
    public float  sunCorona;           // additive corona strength
};

public SkyState skyState(WorldPush push) {
    SkyState s;
    int rawSkyMode = int(round(push.skyLook2.x));
    s.skyMode = (rawSkyMode == SKY_MODE_NETHER || rawSkyMode == SKY_MODE_END)
            ? rawSkyMode : SKY_MODE_EARTH;
    s.noonTilt = push.skyLook1.x;
    s.sunDir = celestialDirection(push.celestial.x, s.noonTilt);
    s.moonDir = celestialDirection(push.celestial.y, s.noonTilt);
    s.sunIlluminance = push.skyLook0.x;
    s.moonFullIlluminance = push.skyLook0.y;
    s.moonPhaseIndex = push.skyLook2.w;
    s.moonPhaseAngle = clamp(s.moonPhaseIndex, 0.0, 8.0) * (SKY_PI / 4.0);
    // Earthshine is the unlit-side floor. The phase-weighted total irradiance is what NEE consumes;
    // the visible disc uses the same floor and the same projected lit fraction.
    s.moonEarthshine = saturate(push.skyLook1.w);
    s.moonPhaseFactor = s.moonEarthshine
            + (1.0 - s.moonEarthshine) * moonLitFraction(s.moonPhaseIndex);
    s.moonIlluminance = s.moonFullIlluminance * s.moonPhaseFactor;
    s.viewerRadiusKm = ATMOS_BOTTOM_KM + max(push.skyLook2.z, MIN_VIEWER_ALTITUDE_KM);
    s.sunAngularRadius = push.skyLook1.y;
    s.moonAngularRadius = push.skyLook1.z;
    s.starAngle = push.celestial.z;
    s.starLuminance = push.celestial.w * push.skyLook0.w;
    s.airglowLuminance = push.skyLook0.z;
    s.groundAlbedo = push.skyLook3.x;
    s.horizonSoften = push.skyLook3.y;
    s.sunQuality = push.skyLook3.z;
    s.sunCorona = push.skyLook3.w;
    return s;
}

/**
 * Dimension-specific clear-sky radiance in linear BT.709 cd/m². Earth and other dimensions return
 * zero because their sky comes from the physical atmosphere LUTs via {@link skyViewRadiance}.
 *
 * <p>The Nether is a deep crimson/maroon haze with a warmer ember glow toward the horizon and upper
 * ceiling plus subtle large-scale variation. The End is a dark indigo/violet void crossed by a soft
 * tilted nebula band and lavender core; both stay in a readable photometric range under auto exposure
 * without requiring a celestial disc.
 */
public float3 dimensionSkyRadiance(float3 dir, SkyState state) {
    float lenSq = dot(dir, dir);
    float3 d = lenSq > 1.0e-8 ? dir * rsqrt(lenSq) : float3(0.0, 1.0, 0.0);
    if (state.skyMode == SKY_MODE_NETHER) {
        float wave = sin(d.x * 2.6 + d.y * 1.7 + 0.6) * cos(d.z * 2.2 - d.y * 1.3 + 1.1)
                + 0.45 * sin(d.x * 4.1 - d.z * 3.3 + d.y * 2.5 + 2.0);
        float variation = 1.0 + 0.09 * wave;
        float horizon = exp(-abs(d.y) * 4.2);
        float ceiling = smoothstep(0.12, 0.95, d.y);
        float3 baseHaze = float3(2.4, 0.20, 0.16);
        float3 horizonEmber = float3(3.6, 0.95, 0.16) * horizon;
        float3 ceilingEmber = float3(2.4, 0.72, 0.12) * ceiling;
        return max((baseHaze + horizonEmber + ceilingEmber) * variation, float3(0.0));
    }
    if (state.skyMode == SKY_MODE_END) {
        float3 bandNormal = normalize(float3(0.78, 0.60, -0.12));
        float bandAxis = dot(d, bandNormal);
        float band = exp(-bandAxis * bandAxis * 8.5);
        float bandCore = exp(-bandAxis * bandAxis * 30.0);
        float wave = sin(d.x * 3.1 + d.z * 2.6 + d.y * 1.9 + 0.8)
                * cos(d.x * 1.7 - d.z * 2.9 + 0.4);
        float3 voidColor = float3(0.55, 0.40, 1.35);
        float3 bandColor = float3(1.35, 0.85, 2.05);
        float3 coreColor = float3(0.85, 0.62, 1.10);
        float3 color = voidColor * (1.0 + 0.08 * wave)
                + bandColor * (band * (0.65 + 0.35 * wave))
                + coreColor * (bandCore * 0.65);
        return max(color, float3(0.0));
    }
    return float3(0.0);
}

/**
 * Earth atmosphere radiance in one direction from the two celestial slices of this frame's sky-view LUT.
 * The caller supplies the sampler so the miss shader, weather ambient, and the underwater fill can
 * share one fetch pattern without binding the LUT into this module.
 */
public float3 skyViewRadiance(Sampler2D lut, float3 dir, SkyState state) {
    float2 sunUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.sunDir), SKY_VIEW_BODY_SUN);
    float2 moonUv = skyViewLutUv(state.viewerRadiusKm, dir.y,
            lightViewCosine(dir, state.moonDir), SKY_VIEW_BODY_MOON);
    return lut.SampleLevel(sunUv, 0.0).rgb + lut.SampleLevel(moonUv, 0.0).rgb;
}

public struct CelestialLight {
    public float3 dir;
    public float3 illuminance;  // linear BT.709, lux at the viewer
    public float  halfAngle;    // the same visible/NEE radius used by world.rmiss
    public bool   isMoon;
    public float  moonPhaseAngle;
    public float  moonEarthshine;
    public float  moonPhaseFactor;
};

// Solar limb darkening. The mean is the solid-angle average of the physical limb law, so dividing by
// it preserves the look package's total solar irradiance while shaping the disc and its specular NEE
// footprint.
public static const float SUN_LIMB_U1 = 0.55;
public static const float SUN_LIMB_U2 = 0.25;

public float sunLimbDarkening(float mu) {
    float oneMinusMu = 1.0 - saturate(mu);
    return saturate(1.0 - SUN_LIMB_U1 * oneMinusMu
            - SUN_LIMB_U2 * oneMinusMu * oneMinusMu);
}

/**
 * Solid-angle mean of {@link sunLimbDarkening} over a spherical cap of half-angle {@code halfAngle}.
 *
 * <p>At sky position r (normalised by the cap rim), the physical limb coordinate is
 * mu = sqrt(1 - r^2), and dOmega is proportional to r dr. The integral is therefore
 * 2 * integral_0^1 I(sqrt(1-r^2)) r dr, not the mean over angular distance. The coefficients are a
 * least-squares fit to that integral over the package's 0..20 degree range; the fit is within 1.5e-7
 * of a 128-point quadrature, and at the default 0.6 degree radius it evaluates to 0.7749973.
 */
public float sunLimbSolidAngleMean(float halfAngle) {
    float x = sin(halfAngle);
    x *= x;
    return 0.775 - x * (0.0245828435 + x * (0.0135519817
            + x * (0.0088205733 + x * 0.0085018860)));
}

/**
 * Relative radiance at one sample inside a celestial disc. The mean over the disc is one, so NEE can
 * keep using the look package's total illuminance while reproducing the visible sun's limb darkening
 * and the moon's phase mask. A sample outside the disc contributes zero.
 */
public float celestialRadianceWeight(CelestialLight light, float3 dir) {
    // Zero/near-zero half-angle is the point-like directional convention (no visible disc); the weight
    // stays 1.0 so NEE keeps the full illuminance without sampling a disc.
    if (light.halfAngle <= 1.0e-6) {
        return 1.0;
    }
    float2 local;
    float3 normal;
    if (!celestialDiscLocal(dir, light.dir, light.halfAngle, local, normal)) {
        return 0.0;
    }
    if (!light.isMoon) {
        float mu = sqrt(max(1.0 - dot(local, local), 0.0));
        return sunLimbDarkening(mu) / sunLimbSolidAngleMean(light.halfAngle);
    }
    float3 phaseLightDir = moonPhaseLightDirection(light.dir, light.moonPhaseAngle);
    float mask = moonPhaseMask(normal, phaseLightDir, light.moonPhaseAngle, light.moonEarthshine);
    return mask / max(light.moonPhaseFactor, 1.0e-6);
}

/**
 * The single directional light NEE samples. Earth picks whichever of the sun and moon actually
 * delivers more light after atmospheric extinction; Nether has no direct light, and End returns a
 * fixed dim cool-lavender fill with no visible disc.
 *
 * <p>There is deliberately no crossfade between sun and moon. The extinction along a horizon-grazing
 * path is enormous (roughly 70 air masses), so both bodies are already within a rounding error of zero
 * at the moment the choice flips, making the handoff invisible without an authored smoothstep.
 */
public CelestialLight dominantCelestialLight(SkyState s, Sampler2D transmittanceLut) {
    if (s.skyMode == SKY_MODE_NETHER) {
        CelestialLight none;
        none.dir = float3(0.0, 1.0, 0.0);
        none.illuminance = float3(0.0);
        none.halfAngle = 0.0;
        none.isMoon = false;
        none.moonPhaseAngle = 0.0;
        none.moonEarthshine = 0.0;
        none.moonPhaseFactor = 1.0;
        return none;
    }
    if (s.skyMode == SKY_MODE_END) {
        // Fixed dim cool-lavender directional fill: lights terrain and water without a visible disc.
        CelestialLight endLight;
        endLight.dir = normalize(float3(0.35, 0.62, 0.70));
        endLight.illuminance = float3(1.95, 1.75, 2.55);
        endLight.halfAngle = 0.0;
        endLight.isMoon = false;
        endLight.moonPhaseAngle = 0.0;
        endLight.moonEarthshine = 0.0;
        endLight.moonPhaseFactor = 1.0;
        return endLight;
    }
    float3 sunLux = s.sunIlluminance
            * transmittanceToSpace(transmittanceLut, s.viewerRadiusKm, s.sunDir, s.sunAngularRadius);
    // Moonlight is sunlight reflected off a grey body: its colour is the sun's, not a cool tint. The blue
    // cast of a moonlit night is the viewer's own scotopic response, which belongs in the look transform,
    // not in the light's spectrum.
    float3 moonLux = s.moonIlluminance
            * transmittanceToSpace(transmittanceLut, s.viewerRadiusKm, s.moonDir, s.moonAngularRadius);

    CelestialLight light;
    if (dot(sunLux, float3(0.2126, 0.7152, 0.0722)) >= dot(moonLux, float3(0.2126, 0.7152, 0.0722))) {
        light.dir = s.sunDir;
        light.illuminance = sunLux;
        light.halfAngle = s.sunAngularRadius;
        light.isMoon = false;
        light.moonPhaseAngle = 0.0;
        light.moonEarthshine = 0.0;
        light.moonPhaseFactor = 1.0;
    } else {
        light.dir = s.moonDir;
        light.illuminance = moonLux;
        light.halfAngle = s.moonAngularRadius;
        light.isMoon = true;
        light.moonPhaseAngle = s.moonPhaseAngle;
        light.moonEarthshine = s.moonEarthshine;
        light.moonPhaseFactor = s.moonPhaseFactor;
    }
    return light;
}
