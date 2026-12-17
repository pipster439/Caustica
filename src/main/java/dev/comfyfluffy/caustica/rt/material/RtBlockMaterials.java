package dev.comfyfluffy.caustica.rt.material;

import com.mojang.blaze3d.platform.NativeImage;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.mixin.TextureAtlasAccessor;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.util.ARGB;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Compiles block and entity LabPBR inputs into canonical pages with explicit semantic mip chains. */
public final class RtBlockMaterials {
    public static final RtBlockMaterials INSTANCE = new RtBlockMaterials();

    // Entry.features uses the shared MaterialHeader feature bits (RtMaterialRegistry.FEATURE_*).

    private static final int DEFAULT_PAGE_SIZE = 2048;
    private static final int MAX_PAGE_SIZE = 8192;
    private static final int GUTTER = 8;
    private static final int MAX_VALID_LOD = 3;
    private static final int PACK_ALIGNMENT = 1 << MAX_VALID_LOD;
    static final int TAIL_PAGE_SIZE = 512;
    private static final int TAIL_MAX_BASE = TAIL_PAGE_SIZE / 2;
    private static final int TAIL_START_LOD = MAX_VALID_LOD + 1;

    private final Map<TextureAtlasSprite, Entry> entries = new IdentityHashMap<>();
    // Logical full-texture/sprite name (entity/zombie/zombie or entity/chest/normal) to canonical page
    // mapping. Unlike block entries, albedo UVs are filled by
    // the material-table registry: full textures use [0,1], atlas sprites append their actual atlas rect.
    private final Map<Identifier, Entry> resourceEntries = new HashMap<>();
    private final List<Page> pages = new ArrayList<>();
    private Entry fallback;
    private boolean loggedFailure;

    private RtBlockMaterials() {
    }

    /** Immutable per-sprite page mapping consumed by the material registry. */
    public record Entry(int features, int pageIndex, int maxLod, int tailInfo,
                        float materialU, float materialV, float materialDu, float materialDv,
                        float albedoU, float albedoV, float albedoInvDu, float albedoInvDv,
                        RtMaterialDesc.EmissionSummary emissionSummary, RtEmissionGrid emissionGrid) {
    }

    private record Page(RtMaterialPageTexture surface0, RtMaterialPageTexture normalAo,
                        RtMaterialPageTexture surface1, int index) {
        void destroy() {
            surface0.destroy();
            normalAo.destroy();
            surface1.destroy();
        }
    }

    private static final class Candidate {
        final TextureAtlasSprite sprite;
        final Identifier name;
        final Identifier albedoLocation;
        int features;
        final Identifier specLocation;
        final Identifier normalLocation;
        final int albedoWidth;
        final int albedoHeight;
        int width;
        int height;
        int page;
        int x;
        int y;
        int maxLod;
        int tailPageIndex = -1;
        int tailX;
        int tailY;
        int tailLog2B;
        int tailInfo;
        RtMaterialDesc.EmissionSummary emissionSummary = RtMaterialDesc.EmissionSummary.NONE;
        RtEmissionGrid emissionGrid;

        Candidate(TextureAtlasSprite sprite, Identifier name, Identifier albedoLocation, int features,
                  Identifier specLocation, Identifier normalLocation, int width, int height) {
            this.sprite = sprite;
            this.name = name;
            this.albedoLocation = albedoLocation;
            this.features = features;
            this.specLocation = specLocation;
            this.normalLocation = normalLocation;
            this.albedoWidth = width;
            this.albedoHeight = height;
            this.width = width;
            this.height = height;
        }

        boolean blockSprite() {
            return sprite != null;
        }

        /** Expand the cell to the largest source map so higher-resolution LabPBR detail is decoded. */
        void resolveDimensions() {
            int resolvedWidth = albedoWidth;
            int resolvedHeight = albedoHeight;
            if ((features & RtMaterialRegistry.FEATURE_SPEC) != 0 && specLocation != null) {
                int[] specSize = probeImageSize(specLocation, blockSprite());
                if (specSize != null) {
                    resolvedWidth = Math.max(resolvedWidth, specSize[0]);
                    resolvedHeight = Math.max(resolvedHeight, specSize[1]);
                }
            }
            if ((features & RtMaterialRegistry.FEATURE_NORMAL) != 0 && normalLocation != null) {
                int[] normalSize = probeImageSize(normalLocation, blockSprite());
                if (normalSize != null) {
                    resolvedWidth = Math.max(resolvedWidth, normalSize[0]);
                    resolvedHeight = Math.max(resolvedHeight, normalSize[1]);
                }
            }
            width = resolvedWidth;
            height = resolvedHeight;
        }
    }

    private static final class LayoutPage {
        final int size;
        int x;
        int y;
        int rowHeight;

        LayoutPage(int size, boolean reserveFallback) {
            this.size = size;
            if (reserveFallback) y = align(1 + 2 * GUTTER, PACK_ALIGNMENT);
        }

        boolean place(Candidate candidate) {
            int cellWidth = align(candidate.width + 2 * GUTTER, PACK_ALIGNMENT);
            int cellHeight = align(candidate.height + 2 * GUTTER, PACK_ALIGNMENT);
            if (cellWidth > size || cellHeight > size) return false;
            if (x + cellWidth > size) {
                x = 0;
                y += rowHeight;
                rowHeight = 0;
            }
            if (y + cellHeight > size) return false;
            candidate.x = x + GUTTER;
            candidate.y = y + GUTTER;
            x += cellWidth;
            rowHeight = Math.max(rowHeight, cellHeight);
            return true;
        }
    }

    private record TailPlacement(int page, int x, int y) {
    }

    /** Shelf packer for per-sprite tail mip strips in 512x512 tail pages. */
    private static final class TailPacker {
        private final List<int[]> cursors = new ArrayList<>();

        TailPlacement place(int width, int height) {
            if (width <= 0 || height <= 0 || width > TAIL_PAGE_SIZE || height > TAIL_PAGE_SIZE) {
                return null;
            }
            for (int i = 0; i < cursors.size(); i++) {
                int[] cursor = cursors.get(i);
                if (cursor[0] + width > TAIL_PAGE_SIZE) {
                    cursor[0] = 0;
                    cursor[1] += cursor[2];
                    cursor[2] = 0;
                }
                if (cursor[1] + height <= TAIL_PAGE_SIZE) {
                    TailPlacement placement = new TailPlacement(i, cursor[0], cursor[1]);
                    cursor[0] += width;
                    cursor[2] = Math.max(cursor[2], height);
                    return placement;
                }
            }
            cursors.add(new int[]{width, 0, height});
            return new TailPlacement(cursors.size() - 1, 0, 0);
        }

        int pageCount() {
            return cursors.size();
        }
    }

    /** Drop the previous epoch's CPU mappings and GPU pages. Caller owns the idle/reload boundary. */
    public void reset() {
        entries.clear();
        resourceEntries.clear();
        fallback = null;
        for (Page page : pages) page.destroy();
        pages.clear();
    }

    /** Compile, pack, mip, upload, and publish block-atlas plus authored entity material pages. */
    public void prepareAll(RtContext ctx, int materialPageCapacity, RtEmissionSemantics emissionSemantics,
                           RtMaterialOverrides overrides) {
        List<TextureAtlasSprite> sprites = blockSprites();
        List<Candidate> authored = new ArrayList<>();
        int specCount = 0;
        int normalCount = 0;
        int heuristicCount = 0;
        for (TextureAtlasSprite sprite : sprites) {
            if (sprite == null) continue;
            Identifier name = sprite.contents().name();
            Identifier spec = sibling(name, "_s.png");
            Identifier normal = sibling(name, "_n.png");
            int features = 0;
            if (resourceExists(spec)) {
                features |= RtMaterialRegistry.FEATURE_SPEC;
                specCount++;
            }
            if (resourceExists(normal)) {
                features |= RtMaterialRegistry.FEATURE_NORMAL;
                normalCount++;
            }
            // Authored LabPBR owns emission whenever _s exists. Albedo inference is only compiled for
            // sprites proven to occur on an emitting block state. A resource-pack
            // emission.strength_cd_m2 override replaces the level once resolved — it never
            // changes which sprites get a mask compiled here.
            if ((features & RtMaterialRegistry.FEATURE_SPEC) == 0 && emissionSemantics.permits(sprite)) {
                features |= RtMaterialRegistry.FEATURE_HEURISTIC_EMISSION;
                heuristicCount++;
            }
            if (features != 0) {
                int width = sprite.contents().width();
                int height = sprite.contents().height();
                authored.add(new Candidate(sprite, name, null, features, spec, normal, width, height));
            }
        }
        Map<Identifier, Integer> resourceFeatures = discoverEntityMaterialResources(sprites, overrides);
        for (Map.Entry<Identifier, Integer> discovered : resourceFeatures.entrySet()) {
            Identifier albedo = discovered.getKey();
            int features = discovered.getValue();
            try (NativeImage image = load(albedo)) {
                if (image == null || image.getWidth() <= 0 || image.getHeight() <= 0) continue;
                Identifier name = logicalTextureName(albedo);
                int width = image.getWidth();
                int height = image.getHeight();
                Identifier spec = siblingTexture(albedo, "_s");
                Identifier normal = siblingTexture(albedo, "_n");
                authored.add(new Candidate(null, name, albedo, features, spec, normal, width, height));
                if ((features & RtMaterialRegistry.FEATURE_SPEC) != 0) specCount++;
                if ((features & RtMaterialRegistry.FEATURE_NORMAL) != 0) normalCount++;
            } catch (Throwable t) {
                warnOnce("RT entity material albedo load failed for " + albedo, t);
            }
        }
        authored.parallelStream().forEach(Candidate::resolveDimensions);
        int largest = 1 + 2 * GUTTER;
        for (Candidate candidate : authored) {
            largest = Math.max(largest, Math.max(candidate.width, candidate.height) + 2 * GUTTER);
        }

        int pageSize = authored.isEmpty() ? 32 : Math.max(DEFAULT_PAGE_SIZE, nextPowerOfTwo(largest));
        if (pageSize > MAX_PAGE_SIZE) {
            CausticaMod.LOGGER.warn("RT material sprite exceeds canonical page limit ({} > {}); oversized maps use neutral fallback",
                    pageSize, MAX_PAGE_SIZE);
            pageSize = MAX_PAGE_SIZE;
            authored.removeIf(candidate -> candidate.width + 2 * GUTTER > MAX_PAGE_SIZE
                    || candidate.height + 2 * GUTTER > MAX_PAGE_SIZE);
            if (authored.isEmpty()) pageSize = 32;
        }
        authored.sort(Comparator.<Candidate>comparingInt(candidate -> candidate.height).reversed()
                .thenComparing(Comparator.comparingInt((Candidate candidate) -> candidate.width).reversed())
                .thenComparing(candidate -> candidate.name.toString()));

        List<LayoutPage> layouts = new ArrayList<>();
        layouts.add(new LayoutPage(pageSize, true));
        for (Candidate candidate : authored) {
            boolean placed = false;
            for (int i = 0; i < layouts.size(); i++) {
                if (layouts.get(i).place(candidate)) {
                    candidate.page = i;
                    placed = true;
                    break;
                }
            }
            if (!placed) {
                LayoutPage page = new LayoutPage(pageSize, false);
                if (!page.place(candidate)) continue;
                candidate.page = layouts.size();
                layouts.add(page);
            }
        }
        if (layouts.size() > materialPageCapacity) {
            throw new IllegalStateException("RT material pages require " + layouts.size()
                    + " descriptor slots but capacity is " + materialPageCapacity);
        }

        TailPacker tailPacker = new TailPacker();
        int tailCandidateCount = 0;
        for (Candidate candidate : authored) {
            int fullMaxLod = maxLodFor(candidate.width, candidate.height);
            candidate.maxLod = fullMaxLod;
            if (fullMaxLod <= MAX_VALID_LOD) continue;
            int base = tailBase(candidate.width, candidate.height);
            if (base > TAIL_MAX_BASE) {
                candidate.maxLod = MAX_VALID_LOD;
                continue;
            }
            int log2B = Integer.numberOfTrailingZeros(base);
            int stripWidth = 2 * base - 1;
            TailPlacement placement = tailPacker.place(stripWidth, base);
            if (placement == null) {
                candidate.maxLod = MAX_VALID_LOD;
                continue;
            }
            candidate.tailPageIndex = placement.page();
            candidate.tailX = placement.x();
            candidate.tailY = placement.y();
            candidate.tailLog2B = log2B;
            candidate.tailInfo = packTailInfo(
                    layouts.size() + placement.page() - candidate.page,
                    placement.x(), placement.y(), log2B);
            tailCandidateCount++;
        }
        int mainPageCount = layouts.size();
        int tailPageCount = tailPacker.pageCount();
        if (mainPageCount + tailPageCount > materialPageCapacity) {
            throw new IllegalStateException("RT material pages require " + (mainPageCount + tailPageCount)
                    + " descriptor slots but capacity is " + materialPageCapacity);
        }

        int mipCount = Math.min(Integer.numberOfTrailingZeros(pageSize) + 1, MAX_VALID_LOD + 1);
        PagePixels[] pagePixels = new PagePixels[mainPageCount];
        for (int pageIndex = 0; pageIndex < mainPageCount; pageIndex++) {
            pagePixels[pageIndex] = new PagePixels(pageSize, mipCount);
        }
        pagePixels[0].writeFallback();
        TailPagePixels[] tailPagePixels = new TailPagePixels[tailPageCount];
        for (int tailIndex = 0; tailIndex < tailPageCount; tailIndex++) {
            tailPagePixels[tailIndex] = new TailPagePixels();
        }
        // Decode + blit in parallel: each candidate owns a disjoint (aligned, gutter-inclusive) cell of
        // its page and a disjoint tail strip, so writes never overlap; failures only touch the
        // candidate's own fields.
        authored.parallelStream().forEach(candidate -> {
            try {
                Decoded decoded = decode(candidate);
                if (decoded.heightVariation()) {
                    candidate.features |= RtMaterialRegistry.FEATURE_HEIGHT;
                }
                candidate.emissionSummary = decoded.emissionSummary();
                candidate.emissionGrid = decoded.emissionGrid();
                pagePixels[candidate.page].write(candidate, decoded.levels());
                if (candidate.tailPageIndex >= 0) {
                    tailPagePixels[candidate.tailPageIndex].write(candidate, decoded.levels());
                }
            } catch (Throwable t) {
                warnOnce("RT canonical material decode failed for " + candidate.name, t);
                candidate.page = -1;
            }
        });
        for (int pageIndex = 0; pageIndex < mainPageCount; pageIndex++) {
            PagePixels pixels = pagePixels[pageIndex];
            pages.add(new Page(
                    new RtMaterialPageTexture(ctx, pageSize, pageSize, pixels.surface0,
                            "material surface0 page " + pageIndex),
                    new RtMaterialPageTexture(ctx, pageSize, pageSize, pixels.normalAo,
                            "material normalAo page " + pageIndex),
                    new RtMaterialPageTexture(ctx, pageSize, pageSize, pixels.surface1,
                            "material surface1 page " + pageIndex),
                    pageIndex));
        }
        for (int tailIndex = 0; tailIndex < tailPageCount; tailIndex++) {
            TailPagePixels pixels = tailPagePixels[tailIndex];
            int pageIndex = mainPageCount + tailIndex;
            pages.add(new Page(
                    new RtMaterialPageTexture(ctx, TAIL_PAGE_SIZE, TAIL_PAGE_SIZE,
                            List.of(pixels.surface0), "material surface0 tail " + tailIndex),
                    new RtMaterialPageTexture(ctx, TAIL_PAGE_SIZE, TAIL_PAGE_SIZE,
                            List.of(pixels.normalAo), "material normalAo tail " + tailIndex),
                    new RtMaterialPageTexture(ctx, TAIL_PAGE_SIZE, TAIL_PAGE_SIZE,
                            List.of(pixels.surface1), "material surface1 tail " + tailIndex),
                    pageIndex));
        }

        float fallbackUv = GUTTER / (float) pageSize;
        fallback = new Entry(0, 0, 0, 0, fallbackUv, fallbackUv,
                1.0f / pageSize, 1.0f / pageSize, 0, 0, 1, 1,
                RtMaterialDesc.EmissionSummary.NONE, null);
        for (TextureAtlasSprite sprite : sprites) {
            if (sprite != null) entries.put(sprite, fallbackFor(sprite));
        }
        for (Candidate candidate : authored) {
            if (candidate.page < 0) continue;
            Entry entry = new Entry(candidate.features, candidate.page, candidate.maxLod, candidate.tailInfo,
                    candidate.x / (float) pageSize, candidate.y / (float) pageSize,
                    candidate.width / (float) pageSize, candidate.height / (float) pageSize,
                    candidate.blockSprite() ? candidate.sprite.getU0() : 0.0f,
                    candidate.blockSprite() ? candidate.sprite.getV0() : 0.0f,
                    candidate.blockSprite() ? inverseExtent(candidate.sprite.getU1() - candidate.sprite.getU0()) : 1.0f,
                    candidate.blockSprite() ? inverseExtent(candidate.sprite.getV1() - candidate.sprite.getV0()) : 1.0f,
                    candidate.emissionSummary, candidate.emissionGrid);
            if (candidate.blockSprite()) entries.put(candidate.sprite, entry);
            else resourceEntries.put(candidate.name, entry);
        }

        long bytesPerBundle = 0L;
        int w = pageSize;
        for (int mip = 0; mip < mipCount; mip++) {
            bytesPerBundle += (long) w * w * 4L;
            w = Math.max(1, w / 2);
        }
        long tailBytes = (long) TAIL_PAGE_SIZE * TAIL_PAGE_SIZE * 4L * tailPageCount;
        CausticaMod.LOGGER.info("RT canonical material pages: blockSprites={}, entityResources={}, spec={}, normal={}, heuristicEmission={}, pages={}, tailPages={}, tailSprites={}, size={}x{}, validLod<={}, gpuMiB={}",
                sprites.size(), resourceEntries.size(), specCount, normalCount, heuristicCount,
                mainPageCount, tailPageCount, tailCandidateCount, pageSize, pageSize, MAX_VALID_LOD,
                String.format(java.util.Locale.ROOT, "%.2f",
                        (bytesPerBundle * mainPageCount + tailBytes) * 3.0 / (1024.0 * 1024.0)));
    }

    public void bindPages(RtPipeline pipeline, long sampler) {
        for (Page page : pages) {
            pipeline.setMaterialPage(page.index(), page.surface0().view(), page.normalAo().view(),
                    page.surface1().view(), sampler);
        }
    }

    public Entry entry(TextureAtlasSprite sprite) {
        return entries.getOrDefault(sprite, fallback);
    }

    public Map<TextureAtlasSprite, Entry> preparedEntries() {
        return Collections.unmodifiableMap(new IdentityHashMap<>(entries));
    }

    public Map<Identifier, Entry> preparedResourceEntries() {
        return Collections.unmodifiableMap(new HashMap<>(resourceEntries));
    }

    public void destroy() {
        reset();
    }

    private Entry fallbackFor(TextureAtlasSprite sprite) {
        return new Entry(0, fallback.pageIndex(), 0, 0,
                fallback.materialU, fallback.materialV, fallback.materialDu, fallback.materialDv,
                sprite.getU0(), sprite.getV0(), inverseExtent(sprite.getU1() - sprite.getU0()),
                inverseExtent(sprite.getV1() - sprite.getV0()), RtMaterialDesc.EmissionSummary.NONE, null);
    }

    record Decoded(List<RtMaterialTextureData.Level> levels,
                   RtMaterialDesc.EmissionSummary emissionSummary, RtEmissionGrid emissionGrid,
                   boolean heightVariation) {
    }

    @FunctionalInterface
    interface PixelSource {
        int argb(int x, int y);
    }

    record Raster(int width, int height, PixelSource pixels) {
        Raster {
            if (width <= 0 || height <= 0 || pixels == null) {
                throw new IllegalArgumentException("Invalid raster source");
            }
        }

        int pixel(int x, int y) {
            return pixels.argb(x, y);
        }
    }

    /** Reduce a per-texel emission mask to the light collector's summary grid (premultiplied by albedo). */
    private static RtEmissionGrid emissionGrid(float[] linearAlbedo, float[] mask, int width, int height) {
        RtEmissionGrid.Builder builder = new RtEmissionGrid.Builder(width, height);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int pixel = y * width + x;
                float weight = Math.max(0.0f, Math.min(1.0f, mask[pixel]));
                int i = pixel * 4;
                builder.add(x, y, linearAlbedo[i] * weight, linearAlbedo[i + 1] * weight,
                        linearAlbedo[i + 2] * weight, weight);
            }
        }
        return builder.build();
    }

    private static Decoded decode(Candidate candidate) throws Exception {
        NativeImage spec = (candidate.features & RtMaterialRegistry.FEATURE_SPEC) != 0
                ? load(candidate.specLocation) : null;
        NativeImage normal = (candidate.features & RtMaterialRegistry.FEATURE_NORMAL) != 0
                ? load(candidate.normalLocation) : null;
        NativeImage resourceAlbedo = candidate.blockSprite() ? null : load(candidate.albedoLocation);
        try {
            NativeImage albedoImage = candidate.blockSprite()
                    ? ((SpriteContentsAccessor) candidate.sprite.contents()).caustica$originalImage()
                    : resourceAlbedo;
            Raster albedo = albedoImage != null
                    ? new Raster(candidate.albedoWidth, candidate.albedoHeight, albedoImage::getPixel)
                    : new Raster(candidate.albedoWidth, candidate.albedoHeight, (x, y) -> 0xFFFFFFFF);
            Raster specRaster = spec != null ? rasterOf(spec, candidate.blockSprite()) : null;
            Raster normalRaster = normal != null ? rasterOf(normal, candidate.blockSprite()) : null;
            return decode(albedo, specRaster, normalRaster, candidate.features,
                    candidate.width, candidate.height);
        } finally {
            if (spec != null) spec.close();
            if (normal != null) normal.close();
            if (resourceAlbedo != null) resourceAlbedo.close();
        }
    }

    /** Effective image dimensions matching the top-left single-frame convention for block sprites. */
    private static Raster rasterOf(NativeImage image, boolean firstFrameOnly) {
        int width = image.getWidth();
        int height = firstFrameOnly ? Math.min(image.getHeight(), width) : image.getHeight();
        return new Raster(width, height, image::getPixel);
    }

    static int[] targetDimensions(Raster albedo, Raster spec, Raster normal, int features) {
        int width = 1;
        int height = 1;
        if (albedo != null) {
            width = Math.max(width, albedo.width());
            height = Math.max(height, albedo.height());
        }
        if ((features & RtMaterialRegistry.FEATURE_SPEC) != 0 && spec != null) {
            width = Math.max(width, spec.width());
            height = Math.max(height, spec.height());
        }
        if ((features & RtMaterialRegistry.FEATURE_NORMAL) != 0 && normal != null) {
            width = Math.max(width, normal.width());
            height = Math.max(height, normal.height());
        }
        return new int[]{width, height};
    }

    static Decoded decode(Raster albedo, Raster spec, Raster normal, int features) {
        int[] target = targetDimensions(albedo, spec, normal, features);
        return decode(albedo, spec, normal, features, target[0], target[1]);
    }

    /**
     * Pure CPU decode shared by reload and tests. Every source map is decoded in its native
     * semantic space and resampled with box/area filtering to the resolution shared by the three
     * canonical page channels.
     */
    static Decoded decode(Raster albedo, Raster spec, Raster normal, int features,
                          int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("Invalid material decode resolution");
        }
        boolean hasSpec = (features & RtMaterialRegistry.FEATURE_SPEC) != 0 && spec != null;
        boolean hasNormal = (features & RtMaterialRegistry.FEATURE_NORMAL) != 0 && normal != null;

        float[] albedoSource = null;
        int albedoSourceWidth = 0;
        int albedoSourceHeight = 0;
        float[] linearAlbedo;
        if (albedo != null) {
            albedoSourceWidth = albedo.width();
            albedoSourceHeight = albedo.height();
            albedoSource = linearAlbedoSource(albedo);
            linearAlbedo = albedoSourceWidth == width && albedoSourceHeight == height
                    ? albedoSource
                    : RtMaterialTextureData.resample(albedoSource, albedoSourceWidth, albedoSourceHeight,
                            width, height, 4);
        } else {
            linearAlbedo = whiteLinearAlbedo(width, height);
        }

        float[] surface0;
        float[] surface1;
        float[] authoredEmission = null;
        if (hasSpec) {
            int specWidth = spec.width();
            int specHeight = spec.height();
            float[] specAlbedo;
            if (specWidth == width && specHeight == height) {
                specAlbedo = linearAlbedo;
            } else if (albedo == null) {
                specAlbedo = whiteLinearAlbedo(specWidth, specHeight);
            } else {
                specAlbedo = RtMaterialTextureData.resample(albedoSource, albedoSourceWidth,
                        albedoSourceHeight, specWidth, specHeight, 4);
            }
            float[] specSurface0 = new float[specWidth * specHeight * 4];
            float[] specSurface1 = new float[specWidth * specHeight * 4];
            float[] specEmission = new float[specWidth * specHeight];
            for (int y = 0; y < specHeight; y++) {
                for (int x = 0; x < specWidth; x++) {
                    int pixel = spec.pixel(x, y);
                    int i = (y * specWidth + x) * 4;
                    float ar = specAlbedo[i];
                    float ag = specAlbedo[i + 1];
                    float ab = specAlbedo[i + 2];
                    float aa = specAlbedo[i + 3];
                    RtLabPbr.Specular decoded = RtLabPbr.decodeSpec(
                            ARGB.red(pixel) / 255.0f, ARGB.green(pixel) / 255.0f,
                            ARGB.blue(pixel) / 255.0f, ARGB.alpha(pixel) / 255.0f, ar, ag, ab);
                    specSurface0[i] = decoded.roughness();
                    specSurface0[i + 1] = decoded.metalness();
                    specSurface0[i + 2] = decoded.emission();
                    specSurface0[i + 3] = decoded.sss();
                    specEmission[y * specWidth + x] = decoded.emission() * aa;
                    specSurface1[i] = decoded.f0r();
                    specSurface1[i + 1] = decoded.f0g();
                    specSurface1[i + 2] = decoded.f0b();
                    // LabPBR 1.3 stores porosity in albedo alpha: 255 = non-porous, 0 = fully porous.
                    specSurface1[i + 3] = 1.0f - Math.max(0.0f, Math.min(1.0f, aa));
                }
            }
            if (specWidth == width && specHeight == height) {
                surface0 = specSurface0;
                surface1 = specSurface1;
                authoredEmission = specEmission;
            } else {
                surface0 = RtMaterialTextureData.resample(specSurface0, specWidth, specHeight,
                        width, height, 4);
                surface1 = RtMaterialTextureData.resample(specSurface1, specWidth, specHeight,
                        width, height, 4);
                authoredEmission = RtMaterialTextureData.resample(specEmission, specWidth, specHeight,
                        width, height, 1);
            }
        } else {
            surface0 = new float[width * height * 4];
            surface1 = new float[width * height * 4];
            for (int pixel = 0; pixel < width * height; pixel++) {
                int i = pixel * 4;
                surface0[i] = 1.0f;
                surface1[i] = surface1[i + 1] = surface1[i + 2] = 0.04f;
            }
        }

        float[] normalAo;
        boolean heightVariation = false;
        if (hasNormal) {
            int normalWidth = normal.width();
            int normalHeight = normal.height();
            float[] source = new float[normalWidth * normalHeight * 4];
            int minAlpha = 255;
            int maxAlpha = 0;
            for (int y = 0; y < normalHeight; y++) {
                for (int x = 0; x < normalWidth; x++) {
                    int pixel = normal.pixel(x, y);
                    int alpha = ARGB.alpha(pixel);
                    if (alpha < minAlpha) minAlpha = alpha;
                    if (alpha > maxAlpha) maxAlpha = alpha;
                    decodeNormalInto(pixel, source, (y * normalWidth + x) * 4);
                }
            }
            heightVariation = maxAlpha - minAlpha >= 2;
            normalAo = normalWidth == width && normalHeight == height
                    ? source
                    : RtMaterialTextureData.resample(source, normalWidth, normalHeight,
                            width, height, 4);
        } else {
            normalAo = new float[width * height * 4];
            for (int pixel = 0; pixel < width * height; pixel++) {
                int i = pixel * 4;
                normalAo[i] = normalAo[i + 1] = 0.5f;
                normalAo[i + 2] = 1.0f;
            }
        }

        RtMaterialDesc.EmissionSummary emissionSummary = RtMaterialDesc.EmissionSummary.NONE;
        RtEmissionGrid grid = null;
        if (hasSpec) {
            emissionSummary = RtEmissionHeuristic.summarize(linearAlbedo, authoredEmission);
            grid = emissionGrid(linearAlbedo, authoredEmission, width, height);
        }
        boolean heuristic = (features & RtMaterialRegistry.FEATURE_HEURISTIC_EMISSION) != 0;
        if (heuristic) {
            RtEmissionHeuristic.Result emission = RtEmissionHeuristic.compile(linearAlbedo);
            float[] mask = emission.mask();
            for (int pixel = 0; pixel < mask.length; pixel++) {
                surface0[pixel * 4 + 2] = mask[pixel];
            }
            emissionSummary = emission.summary();
            grid = emissionGrid(linearAlbedo, mask, width, height);
        }
        int maxLod = maxLodFor(width, height);
        return new Decoded(RtMaterialTextureData.mipChain(new RtMaterialTextureData.Level(width, height,
                surface0, normalAo, surface1), maxLod), emissionSummary, grid, heightVariation);
    }

    private static float[] linearAlbedoSource(Raster raster) {
        float[] linear = new float[raster.width() * raster.height() * 4];
        for (int y = 0; y < raster.height(); y++) {
            for (int x = 0; x < raster.width(); x++) {
                int argb = raster.pixel(x, y);
                int i = (y * raster.width() + x) * 4;
                linear[i] = RtMaterialTextureData.srgbToLinear(ARGB.red(argb));
                linear[i + 1] = RtMaterialTextureData.srgbToLinear(ARGB.green(argb));
                linear[i + 2] = RtMaterialTextureData.srgbToLinear(ARGB.blue(argb));
                linear[i + 3] = ARGB.alpha(argb) / 255.0f;
            }
        }
        return linear;
    }

    private static float[] whiteLinearAlbedo(int width, int height) {
        float[] white = new float[width * height * 4];
        java.util.Arrays.fill(white, 1.0f);
        return white;
    }

    static float[] decodeNormal(int argb) {
        float[] encoded = new float[4];
        decodeNormalInto(argb, encoded, 0);
        return encoded;
    }

    private static void decodeNormalInto(int argb, float[] dest, int offset) {
        float nx = ARGB.red(argb) / 127.5f - 1.0f;
        float ny = ARGB.green(argb) / 127.5f - 1.0f;
        float lengthSq = nx * nx + ny * ny;
        if (lengthSq > 1.0f) {
            float invLength = 1.0f / (float) Math.sqrt(lengthSq);
            nx *= invLength;
            ny *= invLength;
        }
        // LabPBR green follows +V (top-down image rows: G < 128 tilts toward -V / block top,
        // G > 128 tilts toward +V / block bottom), matching the canonical page bitangent B = +dP/dV.
        dest[offset] = nx * 0.5f + 0.5f;
        dest[offset + 1] = ny * 0.5f + 0.5f;
        dest[offset + 2] = ARGB.blue(argb) / 255.0f;
        dest[offset + 3] = ARGB.alpha(argb) / 255.0f;
    }

    private static final class PagePixels {
        final List<byte[]> surface0;
        final List<byte[]> normalAo;
        final List<byte[]> surface1;
        final int pageSize;

        PagePixels(int pageSize, int mipCount) {
            this.pageSize = pageSize;
            surface0 = allocate(pageSize, mipCount, 255, 0, 0, 0);
            normalAo = allocate(pageSize, mipCount, 128, 128, 255, 0);
            surface1 = allocate(pageSize, mipCount, 10, 10, 10, 0);
        }

        void writeFallback() {
            // Neutral arrays already contain the fallback texel and its replicated surroundings.
        }

        void write(Candidate candidate, List<RtMaterialTextureData.Level> levels) {
            int availableMips = Math.min(levels.size(), surface0.size());
            for (int mip = 0; mip < availableMips; mip++) {
                RtMaterialTextureData.Level level = levels.get(mip);
                int width = Math.max(1, pageSize >> mip);
                int cx = candidate.x >> mip;
                int cy = candidate.y >> mip;
                int gutter = Math.max(1, GUTTER >> mip);
                blit(surface0.get(mip), width, cx, cy, gutter, level.width(), level.height(), level.surface0());
                blit(normalAo.get(mip), width, cx, cy, gutter, level.width(), level.height(), level.normalAo());
                blit(surface1.get(mip), width, cx, cy, gutter, level.width(), level.height(), level.surface1());
            }
        }

        private static List<byte[]> allocate(int size, int mipCount, int r, int g, int b, int a) {
            List<byte[]> result = new ArrayList<>(mipCount);
            int width = size;
            for (int mip = 0; mip < mipCount; mip++) {
                byte[] values = new byte[width * width * 4];
                for (int i = 0; i < values.length; i += 4) {
                    values[i] = (byte) r;
                    values[i + 1] = (byte) g;
                    values[i + 2] = (byte) b;
                    values[i + 3] = (byte) a;
                }
                result.add(values);
                width = Math.max(1, width / 2);
            }
            return result;
        }

        private static void blit(byte[] dst, int dstWidth, int cx, int cy, int gutter,
                                 int srcWidth, int srcHeight, float[] src) {
            for (int dy = -gutter; dy < srcHeight + gutter; dy++) {
                int sy = Math.max(0, Math.min(srcHeight - 1, dy));
                int ty = cy + dy;
                if (ty < 0 || ty >= dstWidth) continue;
                for (int dx = -gutter; dx < srcWidth + gutter; dx++) {
                    int sx = Math.max(0, Math.min(srcWidth - 1, dx));
                    int tx = cx + dx;
                    if (tx < 0 || tx >= dstWidth) continue;
                    int si = (sy * srcWidth + sx) * 4;
                    int di = (ty * dstWidth + tx) * 4;
                    dst[di] = (byte) RtMaterialTextureData.unorm8(src[si]);
                    dst[di + 1] = (byte) RtMaterialTextureData.unorm8(src[si + 1]);
                    dst[di + 2] = (byte) RtMaterialTextureData.unorm8(src[si + 2]);
                    dst[di + 3] = (byte) RtMaterialTextureData.unorm8(src[si + 3]);
                }
            }
        }
    }

    /** One 512x512 tail mip atlas page (mip 0 only; sampled with clamped UV and explicit LOD 0). */
    private static final class TailPagePixels {
        final byte[] surface0;
        final byte[] normalAo;
        final byte[] surface1;

        TailPagePixels() {
            surface0 = PagePixels.allocate(TAIL_PAGE_SIZE, 1, 255, 0, 0, 0).get(0);
            normalAo = PagePixels.allocate(TAIL_PAGE_SIZE, 1, 128, 128, 255, 0).get(0);
            surface1 = PagePixels.allocate(TAIL_PAGE_SIZE, 1, 10, 10, 10, 0).get(0);
        }

        void write(Candidate candidate, List<RtMaterialTextureData.Level> levels) {
            for (int mip = TAIL_START_LOD; mip < levels.size(); mip++) {
                RtMaterialTextureData.Level level = levels.get(mip);
                int side = tailSide(candidate.tailLog2B, mip);
                int blockX = candidate.tailX + tailLevelOffset(candidate.tailLog2B, mip);
                int blockY = candidate.tailY;
                float[] s0 = level.width() == side && level.height() == side ? level.surface0()
                        : RtMaterialTextureData.resample(level.surface0(), level.width(), level.height(),
                                side, side, 4);
                float[] n = level.width() == side && level.height() == side ? level.normalAo()
                        : RtMaterialTextureData.resample(level.normalAo(), level.width(), level.height(),
                                side, side, 4);
                float[] s1 = level.width() == side && level.height() == side ? level.surface1()
                        : RtMaterialTextureData.resample(level.surface1(), level.width(), level.height(),
                                side, side, 4);
                blitBlock(surface0, blockX, blockY, side, s0);
                blitBlock(normalAo, blockX, blockY, side, n);
                blitBlock(surface1, blockX, blockY, side, s1);
            }
        }

        private static void blitBlock(byte[] dst, int blockX, int blockY, int side, float[] src) {
            for (int y = 0; y < side; y++) {
                int ty = blockY + y;
                if (ty < 0 || ty >= TAIL_PAGE_SIZE) continue;
                for (int x = 0; x < side; x++) {
                    int tx = blockX + x;
                    if (tx < 0 || tx >= TAIL_PAGE_SIZE) continue;
                    int si = (y * side + x) * 4;
                    int di = (ty * TAIL_PAGE_SIZE + tx) * 4;
                    dst[di] = (byte) RtMaterialTextureData.unorm8(src[si]);
                    dst[di + 1] = (byte) RtMaterialTextureData.unorm8(src[si + 1]);
                    dst[di + 2] = (byte) RtMaterialTextureData.unorm8(src[si + 2]);
                    dst[di + 3] = (byte) RtMaterialTextureData.unorm8(src[si + 3]);
                }
            }
        }
    }

    static List<TextureAtlasSprite> blockSprites() {
        TextureAtlas atlas = (TextureAtlas) Minecraft.getInstance().getTextureManager()
                .getTexture(TextureAtlas.LOCATION_BLOCKS);
        List<TextureAtlasSprite> sprites = ((TextureAtlasAccessor) atlas).caustica$sprites();
        return sprites != null ? sprites : List.of();
    }

    private static Map<Identifier, Integer> discoverEntityMaterialResources(
            List<TextureAtlasSprite> blockSprites, RtMaterialOverrides overrides) {
        Set<Identifier> blockNames = new HashSet<>();
        for (TextureAtlasSprite sprite : blockSprites) {
            if (sprite != null) blockNames.add(sprite.contents().name());
        }
        Map<Identifier, Integer> result = new LinkedHashMap<>();
        Map<Identifier, Resource> authored = Minecraft.getInstance().getResourceManager().listResources(
                "textures", id -> id.getPath().endsWith("_s.png") || id.getPath().endsWith("_n.png"));
        List<Identifier> ordered = new ArrayList<>(authored.keySet());
        ordered.sort(Comparator.comparing(Identifier::toString));
        for (Identifier material : ordered) {
            String path = material.getPath();
            boolean spec = path.endsWith("_s.png");
            String albedoPath = path.substring(0, path.length() - 6) + ".png";
            Identifier albedo = Identifier.fromNamespaceAndPath(material.getNamespace(), albedoPath);
            Identifier name = logicalTextureName(albedo);
            if (blockNames.contains(name) || !resourceExists(albedo)) continue;
            result.merge(albedo, spec ? RtMaterialRegistry.FEATURE_SPEC
                    : RtMaterialRegistry.FEATURE_NORMAL, (a, b) -> a | b);
        }
        // Also register any non-block sprite a rule targets, even lacking _s/_n, so overrides
        // (roughness/metalness/model, or an absolute emission.strength_cd_m2 once some other source
        // supplies emission) have a compiled Candidate/Entry to apply to.
        for (RtMaterialOverrides.Rule rule : overrides.rules()) {
            if (rule.block() != null || blockNames.contains(rule.sprite())) {
                continue;
            }
            Identifier albedo = textureLocation(rule.sprite());
            if (resourceExists(albedo)) {
                result.merge(albedo, 0, (a, b) -> a | b);
            }
        }
        return result;
    }

    private static Identifier sibling(Identifier name, String suffix) {
        return Identifier.fromNamespaceAndPath(name.getNamespace(), "textures/" + name.getPath() + suffix);
    }

    private static Identifier textureLocation(Identifier logicalName) {
        return Identifier.fromNamespaceAndPath(logicalName.getNamespace(),
                "textures/" + logicalName.getPath() + ".png");
    }

    /** Strip the {@code textures/} prefix and {@code .png} suffix shared by all material resource paths. */
    static Identifier logicalTextureName(Identifier textureLocation) {
        String path = textureLocation.getPath();
        if (path.startsWith("textures/")) path = path.substring("textures/".length());
        if (path.endsWith(".png")) path = path.substring(0, path.length() - 4);
        return Identifier.fromNamespaceAndPath(textureLocation.getNamespace(), path);
    }

    /** Full mip depth down to 1x1; main pages clamp sampling at MAX_VALID_LOD and tail pages cover the rest. */
    static int maxLodFor(int width, int height) {
        return 31 - Integer.numberOfLeadingZeros(Math.max(width, height));
    }

    /** Power-of-two side of the tail block that stores the level-4 mip (tail levels 4..maxLod). */
    static int tailBase(int width, int height) {
        int maxDim = Math.max(width, height);
        int level4 = Math.max(1, (maxDim + (1 << TAIL_START_LOD) - 1) >> TAIL_START_LOD);
        return nextPowerOfTwo(level4);
    }

    /** Side length in tail-page texels of a given tail mip level. */
    static int tailSide(int log2B, int mip) {
        int shift = Math.max(0, mip - TAIL_START_LOD);
        return Math.max(1, (1 << log2B) >> shift);
    }

    /** Horizontal offset within a sprite's tail strip of a given tail mip level. */
    static int tailLevelOffset(int log2B, int mip) {
        if (mip <= TAIL_START_LOD) return 0;
        int base = 1 << log2B;
        int shift = Math.min(mip - TAIL_START_LOD - 1, 30);
        return 2 * base - (base >> shift);
    }

    /** Pack a tail atlas reference into MaterialHeader.tailInfo; bit 31 marks the record present. */
    static int packTailInfo(int tailPageDelta, int tailX, int tailY, int log2B) {
        if (tailPageDelta < 0 || tailPageDelta > 0xFF || tailX < 0 || tailX > 0x1FF
                || tailY < 0 || tailY > 0x1FF || log2B < 0 || log2B > 0x1F) {
            throw new IllegalArgumentException("Invalid tail mip atlas coordinates");
        }
        return 0x80000000 | (tailPageDelta << 23) | (tailX << 14) | (tailY << 5) | log2B;
    }

    private static Identifier siblingTexture(Identifier albedo, String suffix) {
        String path = albedo.getPath();
        if (path.endsWith(".png")) path = path.substring(0, path.length() - 4);
        return Identifier.fromNamespaceAndPath(albedo.getNamespace(), path + suffix + ".png");
    }

    private static boolean resourceExists(Identifier location) {
        return Minecraft.getInstance().getResourceManager().getResource(location).isPresent();
    }

    private static NativeImage load(Identifier location) throws Exception {
        Optional<Resource> resource = Minecraft.getInstance().getResourceManager().getResource(location);
        if (resource.isEmpty()) return null;
        try (InputStream input = resource.get().open()) {
            return NativeImage.read(input);
        }
    }

    /**
     * Resolve a material source image's effective dimensions before page packing. PNG headers are
     * read directly so the layout pass does not decode every texture twice; unusual encodings fall
     * back to a full {@link NativeImage}.
     */
    private static int[] probeImageSize(Identifier location, boolean firstFrameOnly) {
        if (location == null) return null;
        Optional<Resource> resource = Minecraft.getInstance().getResourceManager().getResource(location);
        if (resource.isEmpty()) return null;
        try (InputStream input = resource.get().open()) {
            byte[] header = input.readNBytes(24);
            if (header.length == 24
                    && (header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G'
                    && header[4] == 0x0D && header[5] == 0x0A && header[6] == 0x1A && header[7] == 0x0A
                    && header[12] == 'I' && header[13] == 'H' && header[14] == 'D' && header[15] == 'R') {
                int width = readIntBigEndian(header, 16);
                int height = readIntBigEndian(header, 20);
                if (width > 0 && height > 0) {
                    return new int[]{width, firstFrameOnly ? Math.min(height, width) : height};
                }
            }
        } catch (Throwable ignored) {
            // Fall back to the shared decoder below.
        }
        try (NativeImage image = load(location)) {
            if (image == null || image.getWidth() <= 0 || image.getHeight() <= 0) return null;
            int width = image.getWidth();
            int height = image.getHeight();
            return new int[]{width, firstFrameOnly ? Math.min(height, width) : height};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int readIntBigEndian(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFF) << 24) | ((bytes[offset + 1] & 0xFF) << 16)
                | ((bytes[offset + 2] & 0xFF) << 8) | (bytes[offset + 3] & 0xFF);
    }

    static float inverseExtent(float extent) {
        return Math.abs(extent) > 1.0e-12f ? 1.0f / extent : 0.0f;
    }

    private static int nextPowerOfTwo(int value) {
        if (value <= 1) return 1;
        return 1 << (32 - Integer.numberOfLeadingZeros(value - 1));
    }

    private static int align(int value, int alignment) {
        return (value + alignment - 1) & -alignment;
    }

    // Synchronized: decode failures can now arrive from parallel workers.
    private synchronized void warnOnce(String message, Throwable throwable) {
        if (!loggedFailure) {
            loggedFailure = true;
            CausticaMod.LOGGER.warn(message, throwable);
        }
    }
}
