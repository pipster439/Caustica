// Ray miss = sky. Earth samples the two sky-view LUT slices (sun + moon) and adds procedural
// celestial discs, the starfield, the night airglow floor, and storm scaling. Nether and End bypass
// the atmosphere LUTs and use dimensionSkyRadiance instead: Nether returns crimson/ember haze, End
// returns the indigo void plus boosted stars, and neither renders sun/moon discs. Everything
// physical lives in sky.slang, shared verbatim with the LUT bakes, so the sky a ray sees and the sky
// the LUT holds cannot diverge.
//
// Atmospheric scattering is amortized into the per-frame LUT. Analytic stars, airglow, and procedural
// sun/moon discs are combined with that physical result here.
//
// Celestial discs are gated by a packed payload flag, which raygen sets per-ray from the path state: true
// on the primary ray and after every specular/dielectric bounce (so the sun/moon appear in water, glass
// and metal reflections/refractions), false after a diffuse vertex did sun/moon NEE — otherwise the disc
// would be counted twice against the direct light and show up as fireflies. The atmosphere and the stars
// are added on every miss at any bounce: stars are not a NEE light, so they never double-count.
import world_common;
import sky;
import bindings;

// The vanilla celestials atlas is not sampled: both bodies are procedural discs. The disc radiance is
// derived from the look package's total illuminance and the solid angle of the same spherical cap NEE
// samples (L = E / Ω). That keeps the visible body's total power equal to the light on terrain and
// guarantees that the disc and its specular reflection have the same angular size.
float3 discRadiance(float illuminance, float halfAngle) {
    float solidAngle = max(2.0 * SKY_PI * (1.0 - cos(halfAngle)), 1.0e-12);
    return float3(illuminance / solidAngle);
}

// Dave Hoskins' hash13 (https://www.shadertoy.com/view/4djSRW): well-distributed and pattern-free.
float hash13(float3 p3) {
    p3 = frac(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return frac((p3.x + p3.y) * p3.z);
}

float moonValueNoise(float3 p) {
    float3 cell = floor(p);
    float3 f = frac(p);
    f = f * f * (3.0 - 2.0 * f);
    float n000 = hash13(cell + float3(0.0, 0.0, 0.0));
    float n100 = hash13(cell + float3(1.0, 0.0, 0.0));
    float n010 = hash13(cell + float3(0.0, 1.0, 0.0));
    float n110 = hash13(cell + float3(1.0, 1.0, 0.0));
    float n001 = hash13(cell + float3(0.0, 0.0, 1.0));
    float n101 = hash13(cell + float3(1.0, 0.0, 1.0));
    float n011 = hash13(cell + float3(0.0, 1.0, 1.0));
    float n111 = hash13(cell + float3(1.0, 1.0, 1.0));
    float x00 = lerp(n000, n100, f.x);
    float x10 = lerp(n010, n110, f.x);
    float x01 = lerp(n001, n101, f.x);
    float x11 = lerp(n011, n111, f.x);
    return lerp(lerp(x00, x10, f.y), lerp(x01, x11, f.y), f.z);
}

// Slight, mean-one maria modulation. Keeping the mean at one lets the visible disc and NEE share the
// same photometric anchor without a texture-specific correction factor.
float moonSurfaceAlbedo(float3 normal) {
    float maria = moonValueNoise(normal * 4.0 + 1.7) * 0.65
            + moonValueNoise(normal * 11.0 - 3.1) * 0.35;
    return 1.0 + 0.12 * (maria - 0.5);
}

// Rotate v about a unit axis by angle (Rodrigues). Used to wheel the starfield about the celestial pole.
float3 rotateAxis(float3 v, float3 axis, float ang) {
    float c = cos(ang), s = sin(ang);
    return v * c + cross(axis, v) * s + axis * dot(axis, v) * (1.0 - c);
}

// Procedural starfield, a faithful port of vanilla's buildStars(): ~1500 discrete stars at random sphere
// directions, each a small SQUARE billboard of random size and rotation. A cube-map grid is the spatial
// accelerator — at most one star per cell, at a hashed position inset from the cell edges (so its square
// never crosses into a neighbour), drawn as a hash-rotated square of hashed size. The lookup direction is
// rotated about the celestial pole by -starAngle so the field wheels with world time like the real sky.
static const float STAR_CELLS     = 21.0;  // cube-face grid resolution; with the threshold gives ~1500 stars
static const float STAR_THRESHOLD = 0.86;  // cell occupancy cutoff (higher = fewer stars)
static const float STAR_HALF      = 0.045; // star half-size as a fraction of a cell (≈ vanilla 0.11° at centre)
float3 stars(float3 dir, SkyState state, float3 extinction, float luminance, bool horizonGate) {
    if (luminance <= 0.0 || (horizonGate && dir.y <= 0.0)) {
        return float3(0.0);
    }
    // Negative angle: rotating the LOOKUP direction is the inverse of rotating star geometry, so
    // -starAngle makes the field wheel the SAME way the sun and moon do.
    float3 sdir = rotateAxis(dir, normalize(celestialAxis(state.noonTilt)), -state.starAngle);
    // Cube-map face + 2D gnomonic uv → uniform square cells, no pole/equator distortion.
    float3 a = abs(sdir);
    float2 uv;
    float face;
    if (a.x >= a.y && a.x >= a.z)      { uv = sdir.yz / a.x; face = sdir.x > 0.0 ? 0.0 : 1.0; }
    else if (a.y >= a.z)               { uv = sdir.xz / a.y; face = sdir.y > 0.0 ? 2.0 : 3.0; }
    else                               { uv = sdir.xy / a.z; face = sdir.z > 0.0 ? 4.0 : 5.0; }
    float2 g = uv * STAR_CELLS;
    float3 id = float3(floor(g), face);
    if (hash13(id) < STAR_THRESHOLD) {
        return float3(0.0); // no star in this cell
    }
    float sz = STAR_HALF * (0.6 + 0.8 * hash13(id + 53.0));
    float inset = sz * 1.5; // keeps the rotated square clear of the cell edge
    float2 center = inset + (1.0 - 2.0 * inset) * float2(hash13(id + 11.0), hash13(id + 23.0));
    float2 q = frac(g) - center;
    float ang = hash13(id + 91.0) * 6.2831853;            // random per-star rotation (vanilla zRot)
    float cs = cos(ang), sn = sin(ang);
    q = float2(cs * q.x - sn * q.y, sn * q.x + cs * q.y); // GLSL mat2(cs,-sn,sn,cs) * q, written out
    float box = max(abs(q.x), abs(q.y));                  // Chebyshev distance → square
    float star = 1.0 - smoothstep(sz * 0.6, sz, box);     // soft-edged square (helps DLSS stability)
    if (star <= 0.0) {
        return float3(0.0);
    }
    float bright = 0.55 + 0.45 * hash13(id + 71.0);       // mild per-star brightness variation
    // Per-star colour temperature: a hash picks a spot on a warm-orange to blue-white ramp, matching real
    // star populations. Extinction reddens and dims them toward the horizon on the atmosphere's curve.
    float3 starColor = lerp(float3(0.78, 0.60, 0.42), float3(0.50, 0.62, 0.95), hash13(id + 137.0));
    return star * bright * starColor * luminance * extinction;
}

/** Clear-sky radiance for a world direction: dimension sky for Nether/End, atmosphere LUT for Earth. */
float3 skyDome(float3 dir, SkyState state) {
    if (state.skyMode != SKY_MODE_EARTH) {
        return dimensionSkyRadiance(dir, state);
    }
    return skyViewRadiance(skyViewLut, dir, state);
}

[shader("miss")]
void main(inout Payload payload) {
    WorldPush worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    SkyState state = skyState(worldPush);
    float3 origin = WorldRayOrigin();
    float3 dir = normalize(WorldRayDirection());
    bool showCelestial = (payload.flags & PAYLOAD_SHOW_CELESTIAL) != 0u;

    float3 color = skyDome(dir, state);
    if (state.skyMode == SKY_MODE_EARTH) {
        float directVis = weatherCelestialDirectVisibility(worldPush);
        if (directVis < 0.999) {
            // Under overcast precipitation, replace the sun-side Mie aureole with the azimuth-neutral
            // sky elevation profile so wet ground and water do not reflect a bright solar hotspot.
            float2 horiz = float2(-state.sunDir.z, state.sunDir.x);
            float hLen = length(horiz);
            float2 perpHoriz = hLen > 1.0e-4 ? (horiz / hLen) : float2(1.0, 0.0);
            float dirHoriz = sqrt(max(1.0 - dir.y * dir.y, 0.0));
            float3 overcastDir = float3(perpHoriz.x * dirHoriz, dir.y, perpHoriz.y * dirHoriz);
            color = directVis > 0.0
                    ? lerp(skyDome(overcastDir, state), color, directVis)
                    : skyDome(overcastDir, state);
        }

        // Airglow plus integrated unresolved starlight: the real floor of a moonless night sky (~1e-3 cd/m²),
        // isotropic because it is emitted by the upper atmosphere itself rather than scattered from a body.
        // The layer sits above the viewer, so a below-horizon ray hits the planet and must not see it. The
        // narrow smoothstep keeps the cutoff free of a hard seam while matching the starfield's horizon gate.
        color += state.airglowLuminance * smoothstep(0.0, 0.01, dir.y);

        // Extinction along the view ray: stars redden and dim into the horizon on exactly the curve the sky
        // itself follows, because it is the same LUT that produced the sky. Zero angular radius — a star is a
        // point, so it sets at the horizon line.
        float3 extinction = transmittanceToSpace(transmittanceLut, state.viewerRadiusKm, dir, 0.0);
        color += stars(dir, state, extinction, state.starLuminance, true) * directVis;

        // A storm dims the clear-sky background and stars. The visible discs are added below with
        // weatherStormSunScale, the same direct-sun factor terrain NEE uses, so they are not attenuated
        // by the sky-luminance scale a second time. Cloud and fog ambience is dimmed separately from the
        // same pushed storm scale, so an overcast storm cannot retain the photometric daylight of a clear sky.
        color *= weatherStormSkyScale(worldPush);

        // Lightning brightens the storm sky transiently in the strike direction so open-sky pixels,
        // clouds, and water/puddle reflections pick up the flash without raising the steady storm level.
        if (weatherLightningActive(worldPush)) {
            float3 flashDir = weatherLightningDirection(worldPush);
            float align = saturate(dot(dir, flashDir));
            float flashSky = weatherLightningFlash(worldPush) * 1800.0
                    * (0.12 + 0.88 * pow(align, 4.0))
                    * smoothstep(-0.06, 0.12, dir.y);
            color += WEATHER_LIGHTNING_COLOR * flashSky;
        }

        if (showCelestial && directVis > 1.0e-4) {
            float stormSunScale = weatherStormSunScale(worldPush) * directVis;
            float2 local;
            float3 normal;
            float coneSpread = unpackHalf2(payload.rayCone).y;
            if (state.sunAngularRadius > 1.0e-6
                    && celestialDiscLocal(dir, state.sunDir, state.sunAngularRadius, local, normal)) {
                float coverage = celestialDiscCoverage(local, state.sunAngularRadius, coneSpread);
                float mu = sqrt(max(1.0 - dot(local, local), 0.0));
                float limb = sunLimbDarkening(mu)
                        / sunLimbSolidAngleMean(state.sunAngularRadius);
                float3 sunExtinction = transmittanceToSpace(transmittanceLut, state.viewerRadiusKm,
                        dir, state.sunAngularRadius);
                color += discRadiance(state.sunIlluminance, state.sunAngularRadius)
                        * limb * coverage * sunExtinction * stormSunScale;
            }
            // Additive solar corona outside the disc. Its peak radiance is independent of disc radius, so
            // enlarging the sun widens the glow instead of multiplying energy; quality adds wider lobes.
            if (state.sunCorona > 0.0 && state.sunAngularRadius > 1.0e-6) {
                float cosSun = dot(dir, state.sunDir);
                if (cosSun > 0.0) {
                    float theta = acos(clamp(cosSun, -1.0, 1.0));
                    float x = theta / max(state.sunAngularRadius, 1.0e-4);
                    if (x < 7.0) {
                        float edge = max(x - 0.95, 0.0);
                        float halo = exp(-edge * 7.0) * 0.70;
                        if (state.sunQuality >= 0.5) {
                            halo += exp(-edge * 2.1) * 0.20;
                        }
                        if (state.sunQuality >= 1.5) {
                            halo += exp(-edge * 0.60) * 0.09;
                        }
                        halo *= smoothstep(0.92, 1.03, x);
                        float3 sunExt = transmittanceToSpace(transmittanceLut, state.viewerRadiusKm,
                                state.sunDir, state.sunAngularRadius);
                        color += float3(state.sunIlluminance * state.sunCorona * 0.075 * halo)
                                * sunExt * stormSunScale;
                    }
                }
            }
            if (state.moonAngularRadius > 1.0e-6
                    && celestialDiscLocal(dir, state.moonDir, state.moonAngularRadius, local, normal)) {
                float coverage = celestialDiscCoverage(local, state.moonAngularRadius, coneSpread);
                float3 phaseLightDir = moonPhaseLightDirection(state.moonDir, state.moonPhaseAngle);
                float shade = moonPhaseMask(normal, phaseLightDir, state.moonPhaseAngle,
                        state.moonEarthshine);
                float maria = moonSurfaceAlbedo(normal);
                float3 moonExtinction = transmittanceToSpace(transmittanceLut, state.viewerRadiusKm,
                        dir, state.moonAngularRadius);
                color += discRadiance(state.moonFullIlluminance, state.moonAngularRadius)
                        * shade * maria * coverage * moonExtinction * stormSunScale;
            }
            // No separate horizon gate on either body. Extinction fades over the body's own angular radius,
            // the same radius NEE uses for its horizon softness, so the drawn disc and its direct light set
            // together instead of the disc switching off at a mathematical line.
        }
    } else if (state.skyMode == SKY_MODE_END) {
        // The End void has no atmosphere: stars are unattenuated and visible across the whole sphere.
        color += stars(dir, state, float3(1.0), END_STAR_LUMINANCE_CDM2, false);
    }

    // Clouds, height fog, cave dust, and shadowed light shafts are composited by the ray-generation
    // stage (indirect.rgen) over this clear-sky radiance: only raygen can trace the sun/moon shadow
    // rays needed for shafts, and this keeps the miss shader free of weather state.

    // The sky goes out in absolute scene units at full fp32 — packSky writes the payload's three surface
    // words as raw floats rather than halves, which is why the small sun disc's high cd/m² needs neither a
    // pre-exposure scale nor a clamp to stay representable. The fp16 ceiling reappears only at world.rgen's
    // outImage store, where the finite-half clamp is applied. packSky also
    // overwrites the normal view, so there is no separate normal clear below.
    packSky(payload, bt709ToAcesCg(max(color, float3(0.0))));
    payload.hitT = -1.0;
    payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
    payload.f0 = half3(0.0h, 0.0h, 0.0h);
    payload.flags = 0u;
    payload.roughMetal = packHalf2(float2(1.0, 0.0));
    payload.emissionSss = packHalf2(float2(0.0, 0.0));
    payload.iorTransmission = packHalf2(float2(1.0, 0.0));
    payload.rayCone = 0u;
}
