package turniplabs.distantadventures.lod;

import com.mojang.nbt.NbtIo;
import com.mojang.nbt.tags.CompoundTag;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScreenPhotoMode;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.LightmapHelper;
import net.minecraft.client.render.LoadingScreenRenderer;
import net.minecraft.client.render.RenderGlobal;
import net.minecraft.client.render.camera.ICamera;
import net.minecraft.client.render.culling.CameraFrustum;
import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.CompareFunc;
import net.minecraft.client.render.renderer.CullFace;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.Shaders;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.terrain.ChunkRenderer;
import net.minecraft.client.render.texture.Texture;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.world.WorldClient;
import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.entity.player.Player;
import net.minecraft.core.enums.LightLayer;
import net.minecraft.core.net.command.TextFormatting;
import net.minecraft.core.world.chunk.Chunk;
import net.minecraft.core.world.chunk.reader.ChunkReader;
import net.minecraft.core.world.chunk.reader.ChunkReaderLegacy;
import net.minecraft.core.world.chunk.reader.ChunkReaderVersion1;
import net.minecraft.core.world.chunk.reader.ChunkReaderVersion2;
import net.minecraft.core.world.chunk.reader.ChunkReaderVersion3;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.core.world.save.LevelStorage;
import net.minecraft.core.world.save.mcregion.RegionFileCache;
import net.minecraft.core.world.season.Season;
import org.joml.FrustumIntersection;
import org.lwjgl.opengl.GL41;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.procedural.ProceduralLodGenerator;
import turniplabs.distantadventures.lod.shader.LodSolidShader;
import turniplabs.distantadventures.lod.shader.LodWaterShader;
import turniplabs.distantadventures.lod.storage.LodDiskCache;
import turniplabs.distantadventures.lod.stylized.FastTerrainSampler;
import turniplabs.distantadventures.lod.stylized.DistantAuroraLodRenderer;
import turniplabs.distantadventures.lod.stylized.FlatOceanLodRenderer;
import turniplabs.distantadventures.lod.stylized.LowPolyTriangleLodRenderer;
import turniplabs.distantadventures.lod.stylized.MultiplaneLodRenderer;
import turniplabs.distantadventures.lod.texture.BlockTextureRegistry;
import turniplabs.distantadventures.mixin.ChunkRendererAccessor;
import turniplabs.distantadventures.mixin.RenderGlobalAccessor;

import java.io.DataInputStream;
import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Central coordinator and lifecycle manager for the Distant Adventures hybrid LOD engine.
 *
 * <p>Orchestrates all three rendering layers, background generation/meshing pools, disk cache I/O,
 * vanilla chunk readiness tracking, underground visibility gating, and Isometric Photo Mode support:</p>
 * <ul>
 *   <li><b>Layer 1 &amp; 2 (3D Multi-Span Voxel LODs):</b> Streams 8×8 chunk {@link LodRegion}s
 *       radially around the camera from {@link LodDiskCache}, existing {@code .mcr} world saves
 *       (preserving player builds and legacy worldgen), or {@link ProceduralLodGenerator}. Renders
 *       using dual {@link LodSolidShader} passes (Fast Early-Z Opaque for distant solid regions +
 *       Standard Masked/Cutout/Translucent for border regions) with optional rise/sink animations.</li>
 *   <li><b>Layer 3 (Stylized Horizon — Multiplane Rings or CDLOD Low-Poly):</b> Coordinates either
 *       {@link MultiplaneLodRenderer} or {@link LowPolyTriangleLodRenderer} seamlessly beyond the
 *       voxel LOD boundary (or directly from the vanilla edge when Voxel LODs are shrunk to 0)
 *       with synchronized dive-and-rise handoffs.</li>
 *   <li><b>Distant Ocean &amp; Pre-Sky Transition Wall:</b> Drives {@link FlatOceanLodRenderer}
 *       with real-time adaptive radii computed from the closest uncompiled vanilla chunk, including
 *       frozen ocean ice and Glacier Voronoi snow sheets.</li>
 *   <li><b>Dimension, Underground, Zoom &amp; Photo Mode Guards:</b> Strictly scoped to the Overworld
 *       ({@code dim == 0}), suppresses LOD draw calls when enclosed underground (exempting ocean
 *       swimming), scales voxel LOD detail dynamically on BTA {@code C}-key zoom (inspired by Distant
 *       Horizons' {@code LodQuadTree} zoom scaling), and integrates with BTA's Isometric Photo Mode.</li>
 * </ul>
 */
public class LodManager {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final LodManager INSTANCE = new LodManager();

    public static LodManager getInstance() {
        return INSTANCE;
    }

    private final Map<Long, LodRegion> regionMap = new ConcurrentHashMap<>();
    private final Queue<PendingUpload> pendingUploads = new ConcurrentLinkedQueue<>();
    private final List<LodRegion> visibleRegionsThisFrame = new ArrayList<>();
    private final List<LodRegion> nearMaskedRegionsThisFrame = new ArrayList<>();
    private final List<LodRegion> fastOpaqueRegionsThisFrame = new ArrayList<>();
    private final List<LodRegion> translucentRegionsThisFrame = new ArrayList<>();
    private final Set<Long> inFlightRegions = ConcurrentHashMap.newKeySet();

    // Per-frame monotonic counter & cached per-frame values (zero per-frame reflection/allocations!)
    private long renderFrameCounter = 0L;
    private long lastLightFrame = -1L;
    private final float[] frameLightRgb = new float[]{1.0f, 1.0f, 1.0f};
    private long lastUndergroundFrame = -1L;
    private int lastUgBx = Integer.MIN_VALUE;
    private int lastUgBy = Integer.MIN_VALUE;
    private int lastUgBz = Integer.MIN_VALUE;
    private boolean lastUgEnclosed = false;
    private long lastUgQueryMs = 0L;
    private TilePos cachedUgEyePos = null;
    private TilePos cachedUgAbovePos = null;
    private volatile boolean adaptiveOceanDirty = true;

    // Debounced block-modification & disk-save tracking
    private final Map<Long, Chunk> dirtyModifiedChunks = new ConcurrentHashMap<>();
    private final Set<Long> dirtySaveRegions = ConcurrentHashMap.newKeySet();
    private long lastModifiedDrainMs = 0L;
    private long lastDiskFlushMs = 0L;

    // Dedicated lock around BTA's non-thread-safe RegionFileCache
    private final Object mcrIoLock = new Object();

    // Monotonic session ID to invalidate in-flight worker/mesher tasks across world switches
    private final AtomicLong worldSessionId = new AtomicLong(0L);

    private final DistantAdventuresConfig config = DistantAdventuresConfig.getInstance();
    private LodDiskCache diskCache = null;
    private volatile WorldClient currentWorld = null;
    public volatile int seaLevel = 64;
    private volatile File currentDimDir = null;
    private volatile ProceduralLodGenerator proceduralGenerator = null;

    private int scanTickCounter = 0;
    private int lastCamRx = Integer.MIN_VALUE;
    private int lastCamRz = Integer.MIN_VALUE;
    private double lastScanX = Double.NaN;
    private double lastScanZ = Double.NaN;
    private Season lastSeason = null;
    private Boolean lastSmoothLighting = null;

    // Underground enclosure visibility state (1.0 = above ground / underwater / cave mouth; 0.0 = enclosed deep underground)
    private volatile float undergroundVisibility = 1.0f;
    private long lastUndergroundUpdateMs = 0L;

    // Adaptive ocean transition ring & wall radii (Issue 7)
    private float adaptiveOuterRadius = -1.0f;
    private float adaptiveInnerRadius = -1.0f;
    private long lastAdaptiveScanMs = 0L;

    // Per-frame cached RenderGlobal / camera snapshot for zero-overhead 0-frame-lag chunk handoff
    private ChunkRenderer[] frameRenderers = null;
    private int frameXChunks = 0;
    private int frameYChunks = 0;
    private int frameZChunks = 0;
    private double frameCamX = 0.0;
    private double frameCamY = 0.0;
    private double frameCamZ = 0.0;
    private FrustumIntersection frameFrustum = null;

    // Lean CPU-respecting thread pools: keep physical cores free for Minecraft's render & server threads while moving!
    private final int maxWorkerThreads = Math.max(1, Math.min(config.workerThreads, Math.max(1, Runtime.getRuntime().availableProcessors() / 2 - 1)));
    private final ExecutorService workerPool = Executors.newFixedThreadPool(
            maxWorkerThreads,
            r -> {
                Thread t = new Thread(r, "DistantAdventures-Worker");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
    );

    private final AtomicInteger activeMeshTasks = new AtomicInteger(0);
    private final ExecutorService meshPool = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 4)),
            r -> {
                Thread t = new Thread(r, "DistantAdventures-Mesher");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY + 1);
                return t;
            }
    );

    private int renderedRegionsLastFrame = 0;
    private volatile boolean isScanningDisk = false;
    private double lastVanillaRadius = -1.0;

    private float zoomMagnification = 1.0f;
    private final long startTimeMs = System.currentTimeMillis();

    // Live fog telemetry for F3 debug overlay (updated by FogManagerMixin)
    private volatile String activeFogWeather = "Clear";
    private volatile float activeFogEndBlocks = 0.0f;
    private volatile float activeFogSeverity = 0.0f;

    public void setActiveFogDebugInfo(String weatherLabel, float fogEndBlocks, float severity) {
        this.activeFogWeather = (weatherLabel != null) ? weatherLabel : "Clear";
        this.activeFogEndBlocks = fogEndBlocks;
        this.activeFogSeverity = severity;
    }

    public String getActiveFogSummary() {
        int endM = Math.round(activeFogEndBlocks);
        if (config.weatherFogSync) {
            return "Weather Sync (" + activeFogWeather + ", " + endM + "m)";
        }
        return "Always Slight (" + endM + "m)";
    }

    private static class PendingUpload {
        final LodRegion region;
        final LodRegion.PreparedMesh mesh;
        final long sessionId;

        PendingUpload(LodRegion region, LodRegion.PreparedMesh mesh, long sessionId) {
            this.region = region;
            this.mesh = mesh;
            this.sessionId = sessionId;
        }
    }

    private LodManager() {}

    public void beginFrame() {
        renderFrameCounter++;
    }

    public long getWorldSessionId() {
        return worldSessionId.get();
    }

    /**
     * Overworld-only dimension guard: other dimensions (Nether, Paradise, etc.) render pure vanilla with no LODs.
     */
    public boolean isActiveDimension() {
        WorldClient w = this.currentWorld;
        return w != null && (w.dimension == null || w.dimension.id == 0);
    }

    public boolean isPhotoModeActive() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.currentScreen instanceof ScreenPhotoMode;
    }

    public boolean isActiveForRendering() {
        if (!config.enabled || !isActiveDimension()) return false;
        if (isPhotoModeActive() && !config.photoModeLodsEnabled) return false;
        return true;
    }

    public float getUndergroundVisibility() {
        return undergroundVisibility;
    }

    public float getAdaptiveOuterRadius() {
        return adaptiveOuterRadius;
    }

    public float getZoomMagnification() {
        return zoomMagnification;
    }

    public void setZoomMagnification(float zoomMagnification) {
        this.zoomMagnification = Math.max(1.0f, zoomMagnification);
    }

    public float getRenderTimeSeconds() {
        return (float) ((System.currentTimeMillis() - startTimeMs) / 1000.0);
    }

    public boolean isEnabled() {
        return config.enabled;
    }

    public void setEnabled(boolean enabled) {
        config.enabled = enabled;
        config.save();
        LOGGER.info("Distant Adventures LOD enabled: {}", enabled);
    }

    public void toggle() {
        setEnabled(!config.enabled);
    }

    public int getLodRenderDistanceBlocks() {
        return config.getEffectiveHorizonBlocks(getVanillaRadiusBlocks());
    }

    public void setLodRenderDistanceBlocks(int blocks) {
        config.maxRenderDistance = blocks;
        config.clampAndNormalizeDistances();
        config.save();
        applyDistanceConfigChange();
    }

    public void cycleDistance() {
        config.cycleDistance();
        applyDistanceConfigChange();
    }

    /**
     * Applies distance/preset/layer configuration changes cleanly without wiping the disk cache.
     * Re-evaluates LOD steps, ocean transition radii, and multiplane/flat-ocean geometry immediately.
     */
    public void applyDistanceConfigChange() {
        config.clampAndNormalizeDistances();
        config.save();
        adaptiveOceanDirty = true;
        lastCamRx = Integer.MIN_VALUE;
        lastCamRz = Integer.MIN_VALUE;
        lastScanX = Double.NaN;
        lastScanZ = Double.NaN;
        for (LodRegion region : regionMap.values()) {
            region.markDirty();
        }
        MultiplaneLodRenderer.getInstance().invalidateAndRebuild();
        LowPolyTriangleLodRenderer.getInstance().invalidateAndRebuild();
        FlatOceanLodRenderer.getInstance().invalidateAndRebuild();
        DistantAuroraLodRenderer.getInstance().invalidateAndRebuild();
    }

    public float getFarClipPlane() {
        return Math.max(16384.0f, getLodRenderDistanceBlocks() * 4.0f);
    }

    public int getChunkCount() {
        int total = 0;
        for (LodRegion reg : regionMap.values()) {
            total += reg.getChunkCount();
        }
        return total;
    }

    public int getRegionCount() {
        return regionMap.size();
    }

    public int getRenderedRegionsLastFrame() {
        return renderedRegionsLastFrame;
    }

    public boolean isScanningDisk() {
        return isScanningDisk;
    }

    public LodChunk getChunk(int cx, int cz) {
        LodRegion reg = getRegion(cx >> 3, cz >> 3);
        return (reg != null) ? reg.getChunk(cx & 7, cz & 7) : null;
    }

    public LodChunk getChunk(long key) {
        int cx = (int) (key >> 32);
        int cz = (int) key;
        return getChunk(cx, cz);
    }

    public LodRegion getRegion(int rx, int rz) {
        long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
        return regionMap.get(rKey);
    }

    public boolean hasChunk(int cx, int cz) {
        LodRegion reg = getRegion(cx >> 3, cz >> 3);
        return reg != null && reg.hasChunk(cx, cz);
    }

    /**
     * Marks adjacent cardinal regions dirty ONLY if they have already been meshed without this neighbor present!
     * Eliminates 4-5x redundant full-region re-meshes as neighboring regions stream in!
     */
    private void notifyNeighborRegionsDirty(int rx, int rz) {
        LodRegion n = getRegion(rx, rz - 1);
        if (n != null) n.markDirtyIfMissingNeighbor(LodRegion.NEIGHBOR_S);
        LodRegion s = getRegion(rx, rz + 1);
        if (s != null) s.markDirtyIfMissingNeighbor(LodRegion.NEIGHBOR_N);
        LodRegion w = getRegion(rx - 1, rz);
        if (w != null) w.markDirtyIfMissingNeighbor(LodRegion.NEIGHBOR_E);
        LodRegion e = getRegion(rx + 1, rz);
        if (e != null) e.markDirtyIfMissingNeighbor(LodRegion.NEIGHBOR_W);
    }

    private static void setChunkDirtyFlag(Chunk chunk, boolean queued) {
        if (chunk instanceof ChunkDirtyFlag) {
            ((ChunkDirtyFlag) chunk).distantAdventures$setDirtyQueued(queued);
        }
    }

    public void onChunkLoaded(Chunk chunk) {
        if (chunk == null || chunk.world == null) return;
        if (chunk.world.dimension != null && chunk.world.dimension.id != 0) return;

        try {
            int cx = chunk.pos.x();
            int cz = chunk.pos.z();
            long chunkKey = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);

            if (chunk.world instanceof WorldClient) {
                int rx = cx >> 3;
                int rz = cz >> 3;
                LodRegion reg = getRegion(rx, rz);
                if (reg != null) {
                    reg.setChunkLoaded(cx & 7, cz & 7, true);
                }
            }

            // Defer extraction to the time-budgeted queue (1.5 ms/frame) instead of stalling the main thread
            // synchronously for 25+ chunks every time the player crosses a chunk boundary!
            LodChunk existing = getChunk(cx, cz);
            if (existing == null || !existing.isRealData || !chunk.isTerrainPopulated) {
                setChunkDirtyFlag(chunk, true);
                dirtyModifiedChunks.put(chunkKey, chunk);
            }
        } catch (Throwable t) {
            LOGGER.error("Distant Adventures: Safe-caught exception in onChunkLoaded(" + chunk.pos.x() + ", " + chunk.pos.z() + ")", t);
        }
    }

    public void onChunkUnloaded(Chunk chunk) {
        if (chunk == null || chunk.world == null) return;

        try {
            if (chunk.world instanceof WorldClient) {
                int cx = chunk.pos.x();
                int cz = chunk.pos.z();
                long chunkKey = (((long) cx) << 32) | (cz & 0xFFFFFFFFL);

                boolean hadPendingMod = (dirtyModifiedChunks.remove(chunkKey) != null);
                int rx = cx >> 3;
                int rz = cz >> 3;
                long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
                LodRegion reg = regionMap.get(rKey);

                // Re-extract final decorated state right before unload so newly decorated snow/ice/trees
                // and player edits are NEVER dropped when flying away!
                LodChunk existing = (reg != null) ? reg.getChunk(cx & 7, cz & 7) : null;
                if (chunk.world.dimension == null || chunk.world.dimension.id == 0) {
                    if (hadPendingMod || existing == null || !existing.isRealData) {
                        LodChunk finalChunk = new LodChunk(cx, cz);
                        finalChunk.extractFrom(chunk, chunk.isTerrainPopulated, false);
                        if (reg == null) {
                            reg = regionMap.computeIfAbsent(rKey, k -> new LodRegion(rx, rz));
                        }
                        reg.putChunk(finalChunk);
                        if (chunk.isTerrainPopulated && config.diskCacheEnabled && diskCache != null) {
                            dirtySaveRegions.add(rKey);
                        }
                    }
                }

                if (reg != null) {
                    reg.setChunkLoaded(cx & 7, cz & 7, false);
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("Distant Adventures: Safe-caught exception in onChunkUnloaded: {}", t.getMessage());
        }
    }

    /**
     * Debounced modification hook: prevents flooding workerPool with full 256-column scans & GZIP disk writes
     * on every fluid tick, redstone update, or leaf decay!
     */
    private void queueNeighborRefresh(net.minecraft.core.world.World world, int ncx, int ncz) {
        try {
            if (world.isChunkLoaded(ncx, ncz)) {
                Chunk nc = world.getChunkFromChunkCoords(ncx, ncz);
                if (nc != null && nc.isLoaded) {
                    if (nc instanceof ChunkDirtyFlag && ((ChunkDirtyFlag) nc).distantAdventures$isDirtyQueued()) {
                        return;
                    }
                    long nKey = (((long) ncx) << 32) | (ncz & 0xFFFFFFFFL);
                    setChunkDirtyFlag(nc, true);
                    dirtyModifiedChunks.put(nKey, nc);
                }
            }
        } catch (Throwable ignored) {}
    }

    public void onChunkModified(Chunk chunk) {
        if (chunk == null || chunk.world == null) return;
        if (chunk.world.dimension != null && chunk.world.dimension.id != 0) return;
        if (chunk instanceof ChunkDirtyFlag) {
            ChunkDirtyFlag f = (ChunkDirtyFlag) chunk;
            if (f.distantAdventures$isDirtyQueued()) return; // 1-ns zero-allocation guard!
            f.distantAdventures$setDirtyQueued(true);
        }
        long chunkKey = (((long) chunk.pos.x()) << 32) | (chunk.pos.z() & 0xFFFFFFFFL);
        dirtyModifiedChunks.put(chunkKey, chunk);
    }

    private static boolean hasSnowOrIceSurface(LodChunk lodChunk) {
        if (lodChunk == null) return false;
        int iceId = (Blocks.ICE != null) ? Blocks.ICE.id() : -1;
        for (int i = 0; i < 256; i++) {
            if (lodChunk.hasSnowCover[i]) return true;
            if (iceId > 0 && (lodChunk.blockIds[i] & 0x3FFF) == iceId) return true;
        }
        return false;
    }

    private void processDebouncedUpdates() {
        long now = System.currentTimeMillis();

        // Smooth every-frame 1.5ms time-budgeted extraction (max 3 chunks/frame):
        // eliminates 100ms single-frame stutters while flying across chunks yet keeps pace at 120+ chunks/sec!
        if (!dirtyModifiedChunks.isEmpty()) {
            long startNs = System.nanoTime();
            int processed = 0;
            Iterator<Map.Entry<Long, Chunk>> it = dirtyModifiedChunks.entrySet().iterator();
            while (it.hasNext() && processed < 3) {
                if (processed > 0 && (System.nanoTime() - startNs) >= 1_500_000L) break;
                Map.Entry<Long, Chunk> entry = it.next();
                it.remove();
                Chunk chunk = entry.getValue();
                if (chunk == null) continue;
                setChunkDirtyFlag(chunk, false);
                if (!chunk.isLoaded) continue;
                int cx = chunk.pos.x();
                int cz = chunk.pos.z();
                long chunkKey = entry.getKey();

                try {
                    LodChunk prev = getChunk(cx, cz);
                    boolean wasPopulated = (prev != null && prev.isRealData);
                    LodChunk lodChunk = new LodChunk(cx, cz);
                    boolean populated = chunk.isTerrainPopulated;
                    lodChunk.extractFrom(chunk, populated, true);

                    int rx = cx >> 3;
                    int rz = cz >> 3;
                    long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
                    boolean isNewRegion = !regionMap.containsKey(rKey);
                    LodRegion reg = regionMap.computeIfAbsent(rKey, k -> new LodRegion(rx, rz));
                    reg.putChunk(lodChunk);
                    if (isNewRegion) {
                        notifyNeighborRegionsDirty(rx, rz);
                    } else {
                        // If modified chunk sits on a region border, notify adjacent region too
                        int lx = cx & 7;
                        int lz = cz & 7;
                        if (lz == 0) { LodRegion nb = getRegion(rx, rz - 1); if (nb != null) nb.markDirty(); }
                        if (lz == 7) { LodRegion nb = getRegion(rx, rz + 1); if (nb != null) nb.markDirty(); }
                        if (lx == 0) { LodRegion nb = getRegion(rx - 1, rz); if (nb != null) nb.markDirty(); }
                        if (lx == 7) { LodRegion nb = getRegion(rx + 1, rz); if (nb != null) nb.markDirty(); }
                    }
                    if (populated && config.diskCacheEnabled && diskCache != null) {
                        dirtySaveRegions.add(rKey);
                    }
                    // Only refresh +X/+Z neighbors when this chunk actually carries snow/ice (clears transient border ice patches
                    // without quadrupling chunk extraction work in non-frozen biomes!)
                    if (!wasPopulated && populated && chunk.world instanceof WorldClient && hasSnowOrIceSurface(lodChunk)) {
                        queueNeighborRefresh(chunk.world, cx + 1, cz);
                        queueNeighborRefresh(chunk.world, cx, cz + 1);
                        queueNeighborRefresh(chunk.world, cx + 1, cz + 1);
                    }
                } catch (Throwable t) {
                    LOGGER.error("Distant Adventures: Safe-caught exception in processDebouncedUpdates(" + cx + ", " + cz + ")", t);
                }
                processed++;
            }
        }

        // Flush dirty regions to disk cache asynchronously at most once every 2.5 seconds
        if (!dirtySaveRegions.isEmpty() && config.diskCacheEnabled && diskCache != null && now - lastDiskFlushMs >= 2500L) {
            lastDiskFlushMs = now;
            final long session = worldSessionId.get();
            final LodDiskCache cache = this.diskCache;
            List<LodRegion> toSave = new ArrayList<>();
            Iterator<Long> it = dirtySaveRegions.iterator();
            while (it.hasNext() && toSave.size() < 8) {
                long rKey = it.next();
                it.remove();
                LodRegion reg = regionMap.get(rKey);
                if (reg != null) toSave.add(reg);
            }
            if (!toSave.isEmpty()) {
                workerPool.submit(() -> {
                    if (session != worldSessionId.get()) return;
                    for (LodRegion reg : toSave) {
                        if (session != worldSessionId.get()) return;
                        cache.saveRegion(reg);
                    }
                });
            }
        }
    }

    // =========================================================================
    // VANILLA CHUNK COMPILATION READINESS DETECTION
    // =========================================================================

    private static volatile Field chunkRenderersField = null;
    private static volatile Field xChunksField = null;
    private static volatile Field yChunksField = null;
    private static volatile Field zChunksField = null;
    private static volatile boolean reflectionInitialized = false;

    private static void initReflection() {
        if (reflectionInitialized) return;
        synchronized (LodManager.class) {
            if (reflectionInitialized) return;
            try {
                chunkRenderersField = RenderGlobal.class.getDeclaredField("chunkRenderers");
                chunkRenderersField.setAccessible(true);
                xChunksField = RenderGlobal.class.getDeclaredField("xChunks");
                xChunksField.setAccessible(true);
                yChunksField = RenderGlobal.class.getDeclaredField("yChunks");
                yChunksField.setAccessible(true);
                zChunksField = RenderGlobal.class.getDeclaredField("zChunks");
                zChunksField.setAccessible(true);
            } catch (Throwable t) {
                LOGGER.error("Failed to reflect RenderGlobal fields", t);
            }
            reflectionInitialized = true;
        }
    }

    private static volatile Field crCompiledField = null;
    private static volatile Field crPosField = null;
    private static volatile boolean crReflectionInitialized = false;

    private static void initCrReflection() {
        if (crReflectionInitialized) return;
        synchronized (LodManager.class) {
            if (crReflectionInitialized) return;
            try {
                crCompiledField = ChunkRenderer.class.getDeclaredField("compiled");
                crCompiledField.setAccessible(true);
                crPosField = ChunkRenderer.class.getDeclaredField("pos");
                crPosField.setAccessible(true);
            } catch (Throwable t) {
                LOGGER.error("Failed to reflect ChunkRenderer fields", t);
            }
            crReflectionInitialized = true;
        }
    }

    private ChunkRenderer[] getRenderers(RenderGlobal rg) {
        if (((Object) rg) instanceof RenderGlobalAccessor) {
            try { return ((RenderGlobalAccessor) (Object) rg).getChunkRenderers(); } catch (Throwable ignored) {}
        }
        initReflection();
        if (chunkRenderersField != null) {
            try { return (ChunkRenderer[]) chunkRenderersField.get(rg); } catch (Throwable ignored) {}
        }
        return null;
    }

    private int getXChunks(RenderGlobal rg) {
        if (((Object) rg) instanceof RenderGlobalAccessor) {
            try { return ((RenderGlobalAccessor) (Object) rg).getXChunks(); } catch (Throwable ignored) {}
        }
        initReflection();
        if (xChunksField != null) {
            try { return xChunksField.getInt(rg); } catch (Throwable ignored) {}
        }
        return 0;
    }

    private int getYChunks(RenderGlobal rg) {
        if (((Object) rg) instanceof RenderGlobalAccessor) {
            try { return ((RenderGlobalAccessor) (Object) rg).getYChunks(); } catch (Throwable ignored) {}
        }
        initReflection();
        if (yChunksField != null) {
            try { return yChunksField.getInt(rg); } catch (Throwable ignored) {}
        }
        return 0;
    }

    private int getZChunks(RenderGlobal rg) {
        if (((Object) rg) instanceof RenderGlobalAccessor) {
            try { return ((RenderGlobalAccessor) (Object) rg).getZChunks(); } catch (Throwable ignored) {}
        }
        initReflection();
        if (zChunksField != null) {
            try { return zChunksField.getInt(rg); } catch (Throwable ignored) {}
        }
        return 0;
    }

    private TilePos getRendererPos(ChunkRenderer renderer) {
        if (renderer instanceof ChunkRendererAccessor) {
            try { return ((ChunkRendererAccessor) renderer).getPos(); } catch (Throwable ignored) {}
        }
        initCrReflection();
        if (crPosField != null) {
            try { return (TilePos) crPosField.get(renderer); } catch (Throwable ignored) {}
        }
        return null;
    }

    private boolean isRendererCompiled(ChunkRenderer renderer) {
        if (renderer instanceof ChunkRendererAccessor) {
            try { return ((ChunkRendererAccessor) renderer).isCompiled(); } catch (Throwable ignored) {}
        }
        initCrReflection();
        if (crCompiledField != null) {
            try { return crCompiledField.getBoolean(renderer); } catch (Throwable ignored) {}
        }
        return false;
    }

    public boolean isChunkRendered(int cx, int cz) {
        return isChunkRendered(cx, cz, getChunk(cx, cz));
    }

    /**
     * Exact frame-synchronized detection of whether BTA's TerrainRendererMultiDraw actually rendered
     * chunk column (cx, cz) on THIS frame.
     *
     * Fixes both moving-chunk transition glitches:
     * 1. Zero double-water bright ocean flashes: performs instant 0-frame atomic handoff (no legacy 3s delay),
     *    and uses RenderGlobal's actual ChunkRenderer state rather than activeClientLoadedChunks (since BTA keeps
     *    drawing compiled chunks until resortChunks recycles them).
     * 2. Zero disappearing chunks: checks EVERY vertical section in [minSec..maxSec] covering the chunk's visible
     *    surface/ocean span (never early-breaking on bedrock y=0), and checks renderer.visible for in-frustum
     *    non-empty sections (since ChunkRendererMultiDraw.rebuild() runs AFTER RenderGlobal.cull(), leaving
     *    visible == false until the next frame when BTA actually draws it).
     */
    public boolean isChunkRendered(int cx, int cz, LodChunk lodChunk) {
        ChunkRenderer[] renderers = this.frameRenderers;
        int xChunks = this.frameXChunks;
        int yChunks = this.frameYChunks;
        int zChunks = this.frameZChunks;
        if (renderers == null || xChunks <= 0 || yChunks <= 0 || zChunks <= 0) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.renderGlobal == null) return false;
            renderers = getRenderers(mc.renderGlobal);
            xChunks = getXChunks(mc.renderGlobal);
            yChunks = getYChunks(mc.renderGlobal);
            zChunks = getZChunks(mc.renderGlobal);
            if (renderers == null || xChunks <= 0 || yChunks <= 0 || zChunks <= 0) return false;
        }

        int targetX = cx << 4;
        int targetZ = cz << 4;

        int xRem = cx % xChunks;
        if (xRem < 0) xRem += xChunks;
        int zRem = cz % zChunks;
        if (zRem < 0) zRem += zChunks;

        int minSec = 0;
        int maxSec = yChunks - 1;
        if (lodChunk != null) {
            int seaTop = Math.max(0, this.seaLevel - 1);
            // Use exact lowest solid surface / seabed Y (never stops at seaLevel - 32 on deep BTA 8.0.1 oceans!)
            // so solid LOD seabed NEVER hides before vanilla compiles deep ocean floor sections (eliminates sky bleed!)
            int minSolidY = lodChunk.getMinSolidSurfaceY();
            int minY = Math.max(0, Math.min(lodChunk.minHeight, minSolidY) - 1);
            int maxY = Math.max(seaTop, Math.min(255, lodChunk.maxHeight));
            minSec = Math.max(0, minY >> 4);
            maxSec = Math.min(yChunks - 1, maxY >> 4);
        }

        FrustumIntersection frustum = this.frameFrustum;
        double camX = this.frameCamX;
        double camY = this.frameCamY;
        double camZ = this.frameCamZ;

        boolean anyNonEmpty = false;
        int zStride = zRem * yChunks;
        for (int y = minSec; y <= maxSec; y++) {
            int index = (zStride + y) * xChunks + xRem;
            if (index < 0 || index >= renderers.length) return false;
            ChunkRenderer renderer = renderers[index];
            if (renderer == null) return false;

            TilePos pos = getRendererPos(renderer);
            if (pos == null || pos.x != targetX || pos.z != targetZ) {
                return false;
            }
            if (!isRendererCompiled(renderer)) {
                return false;
            }
            if (!renderer.isEmpty()) {
                anyNonEmpty = true;
                if (!renderer.visible) {
                    if (frustum == null) {
                        return false;
                    }
                    // Test slightly inset 15x15x15 box against camera frustum (strictly inside ChunkRenderer.bb's +-6 padding)
                    float minX = (float) (targetX - camX) + 0.5f;
                    float minY = (float) ((y << 4) - camY) + 0.5f;
                    float minZ = (float) (targetZ - camZ) + 0.5f;
                    if (frustum.testAab(minX, minY, minZ, minX + 15.0f, minY + 15.0f, minZ + 15.0f)) {
                        return false;
                    }
                }
            }
        }

        return anyNonEmpty;
    }

    /**
     * Exact per-chunk translucent water/ice readiness check: returns true on the EXACT frame BTA's
     * vanilla TerrainRendererMultiDraw begins drawing the sea-level translucent pass (pass 1) for chunk (cx, cz),
     * EVEN while deeper underwater seabed sections are still compiling!
     * Eliminates double-blended bright cyan-blue 16x16 water squares along the compiling chunk frontier while
     * keeping solid LOD seabed alive underneath vanilla water until the ocean floor finishes compiling.
     */
    public boolean isChunkTranslucentRendered(int cx, int cz, LodChunk lodChunk) {
        ChunkRenderer[] renderers = this.frameRenderers;
        int xChunks = this.frameXChunks;
        int yChunks = this.frameYChunks;
        int zChunks = this.frameZChunks;
        if (renderers == null || xChunks <= 0 || yChunks <= 0 || zChunks <= 0) {
            return false;
        }
        // Only apply early sea-level translucent masking to chunks that actually reach sea level (oceans/rivers/coasts)
        if (lodChunk != null && lodChunk.minHeight > this.seaLevel) {
            return false;
        }

        int seaSec = Math.max(0, Math.min(yChunks - 1, (this.seaLevel - 1) >> 4));
        int xRem = cx % xChunks;
        if (xRem < 0) xRem += xChunks;
        int zRem = cz % zChunks;
        if (zRem < 0) zRem += zChunks;

        int index = (zRem * yChunks + seaSec) * xChunks + xRem;
        if (index < 0 || index >= renderers.length) return false;
        ChunkRenderer seaRenderer = renderers[index];
        if (seaRenderer == null) return false;

        TilePos pos = getRendererPos(seaRenderer);
        if (pos == null || pos.x != (cx << 4) || pos.z != (cz << 4)) {
            return false;
        }
        // Pass 1 (bit 1 = mask 2) is translucent terrain in BTA's ChunkRenderer; emptyBitSet bit clear means
        // pass 1 geometry is uploaded, and visible == true means BTA literally just drew vanilla water this frame!
        return isRendererCompiled(seaRenderer) && seaRenderer.visible && (seaRenderer.emptyBitSet & 2) == 0;
    }

    // =========================================================================
    // WORLD LIFECYCLE & STAGED LOADING SCREEN PROGRESS BARS (Issues 8 & 9)
    // =========================================================================

    public void onWorldLoad(WorldClient world) {
        onWorldLoad(world, null, null);
    }

    public void onWorldLoad(WorldClient world, Player player, LoadingScreenRenderer loadingScreen) {
        if (world == null) {
            clear();
            return;
        }
        // Only clear if switching directly from another active world without HEAD clear
        if (this.currentWorld != null && this.currentWorld != world) {
            clear();
        }

        this.currentWorld = world;

        // Overworld-only dimension guard: keep Nether, Paradise, etc. with no LODs!
        if (!isActiveDimension()) {
            clear();
            this.currentWorld = world;
            LOGGER.info("Distant Adventures: Non-Overworld dimension ({}) detected; LODs disabled for this dimension.",
                    (world.dimension != null ? world.dimension.id : "unknown"));
            return;
        }

        final long session = worldSessionId.get();
        this.seaLevel = (world.getWorldType() != null) ? world.getWorldType().getOceanY() : 64;
        this.undergroundVisibility = 1.0f;
        this.adaptiveOuterRadius = -1.0f;
        this.adaptiveInnerRadius = -1.0f;
        this.adaptiveOceanDirty = true;
        // Initialize lastVanillaRadius BEFORE warmup so frame 1 never triggers a redundant rebuild of Multiplane & FlatOcean!
        this.lastVanillaRadius = getVanillaRadiusBlocks();

        if (config.proceduralGenEnabled) {
            this.proceduralGenerator = new ProceduralLodGenerator(world);
        } else {
            this.proceduralGenerator = null;
        }

        FastTerrainSampler.getInstance().setWorld(world);
        MultiplaneLodRenderer.getInstance().markDirty();
        LowPolyTriangleLodRenderer.getInstance().markDirty();
        FlatOceanLodRenderer.getInstance().markDirty();
        DistantAuroraLodRenderer.getInstance().markDirty();

        double spawnX = (player != null) ? player.x : (world.getSpawnPoint() != null ? world.getSpawnPoint().x : 0.0);
        double spawnZ = (player != null) ? player.z : (world.getSpawnPoint() != null ? world.getSpawnPoint().z : 0.0);

        try {
            LevelStorage storage = world.getLevelStorage();
            if (storage != null) {
                File dataFile = storage.getDataFile("distant_adventures");
                File dataDir = dataFile != null ? dataFile.getParentFile() : null;
                File saveDir = dataDir != null ? dataDir.getParentFile() : null;

                if (saveDir != null && saveDir.exists()) {
                    int dimId = (world.dimension != null) ? world.dimension.id : 0;
                    File dimDir = new File(new File(saveDir, "dimensions"), String.valueOf(dimId));
                    if (!dimDir.exists()) {
                        dimDir = (dimId == 0) ? saveDir : new File(saveDir, "DIM" + dimId);
                    }
                    this.currentDimDir = dimDir;

                    File cacheDir = new File(new File(dataDir, "distant_adventures"), "dim_" + dimId);
                    this.diskCache = new LodDiskCache(cacheDir);
                    LOGGER.info("Distant Adventures initialized (Overworld). RegionDir: {}", dimDir.getAbsolutePath());
                }
            }
        } catch (Throwable t) {
            LOGGER.error("Could not initialize world LOD storage", t);
        }

        if (!config.enabled) {
            return;
        }

        // Drive BTA's native LoadingScreenRenderer with staged progress bars right after vanilla loading!
        if (loadingScreen != null) {
            runStagedInitialWarmup(loadingScreen, spawnX, spawnZ, session);
        } else {
            startRadialBackgroundScan(session, spawnX, spawnZ);
        }
    }

    /**
     * Runs multi-stage initial LOD preparation on BTA's loading screen with live progress bars
     * so the player sees clear feedback ("Loading LOD Cache", "Scanning Saved Chunks", "Generating LODs",
     * "Building Distant Horizon") instead of a frozen window!
     */
    private void runStagedInitialWarmup(LoadingScreenRenderer loadingScreen, double playerX, double playerZ, long session) {
        double vanillaRadiusBlocks = getVanillaRadiusBlocks();
        boolean voxelsActive = config.isVoxelLodActive(vanillaRadiusBlocks);

        int centerRx = (int) Math.floor(playerX / (double) LodRegion.REGION_BLOCKS);
        int centerRz = (int) Math.floor(playerZ / (double) LodRegion.REGION_BLOCKS);
        int convRegRadius = Math.max(2, (config.conventionalLodDistance / LodRegion.REGION_BLOCKS) + 1);
        // Lean 3x3 region (384x384 block) initial warmup: loads world in ~1-2s instead of 21-27s, while outer rings stream smoothly!
        int warmupRadius = 1;

        try {
            loadingScreen.progressStartNoAbort("Generating LODs");
            LodColorResolver.getInstance().updatePalette();

            if (voxelsActive) {
                // Build concentric list of regions around player
                List<int[]> nearRegions = buildRadialRegionList(centerRx, centerRz, warmupRadius);
                List<int[]> cacheScanRegions = buildRadialRegionList(centerRx, centerRz, convRegRadius);

                // -----------------------------------------------------------------
                // STAGE 1: Load existing v17 .lod disk cache within active radius
                // -----------------------------------------------------------------
                loadingScreen.progressStage("Loading LOD cache...");
                loadingScreen.progressStagePercentage(0);

                if (config.diskCacheEnabled && diskCache != null) {
                    int total = Math.max(1, cacheScanRegions.size());
                    int loadedCount = 0;
                    for (int i = 0; i < cacheScanRegions.size(); i++) {
                        int[] rc = cacheScanRegions.get(i);
                        File f = diskCache.getRegionFile(rc[0], rc[1]);
                        if (f.exists()) {
                            LodRegion reg = diskCache.loadRegion(f);
                            if (reg != null) {
                                registerLoadedRegion(reg);
                                loadedCount++;
                            }
                        }
                        if ((i & 7) == 0 || i == cacheScanRegions.size() - 1) {
                            loadingScreen.progressStagePercentage(((i + 1) * 100) / total);
                        }
                    }
                    if (loadedCount > 0) {
                        LOGGER.info("Distant Adventures: Loaded {} cached v17 LOD regions around player.", loadedCount);
                    }
                }
                loadingScreen.progressStagePercentage(100);

                // -----------------------------------------------------------------
                // STAGE 2: Scan pre-existing saved .mcr chunks around player (Issue 8!)
                // -----------------------------------------------------------------
                boolean hasMcrDir = currentDimDir != null && new File(currentDimDir, "region").isDirectory();
                if (hasMcrDir) {
                    loadingScreen.progressStage("Scanning existing world chunks...");
                    loadingScreen.progressStagePercentage(0);

                    int totalNear = Math.max(1, nearRegions.size());
                    for (int i = 0; i < nearRegions.size(); i++) {
                        int[] rc = nearRegions.get(i);
                        long rKey = (((long) rc[0]) << 32) | (rc[1] & 0xFFFFFFFFL);
                        LodRegion reg = regionMap.get(rKey);
                        // Only scan .mcr if region is missing or doesn't already have all 64 real chunks
                        if (reg == null || reg.getRealChunkCount() < 64) {
                            LodRegion scanned = scanMcrForRegion(rc[0], rc[1], reg);
                            if (scanned != null) {
                                registerLoadedRegion(scanned);
                            }
                        }
                        loadingScreen.progressStagePercentage(((i + 1) * 100) / totalNear);
                    }
                }

                // -----------------------------------------------------------------
                // STAGE 3: Generate missing LOD chunks for 3x3 ring in parallel, THEN mesh once with all neighbors present!
                // -----------------------------------------------------------------
                loadingScreen.progressStage("Generating nearby LODs...");
                loadingScreen.progressStagePercentage(0);

                int totalWarmup = nearRegions.size();
                AtomicInteger doneCount = new AtomicInteger(0);
                CountDownLatch dataLatch = new CountDownLatch(totalWarmup);

                for (int[] rc : nearRegions) {
                    final int rx = rc[0];
                    final int rz = rc[1];
                    workerPool.submit(() -> {
                        try {
                            if (session != worldSessionId.get()) return;
                            populateRegionDataOnly(rx, rz, session);
                        } catch (Throwable t) {
                            LOGGER.debug("Warmup data error for region ({}, {}): {}", rx, rz, t.getMessage());
                        } finally {
                            doneCount.incrementAndGet();
                            dataLatch.countDown();
                        }
                    });
                }

                long deadline = System.currentTimeMillis() + 8_000L;
                while (dataLatch.getCount() > 0 && System.currentTimeMillis() < deadline) {
                    int pct = (totalWarmup > 0) ? ((doneCount.get() * 70) / totalWarmup) : 70;
                    loadingScreen.progressStagePercentage(pct);
                    try {
                        if (dataLatch.await(40L, TimeUnit.MILLISECONDS)) break;
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }

                // Now mesh all 3x3 regions ONCE with all neighbors already populated (zero redundant re-meshes!)
                AtomicInteger meshDone = new AtomicInteger(0);
                CountDownLatch meshLatch = new CountDownLatch(totalWarmup);
                for (int[] rc : nearRegions) {
                    final LodRegion reg = getRegion(rc[0], rc[1]);
                    if (reg == null || reg.getChunkCount() == 0) {
                        meshDone.incrementAndGet();
                        meshLatch.countDown();
                        continue;
                    }
                    reg.setBuilding(true);
                    double distClosest = reg.getClosestDistance(playerX, playerZ);
                    final int targetStep = LodRegion.calculateLodStep(distClosest);
                    meshPool.submit(() -> {
                        try {
                            if (session != worldSessionId.get()) {
                                reg.setBuilding(false);
                                return;
                            }
                            LodRegion.PreparedMesh mesh = reg.buildMeshOffThread(targetStep, this.seaLevel, playerX, playerZ, vanillaRadiusBlocks);
                            if (session == worldSessionId.get()) {
                                pendingUploads.offer(new PendingUpload(reg, mesh, session));
                            } else {
                                mesh.free();
                            }
                        } catch (Throwable t) {
                            reg.setBuilding(false);
                        } finally {
                            meshDone.incrementAndGet();
                            meshLatch.countDown();
                        }
                    });
                }

                long meshDeadline = System.currentTimeMillis() + 4_000L;
                while (meshLatch.getCount() > 0 && System.currentTimeMillis() < meshDeadline) {
                    int pct = 70 + ((totalWarmup > 0) ? ((meshDone.get() * 30) / totalWarmup) : 30);
                    loadingScreen.progressStagePercentage(pct);
                    try {
                        if (meshLatch.await(40L, TimeUnit.MILLISECONDS)) break;
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                loadingScreen.progressStagePercentage(100);
            }

            // -----------------------------------------------------------------
            // STAGE 4: Prepare ocean & kick off async horizon rings (never blocking frame 1!)
            // -----------------------------------------------------------------
            loadingScreen.progressStage("Preparing ocean & distant horizon...");
            loadingScreen.progressStagePercentage(25);

            float vRad = (float) vanillaRadiusBlocks;
            float voxelOuter = voxelsActive
                    ? Math.max(vRad, (float) config.conventionalLodDistance - 64.0f)
                    : Math.max(32.0f, vRad - 4.0f);
            float blendW = Math.min(Math.max(48.0f, (float) config.oceanBlendWidth), Math.max(32.0f, voxelOuter - Math.max(16.0f, vRad * 0.5f)));
            float innerR = Math.max(vRad * 0.5f, voxelOuter - blendW);

            int horizonDist = config.getEffectiveHorizonBlocks(vanillaRadiusBlocks);
            if (config.flatOceanEnabled && horizonDist > vanillaRadiusBlocks + 16.0) {
                FlatOceanLodRenderer.getInstance().prewarmAsync(playerX, playerZ, innerR, voxelOuter, horizonDist);
            }
            if (config.isMultiplaneActive(vanillaRadiusBlocks)) {
                MultiplaneLodRenderer.getInstance().update(playerX, playerZ, vanillaRadiusBlocks, config.maxRenderDistance);
            } else if (config.isLowPolyHorizonActive(vanillaRadiusBlocks)) {
                LowPolyTriangleLodRenderer.getInstance().update(playerX, playerZ, vanillaRadiusBlocks, config.maxRenderDistance);
            }

            loadingScreen.progressStagePercentage(100);
        } catch (Throwable t) {
            LOGGER.error("Error during staged LOD loading screen warmup", t);
        } finally {
            try {
                loadingScreen.progressStop();
            } catch (Throwable ignored) {}
        }

        // Continue scanning remaining saved .mcr regions outward radially in the background (only when voxel LODs are active)!
        if (voxelsActive) {
            startRadialBackgroundScan(session, playerX, playerZ);
        }
    }

    private static List<int[]> buildRadialRegionList(int centerRx, int centerRz, int maxRadius) {
        List<int[]> list = new ArrayList<>();
        for (int r = 0; r <= maxRadius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;
                    list.add(new int[]{centerRx + dx, centerRz + dz});
                }
            }
        }
        return list;
    }

    private LodRegion registerLoadedRegion(LodRegion incoming) {
        if (incoming == null) return null;
        long rKey = (((long) incoming.rx) << 32) | (incoming.rz & 0xFFFFFFFFL);
        LodRegion target = regionMap.computeIfAbsent(rKey, k -> incoming);
        if (target != incoming) {
            // Merge chunks into existing region without clobbering live spawn chunks or loadedChunkMask
            for (int cz = 0; cz < 8; cz++) {
                for (int cx = 0; cx < 8; cx++) {
                    LodChunk c = incoming.getChunk(cx, cz);
                    if (c != null) {
                        LodChunk cur = target.getChunk(cx, cz);
                        if (cur == null || (!cur.isRealData && c.isRealData)) {
                            target.putChunk(c);
                        }
                    }
                }
            }
        }
        notifyNeighborRegionsDirty(target.rx, target.rz);
        return target;
    }

    /**
     * Player-centered radial background scan of pre-existing .mcr chunks within active LOD radius.
     * Replaces the old unbounded full-world filesystem-order scan that overflowed regionMap!
     */
    private void startRadialBackgroundScan(long session, double playerX, double playerZ) {
        if (currentDimDir == null || isScanningDisk) return;
        File regionDir = new File(currentDimDir, "region");
        if (!regionDir.exists() || !regionDir.isDirectory()) return;

        isScanningDisk = true;
        int centerRx = (int) Math.floor(playerX / (double) LodRegion.REGION_BLOCKS);
        int centerRz = (int) Math.floor(playerZ / (double) LodRegion.REGION_BLOCKS);
        int scanRadius = Math.max(4, (config.conventionalLodDistance / LodRegion.REGION_BLOCKS) + 1);
        List<int[]> targets = buildRadialRegionList(centerRx, centerRz, scanRadius);

        workerPool.submit(() -> {
            try {
                int newlyExtracted = 0;
                for (int[] rc : targets) {
                    if (session != worldSessionId.get()) return;
                    int rx = rc[0];
                    int rz = rc[1];
                    long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
                    LodRegion existing = regionMap.get(rKey);
                    if (existing != null && existing.getRealChunkCount() >= 64) {
                        continue;
                    }
                    int before = (existing != null) ? existing.getRealChunkCount() : 0;
                    LodRegion updated = scanMcrForRegion(rx, rz, existing);
                    if (updated != null && updated.getRealChunkCount() > before) {
                        newlyExtracted += (updated.getRealChunkCount() - before);
                        registerLoadedRegion(updated);
                        if (config.diskCacheEnabled && diskCache != null && session == worldSessionId.get()) {
                            diskCache.saveRegion(updated);
                        }
                    }
                }
                if (newlyExtracted > 0) {
                    LOGGER.info("Distant Adventures: Radial background .mcr scan extracted {} real pre-existing chunks.", newlyExtracted);
                }
            } catch (Throwable t) {
                LOGGER.debug("Error during radial .mcr scan: {}", t.getMessage());
            } finally {
                isScanningDisk = false;
            }
        });
    }

    /**
     * Reads a single saved chunk directly from .mcr region files on disk (synchronized around RegionFileCache).
     * CRITICAL FIX (Issue 8): Reads "Version" from `levelTag` (matching BTA's ChunkLoaderLegacy), NOT root `tag`!
     */
    public LodChunk readSingleMcrChunk(int chunkX, int chunkZ) {
        File dimDir = this.currentDimDir;
        WorldClient world = this.currentWorld;
        if (dimDir == null || world == null) return null;

        // Fast pre-check: 1 .mcr file covers 32x32 chunks; skip acquiring mcrIoLock if file doesn't exist!
        File mcrFile = new File(new File(dimDir, "region"), "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mcr");
        if (!mcrFile.exists()) return null;

        CompoundTag levelTag = null;
        synchronized (mcrIoLock) {
            try {
                if (!RegionFileCache.chunkExists(dimDir, chunkX, chunkZ)) {
                    return null;
                }
                try (DataInputStream in = RegionFileCache.getChunkInputStream(dimDir, chunkX, chunkZ)) {
                    if (in == null) return null;
                    CompoundTag root = NbtIo.read(in);
                    if (root != null && root.containsKey("Level")) {
                        levelTag = root.getCompound("Level");
                    }
                }
            } catch (Throwable t) {
                return null;
            }
        }

        if (levelTag == null) return null;
        try {
            // BTA stores "Version" INSIDE the "Level" compound tag (ChunkLoaderLegacy.loadChunkIntoWorldFromCompound)!
            int version = levelTag.getIntegerOrDefault("Version", -1);
            ChunkReader reader = createChunkReader(levelTag, version);
            if (reader == null) return null;

            LodChunk lodChunk = new LodChunk(chunkX, chunkZ);
            if (lodChunk.extractFromReader(reader, world)) {
                return lodChunk;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private LodRegion scanMcrForRegion(int rx, int rz, LodRegion existingRegion) {
        File dimDir = this.currentDimDir;
        if (dimDir == null) return existingRegion;
        // 1 .mcr file covers 32x32 chunks = 4x4 LOD regions: 1 filesystem check skips 64 mcrIoLock hits when absent!
        File mcrFile = new File(new File(dimDir, "region"), "r." + (rx >> 2) + "." + (rz >> 2) + ".mcr");
        if (!mcrFile.exists()) return existingRegion;
        int chunkBaseX = rx << 3;
        int chunkBaseZ = rz << 3;
        LodRegion region = existingRegion;

        for (int cz = 0; cz < 8; cz++) {
            for (int cx = 0; cx < 8; cx++) {
                int chunkX = chunkBaseX + cx;
                int chunkZ = chunkBaseZ + cz;

                LodChunk existing = (region != null) ? region.getChunk(cx, cz) : getChunk(chunkX, chunkZ);
                if (existing != null && existing.isRealData) {
                    if (region == null) region = new LodRegion(rx, rz);
                    region.putChunk(existing);
                    continue;
                }

                LodChunk diskChunk = readSingleMcrChunk(chunkX, chunkZ);
                if (diskChunk != null) {
                    if (region == null) region = new LodRegion(rx, rz);
                    region.putChunk(diskChunk);
                }
            }
        }
        return region;
    }

    private void populateRegionDataOnly(int rx, int rz, long session) {
        if (session != worldSessionId.get() || currentWorld == null || !isActiveDimension()) return;
        long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
        LodRegion region = regionMap.get(rKey);
        if (region != null && region.getChunkCount() >= 64) return;

        if (region == null && config.diskCacheEnabled && diskCache != null && diskCache.hasRegionFile(rx, rz)) {
            region = diskCache.loadRegion(diskCache.getRegionFile(rx, rz));
        }
        if (region == null || region.getRealChunkCount() < 64) {
            region = scanMcrForRegion(rx, rz, region);
        }
        if (config.proceduralGenEnabled && proceduralGenerator != null) {
            if (region == null) {
                region = proceduralGenerator.generateRegion(rx, rz);
            } else if (region.getChunkCount() < 64) {
                proceduralGenerator.fillMissingChunks(region);
            }
        }
        if (session != worldSessionId.get()) return;
        if (region != null && region.getChunkCount() > 0) {
            LodRegion readyRegion = registerLoadedRegion(region);
            if (config.diskCacheEnabled && diskCache != null && readyRegion.isDirty()) {
                dirtySaveRegions.add(rKey);
            }
        }
    }

    private void loadOrSynthesizeRegion(int rx, int rz, double camX, double camZ, long session, double vanillaRadiusBlocks, boolean awaitMesh) {
        if (session != worldSessionId.get()) return;
        long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
        LodRegion region = regionMap.get(rKey);
        if (region != null && region.getChunkCount() >= 64 && region.hasUploadedMesh() && !region.isDirty()) return;
        if (currentWorld == null || !isActiveDimension()) return;

        // 1. FAST PATH: Persistent v17 disk cache
        if (region == null && config.diskCacheEnabled && diskCache != null && diskCache.hasRegionFile(rx, rz)) {
            region = diskCache.loadRegion(diskCache.getRegionFile(rx, rz));
        }

        // 2. REAL SAVED CHUNKS PATH: Check saved .mcr files on disk BEFORE procedural generation!
        if (region == null || region.getRealChunkCount() < 64) {
            region = scanMcrForRegion(rx, rz, region);
        }

        // 3. PROCEDURAL FALLBACK: ONLY fills chunks that do NOT exist in .mcr on disk!
        if (config.proceduralGenEnabled && proceduralGenerator != null) {
            if (region == null) {
                region = proceduralGenerator.generateRegion(rx, rz);
            } else if (region.getChunkCount() < 64) {
                proceduralGenerator.fillMissingChunks(region);
            }
        }

        if (session != worldSessionId.get()) return;

        if (region != null && region.getChunkCount() > 0) {
            final LodRegion readyRegion = registerLoadedRegion(region);

            // Submit meshPool FIRST so terrain appears immediately; defer GZIP disk caching to batched async saver!
            if (config.diskCacheEnabled && diskCache != null && readyRegion.isDirty()) {
                dirtySaveRegions.add(rKey);
            }

            if (!readyRegion.isBuilding()) {
                readyRegion.setBuilding(true);
                double distClosest = readyRegion.getClosestDistance(camX, camZ);
                final int targetStep = LodRegion.calculateLodStep(distClosest, readyRegion.getActiveLodStep());

                java.util.concurrent.Future<?> future = meshPool.submit(() -> {
                    try {
                        if (session != worldSessionId.get()) {
                            readyRegion.setBuilding(false);
                            return;
                        }
                        LodRegion.PreparedMesh mesh = readyRegion.buildMeshOffThread(targetStep, this.seaLevel, camX, camZ, vanillaRadiusBlocks);
                        if (session == worldSessionId.get()) {
                            pendingUploads.offer(new PendingUpload(readyRegion, mesh, session));
                        } else {
                            mesh.free();
                        }
                    } catch (Throwable t) {
                        LOGGER.debug("Failed to build mesh for region ({}, {}): {}", readyRegion.rx, readyRegion.rz, t.getMessage());
                        readyRegion.setBuilding(false);
                    }
                });
                if (awaitMesh) {
                    try {
                        future.get(4L, TimeUnit.SECONDS);
                    } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void updateDistantRegions(double camX, double camZ) {
        if (!isActiveForRendering()) return;
        double vanillaRadiusBlocks = getVanillaRadiusBlocks();
        if (!config.isVoxelLodActive(vanillaRadiusBlocks)) return;

        final long session = worldSessionId.get();
        int centerRx = (int) Math.floor(camX / (double) LodRegion.REGION_BLOCKS);
        int centerRz = (int) Math.floor(camZ / (double) LodRegion.REGION_BLOCKS);
        int maxRadius = (config.conventionalLodDistance / LodRegion.REGION_BLOCKS) + 1;

        for (int r = 0; r <= maxRadius; r++) {
            if (inFlightRegions.size() >= Math.max(2, maxWorkerThreads * 2)) break;

            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dz) != r) continue;

                    int rx = centerRx + dx;
                    int rz = centerRz + dz;
                    long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);

                    LodRegion existingReg = regionMap.get(rKey);
                    if (inFlightRegions.contains(rKey) || (existingReg != null && existingReg.getChunkCount() >= 64)) {
                        continue;
                    }

                    inFlightRegions.add(rKey);
                    final int finalRx = rx;
                    final int finalRz = rz;
                    workerPool.submit(() -> {
                        try {
                            if (session != worldSessionId.get()) return;
                            double regCenterX = (finalRx << 7) + 64.0;
                            double regCenterZ = (finalRz << 7) + 64.0;
                            double dSq = (regCenterX - camX) * (regCenterX - camX) + (regCenterZ - camZ) * (regCenterZ - camZ);
                            double limit = config.conventionalLodDistance * 1.35;
                            if (dSq > limit * limit) return;
                            loadOrSynthesizeRegion(finalRx, finalRz, camX, camZ, session, vanillaRadiusBlocks, false);
                        } catch (Throwable t) {
                            LOGGER.debug("Error loading/synthesizing region ({}, {}): {}", finalRx, finalRz, t.getMessage());
                        } finally {
                            inFlightRegions.remove(rKey);
                        }
                    });
                }
            }
        }
    }

    public ProceduralLodGenerator getProceduralGenerator() {
        return proceduralGenerator;
    }

    public WorldClient getCurrentWorld() {
        return currentWorld;
    }

    public void markAllRegionsDirty() {
        for (LodRegion region : regionMap.values()) {
            region.setBuilding(false);
            region.markDirty();
        }
        MultiplaneLodRenderer.getInstance().markDirty();
        LowPolyTriangleLodRenderer.getInstance().markDirty();
        FlatOceanLodRenderer.getInstance().markDirty();
        DistantAuroraLodRenderer.getInstance().markDirty();
        FastTerrainSampler.getInstance().clear();
    }

    public void clear() {
        // Increment session FIRST so all background workers immediately abort!
        worldSessionId.incrementAndGet();

        inFlightRegions.clear();
        dirtyModifiedChunks.clear();

        // Save pending dirty regions asynchronously on workerPool if diskCache is still open
        LodDiskCache oldCache = this.diskCache;
        if (oldCache != null && config.diskCacheEnabled && !dirtySaveRegions.isEmpty()) {
            List<LodRegion> toSave = new ArrayList<>();
            for (Long rKey : dirtySaveRegions) {
                LodRegion r = regionMap.get(rKey);
                if (r != null) toSave.add(r);
            }
            dirtySaveRegions.clear();
            if (!toSave.isEmpty()) {
                workerPool.submit(() -> {
                    for (LodRegion r : toSave) {
                        oldCache.saveRegion(r);
                    }
                });
            }
        } else {
            dirtySaveRegions.clear();
        }

        currentWorld = null;
        currentDimDir = null;
        proceduralGenerator = null;
        frameRenderers = null;
        frameFrustum = null;
        lastCamRx = Integer.MIN_VALUE;
        lastCamRz = Integer.MIN_VALUE;
        lastScanX = Double.NaN;
        lastScanZ = Double.NaN;
        scanTickCounter = 0;
        isScanningDisk = false;
        undergroundVisibility = 1.0f;
        adaptiveOuterRadius = -1.0f;
        adaptiveInnerRadius = -1.0f;

        FastTerrainSampler.getInstance().clear();
        MultiplaneLodRenderer.getInstance().delete();
        LowPolyTriangleLodRenderer.getInstance().delete();
        FlatOceanLodRenderer.getInstance().delete();
        DistantAuroraLodRenderer.getInstance().delete();

        for (LodRegion region : regionMap.values()) {
            region.delete();
        }
        regionMap.clear();
        PendingUpload pu;
        while ((pu = pendingUploads.poll()) != null) {
            if (pu.mesh != null) pu.mesh.free();
        }
        visibleRegionsThisFrame.clear();
        nearMaskedRegionsThisFrame.clear();
        fastOpaqueRegionsThisFrame.clear();
        translucentRegionsThisFrame.clear();
        lastUgBx = Integer.MIN_VALUE;
        lastUgBy = Integer.MIN_VALUE;
        lastUgBz = Integer.MIN_VALUE;
        cachedUgEyePos = null;
        cachedUgAbovePos = null;
        diskCache = null;
    }

    public void nukeAndRecalculate() {
        config.save();
        if (diskCache != null) {
            diskCache.clearAll();
        }

        worldSessionId.incrementAndGet();
        for (LodRegion region : regionMap.values()) {
            region.delete();
        }
        regionMap.clear();
        inFlightRegions.clear();
        PendingUpload pu;
        while ((pu = pendingUploads.poll()) != null) {
            if (pu.mesh != null) pu.mesh.free();
        }
        visibleRegionsThisFrame.clear();
        nearMaskedRegionsThisFrame.clear();
        fastOpaqueRegionsThisFrame.clear();
        translucentRegionsThisFrame.clear();
        dirtySaveRegions.clear();

        lastCamRx = Integer.MIN_VALUE;
        lastCamRz = Integer.MIN_VALUE;
        lastScanX = Double.NaN;
        lastScanZ = Double.NaN;

        FastTerrainSampler.getInstance().clear();
        MultiplaneLodRenderer.getInstance().invalidateAndRebuild();
        LowPolyTriangleLodRenderer.getInstance().invalidateAndRebuild();
        FlatOceanLodRenderer.getInstance().invalidateAndRebuild();
        DistantAuroraLodRenderer.getInstance().invalidateAndRebuild();

        if (isActiveDimension()) {
            FastTerrainSampler.getInstance().setWorld(currentWorld);
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.thePlayer != null) {
                updateDistantRegions(mc.thePlayer.x, mc.thePlayer.z);
                startRadialBackgroundScan(worldSessionId.get(), mc.thePlayer.x, mc.thePlayer.z);
            }
        }

        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.sndManager != null) {
                mc.sndManager.playSound("random.click", net.minecraft.core.sound.SoundCategory.GUI_SOUNDS, 1.0f, 1.0f);
            }
            if (mc != null && mc.hudIngame != null) {
                mc.hudIngame.addChatMessage(TextFormatting.LIME + "[Distant Adventures] All LOD caches cleared! Recalculating from real world & seed...");
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // UNDERGROUND ENCLOSURE DETECTION (Issue 12) & ADAPTIVE OCEAN RADII (Issue 7)
    // =========================================================================

    /**
     * Smart Underground Enclosure Detection (Issue 12):
     * Distinguishes caves/tunnels from ocean diving and open-air pits below sea level!
     * - Swimming underwater -> LODs STAY VISIBLE!
     * - Open quarry / ravine below sea level -> skyLight > 1 -> LODs STAY VISIBLE!
     * - Deep mine tunnel / enclosed cave (at any Y, even inside a mountain above seaLevel!) ->
     *   skyLight <= 1 AND solid roof overhead -> smoothly hides LODs & ocean wall while keeping
     *   background updates running so resurfacing is instantaneous!
     */
    private void updateUndergroundVisibility(ICamera camera, float partialTicks) {
        if (lastUndergroundFrame == renderFrameCounter) return;
        lastUndergroundFrame = renderFrameCounter;

        WorldClient world = this.currentWorld;
        if (world == null || camera == null || isPhotoModeActive()) {
            undergroundVisibility = 1.0f;
            return;
        }

        long now = System.currentTimeMillis();
        float dt = (lastUndergroundUpdateMs == 0L) ? 0.016f : Math.min(0.1f, (now - lastUndergroundUpdateMs) / 1000.0f);
        lastUndergroundUpdateMs = now;

        int bx = (int) Math.floor(camera.getX(partialTicks));
        int by = (int) Math.floor(camera.getY(partialTicks));
        int bz = (int) Math.floor(camera.getZ(partialTicks));

        boolean blockMoved = (bx != lastUgBx || by != lastUgBy || bz != lastUgBz);
        if (blockMoved || (now - lastUgQueryMs >= 150L)) {
            lastUgQueryMs = now;
            if (blockMoved) {
                lastUgBx = bx;
                lastUgBy = by;
                lastUgBz = bz;
                cachedUgEyePos = new TilePos(bx, by, bz);
                cachedUgAbovePos = new TilePos(bx, by + 1, bz);
            }
            boolean enclosed = false;
            try {
                if (by >= 0 && by < 255 && world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    int eyeBlockId = world.getBlockId(bx, by, bz);
                    int aboveBlockId = (by < 255) ? world.getBlockId(bx, by + 1, bz) : 0;
                    boolean inWater = BlockTextureRegistry.isWaterBlock(eyeBlockId) || BlockTextureRegistry.isWaterBlock(aboveBlockId);
                    if (!inWater) {
                        int skyEye = world.getSavedLightValue(LightLayer.Sky, cachedUgEyePos);
                        int skyAbove = (by < 255) ? world.getSavedLightValue(LightLayer.Sky, cachedUgAbovePos) : 15;
                        int sky = Math.max(skyEye, skyAbove);
                        int surfH = world.getHeightValue(bx, bz);
                        enclosed = (sky <= 1) && (by < surfH - 3);
                    }
                }
            } catch (Throwable ignored) {}
            lastUgEnclosed = enclosed;
        }

        float target = lastUgEnclosed ? 0.0f : 1.0f;
        float rate = (target < undergroundVisibility) ? 6.0f : 8.0f;
        if (undergroundVisibility < target) {
            undergroundVisibility = Math.min(target, undergroundVisibility + dt * rate);
        } else if (undergroundVisibility > target) {
            undergroundVisibility = Math.max(target, undergroundVisibility - dt * rate);
        }
    }

    /**
     * Adaptive ocean transition ring & wall radii: throttled to 5 Hz (or immediate on mesh upload)
     * with concentric outward ring scanning (stops as soon as first unbuilt ring is found!).
     */
    private void updateAdaptiveOceanRadii(double camX, double camZ) {
        float vanillaRadius = (float) getVanillaRadiusBlocks();
        float bufferBlocks = config.oceanOverlapBufferChunks * 16.0f;
        float minHole = Math.max(16.0f, vanillaRadius * 0.35f);
        float convDist = (float) config.conventionalLodDistance;

        boolean voxelCoversBeyondVanilla = convDist > vanillaRadius + 80.0f;
        // Issue 20: When Voxel LODs are OFF (Horizon-only mode), anchor staticOuter tightly to the uncompiled vanilla
        // chunk frontier instead of pulling the opaque pre-sky transition wall deep inside loaded shallow oceans!
        float staticOuter = voxelCoversBeyondVanilla
                ? Math.max(vanillaRadius + 16.0f, convDist - 64.0f)
                : Math.max(minHole + 16.0f, vanillaRadius - 4.0f);

        long now = System.currentTimeMillis();
        if (adaptiveOuterRadius < 0.0f) {
            adaptiveOuterRadius = staticOuter;
        }

        if (adaptiveOceanDirty || (now - lastAdaptiveScanMs >= 200L)) {
            adaptiveOceanDirty = false;
            lastAdaptiveScanMs = now;
            float targetOuter = staticOuter;

            if (voxelCoversBeyondVanilla) {
                int camRx = (int) Math.floor(camX / (double) LodRegion.REGION_BLOCKS);
                int camRz = (int) Math.floor(camZ / (double) LodRegion.REGION_BLOCKS);
                int scanRegs = Math.max(2, Math.min(18, (int) Math.ceil(staticOuter / (double) LodRegion.REGION_BLOCKS)));
                double closestUnbuiltSq = (double) staticOuter * staticOuter;
                boolean foundUnbuilt = false;

                // Scan concentrically outward so we break immediately once next ring is farther than closestUnbuilt!
                for (int r = 0; r <= scanRegs; r++) {
                    if (r > 1) {
                        double minRingDist = (r - 1) * (double) LodRegion.REGION_BLOCKS;
                        if (minRingDist * minRingDist >= closestUnbuiltSq) break;
                    }
                    for (int drz = -r; drz <= r; drz++) {
                        for (int drx = -r; drx <= r; drx++) {
                            if (r > 0 && Math.abs(drx) != r && Math.abs(drz) != r) continue;
                            int rx = camRx + drx;
                            int rz = camRz + drz;
                            double minX = rx * (double) LodRegion.REGION_BLOCKS;
                            double minZ = rz * (double) LodRegion.REGION_BLOCKS;
                            double cdx = Math.max(0.0, Math.max(minX - camX, camX - (minX + LodRegion.REGION_BLOCKS)));
                            double cdz = Math.max(0.0, Math.max(minZ - camZ, camZ - (minZ + LodRegion.REGION_BLOCKS)));
                            double dSq = cdx * cdx + cdz * cdz;
                            if (dSq >= closestUnbuiltSq) continue;

                            long rKey = (((long) rx) << 32) | (rz & 0xFFFFFFFFL);
                            LodRegion reg = regionMap.get(rKey);
                            if (reg == null || !reg.hasUploadedMesh()) {
                                closestUnbuiltSq = dSq;
                                foundUnbuilt = true;
                            }
                        }
                    }
                }

                if (foundUnbuilt) {
                    float closestUnbuilt = (float) Math.sqrt(closestUnbuiltSq);
                    targetOuter = Math.min(staticOuter, closestUnbuilt - 8.0f);
                }
                float safeMinOuter = Math.max(minHole + 16.0f, vanillaRadius - bufferBlocks);
                targetOuter = Math.max(safeMinOuter, Math.min(staticOuter, targetOuter));
            } else {
                int pcx = (int) Math.floor(camX / 16.0);
                int pcz = (int) Math.floor(camZ / 16.0);
                int scanChunks = Math.max(2, Math.min(20, (int) Math.ceil(vanillaRadius / 16.0)));
                double closestUnrenderedSq = (double) staticOuter * staticOuter;
                boolean foundUnrenderedCloser = false;

                for (int dz = -scanChunks; dz <= scanChunks; dz++) {
                    for (int dx = -scanChunks; dx <= scanChunks; dx++) {
                        if (dx == 0 && dz == 0) continue;
                        int cx = pcx + dx;
                        int cz = pcz + dz;
                        double minX = cx * 16.0;
                        double minZ = cz * 16.0;
                        double cdx = Math.max(0.0, Math.max(minX - camX, camX - (minX + 16.0)));
                        double cdz = Math.max(0.0, Math.max(minZ - camZ, camZ - (minZ + 16.0)));
                        double dSq = cdx * cdx + cdz * cdz;
                        if (dSq >= closestUnrenderedSq) continue;

                        if (!isChunkRendered(cx, cz)) {
                            closestUnrenderedSq = dSq;
                            foundUnrenderedCloser = true;
                        }
                    }
                }
                if (foundUnrenderedCloser) {
                    targetOuter = Math.min(staticOuter, (float) Math.sqrt(closestUnrenderedSq) - 2.0f);
                }
                targetOuter = Math.max(minHole + 16.0f, Math.min(staticOuter, targetOuter));
            }

            float lerp = (targetOuter < adaptiveOuterRadius) ? 0.45f : 0.25f;
            adaptiveOuterRadius += (targetOuter - adaptiveOuterRadius) * lerp;
        }

        float safeFloor = voxelCoversBeyondVanilla ? Math.max(minHole + 16.0f, vanillaRadius - bufferBlocks) : (minHole + 16.0f);
        adaptiveOuterRadius = Math.max(safeFloor, Math.min(staticOuter, adaptiveOuterRadius));
        float desiredBlend = Math.max(48.0f, (float) config.oceanBlendWidth);
        float blendW = Math.min(desiredBlend, Math.max(24.0f, adaptiveOuterRadius - minHole));
        adaptiveInnerRadius = Math.max(minHole, adaptiveOuterRadius - blendW);
    }

    // =========================================================================
    // DAY/NIGHT LIGHTING & RENDER PASSES
    // =========================================================================

    private static Field LIGHTMAP_DATA_FIELD = null;
    static {
        try {
            LIGHTMAP_DATA_FIELD = LightmapHelper.class.getDeclaredField("lightmapData");
            LIGHTMAP_DATA_FIELD.setAccessible(true);
        } catch (Throwable t) {
            LOGGER.warn("Distant Adventures: Could not access LightmapHelper.lightmapData", t);
        }
    }

    public float[] calculateDayNightLighting(float partialTicks) {
        if (lastLightFrame == renderFrameCounter) {
            return frameLightRgb;
        }
        lastLightFrame = renderFrameCounter;

        if (!config.dynamicDayNightLighting) {
            float bright = Math.min(1.0f, Math.max(0.0f, config.lodBrightness));
            frameLightRgb[0] = bright;
            frameLightRgb[1] = bright;
            frameLightRgb[2] = bright;
            return frameLightRgb;
        }

        try {
            LightmapHelper helper = LightmapHelper.instance;
            if (helper != null && LIGHTMAP_DATA_FIELD != null) {
                int[] data = (int[]) LIGHTMAP_DATA_FIELD.get(helper);
                if (data != null && data.length > 240) {
                    int sky15 = data[240];
                    float r = ((sky15 >> 16) & 0xFF) / 255.0f;
                    float g = ((sky15 >> 8) & 0xFF) / 255.0f;
                    float b = (sky15 & 0xFF) / 255.0f;

                    float floor = 0.04f;
                    frameLightRgb[0] = Math.min(1.0f, Math.max(floor, r * config.lodBrightness));
                    frameLightRgb[1] = Math.min(1.0f, Math.max(floor, g * config.lodBrightness));
                    frameLightRgb[2] = Math.min(1.0f, Math.max(floor, b * config.lodBrightness));
                    return frameLightRgb;
                }
            }
        } catch (Throwable ignored) {}

        float ambient = (this.currentWorld != null) ? this.currentWorld.getAmbientBrightness(partialTicks) : 1.0f;
        float minAmbient = 0.06f;
        float light = minAmbient + (1.0f - minAmbient) * ambient;
        float night = 1.0f - ambient;
        float r = light * (1.0f - night * 0.10f);
        float g = light * (1.0f - night * 0.05f);
        float b = light * (1.0f + night * 0.12f);

        frameLightRgb[0] = Math.min(1.0f, Math.max(0.0f, r * config.lodBrightness));
        frameLightRgb[1] = Math.min(1.0f, Math.max(0.0f, g * config.lodBrightness));
        frameLightRgb[2] = Math.min(1.0f, Math.max(0.0f, b * config.lodBrightness));
        return frameLightRgb;
    }

    /**
     * Restores BTA's expected OpenGL texture unit &amp; shader program state after LOD rendering!
     * CRITICAL (Issue 19): BTA 8.0.1's world shaders (TERRAIN, ITEM, PARTICLE) expect all 4 units:
     *   GL_TEXTURE0 = worldAtlas.colorTexture (colortex)
     *   GL_TEXTURE1 = LightmapHelper.lightmapTexture (lighttex)
     *   GL_TEXTURE2 = worldAtlas "emissive" layer (emissivetex)
     *   GL_TEXTURE3 = worldAtlas "maskColor" layer (colormasktex)
     * Clobbering GL_TEXTURE2 with a custom LUT or readiness texture causes Shaders.ITEM to sample
     * garbage emissive rows on held items (dark flickering stripes!). We bind custom LUTs on units 4+
     * AND explicitly restore units 0..3 + active unit GL_TEXTURE0 + glUseProgram(0) here.
     */
    private void restoreBtaGlTextureState() {
        GL41.glUseProgram(0);
        if (TextureRegistry.worldAtlas != null) {
            if (TextureRegistry.worldAtlas.layerTextureMap != null) {
                Texture emissiveTex = TextureRegistry.worldAtlas.layerTextureMap.get("emissive");
                if (emissiveTex != null) {
                    GL41.glActiveTexture(GL41.GL_TEXTURE2);
                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, emissiveTex.id());
                }
                Texture maskTex = TextureRegistry.worldAtlas.layerTextureMap.get("maskColor");
                if (maskTex != null) {
                    GL41.glActiveTexture(GL41.GL_TEXTURE3);
                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, maskTex.id());
                }
            }
            if (TextureRegistry.worldAtlas.colorTexture != null) {
                GL41.glActiveTexture(GL41.GL_TEXTURE0);
                GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            }
        }
        LightmapHelper lmHelper = LightmapHelper.instance;
        if (lmHelper != null && lmHelper.lightmapTexture > 0) {
            lmHelper.enableLightmapRendering(); // Binds lightmapTexture on GL_TEXTURE1 and resets active unit to GL_TEXTURE0
        } else {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
        }
    }

    /**
     * Binds all shared pass-level textures &amp; uniforms for LodSolidShader ONCE per pass (zero per-region rebinding!).
     * Texture unit layout strictly respects BTA's reserved units 0..3:
     *   Unit 0: Terrain Atlas (uTerrainTexture)
     *   Unit 1: Live BTA 16x16 Lightmap (uLightMap)
     *   Unit 2: RESERVED by BTA for worldAtlas "emissive" layer (NEVER overwritten!)
     *   Unit 3: Color Mask Layer (uColorMaskTexture)
     *   Unit 4: Universal GPU Block LUT (uBlockLut)
     */
    private void bindSolidShaderSharedState(LodSolidShader solidShader, float[] lightRgb, boolean translucentPass,
                                            float waterFadeInner, float waterFadeOuter, boolean bindTextures, boolean isFastOpaque) {
        if (bindTextures) {
            // Sync LUT on GL_TEXTURE4 (never touches BTA's reserved GL_TEXTURE0..GL_TEXTURE3!)
            GL41.glActiveTexture(GL41.GL_TEXTURE4);
            int lutTexId = BlockTextureRegistry.getInstance().ensureGpuLutSynced();

            if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
                GL41.glActiveTexture(GL41.GL_TEXTURE0);
                GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            }

            LightmapHelper lmHelper = LightmapHelper.instance;
            if (lmHelper != null && lmHelper.lightmapTexture > 0) {
                GL41.glActiveTexture(GL41.GL_TEXTURE1);
                GL41.glBindTexture(GL41.GL_TEXTURE_2D, lmHelper.lightmapTexture);
            }

            if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.layerTextureMap != null) {
                Texture maskTex = TextureRegistry.worldAtlas.layerTextureMap.get("maskColor");
                if (maskTex != null) {
                    GL41.glActiveTexture(GL41.GL_TEXTURE3);
                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, maskTex.id());
                }
            }

            GL41.glActiveTexture(GL41.GL_TEXTURE4);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, lutTexId);
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
        }

        // Bind program and flush Matrices UBO / uColor / uAlphaTest ONCE for the entire pass!
        GLRenderer.setShader(solidShader);
        GLRenderer.globalSetUniforms(solidShader);
        solidShader.resetPassUniformCache();

        solidShader.uniformInt("uTerrainTexture", 0);
        LightmapHelper lmHelper = LightmapHelper.instance;
        boolean hasLm = (lmHelper != null && lmHelper.lightmapTexture > 0);
        if (hasLm) solidShader.uniformInt("uLightMap", 1);
        solidShader.uniformInt("uHasLightMap", hasLm ? 1 : 0);
        solidShader.uniformInt("uBlockLut", 4);

        boolean hasMask = (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.layerTextureMap != null
                && TextureRegistry.worldAtlas.layerTextureMap.get("maskColor") != null);
        if (hasMask) solidShader.uniformInt("uColorMaskTexture", 3);
        solidShader.uniformInt("uHasMaskTexture", hasMask ? 1 : 0);

        boolean smoothLightingOn = GameSettings.AMBIENT_OCCLUSION != null
                && Boolean.TRUE.equals(GameSettings.AMBIENT_OCCLUSION.value);
        solidShader.uniformInt("uSmoothLighting", smoothLightingOn ? 1 : 0);
        solidShader.uniformInt("uDynamicDayNight", config.dynamicDayNightLighting ? 1 : 0);
        solidShader.uniformFloat("uLodBrightness", config.lodBrightness);
        solidShader.uniformFloat("uZoomMagnification", this.zoomMagnification);

        if (!isFastOpaque) {
            boolean biomeWaterOn = LodColorResolver.isBiomeWaterEnabled(this.currentWorld);
            solidShader.uniformInt("uIsTranslucentPass", translucentPass ? 1 : 0);
            solidShader.uniformInt("uBiomeWaterEnabled", biomeWaterOn ? 1 : 0);
            solidShader.uniformFloat("uWaterFadeInner", waterFadeInner);
            solidShader.uniformFloat("uWaterFadeOuter", waterFadeOuter);
            solidShader.uniformFloat("uLodOpacity", this.undergroundVisibility);
            solidShader.uniformFloat("uSeaLevel", (float) this.seaLevel);
            solidShader.uniformFloat("uClipDistance", 0.0f);
        }
    }

    /**
     * Primary solid geometry pass (3D Multi-Span Voxel LODs + Distant Multiplane Cutout Rings).
     * Uses a 2-bucket shader dispatch so 70-85% of distant solid regions run on the zero-discard
     * Early-Z LodSolidShader variant for maximum Hardware Hi-Z rejection on integrated GPUs!
     */
    public void renderSolid(ICamera camera, float partialTicks) {
        if (!config.enabled || camera == null) return;

        // Auto-init fallback if world entered without changeWorld trigger
        if (currentWorld == null) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.currentWorld != null) {
                onWorldLoad(mc.currentWorld, mc.thePlayer, null);
            }
        }
        if (!isActiveDimension()) return;

        // Always keep debounced chunk updates, GPU uploads, and region streaming running (even underground!)
        processDebouncedUpdates();

        final long currentSession = worldSessionId.get();
        // Time-budgeted GPU VBO uploads (max 3 regions / 1.5 ms per frame) prevent frame spikes on integrated GPUs!
        long uploadStartNs = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            if (i > 0 && (System.nanoTime() - uploadStartNs) >= 1_500_000L) break;
            PendingUpload upload = pendingUploads.poll();
            if (upload == null) break;
            if (upload.sessionId == currentSession) {
                upload.region.applyMesh(upload.mesh);
                adaptiveOceanDirty = true;
                LowPolyTriangleLodRenderer.getInstance().notifyVoxelMeshUploaded();
            } else if (upload.mesh != null) {
                upload.mesh.free();
            }
        }

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);

        // Snapshot RenderGlobal & frustum ONCE per frame (zero per-chunk reflection, exact 0-frame handoff sync)
        FrustumIntersection frustum = null;
        try { frustum = CameraFrustum.getFrustum(); } catch (Throwable ignored) {}
        Minecraft mcFrame = Minecraft.getMinecraft();
        RenderGlobal rgFrame = (mcFrame != null) ? mcFrame.renderGlobal : null;
        this.frameRenderers = (rgFrame != null) ? getRenderers(rgFrame) : null;
        this.frameXChunks = (rgFrame != null) ? getXChunks(rgFrame) : 0;
        this.frameYChunks = (rgFrame != null) ? getYChunks(rgFrame) : 0;
        this.frameZChunks = (rgFrame != null) ? getZChunks(rgFrame) : 0;
        this.frameCamX = camX;
        this.frameCamY = camY;
        this.frameCamZ = camZ;
        this.frameFrustum = frustum;

        updateUndergroundVisibility(camera, partialTicks);
        updateAdaptiveOceanRadii(camX, camZ);

        double currentVanillaRadius = getVanillaRadiusBlocks();
        if (currentVanillaRadius != lastVanillaRadius) {
            lastVanillaRadius = currentVanillaRadius;
            FlatOceanLodRenderer.getInstance().markDirty();
            MultiplaneLodRenderer.getInstance().markDirty();
            LowPolyTriangleLodRenderer.getInstance().markDirty();
        }

        boolean voxelsActive = config.isVoxelLodActive(currentVanillaRadius);

        // Background region streaming (always active when voxel LODs are enabled so resurfacing from caves is instant!)
        if (voxelsActive) {
            int curCamRx = (int) Math.floor(camX / (double) LodRegion.REGION_BLOCKS);
            int curCamRz = (int) Math.floor(camZ / (double) LodRegion.REGION_BLOCKS);
            double distMovedSq = Double.isNaN(lastScanX) ? 9999.0 : ((camX - lastScanX) * (camX - lastScanX) + (camZ - lastScanZ) * (camZ - lastScanZ));

            boolean movedRegion = (curCamRx != lastCamRx || curCamRz != lastCamRz || distMovedSq > 1024.0);
            if (movedRegion || (++scanTickCounter % 15 == 0 && inFlightRegions.size() < maxWorkerThreads)) {
                lastCamRx = curCamRx;
                lastCamRz = curCamRz;
                lastScanX = camX;
                lastScanZ = camZ;
                updateDistantRegions(camX, camZ);

                if (currentWorld != null && currentWorld.getSeasonManager() != null) {
                    try {
                        Season curSeason = currentWorld.getSeasonManager().getCurrentSeason();
                        if (curSeason != lastSeason) {
                            lastSeason = curSeason;
                            for (LodRegion r : regionMap.values()) {
                                r.markDirty();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }

        // Dynamic memory eviction (scales with conventionalLodDistance up to 256 chunks, AND cleans chunkMap!)
        int convRegRadius = (config.conventionalLodDistance / LodRegion.REGION_BLOCKS) + 2;
        int dynamicMaxRegions = Math.max(300, (int) (Math.PI * convRegRadius * convRegRadius * 1.4));
        if (regionMap.size() > dynamicMaxRegions) {
            double evictDist = config.conventionalLodDistance * 1.5;
            double evictDistSq = evictDist * evictDist;
            Iterator<Map.Entry<Long, LodRegion>> it = regionMap.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<Long, LodRegion> entry = it.next();
                LodRegion reg = entry.getValue();
                double regCenterX = reg.worldX + (LodRegion.REGION_BLOCKS * 0.5);
                double regCenterZ = reg.worldZ + (LodRegion.REGION_BLOCKS * 0.5);
                double dSq = (regCenterX - camX) * (regCenterX - camX) + (regCenterZ - camZ) * (regCenterZ - camZ);
                if (dSq > evictDistSq) {
                    if (diskCache != null && config.diskCacheEnabled && reg.isDirty()) {
                        final LodRegion saveReg = reg;
                        final LodDiskCache cache = diskCache;
                        workerPool.submit(() -> cache.saveRegion(saveReg));
                    }
                    reg.delete();
                    it.remove();
                }
            }
        }

        // If player is enclosed underground or toggled LODs OFF in Photo Mode, skip GPU draw calls
        if (this.undergroundVisibility <= 0.01f || !isActiveForRendering()) {
            visibleRegionsThisFrame.clear();
            translucentRegionsThisFrame.clear();
            renderedRegionsLastFrame = 0;
            return;
        }

        // Solid/Cutout Voxel LOD Pass (skipped completely when player shrunk Voxel LOD layer to 0 / Only Multiplanes!)
        visibleRegionsThisFrame.clear();
        nearMaskedRegionsThisFrame.clear();
        fastOpaqueRegionsThisFrame.clear();
        translucentRegionsThisFrame.clear();
        renderedRegionsLastFrame = 0;

        if (voxelsActive) {
            GLRenderer.pushFrame();
            GLRenderer.enableState(State.DEPTH_TEST);
            GLRenderer.setDepthFunc(CompareFunc.LESS_EQUAL);
            GLRenderer.setDepthMask(true);
            GLRenderer.enableState(State.CULL_FACE);
            GLRenderer.setCullFace(CullFace.BACK);

            LodSolidShader solidShader = LodSolidShader.getInstance();
            LodSolidShader fastOpaqueShader = (solidShader != null && solidShader.isEnabled())
                    ? LodSolidShader.getFastOpaqueInstance() : null;
            Shader activeShader = (solidShader != null && solidShader.isEnabled()) ? solidShader : Shaders.COLOR_WORLD;

            float[] lightRgb = calculateDayNightLighting(partialTicks);
            GLRenderer.setColor4f(lightRgb[0], lightRgb[1], lightRgb[2], 1.0f);
            GLRenderer.setLightMapStrength(0.0f);
            GLRenderer.setAlphaTest(0.0f);

            GLRenderer.enableState(State.POLYGON_OFFSET_FILL);
            GLRenderer.setPolygonOffset(2.0f, 2.0f);

            boolean curSmooth = GameSettings.AMBIENT_OCCLUSION != null
                    && Boolean.TRUE.equals(GameSettings.AMBIENT_OCCLUSION.value);
            if (lastSmoothLighting != null && lastSmoothLighting != curSmooth) {
                for (LodRegion r : regionMap.values()) {
                    r.markDirty();
                }
            }
            lastSmoothLighting = curSmooth;

            double maxConvDistSq = (double) config.conventionalLodDistance * config.conventionalLodDistance;

            for (LodRegion region : regionMap.values()) {
                double regCenterX = region.worldX + (LodRegion.REGION_BLOCKS * 0.5);
                double regCenterZ = region.worldZ + (LodRegion.REGION_BLOCKS * 0.5);
                double distSq = (regCenterX - camX) * (regCenterX - camX) + (regCenterZ - camZ) * (regCenterZ - camZ);
                if (distSq > maxConvDistSq) continue;

                if (frustum != null) {
                    float minX = (float) (region.worldX - camX);
                    float minZ = (float) (region.worldZ - camZ);
                    float maxX = minX + LodRegion.REGION_BLOCKS;
                    float maxZ = minZ + LodRegion.REGION_BLOCKS;
                    // Tight vertical frustum AABB using actual uploaded terrain bounds (culls ocean/lowland regions when looking up!)
                    float minY, maxY;
                    if (region.hasUploadedMesh() && region.minHeight <= region.maxHeight) {
                        minY = (float) (Math.max(0, region.minHeight - 2) - camY);
                        maxY = (float) (Math.min(256, region.maxHeight + 4) - camY);
                    } else {
                        minY = (float) (-camY);
                        maxY = (float) (256.0 - camY);
                    }
                    if (!frustum.testAab(minX, minY, minZ, maxX, maxY, maxZ)) continue;
                }

                region.lastDistSq = (float) distSq;
                visibleRegionsThisFrame.add(region);
            }

            // Sort near-to-far for hardware Early-Z rejection and nearest-first dirty rebuild priority!
            visibleRegionsThisFrame.sort((a, b) -> Float.compare(a.lastDistSq, b.lastDistSq));

            long nowMs = System.currentTimeMillis();
            int convDist = config.conventionalLodDistance;
            // Always run Voxel LOD rise whenever either Voxel Rise OR Horizon Dive-and-Rise is active so Voxel LODs
            // never pop in while Low-Poly / Multiplanes are diving!
            boolean riseAnim = config.voxelLodRiseAnimation
                    || (config.multiplaneCarouselAnimation && config.isAnyHorizonActive(currentVanillaRadius));
            double cutoutDistThresh = 224.0 * Math.max(1.0, (double) this.zoomMagnification);
            double cutoutDistThreshSq = cutoutDistThresh * cutoutDistThresh;
            boolean canUseFastOpaque = (activeShader == solidShader && fastOpaqueShader != null && fastOpaqueShader.isEnabled() && this.undergroundVisibility >= 0.99f);
            boolean procEnabled = config.proceduralGenEnabled;
            int submittedThisFrame = 0;

            for (int i = 0, n = visibleRegionsThisFrame.size(); i < n; i++) {
                LodRegion region = visibleRegionsThisFrame.get(i);
                long mask = region.computeLoadedChunkMask(camX, camZ, currentVanillaRadius, nowMs);
                float yAnim = region.computeYAnimOffset(camX, camZ, nowMs, this.seaLevel, convDist, riseAnim);
                region.frameYAnim = yAnim;

                // Only submit COMPLETE regions (64 chunks) to meshPool so meshPool NEVER blocks running procedural gen!
                boolean fullyHiddenByVanilla = (mask == -1L && !region.hasIcePatchGeometry());
                boolean readyToMesh = (region.getChunkCount() >= 64 || !procEnabled);
                if (!fullyHiddenByVanilla && readyToMesh && submittedThisFrame < 2 && activeMeshTasks.get() < 4 && !region.isBuilding()) {
                    double distClosest = region.getClosestDistance(camX, camZ);
                    int targetStep = LodRegion.calculateLodStep(distClosest, region.getActiveLodStep());

                    if (region.isDirty() || region.getActiveLodStep() != targetStep) {
                        region.setBuilding(true);
                        submittedThisFrame++;
                        activeMeshTasks.incrementAndGet();
                        final double finalVanillaRadius = currentVanillaRadius;
                        meshPool.submit(() -> {
                            try {
                                if (currentSession != worldSessionId.get()) {
                                    region.setBuilding(false);
                                    return;
                                }
                                LodRegion.PreparedMesh mesh = region.buildMeshOffThread(targetStep, this.seaLevel, camX, camZ, finalVanillaRadius);
                                if (currentSession == worldSessionId.get()) {
                                    pendingUploads.offer(new PendingUpload(region, mesh, currentSession));
                                } else {
                                    mesh.free();
                                }
                            } catch (Throwable t) {
                                LOGGER.error("Failed to build mesh for region (" + region.rx + ", " + region.rz + ")", t);
                                region.setBuilding(false);
                            } finally {
                                activeMeshTasks.decrementAndGet();
                            }
                        });
                    }
                }

                if (region.hasTranslucentGeometry() && (region.getLoadedTranslucentMask() != -1L || region.hasIcePatchGeometry())) {
                    translucentRegionsThisFrame.add(region);
                }

                if (mask == -1L || !region.hasSolidGeometry()) continue;

                if (canUseFastOpaque && mask == 0L && yAnim <= 0.05f && region.getClosestDistanceSq(camX, camZ) >= cutoutDistThreshSq) {
                    fastOpaqueRegionsThisFrame.add(region);
                } else {
                    nearMaskedRegionsThisFrame.add(region);
                }
            }

            if (activeShader == solidShader) {
                boolean texturesBound = false;
                // Bucket 1: Near/border/animating regions (drawn near-to-far, writes depth for Bucket 2 Early-Z!)
                if (!nearMaskedRegionsThisFrame.isEmpty()) {
                    bindSolidShaderSharedState(solidShader, lightRgb, false, 0.0f, 0.0f, true, false);
                    texturesBound = true;
                    for (int i = 0, n = nearMaskedRegionsThisFrame.size(); i < n; i++) {
                        LodRegion r = nearMaskedRegionsThisFrame.get(i);
                        r.drawSolidWithLodShader(camX, camY, camZ, solidShader, r.getLoadedChunkMask(), r.frameYAnim, false);
                    }
                }
                // Bucket 2: Distant static unmasked regions (ZERO discard -> full GPU Early-Z / Hi-Z culling!)
                if (!fastOpaqueRegionsThisFrame.isEmpty()) {
                    bindSolidShaderSharedState(fastOpaqueShader, lightRgb, false, 0.0f, 0.0f, !texturesBound, true);
                    for (int i = 0, n = fastOpaqueRegionsThisFrame.size(); i < n; i++) {
                        LodRegion r = fastOpaqueRegionsThisFrame.get(i);
                        r.drawSolidWithLodShader(camX, camY, camZ, fastOpaqueShader, 0L, 0.0f, true);
                    }
                }
                GL41.glBindVertexArray(0);
            } else {
                GLRenderer.setShader(activeShader);
                for (int i = 0, n = nearMaskedRegionsThisFrame.size(); i < n; i++) {
                    LodRegion r = nearMaskedRegionsThisFrame.get(i);
                    r.drawSolidFallback(camX, camY, camZ, activeShader, r.getLoadedChunkMask(), r.frameYAnim);
                }
                GL41.glBindVertexArray(0);
            }

            renderedRegionsLastFrame = nearMaskedRegionsThisFrame.size() + fastOpaqueRegionsThisFrame.size();
            GLRenderer.disableState(State.POLYGON_OFFSET_FILL);
            GL41.glUseProgram(0);
            GLRenderer.popFrame();
        }

        // Distant Horizon: Multiplane 2D Cutout Rings OR Low-Poly Continuous Triangles (mutually exclusive!)
        MultiplaneLodRenderer.getInstance().render(camera, partialTicks);
        LowPolyTriangleLodRenderer.getInstance().render(camera, partialTicks);

        // Restore BTA's lightmap binding on GL_TEXTURE1 before vanilla entity/tile-entity passes run!
        restoreBtaGlTextureState();
    }

    /**
     * Pre-sky pass: Renders the inner ocean transition wall before renderSky so celestial bodies
     * beneath the horizon are occluded — strictly gated off when enclosed underground or outside Overworld!
     */
    public void renderOceanTransitionWall(ICamera camera, float partialTicks) {
        if (!isActiveForRendering() || !config.flatOceanEnabled || camera == null) return;
        double vanillaRadius = getVanillaRadiusBlocks();
        if (config.getEffectiveHorizonBlocks(vanillaRadius) <= vanillaRadius + 16.0) return;

        updateUndergroundVisibility(camera, partialTicks);
        // Never draw the opaque blue transition cylinder inside caves/tunnels!
        if (this.undergroundVisibility < 0.95f) return;

        double camX = camera.getX(partialTicks);
        double camZ = camera.getZ(partialTicks);
        updateAdaptiveOceanRadii(camX, camZ);

        FlatOceanLodRenderer.getInstance().renderTransitionWallStandalone(camera, partialTicks, this.adaptiveOuterRadius);
        restoreBtaGlTextureState();
    }

    /**
     * Post-aurora sky pass (Issue 23): Renders distant night-sky auroras over cold biomes across
     * the observable LOD horizon, immediately after vanilla {@code RenderGlobal.renderAurora} and
     * before terrain/LODs so distant mountains cleanly silhouette in front of low-horizon curtains.
     */
    public void renderDistantAuroras(ICamera camera, float partialTicks) {
        if (!isActiveForRendering() || !config.distantAuroras || camera == null) return;
        updateUndergroundVisibility(camera, partialTicks);
        if (this.undergroundVisibility <= 0.02f) return;

        DistantAuroraLodRenderer.getInstance().render(camera, partialTicks);
        restoreBtaGlTextureState();
    }

    /**
     * Secondary translucent pass:
     * 1. Translucent Voxel LOD Geometry FIRST (biome-tinted translucent ocean/river water over depth-shaded ocean floor,
     *    frozen ice, glass windows) — seamlessly fading sea-level ocean water out across [innerRadius..outerRadius].
     * 2. Distant Flat Ocean Plane LOD SECOND — seamlessly cross-fading in across [innerRadius..outerRadius] right beyond
     *    the voxel LOD range and extending out to maxRenderDistance!
     */
    public void renderWater(ICamera camera, float partialTicks) {
        if (!isActiveForRendering() || camera == null) return;
        if (this.undergroundVisibility <= 0.01f) return;

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);

        updateAdaptiveOceanRadii(camX, camZ);
        float innerRadius = this.adaptiveInnerRadius;
        float outerRadius = this.adaptiveOuterRadius;

        float[] lightRgb = calculateDayNightLighting(partialTicks);

        // 1. Translucent Voxel LOD pass (only draws regions with visible unmasked translucent geometry!)
        if (!translucentRegionsThisFrame.isEmpty()) {
            LodSolidShader solidShader = LodSolidShader.getInstance();
            if (solidShader != null && solidShader.isEnabled()) {
                GLRenderer.pushFrame();
                GLRenderer.enableState(State.DEPTH_TEST);
                // Hardware double-blend guard: vanilla BTA's renderTranslucentTerrain() already wrote exact water
                // depth (Y = seaLevel - 0.125) to the depth buffer. Using strict LESS + POSITIVE polygon offset
                // pushes coplanar LOD water strictly behind vanilla water so double-blended bright water chunks
                // are physically impossible, while unrendered LOD ocean still cleanly beats the deeper seabed!
                GLRenderer.setDepthFunc(CompareFunc.LESS);
                GLRenderer.setDepthMask(false);
                GLRenderer.enableState(State.BLEND);
                GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
                GLRenderer.enableState(State.CULL_FACE);
                GLRenderer.setCullFace(CullFace.BACK);

                GLRenderer.setColor4f(lightRgb[0], lightRgb[1], lightRgb[2], 1.0f);
                GLRenderer.setAlphaTest(0.01f);
                float fadeIn = config.flatOceanEnabled ? innerRadius : 0.0f;
                float fadeOut = config.flatOceanEnabled ? outerRadius : 0.0f;
                bindSolidShaderSharedState(solidShader, lightRgb, true, fadeIn, fadeOut, true, false);

                GLRenderer.enableState(State.POLYGON_OFFSET_FILL);
                GLRenderer.setPolygonOffset(0.5f, 2.0f);

                // Draw translucent regions far-to-near (reverse of near-to-far translucentRegionsThisFrame) for clean alpha compositing
                for (int i = translucentRegionsThisFrame.size() - 1; i >= 0; i--) {
                    translucentRegionsThisFrame.get(i).drawTranslucentWithLodShader(camX, camY, camZ, solidShader);
                }
                GL41.glBindVertexArray(0);

                GLRenderer.disableState(State.POLYGON_OFFSET_FILL);
                GLRenderer.setDepthMask(true);
                GLRenderer.disableState(State.BLEND);
                GL41.glUseProgram(0);
                GLRenderer.popFrame();
            }
        }

        // 2. Distant Flat Ocean Plane LOD 3D prism (cross-fades in cleanly beyond voxel LOD range!)
        if (config.flatOceanEnabled) {
            FlatOceanLodRenderer.getInstance().render(camera, partialTicks, innerRadius, outerRadius);
        }

        // Restore BTA's lightmap binding on GL_TEXTURE1 before vanilla particles / post passes!
        restoreBtaGlTextureState();
    }

    public double getVanillaRadiusBlocks() {
        int vanillaRadiusChunks = 12;
        try {
            if (GameSettings.RENDER_DISTANCE != null && GameSettings.RENDER_DISTANCE.value != null) {
                vanillaRadiusChunks = ((Number) GameSettings.RENDER_DISTANCE.value).intValue();
            } else {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc != null && mc.currentWorld != null) {
                    vanillaRadiusChunks = mc.currentWorld.renderDistance();
                }
            }
        } catch (Throwable ignored) {}
        return vanillaRadiusChunks * 16.0;
    }

    private static ChunkReader createChunkReader(CompoundTag levelTag, int version) {
        switch (version) {
            case 1: return new ChunkReaderVersion1(levelTag);
            case 2: return new ChunkReaderVersion2(levelTag);
            case 3: return new ChunkReaderVersion3(levelTag);
            default: return new ChunkReaderLegacy(levelTag);
        }
    }
}
