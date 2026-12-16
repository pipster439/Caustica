// Dedicated ReSTIR GI reservoir pass.
//
// Runs at reservoir resolution (half-res for Low/Medium, full-res for High/fullRes) immediately
// before indirect.rgen so every lane in every warp executes an active owner texel without idling
// 75% of threads or bloating indirect.rgen's register/continuation state. Primary hit geometry is
// reconstructed directly from Pass A's gDepth, gNormal, and pathQueue without re-tracing.
import world_common;
import world_core;
import bindings;
import math;
import medium;
import segment;
import sky;
import restir_gi;

[shader("raygeneration")]
void main() {
    worldPush = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    uint2 giCoord = DispatchRaysIndex().xy;
    uint2 giRes = DispatchRaysDimensions().xy;
    uint giIndex = giCoord.y * giRes.x + giCoord.x;
    uint frameTag = worldPush.frameIndex;

    RestirGiSettings settings = restirGiSettings();
    if (!settings.enabled || worldPush.maxBounces < 1u) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }

    uint renderW, renderH;
    gDepth.GetDimensions(renderW, renderH);
    uint2 pix = settings.fullRes ? giCoord : (giCoord * 2u);
    if (pix.x >= renderW || pix.y >= renderH) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }

    uint pixelIndex = pix.y * renderW + pix.x;
    PackedPathSegment packed = ConstPtr<PackedPathSegment>(pc.pathQueueAddr)[pixelIndex];
    if ((packed.pathFlags & PATH_FLAG_PRIMARY_OPAQUE_GI_ELIGIBLE) == 0u) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }

    bool cachedOpaque = (packed.pathFlags & PATH_FLAG_PRIMARY_OPAQUE_CACHED) != 0u;
    float3 primaryHit;
    if (cachedOpaque) {
        primaryHit = packed.ro;
    } else {
        float depth = gDepth[int2(pix)];
        if (!(depth > 1.0e-6)) {
            restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
            return;
        }
        float2 size = float2(renderW, renderH);
        float2 uv = (float2(pix) + 0.5) / size;
        float2 jndc = (uv + worldPush.jitter / size) * 2.0 - 1.0;
        float4 h = mul(worldPush.invViewProj, float4(jndc, depth, 1.0));
        if (!(abs(h.w) > 1.0e-8)) {
            restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
            return;
        }
        primaryHit = h.xyz / h.w + worldPush.camOffset;
    }
    if (!all(isfinite(primaryHit))) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }
    float3 rawN = gNormal[int2(pix)].xyz;
    float nLen2 = dot(rawN, rawN);
    if (!(nLen2 > 1.0e-10)) {
        restirGiStoreRecord(giIndex, restirGiEmptyRecord(frameTag));
        return;
    }
    float3 primaryNormal = rawN * rsqrt(nLen2);

    SkyState pathSky = skyState(worldPush);
    celestialLight = dominantCelestialLight(pathSky, transmittanceLut);
    celestialLight.illuminance = bt709ToAcesCg(celestialLight.illuminance);

    Medium primaryMedium;
    float coneWidth;
    float coneSpread;
    if (cachedOpaque) {
        primaryMedium = airMedium();
        float2 cone = unpackHalf2(packed.rayCone);
        coneWidth = max(cone.x, RAY_CONE_MIN_WIDTH);
        coneSpread = max(cone.y, RAY_CONE_MIN_SPREAD);
    } else {
        PathSegment seg = unpackPathSegment(packed);
        primaryMedium = seg.medium.current;
        coneWidth = seg.rayConeWidth;
        coneSpread = max(seg.rayConeSpread, RAY_CONE_MIN_SPREAD);
    }
    computeRestirGiOwner(primaryHit, primaryNormal, primaryMedium,
            coneWidth, coneSpread,
            pix, uint2(renderW, renderH), giRes, giCoord);
}
