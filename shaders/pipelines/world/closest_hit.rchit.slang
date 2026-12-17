// Closest-hit shader. Geometry is per-section: InstanceID() indexes a section table (BDA array reached
// from the push constant) holding this section's {prim, uv} buffer addresses. Per-primitive
// {normal, tint} plus barycentric atlas UVs produce the payload guides; lighting is deferred to raygen.
//
// tableAddr/entityTableAddr are read from the inline push-constant lanes (pc), not through the
// WorldPush BDA struct: they're read on every single hit (the hottest chain in the frame), and going
// through worldPushAddr first would cost an extra global-memory load just to find the address of the
// load we actually want. The cold WorldPush struct is dereferenced only for the breaking overlay.
import world_common;
import math;
import rng;
import bindings;
import rain;

void payloadSetPacked(inout Payload payload, uint material, float roughness, float metalness,
        float emission, float sss, float ior, float transmission, uint emissionSource) {
    payload.flags = material | (emissionSource << PAYLOAD_EMISSION_SOURCE_SHIFT);
    payload.roughMetal = packHalf2(float2(roughness, metalness));
    payload.emissionSss = packHalf2(float2(emission, sss));
    payload.iorTransmission = packHalf2(float2(ior, transmission));
}

// Which side of a dielectric face this hit is on, shared by every hit path. Comes from the face
// orientation, so it is re-derived at each crossing instead of toggled (see PAYLOAD_DIELECTRIC_ENTERING).
void payloadSetDielectric(inout Payload payload, uint material, bool entering) {
    if (material != MATERIAL_WATER && material != MATERIAL_DIELECTRIC) return;
    if (entering) payload.flags |= PAYLOAD_DIELECTRIC_ENTERING;
}

uint materialEmissionSource(MaterialHeader header, float emission) {
    if (emission <= 0.0) return EMISSION_SOURCE_NONE;
    if ((header.features & MATERIAL_FEATURE_SPEC) != 0u) return EMISSION_SOURCE_LAB_PBR;
    if ((header.features & MATERIAL_FEATURE_HEURISTIC_EMISSION) != 0u) return EMISSION_SOURCE_HEURISTIC;
    return EMISSION_SOURCE_UNIFORM;
}

// Strength of the LabPBR _n ambient-occlusion (blue) applied to albedo. Kept mild because the path
// tracer already computes its own AO from sky-visibility rays (avoid double-darkening).
static const float NORMAL_AO_STRENGTH = 0.5;

static const float RAY_CONE_MIN_WIDTH = 1.0e-5;
static const float RAY_CONE_MIN_TEXEL_FOOTPRINT = 1.0e-4;
static const float RAY_CONE_MAX_LOD = 12.0;
static const float LOD_WATER_IOR = 1.333; // matches world_core.WATER_IOR; LOD water has no MaterialHeader

float2 texSizePx(Sampler2D t) {
    uint w, h;
    t.GetDimensions(w, h);
    return float2(w, h);
}

float3 safeNormalize(float3 v, float3 fallback) {
    float len2 = dot(v, v);
    return len2 > 1.0e-20 ? v * rsqrt(len2) : fallback;
}

float rayConeHitWidth(uint rayCone) {
    float2 cone = unpackHalf2(rayCone);
    return max(cone.x + cone.y * max(RayTCurrent(), 0.0), RAY_CONE_MIN_WIDTH);
}

float edgeTexelsPerWorld(float3 p0, float3 p1, float2 uv0, float2 uv1, float2 textureSizePx) {
    float worldLen = length(p1 - p0);
    if (worldLen <= 1.0e-7) {
        return 0.0;
    }
    return length((uv1 - uv0) * textureSizePx) / worldLen;
}

float rayConeTextureFootprint(uint rayCone, float2 textureSizePx, float3 p0, float3 p1, float3 p2, float2 uv0, float2 uv1, float2 uv2) {
    float texelsPerWorld = max(edgeTexelsPerWorld(p0, p1, uv0, uv1, textureSizePx),
            max(edgeTexelsPerWorld(p1, p2, uv1, uv2, textureSizePx),
                edgeTexelsPerWorld(p2, p0, uv2, uv0, textureSizePx)));
    return max(rayConeHitWidth(rayCone) * texelsPerWorld, RAY_CONE_MIN_TEXEL_FOOTPRINT);
}

float rayConeTextureLod(uint rayCone, float2 textureSizePx, float3 p0, float3 p1, float3 p2, float2 uv0, float2 uv1, float2 uv2) {
    return clamp(log2(rayConeTextureFootprint(rayCone, textureSizePx, p0, p1, p2, uv0, uv1, uv2)), 0.0, RAY_CONE_MAX_LOD);
}

float rayConeUnitUvLod(uint rayCone, float2 textureSizePx) {
    float footprint = max(rayConeHitWidth(rayCone) * max(textureSizePx.x, textureSizePx.y), RAY_CONE_MIN_TEXEL_FOOTPRINT);
    return clamp(log2(footprint), 0.0, RAY_CONE_MAX_LOD);
}

// Tangent-space basis shared by normal perturbation and parallax mapping. Built from the hit
// triangle's unflipped geometric face normal and UV derivatives (VK_KHR_ray_tracing_position_fetch).
// The page stores canonical tangent X along +U and tangent Y along +V (top-down image rows).
bool computeTbn(float3 windingNormal, float3 p0, float3 p1, float3 p2,
        float2 t0, float2 t1, float2 t2, out float3 T, out float3 B, out float3 wn) {
    T = float3(0.0, 0.0, 0.0);
    B = float3(0.0, 0.0, 0.0);
    wn = float3(0.0, 0.0, 0.0);
    if (dot(windingNormal, windingNormal) <= 1.0e-20) {
        return false;
    }
    float2 g1 = t1 - t0;
    float2 g2 = t2 - t0;
    float det = g1.x * g2.y - g1.y * g2.x;
    if (abs(det) <= 1.0e-12) {
        return false;
    }
    float r = 1.0 / det;
    float3 dPdu = ((p1 - p0) * g2.y - (p2 - p0) * g1.y) * r;
    float3 dPdv = ((p2 - p0) * g1.x - (p1 - p0) * g2.x) * r;
    wn = normalize(windingNormal);
    float3 traw = dPdu - wn * dot(wn, dPdu);
    if (dot(traw, traw) <= 1.0e-20) {
        return false;
    }
    T = normalize(traw);
    B = normalize(cross(wn, T));
    if (dot(B, dPdv) < 0.0) {
        B = -B;
    }
    return true;
}

// LabPBR _n decode (shared): rotate the tangent-space normal into world space via the shared TBN.
// The perturbed normal is oriented toward the viewer only after perturbation so back faces keep
// the same TBN parity as front faces. Clamps the result above the horizon so grazing perturbations
// don't invert it through the surface. Returns AO (blue) via `ao`; falls back to `viewerNormal` on
// a degenerate UV or face frame.
float3 perturbNormal(float3 windingNormal, float3 viewerNormal, float3 p0, float3 p1, float3 p2,
        float2 t0, float2 t1, float2 t2, float3 vdir, float4 ntex, out float ao) {
    ao = 1.0;
    float3 T, B, wn;
    if (!computeTbn(windingNormal, p0, p1, p2, t0, t1, t2, T, B, wn)) {
        return viewerNormal;
    }
    float2 nxy = ntex.xy * 2.0 - 1.0;                    // R,G = canonical tangent X (+U), Y (+V)
    float nz = sqrt(max(0.0, 1.0 - dot(nxy, nxy)));      // reconstruct Z
    float3 nm = normalize(nxy.x * T + nxy.y * B + nz * wn);
    if (dot(wn, vdir) < 0.0) {
        nm = -nm;                                         // orient toward the viewer after perturbation
    }
    float NoV = dot(nm, vdir);
    if (NoV < 0.02) {
        nm = normalize(nm + vdir * (0.02 - NoV));        // keep above the horizon (no flip)
    }
    ao = lerp(1.0, ntex.b, NORMAL_AO_STRENGTH);
    return nm;
}

struct Surface {
    float3 normal;
    float3 f0;
    float roughness;
    float metalness;
    float emission;
    float sss;
    float ao;
    float porosity; // LabPBR 1.3 albedo-alpha porosity 0..1, or -1 when no LabPBR spec page applies
};

// Canonical material pages use a compact page index shared by their three dedicated arrays.
float4 samplePageSurface0(uint page, float2 uv, float lod) {
    return materialSurface0Tex[NonUniformResourceIndex(page)].SampleLevel(uv, lod);
}
float4 samplePageSurface1(uint page, float2 uv, float lod) {
    return materialSurface1Tex[NonUniformResourceIndex(page)].SampleLevel(uv, lod);
}
float4 samplePageNormalAo(uint page, float2 uv, float lod) {
    return materialNormalAoTex[NonUniformResourceIndex(page)].SampleLevel(uv, lod);
}

float2 materialLocalUv(MaterialHeader header, float2 atlasUv) {
    return clamp((atlasUv - header.albedoUv.xy) * header.albedoUv.zw,
            float2(0.0, 0.0), float2(1.0, 1.0));
}

float2 materialPageUv(MaterialHeader header, float2 localUv) {
    return header.materialUv.xy + localUv * header.materialUv.zw;
}

// Per-sprite tail mip atlas: levels beyond the main page's mip-safe depth are packed as normalized
// square blocks and sampled at mip 0 with UV clamped to texel centers so adjacent blocks cannot bleed.
float2 tailBlockUv(uint tailInfo, int level, float2 localUv, out float side) {
    uint log2B = tailInfo & MATERIAL_TAIL_LOG2B_MASK;
    int base = int(1u << log2B);
    int shift = max(level - 4, 0);
    side = float(max(1, base >> shift));
    int offset = level <= 4 ? 0 : 2 * base - (base >> min(level - 5, 30));
    uint stripX = (tailInfo >> MATERIAL_TAIL_X_SHIFT) & MATERIAL_TAIL_X_MASK;
    uint stripY = (tailInfo >> MATERIAL_TAIL_Y_SHIFT) & MATERIAL_TAIL_Y_MASK;
    float2 block = float2(float(stripX + uint(offset)), float(stripY));
    float2 uv = clamp(localUv, float2(0.5 / side, 0.5 / side),
            float2(1.0 - 0.5 / side, 1.0 - 0.5 / side));
    return (block + uv * side) / MATERIAL_TAIL_PAGE_SIZE;
}

float4 sampleTailSurface0(uint tailPage, uint tailInfo, int level, float2 localUv) {
    float side;
    float2 uv = tailBlockUv(tailInfo, level, localUv, side);
    return materialSurface0Tex[NonUniformResourceIndex(tailPage)].SampleLevel(uv, 0.0);
}

float4 sampleTailSurface1(uint tailPage, uint tailInfo, int level, float2 localUv) {
    float side;
    float2 uv = tailBlockUv(tailInfo, level, localUv, side);
    return materialSurface1Tex[NonUniformResourceIndex(tailPage)].SampleLevel(uv, 0.0);
}

float4 sampleTailNormalAo(uint tailPage, uint tailInfo, int level, float2 localUv) {
    float side;
    float2 uv = tailBlockUv(tailInfo, level, localUv, side);
    return materialNormalAoTex[NonUniformResourceIndex(tailPage)].SampleLevel(uv, 0.0);
}

float4 sampleMaterialSurface0(uint page, uint tailInfo, bool tailActive, float maxMaterialLod,
        float2 localUv, float2 pageUv, float lod, bool fastSingleLevel) {
    if (!tailActive || lod <= MATERIAL_MAIN_MAX_LOD) {
        return samplePageSurface0(page, pageUv, min(lod, MATERIAL_MAIN_MAX_LOD));
    }
    uint tailPage = page + ((tailInfo >> MATERIAL_TAIL_PAGE_SHIFT) & MATERIAL_TAIL_PAGE_MASK);
    int maxLevel = int(maxMaterialLod + 0.5);
    if (fastSingleLevel) {
        int level = clamp(int(round(lod)), int(MATERIAL_MAIN_MAX_LOD) + 1, maxLevel);
        return sampleTailSurface0(tailPage, tailInfo, level, localUv);
    }
    if (lod < MATERIAL_MAIN_MAX_LOD + 1.0) {
        float t = lod - MATERIAL_MAIN_MAX_LOD;
        float4 mainSample = samplePageSurface0(page, pageUv, MATERIAL_MAIN_MAX_LOD);
        float4 tailSample = sampleTailSurface0(tailPage, tailInfo,
                min(int(MATERIAL_MAIN_MAX_LOD) + 1, maxLevel), localUv);
        return lerp(mainSample, tailSample, t);
    }
    int l0 = min(int(floor(lod)), maxLevel);
    int l1 = min(l0 + 1, maxLevel);
    float t = l0 == l1 ? 0.0 : clamp(lod - float(l0), 0.0, 1.0);
    float4 a = sampleTailSurface0(tailPage, tailInfo, l0, localUv);
    if (t <= 0.0) return a;
    float4 b = sampleTailSurface0(tailPage, tailInfo, l1, localUv);
    return lerp(a, b, t);
}

float4 sampleMaterialSurface1(uint page, uint tailInfo, bool tailActive, float maxMaterialLod,
        float2 localUv, float2 pageUv, float lod, bool fastSingleLevel) {
    if (!tailActive || lod <= MATERIAL_MAIN_MAX_LOD) {
        return samplePageSurface1(page, pageUv, min(lod, MATERIAL_MAIN_MAX_LOD));
    }
    uint tailPage = page + ((tailInfo >> MATERIAL_TAIL_PAGE_SHIFT) & MATERIAL_TAIL_PAGE_MASK);
    int maxLevel = int(maxMaterialLod + 0.5);
    if (fastSingleLevel) {
        int level = clamp(int(round(lod)), int(MATERIAL_MAIN_MAX_LOD) + 1, maxLevel);
        return sampleTailSurface1(tailPage, tailInfo, level, localUv);
    }
    if (lod < MATERIAL_MAIN_MAX_LOD + 1.0) {
        float t = lod - MATERIAL_MAIN_MAX_LOD;
        float4 mainSample = samplePageSurface1(page, pageUv, MATERIAL_MAIN_MAX_LOD);
        float4 tailSample = sampleTailSurface1(tailPage, tailInfo,
                min(int(MATERIAL_MAIN_MAX_LOD) + 1, maxLevel), localUv);
        return lerp(mainSample, tailSample, t);
    }
    int l0 = min(int(floor(lod)), maxLevel);
    int l1 = min(l0 + 1, maxLevel);
    float t = l0 == l1 ? 0.0 : clamp(lod - float(l0), 0.0, 1.0);
    float4 a = sampleTailSurface1(tailPage, tailInfo, l0, localUv);
    if (t <= 0.0) return a;
    float4 b = sampleTailSurface1(tailPage, tailInfo, l1, localUv);
    return lerp(a, b, t);
}

float4 sampleMaterialNormalAo(uint page, uint tailInfo, bool tailActive, float maxMaterialLod,
        float2 localUv, float2 pageUv, float lod) {
    if (!tailActive || lod <= MATERIAL_MAIN_MAX_LOD) {
        return samplePageNormalAo(page, pageUv, min(lod, MATERIAL_MAIN_MAX_LOD));
    }
    uint tailPage = page + ((tailInfo >> MATERIAL_TAIL_PAGE_SHIFT) & MATERIAL_TAIL_PAGE_MASK);
    int maxLevel = int(maxMaterialLod + 0.5);
    if (lod < MATERIAL_MAIN_MAX_LOD + 1.0) {
        float t = lod - MATERIAL_MAIN_MAX_LOD;
        float4 mainSample = samplePageNormalAo(page, pageUv, MATERIAL_MAIN_MAX_LOD);
        float4 tailSample = sampleTailNormalAo(tailPage, tailInfo,
                min(int(MATERIAL_MAIN_MAX_LOD) + 1, maxLevel), localUv);
        return lerp(mainSample, tailSample, t);
    }
    int l0 = min(int(floor(lod)), maxLevel);
    int l1 = min(l0 + 1, maxLevel);
    float t = l0 == l1 ? 0.0 : clamp(lod - float(l0), 0.0, 1.0);
    float4 a = sampleTailNormalAo(tailPage, tailInfo, l0, localUv);
    if (t <= 0.0) return a;
    float4 b = sampleTailNormalAo(tailPage, tailInfo, l1, localUv);
    return lerp(a, b, t);
}

// Height-based parallax occlusion mapping for LabPBR normal-map alpha. `localUv` is the geometric
// sprite UV; the returned UV is shifted along the view ray in tangent space so raised relief
// occludes lower surface detail. Only invoked for near, low-cone-spread hits with varying height.
float2 parallaxOcclusionUv(MaterialHeader header, uint page, float2 localUv, float3 vdir,
        float3 wn, float3 T, float3 B, float materialLod, int quality, float depthScale) {
    float viewN = abs(dot(vdir, wn));
    if (viewN <= 0.15) return localUv;
    float3 viewTS = float3(dot(vdir, T), dot(vdir, B), viewN);
    float2 rayDir = -(viewTS.xy / max(viewTS.z, 0.15)) * depthScale;
    int steps = quality == 0 ? 4 : (quality == 1 ? 8 : 16);
    float2 pageOrigin = header.materialUv.xy;
    float2 pageExtent = header.materialUv.zw;
    float sampleLod = min(materialLod, 1.0);
    float2 startUv = clamp(localUv, float2(0.0), float2(1.0));
    float startH = samplePageNormalAo(page, pageOrigin + startUv * pageExtent, sampleLod).a;
    if (startH >= 0.999) return startUv;
    float invSteps = 1.0 / float(steps);
    float prevS = 0.0;
    float hitS = 1.0;
    bool found = false;
    [loop]
    for (int i = 1; i <= steps; i++) {
        float s = float(i) * invSteps;
        float2 uv = clamp(startUv + rayDir * s, float2(0.0), float2(1.0));
        float h = samplePageNormalAo(page, pageOrigin + uv * pageExtent, sampleLod).a;
        if (s + h >= 1.0) {
            prevS = float(i - 1) * invSteps;
            hitS = s;
            found = true;
            break;
        }
    }
    if (!found) {
        return clamp(startUv + rayDir, float2(0.0), float2(1.0));
    }
    float lo = prevS;
    float hi = hitS;
    [loop]
    for (int i = 0; i < 2; i++) {
        float mid = 0.5 * (lo + hi);
        float2 uv = clamp(startUv + rayDir * mid, float2(0.0), float2(1.0));
        float h = samplePageNormalAo(page, pageOrigin + uv * pageExtent, sampleLod).a;
        if (mid + h >= 1.0) {
            hi = mid;
        } else {
            lo = mid;
        }
    }
    return clamp(startUv + rayDir * hi, float2(0.0), float2(1.0));
}

// Anti-aliased pixel-art UV sharpening under magnification (lod <= 0). Compresses the bilinear
// transition into the ray-cone footprint width so close-up pixel art stays crisp while mid-range
// surfaces avoid nearest-neighbor moire rings and transition continuously into trilinear
// mipmapping at footprint == 1.
float2 sharpTexelUv(float2 uv, float2 texSizePx, float lod, float aaFootprint) {
    if (lod > 0.0) {
        return uv;
    }
    float w = clamp(aaFootprint, 1.0e-4, 1.0);
    float2 tc = uv * texSizePx;
    float2 shifted = tc - 0.5;
    float2 base = floor(shifted);
    float2 f = shifted - base;
    float2 fAa = clamp((f - 0.5) / w + 0.5, float2(0.0), float2(1.0));
    return (base + fAa + 0.5) / max(texSizePx, float2(1.0));
}

float2 sharpMaterialPageUv(MaterialHeader header, float2 pageUv, float2 pageTexelSize,
        float lod, float aaFootprint) {
    float2 outUv = sharpTexelUv(pageUv, pageTexelSize, lod, aaFootprint);
    float2 spriteMin = header.materialUv.xy;
    float2 spriteSize = header.materialUv.zw;
    if (!(spriteSize.x > 0.0) || !(spriteSize.y > 0.0)) {
        return outUv;
    }
    float2 spriteMax = spriteMin + spriteSize;
    float mipScale = exp2(min(ceil(max(lod, 0.0)), 4.0));
    float2 halfTexel = min(float2(0.5 * mipScale) / max(pageTexelSize, float2(1.0)),
            spriteSize * 0.49);
    return clamp(outUv, spriteMin + halfTexel, spriteMax - halfTexel);
}

// The sole terrain/entity material evaluation path. LabPBR categorical bytes have already been
// decoded on the CPU; every sample below is a continuously filterable physical channel with semantic mips.
Surface evaluateMaterial(MaterialHeader header, float2 atlasUv, uint rayCone, float3 albedo,
        float3 geometricNormal, float3 windingNormal, float3 p0, float3 p1, float3 p2,
        float2 uv0, float2 uv1, float2 uv2, float3 vdir,
        float fallbackRoughness, float fallbackMetalness, float fallbackEmission, bool allowSss) {
    Surface surface;
    surface.normal = geometricNormal;
    surface.roughness = fallbackRoughness;
    surface.metalness = fallbackMetalness;
    surface.f0 = lerp(float3(0.04, 0.04, 0.04), albedo, fallbackMetalness);
    surface.emission = fallbackEmission;
    surface.sss = 0.0;
    surface.ao = 1.0;
    surface.porosity = -1.0;

    float coneSpread = unpackHalf2(rayCone).y;
    bool diffuseSecondary = coneSpread >= 0.30;
    float2 localUv = materialLocalUv(header, atlasUv);
    float maxMaterialLod = float((header.features >> MATERIAL_MAX_LOD_SHIFT) & MATERIAL_MAX_LOD_MASK);
    uint page = header.texturePage;
    uint pageFeatures = header.features & (MATERIAL_FEATURE_SPEC | MATERIAL_FEATURE_NORMAL
            | MATERIAL_FEATURE_HEURISTIC_EMISSION);
    float materialLod = 0.0;
    float2 pageTexelSize = float2(1.0, 1.0);
    float pageAaFootprint = 1.0;
    bool tailActive = false;
    int parallaxQuality = -1;
    float parallaxDepth = 0.0;
    bool needPage = diffuseSecondary
            ? ((header.features & (MATERIAL_FEATURE_SPEC | MATERIAL_FEATURE_HEURISTIC_EMISSION)) != 0u)
            : (pageFeatures != 0u);
    if (needPage) {
        ConstPtr<WorldPush> pushPtr = ConstPtr<WorldPush>(pc.worldPushAddr);
        uint worldFlags = pushPtr[0].flags;
        float4 materialParams = pushPtr[0].materialParams;
        tailActive = (header.tailInfo & MATERIAL_TAIL_PRESENT) != 0u
                && (worldFlags & WORLD_FLAG_MATERIAL_TAIL_MIPS) != 0u;
        parallaxQuality = materialParallaxQuality(materialParams);
        parallaxDepth = clamp(materialParams.y, 0.0, 0.25);
        float effectiveMaxLod = tailActive ? maxMaterialLod : min(maxMaterialLod, MATERIAL_MAIN_MAX_LOD);
        pageTexelSize = texSizePx(materialSurface0Tex[NonUniformResourceIndex(page)]);
        float2 puv0 = materialPageUv(header, materialLocalUv(header, uv0));
        float2 puv1 = materialPageUv(header, materialLocalUv(header, uv1));
        float2 puv2 = materialPageUv(header, materialLocalUv(header, uv2));
        float pageFootprint = rayConeTextureFootprint(rayCone, pageTexelSize, p0, p1, p2, puv0, puv1, puv2);
        float pageLod = clamp(log2(pageFootprint), 0.0, RAY_CONE_MAX_LOD);
        materialLod = min(pageLod, effectiveMaxLod);
        pageAaFootprint = pageFootprint / max(abs(dot(geometricNormal, vdir)), 0.35);
    }
    if (!diffuseSecondary && pageFeatures != 0u
            && header.model != MATERIAL_WATER
            && (header.features & MATERIAL_FEATURE_HEIGHT) != 0u
            && materialLod <= 1.5
            && parallaxQuality >= 0 && parallaxDepth > 0.0
            && coneSpread < 0.1) {
        float3 T, B, wn;
        if (computeTbn(windingNormal, p0, p1, p2, uv0, uv1, uv2, T, B, wn)) {
            localUv = parallaxOcclusionUv(header, page, localUv, vdir, wn, T, B,
                    materialLod, parallaxQuality, parallaxDepth);
        }
    }
    float2 pageUv = materialPageUv(header, localUv);
    // Align per-texel material lookups (spec, heuristic emission, and non-water LabPBR normals/AO)
    // with the pixel-art albedo grid under magnification and clamp inside sprite bounds so bilinear
    // taps never blur 16x16 bevels or bleed across page gutters.
    float2 sharpPageUv = needPage
            ? sharpMaterialPageUv(header, pageUv, pageTexelSize, materialLod, pageAaFootprint)
            : pageUv;
    if ((header.features & (MATERIAL_FEATURE_SPEC | MATERIAL_FEATURE_HEURISTIC_EMISSION)) != 0u) {
        float4 surface0 = sampleMaterialSurface0(page, header.tailInfo, tailActive, maxMaterialLod,
                localUv, sharpPageUv, materialLod, diffuseSecondary);
        if ((header.features & MATERIAL_FEATURE_SPEC) != 0u) {
            float4 surface1 = sampleMaterialSurface1(page, header.tailInfo, tailActive, maxMaterialLod,
                    localUv, sharpPageUv, materialLod, diffuseSecondary); // LabPBR F0
            if ((header.features & MATERIAL_FEATURE_OVERRIDE_ROUGHNESS) == 0u) {
                surface.roughness = surface0.r;
            }
            if ((header.features & MATERIAL_FEATURE_OVERRIDE_METALNESS) == 0u) {
                surface.metalness = surface0.g;
            }
            surface.emission = surface0.b;
            surface.sss = allowSss ? surface0.a : 0.0;
            // Canonical LabPBR F0 is authored in the asset's BT.709 RGB basis. Fresnel is evaluated in
            // the transport basis, so coloured metal/custom F0 crosses the same boundary as albedo.
            surface.f0 = clamp(bt709ToAcesCg(surface1.rgb), float3(0.0), float3(1.0));
            surface.porosity = clamp(surface1.a, 0.0, 1.0);
        } else {
            // Eligibility is compiled from block-state semantics; the primitive's exact light level
            // supplies strength, while the page supplies only the normalized spatial mask.
            surface.emission = surface0.b * fallbackEmission;
        }
    }
    // Final HDR emitting-surface luminance (look-package baseline or absolute JSON cd/m² override), baked in Java at
    // material-compile time and packed unconditionally — see MATERIAL_EMISSION_STRENGTH_SHIFT. 0 for
    // non-emissive materials, so this multiply is always safe (and a no-op) when nothing above ran.
    float strength = float((header.features >> MATERIAL_EMISSION_STRENGTH_SHIFT)
            & MATERIAL_EMISSION_STRENGTH_MASK)
            * (MATERIAL_MAX_EMISSION_STRENGTH / float(MATERIAL_EMISSION_STRENGTH_MASK));
    surface.emission *= strength;
    if (!diffuseSecondary && (header.features & MATERIAL_FEATURE_NORMAL) != 0u) {
        float2 normalPageUv = header.model == MATERIAL_WATER ? pageUv : sharpPageUv;
        float4 normalAo = sampleMaterialNormalAo(page, header.tailInfo, tailActive, maxMaterialLod,
                localUv, normalPageUv, materialLod);
        surface.normal = perturbNormal(windingNormal, geometricNormal, p0, p1, p2, uv0, uv1, uv2,
                vdir, normalAo, surface.ao);
    }
    return surface;
}

// Block-breaking overlay: shared by opaque terrain AND stained-glass/ice. Reconstructs the hit position
// in the same rebased space the breaking list was pushed in, nudges it into the solid block along
// -normal to get the block's integer coordinate, then decal-projects the local [0,1] position onto
// whichever axis pair the normal is most aligned with (same idea as vanilla's
// SheetedDecalTextureGenerator) and multiply-blends the matching destroy-stage crack texture in,
// mirroring vanilla's crumbling blend (DST_COLOR*SRC_COLOR, doubled).
float3 applyBreaking(float3 albedo709, uint rayCone, float3 rayOrigin, float3 rayDir, float hitT, float3 n) {
    if (unpackHalf2(rayCone).y >= 0.30) {
        return albedo709;
    }
    ConstPtr<WorldPush> pcRef = ConstPtr<WorldPush>(pc.worldPushAddr);
    uint breakCount = pcRef[0].breakCount;
    if (breakCount == 0u) {
        return albedo709;
    }
    float3 hitPos = rayOrigin + rayDir * hitT;
    int3 blockPos = int3(floor(hitPos - n * 0.01));
    [loop]
    for (uint bi = 0u; bi < breakCount; ++bi) {
        int4 ps = pcRef[0].breaking[bi].posSlot;
        if (all(ps.xyz == blockPos)) {
            float3 local = hitPos - float3(blockPos);
            float3 an = abs(n);
            float2 decalUv = (an.x >= an.y && an.x >= an.z) ? local.zy
                           : (an.y >= an.z) ? local.xz
                           : local.xy;
            float decalLod = rayConeUnitUvLod(rayCone, texSizePx(entityAlbedoTex[NonUniformResourceIndex(ps.w)]));
            float3 crack709 = srgbToLinear(
                    entityAlbedoTex[NonUniformResourceIndex(ps.w)].SampleLevel(decalUv, decalLod).rgb);
            return clamp(crack709 * albedo709, 0.0, 1.0);
        }
    }
    return albedo709;
}

// Anti-aliased pixel-art atlas UV with sprite-interior clamping so adjacent atlas sprites never
// bleed across bilinear taps.
float2 sharpBlockAtlasUv(MaterialHeader header, float2 uv, float2 atlasSizePx, float lod, float aaFootprint) {
    float2 outUv = sharpTexelUv(uv, atlasSizePx, lod, aaFootprint);
    if (!(header.albedoUv.z > 0.0) || !(header.albedoUv.w > 0.0)) {
        return outUv;
    }
    float2 spriteMin = header.albedoUv.xy;
    float2 spriteSize = float2(1.0 / header.albedoUv.z, 1.0 / header.albedoUv.w);
    float2 spriteMax = spriteMin + spriteSize;
    if (any(uv < spriteMin - 1.0e-5) || any(uv > spriteMax + 1.0e-5)) {
        return outUv;
    }
    float mipScale = exp2(min(ceil(max(lod, 0.0)), 4.0));
    float2 halfTexel = min(float2(0.5 * mipScale) / max(atlasSizePx, float2(1.0)),
            spriteSize * 0.49);
    return clamp(outUv, spriteMin + halfTexel, spriteMax - halfTexel);
}

[shader("closesthit")]
void main(inout Payload payload, in BuiltInTriangleIntersectionAttributes attr) {
    float2 attribs = attr.barycentrics;
    uint rayCone = payload.rayCone;

    // Particle billboard: same geom-table/UV/bindless-atlas path as entities. Albedo is atlas texel *
    // per-particle colour; raygen treats material 2 as a primary-visible diffuse receiver with
    // optional emission (per-prim normal.w carries HDR emitter luminance for fireflies) and no
    // specular response. Reached only by the primary ray (instance mask 0x02). Cutout: rahit.
    if ((InstanceID() & PARTICLE_BIT) != 0u) {
        uint idx = InstanceID() & IDX_MASK;
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[idx];
        uint pid = PrimitiveIndex() + g.triBase[GeometryIndex()];
        Prim pr = ConstPtr<Prim>(g.primAddr)[pid];
        ConstPtr<uint> ib = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> uvb = ConstPtr<float2>(g.uvAddr);
        uint p0 = ib[3u * pid + 0u];
        uint p1 = ib[3u * pid + 1u];
        uint p2 = ib[3u * pid + 2u];
        float3 pbary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        float2 puv = pbary.x * uvb[p0] + pbary.y * uvb[p1] + pbary.z * uvb[p2];
        int pslot = int(pr.tint.w + 0.5);
        float3x3 o2w = (float3x3)ObjectToWorld3x4();
        float3 pp0 = mul(o2w, HitTriangleVertexPosition(0));
        float3 pp1 = mul(o2w, HitTriangleVertexPosition(1));
        float3 pp2 = mul(o2w, HitTriangleVertexPosition(2));
        float particleLod = rayConeTextureLod(rayCone, texSizePx(entityAlbedoTex[NonUniformResourceIndex(pslot)]),
                pp0, pp1, pp2, uvb[p0], uvb[p1], uvb[p2]);
        float3 pn = safeNormalize(pr.normal.xyz, -WorldRayDirection());
        if (dot(pn, WorldRayDirection()) > 0.0) {
            pn = -pn;
        }
        float3 particleAlbedo709 = srgbToLinear(
                entityAlbedoTex[NonUniformResourceIndex(pslot)].SampleLevel(puv, particleLod).rgb)
                * srgbToLinear(pr.tint.rgb);
        packAlbedo(payload, bt709ToAcesCg(particleAlbedo709));
        packNormal(payload, pn);
        payload.hitT = RayTCurrent();
        // Per-particle motion vector: interpolate the captured per-vertex displacement (uniform across
        // the billboard's verts) with the same indices/barycentrics as the UV. dispAddr == 0 falls back
        // to rigidDisp, which particles write as zero.
        if (g.dispAddr != 0) {
            ConstPtr<float4> pd = ConstPtr<float4>(g.dispAddr);
            payload.motionPrev = half3(pbary.x * pd[p0].xyz + pbary.y * pd[p1].xyz + pbary.z * pd[p2].xyz);
        } else {
            payload.motionPrev = half3(g.rigidDisp.xyz);
        }
        payload.f0 = half3(0.0h, 0.0h, 0.0h);
        float particleEmission = max(pr.normal.w, 0.0);
        payloadSetPacked(payload, MATERIAL_PARTICLE, 1.0, 0.0, particleEmission, 0.0,
                1.0, 0.0, particleEmission > 0.0 ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
        rainStoreSurfaceMeta(payload, -1.0, pn.y);
        return;
    }
    // Dynamic entities: instances with this custom-index flag bit carry real captured ModelPart
    // geometry; the low bits index the entity geometry table, not the section table.
    if ((InstanceID() & ENTITY_BIT) != 0u) {
        uint eidx = InstanceID() & IDX_MASK;
        EntityGeom g = ConstPtr<EntityGeom>(pc.entityTableAddr)[eidx];
        uint pid = PrimitiveIndex() + g.triBase[GeometryIndex()];
        Prim pr = ConstPtr<Prim>(g.primAddr)[pid];
        // Rigid-reuse instances (still / spinning entities re-referencing a cached BLAS) carry a real
        // rotation in the instance transform; per-frame-built entities are identity. The cached prim
        // normal (and the TBN source positions below) are object-space — rotate them into world space.
        // Identity/translation instances make this a no-op.
        float3x3 entityO2w = (float3x3)ObjectToWorld3x4();
        // Keep the unflipped face normal for the normal-map TBN and orient the shading normal
        // toward the viewer separately.
        float3 vdir = -WorldRayDirection();
        float3 windingNormal = safeNormalize(mul(entityO2w, pr.normal.xyz), vdir);
        float3 n = windingNormal;
        bool entering = dot(WorldRayDirection(), n) < 0.0;
        if (dot(n, vdir) < 0.0) {
            n = -n;
        }
        float3 geometricNormal = n;
        // Interpolate the captured entity-texture UV (same scheme as terrain) and sample the bindless
        // per-type texture; tint.rgb is the model colour multiplier (white for most, tinted for sheep/…).
        ConstPtr<uint> eidxBuf = ConstPtr<uint>(g.idxAddr);
        ConstPtr<float2> euv = ConstPtr<float2>(g.uvAddr);
        uint e0 = eidxBuf[3u * pid + 0u];
        uint e1 = eidxBuf[3u * pid + 1u];
        uint e2 = eidxBuf[3u * pid + 2u];
        float3 ebary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
        float2 euvCoord = ebary.x * euv[e0] + ebary.y * euv[e1] + ebary.z * euv[e2];
        int texSlot = int(pr.tint.w + 0.5);
        float3 ep0 = mul(entityO2w, HitTriangleVertexPosition(0));
        float3 ep1 = mul(entityO2w, HitTriangleVertexPosition(1));
        float3 ep2 = mul(entityO2w, HitTriangleVertexPosition(2));
        float2 entityTexSize = texSizePx(entityAlbedoTex[NonUniformResourceIndex(texSlot)]);
        float entityFootprint = rayConeTextureFootprint(rayCone, entityTexSize,
                ep0, ep1, ep2, euv[e0], euv[e1], euv[e2]);
        float entityLod = clamp(log2(entityFootprint), 0.0, RAY_CONE_MAX_LOD);
        float entityAaFootprint = entityFootprint / max(abs(dot(geometricNormal, vdir)), 0.35);
        MaterialHeader header = ConstPtr<MaterialHeader>(pc.materialTableAddr)[pr.materialId];
        float2 entitySampleUv = sharpBlockAtlasUv(header, euvCoord, entityTexSize, entityLod,
                entityAaFootprint);
        float4 entityTexel = entityAlbedoTex[NonUniformResourceIndex(texSlot)].SampleLevel(
                entitySampleUv, entityLod);
        uint material = header.model;
        float3 baseAlbedo709 = srgbToLinear(entityTexel.rgb) * srgbToLinear(pr.tint.rgb);
        float3 opticalColor709 = material == MATERIAL_DIELECTRIC
                ? lerp(float3(1.0), baseAlbedo709, entityTexel.a) : baseAlbedo709;
        float3 albedo = bt709ToAcesCg(opticalColor709);
        Surface surface = evaluateMaterial(header, euvCoord, rayCone, albedo, n,
                windingNormal, ep0, ep1, ep2, euv[e0], euv[e1], euv[e2], vdir,
                header.params.x, header.params.y, pr.normal.w, material == MATERIAL_OPAQUE);
        n = surface.normal;

        float3 finalAlbedo = albedo * surface.ao;
        float3 finalNormal = n;
        float finalRoughness = surface.roughness;
        float finalMetalness = surface.metalness;
        float3 finalF0 = surface.f0;
        packAlbedo(payload, finalAlbedo);
        packNormal(payload, finalNormal);
        payload.hitT = RayTCurrent();
        // Per-vertex motion vector: interpolate the captured per-vertex displacement with the same
        // indices/barycentrics used for the UV above. Rotation and skeletal/lid animation use a
        // per-vertex buffer; pure whole-object translation is packed into rigidDisp with no buffer.
        if (g.dispAddr != 0) {
            ConstPtr<float4> dd = ConstPtr<float4>(g.dispAddr);
            payload.motionPrev = half3(ebary.x * dd[e0].xyz + ebary.y * dd[e1].xyz + ebary.z * dd[e2].xyz);
        } else {
            payload.motionPrev = half3(g.rigidDisp.xyz);
        }
        payload.f0 = half3(finalF0);
        float emission = (material == MATERIAL_OPAQUE || material == MATERIAL_DIELECTRIC)
                ? surface.emission : 0.0;
        float sss = material == MATERIAL_OPAQUE ? surface.sss : 0.0;
        payloadSetPacked(payload, material, finalRoughness, finalMetalness,
                emission, sss, header.params.z, header.params.w,
                materialEmissionSource(header, emission));
        rainStoreSurfaceMeta(payload, surface.porosity, geometricNormal.y);
        payloadSetDielectric(payload, material, entering);
        return;
    }

    // Far terrain LOD: a compact tile with one flat material per triangle. It deliberately bypasses
    // the material-page lookup and UV fetch used by near terrain; raygen skips local light-grid/dynamic
    // NEE for these hits and keeps only celestial/sky lighting. Solid and water occupy fixed geometry
    // buckets, so PrimitiveIndex() restarts at zero and the water bucket's prim base comes from the table.
    if ((InstanceID() & LOD_BIT) != 0u) {
        if (pc.terrainLodAddr == 0) {
            // A stale or partially published LOD instance must never dereference address zero.
            packAlbedo(payload, float3(0.0, 0.0, 0.0));
            packNormal(payload, float3(0.0, 1.0, 0.0));
            payload.hitT = RayTCurrent();
            payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
            payload.f0 = half3(0.04h, 0.04h, 0.04h);
            payloadSetPacked(payload, MATERIAL_OPAQUE, 1.0, 0.0, 0.0, 0.0,
                    1.0, 0.0, EMISSION_SOURCE_NONE);
            payload.flags |= PAYLOAD_FAR_LOD;
            return;
        }
        uint lodIndex = InstanceID() & IDX_MASK;
        LodSection lod = ConstPtr<LodSection>(pc.terrainLodAddr)[lodIndex];
        uint bucket = GeometryIndex();
        uint primIndex = PrimitiveIndex() + (bucket == BUCKET_WATER ? lod.waterTriBase : 0u);
        LodPrim pr = ConstPtr<LodPrim>(lod.primAddr)[primIndex];
        float3 n = safeNormalize(pr.normal, -WorldRayDirection());
        bool entering = dot(WorldRayDirection(), n) < 0.0;
        if (dot(n, -WorldRayDirection()) < 0.0) {
            n = -n;
        }
        float3 geometricNormal = n;
        float3 albedo = bt709ToAcesCg(max(pr.albedo, float3(0.0)));
        bool water = bucket == BUCKET_WATER;
        float metalness = water
                ? 0.0
                : float((pr.flags & LOD_PRIM_METALNESS_MASK) >> LOD_PRIM_METALNESS_SHIFT) / 255.0;
        float roughness = water ? min(pr.roughness, 0.04) : clamp(pr.roughness, 0.0, 1.0);
        float emission = water
                ? 0.0
                : float((pr.flags & LOD_PRIM_EMISSION_MASK) >> LOD_PRIM_EMISSION_SHIFT)
                        * (MATERIAL_MAX_EMISSION_STRENGTH / float(MATERIAL_EMISSION_STRENGTH_MASK));
        float3 f0 = water
                ? float3(0.04, 0.04, 0.04)
                : lerp(float3(0.04, 0.04, 0.04), albedo, metalness);
        float3 finalAlbedo = albedo;
        float3 finalNormal = n;
        float finalRoughness = roughness;
        float3 finalF0 = f0;
        packAlbedo(payload, finalAlbedo);
        packNormal(payload, finalNormal);
        payload.hitT = RayTCurrent();
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(finalF0);
        if (water) {
            payloadSetPacked(payload, MATERIAL_WATER, finalRoughness, 0.0, 0.0, 0.0,
                    LOD_WATER_IOR, 1.0, EMISSION_SOURCE_NONE);
        } else {
            payloadSetPacked(payload, MATERIAL_OPAQUE, finalRoughness, metalness, emission, 0.0,
                    1.0, 0.0, emission > 0.0 ? EMISSION_SOURCE_UNIFORM : EMISSION_SOURCE_NONE);
        }
        rainStoreSurfaceMeta(payload, -1.0, geometricNormal.y);
        payloadSetDielectric(payload, water ? MATERIAL_WATER : MATERIAL_OPAQUE, entering);
        payload.flags |= PAYLOAD_FAR_LOD;
        return;
    }

    Section sec = ConstPtr<Section>(pc.tableAddr)[InstanceID()];
    // Any-hit/SBT opt: the section BLAS has one fixed geometry per material bucket (solid / cutout /
    // translucent / water). PrimitiveIndex() restarts at 0 per geometry, so re-add this geometry's
    // triangle base to land in the section's packed prim/uv arrays (concatenated in BUCKET order).
    // Water prims keep tint.w == 1, converted to the packed material enum below.
    uint pid = PrimitiveIndex() + sec.triBase[GeometryIndex()];
    TerrainPrim pr = ConstPtr<TerrainPrim>(sec.primAddr)[pid];
    MaterialHeader materialHeader = ConstPtr<MaterialHeader>(pc.materialTableAddr)[pr.materialId];
    float3 tp0 = HitTriangleVertexPosition(0);
    float3 tp1 = HitTriangleVertexPosition(1);
    float3 tp2 = HitTriangleVertexPosition(2);
    float3 windingNormal = safeNormalize(pr.normal.xyz, -WorldRayDirection());
    if ((pr.flags & TERRAIN_PRIM_FOLIAGE) != 0u) {
        // Waving foliage moves its BLAS vertices in place; derive the shading normal from the
        // deformed triangle so lighting and the normal-map TBN follow the sway instead of the
        // rest-pose material normal.
        float3 deformed = cross(tp1 - tp0, tp2 - tp0);
        float len2 = dot(deformed, deformed);
        if (len2 > 1.0e-16) {
            windingNormal = deformed * (1.0 / sqrt(len2));
        }
    }
    float3 n = windingNormal;
    float3 tint = pr.tint.rgb;

    // Water prims are single-sided, wound outward from the fluid volume (RtFluidMesher), so the
    // UNFLIPPED geometric normal is a reliable "which side of the dielectric" signal: a ray travelling
    // against it is entering the volume, one travelling with it is exiting. Captured before the
    // toward-viewer flip below and carried in the payload so raygen derives the medium from hit
    // orientation instead of toggling parity per crossing, so one malformed face cannot desync the path.
    bool entering = dot(WorldRayDirection(), n) < 0.0;

    // Lever B: per-triangle corner UVs in primitive order. uvs[3*pid + k] is a contiguous,
    // directly-addressed load (no index buffer, no scattered vertex-UV gather), so it issues as soon as
    // pid is known and its latency overlaps the prim fetch instead of serialising behind an index load.
    // The index buffer remains BLAS-only; shading reads the expanded UV buffer directly.
    ConstPtr<float2> uvs = ConstPtr<float2>(sec.uvAddr);
    float2 uv0 = uvs[3u * pid + 0u];
    float2 uv1 = uvs[3u * pid + 1u];
    float2 uv2 = uvs[3u * pid + 2u];
    float3 bary = float3(1.0 - attribs.x - attribs.y, attribs.x, attribs.y);
    float2 uv = bary.x * uv0 + bary.y * uv1 + bary.z * uv2;
    float2 atlasSizePx = texSizePx(blockAlbedoAtlas);
    float blockFootprint = rayConeTextureFootprint(rayCone, atlasSizePx, tp0, tp1, tp2, uv0, uv1, uv2);
    float blockLod = clamp(log2(blockFootprint), 0.0, RAY_CONE_MAX_LOD);

    // The unflipped face normal drives the normal-map TBN; the viewer-oriented geometric normal
    // supplies the base shading hemisphere, rain response, and block-breaking decal projection.
    float3 vdir = -WorldRayDirection(); // toward the viewer
    if (dot(n, vdir) < 0.0) {
        n = -n;
    }
    float3 geometricNormal = n;
    float blockAaFootprint = blockFootprint / max(abs(dot(geometricNormal, vdir)), 0.35);
    float2 blockSampleUv = sharpBlockAtlasUv(materialHeader, uv, atlasSizePx, blockLod, blockAaFootprint);

    // normal.w packs the 0..1 block-light level plus a +2 offset flag for non-SOLID (cutout /
    // translucent) render layers, set at extraction so the hit can opt SOLID terrain out of SSS below.
    float ew = pr.normal.w;
    bool nonSolid = ew >= 1.5;
    float emission = nonSolid ? ew - 2.0 : ew; // heuristic emission source (block light level)

    // Stained glass / ice: a thin colored filter resolved in raygen
    // (material 3). albedo carries the transmission tint = texel rgb mixed toward white by (1 − opacity),
    // so a more opaque texel tints transmitted light more strongly.
    if (materialHeader.model == MATERIAL_DIELECTRIC) {
        float4 gtex = blockAlbedoAtlas.SampleLevel(blockSampleUv, blockLod);
        float3 gtex709 = srgbToLinear(gtex.rgb);
        float3 tint709 = srgbToLinear(tint);
        float3 opticalColor709 = lerp(float3(1.0), gtex709 * tint709, gtex.a);
        float3 glassAlbedo = bt709ToAcesCg(opticalColor709);
        Surface glassSurface = evaluateMaterial(materialHeader, uv, rayCone, glassAlbedo, n,
                windingNormal, tp0, tp1, tp2, uv0, uv1, uv2, vdir,
                materialHeader.params.x, materialHeader.params.y, emission, false);
        n = glassSurface.normal;
        // Translucent blocks (glass, ice, …) are breakable too — apply the same overlay here, reusing
        // gtex (already sampled above) rather than re-fetching blockAlbedoAtlas. Decal projection uses
        // the unperturbed geometric normal so normal-map detail cannot skew the selected face axes.
        packAlbedo(payload, bt709ToAcesCg(applyBreaking(
                opticalColor709 * glassSurface.ao, rayCone, WorldRayOrigin(),
                WorldRayDirection(), RayTCurrent(), geometricNormal)));
        packNormal(payload, n);
        payload.hitT = RayTCurrent();
        payload.motionPrev = half3(0.0h, 0.0h, 0.0h);
        payload.f0 = half3(glassSurface.f0);
        payloadSetPacked(payload, MATERIAL_DIELECTRIC, glassSurface.roughness,
                glassSurface.metalness, glassSurface.emission, 0.0, materialHeader.params.z,
                materialHeader.params.w,
                materialEmissionSource(materialHeader, glassSurface.emission));
        rainStoreSurfaceMeta(payload, -1.0, geometricNormal.y);
        payloadSetDielectric(payload, MATERIAL_DIELECTRIC, entering);
        return;
    }

    // Water (tint.w == 1) carries the pure biome water tint (no grey water-texture multiply): raygen
    // shades the surface as a clear dielectric and only needs the tint to derive the per-channel
    // Beer–Lambert absorption. Opaque terrain uses textured albedo.
    uint material = materialHeader.model == MATERIAL_WATER ? MATERIAL_WATER : MATERIAL_OPAQUE;
    float3 tint709 = srgbToLinear(tint);
    float3 albedo709 = material == MATERIAL_WATER
            ? tint709
            : srgbToLinear(blockAlbedoAtlas.SampleLevel(blockSampleUv, blockLod).rgb) * tint709;
    float3 baseAlbedoAces = bt709ToAcesCg(albedo709);
    payload.hitT = RayTCurrent();
    payload.motionPrev = half3(0.0h, 0.0h, 0.0h); // static terrain: camera-only motion vector

    // Water normally uses the dedicated fluid header, whose features may carry water_still LabPBR
    // pages; disabling the water material toggle forces the neutral profile fallback instead.
    MaterialHeader evalHeader = materialHeader;
    if (material == MATERIAL_WATER
            && (ConstPtr<WorldPush>(pc.worldPushAddr)[0].flags & WORLD_FLAG_WATER_MATERIAL) == 0u) {
        evalHeader.features = 0u;
    }
    Surface surface = evaluateMaterial(evalHeader, uv, rayCone, baseAlbedoAces, n,
            windingNormal, tp0, tp1, tp2, uv0, uv1, uv2, vdir,
            evalHeader.params.x, evalHeader.params.y, emission, nonSolid);
    n = surface.normal;
    // Water albedo is its absorption tint, not a surface reflectance; keep it independent of
    // normal-map AO so Beer–Lambert extinction is not darkened by a material AO channel.
    // Block-breaking overlay: opaque/cutout terrain (water skips — fluids aren't breakable). Decal
    // axis selection and block lookup use the unperturbed geometric normal, not the perturbed shading
    // normal, so normal-map bumps cannot shift the selected face axes or neighboring block.
    float3 finalAlbedo = material == MATERIAL_WATER
            ? baseAlbedoAces
            : bt709ToAcesCg(applyBreaking(
                    albedo709 * surface.ao, rayCone, WorldRayOrigin(),
                    WorldRayDirection(), RayTCurrent(), geometricNormal));
    float3 finalNormal = n;
    float finalRoughness = surface.roughness;
    float finalMetalness = surface.metalness;
    float3 finalF0 = surface.f0;
    packAlbedo(payload, finalAlbedo);
    packNormal(payload, finalNormal);
    payload.f0 = half3(finalF0);
    payloadSetPacked(payload, material, finalRoughness, finalMetalness,
            surface.emission, surface.sss, materialHeader.params.z, materialHeader.params.w,
            materialEmissionSource(evalHeader, surface.emission));
    rainStoreSurfaceMeta(payload, surface.porosity, geometricNormal.y);
    payloadSetDielectric(payload, material, entering);
    // RIS emitter-NEE membership: raygen gates this emitter's direct-hit emission term (RIS covers it).
    if ((pr.flags & TERRAIN_PRIM_IN_LIGHT_BUFFER) != 0u) {
        payload.flags |= PAYLOAD_EMITTER_IN_LIST;
    }
}
