# IDEAS

Out-of-scope ideas proposed by the read-only audit subagents (2026-12-15). The main acceptance
list is handled first; after it passes, the "Extra candidates" section was reviewed. The
follow-up pass completed the low-risk items below with per-feature commits and A/B evidence;
the round 2 pass completed half-resolution fog/god rays, the cloud transmittance map, the
Voxy-style 3D voxel LOD, rain system fixes, and ReSTIR DI stability fixes (see `REPORT.md`
section 9). Unchecked/partial items remain for later. Commit hashes refer to branch
`feat/aaa-visual-upgrade`.

Legend: `[x]` implemented and verified, `[~]` partially implemented or implemented with a noted
limitation, `[ ]` not implemented.

## Atmosphere / clouds / god rays

1. `[~]` Half-resolution volumetric fog/god-ray buffer with depth-aware bilateral upsampling instead of in-trace shadowed marching. (`2fb12bdf`; `fog.half-res.enabled` default false, `fog.half-res.quality` 0/1/2. Visual parity verified, but at the 640×360 Ultra Performance acceptance internal resolution it measured 97→86 FPS due to extra pass/barrier/upsample overhead, so it is left opt-in pending higher-internal-resolution measurements.)
2. `[x]` Per-frame 2D top-down cloud transmittance map for ground shadows, fog sun lighting and cloud ambient (replaces per-shading-point marcher jitter). (`a36f63fb`; `clouds.transmittance-map.enabled`, `clouds.transmittance-map.quality` 0/1/2, `clouds.fast-high`. Combined default map Low + fast-high raises heavy cloud High from 54→104 FPS; map-only still costs ~10 FPS at 640×360 and is a known hotspot.)
3. `[~]` Multiple-scattering LUT and stronger forward lobe (g≈0.85) for AAA cloud silver lining; optical-depth-based bottom/ambient occlusion and ground bounce. (Main cloud pass already has 3-lobe g=0.85 phase, multi-scatter approximation and vertical gradient; dedicated LUT/bounce not added.)
4. `[x]` Cloud type stratification via altitude-biome-weather envelope blending (cumulus / stratus / altocumulus / cirrus / cumulonimbus anvil towers), thunder-driven vertical towers. (`53c7a7e0`)
5. `[x]` Fix sky/cloud/fog motion vectors in `guides.slang` for wind advection and camera-translation parallax (removes DLSS-RR cloud/fog ghosting). (`e2cedee8`)
6. `[x]` Double-precision wrap of wind advection on CPU to avoid f32 quantization after long world time. (`41abaa71`; `weather.precision-wrap`)
7. `[x]` Analytic exponential fog tail beyond `fog.max-distance` and height-varying aerial-perspective colour. (`73e18f53`)
8. `[x]` Additive sun corona / Mie halo tied to disc solid angle (non-exploding) and solid-angle weighting of exposure/bloom. (`02fc2b82`)
9. `[x]` Lightning flashes driving transient cloud/fog/terrain light and puddle reflections. (`77c2f848`; `weather.lightning.*`)
10. `[~]` Volumetric rain sheets / mist that receive fog and cloud transmittance; lit cones around torches and dynamic lights. (Crisp rain streaks fade into volumetric rain fog and fog/shaft sun lighting samples the cloud transmittance map; dedicated torch light cones not added. `fa241279`, `a36f63fb`)

## Materials (LabPBR)

1. `[ ]` Dedicated linear + anisotropic sampler for material pages; keep nearest only for vanilla albedo if needed.
2. `[x]` Expand LabPBR green-channel/V convention fix validation and two-sided TBN parity tests. (`19055350`)
3. `[x]` Larger mip-safe page layout or per-sprite mip chain so normal/specular converge to 1×1 instead of stopping at 8×8. (`17710b33`; `materials.tail-mips`)
4. `[ ]` Build canonical pages at `max(albedo, _s, _n)` resolution with box-filtered resampling; consider BC5/BC7 storage.
5. `[x]` Preserve and use LabPBR porosity (reuse `surface1.a`) for rain absorption/SSS; add height-based parallax/POM. (Porosity `7490d7e2`; POM `ba51f30d`; `materials.parallax.*`)
6. `[~]` Make JSON roughness/metalness overrides authoritative via header mask bits; preserve emission on dielectrics and add dielectric emission term in raygen. (Dielectric interface emission `b979e36b`; `materials.dielectric-emission`)
7. `[x]` Roughness-aware glass/dielectric GGX response; resolve `water_still` material for water surfaces. (`eb1690ca`; `materials.dielectric-ggx`, `materials.water-pbr`)
8. `[ ]` Carry full material data into LOD terrain to remove flat-normal transition. (LOD side materials/emissive/slope normals landed separately.)
9. `[ ]` Ray-cone LOD in any-hit cutout; use geometric normal for block-breaking decals; apply AO separately from specular/emission. (Geometric-normal breaking overlay already present in baseline.)

## DLSS / ReSTIR / LOD

1. `[ ]` ReSTIR spatial pass at half resolution plus GI reservoirs (secondary bounce reuse) after DI temporal reuse lands.
2. `[x]` Presampled RIS candidate pool / tile coherence; clamp and expose `RIS_CANDIDATES` upper bound in UI. (`adff178b`; `lights.restir.tile-pool`, `lights.ris-candidates` 0..32)
3. `[x]` Move dynamic lights into the proposal distribution / alias grid instead of uniform 1-of-N selection. (`e31e96e4`; `lights.dynamic.quality` 0 Uniform / 1 Weighted / 2 Weighted RIS)
4. `[x]` LOD region/tile-level disk cache with versioned namespace (MC data version + seed) and larger byte-balanced cache; stop global epoch invalidating unrelated loads. (`559a66a9`; `terrain.lod.disk-cache.max-mib`)
5. `[~]` LOD geometry enrichment: seabed + water depth, tree/leaf/structure coarse columns, emissive/lava, side materials; LOD dynamic/emitter lighting. (Emissive/lava `c13df387`; side materials `9e941d48`; slope normals `e560c4cd`; multi-level 3D voxel octree LOD with averaged materials preserving canopies/cliffs/overhangs `888f6429`..`0623e9ee`; dynamic point-light NEE on LOD deliberately left off.)
6. `[x]` LOD seam stitching between differing strides and removal of duplicate coplanar full-height skirts. (`d4b89c21`, `1688c459`, `e186f65c`; neighbor-aware octree halo seams, atomic tile swaps and stride hysteresis `196305a0`)
7. `[~]` DLSS-FG present IDs + Reflex markers for generated presents; actual swapchain format for `NativeBackbufferFormat`; verify HDR+MFG. (Swapchain format/barrier/UI gating `404d24d4`; HDR display not available for verification.)
8. `[x]` Reset all FG probe/failure state in destroy; per-feature NGX parameter maps. (`ddefae0a`)
9. `[x]` ReSTIR DI stability pass: disocclusion candidate boost (16 on temporal validation failure), spatial normal dot > 0.9 and relative depth 0.008 with visibility reuse for high-contribution samples, lower temporal M-cap, default weighted RIS dynamic lights. (`5886747b`, `45094304`, `9a6b2ec4`; `lights.restir.disocclusion-boost`, `lights.restir.spatial-normal-threshold`, `lights.restir.spatial-depth-threshold`, `lights.restir.visibility-reuse`)

## Rain / snow / water / caustics

1. `[x]` Dedicated GPU snow particle pass (turbulent wind-gusted flakes, depth/bokeh, sparkle microflakes, snow accumulation on upward faces). (`5174e004`)
2. `[x]` Wetness on vertical faces, drip streaks, terrain-height/slope puddle pooling, snow-to-wet transition. (`c1b6cda9`; `weather.wetness-details.*`)
3. `[~]` Chromatic dispersion in water caustics and ray-cone/depth/roughness blur; extend caustics to RIS/dynamic/sky fill. (Chromatic caustics in `5174e004`; RIS/dynamic/sky fill not extended.)
4. `[x]` Underwater god rays / light shafts through the same wave field, refraction blur, depth-tinted fog. (`a4b1d7ce`; `fog.god-rays.underwater`)
5. `[~]` Rain drop population with size/depth motion blur, wind gust turbulence, splash crowns and secondary droplets. (Round 2: hash-jittered streak bands with distance fade, multi-ring concentric ripples/splashes with random lifetimes, terrain-only sky probe keeping wetness continuous under entities; size/depth motion blur and secondary droplets not added. `ae4be911`, `fa241279`, `f19bca4c`, `bdf2670c`)
6. `[x]` Per-hit sky-visibility probe for secondary-ray wetness (currently reuses primary guide depth). (`b5056d77`; `weather.wetness-secondary-probe`)
7. `[ ]` Temporal accumulation / display-res reprojection for post-DLSS rain streaks to remove shimmer. (Round 2 removed regular-grid moire with hash jitter and distance fade `fa241279`; temporal accumulation not added.)
8. `[x]` Wait-for-screenshot-callback harness fix (done as part of the acceptance harness) plus automated image metrics. (Harness in `b576bd4c`; metrics helper `audit_artifacts/aaa/tools/pair_stats.py`.)

## Extra candidates (after main list)

- `[x]` A. Sky/cloud/fog motion-vector parallax + wind displacement in `guides.slang` (removes RR ghosting/smear on clouds and fog). (`e2cedee8`)
- `[x]` B. Analytic fog tail beyond max distance / height-coloured aerial perspective (distant terrain fade). (`73e18f53`)
- `[x]` C. Fix rain guide/jitter mismatch and water-shadow absorption double count. (Water absorption single-source and guide jitter verified in `5174e004`.)
- `[x]` D. Add LabPBR porosity preservation + wetness use, and geometric-normal decal fix. (`7490d7e2`)
- `[x]` E. Fix LOD upload barrier and duplicate skirt walls. (Upload barrier verified correct; skirt removal `1688c459` / `e186f65c`.)
- `[x]` F. Add a compact in-game F3 Caustica feature summary. (`b576bd4c`)
