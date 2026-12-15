package dev.comfyfluffy.caustica.ngx;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NgxRuntimeTest {
    @TempDir
    Path tempDir;

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    private static String dlssdName() {
        return isWindows() ? "nvngx_dlssd.dll" : "libnvidia-ngx-dlssd.so.310.7.0";
    }

    private static String dlssgName() {
        return isWindows() ? "nvngx_dlssg.dll" : "libnvidia-ngx-dlssg.so.310.7.0";
    }

    @Test
    void removesAllCachedFeatureLibrariesWhenBundleHasNone() throws IOException {
        Path dlssd = Files.writeString(tempDir.resolve(dlssdName()), "dev-dlssd");
        Path dlssg = Files.writeString(tempDir.resolve(dlssgName()), "dev-dlssg");
        Path shim = Files.writeString(tempDir.resolve(isWindows() ? "ngxshim.dll" : "libngxshim.so"), "shim");
        Path other = Files.writeString(tempDir.resolve("notes.txt"), "keep");

        NgxRuntime.removeUnbundledFeatureLibraries(tempDir, Set.of());

        assertFalse(Files.exists(dlssd));
        assertFalse(Files.exists(dlssg));
        assertTrue(Files.exists(shim));
        assertTrue(Files.exists(other));
    }

    @Test
    void keepsBundledFeatureLibrariesAndRemovesStaleOnes() throws IOException {
        Path dlssd = Files.writeString(tempDir.resolve(dlssdName()), "rel-dlssd");
        Path dlssg = Files.writeString(tempDir.resolve(dlssgName()), "stale-dlssg");

        NgxRuntime.removeUnbundledFeatureLibraries(tempDir, Set.of(dlssd.getFileName().toString()));

        assertTrue(Files.exists(dlssd));
        assertFalse(Files.exists(dlssg));
    }

    @Test
    void keepsAllBundledFeatureLibraries() throws IOException {
        Path dlssd = Files.writeString(tempDir.resolve(dlssdName()), "rel-dlssd");
        Path dlssg = Files.writeString(tempDir.resolve(dlssgName()), "rel-dlssg");

        NgxRuntime.removeUnbundledFeatureLibraries(tempDir, Set.of(
                dlssd.getFileName().toString(), dlssg.getFileName().toString()));

        assertTrue(Files.exists(dlssd));
        assertTrue(Files.exists(dlssg));
    }
}
