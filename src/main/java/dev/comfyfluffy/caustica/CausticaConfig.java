package dev.comfyfluffy.caustica;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.core.file.FileNotFoundAction;
import com.electronwill.nightconfig.toml.TomlFormat;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntUnaryOperator;
import java.util.function.UnaryOperator;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central mutable runtime configuration. Each setting resolves its value, in order of precedence, from a
 * {@code -Dcaustica.*} system property, then the {@code config/caustica.toml} file, then a hardcoded
 * default. The settings UI and any other code call the same {@code set(...)} methods, and {@link #save()}
 * writes the current values back to the TOML file.
 *
 * <p>The system property namespace ({@code caustica.rt.foo}) and the TOML layout are independent: the file
 * uses real nested tables (e.g. {@code [omm]} with a {@code subdivision} key) grouped for readability, while
 * the property namespace stays flat and dotted for convenient one-off {@code -D} overrides.
 */
public final class CausticaConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("Caustica");
    private static final List<RuntimeSetting<?>> SETTINGS = new CopyOnWriteArrayList<>();
    // CommentedConfig equality is content-based; weak references plus identity checks track snapshots safely.
    private static final List<WeakReference<CommentedConfig>> TYPE_ERRORS = new CopyOnWriteArrayList<>();

    private static final Path CONFIG_PATH = resolveConfigPath();
    private static final LoadedFile STARTUP_FILE = loadFile(CONFIG_PATH);
    private static final boolean CONFIG_EXISTED = STARTUP_FILE.existed();
    private static volatile boolean CONFIG_LOAD_FAILED = !STARTUP_FILE.loaded();
    private static volatile CommentedFileConfig FILE = STARTUP_FILE.config();

    private CausticaConfig() {
    }

    public static List<RuntimeSetting<?>> settings() {
        return List.copyOf(SETTINGS);
    }

    public static Path configPath() {
        return CONFIG_PATH;
    }

    /** Whether the active config file has not been loaded successfully. Automatic writes must not replace it. */
    public static boolean hasLoadFailure() {
        return CONFIG_LOAD_FAILED || hasTypeError(FILE);
    }

    public static void reloadFromSystemProperties() {
        for (RuntimeSetting<?> setting : SETTINGS) {
            setting.reloadFromSystemProperties();
        }
    }

    /**
     * Forces every settings holder to class-initialize so all settings are registered (and have applied
     * their file values). Call before {@link #save()} to write a complete file, and once at startup so the
     * file round-trips the full surface even for settings the renderer has not touched yet.
     */
    public static void ensureRegistered() {
        @SuppressWarnings("unused")
        Object[] touch = {
            Rt.ENABLED, Rt.Composite.SPP, Rt.Composite.MAX_BOUNCES, Rt.Terrain.ASYNC_DISPATCH_PER_PASS, Rt.Omm.ENABLED,
            Rt.Entities.ENABLED, Rt.Entities.GLOW_ENABLED, Rt.EntityTextures.MAX_TEXTURES, Rt.DlssRr.ENABLED, Rt.Fg.ENABLED,
            Rt.Reflex.ENABLED, Rt.Exposure.MODE, Rt.Tonemap.GAMMA, Rt.FrameStats.ENABLED,
            Rt.Screenshots.EXR_ENABLED, Rt.Hdr.ENABLED, Rt.Weather.MODE,
            Rt.Weather.REALISTIC_RAIN, Rt.Weather.RAIN_WETNESS, Rt.Weather.PRECISION_WRAP,
            Rt.Weather.LIGHTNING_ENABLED, Rt.Weather.LIGHTNING_STRENGTH, Rt.Weather.LIGHTNING_QUALITY,
            Rt.Weather.WETNESS_DETAILS_ENABLED, Rt.Weather.WETNESS_DETAILS_QUALITY,
            Rt.Weather.WETNESS_SECONDARY_PROBE,
            Rt.Weather.SNOW_ENABLED, Rt.Weather.PRECIPITATION_QUALITY,
            Rt.Weather.CAUSTICS_ENABLED, Rt.Weather.CAUSTIC_QUALITY,
            Rt.Weather.FOG_QUALITY, Rt.Weather.FOG_ANALYTIC_TAIL, Rt.Weather.FOG_OCCLUSION,
            Rt.Weather.CAVE_DUST_ENABLED, Rt.Weather.CAVE_DUST_DENSITY,
            Rt.Weather.FOG_HALF_RES_ENABLED, Rt.Weather.FOG_HALF_RES_QUALITY,
            Rt.Weather.LOCAL_LIGHT_CONES_ENABLED, Rt.Weather.LOCAL_LIGHT_CONES_STRENGTH,
            Rt.Weather.GODRAYS_ENABLED, Rt.Weather.GODRAY_QUALITY, Rt.Weather.GODRAY_STRENGTH,
            Rt.Weather.UNDERWATER_GODRAYS_ENABLED, Rt.Weather.SUPPRESS_VANILLA_PARTICLES,
            Rt.Weather.RAIN_STREAKS_ENABLED, Rt.Weather.RAIN_STREAK_DISTANCE, Rt.Weather.RAIN_STREAK_QUALITY,
            Rt.Weather.RAIN_RIPPLES_ENABLED, Rt.Weather.RAIN_RIPPLES_QUALITY,
            Rt.Weather.RAIN_ENTITY_SHELTER,
            Rt.Sky.SUN_SIZE, Rt.Sky.SUN_QUALITY, Rt.Sky.SUN_CORONA, Rt.Sky.DIMENSION_SKY_ENABLED,
            Rt.Weather.CLOUD_QUALITY, Rt.Weather.CLOUD_TYPE,
            Rt.Weather.CLOUD_SMOOTH_TRANSITIONS, Rt.Weather.CLOUD_TRANSITION_SECONDS,
            Rt.Weather.CLOUD_BLENDED_STYLE,
            Rt.Weather.CLOUD_TRANSMITTANCE_MAP_ENABLED, Rt.Weather.CLOUD_TRANSMITTANCE_MAP_QUALITY,
            Rt.Weather.CLOUD_FAST_HIGH,
            Rt.Terrain.LOD_ENABLED, Rt.Terrain.LOD_FULL_DETAIL_CHUNKS, Rt.Terrain.LOD_MAX_DISTANCE_CHUNKS,
            Rt.Terrain.LOD_DISK_CACHE, Rt.Terrain.LOD_DISK_CACHE_MAX_MIB,
            Rt.Terrain.LOD_QUALITY, Rt.Terrain.LOD_EMISSIVE, Rt.Terrain.LOD_SIDE_MATERIALS,
            Rt.Terrain.LOD_SLOPE_NORMALS, Rt.Terrain.LOD_OCTREE_ENABLED,
            Rt.Terrain.LOD_DYNAMIC_LIGHTS,
            Rt.Lights.RIS_CANDIDATES, Rt.Lights.DYNAMIC_LIGHTS, Rt.Lights.HELD_ITEM_LIGHTING,
            Rt.Lights.DYNAMIC_LIGHT_BRIGHTNESS,
            Rt.Lights.DYNAMIC_LIGHT_QUALITY,
            Rt.Lights.RESTIR_ENABLED, Rt.Lights.RESTIR_QUALITY, Rt.Lights.RESTIR_TILE_POOL,
            Rt.Lights.RESTIR_DISOCLUSION_BOOST,
            Rt.Lights.RESTIR_SPATIAL_NORMAL_THRESHOLD, Rt.Lights.RESTIR_SPATIAL_DEPTH_THRESHOLD,
            Rt.Lights.RESTIR_VISIBILITY_REUSE,
            Rt.Lights.RESTIR_GI_ENABLED, Rt.Lights.RESTIR_GI_QUALITY, Rt.Lights.RESTIR_GI_FULL_RES,
            Rt.Materials.TAIL_MIPS, Rt.Materials.PARALLAX_ENABLED,
            Rt.Materials.PARALLAX_QUALITY, Rt.Materials.PARALLAX_DEPTH,
            Rt.Materials.DIELECTRIC_EMISSION,
            Rt.Materials.DIELECTRIC_GGX, Rt.Materials.WATER_PBR,
            Rt.Materials.CONNECTED_TEXTURES_ENABLED, Rt.Materials.CONNECTED_TEXTURES_BLOCKS,
            Rt.World.WavingFoliage.ENABLED, Rt.World.WavingFoliage.RADIUS,
            Rt.World.WavingFoliage.STRENGTH, Rt.World.WavingFoliage.QUALITY,
            Rt.World.AmbientParticles.ENABLED, Rt.World.AmbientParticles.LEAVES,
            Rt.World.AmbientParticles.FIREFLIES, Rt.World.AmbientParticles.WATERFALLS,
            Rt.World.AmbientParticles.CAVE_DRIPS, Rt.World.AmbientParticles.DENSITY,
            Rt.World.AmbientParticles.RADIUS, Rt.World.AmbientParticles.QUALITY,
            Rt.Overlay.BLOCK_OUTLINE_ENABLED, Rt.Diagnostics.HEAVY_CRASH_DIAGNOSTICS,
            Ngx.PATH,
        };
    }

    /** Writes the default config only when the file was absent at startup and loaded successfully. */
    public static synchronized void saveIfMissing() {
        ensureRegistered();
        if (hasLoadFailure()) {
            LOGGER.error("Skipping default Caustica config write because {} could not be loaded; "
                    + "the config file was not written and live settings fall back to defaults "
                    + "or system properties",
                    CONFIG_PATH);
            return;
        }
        if (!CONFIG_EXISTED) {
            save();
        }
    }

    /** Serializes all registered settings to the TOML config file. */
    public static synchronized void save() {
        ensureRegistered();
        writeComments();
        for (RuntimeSetting<?> setting : SETTINGS) {
            setting.writeToFile(FILE);
        }
        FILE.save();
        clearTypeErrors(FILE);
        CONFIG_LOAD_FAILED = false;
    }

    /**
     * Re-reads {@code caustica.toml} and applies every setting using the same system-property
     * precedence as startup. A malformed or ill-typed file is rejected as a whole, leaving the live values intact.
     */
    public static synchronized boolean reload() {
        return reload(CONFIG_PATH);
    }

    /** Loads and stages a config snapshot from the given path; the public overload uses {@link #CONFIG_PATH}. */
    static synchronized boolean reload(Path path) {
        ensureRegistered();
        CommentedFileConfig loaded = createFileConfig(path);
        List<PendingSetting<?>> pending = new ArrayList<>(SETTINGS.size());
        try {
            loaded.load();
            for (RuntimeSetting<?> setting : SETTINGS) {
                pending.add(stage(setting, loaded));
            }
        } catch (Exception e) {
            closeQuietly(loaded);
            CONFIG_LOAD_FAILED = true;
            LOGGER.warn("Failed to reload Caustica config {}", path, e);
            return false;
        }
        if (hasTypeError(loaded)) {
            closeQuietly(loaded);
            CONFIG_LOAD_FAILED = true;
            LOGGER.error("Rejected Caustica config {} because it contains a value of the wrong TOML type; "
                    + "live values were left unchanged", path);
            return false;
        }

        CommentedFileConfig previous = FILE;
        FILE = loaded;
        for (PendingSetting<?> setting : pending) {
            setting.apply();
        }
        writeComments();
        CONFIG_LOAD_FAILED = false;
        closeQuietly(previous);
        clearTypeErrors(previous);
        LOGGER.info("Reloaded Caustica config from {}", path);
        return true;
    }

    private static void writeComments() {
        FILE.setComment("enabled",
                " Caustica ray-tracing settings. A matching -Dcaustica.* system property overrides a value here.");
        FILE.setComment("terrain",
                " Controls terrain loading. Higher limits can load terrain faster but use more CPU and GPU time.");
        FILE.setComment("frame-generation",
                " DLSS Frame Generation. Requires supported NVIDIA hardware and drivers.\n"
                        + " multi-frame-count sets generated frames per rendered frame (1 = 2x, 2 = 3x, ...).");
        FILE.setComment("reflex",
                " NVIDIA Reflex. Requires supported NVIDIA hardware and drivers.\n"
                        + " minimum-interval-us controls frame limiting; 0 disables the limit.");
        FILE.setComment("lights",
                " Controls direct lighting from glowing blocks such as torches, glowstone, and lava.\n"
                        + " Set ris-candidates to 0 to disable it. stats, dump, and dump-radius are debugging options.");
        FILE.setComment("tonemap",
                " Controls the final image. gamma: 1 is neutral; lower values brighten midtones.");
        FILE.setComment("exposure",
                " Controls automatic exposure. manual-ev sets exposure in manual mode and adjusts it in auto mode.\n"
                        + " adapt-darken and adapt-brighten control adjustment speed in seconds.\n"
                        + " sky-weight-cap and emissive-weight-cap limit how much bright areas affect exposure.");
        FILE.setComment("hdr",
                " HDR display output. Requires operating system and display support.\n"
                        + " ui-nits controls UI brightness; peak-nits must be 500, 1000, 2000, or 4000.");
        FILE.setComment("screenshots",
                " exr-enabled saves an ACEScg EXR beside the normal F2 PNG while ray tracing is active.");
        FILE.setComment("weather",
                " Visual weather driven by vanilla rain, a deterministic storm cycle, or manual values.\n"
                        + " Only the visual rain/thunder state is changed; this does not modify server weather.\n"
                        + " storm-light-strength and storm-sky-darkening control how strongly rain and thunder dim sunlight and the sky.");
        FILE.setComment("clouds",
                " Two volumetric cloud decks. Low clouds use the top-level coverage/density/altitude/thickness values;\n"
                        + " high clouds use the clouds.high table. Altitudes are above the dimension's sea level.\n"
                        + " steps and light-steps trade raymarch quality for GPU cost.");
        FILE.setComment("fog",
                " Height fog applied to the ray-traced image. base-altitude is above sea level.");
    }

    private static Path resolveConfigPath() {
        try {
            return FabricLoader.getInstance().getConfigDir().resolve("caustica.toml");
        } catch (Throwable t) {
            return Path.of("config", "caustica.toml");
        }
    }

    static LoadedFile loadFile(Path path) {
        boolean existed = Files.isRegularFile(path);
        CommentedFileConfig config = createFileConfig(path);
        try {
            config.load();
            return new LoadedFile(config, existed, true);
        } catch (Exception e) {
            LOGGER.error("Failed to read Caustica config {}; leaving it untouched and using defaults "
                    + "or system properties", path, e);
            closeQuietly(config);
            return new LoadedFile(emptyFileConfig(path), existed, false);
        }
    }

    private static CommentedFileConfig createFileConfig(Path path) {
        return CommentedFileConfig.builder(path, TomlFormat.instance())
                .onFileNotFound(FileNotFoundAction.CREATE_EMPTY)
                .preserveInsertionOrder()
                .sync()
                .build();
    }

    private static CommentedFileConfig emptyFileConfig(Path path) {
        return CommentedFileConfig.builder(path, TomlFormat.instance())
                .onFileNotFound(FileNotFoundAction.READ_NOTHING)
                .preserveInsertionOrder()
                .sync()
                .build();
    }

    private static void closeQuietly(CommentedFileConfig config) {
        try {
            config.close();
        } catch (Exception ignored) {
        }
    }

    private static <T> PendingSetting<T> stage(RuntimeSetting<T> setting, CommentedConfig config) {
        return new PendingSetting<>(setting, setting.resolveFrom(config));
    }

    private static Boolean fileBoolean(CommentedConfig config, String tomlPath) {
        return fileValue(config, tomlPath, Boolean.class, "a boolean");
    }

    private static Number fileNumber(CommentedConfig config, String tomlPath) {
        return fileValue(config, tomlPath, Number.class, "a number");
    }

    private static String fileString(CommentedConfig config, String tomlPath) {
        return fileValue(config, tomlPath, String.class, "a string");
    }

    private static List<String> fileStringList(CommentedConfig config, String tomlPath) {
        List<?> raw = fileValue(config, tomlPath, List.class, "a list of strings");
        if (raw == null) {
            return null;
        }
        List<String> out = new ArrayList<>(raw.size());
        for (Object element : raw) {
            if (!(element instanceof String text)) {
                markTypeError(config);
                LOGGER.error("Invalid Caustica config value at '{}': expected a list of strings, got {}; "
                                + "automatic writes are disabled for this config until it is fixed or explicitly saved",
                        tomlPath, element == null ? "null" : element.getClass().getSimpleName());
                return null;
            }
            out.add(text);
        }
        return out;
    }

    private static <T> T fileValue(CommentedConfig config, String tomlPath, Class<T> expectedType, String expectedName) {
        if (!config.contains(tomlPath)) {
            String parentPath = nonTableParent(config, tomlPath);
            if (parentPath != null) {
                if (!hasTypeError(config)) {
                    LOGGER.error("Invalid Caustica config structure at '{}': expected a table while reading '{}'; "
                                    + "automatic writes are disabled for this config until it is fixed or explicitly saved",
                            parentPath, tomlPath);
                }
                markTypeError(config);
            }
            return null;
        }
        Object value = config.get(tomlPath);
        if (expectedType.isInstance(value)) {
            return expectedType.cast(value);
        }
        markTypeError(config);
        LOGGER.error("Invalid Caustica config value at '{}': expected {}, got {}; automatic writes are disabled "
                        + "for this config until it is fixed or explicitly saved",
                tomlPath, expectedName, value == null ? "null" : value.getClass().getSimpleName());
        return null;
    }

    /** Returns the first parent path that is not a table, or {@code null} when every parent is a table. */
    private static String nonTableParent(CommentedConfig config, String tomlPath) {
        Config current = config;
        int start = 0;
        while (true) {
            int end = tomlPath.indexOf('.', start);
            if (end < 0) {
                return null;
            }
            String segment = tomlPath.substring(start, end);
            if (!current.contains(segment)) {
                return null;
            }
            Object value = current.get(segment);
            if (!(value instanceof Config next)) {
                return tomlPath.substring(0, end);
            }
            current = next;
            start = end + 1;
        }
    }

    static boolean hasTypeError(CommentedConfig config) {
        for (WeakReference<CommentedConfig> reference : TYPE_ERRORS) {
            CommentedConfig candidate = reference.get();
            if (candidate == config) {
                return true;
            }
            if (candidate == null) {
                TYPE_ERRORS.remove(reference);
            }
        }
        return false;
    }

    private static void markTypeError(CommentedConfig config) {
        if (!hasTypeError(config)) {
            TYPE_ERRORS.add(new WeakReference<>(config));
        }
    }

    private static void clearTypeErrors(CommentedConfig config) {
        TYPE_ERRORS.removeIf(reference -> {
            CommentedConfig candidate = reference.get();
            return candidate == null || candidate == config;
        });
    }

    /** Test isolation hook: clears in-memory load failures without reading or writing the config file. */
    static void resetLoadFailureForTests() {
        CONFIG_LOAD_FAILED = false;
        TYPE_ERRORS.clear();
    }

    public interface RuntimeSetting<T> {
        /** The {@code -Dcaustica.*} system property name that overrides this setting. */
        String key();

        /** The dotted path of this setting inside the nested {@code config/caustica.toml} tables. */
        String tomlPath();

        T defaultValue();

        T get();

        void set(T value);

        void reloadFromSystemProperties();

        /** Resolves a value from the given TOML snapshot without changing this setting. */
        T resolveFrom(CommentedConfig config);

        /** Commits a previously resolved value. */
        void applyResolved(T value);

        /** Writes this setting's current value into the given config at {@link #tomlPath()}. */
        void writeToFile(CommentedConfig config);
    }

    public static final class BooleanSetting implements RuntimeSetting<Boolean> {
        private final String key;
        private final String tomlPath;
        private final boolean defaultValue;
        private volatile boolean value;

        private BooleanSetting(String key, String tomlPath, boolean defaultValue) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = defaultValue;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Boolean defaultValue() {
            return defaultValue;
        }

        @Override
        public Boolean get() {
            return value;
        }

        public boolean value() {
            return value;
        }

        @Override
        public void set(Boolean value) {
            this.value = value != null ? value : defaultValue;
        }

        @Override
        public void reloadFromSystemProperties() {
            set(Boolean.parseBoolean(System.getProperty(key, Boolean.toString(defaultValue))));
        }

        @Override
        public Boolean resolveFrom(CommentedConfig config) {
            Boolean fromFile = fileBoolean(config, tomlPath);
            String prop = System.getProperty(key);
            if (prop != null) {
                return Boolean.parseBoolean(prop.trim());
            }
            return fromFile != null ? fromFile : defaultValue;
        }

        @Override
        public void applyResolved(Boolean value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private boolean resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    public static final class IntSetting implements RuntimeSetting<Integer> {
        private final String key;
        private final String tomlPath;
        private final int defaultValue;
        private final IntUnaryOperator sanitize;
        private volatile int value;

        private IntSetting(String key, String tomlPath, int defaultValue, IntUnaryOperator sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.applyAsInt(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Integer defaultValue() {
            return defaultValue;
        }

        @Override
        public Integer get() {
            return value;
        }

        public int value() {
            return value;
        }

        @Override
        public void set(Integer value) {
            this.value = sanitize.applyAsInt(value != null ? value : defaultValue);
        }

        @Override
        public void reloadFromSystemProperties() {
            String prop = System.getProperty(key);
            if (prop == null) {
                this.value = defaultValue;
                return;
            }
            try {
                this.value = sanitize.applyAsInt(Integer.parseInt(prop.trim()));
            } catch (NumberFormatException e) {
                this.value = defaultValue;
            }
        }

        @Override
        public Integer resolveFrom(CommentedConfig config) {
            Number fromFile = fileNumber(config, tomlPath);
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return sanitize.applyAsInt(Integer.parseInt(prop.trim()));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            return fromFile != null ? sanitize.applyAsInt(fromFile.intValue()) : defaultValue;
        }

        @Override
        public void applyResolved(Integer value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private int resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    public static final class FloatSetting implements RuntimeSetting<Float> {
        private final String key;
        private final String tomlPath;
        private final float defaultValue;
        // Maps a raw external number (system property, file, or the constructor's raw default) into the
        // stored value domain, e.g. degrees -> radians.
        private final DoubleUnaryOperator inputTransform;
        // Inverse of inputTransform: maps the stored value domain back to the raw external domain (e.g.
        // radians -> degrees) for writeToFile, so a value round-trips through the file unchanged instead
        // of having inputTransform re-applied to an already-transformed number on the next load.
        private final DoubleUnaryOperator outputTransform;
        // Idempotent guard on a value-domain number (clamp / finite check); safe to apply to any source.
        private final DoubleUnaryOperator valueClamp;
        private volatile float value;

        private FloatSetting(String key, String tomlPath, float rawDefault, DoubleUnaryOperator inputTransform,
                             DoubleUnaryOperator outputTransform, DoubleUnaryOperator valueClamp) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.inputTransform = inputTransform;
            this.outputTransform = outputTransform;
            this.valueClamp = valueClamp;
            this.defaultValue = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(rawDefault));
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public Float defaultValue() {
            return defaultValue;
        }

        @Override
        public Float get() {
            return value;
        }

        public float value() {
            return value;
        }

        @Override
        public void set(Float value) {
            if (value == null) {
                this.value = defaultValue;
            } else {
                this.value = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(value));
            }
        }

        @Override
        public void reloadFromSystemProperties() {
            String prop = System.getProperty(key);
            if (prop == null) {
                this.value = defaultValue;
                return;
            }
            try {
                this.value = (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(Double.parseDouble(prop.trim())));
            } catch (NumberFormatException e) {
                this.value = defaultValue;
            }
        }

        @Override
        public Float resolveFrom(CommentedConfig config) {
            Number fromFile = fileNumber(config, tomlPath);
            String prop = System.getProperty(key);
            if (prop != null) {
                try {
                    return (float) valueClamp.applyAsDouble(
                            inputTransform.applyAsDouble(Double.parseDouble(prop.trim())));
                } catch (NumberFormatException e) {
                    return defaultValue;
                }
            }
            if (fromFile == null) {
                return defaultValue;
            }
            return (float) valueClamp.applyAsDouble(inputTransform.applyAsDouble(fromFile.doubleValue()));
        }

        @Override
        public void applyResolved(Float value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            // Round-trip through Float.toString() so the file gets the shortest decimal that reproduces
            // this float (e.g. "0.6"), not outputTransform's raw double with float's binary noise spelled
            // out to 17 digits (e.g. 0.6000000487130328).
            float raw = (float) outputTransform.applyAsDouble(value);
            config.set(tomlPath, Double.parseDouble(Float.toString(raw)));
        }

        private float resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    public static final class StringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private final String defaultValue;
        private final UnaryOperator<String> sanitize;
        private volatile String value;

        private StringSetting(String key, String tomlPath, String defaultValue, UnaryOperator<String> sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.defaultValue = sanitize.apply(defaultValue);
            this.sanitize = sanitize;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return defaultValue;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = sanitize.apply(value != null ? value : defaultValue);
        }

        @Override
        public void reloadFromSystemProperties() {
            set(System.getProperty(key, defaultValue));
        }

        @Override
        public String resolveFrom(CommentedConfig config) {
            String fromFile = fileString(config, tomlPath);
            String prop = System.getProperty(key);
            if (prop != null) {
                return sanitize.apply(prop);
            }
            return sanitize.apply(fromFile != null ? fromFile : defaultValue);
        }

        @Override
        public void applyResolved(String value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, value);
        }

        private String resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    public static final class StringListSetting implements RuntimeSetting<List<String>> {
        private final String key;
        private final String tomlPath;
        private final List<String> defaultValue;
        private final UnaryOperator<List<String>> sanitize;
        private volatile List<String> value;

        private StringListSetting(String key, String tomlPath, List<String> defaultValue,
                                  UnaryOperator<List<String>> sanitize) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.sanitize = sanitize;
            this.defaultValue = sanitize.apply(defaultValue);
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public List<String> defaultValue() {
            return defaultValue;
        }

        @Override
        public List<String> get() {
            return value;
        }

        @Override
        public void set(List<String> value) {
            this.value = sanitize.apply(value != null ? value : defaultValue);
        }

        @Override
        public void reloadFromSystemProperties() {
            String prop = System.getProperty(key);
            set(prop != null ? splitPropertyList(prop) : defaultValue);
        }

        @Override
        public List<String> resolveFrom(CommentedConfig config) {
            List<String> fromFile = fileStringList(config, tomlPath);
            String prop = System.getProperty(key);
            if (prop != null) {
                return sanitize.apply(splitPropertyList(prop));
            }
            return sanitize.apply(fromFile != null ? fromFile : defaultValue);
        }

        @Override
        public void applyResolved(List<String> value) {
            this.value = sanitize.apply(value);
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            config.set(tomlPath, new ArrayList<>(value));
        }

        private List<String> resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    public static final class OptionalStringSetting implements RuntimeSetting<String> {
        private final String key;
        private final String tomlPath;
        private volatile String value;

        private OptionalStringSetting(String key, String tomlPath) {
            this.key = key;
            this.tomlPath = tomlPath;
            this.value = resolveInitial();
            SETTINGS.add(this);
        }

        @Override
        public String key() {
            return key;
        }

        @Override
        public String tomlPath() {
            return tomlPath;
        }

        @Override
        public String defaultValue() {
            return null;
        }

        @Override
        public String get() {
            return value;
        }

        @Override
        public void set(String value) {
            this.value = value;
        }

        @Override
        public void reloadFromSystemProperties() {
            this.value = System.getProperty(key);
        }

        @Override
        public String resolveFrom(CommentedConfig config) {
            String fromFile = fileString(config, tomlPath);
            String prop = System.getProperty(key);
            return prop != null ? prop : fromFile;
        }

        @Override
        public void applyResolved(String value) {
            this.value = value;
        }

        @Override
        public void writeToFile(CommentedConfig config) {
            if (value != null) {
                config.set(tomlPath, value);
            } else {
                config.remove(tomlPath);
            }
        }

        private String resolveInitial() {
            return resolveFrom(FILE);
        }
    }

    private record PendingSetting<T>(RuntimeSetting<T> setting, T value) {
        private void apply() {
            setting.applyResolved(value);
        }
    }

    record LoadedFile(CommentedFileConfig config, boolean existed, boolean loaded) {
    }

    public static final class Rt {
        public static final BooleanSetting ENABLED = bool("caustica.rt", "enabled", true);
        public static final IntSetting WORKER_THREADS =
                intAtLeast("caustica.rt.workerThreads", "worker-threads", defaultWorkerThreads(), 1);

        private Rt() {
        }

        public static final class Composite {
            public static final IntSetting DEBUG_VIEW = intValue("caustica.rt.debugView", "composite.debug-view", 0);
            public static final IntSetting SPP = intAtLeast("caustica.rt.spp", "composite.spp", 1, 1);
            public static final IntSetting MAX_BOUNCES =
                    clampedInt("caustica.rt.maxBounces", "composite.max-bounces", 4, 2, 8);
            public static final BooleanSetting WATER_WAVES =
                    bool("caustica.rt.waterWaves", "composite.water-waves", true);
            // Sun/moon angular radii and the noon south tilt moved into the versioned look package
            // (look.json "sky"): they shape the sky alongside the exposure curve, the LMT and the
            // photometric anchors that were already authored there, and splitting them across two
            // sources meant a package could not fully describe its own look.
            public static final FloatSetting JITTER_SIGN_X =
                    finiteFloat("caustica.rt.jitterSignX", "composite.jitter-sign-x", 1.0f);
            public static final FloatSetting JITTER_SIGN_Y =
                    finiteFloat("caustica.rt.jitterSignY", "composite.jitter-sign-y", -1.0f);

            private Composite() {
            }
        }

        public static final class Terrain {
            // External keys retain their historical "per-tick" names for config compatibility; terrain
            // streaming is render-pass driven and these Java names reflect the actual scheduling unit.
            public static final IntSetting ASYNC_DISPATCH_PER_PASS =
                    intAtLeast("caustica.rt.asyncDispatchPerTick", "terrain.async-dispatch-per-tick", 32, 0);
            public static final IntSetting COMPLETION_RESULTS_PER_PASS =
                    intAtLeast("caustica.rt.sectionResultsPerTick", "terrain.section-results-per-tick", 32, 0);
            public static final IntSetting MAX_INFLIGHT_SECTIONS =
                    intAtLeast("caustica.rt.maxInflightSections", "terrain.max-inflight-sections", 32, 0);
            public static final IntSetting SECTION_TABLE_INITIAL_CAPACITY =
                    intAtLeast("caustica.rt.sectionTableInitialCapacity", "terrain.section-table-initial-capacity", 512, 1);
            public static final IntSetting REBASE_DISTANCE_BLOCKS =
                    intAtLeast("caustica.rt.rebaseDistanceBlocks", "terrain.rebase-distance-blocks", 128, 0);
            public static final BooleanSetting BLAS_COMPACTION =
                    bool("caustica.rt.blasCompaction", "terrain.blas-compaction", true);
            public static final BooleanSetting LOD_ENABLED =
                    bool("caustica.rt.terrainLod", "terrain.lod.enabled", true);
            /** Full-detail radius in chunks; zero anchors it to the effective vanilla render distance. */
            public static final IntSetting LOD_FULL_DETAIL_CHUNKS =
                    clampedInt("caustica.rt.terrainLodFullDetailChunks",
                            "terrain.lod.full-detail-chunks", 0, 0, 256);
            public static final IntSetting LOD_MAX_DISTANCE_CHUNKS =
                    clampedInt("caustica.rt.terrainLodMaxDistanceChunks",
                            "terrain.lod.max-distance-chunks", 64, 16, 256);
            public static final BooleanSetting LOD_DISK_CACHE =
                    bool("caustica.rt.terrainLodDiskCache", "terrain.lod.disk-cache.enabled", true);
            /** On-disk LOD summary cache byte budget in MiB; file count is derived from this budget. */
            public static final IntSetting LOD_DISK_CACHE_MAX_MIB =
                    clampedInt("caustica.rt.terrainLodDiskCacheMaxMiB",
                            "terrain.lod.disk-cache.max-mib", 256, 8, 1024);
            /** 0 = Low (4/8/16 strides), 1 = Medium (2/4/8), 2 = High (2/4/8 with wider fine bands). */
            public static final IntSetting LOD_QUALITY =
                    clampedInt("caustica.rt.terrainLodQuality", "terrain.lod.quality", 1, 0, 2);
            /** Emit lava surfaces and albedo-colored emission from glowing blocks in far-terrain LOD tiles. */
            public static final BooleanSetting LOD_EMISSIVE =
                    bool("caustica.rt.terrainLodEmissive", "terrain.lod.emissive.enabled", true);
            /** Use each block's side-face texture average on LOD cliff walls instead of its top-face color. */
            public static final BooleanSetting LOD_SIDE_MATERIALS =
                    bool("caustica.rt.terrainLodSideMaterials", "terrain.lod.side-materials.enabled", true);
            /** Tilt LOD top-surface normals along the sampled terrain height gradient instead of flat up normals. */
            public static final BooleanSetting LOD_SLOPE_NORMALS =
                    bool("caustica.rt.terrainLodSlopeNormals", "terrain.lod.slope-normals.enabled", true);
            /** Build far-terrain tiles from the 3D voxel octree hierarchy; false uses the 2D column mesher. */
            public static final BooleanSetting LOD_OCTREE_ENABLED =
                    bool("caustica.rt.terrainLodOctree", "terrain.lod.octree.enabled", true);
            /** Light far-LOD tiles with the global dynamic point-light buffer. */
            public static final BooleanSetting LOD_DYNAMIC_LIGHTS =
                    bool("caustica.rt.terrainLodDynamicLights", "terrain.lod.dynamic-lights", true);
            public static final IntSetting LOD_BUILD_BUDGET_PER_PASS =
                    clampedInt("caustica.rt.terrainLodBuildBudget", "terrain.lod.build-budget-per-pass", 4, 0, 64);
            public static final IntSetting LOD_MAX_INFLIGHT =
                    clampedInt("caustica.rt.terrainLodMaxInflight", "terrain.lod.max-inflight", 8, 0, 64);

            private Terrain() {
            }
        }

        /**
         * Solar disc scale and additive corona. Total solar irradiance is conserved, so enlarging the
         * disc widens its solid angle and lowers per-pixel radiance instead of overexposing the frame.
         */
        public static final class Sky {
            /** Multiplier on the look package's solar angular radius (0.25x..8x). */
            public static final FloatSetting SUN_SIZE =
                    clampedFloat("caustica.rt.sky.sunSize", "sky.sun-size", 2.5f, 0.25f, 8.0f);
            /** 0 = Low (inner glow), 1 = Medium (inner + mid halo), 2 = High (inner + mid + wide halo). */
            public static final IntSetting SUN_QUALITY =
                    intChoice("caustica.rt.sky.sunQuality", "sky.sun-quality", 1, List.of(0, 1, 2));
            public static final FloatSetting SUN_CORONA =
                    clampedFloat("caustica.rt.sky.sunCorona", "sky.sun-corona", 0.65f, 0.0f, 2.5f);
            /** Render the dimension-specific Nether/End sky and weather overrides. */
            public static final BooleanSetting DIMENSION_SKY_ENABLED =
                    bool("caustica.rt.sky.dimensionSky", "sky.dimension-sky", true);

            private Sky() {
            }
        }

        /**
         * Visual weather, volumetric clouds, and height fog. Layer altitudes are relative to the
         * dimension's sea level; fog density and falloff are per block, and wind is in blocks per second.
         */
        public static final class Weather {
            public static final StringSetting MODE =
                    string("caustica.rt.weather.mode", "weather.mode", "vanilla", Weather::sanitizeMode);
            public static final FloatSetting MANUAL_RAIN =
                    clampedFloat("caustica.rt.weather.manualRain", "weather.manual-rain", 0.0f, 0.0f, 1.0f);
            public static final FloatSetting MANUAL_THUNDER =
                    clampedFloat("caustica.rt.weather.manualThunder", "weather.manual-thunder", 0.0f, 0.0f, 1.0f);
            public static final FloatSetting TRANSITION_SECONDS =
                    clampedFloat("caustica.rt.weather.transitionSeconds", "weather.transition-seconds",
                            2.0f, 0.0f, 30.0f);
            public static final FloatSetting STORM_LIGHT_STRENGTH =
                    clampedFloat("caustica.rt.weather.stormLightStrength", "weather.storm-light-strength",
                            0.85f, 0.0f, 1.0f);
            public static final FloatSetting STORM_SKY_DARKENING =
                    clampedFloat("caustica.rt.weather.stormSkyDarkening", "weather.storm-sky-darkening",
                            0.72f, 0.0f, 1.0f);
            public static final BooleanSetting REALISTIC_RAIN =
                    bool("caustica.rt.weather.realisticRain", "weather.realistic-rain", true);
            /** Fold wind advection and animation time in double precision on the CPU so long world times do not quantize clouds or rain. */
            public static final BooleanSetting PRECISION_WRAP =
                    bool("caustica.rt.weather.precisionWrap", "weather.precision-wrap", true);
            /** Transient lightning flashes during thunderstorms that light clouds, fog, terrain, rain, and puddles. */
            public static final BooleanSetting LIGHTNING_ENABLED =
                    bool("caustica.rt.weather.lightning.enabled", "weather.lightning.enabled", true);
            public static final FloatSetting LIGHTNING_STRENGTH =
                    clampedFloat("caustica.rt.weather.lightning.strength", "weather.lightning.strength",
                            1.0f, 0.0f, 2.0f);
            /** 0 = Low (ambient flash), 1 = Medium (shadowed flash shafts), 2 = High (shadowed shafts + stronger cloud fill). */
            public static final IntSetting LIGHTNING_QUALITY =
                    intChoice("caustica.rt.weather.lightning.quality", "weather.lightning.quality", 1,
                            List.of(0, 1, 2));
            public static final BooleanSetting RAIN_WETNESS =
                    bool("caustica.rt.weather.rainWetness", "weather.rain-wetness", true);
            /** Vertical face wetness streaks, terrain-height/slope puddle pooling, and snow-to-wet slush transition. */
            public static final BooleanSetting WETNESS_DETAILS_ENABLED =
                    bool("caustica.rt.weather.wetnessDetails.enabled",
                            "weather.wetness-details.enabled", true);
            /** 0 = Low (vertical streaks), 1 = Medium (+ slope/height puddle pooling & snow-to-wet), 2 = High (+ extra detail). */
            public static final IntSetting WETNESS_DETAILS_QUALITY =
                    intChoice("caustica.rt.weather.wetnessDetails.quality",
                            "weather.wetness-details.quality", 1, List.of(0, 1, 2));
            /** Probe sky visibility per hit on secondary rays instead of reusing the primary guide exposure. */
            public static final BooleanSetting WETNESS_SECONDARY_PROBE =
                    bool("caustica.rt.weather.wetnessSecondaryProbe",
                            "weather.wetness-secondary-probe", true);
            public static final FloatSetting RAIN_DENSITY =
                    clampedFloat("caustica.rt.weather.rainDensity", "weather.rain-density", 1.0f, 0.0f, 2.0f);
            public static final FloatSetting RAIN_SPEED =
                    clampedFloat("caustica.rt.weather.rainSpeed", "weather.rain-speed", 18.0f, 4.0f, 64.0f);
            public static final FloatSetting RAIN_STREAK_LENGTH =
                    clampedFloat("caustica.rt.weather.rainStreakLength",
                            "weather.rain-streak-length", 1.5f, 0.1f, 8.0f);
            public static final FloatSetting RAIN_SPLASH_STRENGTH =
                    clampedFloat("caustica.rt.weather.rainSplashStrength",
                            "weather.rain-splash-strength", 0.5f, 0.0f, 1.0f);
            public static final FloatSetting RAIN_SPLASH_RADIUS =
                    clampedFloat("caustica.rt.weather.rainSplashRadius",
                            "weather.rain-splash-radius", 0.35f, 0.05f, 1.0f);
            public static final FloatSetting RAIN_MAX_DISTANCE =
                    clampedFloat("caustica.rt.weather.rainMaxDistance",
                            "weather.rain-max-distance", 64.0f, 8.0f, 128.0f);
            public static final FloatSetting WETNESS_STRENGTH =
                    clampedFloat("caustica.rt.weather.wetnessStrength",
                            "weather.wetness-strength", 0.8f, 0.0f, 1.0f);
            public static final FloatSetting WETNESS_ROUGHNESS =
                    clampedFloat("caustica.rt.weather.wetnessRoughness",
                            "weather.wetness-roughness", 0.35f, 0.05f, 1.0f);
            public static final FloatSetting WETNESS_BUILD_SECONDS =
                    clampedFloat("caustica.rt.weather.wetnessBuildSeconds",
                            "weather.wetness-build-seconds", 3.0f, 0.0f, 60.0f);
            public static final FloatSetting WETNESS_DRY_SECONDS =
                    clampedFloat("caustica.rt.weather.wetnessDrySeconds",
                            "weather.wetness-dry-seconds", 90.0f, 1.0f, 600.0f);
            public static final FloatSetting PUDDLE_COVERAGE =
                    clampedFloat("caustica.rt.weather.puddleCoverage",
                            "weather.puddle-coverage", 0.35f, 0.0f, 1.0f);
            public static final FloatSetting PUDDLE_RIPPLE_STRENGTH =
                    clampedFloat("caustica.rt.weather.puddleRippleStrength",
                            "weather.puddle-ripple-strength", 0.5f, 0.0f, 1.0f);
            public static final BooleanSetting SNOW_ENABLED =
                    bool("caustica.rt.weather.snowEnabled", "weather.snow.enabled", true);
            /** 0 = Low, 1 = Medium, 2 = High: precipitation particle density, detail, and glint samples. */
            public static final IntSetting PRECIPITATION_QUALITY =
                    intChoice("caustica.rt.weather.precipitationQuality",
                            "weather.precipitation.quality", 1, List.of(0, 1, 2));
            public static final BooleanSetting CAUSTICS_ENABLED =
                    bool("caustica.rt.weather.causticsEnabled", "weather.caustics.enabled", true);
            /** 0 = Low (neutral), 1 = Medium (RGB dispersion), 2 = High (four spectral samples). */
            public static final IntSetting CAUSTIC_QUALITY =
                    intChoice("caustica.rt.weather.causticQuality",
                            "weather.caustics.quality", 1, List.of(0, 1, 2));

            public static final BooleanSetting CLOUDS_ENABLED =
                    bool("caustica.rt.weather.clouds.enabled", "clouds.enabled", true);
            public static final FloatSetting CLOUD_COVERAGE =
                    clampedFloat("caustica.rt.weather.cloudCoverage", "clouds.coverage", 0.45f, 0.0f, 1.0f);
            public static final FloatSetting CLOUD_DENSITY =
                    clampedFloat("caustica.rt.weather.cloudDensity", "clouds.density", 0.55f, 0.0f, 1.0f);
            public static final IntSetting CLOUD_BASE_ALTITUDE =
                    clampedInt("caustica.rt.weather.cloudBaseAltitude", "clouds.base-altitude", 128, 0, 1024);
            public static final FloatSetting CLOUD_THICKNESS =
                    clampedFloat("caustica.rt.weather.cloudThickness", "clouds.thickness", 64.0f, 16.0f, 256.0f);
            public static final FloatSetting CLOUD_DETAIL =
                    clampedFloat("caustica.rt.weather.cloudDetail", "clouds.detail", 1.0f, 0.25f, 4.0f);
            /** 0 = Low, 1 = Medium, 2 = High quality tiers scaling cloud march and light march budgets. */
            public static final IntSetting CLOUD_QUALITY =
                    intChoice("caustica.rt.weather.cloudQuality", "clouds.quality", 1, List.of(0, 1, 2));
            /** 0 = Auto, 1 = Cumulus, 2 = Stratus/Overcast, 3 = Cumulonimbus/Storm. */
            public static final IntSetting CLOUD_TYPE =
                    intChoice("caustica.rt.weather.cloudType", "clouds.type", 0, List.of(0, 1, 2, 3));
            /** Ease cloud coverage, density, and cloud type weights toward their targets over time. */
            public static final BooleanSetting CLOUD_SMOOTH_TRANSITIONS =
                    bool("caustica.rt.weather.cloudSmoothTransitions", "clouds.smooth-transitions", true);
            /** Seconds spent easing cloud coverage, density, and cloud type weights. */
            public static final FloatSetting CLOUD_TRANSITION_SECONDS =
                    clampedFloat("caustica.rt.weather.cloudTransitionSeconds", "clouds.transition-seconds",
                            20.0f, 0.0f, 120.0f);
            /** Blend cloud shape profiles continuously from the transition weights instead of switching discretely. */
            public static final BooleanSetting CLOUD_BLENDED_STYLE =
                    bool("caustica.rt.weather.cloudBlendedStyle", "clouds.blended-style", true);
            public static final IntSetting CLOUD_STEPS =
                    clampedInt("caustica.rt.weather.cloudSteps", "clouds.steps", 24, 8, 64);
            public static final IntSetting CLOUD_LIGHT_STEPS =
                    clampedInt("caustica.rt.weather.cloudLightSteps", "clouds.light-steps", 4, 0, 16);
            public static final FloatSetting WIND_SPEED =
                    clampedFloat("caustica.rt.weather.windSpeed", "clouds.wind-speed", 10.0f, 0.0f, 64.0f);
            public static final FloatSetting WIND_DIRECTION =
                    clampedFloat("caustica.rt.weather.windDirection", "clouds.wind-direction",
                            45.0f, 0.0f, 360.0f);
            public static final FloatSetting CLOUD_SHADOW_STRENGTH =
                    clampedFloat("caustica.rt.weather.cloudShadowStrength", "clouds.shadow-strength",
                            0.65f, 0.0f, 1.0f);
            public static final BooleanSetting HIGH_CLOUDS_ENABLED =
                    bool("caustica.rt.weather.highClouds.enabled", "clouds.high.enabled", true);
            public static final FloatSetting HIGH_CLOUD_COVERAGE =
                    clampedFloat("caustica.rt.weather.highCloudCoverage", "clouds.high.coverage",
                            0.28f, 0.0f, 1.0f);
            public static final FloatSetting HIGH_CLOUD_DENSITY =
                    clampedFloat("caustica.rt.weather.highCloudDensity", "clouds.high.density",
                            0.32f, 0.0f, 1.0f);
            public static final IntSetting HIGH_CLOUD_BASE_ALTITUDE =
                    clampedInt("caustica.rt.weather.highCloudBaseAltitude", "clouds.high.base-altitude",
                            320, 0, 1024);
            public static final FloatSetting HIGH_CLOUD_THICKNESS =
                    clampedFloat("caustica.rt.weather.highCloudThickness", "clouds.high.thickness",
                            56.0f, 8.0f, 128.0f);
            public static final FloatSetting HIGH_CLOUD_DETAIL =
                    clampedFloat("caustica.rt.weather.highCloudDetail", "clouds.high.detail",
                            1.7f, 0.25f, 4.0f);
            /** Per-frame 2D top-down cloud transmittance map for terrain shadows, fog sun lighting, and cloud lighting. */
            public static final BooleanSetting CLOUD_TRANSMITTANCE_MAP_ENABLED =
                    bool("caustica.rt.weather.cloudTransmittanceMapEnabled",
                            "clouds.transmittance-map.enabled", true);
            /** 0 = Low (128x128, 4 light steps), 1 = Medium (256x256, 8), 2 = High (256x256, 12). */
            public static final IntSetting CLOUD_TRANSMITTANCE_MAP_QUALITY =
                    intChoice("caustica.rt.weather.cloudTransmittanceMapQuality",
                            "clouds.transmittance-map.quality", 0, List.of(0, 1, 2));
            /** High-tier cloud lighting optimization: map-assisted shadowing, reduced light steps, and 2-octave detail noise. */
            public static final BooleanSetting CLOUD_FAST_HIGH =
                    bool("caustica.rt.weather.cloudFastHigh", "clouds.fast-high", true);

            public static final BooleanSetting FOG_ENABLED =
                    bool("caustica.rt.weather.fog.enabled", "fog.enabled", true);
            public static final FloatSetting FOG_DENSITY =
                    clampedFloat("caustica.rt.weather.fogDensity", "fog.density", 0.0012f, 0.0f, 0.1f);
            public static final IntSetting FOG_BASE_ALTITUDE =
                    clampedInt("caustica.rt.weather.fogBaseAltitude", "fog.base-altitude", 0, -256, 2048);
            public static final FloatSetting FOG_FALLOFF =
                    clampedFloat("caustica.rt.weather.fogFalloff", "fog.falloff", 0.012f, 0.0f, 0.1f);
            public static final FloatSetting FOG_MAX_DISTANCE =
                    clampedFloat("caustica.rt.weather.fogMaxDistance", "fog.max-distance", 512.0f, 32.0f, 2048.0f);
            /** Analytic exponential fog tail past {@code fog.max-distance}; tail samples follow fog quality. */
            public static final BooleanSetting FOG_ANALYTIC_TAIL =
                    bool("caustica.rt.weather.fogAnalyticTail", "fog.analytic-tail", true);
            /** 0 = Low (4 steps), 1 = Medium (8 steps), 2 = High (12 jittered steps). */
            public static final IntSetting FOG_QUALITY =
                    intChoice("caustica.rt.weather.fogQuality", "fog.quality", 1, List.of(0, 1, 2));
            /** How strongly a solid roof/cave ceiling suppresses the outdoor surface fog layer. */
            public static final FloatSetting FOG_OCCLUSION =
                    clampedFloat("caustica.rt.weather.fogOcclusion", "fog.occlusion", 1.0f, 0.0f, 1.0f);
            public static final BooleanSetting CAVE_DUST_ENABLED =
                    bool("caustica.rt.weather.caveDust.enabled", "fog.cave-dust.enabled", true);
            public static final FloatSetting CAVE_DUST_DENSITY =
                    clampedFloat("caustica.rt.weather.caveDust.density", "fog.cave-dust.density",
                            0.012f, 0.0f, 0.1f);
            public static final BooleanSetting GODRAYS_ENABLED =
                    bool("caustica.rt.weather.godRays.enabled", "fog.god-rays.enabled", true);
            /** 0 = Low (2 shadow samples), 1 = Medium (4), 2 = High (8). */
            public static final IntSetting GODRAY_QUALITY =
                    intChoice("caustica.rt.weather.godRays.quality", "fog.god-rays.quality", 1,
                            List.of(0, 1, 2));
            public static final FloatSetting GODRAY_STRENGTH =
                    clampedFloat("caustica.rt.weather.godRays.strength", "fog.god-rays.strength",
                            1.0f, 0.0f, 2.0f);
            /** Underwater wave-refracted shafts, wave refraction blur, and depth-tinted water fill. */
            public static final BooleanSetting UNDERWATER_GODRAYS_ENABLED =
                    bool("caustica.rt.weather.underwaterGodRays", "fog.god-rays.underwater", true);
            /** Suppress vanilla rain columns and water-drop/splash particles while the RT precipitation path is active. */
            public static final BooleanSetting SUPPRESS_VANILLA_PARTICLES =
                    bool("caustica.rt.weather.suppressVanillaParticles", "weather.suppress-vanilla-particles", true);
            /** Render crisp screen-space rain streaks; snow particles and surface wetness are unaffected. */
            public static final BooleanSetting RAIN_STREAKS_ENABLED =
                    bool("caustica.rt.weather.rainStreaks.enabled", "weather.rain-streaks.enabled", true);
            /** Distance in blocks over which crisp rain streaks fade smoothly to zero; distant rain is carried by volumetric fog. */
            public static final FloatSetting RAIN_STREAK_DISTANCE =
                    clampedFloat("caustica.rt.weather.rainStreakDistance", "weather.rain-streak-distance",
                            28.0f, 16.0f, 48.0f);
            /** 0 = Low, 1 = Medium, 2 = High: streak band count, cell density, and jitter detail. */
            public static final IntSetting RAIN_STREAK_QUALITY =
                    intChoice("caustica.rt.weather.rainStreaks.quality", "weather.rain-streaks.quality", 1,
                            List.of(0, 1, 2));
            /** Multi-ring raindrop ripple normals on wet surfaces and puddles, plus splash highlights. */
            public static final BooleanSetting RAIN_RIPPLES_ENABLED =
                    bool("caustica.rt.weather.rainRipples.enabled", "weather.rain-ripples.enabled", true);
            /** 0 = Low (2 rings), 1 = Medium (3 rings + fine splash), 2 = High (4 rings + extra fine detail). */
            public static final IntSetting RAIN_RIPPLES_QUALITY =
                    intChoice("caustica.rt.weather.rainRipples.quality", "weather.rain-ripples.quality", 1,
                            List.of(0, 1, 2));
            /** Let entities block the upward rain sky-visibility probe; disabled keeps wetness, puddles, and ripples continuous beneath mobs and the player. */
            public static final BooleanSetting RAIN_ENTITY_SHELTER =
                    bool("caustica.rt.weather.rainEntityShelter", "weather.rain-entity-shelter", false);
            /** Half-resolution camera-segment fog and god-ray buffer with depth- and normal-aware bilateral upsampling. */
            public static final BooleanSetting FOG_HALF_RES_ENABLED =
                    bool("caustica.rt.weather.fogHalfResEnabled", "fog.half-res.enabled", true);
            /** 0 = Low (reduced sample tier, 2x2 bilateral), 1 = Medium (configured samples, 2x2), 2 = High (+ 3x3 bilateral). */
            public static final IntSetting FOG_HALF_RES_QUALITY =
                    intChoice("caustica.rt.weather.fogHalfResQuality", "fog.half-res.quality", 1,
                            List.of(0, 1, 2));
            /** Local point and area lights scatter volumetric halos and cones through fog, cave dust, and rain. */
            public static final BooleanSetting LOCAL_LIGHT_CONES_ENABLED =
                    bool("caustica.rt.weather.localLightConesEnabled", "fog.local-light-cones.enabled", true);
            /** Scattering multiplier for local light cones; zero disables their contribution. */
            public static final FloatSetting LOCAL_LIGHT_CONES_STRENGTH =
                    clampedFloat("caustica.rt.weather.localLightConesStrength", "fog.local-light-cones.strength",
                            1.0f, 0.0f, 4.0f);

            private Weather() {
            }

            private static String sanitizeMode(String value) {
                if ("off".equalsIgnoreCase(value)) {
                    return "off";
                }
                if ("dynamic".equalsIgnoreCase(value)) {
                    return "dynamic";
                }
                if ("manual".equalsIgnoreCase(value)) {
                    return "manual";
                }
                return "vanilla";
            }
        }

        /** Ambient world detail controls. */
        public static final class World {
            /**
             * Wind-driven vertex displacement for nearby leaves, grass, flowers, vines, and crops.
             * Only sections within the configured radius around the player are refit; displacement
             * fades smoothly to rest at the radius edge.
             */
            public static final class WavingFoliage {
                public static final BooleanSetting ENABLED =
                        bool("caustica.rt.world.wavingFoliage.enabled", "world.waving-foliage.enabled", true);
                /** Radius in blocks around the camera where foliage waves; displacement fades to rest at the edge. */
                public static final IntSetting RADIUS =
                        clampedInt("caustica.rt.world.wavingFoliage.radius", "world.waving-foliage.radius",
                                28, 8, 64);
                /** Displacement amplitude multiplier. */
                public static final FloatSetting STRENGTH =
                        clampedFloat("caustica.rt.world.wavingFoliage.strength", "world.waving-foliage.strength",
                                1.0f, 0.0f, 3.0f);
                /** 0 = Low (one wave layer), 1 = Medium (two layers), 2 = High (three layers + fine flutter). */
                public static final IntSetting QUALITY =
                        intChoice("caustica.rt.world.wavingFoliage.quality", "world.waving-foliage.quality",
                                1, List.of(0, 1, 2));

                private WavingFoliage() {
                }
            }

            /**
             * Ambient block-driven micro-ecology: drifting tree leaves, night wetland fireflies that
             * also feed the dynamic point-light pool, waterfall mist and cave drip ripples.
             */
            public static final class AmbientParticles {
                public static final BooleanSetting ENABLED =
                        bool("caustica.rt.world.ambientParticles.enabled",
                                "world.ambient-particles.enabled", true);
                /** Falling leaves shed by tree canopies, coloured by tree species. */
                public static final BooleanSetting LEAVES =
                        bool("caustica.rt.world.ambientParticles.leaves",
                                "world.ambient-particles.leaves", true);
                /** Night wetland fireflies rendered as emissive billboards and dynamic point lights. */
                public static final BooleanSetting FIREFLIES =
                        bool("caustica.rt.world.ambientParticles.fireflies",
                                "world.ambient-particles.fireflies", true);
                /** Waterfall base mist: volumetric scatter sources plus soft rising spray billboards. */
                public static final BooleanSetting WATERFALLS =
                        bool("caustica.rt.world.ambientParticles.waterfalls",
                                "world.ambient-particles.waterfalls", true);
                /** Cave ceiling drips and the concentric water ripples they excite. */
                public static final BooleanSetting CAVE_DRIPS =
                        bool("caustica.rt.world.ambientParticles.caveDrips",
                                "world.ambient-particles.cave-drips", true);
                /** Uniform spawn-density multiplier for all ambient particle families. */
                public static final FloatSetting DENSITY =
                        clampedFloat("caustica.rt.world.ambientParticles.density",
                                "world.ambient-particles.density", 1.0f, 0.0f, 2.0f);
                /** Scan and visibility radius in blocks around the camera. */
                public static final IntSetting RADIUS =
                        clampedInt("caustica.rt.world.ambientParticles.radius",
                                "world.ambient-particles.radius", 32, 16, 64);
                /** 0 = Low (sparse scan/particles), 1 = Medium, 2 = High (+ denser scan and extra flutter). */
                public static final IntSetting QUALITY =
                        intChoice("caustica.rt.world.ambientParticles.quality",
                                "world.ambient-particles.quality", 1, List.of(0, 1, 2));

                private AmbientParticles() {
                }
            }

            private World() {
            }
        }

        /** LabPBR canonical material page and surface response controls. */
        public static final class Materials {
            /**
             * Per-sprite tail mip atlas for normal/specular/roughness beyond the main page's mip-safe
             * depth so distant sprites converge to 1x1 instead of stopping at a coarse mip.
             */
            public static final BooleanSetting TAIL_MIPS =
                    bool("caustica.rt.materials.tailMips", "materials.tail-mips", true);
            /** Height-based parallax occlusion mapping for LabPBR normal-map alpha height fields. */
            public static final BooleanSetting PARALLAX_ENABLED =
                    bool("caustica.rt.materials.parallax.enabled", "materials.parallax.enabled", true);
            /** 0 = Low (4 steps), 1 = Medium (8 steps), 2 = High (16 steps). */
            public static final IntSetting PARALLAX_QUALITY =
                    intChoice("caustica.rt.materials.parallax.quality", "materials.parallax.quality",
                            1, List.of(0, 1, 2));
            /** Parallax depth as a fraction of a block face (local UV units). */
            public static final FloatSetting PARALLAX_DEPTH =
                    clampedFloat("caustica.rt.materials.parallax.depth", "materials.parallax.depth",
                            0.05f, 0.0f, 0.25f);
            /** Shade LabPBR/heuristic emission authored on dielectrics (glass, ice, water) at the interface. */
            public static final BooleanSetting DIELECTRIC_EMISSION =
                    bool("caustica.rt.materials.dielectricEmission", "materials.dielectric-emission", true);
            /**
             * Roughness-aware GGX microfacet reflection/refraction for glass, ice, and water instead of
             * an always-mirror dielectric interface. Uses the material's linear roughness (LabPBR specular
             * red or JSON roughness override).
             */
            public static final BooleanSetting DIELECTRIC_GGX =
                    bool("caustica.rt.materials.dielectricGgx", "materials.dielectric-ggx", true);
            /**
             * Resolve the block/water_still LabPBR material page (specular roughness/emission and normal
             * map) onto the fluid water material instead of using the neutral water profile fallback.
             */
            public static final BooleanSetting WATER_PBR =
                    bool("caustica.rt.materials.waterPbr", "materials.water-pbr", true);
            /**
             * Connected-texture edge UV cropping: removes the per-block frame texels on edges shared
             * with the same block so glass walls, bookshelves, and glowing blocks read as one surface.
             */
            public static final BooleanSetting CONNECTED_TEXTURES_ENABLED =
                    bool("caustica.rt.materials.connectedTextures.enabled",
                            "materials.connected-textures.enabled", true);
            /**
             * Block-id patterns eligible for connected edge UV cropping. A pattern without a
             * namespace matches the block path; '*' prefix/suffix wildcards are supported.
             */
            public static final StringListSetting CONNECTED_TEXTURES_BLOCKS =
                    stringList("caustica.rt.materials.connectedTextures.blocks",
                            "materials.connected-textures.blocks",
                            List.of("minecraft:glass", "*_glass", "minecraft:bookshelf",
                                    "minecraft:sea_lantern", "minecraft:redstone_lamp",
                                    "minecraft:glowstone", "minecraft:shroomlight",
                                    "minecraft:copper_bulb", "*_froglight"));

            private Materials() {
            }
        }

        /** RIS block-emitter lights. {@code ris-candidates = 0} disables everything. */
        public static final class Lights {
            /** Upper bound mirrors {@code RtRisPool.POOL_SIZE}: the tile candidate pool holds 32 entries. */
            public static final IntSetting RIS_CANDIDATES =
                    clampedInt("caustica.rt.risCandidates", "lights.ris-candidates", 8, 0, 32);
            /** Temporal + spatial reservoir reuse for primary-hit emitter direct lighting. */
            public static final BooleanSetting RESTIR_ENABLED =
                    bool("caustica.rt.restir.enabled", "lights.restir.enabled", true);
            /** 0 = Low (4 taps), 1 = Medium (8 taps, radius 1), 2 = High (8 taps, radius 2). */
            public static final IntSetting RESTIR_QUALITY =
                    intChoice("caustica.rt.restir.quality", "lights.restir.quality", 1, List.of(0, 1, 2));
            /** Presample a shared candidate pool per screen tile instead of per-pixel grid walks. */
            public static final BooleanSetting RESTIR_TILE_POOL =
                    bool("caustica.rt.restir.tilePool", "lights.restir.tile-pool", true);
            /** Temporarily raise initial RIS candidates when temporal reprojection validation fails. */
            public static final BooleanSetting RESTIR_DISOCLUSION_BOOST =
                    bool("caustica.rt.restir.disocclusionBoost", "lights.restir.disocclusion-boost", true);
            /** Minimum receiver normal dot product required for spatial reservoir reuse. */
            public static final FloatSetting RESTIR_SPATIAL_NORMAL_THRESHOLD =
                    clampedFloat("caustica.rt.restir.spatialNormalThreshold",
                            "lights.restir.spatial-normal-threshold", 0.9f, 0.5f, 1.0f);
            /** Relative depth tolerance used by spatial reservoir reuse. */
            public static final FloatSetting RESTIR_SPATIAL_DEPTH_THRESHOLD =
                    clampedFloat("caustica.rt.restir.spatialDepthThreshold",
                            "lights.restir.spatial-depth-threshold", 0.008f, 0.001f, 0.1f);
            /** Trace a visibility ray for high-contribution reused samples before merging them. */
            public static final BooleanSetting RESTIR_VISIBILITY_REUSE =
                    bool("caustica.rt.restir.visibilityReuse", "lights.restir.visibility-reuse", true);
            /** Spatiotemporal resampling of the first diffuse indirect bounce (ReSTIR GI). */
            public static final BooleanSetting RESTIR_GI_ENABLED =
                    bool("caustica.rt.restir.gi.enabled", "lights.restir.gi.enabled", true);
            /**
             * 0 = Low (half-res, 1 candidate, 4 taps), 1 = Medium (half-res, 2 candidates, 8 taps),
             * 2 = High (full-res, 2 candidates, 8 taps radius 2).
             */
            public static final IntSetting RESTIR_GI_QUALITY =
                    intChoice("caustica.rt.restir.gi.quality", "lights.restir.gi.quality",
                            1, List.of(0, 1, 2));
            /** Force full-resolution ReSTIR GI reservoirs even on the Low and Medium quality tiers. */
            public static final BooleanSetting RESTIR_GI_FULL_RES =
                    bool("caustica.rt.restir.gi.fullRes", "lights.restir.gi.full-res", false);
            public static final BooleanSetting DYNAMIC_LIGHTS =
                    bool("caustica.rt.dynamicLights", "lights.dynamic.enabled", true);
            /** Light the screen-fixed first-person held item from its emission and nearby dynamic lights. */
            public static final BooleanSetting HELD_ITEM_LIGHTING =
                    bool("caustica.rt.heldItemLighting", "lights.held-item.enabled", true);
            /**
             * 0 = Uniform 1-of-N selection, 1 = intensity/range-weighted Vose alias proposal (one
             * sample), 2 = weighted alias RIS over four candidates with one shadow ray on the winner.
             * Defaults to 2 (Weighted RIS) to reduce moving-light noise and flicker.
             */
            public static final IntSetting DYNAMIC_LIGHT_QUALITY =
                    intChoice("caustica.rt.dynamicLightQuality", "lights.dynamic.quality", 2,
                            List.of(0, 1, 2));
            public static final FloatSetting DYNAMIC_LIGHT_BRIGHTNESS =
                    clampedFloat("caustica.rt.dynamicLightBrightness",
                            "lights.dynamic.brightness", 1.0f, 0.0f, 4.0f);
            public static final IntSetting DYNAMIC_LIGHT_MAX_COUNT =
                    clampedInt("caustica.rt.dynamicLightMaxCount",
                            "lights.dynamic.max-lights", 64, 0, 256);
            public static final FloatSetting DYNAMIC_LIGHT_RANGE_MULTIPLIER =
                    clampedFloat("caustica.rt.dynamicLightRangeMultiplier",
                            "lights.dynamic.range-multiplier", 1.0f, 0.25f, 4.0f);
            public static final BooleanSetting DYNAMIC_LIGHT_UNDERWATER_EXTINGUISH =
                    bool("caustica.rt.dynamicLightUnderwaterExtinguish",
                            "lights.dynamic.underwater-extinguish", true);
            public static final FloatSetting MIN_FILL_RATIO =
                    finiteFloat("caustica.rt.lightMinFillRatio", "lights.min-fill-ratio", 0.25f);
            public static final BooleanSetting STATS = bool("caustica.rt.lightStats", "lights.stats", false);
            public static final BooleanSetting DUMP = bool("caustica.rt.lightDump", "lights.dump", false);
            public static final IntSetting DUMP_RADIUS =
                    intAtLeast("caustica.rt.lightDumpRadius", "lights.dump-radius", 12, 1);

            private Lights() {
            }
        }

        public static final class Omm {
            public static final BooleanSetting ENABLED = bool("caustica.rt.omm", "omm.enabled", true);
            public static final IntSetting SUBDIVISION =
                    clampedInt("caustica.rt.ommSubdivision", "omm.subdivision", 4, 0, 6);
            public static final BooleanSetting STATS = bool("caustica.rt.ommStats", "omm.stats", false);

            private Omm() {
            }
        }

        public static final class Entities {
            public static final BooleanSetting ENABLED = bool("caustica.rt.entities", "entities.enabled", true);
            public static final BooleanSetting PARTICLES_ENABLED =
                    bool("caustica.rt.particles", "particles.enabled", true);
            public static final BooleanSetting GLOW_ENABLED =
                    bool("caustica.rt.glow", "entities.glow.enabled", true);
            public static final BooleanSetting NAME_TAGS_ENABLED =
                    bool("caustica.rt.nameTags", "entities.name-tags.enabled", true);
            /** Debug-only: render each model submission twice and require bitwise-identical CPU captures. */
            public static final BooleanSetting CAPTURE_PARITY =
                    bool("caustica.rt.entityCaptureParity", "entities.debug.capture-parity", false);
            public static final IntSetting MAX_ORDINARY_ENTITIES =
                    intAtLeast("caustica.rt.maxOrdinaryEntities", "entities.max-ordinary-entities", 1024, 0);
            public static final IntSetting MAX_BLOCK_ENTITIES =
                    intAtLeast("caustica.rt.maxBlockEntities", "entities.block-entities.max-entities", 1024, 0);
            public static final IntSetting MAX_PARTICLES =
                    intAtLeast("caustica.rt.maxParticles", "particles.max-particles", 1024, 0);
            public static final IntSetting BE_VIEW_CHUNKS =
                    intAtLeast("caustica.rt.beViewChunks", "entities.block-entities.view-chunks", 8, 0);
            public static final IntSetting BE_BUILDS_PER_FRAME =
                    intAtLeast("caustica.rt.beBuildsPerFrame", "entities.block-entities.builds-per-frame", 64, 0);
            public static final BooleanSetting REFIT_ENABLED =
                    bool("caustica.rt.entityRefit", "entities.refit.enabled", true);

            private Entities() {
            }

            public static int maxEntities() {
                return Math.addExact(Math.addExact(
                        MAX_ORDINARY_ENTITIES.value(), MAX_BLOCK_ENTITIES.value()), MAX_PARTICLES.value());
            }

            public static int entityListCapacity() {
                return Math.max(16, maxEntities());
            }

            public static int entityMapCapacity() {
                // Fastutil expected-size constructors apply their own load-factor headroom.
                return Math.max(16, MAX_ORDINARY_ENTITIES.value());
            }
        }

        public static final class EntityTextures {
            public static final IntSetting MAX_TEXTURES =
                    intAtLeast("caustica.rt.maxEntityTextures", "entities.textures.max-textures", 256, 1);
            public static final BooleanSetting PBR = bool("caustica.rt.entityPbr", "entities.textures.pbr", true);

            private EntityTextures() {
            }
        }

        public static final class Overlay {
            public static final BooleanSetting BLOCK_OUTLINE_ENABLED =
                    bool("caustica.rt.blockOutline", "overlay.block-outline.enabled", true);

            private Overlay() {
            }
        }

        public static final class DlssRr {
            public static final BooleanSetting ENABLED = bool("caustica.rt.dlssRr", "dlss-rr.enabled", true);
            public static final IntSetting PRESET = intValue("caustica.rt.dlssRr.preset", "dlss-rr.preset", 0);

            // NVSDK_NGX_PerfQuality_Value. Per NVIDIA's DLSS-RR programming guide, Ray Reconstruction only
            // supports Performance(0), Balanced(1), Quality(2), Ultra-Performance(3), and DLAA(5) —
            // Ultra Quality(4) is not a valid PerfQualityValue for RR (its optimal-settings query returns a
            // zeroed render size for it) and is deliberately excluded here.
            public static final List<Integer> QUALITY_STEPS = List.of(3, 0, 1, 2, 5);
            public static final IntSetting QUALITY =
                    intChoice("caustica.rt.dlssRr.quality", "dlss-rr.quality", 0, QUALITY_STEPS);

            private DlssRr() {
            }
        }

        /** DLSS Frame Generation. Default off; gated additionally by hardware/driver availability. */
        public static final class Fg {
            public static final BooleanSetting ENABLED = bool("caustica.rt.fg", "frame-generation.enabled", false);
            public static final IntSetting MULTI_FRAME_COUNT =
                    intAtLeast("caustica.rt.fg.multiFrameCount", "frame-generation.multi-frame-count", 1, 1);

            private Fg() {
            }
        }

        /**
         * NVIDIA Reflex ({@code VK_NV_low_latency2}). Default off; gated additionally by device support.
         * The renderer configures the swapchain latency mode, paces frames with {@code vkLatencySleepNV},
         * and emits simulation, render-submit, and present latency markers.
         */
        public static final class Reflex {
            public static final BooleanSetting ENABLED = bool("caustica.rt.reflex", "reflex.enabled", false);
            public static final BooleanSetting LOW_LATENCY_BOOST =
                    bool("caustica.rt.reflex.boost", "reflex.low-latency-boost", false);
            public static final IntSetting MINIMUM_INTERVAL_US =
                    intAtLeast("caustica.rt.reflex.minIntervalUs", "reflex.minimum-interval-us", 0, 0);

            private Reflex() {
            }
        }

        public static final class Exposure {
            // Control points are measured-EV100 : compensation-EV.
            // Rendered median (log) = log2(key) + comp(evScene), so comp IS the rendered offset in EV
            // from the noon reference.
            //
            // Fitted to measured in-game EV100 and the current emissive baseline:
            //   noon sand       +17.45 -> -0.01   renders at key, the reference
            //   noon blue sky   +16.50 -> -0.17
            //   daylight shade   +7.00 -> -1.82
            //   lit night room   +7.00 -> -1.82   (same measured luminance as daylight shade)
            //   night street     +1.50 -> -3.01
            //   starlit sky      -8.00 -> -5.00   (floor)
            // Effective slope is 0.79 / 0.78 / 0.83 across the three segments, compressing 25 EV of
            // scene range to 5.0 EV of rendered difference.
            //
            // Daylight shade and a lit interior at night measure the SAME (~EV 7), so no luminance-only
            // curve can separate them -- what does is the asymmetric temporal adaptation above, which
            // holds a low exposure when you step from noon sun into shade. That is a real limit of this
            // controller, not a tuning miss.
            public static final StringSetting MODE =
                    string("caustica.rt.exposure.mode", "exposure.mode", "auto", Exposure::sanitizeMode);
            public static final FloatSetting MANUAL_EV =
                    clampedFloat("caustica.rt.exposure.manualEv", "exposure.manual-ev",
                            0.0f, -15.0f, 15.0f);
            public static final FloatSetting KEY = exposureScale("caustica.rt.exposure.key", "exposure.key", 0.18f);
            // Exposure bounds are part of the immutable look package. The default package uses -18 EV
            // for dark-adapted night, cave, and underwater scenes, and +3 EV for highlight headroom.
            // The sky metering cap bounds the sun's contribution, so the upper clamp is a guard rail
            // rather than the controller's normal operating point.
            /**
             * Adaptation time constants in seconds, applied in EV space by the resolve. Named for what
             * the SCENE did: walking into a dark cave is "darken" (exposure has to rise), stepping back
             * out is "brighten".
             *
             * <p>Asymmetric on purpose, and in the direction human vision actually works — light
             * adaptation takes seconds, dark adaptation takes minutes. Every shipping game compresses
             * that, but keeping the sign right is what makes a sunrise read as a sunrise instead of as a
             * lens. The names describe the scene change, not the inverse movement of the exposure multiplier.
             */
            public static final FloatSetting ADAPT_DARKEN =
                    exposureScale("caustica.rt.exposure.adaptDarken", "exposure.adapt-darken", 2.0f);
            public static final FloatSetting ADAPT_BRIGHTEN =
                    exposureScale("caustica.rt.exposure.adaptBrighten", "exposure.adapt-brighten", 0.4f);
            public static final FloatSetting LOW_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.lowPercentile", "exposure.low-percentile", 0.50f, 0.0f, 1.0f);
            public static final FloatSetting HIGH_PERCENTILE =
                    clampedFloat("caustica.rt.exposure.highPercentile", "exposure.high-percentile", 0.95f, 0.0f, 1.0f);
            public static final IntSetting STRIDE =
                    clampedInt("caustica.rt.exposure.stride", "exposure.stride", 2, 1, 8);
            public static final FloatSetting CENTER_WEIGHT_SIGMA =
                    clampedFloat("caustica.rt.exposure.centerWeightSigma",
                            "exposure.center-weight-sigma", 0.35f, 0.01f, 2.0f);
            public static final FloatSetting CENTER_WEIGHT_FLOOR =
                    clampedFloat("caustica.rt.exposure.centerWeightFloor",
                            "exposure.center-weight-floor", 0.15f, 0.0f, 1.0f);
            public static final FloatSetting SKY_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.skyWeightCap",
                            "exposure.sky-weight-cap", 0.25f, 0.0f, 1.0f);
            public static final FloatSetting EMISSIVE_WEIGHT_CAP =
                    clampedFloat("caustica.rt.exposure.emissiveWeightCap",
                            "exposure.emissive-weight-cap", 0.10f, 0.0f, 1.0f);
            /**
             * Extra EV applied when the camera is submerged, on top of the look-package curve. Zero
             * preserves daylight highlight headroom; positive values are an optional lift for dark
             * water, while night exposure is handled by the separate night bias.
             */
            public static final FloatSetting UNDERWATER_EV_BIAS =
                    clampedFloat("caustica.rt.exposure.underwaterEvBias",
                            "exposure.underwater-ev-bias", -1.0f, -4.0f, 4.0f);
            /** Extra EV applied only when the camera is both submerged and at night. */
            public static final FloatSetting UNDERWATER_NIGHT_EV_BIAS =
                    clampedFloat("caustica.rt.exposure.underwaterNightEvBias",
                            "exposure.underwater-night-ev-bias", 3.0f, -4.0f, 4.0f);
            /** Extra EV applied at night so dark-adapted vision remains readable without flattening caves. */
            public static final FloatSetting NIGHT_EV_BIAS =
                    clampedFloat("caustica.rt.exposure.nightEvBias",
                            "exposure.night-ev-bias", 0.5f, -4.0f, 4.0f);
            /**
             * Pre-exposure: raygen multiplies scene radiance by the previous frame's exposure before
             * the fp16 write, and the display pass divides it back out, so stored values sit near
             * {@code key} instead of spanning the ~26 EV physical photometric units require. The two
             * cancel algebraically, so <b>toggling this must not change the
             * image</b>; it exists as an A/B switch for exactly that check, and as an escape hatch
             * if DLSS-RR ever proves sensitive to its history being at the previous frame's scale.
             */
            public static final BooleanSetting PRE_EXPOSURE =
                    bool("caustica.rt.exposure.preExposure", "exposure.pre-exposure", true);

            private Exposure() {
            }

            public static float minEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().minEv();
            }

            public static float maxEv() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().maxEv();
            }

            public static String curve() {
                return dev.comfyfluffy.caustica.rt.RtLookPackage.current().exposure().curve();
            }

            /**
             * Sanity bound on an exposure multiplier, not an artistic one. It must remain below the
             * 3.8e-6 multiplier requested by {@code -18 EV}; min-ev/max-ev provides the artistic bound.
             */
            public static float clampScale(float value) {
                return Math.clamp(value, 1.0e-8f, 1.0e8f);
            }

            private static String sanitizeMode(String value) {
                if ("auto".equalsIgnoreCase(value)) {
                    return "auto";
                }
                if ("manual".equalsIgnoreCase(value)) {
                    return "manual";
                }
                return "auto";
            }

        }

        /** Scene-referred look transform and baked SDR/HDR ACES display transforms. */
        public static final class Tonemap {
            public static final FloatSetting GAMMA =
                    clampedFloat("caustica.rt.tonemap.gamma", "tonemap.gamma", 1.0f, 0.1f, 5.0f);

            private Tonemap() {
            }
        }

        /** Render-frame timing + hitch logging. See {@code RtFrameStats}. */
        public static final class FrameStats {
            public static final BooleanSetting ENABLED = bool("caustica.rt.frameStats", "frame-stats.enabled", false);

            private FrameStats() {
            }
        }

        /** Optional high-dynamic-range screenshot output paired with vanilla's F2 PNG. */
        public static final class Screenshots {
            public static final BooleanSetting EXR_ENABLED =
                    bool("caustica.rt.screenshots.exr", "screenshots.exr-enabled", false);

            private Screenshots() {
            }
        }

        /** Startup Vulkan inventory + {@code VK_EXT_device_fault} reporting on device loss. See {@code VulkanDiagnostics}. */
        public static final class Diagnostics {
            /** Heavy driver-side crash diagnostics: vendor diagnostics-config extensions (shader debug
             * info, resource tracking, automatic checkpoints, shader error reporting) and the
             * {@code deviceFaultVendorBinary} feature (vendor-format crash dump on device loss). Off by
             * default: measured ~10x BLAS build time / -20% fps when enabled. Plain {@code deviceFault}
             * reporting (fault addresses + vendor records) is always on and unaffected. Turn on only
             * while chasing a live device-loss crash. */
            public static final BooleanSetting HEAVY_CRASH_DIAGNOSTICS =
                    bool("caustica.rt.heavyCrashDiagnostics", "diagnostics.heavy-crash-diagnostics", false);

            private Diagnostics() {
            }
        }

        /**
         * HDR display output. When enabled the swapchain is created in PQ (ST.2084/HDR10 — the display-ready
         * encoding both HDR10 swapchains and DLSS Frame Generation require; whatever pixel format the surface
         * pairs with that color space, commonly a 10-bit UNORM), falling back to SDR if the surface doesn't
         * advertise it. The ACES LUT owns scene-to-display mapping; {@code uiNits} places SDR-authored UI
         * in that PQ output, while {@code peakNits} selects the LUT's mastering target.
         */
        public static final class Hdr {
            public static final BooleanSetting ENABLED = bool("caustica.rt.hdr", "hdr.enabled", false);
            public static final FloatSetting UI_NITS =
                    clampedFloat("caustica.rt.hdr.uiNits", "hdr.ui-nits", 200.0f, 80.0f, 500.0f);

            // ACES HDR LUTs are available only for these mastering targets.
            public static final List<Integer> PEAK_NITS_STEPS = List.of(500, 1000, 2000, 4000);
            public static final IntSetting PEAK_NITS =
                    intChoice("caustica.rt.hdr.peakNits", "hdr.peak-nits", 1000, PEAK_NITS_STEPS);

            // Surface capability and current swapchain state are separate: HDR controls remain available
            // while the swapchain is native SDR, so enabling HDR can recreate it in PQ.
            private static volatile boolean SWAPCHAIN_PQ_AVAILABLE = false;
            private static volatile boolean SWAPCHAIN_PQ_ACTIVE = false;

            private Hdr() {
            }

            public static void setSwapchainPqAvailable(boolean available) {
                SWAPCHAIN_PQ_AVAILABLE = available;
            }

            public static void setSwapchainPqActive(boolean active) {
                SWAPCHAIN_PQ_ACTIVE = active;
            }

            /**
             * Whether this session's surface can create a PQ swapchain, independent of which format the
             * current swapchain uses.
             */
            public static boolean swapchainPqAvailable() {
                return SWAPCHAIN_PQ_AVAILABLE;
            }

            /** Whether the currently configured swapchain is HDR10/PQ rather than native SDR. */
            public static boolean swapchainPqActive() {
                return SWAPCHAIN_PQ_ACTIVE;
            }

            /**
             * Whether the HDR display path (world HDR + PQ swapchain + UI overlay) should be active this
             * frame. The option invalidates the surface configuration after changing {@link #ENABLED};
             * the ordinary resize/configure path recreates the swapchain in SDR or PQ.
             */
            public static boolean enabled() {
                return SWAPCHAIN_PQ_ACTIVE && ENABLED.value();
            }

            /** Absolute brightness assigned to SDR-authored UI in the PQ output. */
            public static float uiNits() {
                return UI_NITS.value();
            }

        }
    }

    public static final class Ngx {
        public static final OptionalStringSetting PATH = optionalString("caustica.ngx.path", "ngx.path");

        private Ngx() {
        }
    }

    private static BooleanSetting bool(String key, String tomlPath, boolean fallback) {
        return new BooleanSetting(key, tomlPath, fallback);
    }

    private static StringSetting string(String key, String tomlPath, String fallback, UnaryOperator<String> sanitize) {
        return new StringSetting(key, tomlPath, fallback, sanitize);
    }

    private static StringListSetting stringList(String key, String tomlPath, List<String> fallback) {
        return new StringListSetting(key, tomlPath, fallback, CausticaConfig::sanitizePatternList);
    }

    private static List<String> splitPropertyList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String[] parts = raw.split(",");
        List<String> out = new ArrayList<>(parts.length);
        for (String part : parts) {
            out.add(part);
        }
        return out;
    }

    private static List<String> sanitizePatternList(List<String> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        ArrayList<String> out = new ArrayList<>(Math.min(input.size(), 256));
        for (String raw : input) {
            if (raw == null) {
                continue;
            }
            String pattern = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (pattern.isEmpty()) {
                continue;
            }
            if (pattern.length() > 128) {
                pattern = pattern.substring(0, 128);
            }
            if (!out.contains(pattern)) {
                out.add(pattern);
            }
            if (out.size() >= 256) {
                break;
            }
        }
        return List.copyOf(out);
    }

    private static OptionalStringSetting optionalString(String key, String tomlPath) {
        return new OptionalStringSetting(key, tomlPath);
    }

    private static IntSetting intValue(String key, String tomlPath, int fallback) {
        return new IntSetting(key, tomlPath, fallback, v -> v);
    }

    private static IntSetting intAtLeast(String key, String tomlPath, int fallback, int min) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.max(min, v));
    }

    private static IntSetting intChoice(String key, String tomlPath, int fallback, List<Integer> choices) {
        return new IntSetting(key, tomlPath, fallback, v -> choices.contains(v) ? v : fallback);
    }

    private static IntSetting clampedInt(String key, String tomlPath, int fallback, int min, int max) {
        return new IntSetting(key, tomlPath, fallback, v -> Math.clamp(v, min, max));
    }

    private static FloatSetting finiteFloat(String key, String tomlPath, float fallback) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Double.isFinite(v) ? v : fallback);
    }

    private static FloatSetting exposureScale(String key, String tomlPath, float fallback) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Math.clamp(v, 1.0e-4, 1.0e4));
    }

    private static FloatSetting clampedFloat(String key, String tomlPath, float fallback, float min, float max) {
        return new FloatSetting(key, tomlPath, fallback, v -> v, v -> v, v -> Math.clamp(v, min, max));
    }

    private static FloatSetting radians(String key, String tomlPath, float fallbackDegrees) {
        return new FloatSetting(key, tomlPath, fallbackDegrees, Math::toRadians, Math::toDegrees, v -> Double.isFinite(v) ? v : 0.0);
    }

    private static int defaultWorkerThreads() {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 2, 1, 4);
    }
}
