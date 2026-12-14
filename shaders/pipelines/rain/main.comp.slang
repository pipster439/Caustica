// Post-RR rain composite. It runs at display resolution, reads the denoised scene, and uses the
// render-resolution reversed-Z depth and normal guides to reject streaks behind geometry and place
// splash rings on upward-facing surfaces. Rain is procedural: no TLAS geometry is added for drops.
import world_common;
import rain;
import rain_common;
import sky;
import bindings;

static const uint RAIN_FLAG_SKY_LUT = 1u << 31u;
static const uint DYNAMIC_LIGHT_ACTIVE = 1u;
static const float RAIN_HALF_MAX = 65504.0;
static const int RAIN_HEIGHTMAP_SIZE = 256;
static const int RAIN_HEIGHTMAP_HALF = 128;
static const int RAIN_HEIGHTMAP_SNAP = 16;
static const int RAIN_HEIGHTMAP_EMPTY = 0x7FFFFFFF;
static const int RAIN_STREAK_INTERIOR_SAMPLES = 7;
static const int RAIN_STATIC_LIGHT_SAMPLES = 4;
// The light grid stores emitter centres in the hierarchy's rebased space. WorldPush.lightRebase
// moves that hierarchy into the terrain rebase used by hit positions, so every static-light lookup
// must apply it before measuring distance. DynamicLight positions are already published in the
// terrain rebase and must not receive the offset a second time.
static const float RAIN_LIGHT_MIN_DISTANCE_SQ = 0.0625;
// The static and dynamic estimators return irradiance. A water filament scatters only a small part
// of that irradiance, so use the diffuse water albedo divided by pi instead of treating the drop as
// a white emitter. Ambient is a radiance term and uses the albedo without the pi denominator.
static const float RAIN_LIGHT_RESPONSE = 0.0127;
static const float RAIN_AMBIENT_RESPONSE = 0.22;
// Streaks overlap across bands and screen-space cells. Normalising their accumulated coverage and
// applying this single response keeps the final composite below the local scene radiance while still
// making the thin filaments readable.
static const float RAIN_STREAK_RESPONSE = 0.90;
static const float RAIN_SPLASH_RESPONSE = 0.20;
// A streak below a few pixels reads as noise instead of motion-blurred rain. The physical
// projection is preserved above this floor; only near-parallel view/velocity pairs are widened.
static const float RAIN_STREAK_MIN_PIXELS = 16.0;

float rainHash22Component(float2 p, float salt) {
    return rainHash21(p + float2(salt, salt * 1.61803398875));
}

float3 rainUnpackUnsignedFloat3(uint packed) {
    uint mantissaMaskR = 0x3Fu;
    uint mantissaMaskG = 0x3Fu;
    uint mantissaMaskB = 0x1Fu;
    uint exponentMask = 0x1Fu;
    float3 mantissa = float3(
            float(packed & mantissaMaskR),
            float((packed >> 11u) & mantissaMaskG),
            float((packed >> 22u) & mantissaMaskB));
    float3 exponent = float3(
            float((packed >> 6u) & exponentMask),
            float((packed >> 17u) & exponentMask),
            float((packed >> 27u) & exponentMask));
    float3 result;
    result.x = exponent.x == 0.0
            ? mantissa.x * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.x / 64.0) * exp2(exponent.x - 15.0);
    result.y = exponent.y == 0.0
            ? mantissa.y * exp2(float(1 - 15 - 6))
            : (1.0 + mantissa.y / 64.0) * exp2(exponent.y - 15.0);
    result.z = exponent.z == 0.0
            ? mantissa.z * exp2(float(1 - 15 - 5))
            : (1.0 + mantissa.z / 32.0) * exp2(exponent.z - 15.0);
    return result;
}

float3 rainLightHalfU(Light light) {
    return float3(unpackHalf2(light.halfUxy), unpackHalf2(light.halfUzVx).x);
}

float3 rainLightHalfV(Light light) {
    return float3(unpackHalf2(light.halfUzVx).y, unpackHalf2(light.halfVyz));
}

float3 rainLightRadiance(Light light) {
    return rainUnpackUnsignedFloat3(light.le);
}

float rainLightArea(Light light) {
    return 4.0 * length(cross(rainLightHalfU(light), rainLightHalfV(light)));
}

int3 rainLightSectionCoord(Light light) {
    return int3(int(light.section & 0x3FFu),
            int((light.section >> 10u) & 0x3FFu),
            int((light.section >> 20u) & 0x3FFu));
}

float rainRandom(float2 seed, float salt) {
    return rainHash22Component(seed, salt);
}

float3 rainStaticLightAt(float3 rebasedPosition, float3 viewDir, WorldPush push,
                         float randomSeed) {
    float3 result = float3(0.0);
    if (pc.lightBufAddr == 0 || pc.lightGridCellAddr == 0 || pc.lightGridSpanAddr == 0
            || pc.lightLocalAliasAddr == 0
            || push.lightCount == 0u || push.lightGridOrigin.w <= 0.0
            || push.lightGridDims.x <= 0 || push.lightGridDims.y <= 0 || push.lightGridDims.z <= 0) {
        return result;
    }

    int3 coord = int3(floor((rebasedPosition - push.lightGridOrigin.xyz) / push.lightGridOrigin.w));
    if (coord.x < 0 || coord.y < 0 || coord.z < 0
            || coord.x >= push.lightGridDims.x || coord.y >= push.lightGridDims.y
            || coord.z >= push.lightGridDims.z) {
        return result;
    }

    uint linear = (uint(coord.z) * uint(push.lightGridDims.y) + uint(coord.y))
            * uint(push.lightGridDims.x) + uint(coord.x);
    LightGridCell cell = ConstPtr<LightGridCell>(pc.lightGridCellAddr)[linear];
    if (cell.spanCount == 0u) {
        return result;
    }

    // The grid's span alias table selects a lit section by power and section distance. The
    // section-local alias table then selects a light by its emitted power. Reconstructing the same
    // proposal probability the path tracer uses turns each sample into an unbiased estimate of the
    // cell's total irradiance instead of an arbitrary early subset of the span array.
    ConstPtr<LightGridSpan> spans = ConstPtr<LightGridSpan>(pc.lightGridSpanAddr);
    ConstPtr<LightAlias> localAliases = ConstPtr<LightAlias>(pc.lightLocalAliasAddr);
    float3 sectionCoord = float3(coord);
    for (int sample = 0; sample < RAIN_STATIC_LIGHT_SAMPLES; ++sample) {
        float2 seed = float2(randomSeed, float(sample));
        uint column = min(uint(rainRandom(seed, 3.0) * float(cell.spanCount)),
                cell.spanCount - 1u);
        LightGridSpan span = spans[cell.spanOffset + column];
        bool aliasSpan = rainRandom(seed, 5.0) >= span.accept;
        uint firstLight = aliasSpan ? span.aliasFirstLight : span.firstLight;
        uint count = aliasSpan ? (span.packedLightCounts >> 16u)
                : (span.packedLightCounts & 0xFFFFu);
        if (count == 0u) {
            continue;
        }
        uint local = min(uint(rainRandom(seed, 7.0) * float(count)), count - 1u);
        LightAlias lightAlias = localAliases[firstLight + local];
        uint lightIndex = rainRandom(seed, 11.0) < lightAlias.accept
                ? firstLight + local : firstLight + lightAlias.aliasIndex;
        if (lightIndex >= push.lightCount) {
            continue;
        }
        Light light = ConstPtr<Light>(pc.lightBufAddr)[lightIndex];
        float3 le = rainLightRadiance(light);
        float luminanceValue = max(dot(le, ACESCG_LUMA), 1.0e-6);
        float area = rainLightArea(light);
        if (area <= 1.0e-5) {
            continue;
        }
        float3 crossUv = cross(rainLightHalfU(light), rainLightHalfV(light));
        float3 lightNormal = normalize(crossUv);
        if ((light.section & 0x40000000u) != 0u) {
            lightNormal = -lightNormal;
        }
        float3 toLight = light.pos + push.lightRebase.xyz - rebasedPosition;
        float distanceSquared = dot(toLight, toLight);
        if (distanceSquared <= 1.0e-6) {
            continue;
        }
        float3 wi = toLight * rsqrt(distanceSquared);
        float cosLight = saturate(dot(lightNormal, -wi));
        if (cosLight <= 0.0) {
            continue;
        }
        float3 delta = float3(rainLightSectionCoord(light)) - sectionCoord;
        float sectionDistanceSquared = max(1.0, dot(delta, delta));
        float proposalPdf = area * luminanceValue * cell.invWeightSum
                / sectionDistanceSquared;
        if (proposalPdf <= 1.0e-20) {
            continue;
        }
        float forward = 0.25 + 0.75 * saturate(dot(-wi, viewDir));
        float falloffDistanceSquared = max(distanceSquared, RAIN_LIGHT_MIN_DISTANCE_SQ);
        result += le * (area * cosLight * forward / falloffDistanceSquared)
                / proposalPdf;
    }
    return result * RAIN_LIGHT_RESPONSE / float(RAIN_STATIC_LIGHT_SAMPLES);
}

float3 rainDynamicLightAt(float3 rebasedPosition, float3 viewDir, WorldPush push) {
    float3 result = float3(0.0);
    uint count = min(push.dynamicLightState.x, push.dynamicLightState.y);
    if (pc.dynamicLightAddr == 0 || count == 0u) {
        return result;
    }
    count = min(count, 8u);
    for (uint index = 0u; index < count; ++index) {
        DynamicLight light = ConstPtr<DynamicLight>(pc.dynamicLightAddr)[index];
        if ((light.flags & DYNAMIC_LIGHT_ACTIVE) == 0u || !(light.radius > 0.0)) {
            continue;
        }
        float3 toLight = light.pos - rebasedPosition;
        float distanceSquared = dot(toLight, toLight);
        if (distanceSquared <= 1.0e-6) {
            continue;
        }
        float distance = sqrt(distanceSquared);
        if (distance >= light.radius) {
            continue;
        }
        float window = 1.0 - smoothstep(0.80, 1.0, distance / light.radius);
        float3 wi = toLight / distance;
        float falloffDistanceSquared = max(distanceSquared, RAIN_LIGHT_MIN_DISTANCE_SQ);
        float forward = 0.25 + 0.75 * saturate(dot(-wi, viewDir));
        result += light.intensity * (window * forward / falloffDistanceSquared)
                * RAIN_LIGHT_RESPONSE;
    }
    return result;
}

float3 rainSkyAmbient(float3 direction, SkyState state, WorldPush push) {
    float3 color;
    if ((pc.flags & RAIN_FLAG_SKY_LUT) != 0u) {
        color = skyViewRadiance(skyViewLut, direction, state);
    } else {
        float sunAbove = saturate(state.sunDir.y * 2.0 + 0.12);
        float moonAbove = saturate(state.moonDir.y * 2.0 + 0.12);
        color = float3(0.11, 0.16, 0.25) * state.sunIlluminance * 0.00012 * sunAbove;
        color += float3(0.012, 0.020, 0.035) * state.moonIlluminance * 0.02 * moonAbove;
    }
    color += state.airglowLuminance;
    color *= saturate(push.weatherStorm.y);
    // skyViewRadiance and the analytic fallback are linear BT.709; the rain composite adds into the
    // ACEScg scene, so this is the single color-space seam for rain ambient.
    return bt709ToAcesCg(max(color, float3(0.0)));
}

float3 rainLightAt(float3 cameraRelative, float3 viewDir, WorldPush push, SkyState sky,
                   float randomSeed) {
    float3 rebasedPosition = cameraRelative + push.camOffset;
    float3 ambient = rainSkyAmbient(float3(0.0, 1.0, 0.0), sky, push) * 0.65
            + rainSkyAmbient(viewDir, sky, push) * 0.35;
    return ambient * RAIN_AMBIENT_RESPONSE
            + rainStaticLightAt(rebasedPosition, viewDir, push, randomSeed)
            + rainDynamicLightAt(rebasedPosition, viewDir, push);
}

bool rainProject(WorldPush push, float3 cameraRelative, float2 displaySize,
                 out float2 screen) {
    float4 clip = mul(push.curViewProj, float4(cameraRelative, 1.0));
    if (clip.w <= 1.0e-6) {
        screen = float2(0.0);
        return false;
    }
    float2 ndc = clip.xy / clip.w;
    screen = (ndc * 0.5 + 0.5) * displaySize;
    return true;
}

float rainCapsuleDistance(float2 point, float2 a, float2 b) {
    float2 pa = point - a;
    float2 ba = b - a;
    float denominator = max(dot(ba, ba), 1.0e-6);
    float t = saturate(dot(pa, ba) / denominator);
    return length(pa - ba * t);
}

float rainCapsuleCoverage(float distance, float radius) {
    float aa = max(0.65, radius * 0.35);
    return 1.0 - smoothstep(radius - aa, radius + aa, distance);
}

bool rainHeightmapTop(float3 rebasedPosition, WorldPush push, out float topY) {
    if (pc.heightmapAddr == 0) {
        topY = 0.0;
        return false;
    }
    float2 center = floor(push.camOffset.xz / float(RAIN_HEIGHTMAP_SNAP))
            * float(RAIN_HEIGHTMAP_SNAP);
    int2 cell = int2(floor(rebasedPosition.xz)) - int2(center) + int2(RAIN_HEIGHTMAP_HALF);
    if (cell.x < 0 || cell.y < 0 || cell.x >= RAIN_HEIGHTMAP_SIZE || cell.y >= RAIN_HEIGHTMAP_SIZE) {
        topY = 0.0;
        return false;
    }
    int top = ConstPtr<int>(pc.heightmapAddr)[
            uint(cell.y) * uint(RAIN_HEIGHTMAP_SIZE) + uint(cell.x)];
    if (top == RAIN_HEIGHTMAP_EMPTY) {
        topY = 0.0;
        return false;
    }
    topY = float(top);
    return true;
}

// A falling streak is occluded while it is below the first open Y of its column. The small
// tolerance keeps a drop exactly at the top surface from disappearing before it reaches the roof.
bool rainColumnOpen(float3 rebasedPosition, RainState weather, WorldPush push) {
    float topY;
    if (!rainHeightmapTop(rebasedPosition, push, topY)) {
        return true;
    }
    return rebasedPosition.y + weather.occlusion.y >= topY - 0.02;
}

// Heightmap occlusion is a per-column step function, so checking only the streak endpoints can
// miss a roof lip crossed in the middle. Seven interior samples split the maximum 8-block streak
// into steps at most one block apart horizontally; every sample uses the same column-open rule as
// the endpoints.
bool rainStreakColumnOpen(float3 head, float3 tail, RainState weather, WorldPush push) {
    if (!rainColumnOpen(head, weather, push) || !rainColumnOpen(tail, weather, push)) {
        return false;
    }
    for (int sample = 1; sample <= RAIN_STREAK_INTERIOR_SAMPLES; ++sample) {
        float t = float(sample) / float(RAIN_STREAK_INTERIOR_SAMPLES + 1);
        float3 point = head + (tail - head) * t;
        if (!rainColumnOpen(point, weather, push)) {
            return false;
        }
    }
    return true;
}

// Splash rings sit on the hit surface. The height map is an integer column top, while slabs, snow
// layers, carpets, and other partial blocks can expose a surface up to 0.9 blocks below that integer
// top. A floor under a roof or slab is at least a full block below the column top and must stay dry.
// This tolerance keeps exposed partial-block tops wet without reopening low interiors.
bool rainSurfaceOpen(float3 rebasedPosition, RainState weather, WorldPush push) {
    float topY;
    if (!rainHeightmapTop(rebasedPosition, push, topY)) {
        return true;
    }
    return rebasedPosition.y + weather.occlusion.y >= topY - 0.9;
}

float rainSplashAt(RainState weather, float3 rebasedPosition, float3 surfaceNormal,
                   float time, float intensity, float wetness, float viewDistance) {
    if (surfaceNormal.y <= RAIN_PUDDLE_NORMAL_Y) {
        return 0.0;
    }
    float strength = clamp(weather.response.z, 0.0, 1.0) * clamp(intensity, 0.0, 1.0);
    if (strength <= 0.0) {
        return 0.0;
    }
    float radius = clamp(weather.limits.z, 0.05, 1.0);
    float cellSize = max(radius * 1.7, 0.35);
    float2 worldXz = rebasedPosition.xz + weather.occlusion.xz;
    float2 baseCell = floor(worldXz / cellSize);
    float rings = 0.0;
    for (int y = -1; y <= 1; ++y) {
        for (int x = -1; x <= 1; ++x) {
            float2 cell = baseCell + float2(float(x), float(y));
            float hash = rainHash21(cell + float2(4.7, 9.1));
            float2 center = (cell + float2(rainHash22Component(cell, 1.7),
                    rainHash22Component(cell, 7.3))) * cellSize;
            float age = frac(time * (0.75 + 0.45 * hash) + hash);
            float ringRadius = age * radius;
            float distance = length(worldXz - center);
            float width = 0.012 + 0.028 * (1.0 - age);
            float ring = exp(-pow((distance - ringRadius) / max(width, 0.004), 2.0));
            ring *= (1.0 - age) * rainSmoothstep(0.0, 0.06, age);
            rings += ring;
        }
    }
    float distanceFade = saturate(1.0 - viewDistance / max(weather.limits.y * 0.35, 8.0));
    return clamp(rings, 0.0, 2.0) * strength * distanceFade
            * (0.35 + 0.65 * clamp(wetness, 0.0, 1.0)) * saturate(surfaceNormal.y);
}

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 dispatchId : SV_DispatchThreadID) {
    uint outputWidth;
    uint outputHeight;
    rainOutput.GetDimensions(outputWidth, outputHeight);
    int2 pixel = int2(dispatchId.xy);
    if (pixel.x >= int(outputWidth) || pixel.y >= int(outputHeight)) {
        return;
    }

    float2 displaySize = float2(float(outputWidth), float(outputHeight));
    float2 uv = (float2(pixel) + 0.5) / displaySize;
    float4 scene = sceneImage.SampleLevel(uv, 0.0);
    rainOutput[pixel] = float4(max(scene.rgb, float3(0.0)), 1.0);
    if (pc.worldPushAddr == 0 || pc.renderWidth == 0u || pc.renderHeight == 0u) {
        return;
    }

    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    RainState weather = rainStateFromPush(ConstPtr<WorldPush>(pc.worldPushAddr));
    if (!rainStreakActive(weather)) {
        return;
    }

    float intensity = clamp(weather.params.x, 0.0, 1.0);
    float wetness = clamp(weather.params.y, 0.0, 1.0);
    float density = clamp(weather.limits.x, 0.0, 2.0);
    float coverage = saturate(intensity * density);
    if (coverage <= 0.0) {
        return;
    }

    float2 renderSize = float2(float(pc.renderWidth), float(pc.renderHeight));
    // Sample the nearest render texel. A half-texel offset would blend two depth/normal samples at
    // display-resolution edges and manufacture a surface between unrelated pixels.
    float2 guideTexel = clamp(floor(uv * renderSize), float2(0.0), renderSize - float2(1.0));
    float2 guideUv = (guideTexel + 0.5) / renderSize;
    float depth = depthImage.SampleLevel(guideUv, 0.0).r;
    float3 guideNormal = normalImage.SampleLevel(guideUv, 0.0).xyz;
    float normalLength = length(guideNormal);
    bool isSky = !(depth > 1.0e-6) || normalLength <= 1.0e-5;
    if (normalLength > 1.0e-5) {
        guideNormal /= normalLength;
    } else {
        guideNormal = float3(0.0, 1.0, 0.0);
    }

    float2 ndc = (uv + push.jitter / renderSize) * 2.0 - 1.0;
    float4 nearHomogeneous = mul(push.invViewProj, float4(ndc, 1.0, 1.0));
    float4 farHomogeneous = mul(push.invViewProj, float4(ndc, 0.0, 1.0));
    if (abs(nearHomogeneous.w) <= 1.0e-8 || abs(farHomogeneous.w) <= 1.0e-8) {
        return;
    }
    float3 eye = nearHomogeneous.xyz / nearHomogeneous.w;
    float3 farPoint = farHomogeneous.xyz / farHomogeneous.w;
    float3 rayDir = normalize(farPoint - eye);

    float4 centerNearHomogeneous = mul(push.invViewProj, float4(0.0, 0.0, 1.0, 1.0));
    float4 centerFarHomogeneous = mul(push.invViewProj, float4(0.0, 0.0, 0.0, 1.0));
    float3 forward = normalize(centerFarHomogeneous.xyz / centerFarHomogeneous.w
            - centerNearHomogeneous.xyz / centerNearHomogeneous.w);
    float3 sceneCameraRelative = float3(0.0);
    float sceneDistance = 1.0e6;
    if (!isSky) {
        float4 sceneHomogeneous = mul(push.invViewProj, float4(ndc, depth, 1.0));
        if (abs(sceneHomogeneous.w) <= 1.0e-8) {
            return;
        }
        sceneCameraRelative = sceneHomogeneous.xyz / sceneHomogeneous.w;
        sceneDistance = length(sceneCameraRelative - eye);
    }

    SkyState skyStateValue = skyState(push);
    float3 rainRadiance = float3(0.0);

    if (!isSky) {
        // Splash placement currently uses the normal-mapped guide normal. Deriving a geometric
        // normal from depth would require additional reconstruction taps and edge rejection; this
        // pass keeps the cheap guide normal and treats that as a known approximation.
        float splash = rainSplashAt(weather, sceneCameraRelative + push.camOffset, guideNormal,
                max(weather.params.w, 0.0), intensity, wetness, sceneDistance);
        if (splash > 0.0 && !rainSurfaceOpen(sceneCameraRelative + push.camOffset, weather, push)) {
            splash = 0.0;
        }
        if (splash > 0.0) {
            float3 splashLight = rainLightAt(sceneCameraRelative, rayDir, push, skyStateValue,
                    rainRandom(float2(pixel) + 0.5, 17.0));
            rainRadiance += splashLight * splash * RAIN_SPLASH_RESPONSE;
        }
    }

    float3 velocity = float3(weather.wind.x, -max(weather.wind.z, 4.0), weather.wind.y);
    float speed = max(length(velocity), 1.0e-3);
    float3 velocityDir = velocity / speed;
    float streakLength = clamp(weather.wind.w, 0.1, 8.0);
    float maxDistance = clamp(weather.limits.y, 8.0, 128.0);
    float time = max(weather.params.w, 0.0);
    float cellPixels = lerp(96.0, 38.0, saturate(coverage * 0.75));
    float2 cellSize = float2(cellPixels, cellPixels * 1.30);
    float2 pixelCenter = float2(pixel) + 0.5;
    float3 streakRadiance = float3(0.0);
    float streakCoverage = 0.0;

    for (int band = 0; band < 3; ++band) {
        float bandDistance;
        if (band == 0) {
            bandDistance = min(maxDistance * 0.16, 10.0);
        } else if (band == 1) {
            bandDistance = min(maxDistance * 0.42, 36.0);
        } else {
            bandDistance = maxDistance * 0.78;
        }
        bandDistance = max(bandDistance, 2.0);
        float denominator = max(dot(rayDir, forward), 0.18);
        float bandRayDistance = bandDistance / denominator;
        if (bandRayDistance > sceneDistance - 0.20) {
            continue;
        }
        float3 bandPoint = eye + rayDir * bandRayDistance;
        float3 tailPoint = bandPoint - velocityDir * streakLength;
        if (!rainStreakColumnOpen(bandPoint + push.camOffset, tailPoint + push.camOffset,
                weather, push)) {
            continue;
        }
        float2 headScreen;
        if (!rainProject(push, bandPoint, displaySize, headScreen)) {
            continue;
        }
        float2 tailScreen;
        if (!rainProject(push, tailPoint, displaySize, tailScreen)) {
            continue;
        }

        float2 screenDelta = headScreen - tailScreen;
        float screenLength = length(screenDelta);
        if (screenLength <= 1.0e-3) {
            screenDelta = float2(0.0, 1.0);
            screenLength = cellSize.y * 0.55;
        }
        float2 lineDir = screenDelta / max(screenLength, 1.0e-4);
        float streakPixels = clamp(screenLength, RAIN_STREAK_MIN_PIXELS, cellSize.y * 2.4);
        screenDelta = lineDir * streakPixels;
        float2 velocityPixelsPerSecond = screenDelta * (speed / max(streakLength, 0.1));
        float bandAttenuation = exp(-bandDistance / maxDistance * 1.25)
                * lerp(1.0, 0.58, float(band) * 0.5);
        float bandWidth = lerp(1.55, 0.65, bandDistance / maxDistance);
        float3 bandLight = rainLightAt(bandPoint, rayDir, push, skyStateValue,
                rainRandom(pixelCenter + float2(float(band) * 19.0, 0.0), 23.0));
        float2 worldScroll = (bandPoint.xz + push.camOffset.xz + weather.occlusion.xz) * 42.0;

        for (int offsetY = -1; offsetY <= 1; ++offsetY) {
            for (int offsetX = -1; offsetX <= 1; ++offsetX) {
                float2 cell = floor((pixelCenter + worldScroll) / cellSize)
                        + float2(float(offsetX), float(offsetY));
                float2 random = float2(
                        rainHash22Component(cell, float(band) * 13.0 + 1.0),
                        rainHash22Component(cell, float(band) * 17.0 + 5.0));
                float2 phase = frac(random + time * velocityPixelsPerSecond / cellSize);
                float2 center = (cell + phase) * cellSize - worldScroll;
                float edgeFade = smoothstep(0.0, 0.06, phase.y)
                        * (1.0 - smoothstep(0.94, 1.0, phase.y));
                edgeFade *= smoothstep(0.0, 0.04, phase.x)
                        * (1.0 - smoothstep(0.96, 1.0, phase.x));
                float2 a = center - lineDir * (streakPixels * 0.5);
                float2 b = center + lineDir * (streakPixels * 0.5);
                float lineDistance = rainCapsuleDistance(pixelCenter, a, b);
                float coveragePixels = rainCapsuleCoverage(lineDistance,
                        max(bandWidth * (0.75 + 0.50 * random.x), 0.45));
                float alpha = coveragePixels * edgeFade * bandAttenuation * intensity
                        * (0.45 + 0.55 * density) * (0.65 + 0.35 * random.y);
                if (!isSky && bandRayDistance > sceneDistance - 0.20) {
                    continue;
                }
                streakRadiance += bandLight * alpha;
                streakCoverage += alpha;
            }
        }
    }

    if (streakCoverage > 0.0) {
        float normalizedCoverage = 1.0 - exp(-streakCoverage * 1.25);
        rainRadiance += (streakRadiance / streakCoverage) * normalizedCoverage
                * RAIN_STREAK_RESPONSE;
    }

    float3 storedRain = rainRadiance * max(push.preExposure, 0.0);
    float3 finalColor = max(scene.rgb, float3(0.0)) + storedRain;
    rainOutput[pixel] = float4(clamp(finalColor, float3(0.0), float3(RAIN_HALF_MAX)), 1.0);
}
