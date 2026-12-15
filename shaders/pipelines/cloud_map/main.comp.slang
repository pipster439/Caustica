// Per-frame top-down cloud transmittance map.
//
// Each texel covers one point of the wrapped 4096-block cloud domain within WEATHER_CLOUD_MAP_RADIUS
// blocks of the camera. From the map reference height below the lowest enabled deck, the texel
// marches the low and high cloud decks toward the dominant celestial light using the same periodic
// density field as the world cloud march, and writes (low transmittance, high transmittance,
// combined low * high, 1). Terrain/fog cloud shadows and cloud lighting sample this map instead of
// repeating the light march per shading point.
import world_common;
import sky;
import weather;
import bindings;

[shader("compute")]
[numthreads(8, 8, 1)]
void main(uint3 tid : SV_DispatchThreadID) {
    uint width;
    uint height;
    cloudMapOut.GetDimensions(width, height);
    if (tid.x >= width || tid.y >= height) {
        return;
    }
    WorldPush push = ConstPtr<WorldPush>(pc.worldPushAddr)[0];
    int quality = weatherCloudMapQuality(push);
    if (quality < 0 || !weatherCloudsEnabled(push) || weatherCloudLightBudget(push) <= 0) {
        cloudMapOut[tid.xy] = float4(1.0, 1.0, 1.0, 1.0);
        return;
    }
    SkyState sky = skyState(push);
    if (sky.skyMode != SKY_MODE_EARTH) {
        cloudMapOut[tid.xy] = float4(1.0, 1.0, 1.0, 1.0);
        return;
    }
    CelestialLight light = dominantCelestialLight(sky, transmittanceLut);
    float3 lightDir = light.dir;
    if (lightDir.y <= 1.0e-3) {
        cloudMapOut[tid.xy] = float4(1.0, 1.0, 1.0, 1.0);
        return;
    }
    float2 uv = (float2(tid.xy) + 0.5) / float2(width, height);
    float2 delta = (uv - 0.5) * (2.0 * WEATHER_CLOUD_MAP_RADIUS);
    float2 domainXZ = weatherCloudMapCenterDomain(push) + delta;
    float3 refPoint = weatherCloudPointFromDomainXZ(domainXZ, weatherCloudMapReferenceY(push), push);
    float lowT = 1.0;
    if (weatherLowCloudsEnabled(push)) {
        WeatherCloudParams lowParams = weatherMakeCloudParams(push, false);
        lowT = weatherCloudMapDeckTransmittancePrepared(refPoint, lightDir, push, lowParams, false,
                quality);
    }
    float highT = 1.0;
    if (weatherHighCloudsEnabled(push)) {
        WeatherCloudParams highParams = weatherMakeCloudParams(push, true);
        highT = weatherCloudMapDeckTransmittancePrepared(refPoint, lightDir, push, highParams, true,
                quality);
    }
    cloudMapOut[tid.xy] = float4(lowT, highT, saturate(lowT * highT), 1.0);
}
