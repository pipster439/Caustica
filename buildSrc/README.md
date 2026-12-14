# buildSrc Blueprint

## System Overview

`buildSrc` provides custom Gradle tasks used by the root project to generate Java sources from Slang shader reflection: descriptor binding constants (`RtBindings.java`) and typed Java shader data records (`dev.comfyfluffy.caustica.rt.gen`). It applies the `groovy` Gradle plugin and depends on `gradleApi()` and `localGroovy()` (`buildSrc/build.gradle`).

## Subdirectories & System Boundaries

- [src](./src/README.md): Source root containing the `dev.comfyfluffy.caustica.build` Groovy package with `GenerateRtBindings` and `GenerateShaderRecords`.

## Global Invariants

- `buildSrc/build.gradle` applies `plugins { id "groovy" }` and declares `implementation gradleApi()` and `implementation localGroovy()` with no external dependencies.
- Task classes and static/instance helper methods invoked from Groovy closures inside Gradle tasks must remain non-private to survive Gradle's decorated subclass dispatch (`GenerateRtBindings.groovy:61`, `GenerateShaderRecords.groovy:149`, `242-244`).
- Generated source files under `RtBindings.java` and `dev/comfyfluffy/caustica/rt/gen` are build outputs derived from Slang reflection and must not be hand-edited (`GenerateRtBindings.groovy:141`, `GenerateShaderRecords.groovy:159`).

## Global Side Effects

- Executing `GenerateRtBindings` and `GenerateShaderRecords` spawns external `slangc` (and `spirv-val` for shader records) processes, writes temporary `.spv`/`.json` reflection artifacts under each task's `temporaryDir`, and writes/clears task output directories under Gradle's build directory.
- `buildSrc/build` and `buildSrc/.gradle` are Gradle build outputs excluded from documentation and repository tracking (`.gitignore`).

## System Verification

- Run: `./gradlew test`
