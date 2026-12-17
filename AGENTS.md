# Repository guidance

- Keep planning documents and `todos.md` local-only. Do not add `docs/*PLAN*.md` or `todos.md` to Git.
- Comments and Javadocs must describe the current implementation and its active invariants only.
- Do not preserve implementation history, migration notes, completed phases, or superseded behavior in source comments. Git history owns that context.
- Do not reference internal plan steps, phase labels, milestone IDs, or numbered design-document sections from source comments.
- Prefer direct explanations of why the current code is required, especially API contracts, synchronization rules, units, and non-obvious constraints.
- When adding or changing config options, update both `en_us.json` and `zh_cn.json`; leave every other locale unchanged until release.
- Run incremental builds and tests during iteration (e.g., `.\gradlew.bat validateShaders` and targeted `.\gradlew.bat test --tests ...`); run the full test suite only when cross-cutting changes require it.
- Keep CPU/GPU static light-grid parameters (`RtLightGrid.NEIGHBOR_RADIUS` and cell-shell weighting) strictly synchronized across `RtLightGrid.java`, `shaders/pipelines/world/light_sampling.slang` (`proposalPdf`), `shaders/pipelines/rain/main.comp.slang` (`rainStaticLightAt`), and `RtLightGridTest` / `RtLightHierarchyTest`.
- Guard `Math.clamp(value, min, max)` on render-thread RT paths against inverted bounds during teleport/interpolation frames (derive both bounds from the same reference frame or order with `Math.min`/`Math.max`), because an uncaught `IllegalArgumentException` triggers silent fallback to vanilla rendering.
