package turniplabs.distantadventures.lod.texture;

import net.minecraft.client.render.block.color.BlockColor;
import net.minecraft.client.render.block.color.BlockColorDispatcher;
import net.minecraft.client.render.block.model.BlockModel;
import net.minecraft.client.render.block.model.BlockModelDispatcher;
import net.minecraft.client.render.block.model.BlockModelStandard;
import net.minecraft.client.render.block.model.generic.BlockModelGeneric;
import net.minecraft.client.render.block.model.generic.BlockModelGenericGrass;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.BlockLogic;
import net.minecraft.core.block.BlockLogicSlab;
import net.minecraft.core.block.BlockLogicStairs;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.util.helper.Direction;
import net.minecraft.core.util.helper.Side;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.useless.dragonfly.data.block.mojang.CompiledBlockModelMojangData;
import org.useless.dragonfly.models.block.StaticBlockModel;
import turniplabs.distantadventures.lod.LodChunk;

import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Dynamic universal block texture registry, O(1) property bitfield cache, and GPU UV Lookup Table (LUT)
 * for Distant Adventures.
 *
 * <p><b>Distant Horizons Inspiration:</b> The concept of dynamically registering arbitrary block states
 * at runtime rather than maintaining a hardcoded block material list was inspired by Distant Horizons'
 * block render registry. The BTA 8.0.1 {@code BlockModelDispatcher} / Dragonfly JSON model extraction,
 * 32-bit per-block property bitmask cache, and 4×4096 {@code RGBA32F} GPU LUT encoding (including
 * {@code FLAG_TINT_NON_TOP} for snow-topped leaves and {@code FLAG_CLAMP_TOP_ROW} for 15/16 paths)
 * are clean-room implementations tailored to BTA 8.0.1.</p>
 *
 * <ul>
 *   <li>Lazily registers any {@code (blockId, metadata, snowy)} tuple encountered in live, {@code .mcr},
 *       or procedural chunks.</li>
 *   <li>Extracts exact TOP, BOTTOM, and SIDE atlas UV bounds from {@code TextureRegistry.worldAtlas}
 *       for standard blocks, Dragonfly JSON models, painted/colored variants, modded blocks, and
 *       100% of resource packs (auto-rebuilding on {@code TextureRegistry.reloadGeneration}).</li>
 *   <li>Uploads a compact {@code RGBA32F} 2D LUT texture (width=4, height=capacity) to OpenGL 4.1 Core
 *       so {@link turniplabs.distantadventures.lod.shader.LodSolidShader} resolves every block face via
 *       a single branchless {@code texelFetch}.</li>
 * </ul>
 */
public class BlockTextureRegistry {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final BlockTextureRegistry INSTANCE = new BlockTextureRegistry();

    public static BlockTextureRegistry getInstance() {
        return INSTANCE;
    }

    // LUT row flags packed into column 3's R channel (as integer bitmask in float)
    public static final int FLAG_TINT_TOP = 1 << 0;        // Modulate top face with biome/block vertex color * 1.744
    public static final int FLAG_TINT_ALL = 1 << 1;        // Modulate all faces with biome/block vertex color * 1.744 (leaves, foliage)
    public static final int FLAG_GRASS_SIDE = 1 << 2;      // Side face has color-masked/grayscale grass fringe over dirt
    public static final int FLAG_SNOWY_GRASS_SIDE = 1 << 3;// Side face has white snow fringe over dirt
    public static final int FLAG_CUTOUT = 1 << 4;          // Leaves / alpha-cutout textures
    public static final int FLAG_TRANSLUCENT = 1 << 5;     // Glass, ice, water, stained glass
    public static final int FLAG_EMISSIVE = 1 << 6;        // Glowing blocks (lava, glowstone, torches, lamps)
    public static final int FLAG_WATER = 1 << 7;           // BTA biome-tinted translucent water (exact Colorizers.water multiply)
    public static final int FLAG_CLAMP_TOP_ROW = 1 << 8;   // 15/16-tall path blocks: repeat top visible pixel row (v=1/16) on sides
    public static final int FLAG_TINT_NON_TOP = 1 << 9;    // Snow-topped leaves: untinted snow texture on TOP, biome-tinted leaves on sides & bottom

    public static final int MAX_ENTRIES = 4096;
    private static final int LUT_WIDTH = 4; // col 0: TOP uv4, col 1: BOTTOM uv4, col 2: SIDE uv4, col 3: (flags, alpha, 0, 0)
    public static final int MAX_BLOCK_IDS = 16384;

    // Precomputed O(1) per-blockId property bitfield (eliminates millions of String.toLowerCase().contains() calls!)
    // Bits 0..1:   renderType (LodChunk.RENDER_AIR..RENDER_TRANSLUCENT)
    // Bit  2:      PROP_GRASS
    // Bit  3:      PROP_LEAVES
    // Bit  4:      PROP_WATER
    // Bit  5:      PROP_ICE
    // Bit  6:      PROP_SNOW
    // Bit  7:      PROP_FLUID
    // Bit  8:      PROP_TRANSLUCENT
    // Bit  9:      PROP_CUTOUT
    // Bit  10:     PROP_PATH
    // Bit  11:     PROP_PATH_OR_FARMLAND
    // Bit  12:     PROP_STAIRS_OR_SLAB
    // Bit  13:     PROP_ROCK
    // Bit  14:     PROP_IGNORED_SMALL_PLANT
    // Bit  15:     PROP_IGNORES_META
    // Bit  16:     PROP_TALLGRASS_OR_FERN
    // Bits 17..20: lightEmission (0..15)
    // Bits 21..24: foliageSpecies (0..10)
    // Bit  25:     PROP_IS_LOG
    // Bit  31:     PROP_INITIALIZED
    public static final int PROP_RENDER_TYPE_MASK    = 0x3;
    public static final int PROP_GRASS               = 1 << 2;
    public static final int PROP_LEAVES              = 1 << 3;
    public static final int PROP_WATER               = 1 << 4;
    public static final int PROP_ICE                 = 1 << 5;
    public static final int PROP_SNOW                = 1 << 6;
    public static final int PROP_FLUID               = 1 << 7;
    public static final int PROP_TRANSLUCENT         = 1 << 8;
    public static final int PROP_CUTOUT              = 1 << 9;
    public static final int PROP_PATH                = 1 << 10;
    public static final int PROP_PATH_OR_FARMLAND    = 1 << 11;
    public static final int PROP_STAIRS_OR_SLAB      = 1 << 12;
    public static final int PROP_ROCK                = 1 << 13;
    public static final int PROP_IGNORED_SMALL_PLANT = 1 << 14;
    public static final int PROP_IGNORES_META        = 1 << 15;
    public static final int PROP_TALLGRASS_OR_FERN   = 1 << 16;
    public static final int SHIFT_LIGHT_EMISSION     = 17;
    public static final int SHIFT_FOLIAGE_SPECIES    = 21;
    public static final int PROP_IS_LOG              = 1 << 25;
    private static final int PROP_INITIALIZED        = 1 << 31;

    public static final int FOLIAGE_OAK              = 0;
    public static final int FOLIAGE_PINE             = 1;
    public static final int FOLIAGE_CHERRY           = 2;
    public static final int FOLIAGE_CHERRY_FLOWERING = 3;
    public static final int FOLIAGE_BIRCH            = 4;
    public static final int FOLIAGE_PALM             = 5;
    public static final int FOLIAGE_EUCALYPTUS       = 6;
    public static final int FOLIAGE_CACAO            = 7;
    public static final int FOLIAGE_THORN            = 8;
    public static final int FOLIAGE_SHRUB            = 9;
    public static final int FOLIAGE_RETRO            = 10;

    private static final int[] BLOCK_PROPS_CACHE = new int[MAX_BLOCK_IDS];

    public static int getBlockProps(int blockId) {
        if (blockId <= 0 || blockId >= MAX_BLOCK_IDS || blockId >= Blocks.blocksList.length) {
            return PROP_IGNORED_SMALL_PLANT;
        }
        int cached = BLOCK_PROPS_CACHE[blockId];
        if (cached < 0) { // Bit 31 (sign bit) == PROP_INITIALIZED
            return cached;
        }
        Block<?> b = Blocks.blocksList[blockId];
        if (b == null) {
            return PROP_IGNORED_SMALL_PLANT;
        }
        int computed = computeBlockProps(b);
        if (BlockModelDispatcher.getInstance() != null) {
            BLOCK_PROPS_CACHE[blockId] = computed;
        }
        return computed;
    }

    public static int getBlockProps(Block<?> b) {
        if (b == null) return PROP_IGNORED_SMALL_PLANT;
        int id = b.id();
        if (id > 0 && id < MAX_BLOCK_IDS) {
            int cached = BLOCK_PROPS_CACHE[id];
            if (cached < 0) return cached;
            int computed = computeBlockProps(b);
            if (BlockModelDispatcher.getInstance() != null) {
                BLOCK_PROPS_CACHE[id] = computed;
            }
            return computed;
        }
        return computeBlockProps(b);
    }

    public static int getRenderTypeFast(int blockId) {
        return getBlockProps(blockId) & PROP_RENDER_TYPE_MASK;
    }

    public static int getLightEmissionFast(int blockId) {
        return (getBlockProps(blockId) >>> SHIFT_LIGHT_EMISSION) & 0xF;
    }

    public static int getFoliageSpeciesFast(int blockId) {
        return (getBlockProps(blockId) >>> SHIFT_FOLIAGE_SPECIES) & 0xF;
    }

    private static int computeBlockProps(Block<?> b) {
        int props = PROP_INITIALIZED;
        String key = b.getKey();
        String lk = (key != null) ? key.toLowerCase() : "";

        // Small clutter plants
        boolean ignoredSmallPlant = false;
        if (b != Blocks.LAYER_SNOW && !lk.isEmpty()) {
            ignoredSmallPlant = lk.contains("tallgrass") || lk.contains("flower") || lk.contains("rose")
                    || lk.contains("dandelion") || lk.contains("sapling") || lk.contains("mushroom")
                    || lk.contains("deadbush") || lk.contains("fern") || lk.contains("spinifex")
                    || lk.contains("algae") || lk.contains("vine") || lk.contains("torch")
                    || lk.contains("wire") || lk.contains("rail") || lk.contains("button")
                    || lk.contains("lever") || lk.contains("pressure") || lk.contains("sign")
                    || lk.contains("cobweb") || lk.contains("fire") || lk.contains("sugar")
                    || lk.contains("reed") || lk.contains("crops") || lk.contains("wheat")
                    || lk.contains("seaweed") || lk.contains("marigold") || lk.contains("heather")
                    || lk.contains("orchid") || lk.contains("tulip") || lk.contains("daisy");
        }
        if (ignoredSmallPlant) props |= PROP_IGNORED_SMALL_PLANT;

        boolean grass = (b == Blocks.GRASS || b == Blocks.GRASS_RETRO || b == Blocks.GRASS_SCORCHED)
                || (lk.contains("grass") && !lk.contains("tall") && !lk.contains("dead") && !lk.contains("path"));
        if (grass) props |= PROP_GRASS;

        if (lk.contains("tallgrass") || lk.contains("fern")) props |= PROP_TALLGRASS_OR_FERN;

        boolean leaves = lk.contains("leaves") || lk.contains("leaf");
        if (!leaves && b.namespaceId() != null) {
            String nid = b.namespaceId().toString().toLowerCase();
            leaves = nid.contains("leaves") || nid.contains("leaf");
        }
        if (leaves) props |= PROP_LEAVES;

        boolean water = (b == Blocks.FLUID_WATER_STILL || b == Blocks.FLUID_WATER_FLOWING)
                || lk.contains("fluid.water") || lk.contains(".water");
        if (water) props |= PROP_WATER;

        boolean ice = (b == Blocks.ICE || b == Blocks.PERMAICE)
                || lk.contains("ice") || lk.contains("permaice");
        if (ice) props |= PROP_ICE;

        boolean snow = (b == Blocks.BLOCK_SNOW || b == Blocks.LAYER_SNOW) || lk.contains("snow");
        if (snow) props |= PROP_SNOW;

        boolean fluid = (b == Blocks.FLUID_WATER_STILL || b == Blocks.FLUID_WATER_FLOWING
                || b == Blocks.FLUID_LAVA_STILL || b == Blocks.FLUID_LAVA_FLOWING
                || b == Blocks.FLUID_ACID_FLOWING)
                || lk.contains("fluid.") || lk.contains("water") || lk.contains("lava");
        if (fluid) props |= PROP_FLUID;

        boolean path = (b == Blocks.PATH_DIRT) || lk.contains("path");
        if (path) props |= PROP_PATH;

        boolean pathOrFarmland = path || (b == Blocks.FARMLAND_DIRT) || lk.contains("farmland");
        if (pathOrFarmland) props |= PROP_PATH_OR_FARMLAND;

        BlockLogic logic = b.getLogic();
        boolean stairsOrSlab = (logic instanceof BlockLogicStairs || logic instanceof BlockLogicSlab)
                || lk.contains("stairs") || lk.contains("slab");
        if (stairsOrSlab) props |= PROP_STAIRS_OR_SLAB;

        boolean rock = lk.contains("stone") || lk.contains("basalt") || lk.contains("limestone")
                || lk.contains("granite") || lk.contains("slate") || lk.contains("marble")
                || lk.contains("sandstone") || lk.contains("cobble");
        if (rock) props |= PROP_ROCK;

        if (lk.contains("log") || lk.contains("wood")) props |= PROP_IS_LOG;

        boolean translucent = false;
        if (b != Blocks.PERMAICE) {
            if (water || ice || lk.contains("glass") || lk.contains("portal") || lk.contains("slime")) {
                translucent = true;
            } else {
                try {
                    BlockModelDispatcher disp = BlockModelDispatcher.getInstance();
                    if (disp != null) {
                        BlockModel<?> model = disp.getDispatch(b);
                        if (model != null && model.renderLayer() == 1) {
                            translucent = true;
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }
        if (translucent) props |= PROP_TRANSLUCENT;

        boolean cutout = leaves || lk.contains("mesh") || lk.contains("grate") || lk.contains("bars")
                || lk.contains("spawner") || lk.contains("trapdoor") || lk.contains("door");
        if (cutout) props |= PROP_CUTOUT;

        boolean metaMatters = lk.contains("painted") || lk.contains("wool") || lk.contains("cloth")
                || lk.contains("lamp") || lk.contains("stained") || lk.contains("glass")
                || lk.contains("slab") || lk.contains("stairs") || lk.contains("brick")
                || lk.contains("plank") || lk.contains("plaster") || lk.contains("flower")
                || lk.contains("log") || lk.contains("leaves") || lk.contains("sandstone")
                || lk.contains("stone") || lk.contains("chest") || lk.contains("furnace");
        if (!metaMatters && (b == Blocks.GRASS || b == Blocks.DIRT || b == Blocks.SAND || b == Blocks.GRAVEL
                || b == Blocks.BLOCK_SNOW || b == Blocks.ICE || b == Blocks.BEDROCK)) {
            props |= PROP_IGNORES_META;
        }

        int emit = Math.min(15, Math.max(0, b.lightEmission()));
        props |= (emit << SHIFT_LIGHT_EMISSION);

        int species = FOLIAGE_OAK;
        if (lk.contains("pine") || lk.contains("spruce") || lk.contains("taiga") || lk.contains("boreal")) {
            species = FOLIAGE_PINE;
        } else if (lk.contains("cherry")) {
            species = lk.contains("flowering") ? FOLIAGE_CHERRY_FLOWERING : FOLIAGE_CHERRY;
        } else if (lk.contains("birch")) {
            species = FOLIAGE_BIRCH;
        } else if (lk.contains("palm")) {
            species = FOLIAGE_PALM;
        } else if (lk.contains("eucalyptus")) {
            species = FOLIAGE_EUCALYPTUS;
        } else if (lk.contains("cacao")) {
            species = FOLIAGE_CACAO;
        } else if (lk.contains("thorn")) {
            species = FOLIAGE_THORN;
        } else if (lk.contains("shrub")) {
            species = FOLIAGE_SHRUB;
        } else if (lk.contains("retro")) {
            species = FOLIAGE_RETRO;
        }
        props |= (species << SHIFT_FOLIAGE_SPECIES);

        // Classify renderType (matches LodChunk.classifyRenderType 1:1)
        int renderType;
        if (ignoredSmallPlant) {
            renderType = LodChunk.RENDER_AIR;
        } else if (b == Blocks.PERMAICE) {
            renderType = LodChunk.RENDER_OPAQUE;
        } else if (water || ice) {
            renderType = LodChunk.RENDER_TRANSLUCENT;
        } else if (leaves) {
            renderType = LodChunk.RENDER_CUTOUT;
        } else if (translucent) {
            renderType = LodChunk.RENDER_TRANSLUCENT;
        } else if (cutout) {
            renderType = LodChunk.RENDER_CUTOUT;
        } else if (fluid || pathOrFarmland) {
            renderType = LodChunk.RENDER_OPAQUE;
        } else if (stairsOrSlab) {
            Block<?> model = (logic instanceof BlockLogicStairs) ? ((BlockLogicStairs) logic).modelBlock
                    : ((logic instanceof BlockLogicSlab) ? ((BlockLogicSlab) logic).modelBlock : null);
            renderType = (model != null && (getBlockProps(model) & PROP_TRANSLUCENT) != 0)
                    ? LodChunk.RENDER_TRANSLUCENT : LodChunk.RENDER_OPAQUE;
        } else if (b.solid() || b.isSolidRender() || b.isCubeShaped()) {
            renderType = LodChunk.RENDER_OPAQUE;
        } else {
            renderType = LodChunk.RENDER_AIR;
        }
        props |= (renderType & PROP_RENDER_TYPE_MASK);

        return props;
    }

    public static class Entry {
        public final int texId;
        public final int blockId;
        public final int meta;
        public final boolean snowy;
        public float[] topUv;    // uMin, vMin, uMax, vMax
        public float[] bottomUv; // uMin, vMin, uMax, vMax
        public float[] sideUv;   // uMin, vMin, uMax, vMax
        public int flags;
        public float baseAlpha;
        public boolean resolvedOnAtlas;

        Entry(int texId, int blockId, int meta, boolean snowy) {
            this.texId = texId;
            this.blockId = blockId;
            this.meta = meta;
            this.snowy = snowy;
            this.topUv = new float[4];
            this.bottomUv = new float[4];
            this.sideUv = new float[4];
            this.flags = 0;
            this.baseAlpha = 1.0f;
            this.resolvedOnAtlas = false;
        }
    }

    private final Map<Integer, Integer> keyToTexId = new ConcurrentHashMap<>();
    // Lock-free O(1) fast-path for (meta == 0 && !snowy) — covers ~98% of all meshing lookups with zero boxing!
    private final int[] simpleTexIdCache = new int[MAX_BLOCK_IDS];
    private final List<Entry> entries = new ArrayList<>();
    private int lutTextureId = 0;
    private int uploadedEntryCount = 0;
    private int lastAtlasGen = -1;
    private volatile boolean lutDirty = true;

    private static volatile Field dragonflyCompiledField = null;
    private static volatile boolean reflectionChecked = false;

    private BlockTextureRegistry() {
        // Entry 0: Untextured flat fallback
        entries.add(new Entry(0, 0, 0, false));
    }

    private static int makeKey(int blockId, int meta, boolean snowy) {
        return ((blockId & 0x3FFF) << 9) | ((meta & 0xFF) << 1) | (snowy ? 1 : 0);
    }

    /**
     * Returns (and lazily registers) a compact 16-bit texture ID for any (blockId, meta, snowy) state.
     * Safe to call from off-thread mesh workers! Actual OpenGL LUT upload happens on the render thread.
     */
    public int getOrRegister(int blockId, int meta, boolean snowy) {
        if (blockId <= 0 || blockId >= Blocks.blocksList.length || Blocks.blocksList[blockId] == null) {
            return 0;
        }
        int props = getBlockProps(blockId);
        // Normalize snowy flag: meaningful for grass blocks AND snow-topped leaf blocks
        boolean effSnowy = snowy && (props & (PROP_GRASS | PROP_LEAVES)) != 0;
        // Normalize metadata for blocks whose appearance doesn't depend on rotation/unused bits
        int effMeta = ((props & PROP_IGNORES_META) != 0) ? 0 : (meta & 0xFF);

        // Lock-free O(1) zero-boxing fast path for default non-snowy meta=0 blocks
        if (effMeta == 0 && !effSnowy && blockId < MAX_BLOCK_IDS) {
            int fast = simpleTexIdCache[blockId];
            if (fast > 0) {
                return fast;
            }
        }

        int key = makeKey(blockId, effMeta, effSnowy);

        Integer existing = keyToTexId.get(key);
        if (existing != null) {
            if (effMeta == 0 && !effSnowy && blockId < MAX_BLOCK_IDS) {
                simpleTexIdCache[blockId] = existing;
            }
            return existing;
        }

        Block<?> block = Blocks.blocksList[blockId];
        synchronized (this) {
            existing = keyToTexId.get(key);
            if (existing != null) {
                return existing;
            }
            if (entries.size() >= MAX_ENTRIES) {
                return 0;
            }
            int newId = entries.size();
            Entry entry = new Entry(newId, blockId, effMeta, effSnowy);
            resolveEntryMetadata(entry, block);
            entries.add(entry);
            keyToTexId.put(key, newId);
            if (effMeta == 0 && !effSnowy && blockId < MAX_BLOCK_IDS) {
                simpleTexIdCache[blockId] = newId;
            }
            lutDirty = true;
            return newId;
        }
    }

    public Entry getEntry(int texId) {
        if (texId < 0 || texId >= entries.size()) {
            return entries.get(0);
        }
        return entries.get(texId);
    }

    /**
     * O(1) cached classification helpers (zero String allocations, zero hardcoded legacy numeric IDs).
     */
    public static boolean isGrassBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_GRASS) != 0;
    }

    public static boolean isPathBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_PATH) != 0;
    }

    public static boolean isGrassBlock(int blockId) {
        return (getBlockProps(blockId) & PROP_GRASS) != 0;
    }

    public static boolean isLeavesBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_LEAVES) != 0;
    }

    public static boolean isLeavesBlock(int blockId) {
        return (getBlockProps(blockId) & PROP_LEAVES) != 0;
    }

    public static boolean isWaterBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_WATER) != 0;
    }

    public static boolean isWaterBlock(int blockId) {
        return (getBlockProps(blockId) & PROP_WATER) != 0;
    }

    public static boolean isIceBlock(int blockId) {
        return (getBlockProps(blockId) & PROP_ICE) != 0;
    }

    public static boolean isFluidBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_FLUID) != 0;
    }

    public static boolean isIceBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_ICE) != 0;
    }

    public static boolean isSnowBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_SNOW) != 0;
    }

    public static boolean isTranslucentBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_TRANSLUCENT) != 0;
    }

    public static boolean isCutoutBlock(Block<?> b) {
        return b != null && (getBlockProps(b) & PROP_CUTOUT) != 0;
    }

    private void resolveEntryMetadata(Entry entry, Block<?> block) {
        int flags = 0;
        float alpha = 1.0f;

        boolean grass = isGrassBlock(block);
        boolean leaves = isLeavesBlock(block);
        boolean water = isWaterBlock(block);
        boolean path = isPathBlock(block);
        boolean translucent = isTranslucentBlock(block);
        boolean cutout = isCutoutBlock(block);

        if (grass) {
            if (entry.snowy) {
                flags |= FLAG_SNOWY_GRASS_SIDE;
            } else {
                flags |= FLAG_TINT_TOP | FLAG_GRASS_SIDE;
            }
        } else if (leaves) {
            if (entry.snowy) {
                // Snow-topped leaves: pure texture-pack snow on TOP face, normal biome-tinted leaves on sides & bottom
                flags |= FLAG_TINT_NON_TOP | FLAG_CUTOUT;
            } else {
                flags |= FLAG_TINT_ALL | FLAG_CUTOUT;
            }
        } else if (water) {
            flags |= FLAG_WATER | FLAG_TRANSLUCENT;
        } else if (path) {
            flags |= FLAG_CLAMP_TOP_ROW;
        } else if (cutout) {
            flags |= FLAG_CUTOUT;
        } else {
            // Check if block has a dynamic colormap tint (e.g. grass path, fern, pine, overlays)
            String k = (block.getKey() != null) ? block.getKey().toLowerCase() : "";
            if (k.contains("fern") || k.contains("vine") || k.contains("algae")) {
                flags |= FLAG_TINT_ALL;
            }
        }

        if (translucent) {
            flags |= FLAG_TRANSLUCENT;
            String k = (block.getKey() != null) ? block.getKey().toLowerCase() : "";
            if (water) {
                alpha = 0.62f; // Exact DynamicTextureWaterStill mean alpha (~158/255)
            } else if (block == Blocks.PERMAICE) {
                alpha = 1.0f;  // permaice.png is opaque (alpha = 255)
            } else if (isIceBlock(block)) {
                alpha = 0.624f; // Exact BTA ice.png alpha (159/255)
            } else if (k.contains("glass")) {
                alpha = 0.55f;
            } else {
                alpha = 0.72f;
            }
        }

        if (block.lightEmission() > 0) {
            flags |= FLAG_EMISSIVE;
        }

        entry.flags = flags;
        entry.baseAlpha = alpha;
        resolveAtlasUvs(entry, block);
        // For non-water translucent blocks (ice, stained glass, etc.), sample actual texture alpha from active pack!
        if (translucent && !water && entry.resolvedOnAtlas) {
            float sampledAlpha = sampleAtlasIconMeanAlpha(entry.topUv);
            if (sampledAlpha > 0.05f) {
                entry.baseAlpha = sampledAlpha;
            }
        }
    }

    private static float sampleAtlasIconMeanAlpha(float[] uvBounds) {
        if (uvBounds == null || uvBounds.length < 4 || uvBounds[2] <= uvBounds[0] || uvBounds[3] <= uvBounds[1]) {
            return -1.0f;
        }
        try {
            if (TextureRegistry.worldAtlas == null || TextureRegistry.worldAtlas.colorImage == null) return -1.0f;
            java.awt.image.BufferedImage img = TextureRegistry.worldAtlas.colorImage;
            int w = img.getWidth();
            int h = img.getHeight();
            int x0 = Math.max(0, Math.min(w - 1, (int) Math.floor(uvBounds[0] * w)));
            int y0 = Math.max(0, Math.min(h - 1, (int) Math.floor(uvBounds[1] * h)));
            int x1 = Math.max(x0 + 1, Math.min(w, (int) Math.ceil(uvBounds[2] * w)));
            int y1 = Math.max(y0 + 1, Math.min(h, (int) Math.ceil(uvBounds[3] * h)));
            long sumA = 0;
            int count = 0;
            for (int py = y0; py < y1; py++) {
                for (int px = x0; px < x1; px++) {
                    int a = (img.getRGB(px, py) >>> 24) & 0xFF;
                    if (a > 8) {
                        sumA += a;
                        count++;
                    }
                }
            }
            if (count > 0) {
                return (float) (sumA / (double) count / 255.0);
            }
        } catch (Throwable ignored) {}
        return -1.0f;
    }

    private void resolveAtlasUvs(Entry entry, Block<?> block) {
        if (TextureRegistry.worldAtlas == null) {
            entry.resolvedOnAtlas = false;
            return;
        }
        try {
            if (isGrassBlock(block)) {
                if (entry.snowy) {
                    float[] snowTop = getIconBoundsByKey("minecraft:block/block_snow");
                    float[] snowySide = getIconBoundsByKey("minecraft:block/grass/snowy_side");
                    if (snowySide == null) snowySide = getIconBoundsByKey("block/grass/snowy_side");
                    if (snowySide == null) snowySide = getIconBoundsByKey("minecraft:block/grass_snowy/side");
                    if (snowySide == null) snowySide = extractSnowyGrassSideFromModel(block);
                    float[] dirt = getIconBoundsByKey("minecraft:block/dirt");
                    copyBounds(entry.topUv, snowTop != null ? snowTop : resolveFaceBounds(block, Side.TOP, 0));
                    copyBounds(entry.sideUv, snowySide != null ? snowySide : resolveFaceBounds(block, Side.NORTH, 0));
                    copyBounds(entry.bottomUv, dirt != null ? dirt : entry.sideUv);
                } else {
                    float[] top = getIconBoundsByKey("minecraft:block/grass/top");
                    float[] side = getIconBoundsByKey("minecraft:block/grass/side");
                    float[] dirt = getIconBoundsByKey("minecraft:block/dirt");
                    if (block == Blocks.GRASS_RETRO) {
                        float[] rt = getIconBoundsByKey("minecraft:block/grass_retro/top");
                        float[] rs = getIconBoundsByKey("minecraft:block/grass_retro/side");
                        if (rt != null) top = rt;
                        if (rs != null) side = rs;
                    } else if (block == Blocks.GRASS_SCORCHED) {
                        float[] st = getIconBoundsByKey("minecraft:block/grass_scorched/top");
                        float[] ss = getIconBoundsByKey("minecraft:block/grass_scorched/side");
                        if (st != null) top = st;
                        if (ss != null) side = ss;
                    }
                    copyBounds(entry.topUv, top != null ? top : resolveFaceBounds(block, Side.TOP, 0));
                    copyBounds(entry.sideUv, side != null ? side : resolveFaceBounds(block, Side.NORTH, 0));
                    copyBounds(entry.bottomUv, dirt != null ? dirt : resolveFaceBounds(block, Side.BOTTOM, 0));
                }
                entry.resolvedOnAtlas = true;
                return;
            }

            float[] top = resolveFaceBounds(block, Side.TOP, entry.meta);
            float[] bottom = resolveFaceBounds(block, Side.BOTTOM, entry.meta);
            float[] side = resolveFaceBounds(block, Side.NORTH, entry.meta);
            if (side == null) side = resolveFaceBounds(block, Side.SOUTH, entry.meta);
            if (side == null) side = resolveFaceBounds(block, Side.EAST, entry.meta);
            if (side == null) side = top;
            if (top == null) top = side;
            if (bottom == null) bottom = top != null ? top : side;

            if (isLeavesBlock(block) && entry.snowy) {
                float[] snowTop = getIconBoundsByKey("minecraft:block/block_snow");
                if (snowTop == null && Blocks.BLOCK_SNOW != null) {
                    snowTop = resolveFaceBounds(Blocks.BLOCK_SNOW, Side.TOP, 0);
                }
                if (snowTop != null) {
                    top = snowTop;
                }
            }

            copyBounds(entry.topUv, top);
            copyBounds(entry.bottomUv, bottom);
            copyBounds(entry.sideUv, side);
            entry.resolvedOnAtlas = true;
        } catch (Throwable t) {
            LOGGER.debug("Failed to resolve atlas UVs for block {} meta {}: {}", block.getKey(), entry.meta, t.getMessage());
            entry.resolvedOnAtlas = false;
        }
    }

    private static void copyBounds(float[] dst, float[] src) {
        if (src != null && src.length >= 4) {
            dst[0] = src[0];
            dst[1] = src[1];
            dst[2] = src[2];
            dst[3] = src[3];
        } else {
            dst[0] = 0f;
            dst[1] = 0f;
            dst[2] = 0f;
            dst[3] = 0f;
        }
    }

    private static float[] iconToBounds(IconCoordinate icon) {
        if (icon != null && icon.parentAtlas == TextureRegistry.worldAtlas && icon.getIconUMax() > icon.getIconUMin()) {
            return new float[]{
                    (float) icon.getIconUMin(),
                    (float) icon.getIconVMin(),
                    (float) icon.getIconUMax(),
                    (float) icon.getIconVMax()
            };
        }
        return null;
    }

    private static float[] getIconBoundsByKey(String key) {
        try {
            if (TextureRegistry.hasTexture(key)) {
                return iconToBounds(TextureRegistry.getTexture(key));
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static float[] extractSnowyGrassSideFromModel(Block<?> block) {
        try {
            BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
            if (dispatcher == null) return null;
            BlockModel<?> model = dispatcher.getDispatch(block);
            if (model instanceof BlockModelGenericGrass) {
                BlockModelGenericGrass<?> bmg = (BlockModelGenericGrass<?>) model;
                if (bmg.snowy != null) {
                    IconCoordinate icon = extractIconFromStaticModel(bmg.snowy, Side.NORTH);
                    if (icon != null) return iconToBounds(icon);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static float[] resolveFaceBounds(Block<?> block, Side side, int meta) {
        BlockModelDispatcher dispatcher = BlockModelDispatcher.getInstance();
        if (dispatcher == null) return null;
        try {
            BlockModel<?> model = dispatcher.getDispatch(block);
            if (model == null) return null;

            IconCoordinate icon = null;
            if (model instanceof BlockModelStandard) {
                icon = ((BlockModelStandard<?>) model).getBlockTextureFromSideAndMetadata(side, meta);
            } else if (model instanceof BlockModelGeneric) {
                BlockModelGeneric<?> generic = (BlockModelGeneric<?>) model;
                StaticBlockModel sm = null;
                try {
                    sm = generic.getModelFromData(meta);
                } catch (Throwable ignored) {}
                if (sm == null) sm = generic.staticModel;
                if (sm != null) {
                    icon = extractIconFromStaticModel(sm, side);
                }
            }

            if (icon == null) {
                icon = model.getParticleTexture(side, meta);
            }
            if (icon == null && meta != 0) {
                if (model instanceof BlockModelStandard) {
                    icon = ((BlockModelStandard<?>) model).getBlockTextureFromSideAndMetadata(side, 0);
                }
                if (icon == null) {
                    icon = model.getParticleTexture(side, 0);
                }
            }
            return iconToBounds(icon);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static IconCoordinate extractIconFromStaticModel(StaticBlockModel sm, Side side) {
        if (sm == null) return null;
        // 1. Inspect Dragonfly compiled model elements & named texture map
        try {
            if (!reflectionChecked) {
                reflectionChecked = true;
                Class<?> cur = sm.getClass();
                while (cur != null && cur != Object.class) {
                    try {
                        Field f = cur.getDeclaredField("compiled");
                        f.setAccessible(true);
                        dragonflyCompiledField = f;
                        break;
                    } catch (NoSuchFieldException ignored) {
                        cur = cur.getSuperclass();
                    }
                }
            }
            Object comp = null;
            if (dragonflyCompiledField != null && dragonflyCompiledField.getDeclaringClass().isInstance(sm)) {
                comp = dragonflyCompiledField.get(sm);
            } else {
                // Fallback for different StaticBlockModel subclass
                Class<?> cur = sm.getClass();
                while (cur != null && cur != Object.class) {
                    try {
                        Field f = cur.getDeclaredField("compiled");
                        f.setAccessible(true);
                        comp = f.get(sm);
                        break;
                    } catch (NoSuchFieldException ignored) {
                        cur = cur.getSuperclass();
                    }
                }
            }
            if (comp instanceof CompiledBlockModelMojangData) {
                CompiledBlockModelMojangData cb = (CompiledBlockModelMojangData) comp;
                Direction targetDir = sideToDirection(side);

                // Check compiled elements for an exact face match first
                if (cb.elements != null) {
                    for (CompiledBlockModelMojangData.C_Element el : cb.elements) {
                        if (el != null && el.directions != null && el.textures != null) {
                            for (int i = 0; i < el.directions.length && i < el.textures.length; i++) {
                                if (el.directions[i] == targetDir && el.textures[i] != null) {
                                    return el.textures[i];
                                }
                            }
                        }
                    }
                    // For side faces, try any horizontal direction
                    if (side != Side.TOP && side != Side.BOTTOM) {
                        for (CompiledBlockModelMojangData.C_Element el : cb.elements) {
                            if (el != null && el.directions != null && el.textures != null) {
                                for (int i = 0; i < el.directions.length && i < el.textures.length; i++) {
                                    Direction d = el.directions[i];
                                    if ((d == Direction.NORTH || d == Direction.SOUTH || d == Direction.EAST || d == Direction.WEST)
                                            && el.textures[i] != null) {
                                        return el.textures[i];
                                    }
                                }
                            }
                        }
                    }
                }

                // Fallback to named texture keys
                if (cb.textures != null) {
                    String[] keys;
                    if (side == Side.TOP) {
                        keys = new String[]{"up", "top", "end", "all", "texture", "particle"};
                    } else if (side == Side.BOTTOM) {
                        keys = new String[]{"down", "bottom", "end", "all", "texture", "particle"};
                    } else {
                        keys = new String[]{"north", "side", "front", "south", "east", "west", "all", "texture", "particle"};
                    }
                    for (String k : keys) {
                        IconCoordinate ic = cb.textures.get(k);
                        if (ic != null) return ic;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 2. Fallback to StaticBlockModel particle icon
        try {
            return sm.getParticle(side);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Direction sideToDirection(Side side) {
        if (side == Side.TOP) return Direction.UP;
        if (side == Side.BOTTOM) return Direction.DOWN;
        if (side == Side.NORTH) return Direction.NORTH;
        if (side == Side.SOUTH) return Direction.SOUTH;
        if (side == Side.WEST) return Direction.WEST;
        return Direction.EAST;
    }

    /**
     * Ensures the GPU RGBA32F LUT texture is created and synchronized with the latest
     * TextureRegistry atlas generation and registered block states. Must be called on render thread!
     */
    public synchronized int ensureGpuLutSynced() {
        int curGen = TextureRegistry.reloadGeneration;
        boolean atlasReloaded = (curGen != lastAtlasGen);

        if (atlasReloaded && TextureRegistry.worldAtlas != null) {
            lastAtlasGen = curGen;
            for (int i = 1; i < entries.size(); i++) {
                Entry e = entries.get(i);
                if (e.blockId > 0 && e.blockId < Blocks.blocksList.length && Blocks.blocksList[e.blockId] != null) {
                    resolveAtlasUvs(e, Blocks.blocksList[e.blockId]);
                }
            }
            lutDirty = true;
            uploadedEntryCount = 0;
        }

        if (lutTextureId == 0) {
            lutTextureId = GL41.glGenTextures();
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, lutTextureId);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_MIN_FILTER, GL41.GL_NEAREST);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_MAG_FILTER, GL41.GL_NEAREST);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_WRAP_S, GL41.GL_CLAMP_TO_EDGE);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_WRAP_T, GL41.GL_CLAMP_TO_EDGE);
            // Pre-allocate and ZERO-INITIALIZE full MAX_ENTRIES height so unused rows never contain
            // uninitialized GPU VRAM / NaN floats and incremental sub-uploads never reallocate VRAM.
            FloatBuffer zeroBuf = MemoryUtil.memCallocFloat(LUT_WIDTH * MAX_ENTRIES * 4);
            try {
                GL41.glTexImage2D(GL41.GL_TEXTURE_2D, 0, GL41.GL_RGBA32F, LUT_WIDTH, MAX_ENTRIES, 0,
                        GL41.GL_RGBA, GL41.GL_FLOAT, zeroBuf);
            } finally {
                MemoryUtil.memFree(zeroBuf);
            }
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, 0);
            lutDirty = true;
            uploadedEntryCount = 0;
        }

        if (lutDirty || uploadedEntryCount < entries.size()) {
            // Re-resolve any entries registered off-thread before worldAtlas was ready
            if (TextureRegistry.worldAtlas != null) {
                for (int i = Math.max(1, uploadedEntryCount); i < entries.size(); i++) {
                    Entry e = entries.get(i);
                    if (!e.resolvedOnAtlas && e.blockId > 0 && e.blockId < Blocks.blocksList.length && Blocks.blocksList[e.blockId] != null) {
                        resolveAtlasUvs(e, Blocks.blocksList[e.blockId]);
                    }
                }
            }

            int startRow = lutDirty ? 0 : uploadedEntryCount;
            int rowCount = entries.size() - startRow;
            if (rowCount > 0) {
                FloatBuffer fb = MemoryUtil.memAllocFloat(rowCount * LUT_WIDTH * 4);
                try {
                    for (int i = startRow; i < entries.size(); i++) {
                        Entry e = entries.get(i);
                        // col 0: TOP uv4
                        fb.put(e.topUv[0]).put(e.topUv[1]).put(e.topUv[2]).put(e.topUv[3]);
                        // col 1: BOTTOM uv4
                        fb.put(e.bottomUv[0]).put(e.bottomUv[1]).put(e.bottomUv[2]).put(e.bottomUv[3]);
                        // col 2: SIDE uv4
                        fb.put(e.sideUv[0]).put(e.sideUv[1]).put(e.sideUv[2]).put(e.sideUv[3]);
                        // col 3: flags, baseAlpha, 0, 0
                        fb.put((float) e.flags).put(e.baseAlpha).put(0.0f).put(0.0f);
                    }
                    fb.flip();

                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, lutTextureId);
                    GL41.glTexSubImage2D(GL41.GL_TEXTURE_2D, 0, 0, startRow, LUT_WIDTH, rowCount,
                            GL41.GL_RGBA, GL41.GL_FLOAT, fb);
                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, 0);
                } finally {
                    MemoryUtil.memFree(fb);
                }

                uploadedEntryCount = entries.size();
                lutDirty = false;
                if (atlasReloaded) {
                    LOGGER.info("BlockTextureRegistry: Synced {} dynamic block texture entries to GPU LUT (atlas gen {})",
                            entries.size(), curGen);
                }
            }
        }

        return lutTextureId;
    }

    /**
     * Checks if a BlockColorDispatcher exists and actually tints this block/meta (used by color resolution).
     */
    public static boolean hasBlockColorTint(Block<?> block, int meta) {
        if (block == null) return false;
        if (isGrassBlock(block) || isLeavesBlock(block)) return true;
        try {
            BlockColor color = BlockColorDispatcher.getInstance().getDispatch(block);
            if (color != null) {
                int fb = color.getFallbackColor(block.id(), meta);
                return fb != -1 && fb != 0 && fb != 0xFFFFFF;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
