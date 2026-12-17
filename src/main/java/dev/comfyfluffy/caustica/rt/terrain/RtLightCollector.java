package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.material.RtEmissionGrid;
import dev.comfyfluffy.caustica.rt.material.RtMaterialDesc;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * RIS emitter-NEE light collection. Enumerates a section's emissive terrain quads into a
 * samplable light list, in <b>section-local</b> coordinates (flattened into rebased world space at
 * publish, see {@code RtTerrain.applyBuildChanges}). Runs on the meshing worker over the transient
 * per-bucket arrays, before packing — pure CPU + material-snapshot reads only.
 *
 * <p><b>One rectangle light per emissive quad.</b> {@code emit()}/{@code emitQuad()} always write a quad
 * as two lockstep triangles (0,1,2)(0,2,3) over 4 consecutive verts with prim/cornerUv records in step,
 * so quad {@code k} is triangles {@code 2k, 2k+1} and its corners are verts {@code 4k..4k+3}. Unlike the
 * The light is the emissive footprint's <b>bounding rectangle</b> (half-axes in the
 * record): it doesn't overshoot the emitter shape, and its (s,t) parameterization <i>is</i> the affine
 * sprite-local UV map used for exact radiance lookup.
 *
 * <p><b>Radiance matches the closest-hit.</b> Per-texel shaded emission is {@code albedo * mask *
 * emissionStrength}, where the mask source (LabPBR {@code _s} blue channel / heuristic mask x block
 * light / uniform block light) is exactly what {@code world.rchit.evaluateMaterial} resolves, and
 * {@code emissionStrength} is {@link RtMaterialDesc#emissionStrength()} — the material-compile-time
 * baseline times any resource-pack multiplier, the single strength knob shared with the shader. The
 * per-material {@link RtEmissionGrid} was premultiplied from the same canonical decode. The light's
 * radiance is the mean over its bounding rectangle (dark texels included — a uniform-rectangle
 * approximation), so total power equals the quad's true emissive integral: the rectangle contains every
 * emissive sample, hence {@code Le_rect * rectArea == quadArea * mean(albedo*mask)}.
 *
 * <p><b>Membership.</b> An in-buffer quad gets {@code TerrainPrim.flags} bit 0 set on both triangles, so
 * the raygen can gate its direct-hit emission term. Emitters too weak or too sparse (fill-ratio
 * gate) stay excluded and are always-gathered on path hits — bit-identical to the no-NEE path.
 */
final class RtLightCollector {
    private RtLightCollector() {
    }

    /** Floats per packed light record — see {@link #append} for the 5-vec4 layout. */
    static final int FLOATS_PER_LIGHT = 20;

    /** {@code TerrainPrim.flags} bit 0: this emissive quad is in the light buffer (NEE membership). */
    static final int PRIM_FLAG_IN_LIGHT_BUFFER = 1;

    /** Block-light levels below this are non-emissive (smallest real level is 1/15). */
    private static final float EMISSION_EPS = 0.5f / 255f;

    /** Grid-cell mask weights below this don't count as emissive coverage (mirrors the summary's 1/255). */
    private static final float WEIGHT_EPS = 1.0f / 255f;

    /** Degenerate (zero-area) rectangles carry no power and would NaN the estimator — skip them. */
    private static final float AREA_EPS = 1.0e-9f;

    /**
     * Maximum span (in blocks) of a merged coplanar area light along either tangent axis. Capping at
     * 4x4 blocks collapses large lava pools and emitter walls by up to 16x while keeping uniform (s,t)
     * area sampling low-variance for near-field receivers.
     */
    static final float MAX_MERGE_EXTENT = 4.0f;
    private static final float AXIS_ALIGN_EPS = 1.0e-3f;
    private static final float COPLANAR_EPS = 2.0e-3f;
    // Power-of-two quantization aligns exact 1/16..1/256 Minecraft block coordinates to integer keys
    // so adjacent faces never straddle half-integer rounding ties.
    private static final float COPLANAR_KEY_SCALE = 512.0f;
    private static final float RADIANCE_REL_TOL = 0.03f;
    private static final float RADIANCE_ABS_TOL = 1.0e-3f;

    /**
     * An emitter whose rectangle-mean radiance luminance is below this is too weak to bother sampling:
     * keep it out of the buffer (always-gathered on hits instead).
     *
     * <p>Expressed as a fraction of the emissive baseline rather than as an absolute radiance, because
     * "too weak to sample" is a statement about this emitter relative to a full-strength one, not about
     * cd/m². Expressing it relative to the configured baseline keeps material brightness and sampling
     * eligibility independent.
     */
    private static final float LE_LUM_EPS =
            0.001f * RtMaterialRegistry.defaultEmissionLuminanceCdM2();

    /** Samples per axis over the quad's (a,b) parameter square; matches the emission grid resolution. */
    private static final int SCAN = RtEmissionGrid.SIZE;

    private static final int PRIM_FLOATS = 12; // TerrainPrim lanes per triangle
    private static final int PRIM_FLAGS_LANE = 9;

    /**
     * Collect one geometry bucket's emissive quads into {@code out} (packed light records,
     * section-local) and stamp NEE membership into the bucket's prim records in place. Only the opaque
     * and cutout buckets join the light buffer: dielectrics shade interface emission in the path
     * tracer and water's emission comes from its resolved material page (lava lives in the opaque
     * bucket).
     */
    static void collectBucket(FloatArrayList out, FloatArrayList verts, FloatArrayList prim,
                              FloatArrayList cornerUv, TextureAtlasSprite[] sprites,
                              RtMaterialRegistry.Snapshot materials, float minFillRatio) {
        int quads = prim.size() / (2 * PRIM_FLOATS);
        float[] v = verts.elements();
        float[] p = prim.elements();
        float[] uv = cornerUv.elements();
        ArrayList<CoplanarRect> coplanar = null;
        for (int k = 0; k < quads; k++) {
            int pb = k * 2 * PRIM_FLOATS;
            int materialId = Float.floatToRawIntBits(p[pb + 8]);
            RtMaterialDesc desc = materials.material(materialId);
            RtMaterialDesc.EmissionSource source = desc.emissionSource();
            if (source == RtMaterialDesc.EmissionSource.NONE) {
                continue;
            }

            // normal.w = block-light emission (0..1) + the +2 non-SOLID flag (see RtTerrainMesher.emit).
            float ew = p[pb + 3];
            float stateEmission = ew >= 1.5f ? ew - 2.0f : ew;
            float factor = switch (source) {
                case LAB_PBR -> 1.0f; // authored _s emission REPLACES block light
                case HEURISTIC_MASK, STATE_UNIFORM -> stateEmission;
                case NONE -> 0.0f;
            };
            if (factor <= EMISSION_EPS) {
                continue;
            }
            RtEmissionGrid grid = materials.emissionGrid(materialId);
            if (grid == null && source != RtMaterialDesc.EmissionSource.STATE_UNIFORM) {
                continue; // masked source with no emissive texels
            }

            // Quad corners: 4 consecutive verts. Parallelogram frame (exact for block faces, the same
            // approximation the barycentric UV map below already makes for irregular model quads).
            int vb = k * 12;
            float c0x = v[vb], c0y = v[vb + 1], c0z = v[vb + 2];
            float e01x = v[vb + 3] - c0x, e01y = v[vb + 4] - c0y, e01z = v[vb + 5] - c0z;
            float e03x = v[vb + 9] - c0x, e03y = v[vb + 10] - c0y, e03z = v[vb + 11] - c0z;
            float crx = e01y * e03z - e01z * e03y;
            float cry = e01z * e03x - e01x * e03z;
            float crz = e01x * e03y - e01y * e03x;
            float quadArea = (float) Math.sqrt(crx * crx + cry * cry + crz * crz);
            if (quadArea <= AREA_EPS) {
                continue;
            }

            // Corner atlas UVs: triangle A carries corners 0,1,2 (6 floats at 12k), triangle B's third
            // vertex is corner 3 (floats 12k+6+4, +5).
            int ub = k * 12;
            float u0 = uv[ub], v0 = uv[ub + 1];
            float u1 = uv[ub + 2], v1 = uv[ub + 3];
            float u2 = uv[ub + 4], v2 = uv[ub + 5];
            float u3 = uv[ub + 10], v3 = uv[ub + 11];
            TextureAtlasSprite sprite = sprites[2 * k];
            float su0 = 0.0f, sv0 = 0.0f, invDu = 1.0f, invDv = 1.0f;
            boolean localUv = sprite != null;
            if (localUv) {
                su0 = sprite.getU0();
                sv0 = sprite.getV0();
                float du = sprite.getU1() - su0;
                float dv = sprite.getV1() - sv0;
                invDu = Math.abs(du) > 1.0e-12f ? 1.0f / du : 0.0f;
                invDv = Math.abs(dv) > 1.0e-12f ? 1.0f / dv : 0.0f;
            }

            // Footprint scan over the quad's (a,b) parameter square. Fluid quads (null sprite) can't be
            // localized into the sprite rect; they sample the grid by (a,b) directly — positionally
            // approximate but color-exact, and fluid emitters (lava) are near-uniform anyway.
            float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
            int emissive = 0;
            int aMin = SCAN, aMax = -1, bMin = SCAN, bMax = -1;
            for (int sb = 0; sb < SCAN; sb++) {
                float b = (sb + 0.5f) / SCAN;
                for (int sa = 0; sa < SCAN; sa++) {
                    float a = (sa + 0.5f) / SCAN;
                    float lu;
                    float lv;
                    if (localUv) {
                        float au = (1 - a) * (1 - b) * u0 + a * (1 - b) * u1 + a * b * u2 + (1 - a) * b * u3;
                        float av = (1 - a) * (1 - b) * v0 + a * (1 - b) * v1 + a * b * v2 + (1 - a) * b * v3;
                        lu = (au - su0) * invDu;
                        lv = (av - sv0) * invDv;
                    } else {
                        lu = a;
                        lv = b;
                    }
                    float w;
                    float r;
                    float g;
                    float bl;
                    if (grid != null) {
                        int cx = RtEmissionGrid.cellIndex(lu);
                        int cy = RtEmissionGrid.cellIndex(lv);
                        w = grid.weight(cx, cy);
                        r = grid.r(cx, cy);
                        g = grid.g(cx, cy);
                        bl = grid.b(cx, cy);
                    } else {
                        w = 1.0f; // uniform source without a grid: flat white (albedo unknown)
                        r = 1.0f;
                        g = 1.0f;
                        bl = 1.0f;
                    }
                    sumR += r;
                    sumG += g;
                    sumB += bl;
                    if (w > WEIGHT_EPS) {
                        emissive++;
                        if (sa < aMin) aMin = sa;
                        if (sa > aMax) aMax = sa;
                        if (sb < bMin) bMin = sb;
                        if (sb > bMax) bMax = sb;
                    }
                }
            }
            if (emissive == 0) {
                continue;
            }

            // Emissive-footprint bounding rectangle in (a,b), expanded to the scan cells' outer edges.
            float aLo = aMin / (float) SCAN, aHi = (aMax + 1) / (float) SCAN;
            float bLo = bMin / (float) SCAN, bHi = (bMax + 1) / (float) SCAN;
            int rectSamples = (aMax - aMin + 1) * (bMax - bMin + 1);
            float fill = emissive / (float) rectSamples;
            float rectArea = quadArea * (aHi - aLo) * (bHi - bLo);
            if (rectArea <= AREA_EPS) {
                continue;
            }

            // Rectangle-mean radiance: every emissive sample lies inside the rectangle, so
            // sum/rectSamples preserves the quad's total emissive power at rectArea. emissionStrength()
            // is the material's final HDR luminance (look-package baseline or absolute JSON override,
            // baked in RtMaterialRegistry) — the single knob shared with world.rchit's direct-hit shading.
            // Texture-grid averages are already linear BT.709; captured vertex/biome tint is still
            // sRGB-encoded. Combine in the authored basis, use its invariant Y for the membership gate,
            // then store the emitter in the scene's linear ACEScg transport basis.
            float tintR = srgbToLinear(p[pb + 4]);
            float tintG = srgbToLinear(p[pb + 5]);
            float tintB = srgbToLinear(p[pb + 6]);
            float scale = factor * desc.emissionStrength() / rectSamples;
            float le709R = sumR * scale * tintR;
            float le709G = sumG * scale * tintG;
            float le709B = sumB * scale * tintB;
            float lum = 0.2126f * le709R + 0.7152f * le709G + 0.0722f * le709B;
            if (lum < LE_LUM_EPS || fill < minFillRatio) {
                continue; // excluded: always-gathered on path hits, no energy lost
            }
            // Same OCIO-derived Linear Rec.709/D65 -> ACEScg/AP1/D60 matrix as world_common.slang.
            float leR = 0.61309743f * le709R + 0.33952314f * le709G + 0.04737945f * le709B;
            float leG = 0.07019372f * le709R + 0.91635388f * le709G + 0.01345240f * le709B;
            float leB = 0.02061559f * le709R + 0.10956977f * le709G + 0.86981463f * le709B;

            float aC = 0.5f * (aLo + aHi);
            float bC = 0.5f * (bLo + bHi);
            // Sprite-local UV frame of the rectangle: affine map from the light's
            // (s,t) in [-1,1]^2 to sprite-local UV, evaluated from the same bilinear corner map.
            float uvCu;
            float uvCv;
            float uvHuU;
            float uvHuV;
            float uvHvU;
            float uvHvV;
            if (localUv) {
                uvCu = localU(aC, bC, u0, u1, u2, u3, su0, invDu);
                uvCv = localU(aC, bC, v0, v1, v2, v3, sv0, invDv);
                uvHuU = localU(aHi, bC, u0, u1, u2, u3, su0, invDu) - uvCu;
                uvHuV = localU(aHi, bC, v0, v1, v2, v3, sv0, invDv) - uvCv;
                uvHvU = localU(aC, bHi, u0, u1, u2, u3, su0, invDu) - uvCu;
                uvHvV = localU(aC, bHi, v0, v1, v2, v3, sv0, invDv) - uvCv;
            } else {
                uvCu = aC;
                uvCv = bC;
                uvHuU = 0.5f * (aHi - aLo);
                uvHuV = 0.0f;
                uvHvU = 0.0f;
                uvHvV = 0.5f * (bHi - bLo);
            }

            float px = c0x + aC * e01x + bC * e03x;
            float py = c0y + aC * e01y + bC * e03y;
            float pz = c0z + aC * e01z + bC * e03z;
            float nx = p[pb], ny = p[pb + 1], nz = p[pb + 2];
            float hux = 0.5f * (aHi - aLo) * e01x;
            float huy = 0.5f * (aHi - aLo) * e01y;
            float huz = 0.5f * (aHi - aLo) * e01z;
            float hvx = 0.5f * (bHi - bLo) * e03x;
            float hvy = 0.5f * (bHi - bLo) * e03y;
            float hvz = 0.5f * (bHi - bLo) * e03z;

            CoplanarRect candidate = tryBuildCoplanarRect(
                    px, py, pz, rectArea, nx, ny, nz, materialId,
                    hux, huy, huz, hvx, hvy, hvz, leR, leG, leB);
            if (candidate != null) {
                if (coplanar == null) {
                    coplanar = new ArrayList<>();
                }
                coplanar.add(candidate);
            } else {
                append(out,
                        px, py, pz, rectArea,
                        nx, ny, nz, materialId,
                        hux, huy, huz, packHalf2(uvHuU, uvHuV),
                        hvx, hvy, hvz, packHalf2(uvHvU, uvHvV),
                        leR, leG, leB, packHalf2(uvCu, uvCv));
            }

            p[pb + PRIM_FLAGS_LANE] = Float.intBitsToFloat(
                    Float.floatToRawIntBits(p[pb + PRIM_FLAGS_LANE]) | PRIM_FLAG_IN_LIGHT_BUFFER);
            p[pb + PRIM_FLOATS + PRIM_FLAGS_LANE] = Float.intBitsToFloat(
                    Float.floatToRawIntBits(p[pb + PRIM_FLOATS + PRIM_FLAGS_LANE]) | PRIM_FLAG_IN_LIGHT_BUFFER);
        }
        if (coplanar != null && !coplanar.isEmpty()) {
            emitMergedCoplanarRects(out, coplanar);
        }
    }

    static final class CoplanarRect {
        final int faceDir; // 0:+X, 1:-X, 2:+Y, 3:-Y, 4:+Z, 5:-Z
        final int planeKey;
        final int materialId;
        final float plane;
        float uMin;
        float uMax;
        float vMin;
        float vMax;
        float area;
        float leR;
        float leG;
        float leB;

        CoplanarRect(int faceDir, int materialId, float plane,
                     float uMin, float uMax, float vMin, float vMax,
                     float leR, float leG, float leB) {
            this.faceDir = faceDir;
            this.planeKey = Math.round(plane * COPLANAR_KEY_SCALE);
            this.materialId = materialId;
            this.plane = plane;
            this.uMin = uMin;
            this.uMax = uMax;
            this.vMin = vMin;
            this.vMax = vMax;
            this.area = (uMax - uMin) * (vMax - vMin);
            this.leR = leR;
            this.leG = leG;
            this.leB = leB;
        }
    }

    static CoplanarRect tryBuildCoplanarRect(float px, float py, float pz, float rectArea,
                                             float nx, float ny, float nz, int materialId,
                                             float hux, float huy, float huz,
                                             float hvx, float hvy, float hvz,
                                             float leR, float leG, float leB) {
        float nLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (nLen <= 1.0e-6f) {
            return null;
        }
        float inx = nx / nLen, iny = ny / nLen, inz = nz / nLen;
        int faceDir;
        float plane, cU, cV;
        float uAxisHu, uAxisHv, vAxisHu, vAxisHv, planeHu, planeHv;
        if (Math.abs(inx) >= 1.0f - AXIS_ALIGN_EPS) {
            faceDir = inx >= 0.0f ? 0 : 1;
            plane = px;
            cU = pz;
            cV = py;
            planeHu = hux;
            planeHv = hvx;
            uAxisHu = huz;
            uAxisHv = hvz;
            vAxisHu = huy;
            vAxisHv = hvy;
        } else if (Math.abs(iny) >= 1.0f - AXIS_ALIGN_EPS) {
            faceDir = iny >= 0.0f ? 2 : 3;
            plane = py;
            cU = px;
            cV = pz;
            planeHu = huy;
            planeHv = hvy;
            uAxisHu = hux;
            uAxisHv = hvx;
            vAxisHu = huz;
            vAxisHv = hvz;
        } else if (Math.abs(inz) >= 1.0f - AXIS_ALIGN_EPS) {
            faceDir = inz >= 0.0f ? 4 : 5;
            plane = pz;
            cU = px;
            cV = py;
            planeHu = huz;
            planeHv = hvz;
            uAxisHu = hux;
            uAxisHv = hvx;
            vAxisHu = huy;
            vAxisHv = hvy;
        } else {
            return null;
        }
        if (Math.abs(planeHu) > AXIS_ALIGN_EPS || Math.abs(planeHv) > AXIS_ALIGN_EPS) {
            return null;
        }
        boolean uvAligned = Math.abs(vAxisHu) <= AXIS_ALIGN_EPS && Math.abs(uAxisHv) <= AXIS_ALIGN_EPS;
        boolean vuAligned = Math.abs(uAxisHu) <= AXIS_ALIGN_EPS && Math.abs(vAxisHv) <= AXIS_ALIGN_EPS;
        if (!uvAligned && !vuAligned) {
            return null;
        }
        float extU = Math.abs(uAxisHu) + Math.abs(uAxisHv);
        float extV = Math.abs(vAxisHu) + Math.abs(vAxisHv);
        float computedArea = 4.0f * extU * extV;
        if (computedArea <= AREA_EPS || Math.abs(computedArea - rectArea) > 1.0e-2f * Math.max(1.0e-4f, rectArea)) {
            return null;
        }
        return new CoplanarRect(faceDir, materialId, plane,
                cU - extU, cU + extU, cV - extV, cV + extV, leR, leG, leB);
    }

    static List<CoplanarRect> mergeCoplanarRects(List<CoplanarRect> input) {
        if (input.size() <= 1) {
            return input;
        }
        // Pass 1: merge contiguous coplanar rectangles along U for identical V spans.
        ArrayList<CoplanarRect> sortedU = new ArrayList<>(input);
        sortedU.sort(Comparator.comparingInt((CoplanarRect r) -> r.faceDir)
                .thenComparingInt(r -> r.materialId)
                .thenComparingInt(r -> r.planeKey)
                .thenComparingInt(r -> Math.round(r.vMin * COPLANAR_KEY_SCALE))
                .thenComparingInt(r -> Math.round(r.vMax * COPLANAR_KEY_SCALE))
                .thenComparingDouble(r -> r.uMin));
        ArrayList<CoplanarRect> mergedU = new ArrayList<>(sortedU.size());
        for (CoplanarRect next : sortedU) {
            if (!mergedU.isEmpty()) {
                CoplanarRect prev = mergedU.get(mergedU.size() - 1);
                if (canMergeAlongU(prev, next)) {
                    float newArea = (next.uMax - prev.uMin) * (prev.vMax - prev.vMin);
                    if (newArea > AREA_EPS) {
                        prev.leR = (prev.leR * prev.area + next.leR * next.area) / newArea;
                        prev.leG = (prev.leG * prev.area + next.leG * next.area) / newArea;
                        prev.leB = (prev.leB * prev.area + next.leB * next.area) / newArea;
                        prev.uMax = next.uMax;
                        prev.area = newArea;
                        continue;
                    }
                }
            }
            mergedU.add(next);
        }
        // Pass 2: merge contiguous U-strips along V for identical U spans.
        mergedU.sort(Comparator.comparingInt((CoplanarRect r) -> r.faceDir)
                .thenComparingInt(r -> r.materialId)
                .thenComparingInt(r -> r.planeKey)
                .thenComparingInt(r -> Math.round(r.uMin * COPLANAR_KEY_SCALE))
                .thenComparingInt(r -> Math.round(r.uMax * COPLANAR_KEY_SCALE))
                .thenComparingDouble(r -> r.vMin));
        ArrayList<CoplanarRect> merged = new ArrayList<>(mergedU.size());
        for (CoplanarRect next : mergedU) {
            if (!merged.isEmpty()) {
                CoplanarRect prev = merged.get(merged.size() - 1);
                if (canMergeAlongV(prev, next)) {
                    float newArea = (prev.uMax - prev.uMin) * (next.vMax - prev.vMin);
                    if (newArea > AREA_EPS) {
                        prev.leR = (prev.leR * prev.area + next.leR * next.area) / newArea;
                        prev.leG = (prev.leG * prev.area + next.leG * next.area) / newArea;
                        prev.leB = (prev.leB * prev.area + next.leB * next.area) / newArea;
                        prev.vMax = next.vMax;
                        prev.area = newArea;
                        continue;
                    }
                }
            }
            merged.add(next);
        }
        return merged;
    }

    private static boolean canMergeAlongU(CoplanarRect a, CoplanarRect b) {
        return a.faceDir == b.faceDir
                && a.materialId == b.materialId
                && Math.abs(a.plane - b.plane) <= COPLANAR_EPS
                && Math.abs(a.vMin - b.vMin) <= COPLANAR_EPS
                && Math.abs(a.vMax - b.vMax) <= COPLANAR_EPS
                && Math.abs(a.uMax - b.uMin) <= COPLANAR_EPS
                && b.uMax > a.uMax
                && (b.uMax - a.uMin) <= MAX_MERGE_EXTENT + COPLANAR_EPS
                && radianceCompatible(a, b);
    }

    private static boolean canMergeAlongV(CoplanarRect a, CoplanarRect b) {
        return a.faceDir == b.faceDir
                && a.materialId == b.materialId
                && Math.abs(a.plane - b.plane) <= COPLANAR_EPS
                && Math.abs(a.uMin - b.uMin) <= COPLANAR_EPS
                && Math.abs(a.uMax - b.uMax) <= COPLANAR_EPS
                && Math.abs(a.vMax - b.vMin) <= COPLANAR_EPS
                && b.vMax > a.vMax
                && (b.vMax - a.vMin) <= MAX_MERGE_EXTENT + COPLANAR_EPS
                && radianceCompatible(a, b);
    }

    private static boolean radianceCompatible(CoplanarRect a, CoplanarRect b) {
        return channelCompatible(a.leR, b.leR)
                && channelCompatible(a.leG, b.leG)
                && channelCompatible(a.leB, b.leB);
    }

    private static boolean channelCompatible(float x, float y) {
        float scale = Math.max(Math.abs(x), Math.abs(y));
        return Math.abs(x - y) <= Math.max(RADIANCE_ABS_TOL, scale * RADIANCE_REL_TOL);
    }

    private static void emitMergedCoplanarRects(FloatArrayList out, List<CoplanarRect> raw) {
        List<CoplanarRect> merged = mergeCoplanarRects(raw);
        float uvHu = packHalf2(0.5f, 0.0f);
        float uvHv = packHalf2(0.0f, 0.5f);
        float uvC = packHalf2(0.5f, 0.5f);
        for (CoplanarRect r : merged) {
            float cU = 0.5f * (r.uMin + r.uMax);
            float cV = 0.5f * (r.vMin + r.vMax);
            float hU = 0.5f * (r.uMax - r.uMin);
            float hV = 0.5f * (r.vMax - r.vMin);
            float area = (r.uMax - r.uMin) * (r.vMax - r.vMin);
            switch (r.faceDir) {
                case 0, 1 -> append(out,
                        r.plane, cV, cU, area,
                        r.faceDir == 0 ? 1.0f : -1.0f, 0.0f, 0.0f, r.materialId,
                        0.0f, 0.0f, hU, uvHu,
                        0.0f, hV, 0.0f, uvHv,
                        r.leR, r.leG, r.leB, uvC);
                case 2, 3 -> append(out,
                        cU, r.plane, cV, area,
                        0.0f, r.faceDir == 2 ? 1.0f : -1.0f, 0.0f, r.materialId,
                        hU, 0.0f, 0.0f, uvHu,
                        0.0f, 0.0f, hV, uvHv,
                        r.leR, r.leG, r.leB, uvC);
                default -> append(out,
                        cU, cV, r.plane, area,
                        0.0f, 0.0f, r.faceDir == 4 ? 1.0f : -1.0f, r.materialId,
                        hU, 0.0f, 0.0f, uvHu,
                        0.0f, hV, 0.0f, uvHv,
                        r.leR, r.leG, r.leB, uvC);
            }
        }
    }

    /** Bilinear corner interpolation localized into the sprite rect (shared by U and V lanes). */
    private static float localU(float a, float b, float q0, float q1, float q2, float q3,
                                float origin, float inverse) {
        float atlas = (1 - a) * (1 - b) * q0 + a * (1 - b) * q1 + a * b * q2 + (1 - a) * b * q3;
        return (atlas - origin) * inverse;
    }

    /** Two halves in one float lane (world_common.slang {@code unpackHalf2} order: x low, y high). */
    private static float packHalf2(float x, float y) {
        int bits = (Float.floatToFloat16(y) << 16) | (Float.floatToFloat16(x) & 0xFFFF);
        return Float.intBitsToFloat(bits);
    }

    private static float srgbToLinear(float value) {
        return value <= 0.04045f ? value / 12.92f
                : (float) Math.pow((value + 0.055f) / 1.055f, 2.4f);
    }

    /**
     * Packed light record, 5 vec4s / 80 B (matches the shader struct):
     * {@code {pos.xyz, rectArea} {normal.xyz, materialId} {halfU.xyz, packHalf2(uvHu)}
     * {halfV.xyz, packHalf2(uvHv)} {Le2020.rgb, packHalf2(uvCenter)}}. Positions/axes section-local
     * here; publish adds the section-origin-minus-rebase offset to pos only.
     */
    private static void append(FloatArrayList out,
                               float px, float py, float pz, float area,
                               float nx, float ny, float nz, int materialId,
                               float hux, float huy, float huz, float uvHu,
                               float hvx, float hvy, float hvz, float uvHv,
                               float leR, float leG, float leB, float uvC) {
        out.add(px);
        out.add(py);
        out.add(pz);
        out.add(area);
        out.add(nx);
        out.add(ny);
        out.add(nz);
        out.add(Float.intBitsToFloat(materialId));
        out.add(hux);
        out.add(huy);
        out.add(huz);
        out.add(uvHu);
        out.add(hvx);
        out.add(hvy);
        out.add(hvz);
        out.add(uvHv);
        out.add(leR);
        out.add(leG);
        out.add(leB);
        out.add(uvC);
    }
}
