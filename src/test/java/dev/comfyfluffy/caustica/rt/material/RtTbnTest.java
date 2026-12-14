package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtTbnTest {
    private static final float EPS = 1.0e-4f;
    private static final RtTbn.Vec3 P0 = new RtTbn.Vec3(0.0f, 0.0f, 0.0f);
    private static final RtTbn.Vec3 P1 = new RtTbn.Vec3(1.0f, 0.0f, 0.0f);
    private static final RtTbn.Vec3 P2 = new RtTbn.Vec3(0.0f, 1.0f, 0.0f);
    private static final RtTbn.Vec3 WINDING_NORMAL = new RtTbn.Vec3(0.0f, 0.0f, 1.0f);
    private static final float[] UV0 = {0.0f, 0.0f};
    private static final float[] UV1 = {1.0f, 0.0f};
    private static final float[] UV2 = {0.0f, 1.0f};

    @Test
    void labPbrGreenAboveHalfTiltsTowardImageUpAfterCanonicalVFlip() {
        // LabPBR/OpenGL green > 128 points toward +Y in image space (smaller V). Canonical pages
        // flip it into +V bitangent space, so applying it with B = +V tilts the world normal toward -V.
        float[] decoded = RtBlockMaterials.decodeNormal(argb(128, 200, 128, 255));
        assertEquals(0.5f, decoded[0], 0.005f);
        assertTrue(decoded[1] < 0.3f, "LabPBR green 200 must decode to canonical -Y");

        RtTbn.Perturbed result = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), decoded);
        assertTrue(Math.abs(result.normal().x()) < 0.02f);
        assertTrue(result.normal().y() < -0.5f, "green-up must tilt toward -V (image up)");
        assertTrue(result.normal().z() > 0.7f);
    }

    @Test
    void labPbrGreenBelowHalfTiltsTowardPositiveVAndRedFollowsU() {
        float[] greenDown = RtBlockMaterials.decodeNormal(argb(128, 55, 128, 255));
        RtTbn.Perturbed down = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), greenDown);
        assertTrue(down.normal().y() > 0.5f, "green-down must tilt toward +V (image down)");
        assertTrue(down.normal().z() > 0.7f);

        float[] redRight = RtBlockMaterials.decodeNormal(argb(200, 128, 128, 255));
        RtTbn.Perturbed right = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), redRight);
        assertTrue(right.normal().x() > 0.5f, "red-up must tilt toward +U");
        assertTrue(Math.abs(right.normal().y()) < 0.02f);

        float[] redLeft = RtBlockMaterials.decodeNormal(argb(55, 128, 128, 255));
        RtTbn.Perturbed left = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), redLeft);
        assertTrue(left.normal().x() < -0.5f, "red-down must tilt toward -U");
    }

    @Test
    void flatLabPbrNormalProducesUnperturbedGeometricNormal() {
        float[] flat = RtBlockMaterials.decodeNormal(argb(128, 128, 128, 255));
        RtTbn.Perturbed result = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), flat);
        assertEquals(0.0f, result.normal().x(), 0.01f);
        assertEquals(0.0f, result.normal().y(), 0.01f);
        assertEquals(1.0f, result.normal().z(), 0.01f);
    }

    @Test
    void twoSidedTbnParityNegatesPerturbedNormalForBackFaces() {
        float[][] texels = {
                RtBlockMaterials.decodeNormal(argb(200, 128, 128, 255)),
                RtBlockMaterials.decodeNormal(argb(128, 200, 128, 255)),
                RtBlockMaterials.decodeNormal(argb(200, 55, 128, 255)),
                RtBlockMaterials.decodeNormal(argb(128, 128, 128, 255))
        };
        RtTbn.Vec3 frontView = new RtTbn.Vec3(0.0f, 0.0f, 1.0f);
        RtTbn.Vec3 backView = new RtTbn.Vec3(0.0f, 0.0f, -1.0f);
        for (float[] texel : texels) {
            RtTbn.Perturbed front = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                    frontView, texel);
            RtTbn.Perturbed back = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                    backView, texel);
            assertEquals(-front.normal().x(), back.normal().x(), EPS);
            assertEquals(-front.normal().y(), back.normal().y(), EPS);
            assertEquals(-front.normal().z(), back.normal().z(), EPS);
            assertTrue(front.normal().dot(frontView) > 0.0f);
            assertTrue(back.normal().dot(backView) > 0.0f);
        }
    }

    @Test
    void mirroredUvWindingKeepsBitangentAlignedWithPositiveV() {
        // V runs toward -Y in world space for this triangle, so +V bitangent must point -Y.
        float[] uv0 = {0.0f, 0.0f};
        float[] uv1 = {1.0f, 0.0f};
        float[] uv2 = {0.0f, -1.0f};
        float[] greenUp = RtBlockMaterials.decodeNormal(argb(128, 200, 128, 255));
        RtTbn.Perturbed front = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, uv0, uv1, uv2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), greenUp);
        // Canonical green-up is negative Y; B follows +V = -Y, so -B tilts toward +Y.
        assertTrue(front.normal().y() > 0.5f, "mirrored UVs must keep green-up aligned with image up");
        assertTrue(front.normal().z() > 0.7f);

        RtTbn.Perturbed back = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, uv0, uv1, uv2,
                new RtTbn.Vec3(0.0f, 0.0f, -1.0f), greenUp);
        assertEquals(-front.normal().y(), back.normal().y(), EPS);
        assertEquals(-front.normal().z(), back.normal().z(), EPS);
    }

    @Test
    void grazingPerturbationIsClampedAboveTheHorizon() {
        float[] extremeTilt = RtBlockMaterials.decodeNormal(argb(0, 128, 128, 255));
        RtTbn.Vec3 grazingView = new RtTbn.Vec3(0.99f, 0.0f, 0.14f).normalize();
        RtTbn.Perturbed result = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                grazingView, extremeTilt);
        assertEquals(1.0f, result.normal().lengthSquared(), EPS);
        assertTrue(result.normal().dot(grazingView) > 0.0f,
                "horizon clamp must keep the perturbed normal in the viewer hemisphere");
    }

    @Test
    void decodesAoAndHeightChannels() {
        float[] decoded = RtBlockMaterials.decodeNormal(argb(128, 128, 102, 51));
        assertEquals(0.5f, decoded[0], 0.005f);
        assertEquals(0.5f, decoded[1], 0.005f);
        assertEquals(102.0f / 255.0f, decoded[2], EPS);
        assertEquals(51.0f / 255.0f, decoded[3], EPS);
        RtTbn.Perturbed result = RtTbn.perturb(WINDING_NORMAL, P0, P1, P2, UV0, UV1, UV2,
                new RtTbn.Vec3(0.0f, 0.0f, 1.0f), decoded);
        assertEquals(0.5f + 0.5f * (102.0f / 255.0f), result.ao(), EPS);
    }

    private static int argb(int r, int g, int b, int a) {
        return ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }
}
