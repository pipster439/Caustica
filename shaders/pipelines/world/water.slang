// Water surface: the wave spectrum (with its analytic time derivative), the normal perturbation it
// drives, and the caustic term that differentiates the same field. Depends on core.


// Animated surface waves — a directional wave spectrum, gradient-only (the surface stays geometrically
// flat; only the normal tilts). Three things make it read as water rather than animated glass:
//  * Sharp-crested profile: each component is h = a·exp(S·(sin φ − 1)) — peaked crests, wide flat
//    troughs (pure sines look like rolling jelly). Still C∞ smooth with an exact analytic gradient.
//  * Real deep-water dispersion ω = √(g·k): long swell strides past (λ=14 m → ~4.7 m/s) while short
//    chop flutters nearly in place — wrong relative speeds are the biggest tell of fake water.
//  * Wind + meander: headings spread around a fixed wind direction (tight for the swell, wide for the
//    chop), and the largest components' phase is modulated along their crest (chain-ruled into the
//    gradient) so wavefronts wander instead of ruling straight periodic lines across the sea.
// The domain is world-anchored (see applyWaterWaves) so the pattern is pinned in world space, and the
// caustics (waterCaustic) differentiate this same field, so they stay in sync with the visible ripples.

import world_common;
import world_core;
import medium;
import ambient_effects;

public static const float WATER_WAVE_STRENGTH = 0.3;  // slope scale (higher = choppier glints / more broken reflections)
public static const float WAVE_SPEED = 0.8;           // global time scale; dispersion keeps relative speeds physical
public static const int   WAVE_COUNT = 10;            // λ = 14 m … 0.38 m (each octave 1.5× shorter)
public static const float WAVE_G = 9.81;
public static const float2 WAVE_WIND = normalize(float2(1.0, 0.35)); // dominant travel direction
public static const float WAVE_MEANDER = 1.1;         // crest phase-wobble amplitude (rad) on the long components
// Isotropic scattering coefficient per block. Absorption carries the biome tint, so this stays
// nearly neutral and the in-scattered fill keeps the water's blue-green transmission instead of
// re-brightening the red channel the tint absorbed.
public static const float3 WATER_SCATTERING = float3(0.006, 0.007, 0.008);
// Fraction of sky radiance that crosses a flat water surface. The refracted cone actually
// concentrates the sky by about the square of the index ratio (~1.77) while the interface reflects
// only ~2%; this scalar deliberately ignores that concentration and keeps a small Fresnel loss, so
// the fill stays conservative.
public static const float WATER_SURFACE_TRANSMISSION = 0.96;
// A miss inside a water volume has no known exit. The fill uses this short bound instead of the ray's
// far plane so unknown geometry cannot become a window to the sky.
public static const float WATER_MISS_SCATTER_DISTANCE = 32.0;

// Depth below the camera's water surface at the midpoint of a ray segment. The host publishes the
// eye's depth in waterAnchor.w; camOffset.y is the eye's terrain-rebased Y, so the surface Y stays in
// the same space as every hit position. A zero host depth means the camera is above water, and the
// caller deliberately falls back to the surface-adjacent (depth 0) form.
public float waterDepthAtMidpoint(float3 start, float3 dir, float distanceBlocks) {
    float cameraDepth = max(worldPush.waterAnchor.w, 0.0);
    if (cameraDepth <= 0.0) {
        return 0.0;
    }
    float surfaceY = worldPush.camOffset.y + cameraDepth;
    float midpointY = start.y + dir.y * max(distanceBlocks, 0.0) * 0.5;
    return max(surfaceY - midpointY, 0.0);
}

// Depth below a caller-tracked water surface Y at the midpoint of a ray segment. Unlike
// waterDepthAtMidpoint this stays valid when the camera is above water and the segment entered a
// refracted water volume, so deep refracted views receive the same depth-tinted fill.
public float waterDepthAtSurface(float3 start, float3 dir, float distanceBlocks, float surfaceY) {
    float midpointY = start.y + dir.y * max(distanceBlocks, 0.0) * 0.5;
    return max(surfaceY - midpointY, 0.0);
}

public float waterWaveLodWeight(float wavelength, float footprint) {
    float cyclesPerPixel = max(footprint, 0.0) / max(wavelength, 1.0e-4);
    return 1.0 - smoothstep(0.25, 0.5, cyclesPerPixel);
}

// One walk of the wave spectrum, shared by every consumer so the spectrum constants exist once. WITH_DT
// is a generic so the derivative terms are compiled out entirely for callers that only want the
// gradient — the trigonometry is shared, but the chain-rule work is not free.
public void waterWaveSpectrum<let WITH_DT : int>(float2 p, float t, float footprint,
                                          out float2 grad, out float2 gradDt) {
    t *= WAVE_SPEED;
    grad = float2(0.0, 0.0);
    gradDt = float2(0.0, 0.0);
    float lambda = 14.0;
    [loop]
    for (int i = 0; i < WAVE_COUNT; i++) {
        float lodWeight = waterWaveLodWeight(lambda, footprint);
        if (lodWeight <= 0.0) break;
        float fi = float(i);
        // Analytic per-wave steepness a*k: gentle in the long swell, peaked in mid/short chop.
        float qSteepness = 0.028 + 0.038 * exp(-0.095 * (fi - 5.4) * (fi - 5.4));
        float k = 2.0 * PI / lambda;
        float w = sqrt(WAVE_G * k);   // deep-water dispersion: phase speed √(g/k)
        // Heading: deterministic irregular spread about the wind, widening down the spectrum.
        float spread = (0.15 + 0.11 * fi) * sin(fi * 2.4 + 1.3);
        float cs = cos(spread), sn = sin(spread);
        float2 d = float2(WAVE_WIND.x * cs - WAVE_WIND.y * sn, WAVE_WIND.x * sn + WAVE_WIND.y * cs);
        float ph = k * dot(d, p) - w * t + 1.7 * fi * fi;
        float2 dph = k * d;
        float phDt = -w;                      // ∂φ/∂t
        float2 dphDt = float2(0.0, 0.0);      // ∂(∇φ)/∂t
        if (i < 4) { // meander only the components whose fronts are long enough to read as lines
            float2 pd = float2(-d.y, d.x);
            float wph = 0.4 * k * dot(pd, p) + 0.5 * w * t;
            ph += WAVE_MEANDER * sin(wph);
            dph += (WAVE_MEANDER * cos(wph) * 0.4 * k) * pd;
            if (WITH_DT != 0) {
                float wphDt = 0.5 * w;
                phDt += WAVE_MEANDER * cos(wph) * wphDt;
                dphDt = (-WAVE_MEANDER * sin(wph) * wphDt * 0.4 * k) * pd;
            }
        }
        float S = 1.2 + 0.12 * fi; // crest sharpness: the short chop is choppier
        float sinPh = sin(ph);
        float cosPh = cos(ph);
        float e = exp(S * (sinPh - 1.0));
        // a = Q/k; ∇h = a·S·cos φ·e^{S(sin φ−1)}·∇φ
        float amplitude = lodWeight * (qSteepness / k) * S;
        grad += amplitude * cosPh * e * dph;
        if (WITH_DT != 0) {
            // ∂/∂t of the term above, chain-ruled through φ and ∇φ.
            gradDt += amplitude * e
                    * (phDt * (-sinPh + S * cosPh * cosPh) * dph + cosPh * dphDt);
        }
        lambda /= 1.5;
    }
    grad *= WATER_WAVE_STRENGTH;
    gradDt *= WATER_WAVE_STRENGTH;
}

public float2 waterWaveGradPush(float2 p, float t, float footprint,
                                uint worldFlags, uint64_t ambientEffectsAddr) {
    float2 grad, gradDt;
    waterWaveSpectrum<0>(p, t, footprint, grad, gradDt);
    grad += ambientRippleGradientAtPush(p, t, footprint, worldFlags, ambientEffectsAddr);
    return grad;
}

public float2 waterWaveGrad(float2 p, float t, float footprint) {
    return waterWaveGradPush(p, t, footprint, worldPush.flags, worldPush.ambientEffectsAddr);
}

public float2 waterWaveGrad(float2 p, float t) {
    return waterWaveGrad(p, t, 0.0);
}

// Evaluate the current gradient and linearly rewind it to the previous phase in one spectrum walk.
// Frame deltas are bounded on the CPU, so this avoids a second set of trigonometric/exponential work
// while remaining accurate over the sub-frame interval used by reflection reprojection.
public void waterWaveGradTemporal(float2 p, float currentT, float previousT, float footprint,
                           out float2 currentGrad, out float2 previousGrad) {
    float2 gradDt;
    waterWaveSpectrum<1>(p, currentT, footprint, currentGrad, gradDt);
    previousGrad = currentGrad - (currentT - previousT) * WAVE_SPEED * gradDt;
    currentGrad += ambientRippleGradientAt(p, currentT, footprint);
    previousGrad += ambientRippleGradientAt(p, previousT, footprint);
}

// Perturb a (near-)horizontal water surface normal by the wave field. Flowing side faces (|n.y| small)
// keep their flat geometric normal. `worldXZ` must be a world-stable coordinate (rebased hit + the pushed
// anchor) so the ripples stay pinned in the world. `nGeo` is already oriented toward the viewer, so the
// down-viewed underside (n.y < 0) takes the mirrored slope (-up).
public float3 applyWaterWaves(float3 nGeo, float2 worldXZ, float t, float footprint) {
    if (abs(nGeo.y) < 0.5) return nGeo;
    float2 grad = waterWaveGrad(worldXZ, t, footprint);
    float3 up = normalize(float3(-grad.x, 1.0, -grad.y));
    return nGeo.y >= 0.0 ? up : -up;
}

// ---- Water caustics. Sunlight refracting through the waved surface converges/diverges before it
// reaches an underwater receiver; the analytic wave field makes the true focusing factor computable
// instead of faked with a scrolling texture. Where the shadow ray of an underwater NEE vertex crossed
// water (returned by visibility() as VisibilityResult.waterHitT), evaluate the horizontal landing
// position of the refracted sun ray as a function of surface position and finite-difference it. The
// caustic intensity is the inverse Jacobian determinant of that surface→floor mapping (area compression = brightening, real
// fold caustics where det → 0). Because this uses the SAME wave field as the visible surface normals,
// the caustic pattern stays in sync with the ripples, and the per-sample solar-disc jitter
// (sampleCelestialDisc) shifts the pattern per sample → caustics physically blur with depth under
// DLSS-RR accumulation.
//
// Chromatic dispersion evaluates the same wave gradients at slightly different effective IORs per
// spectral sample, then normalizes the resulting RGB focus vector to the neutral (green) luminance
// so fold fringes separate into subtle rainbow bands while total caustic energy matches the
// monochrome field. Quality tiers (weatherGodRays.w): disabled returns 1.0; Low uses one neutral
// sample with a wider finite-difference step; Medium resolves R/G/B; High uses four spectral samples,
// a finer finite-difference step, and one extra short-wave octave for sharper fold detail.
public static const float CAUSTIC_EPS = 0.25; // medium finite-difference step (m); low-passes sub-step wave detail
public static const float CAUSTIC_EPS_LOW = 0.34;
public static const float CAUSTIC_EPS_HIGH = 0.16;
public static const float CAUSTIC_MAX = 6.0;  // focusing clamp: keeps fold-line singularities from becoming fireflies
public static const float CAUSTIC_IOR_RED = 1.324;
public static const float CAUSTIC_IOR_BLUE = 1.343;
public static const float CAUSTIC_HIGH_IOR_R = 1.319;
public static const float CAUSTIC_HIGH_IOR_G1 = 1.328;
public static const float CAUSTIC_HIGH_IOR_G2 = 1.338;
public static const float CAUSTIC_HIGH_IOR_B = 1.349;

// Horizontal landing offset of a refracted sun ray entering the surface with wave slope gradient g,
// intersected with the receiver plane h metres below. inc = sunlight travel direction (downward).
float2 causticOffsetFromGrad(float3 inc, float h, float ior, float2 g) {
    float3 nw = normalize(float3(-g.x, 1.0, -g.y));
    float3 rdw = refract(inc, nw, 1.0 / ior); // air→water: never TIR
    return rdw.xz * (h / max(-rdw.y, 0.05));
}

public float2 causticLandingFromGrad(float2 xz, float3 inc, float h, float ior, float2 g) {
    return xz + causticOffsetFromGrad(inc, h, ior, g);
}

public float2 causticLanding(float2 xz, float t, float3 inc, float h) {
    return causticLandingFromGrad(xz, inc, h, WATER_IOR, waterWaveGrad(xz, t));
}

// Single-pass directional wave spectrum gradient and symmetric 2x2 Hessian (Hxx, Hxz, Hzz) with
// footprint-based wave LOD so underwater caustics evaluate the exact Jacobian in one spectrum walk.
void waterCausticGradHessianPush(float2 p, float t, float footprint, int quality,
                                 uint worldFlags, uint64_t ambientEffectsAddr,
                                 out float2 grad, out float3 hess) {
    float wt = t * WAVE_SPEED;
    grad = float2(0.0, 0.0);
    hess = float3(0.0, 0.0, 0.0);
    float lambda = 14.0;
    [loop]
    for (int i = 0; i < WAVE_COUNT; i++) {
        float lodWeight = waterWaveLodWeight(lambda, footprint);
        if (lodWeight <= 0.0) break;
        float fi = float(i);
        float qSteepness = 0.028 + 0.038 * exp(-0.095 * (fi - 5.4) * (fi - 5.4));
        float k = 2.0 * PI / lambda;
        float w = sqrt(WAVE_G * k);
        float spread = (0.15 + 0.11 * fi) * sin(fi * 2.4 + 1.3);
        float cs = cos(spread), sn = sin(spread);
        float2 d = float2(WAVE_WIND.x * cs - WAVE_WIND.y * sn, WAVE_WIND.x * sn + WAVE_WIND.y * cs);
        float ph = k * dot(d, p) - w * wt + 1.7 * fi * fi;
        float2 dph = k * d;
        float3 ddph = float3(0.0, 0.0, 0.0);
        if (i < 4) {
            float2 pd = float2(-d.y, d.x);
            float mk = 0.4 * k;
            float wph = mk * dot(pd, p) + 0.5 * w * wt;
            float sinW = sin(wph);
            float cosW = cos(wph);
            ph += WAVE_MEANDER * sinW;
            dph += (WAVE_MEANDER * cosW * mk) * pd;
            float m2 = -WAVE_MEANDER * sinW * mk * mk;
            ddph = m2 * float3(pd.x * pd.x, pd.x * pd.y, pd.y * pd.y);
        }
        float S = 1.2 + 0.12 * fi;
        float sinPh = sin(ph);
        float cosPh = cos(ph);
        float e = exp(S * (sinPh - 1.0));
        float amplitude = lodWeight * (qSteepness / k) * S;
        grad += amplitude * cosPh * e * dph;
        float c2 = -sinPh + S * cosPh * cosPh;
        hess += amplitude * e
                * (c2 * float3(dph.x * dph.x, dph.x * dph.y, dph.y * dph.y) + cosPh * ddph);
        lambda /= 1.5;
    }
    if (quality >= 2) {
        const float extraLambda = 0.24278; // 14.0 / 1.5^10
        float extraLod = waterWaveLodWeight(extraLambda, footprint);
        if (extraLod > 0.0) {
            const float fi = float(WAVE_COUNT);
            float k = 2.0 * PI / extraLambda;
            float w = sqrt(WAVE_G * k);
            float spread = (0.15 + 0.11 * fi) * sin(fi * 2.4 + 1.3);
            float cs = cos(spread), sn = sin(spread);
            float2 d = float2(WAVE_WIND.x * cs - WAVE_WIND.y * sn,
                    WAVE_WIND.x * sn + WAVE_WIND.y * cs);
            float ph = k * dot(d, p) - w * wt + 1.7 * fi * fi;
            float2 dph = k * d;
            float S = 1.2 + 0.12 * fi;
            float sinPh = sin(ph);
            float cosPh = cos(ph);
            float e = exp(S * (sinPh - 1.0));
            float amplitude = extraLod * (0.030 / k) * S;
            grad += amplitude * cosPh * e * dph;
            float c2 = -sinPh + S * cosPh * cosPh;
            hess += amplitude * e * c2 * float3(dph.x * dph.x, dph.x * dph.y, dph.y * dph.y);
        }
    }
    grad *= WATER_WAVE_STRENGTH;
    hess *= WATER_WAVE_STRENGTH;
    float2 rippleGrad;
    float3 rippleHess;
    ambientRippleGradHessianAtPush(p, t, footprint, worldFlags, ambientEffectsAddr,
            rippleGrad, rippleHess);
    grad += rippleGrad;
    hess += rippleHess;
}

float causticFocusHessian(float3 inc, float h, float ior, float2 g0, float3 hess) {
    const float dg = 1.0e-3;
    float2 l0 = causticOffsetFromGrad(inc, h, ior, g0);
    float2 dLdgx = (causticOffsetFromGrad(inc, h, ior, g0 + float2(dg, 0.0)) - l0) * (1.0 / dg);
    float2 dLdgz = (causticOffsetFromGrad(inc, h, ior, g0 + float2(0.0, dg)) - l0) * (1.0 / dg);
    // J = I + (dL/dg) * H, where H = [[hess.x, hess.y], [hess.y, hess.z]].
    float j00 = 1.0 + dLdgx.x * hess.x + dLdgz.x * hess.y;
    float j01 = dLdgx.x * hess.y + dLdgz.x * hess.z;
    float j10 = dLdgx.y * hess.x + dLdgz.y * hess.y;
    float j11 = 1.0 + dLdgx.y * hess.y + dLdgz.y * hess.z;
    float det = abs(j00 * j11 - j01 * j10);
    return min(1.0 / max(det, 1.0e-4), CAUSTIC_MAX);
}

[noinline]
public float3 waterCausticEval(float3 exitPos, float3 lightDir, float waterDist,
                               int quality, float t, float2 waterAnchor,
                               uint worldFlags, uint64_t ambientEffectsAddr) {
    if (quality < 0) {
        return float3(1.0);
    }
    // Grazing light: the receiver-plane intersection degenerates and caustics vanish in reality anyway
    // (long slant paths absorb + the pattern smears out) — fade the effect to neutral 1.0.
    float fade = smoothstep(0.06, 0.18, lightDir.y);
    if (fade <= 0.0) {
        return float3(1.0);
    }
    float h = max(waterDist * lightDir.y, 0.05); // vertical depth of the receiver below the exit point
    float3 inc = -lightDir;
    float2 base = exitPos.xz + waterAnchor;  // world-stable wave domain (same as applyWaterWaves)
    float eps = quality == 0 ? CAUSTIC_EPS_LOW
            : (quality == 1 ? CAUSTIC_EPS : CAUSTIC_EPS_HIGH);
    // Physical solar-disc blur footprint grows with water depth while keeping tier-scaled detail
    // at shallow depths without finite-difference aliasing.
    float footprint = max(0.5 * eps, 2.0 * h * 0.026);
    float2 g0;
    float3 hess;
    waterCausticGradHessianPush(base, t, footprint, quality, worldFlags, ambientEffectsAddr,
            g0, hess);
    float neutral = causticFocusHessian(inc, h, WATER_IOR, g0, hess);
    if (quality == 0) {
        return float3(lerp(1.0, neutral, fade));
    }

    float3 focus;
    float3 neutralFocus;
    if (quality == 1) {
        focus = float3(
                causticFocusHessian(inc, h, CAUSTIC_IOR_RED, g0, hess),
                neutral,
                causticFocusHessian(inc, h, CAUSTIC_IOR_BLUE, g0, hess));
        neutralFocus = float3(neutral);
    } else {
        float fR = causticFocusHessian(inc, h, CAUSTIC_HIGH_IOR_R, g0, hess);
        float fG1 = causticFocusHessian(inc, h, CAUSTIC_HIGH_IOR_G1, g0, hess);
        float fG2 = causticFocusHessian(inc, h, CAUSTIC_HIGH_IOR_G2, g0, hess);
        float fB = causticFocusHessian(inc, h, CAUSTIC_HIGH_IOR_B, g0, hess);
        focus = float3(fR, 0.5 * (fG1 + fG2), fB);
        neutralFocus = float3(0.5 * (fG1 + fG2));
    }
    float3 caustic = lerp(float3(1.0), focus, fade);
    float3 target = lerp(float3(1.0), neutralFocus, fade);
    // Preserve the monochrome luminance at every point so dispersion changes chromaticity only.
    float luma = max(dot(caustic, ACESCG_LUMA), 1.0e-4);
    caustic *= dot(target, ACESCG_LUMA) / luma;
    return clamp(caustic, float3(0.0), float3(CAUSTIC_MAX));
}

public float3 waterCausticPush(float3 exitPos, float3 lightDir, float waterDist, WorldPush push) {
    return waterCausticEval(exitPos, lightDir, waterDist, weatherCausticQuality(push),
            push.waterParams.w, push.waterAnchor.xy, push.flags, push.ambientEffectsAddr);
}

public float3 waterCaustic(float3 exitPos, float3 lightDir, float waterDist) {
    return waterCausticPush(exitPos, lightDir, waterDist, worldPush);
}

// Radiance scattered toward the viewer by one water segment. `surfaceSkyRadiance` is the sky
// radiance incident on the water surface directly above the segment, in linear ACEScg (including
// weather storm scaling). `depthBlocks` is the water column between that surface and the segment
// midpoint; pass 0 when the segment starts at the surface or the depth is unknown. The result is
// bounded by the sky term, inherits the water's per-channel extinction, and approaches a dim
// blue-green ambient as optical depth grows instead of leaving the volume black.
public float3 waterInScatter(float3 surfaceSkyRadiance, float3 extinction, float depthBlocks,
                             float distanceBlocks) {
    float3 ambient = max(surfaceSkyRadiance, float3(0.0)) * WATER_SURFACE_TRANSMISSION
            * exp(-max(extinction, float3(0.0)) * max(depthBlocks, 0.0));
    return mediumInScatter(ambient, extinction, WATER_SCATTERING, distanceBlocks);
}

public float3 waterInScatter(float3 surfaceSkyRadiance, float3 extinction, float distanceBlocks) {
    return waterInScatter(surfaceSkyRadiance, extinction, 0.0, distanceBlocks);
}

// Water in-scatter with a depth-tinted direct-light fill. Both the sky ambient and a bounded
// fraction of the refracted direct illuminance (ACEScg, already scaled by weather transmittance)
// attenuate through the water column above the segment, so deep segments shift toward the biome's
// per-channel absorption colour instead of keeping the surface sky hue.
public float3 waterInScatterDepth(float3 surfaceSkyRadiance, float3 directIlluminance,
                                  float3 extinction, float depthBlocks, float distanceBlocks) {
    float3 sigmaT = max(extinction, float3(1.0e-9));
    float3 depthAtten = exp(-sigmaT * max(depthBlocks, 0.0));
    float3 ambient = (max(surfaceSkyRadiance, float3(0.0)) * WATER_SURFACE_TRANSMISSION
            + max(directIlluminance, float3(0.0)) * 0.03) * depthAtten;
    return mediumInScatter(ambient, extinction, WATER_SCATTERING, distanceBlocks);
}

public float waterPhaseHG(float cosTheta, float g) {
    float g2 = g * g;
    float denominator = pow(max(1.0 + g2 - 2.0 * g * cosTheta, 1.0e-4), 1.5);
    return (1.0 - g2) / (4.0 * PI * denominator);
}

// Underwater particle phase: a forward-scattering lobe around the refracted light direction with a
// weak back-scatter lobe so shafts remain readable from the side.
public float waterShaftPhase(float cosTheta) {
    return 0.78 * waterPhaseHG(cosTheta, 0.62) + 0.22 * waterPhaseHG(cosTheta, -0.20);
}

// Direction toward the celestial light after refraction through a water surface. `lightDir` points
// toward the light in air (unit, y > 0) and `surfaceNormal` is the world-oriented water surface
// normal (unit, y > 0). Returns the unit direction toward the refracted light inside the water.
public float3 waterRefractedLightDir(float3 lightDir, float3 surfaceNormal) {
    float3 travel = refract(-lightDir, surfaceNormal, 1.0 / WATER_IOR);
    if (dot(travel, travel) <= 1.0e-8) {
        return normalize(float3(lightDir.x * 0.75, max(lightDir.y, 0.05), lightDir.z * 0.75));
    }
    return -normalize(travel);
}
