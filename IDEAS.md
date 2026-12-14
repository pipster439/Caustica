# IDEAS

Out-of-scope ideas proposed by the read-only audit subagents (2026-12-15). The main acceptance
list is handled first; after it passes, at most three small, low-risk, visibly beneficial items
from the "Extra candidates" section are picked. Everything else stays on this list for later.

## Atmosphere / clouds / god rays

1. Half-resolution volumetric fog/god-ray buffer with depth-aware reprojection and temporal accumulation instead of in-trace shadowed marching.
2. Per-frame 2D top-down cloud transmittance map for ground shadows, fog sun lighting and cloud ambient (replaces per-shading-point marcher jitter).
3. Multiple-scattering LUT and stronger forward lobe (g≈0.85) for AAA cloud silver lining; optical-depth-based bottom/ambient occlusion and ground bounce.
4. Cloud type stratification via altitude-biome-weather envelope blending (cumulus / stratus / altocumulus / cirrus / cumulonimbus anvil towers), thunder-driven vertical towers.
5. Fix sky/cloud/fog motion vectors in `guides.slang` for wind advection and camera-translation parallax (removes DLSS-RR cloud/fog ghosting).
6. Double-precision wrap of wind advection on CPU to avoid f32 quantization after long world time.
7. Analytic exponential fog tail beyond `fog.max-distance` and height-varying aerial-perspective colour.
8. Additive sun corona / Mie halo tied to disc solid angle (non-exploding) and solid-angle weighting of exposure/bloom.
9. Lightning flashes driving transient cloud/fog/terrain light and puddle reflections.
10. Volumetric rain sheets / mist that receive fog and cloud transmittance; lit cones around torches and dynamic lights.

## Materials (LabPBR)

1. Dedicated linear + anisotropic sampler for material pages; keep nearest only for vanilla albedo if needed.
2. Expand LabPBR green-channel/V convention fix validation and two-sided TBN parity tests.
3. Larger mip-safe page layout or per-sprite mip chain so normal/specular converge to 1×1 instead of stopping at 8×8.
4. Build canonical pages at `max(albedo, _s, _n)` resolution with box-filtered resampling; consider BC5/BC7 storage.
5. Preserve and use LabPBR porosity (reuse `surface1.a`) for rain absorption/SSS; add height-based parallax/POM.
6. Make JSON roughness/metalness overrides authoritative via header mask bits; preserve emission on dielectrics and add dielectric emission term in raygen.
7. Roughness-aware glass/dielectric GGX response; resolve `water_still` material for water surfaces.
8. Carry material data into LOD terrain to remove flat-normal transition.
9. Ray-cone LOD in any-hit cutout; use geometric normal for block-breaking decals; apply AO separately from specular/emission.

## DLSS / ReSTIR / LOD

1. ReSTIR spatial pass at half resolution plus GI reservoirs (secondary bounce reuse) after DI temporal reuse lands.
2. Presampled RIS candidate pool / tile coherence; clamp and expose `RIS_CANDIDATES` upper bound in UI.
3. Move dynamic lights into the proposal distribution / alias grid instead of uniform 1-of-N selection.
4. LOD region/tile-level disk cache with versioned namespace (MC data version + seed) and larger byte-balanced cache; stop global epoch invalidating unrelated loads.
5. LOD geometry enrichment: seabed + water depth, tree/leaf/structure coarse columns, emissive/lava, side materials; LOD dynamic/emitter lighting.
6. LOD seam stitching between differing strides and removal of duplicate coplanar full-height skirts.
7. DLSS-FG present IDs + Reflex markers for generated presents; actual swapchain format for `NativeBackbufferFormat`; verify HDR+MFG.
8. Reset all FG probe/failure state in destroy; per-feature NGX parameter maps.

## Rain / snow / water / caustics

1. Dedicated GPU snow particle pass (turbulent wind-gusted flakes, depth/bokeh, sparkle microflakes, snow accumulation on upward faces).
2. Wetness on vertical faces, drip streaks, terrain-height/slope puddle pooling, snow-to-wet transition.
3. Chromatic dispersion in water caustics and ray-cone/depth/roughness blur; extend caustics to RIS/dynamic/sky fill.
4. Underwater god rays / light shafts through the same wave field, refraction blur, depth-tinted fog.
5. Rain drop population with size/depth motion blur, wind gust turbulence, splash crowns and secondary droplets.
6. Per-hit sky-visibility probe for secondary-ray wetness (currently reuses primary guide depth).
7. Temporal accumulation / display-res reprojection for post-DLSS rain streaks to remove shimmer.
8. Wait-for-screenshot-callback harness fix (done as part of the acceptance harness) plus automated image metrics.

## Extra candidates (after main list; choose at most 3)

These are small, low-risk, visually obvious:
- A. Sky/cloud/fog motion-vector parallax + wind displacement in `guides.slang` (removes RR ghosting/smear on clouds and fog).
- B. Analytic fog tail beyond max distance / height-coloured aerial perspective (distant terrain fade).
- C. Fix rain guide/jitter mismatch and water-shadow absorption double count.
- D. Add LabPBR porosity preservation + wetness use, and geometric-normal decal fix.
- E. Fix LOD upload barrier and duplicate skirt walls.
- F. Add a compact in-game F3 Caustica feature summary (done early as diagnostics).
