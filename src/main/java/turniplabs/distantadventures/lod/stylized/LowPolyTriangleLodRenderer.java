package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.LightmapHelper;
import net.minecraft.client.render.camera.ICamera;
import net.minecraft.client.render.culling.CameraFrustum;
import net.minecraft.client.render.renderer.CompareFunc;
import net.minecraft.client.render.renderer.CullFace;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import org.joml.FrustumIntersection;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.LodRegion;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.procedural.ProceduralTreeSynthesizer;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * World-Anchored CDLOD (Continuous Distance-Dependent Level of Detail) Low-Poly Horizon Renderer —
 * alternative Layer 3 horizon engine to {@link MultiplaneLodRenderer}.
 *
 * <p>Clean-room implementation of world-space CDLOD quadtree geomorphing (Strugar 2009) tailored
 * for Distant Adventures (not derived from Distant Horizons):</p>
 * <ul>
 *   <li><b>4 nested world-aligned quadtree levels</b> ({@code L0=128m}, {@code L1=256m},
 *       {@code L2=512m}, {@code L3=1024m}), each subdivided into an even {@code N×N} grid across
 *       7 configurable density tiers ({@code N = 4, 8, 12, 20, 32, 48, 64} — Lowest to Insane,
 *       giving 2m–32m near vertex spacing and an 8× near-to-far polygon density gradient).</li>
 *   <li><b>Progressive section-by-section subdivision:</b> Individual world-space patches split
 *       into 4 children on approach and remain cached in world space (zero full-horizon rebuilds).</li>
 *   <li><b>Watertight GPU vertex geomorphing:</b> Every odd vertex stores its exact parent coarse
 *       midpoint ({@code coarseY}) and morphs smoothly across {@code [morphStart .. morphEnd]}.
 *       Boundary edges adjacent to coarser ({@code L+1}) patches set bits in {@code uEdgeCoarseMask},
 *       mathematically locking border vertices to the coarse edge with zero holes or T-junctions.</li>
 *   <li><b>Synchronized dive-and-rise handoff:</b> Uploads a throttled 32×32 {@code GL_R8} region
 *       readiness map ({@code uVoxelReadyTex}) sampled in {@link LowPolyTriangleLodShader} so
 *       Low-Poly patches dive into the ocean in lockstep as matching Voxel LOD regions rise, while
 *       remaining solid over unloaded regions.</li>
 * </ul>
 */
public class LowPolyTriangleLodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    // 4 nested world-aligned quadtree patch sizes (always exact 2x step between levels!)
    private static final int MAX_LEVEL = 3;
    private static final int[] PATCH_SIZE = { 128, 256, 512, 1024 };

    // Split radii (R[L+1] = 2 * R[L] and R[L] = 5 * PATCH_SIZE[L] -> guarantees <= 1 level difference between neighbors!)
    private static final double[] SPLIT_RADIUS = { 640.0, 1280.0, 2560.0, 999999.0 };
    // Smooth CDLOD geomorph ranges: newly split children start at morph == 1.0 (identical to parent!) and sculpt to 0.0
    private static final float[] MORPH_START = { 368.0f, 736.0f, 1472.0f, 0.0f };
    private static final float[] MORPH_END   = { 576.0f, 1152.0f, 2304.0f, 0.0f };

    // Configurable even grid N x N per patch for Density 1..7 (Lowest .. Insane)
    // Near (L0=128m) vertex spacing: 32m, 16m, 10.7m, 6.4m, 4.0m, 2.67m, 2.0m!
    // Far  (L3=1024m) vertex spacing: 256m, 128m, 85.3m, 51.2m, 32.0m, 21.3m, 16.0m!
    private static final int[] DENSITY_GRID_N = { 4, 8, 12, 20, 32, 48, 64 };

    // 28-byte vertex stride: vec4 aPosCoarse (16) + ubyte4 aColorEdge (4) + byte4 aNormal (4) + ubyte4 aMatWeights (4)
    private static final int VERTEX_STRIDE = 28;

    // Edge bitflags packed into aColor.a (matches uEdgeCoarseMask in LowPolyTriangleLodShader.vsh)
    private static final int EDGE_NORTH = 1 << 0; // iz == 0  (-Z)
    private static final int EDGE_SOUTH = 1 << 1; // iz == N  (+Z)
    private static final int EDGE_WEST  = 1 << 2; // ix == 0  (-X)
    private static final int EDGE_EAST  = 1 << 3; // ix == N  (+X)

    // Tightly packed per-level 2D billboard sapling tree grid (size depends strictly on distance to player in shader!)
    private static final int[]   TREE_CELL_SIZE   = { 6, 10, 18, 32 };
    private static final float[] TREE_DENSITY_MUL = { 1.35f, 1.45f, 1.55f, 1.65f };

    private static final int READY_GRID_SIZE = 32; // 32x32 regions = 4,096 x 4,096 blocks
    private static final int MAX_CACHED_PATCHES = 900;
    private static final int MAX_IN_FLIGHT_BUILDS = 24;

    private static final LowPolyTriangleLodRenderer INSTANCE = new LowPolyTriangleLodRenderer();

    public static LowPolyTriangleLodRenderer getInstance() {
        return INSTANCE;
    }

    private static final class PatchMeshData {
        final long key;
        final int level;
        final int px;
        final int pz;
        final int gridN;
        final long sessionId;
        final boolean hasLand;
        final float minY;
        final float maxY;
        final ByteBuffer vertBuf;
        final ShortBuffer idxBuf;
        final int indexCount;
        final ByteBuffer treeBuf;
        final int treeCount;

        PatchMeshData(long key, int level, int px, int pz, int gridN, long sessionId,
                      boolean hasLand, float minY, float maxY,
                      ByteBuffer vertBuf, ShortBuffer idxBuf, int indexCount,
                      ByteBuffer treeBuf, int treeCount) {
            this.key = key;
            this.level = level;
            this.px = px;
            this.pz = pz;
            this.gridN = gridN;
            this.sessionId = sessionId;
            this.hasLand = hasLand;
            this.minY = minY;
            this.maxY = maxY;
            this.vertBuf = vertBuf;
            this.idxBuf = idxBuf;
            this.indexCount = indexCount;
            this.treeBuf = treeBuf;
            this.treeCount = treeCount;
        }

        void free() {
            if (vertBuf != null) MemoryUtil.memFree(vertBuf);
            if (idxBuf != null) MemoryUtil.memFree(idxBuf);
            if (treeBuf != null) MemoryUtil.memFree(treeBuf);
        }
    }

    private static final class LowPolyPatch {
        final long key;
        final int level;
        final int px;
        final int pz;
        final float worldMinX;
        final float worldMinZ;
        final float worldMaxX;
        final float worldMaxZ;
        final float minY;
        final float maxY;
        final boolean hasLand;

        int vao = 0;
        int vbo = 0;
        int ebo = 0;
        int indexCount = 0;
        int treeVao = 0;
        int treeVbo = 0;
        int treeCount = 0;
        long lastUsedFrame = 0L;
        float lastDistSq = 0.0f;

        LowPolyPatch(PatchMeshData data) {
            this.key = data.key;
            this.level = data.level;
            this.px = data.px;
            this.pz = data.pz;
            int size = PATCH_SIZE[data.level];
            this.worldMinX = px * (float) size;
            this.worldMinZ = pz * (float) size;
            this.worldMaxX = worldMinX + size;
            this.worldMaxZ = worldMinZ + size;
            this.minY = data.minY;
            this.maxY = data.maxY;
            this.hasLand = data.hasLand;
        }

        void upload(PatchMeshData data) {
            if (!data.hasLand || data.indexCount == 0 || data.vertBuf == null || data.idxBuf == null) {
                this.indexCount = 0;
                return;
            }
            vao = GL41.glGenVertexArrays();
            vbo = GL41.glGenBuffers();
            ebo = GL41.glGenBuffers();

            GL41.glBindVertexArray(vao);

            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
            GL41.glBufferData(GL41.GL_ARRAY_BUFFER, data.vertBuf, GL41.GL_STATIC_DRAW);

            GL41.glBindBuffer(GL41.GL_ELEMENT_ARRAY_BUFFER, ebo);
            GL41.glBufferData(GL41.GL_ELEMENT_ARRAY_BUFFER, data.idxBuf, GL41.GL_STATIC_DRAW);

            GL41.glEnableVertexAttribArray(0);
            GL41.glVertexAttribPointer(0, 4, GL41.GL_FLOAT, false, VERTEX_STRIDE, 0);
            GL41.glEnableVertexAttribArray(1);
            GL41.glVertexAttribPointer(1, 4, GL41.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE, 16);
            GL41.glEnableVertexAttribArray(2);
            GL41.glVertexAttribPointer(2, 4, GL41.GL_BYTE, true, VERTEX_STRIDE, 20);
            GL41.glEnableVertexAttribArray(3);
            GL41.glVertexAttribPointer(3, 4, GL41.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE, 24);

            GL41.glBindVertexArray(0);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
            GL41.glBindBuffer(GL41.GL_ELEMENT_ARRAY_BUFFER, 0);

            this.indexCount = data.indexCount;

            if (data.treeCount > 0 && data.treeBuf != null) {
                treeVao = GL41.glGenVertexArrays();
                treeVbo = GL41.glGenBuffers();
                GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, treeVbo);
                GL41.glBufferData(GL41.GL_ARRAY_BUFFER, data.treeBuf, GL41.GL_STATIC_DRAW);
                GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
                BillboardTreeLodShader.setupInstancedVao(treeVao, treeVbo);
                this.treeCount = data.treeCount;
            }
        }

        void delete() {
            if (ebo != 0) { GL41.glDeleteBuffers(ebo); ebo = 0; }
            if (vbo != 0) { GL41.glDeleteBuffers(vbo); vbo = 0; }
            if (vao != 0) { GL41.glDeleteVertexArrays(vao); vao = 0; }
            if (treeVbo != 0) { GL41.glDeleteBuffers(treeVbo); treeVbo = 0; }
            if (treeVao != 0) { GL41.glDeleteVertexArrays(treeVao); treeVao = 0; }
            indexCount = 0;
            treeCount = 0;
        }
    }

    // Active render-thread patch cache & async build queues
    private final Map<Long, LowPolyPatch> patchCache = new HashMap<>();
    private final Set<Long> inFlightKeys = ConcurrentHashMap.newKeySet();
    private final Queue<PatchMeshData> readyUploads = new ConcurrentLinkedQueue<>();

    // Per-frame reusable selection containers (zero per-frame GC!)
    private final List<LowPolyPatch> selectedPatches = new ArrayList<>(256);
    private final List<LowPolyPatch> visiblePatchesThisFrame = new ArrayList<>(256);
    private int[] visibleEdgeMasks = new int[256];
    private final Set<Long> selectedKeySet = new HashSet<>(512);
    private final List<long[]> buildRequests = new ArrayList<>(64); // [key, level, px, pz, distSqInt]

    // 32x32 GL_R8 GPU readiness map tracking per-region Voxel LOD upload + rise progress
    private int voxelReadyTex = 0;
    private final ByteBuffer voxelReadyBuf = BufferUtils.createByteBuffer(READY_GRID_SIZE * READY_GRID_SIZE);
    private int readyOriginRx = 0;
    private int readyOriginRz = 0;
    private double lastReadyCamX = Double.NaN;
    private double lastReadyCamZ = Double.NaN;
    private int lastReadyConvDist = -1;
    private double lastReadyVanillaRad = -1.0;
    private long lastReadyUpdateMs = 0L;
    private boolean voxelReadyAnimating = true;
    private volatile boolean voxelReadyDirty = true;

    public void notifyVoxelMeshUploaded() {
        this.voxelReadyDirty = true;
    }

    private int activeGridN = DENSITY_GRID_N[2]; // default Med = 8
    private long activeSessionId = -1L;
    private long frameCounter = 0L;
    private int lastRenderedVertexCount = 0;
    private volatile boolean cacheDirty = false;

    private final ExecutorService patchPool = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 4)),
            r -> {
                Thread t = new Thread(r, "DistantAdventures-LowPolyCDLOD");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
    );

    private LowPolyTriangleLodRenderer() {}

    /** Packs (level [0..3], px [-2^29..2^29], pz [-2^29..2^29]) losslessly into 64-bit key. */
    private static long packKey(int level, int px, int pz) {
        return (((long) (level & 0x3)) << 60)
                | (((long) (px & 0x3FFFFFFF)) << 30)
                | ((long) (pz & 0x3FFFFFFF));
    }

    private static int floorDiv2(int v) {
        return v >> 1;
    }

    private static int clamp127(float v) {
        int n = Math.round(v * 127.0f);
        return Math.max(-127, Math.min(127, n));
    }

    /**
     * Exact 2-ring analytical sky-visibility along a single azimuth ray (Horizon-Based Ambient Occlusion).
     * Evaluates max positive tangent slope across 1-cell and 2-cell offsets -> cos^2(horizonAngle) in (0..1].
     */
    private static float hbaoRayVis(float h0, float h1, float h2, float invD1, float invD2) {
        float t1 = (h1 > h0) ? (h1 - h0) * invD1 : 0.0f;
        float t2 = (h2 > h0) ? (h2 - h0) * invD2 : 0.0f;
        float t = (t1 > t2) ? t1 : t2;
        return 1.0f / (1.0f + t * t);
    }

    private static byte clamp255(float v) {
        int n = Math.round(v * 255.0f);
        return (byte) Math.max(0, Math.min(255, n));
    }

    public void markDirty() {
        this.cacheDirty = true;
    }

    public void update(double camX, double camZ, double vanillaRadius, int maxDistance) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!cfg.isLowPolyHorizonActive(vanillaRadius)) {
            return;
        }
        int density = Math.max(1, Math.min(DENSITY_GRID_N.length, cfg.lowPolyDensity));
        int desiredN = DENSITY_GRID_N[density - 1];
        long sessionId = LodManager.getInstance().getWorldSessionId();
        boolean sessionMatches = (sessionId == activeSessionId && desiredN == activeGridN);

        // Pre-warm root L3 patches around spawn/player asynchronously (e.g. during loading screen)
        int rootSize = PATCH_SIZE[MAX_LEVEL];
        double reach = maxDistance + rootSize * 0.5;
        int minPx = (int) Math.floor((camX - reach) / (double) rootSize);
        int maxPx = (int) Math.floor((camX + reach) / (double) rootSize);
        int minPz = (int) Math.floor((camZ - reach) / (double) rootSize);
        int maxPz = (int) Math.floor((camZ + reach) / (double) rootSize);

        for (int pz = minPz; pz <= maxPz; pz++) {
            for (int px = minPx; px <= maxPx; px++) {
                long key = packKey(MAX_LEVEL, px, pz);
                if ((!sessionMatches || !patchCache.containsKey(key)) && inFlightKeys.size() < MAX_IN_FLIGHT_BUILDS) {
                    submitPatchBuild(key, MAX_LEVEL, px, pz, desiredN, sessionId);
                }
            }
        }
    }

    private void submitPatchBuild(long key, int level, int px, int pz, int gridN, long sessionId) {
        if (!inFlightKeys.add(key)) return;
        patchPool.submit(() -> {
            try {
                if (sessionId != LodManager.getInstance().getWorldSessionId()) return;
                PatchMeshData built = buildPatchOffThread(key, level, px, pz, gridN, sessionId);
                if (built != null) {
                    if (sessionId == LodManager.getInstance().getWorldSessionId()) {
                        readyUploads.offer(built);
                    } else {
                        built.free();
                    }
                }
            } catch (Throwable t) {
                LOGGER.error("Error building CDLOD Low-Poly patch L{} ({}, {})", level, px, pz, t);
            } finally {
                inFlightKeys.remove(key);
            }
        });
    }

    /**
     * Samples a single world-anchored CDLOD patch with a 2-cell halo so shared boundary vertices
     * compute BIT-FOR-BIT IDENTICAL smooth normals & 2-pass diffused material weights across adjacent patches!
     */
    private PatchMeshData buildPatchOffThread(long key, int level, int px, int pz, int gridN, long sessionId) {
        FastTerrainSampler sampler = FastTerrainSampler.getInstance();
        LodManager manager = LodManager.getInstance();
        int seaLevel = manager.seaLevel;
        float seaFloorY = (float) seaLevel - 3.5f;

        int patchBlocks = PATCH_SIZE[level];
        double cellStep = (double) patchBlocks / (double) gridN;
        double originX = px * (double) patchBlocks;
        double originZ = pz * (double) patchBlocks;

        // Sample (gridN + 5) x (gridN + 5) grid (2-cell halo on all 4 sides -> exact cross-patch parity!)
        final int HALO = 2;
        final int S = gridN + 1 + HALO * 2;
        final int total = S * S;

        float[] h = new float[total];
        int[] grass = new int[total];
        byte[] mat = new byte[total];
        boolean[] land = new boolean[total];
        Biome[] biomes = new Biome[total];

        FastTerrainSampler.HorizonPointSample sample = new FastTerrainSampler.HorizonPointSample();
        boolean anyInteriorLand = false;

        for (int gz = 0; gz < S; gz++) {
            if ((gz & 3) == 0 && sessionId != manager.getWorldSessionId()) return null;
            int iz = gz - HALO;
            double wz = originZ + iz * cellStep;
            int row = gz * S;
            for (int gx = 0; gx < S; gx++) {
                int ix = gx - HALO;
                double wx = originX + ix * cellStep;
                int idx = row + gx;

                sampler.sampleHorizonPoint((int) Math.round(wx), (int) Math.round(wz), sample);
                grass[idx] = (sample.grassRgb != 0) ? sample.grassRgb : LodColorResolver.COLOR_GRASS;
                if (!sample.isWater && sample.height > seaLevel + 0.25f) {
                    h[idx] = sample.height;
                    mat[idx] = sample.material;
                    land[idx] = true;
                    biomes[idx] = sample.biome;
                    if (ix >= -1 && ix <= gridN + 1 && iz >= -1 && iz <= gridN + 1) {
                        anyInteriorLand = true;
                    }
                } else {
                    h[idx] = seaFloorY;
                    mat[idx] = FastTerrainSampler.MAT_GRASS;
                    land[idx] = false;
                    biomes[idx] = null;
                }
            }
        }

        if (!anyInteriorLand) {
            return new PatchMeshData(key, level, px, pz, gridN, sessionId, false, seaFloorY, seaFloorY, null, null, 0, null, 0);
        }

        // 1. Initialize 5-material weights + propagate coastal land materials onto adjacent shore water vertices
        float[] wSnow = new float[total];
        float[] wSand = new float[total];
        float[] wStone = new float[total];
        float[] wScorched = new float[total];
        for (int i = 0; i < total; i++) {
            if (!land[i]) continue;
            byte m = mat[i];
            if (m == FastTerrainSampler.MAT_SNOW)     wSnow[i] = 1.0f;
            if (m == FastTerrainSampler.MAT_SAND)     wSand[i] = 1.0f;
            if (m == FastTerrainSampler.MAT_STONE)    wStone[i] = 1.0f;
            if (m == FastTerrainSampler.MAT_SCORCHED) wScorched[i] = 1.0f;
        }
        for (int gz = 1; gz < S - 1; gz++) {
            int row = gz * S;
            for (int gx = 1; gx < S - 1; gx++) {
                int i = row + gx;
                if (land[i]) continue;
                float sn = 0, sa = 0, st = 0, sc = 0;
                int cnt = 0;
                int n0 = i - 1, n1 = i + 1, n2 = i - S, n3 = i + S;
                if (land[n0]) { sn += wSnow[n0]; sa += wSand[n0]; st += wStone[n0]; sc += wScorched[n0]; cnt++; }
                if (land[n1]) { sn += wSnow[n1]; sa += wSand[n1]; st += wStone[n1]; sc += wScorched[n1]; cnt++; }
                if (land[n2]) { sn += wSnow[n2]; sa += wSand[n2]; st += wStone[n2]; sc += wScorched[n2]; cnt++; }
                if (land[n3]) { sn += wSnow[n3]; sa += wSand[n3]; st += wStone[n3]; sc += wScorched[n3]; cnt++; }
                if (cnt > 0) {
                    float inv = 1.0f / cnt;
                    wSnow[i] = sn * inv; wSand[i] = sa * inv; wStone[i] = st * inv; wScorched[i] = sc * inv;
                }
            }
        }

        // 2. 2-pass 4-neighbor Laplacian diffusion (exact same kernel across adjacent patches via 2-cell halo!)
        float[] tmpSn = new float[total];
        float[] tmpSa = new float[total];
        float[] tmpSt = new float[total];
        float[] tmpSc = new float[total];
        for (int pass = 0; pass < 2; pass++) {
            System.arraycopy(wSnow, 0, tmpSn, 0, total);
            System.arraycopy(wSand, 0, tmpSa, 0, total);
            System.arraycopy(wStone, 0, tmpSt, 0, total);
            System.arraycopy(wScorched, 0, tmpSc, 0, total);
            for (int gz = 1; gz < S - 1; gz++) {
                int row = gz * S;
                for (int gx = 1; gx < S - 1; gx++) {
                    int i = row + gx;
                    boolean selfLand = land[i];
                    float sn = wSnow[i] * 2.0f;
                    float sa = wSand[i] * 2.0f;
                    float st = wStone[i] * 2.0f;
                    float sc = wScorched[i] * 2.0f;
                    float wSum = 2.0f;
                    int n0 = i - 1, n1 = i + 1, n2 = i - S, n3 = i + S;
                    if (selfLand || land[n0]) { sn += wSnow[n0]; sa += wSand[n0]; st += wStone[n0]; sc += wScorched[n0]; wSum += 1.0f; }
                    if (selfLand || land[n1]) { sn += wSnow[n1]; sa += wSand[n1]; st += wStone[n1]; sc += wScorched[n1]; wSum += 1.0f; }
                    if (selfLand || land[n2]) { sn += wSnow[n2]; sa += wSand[n2]; st += wStone[n2]; sc += wScorched[n2]; wSum += 1.0f; }
                    if (selfLand || land[n3]) { sn += wSnow[n3]; sa += wSand[n3]; st += wStone[n3]; sc += wScorched[n3]; wSum += 1.0f; }
                    float inv = 1.0f / wSum;
                    tmpSn[i] = sn * inv; tmpSa[i] = sa * inv; tmpSt[i] = st * inv; tmpSc[i] = sc * inv;
                }
            }
            System.arraycopy(tmpSn, 0, wSnow, 0, total);
            System.arraycopy(tmpSa, 0, wSand, 0, total);
            System.arraycopy(tmpSt, 0, wStone, 0, total);
            System.arraycopy(tmpSc, 0, wScorched, 0, total);
        }

        // 3. Compute exact smooth vertex normals + 2-ring HBAO across [HALO .. HALO + gridN]
        // (100% continuous & bit-for-bit identical on shared edges of neighboring patches because HALO = 2!)
        float invTwoStep = (float) (1.0 / (2.0 * cellStep));
        float invStep1 = (float) (1.0 / Math.max(1.0, cellStep));
        float invStep1Diag = invStep1 * 0.70710678f;
        float invStep2 = invStep1 * 0.5f;
        float invStep2Diag = invStep1Diag * 0.5f;
        int vDim = gridN + 1;
        int vertCount = vDim * vDim;
        boolean[] vertAboveSea = new boolean[vertCount];
        float[] gridYFine = new float[vertCount];
        float[] gridYCoarse = new float[vertCount];
        float[] gridNy = new float[vertCount];
        ByteBuffer vertBuf = MemoryUtil.memAlloc(vertCount * VERTEX_STRIDE);

        float minY = Float.POSITIVE_INFINITY;
        float maxY = Float.NEGATIVE_INFINITY;
        float seaThresh = (float) seaLevel + 0.25f;

        for (int iz = 0; iz <= gridN; iz++) {
            int gz = iz + HALO;
            float wz = (float) (originZ + iz * cellStep);
            int row = gz * S;
            int vRow = iz * vDim;
            for (int ix = 0; ix <= gridN; ix++) {
                int gx = ix + HALO;
                float wx = (float) (originX + ix * cellStep);
                int idx = row + gx;

                float yFine = h[idx];
                // Exact CDLOD coarse parent Y:
                // - Even (ix, iz): aligns identically with parent vertex -> yCoarse == yFine
                // - Horizontal odd edge (ix odd, iz even): exact midpoint of (ix-1, iz) & (ix+1, iz)
                // - Vertical odd edge (ix even, iz odd):   exact midpoint of (ix, iz-1) & (ix, iz+1)
                // - Diagonal quad center (ix odd, iz odd): exact midpoint of (ix-1, iz-1) & (ix+1, iz+1)
                //   matching our fixed (0,0)->(1,1) diagonal split -> 100% coplanar with parent triangles!
                float yCoarse;
                boolean oddX = (ix & 1) != 0;
                boolean oddZ = (iz & 1) != 0;
                if (!oddX && !oddZ) {
                    yCoarse = yFine;
                } else if (oddX && !oddZ) {
                    yCoarse = 0.5f * (h[idx - 1] + h[idx + 1]);
                } else if (!oddX) {
                    yCoarse = 0.5f * (h[idx - S] + h[idx + S]);
                } else {
                    yCoarse = 0.5f * (h[idx - S - 1] + h[idx + S + 1]);
                }

                vertAboveSea[vRow + ix] = (yFine > seaThresh || yCoarse > seaThresh);
                gridYFine[vRow + ix] = yFine;
                gridYCoarse[vRow + ix] = yCoarse;

                if (yFine < minY) minY = yFine;
                if (yFine > maxY) maxY = yFine;
                if (yCoarse < minY) minY = yCoarse;
                if (yCoarse > maxY) maxY = yCoarse;

                // Smooth central-difference surface normal (guaranteed identical across shared patch edges!)
                float dhdx = (h[idx + 1] - h[idx - 1]) * invTwoStep;
                float dhdz = (h[idx + S] - h[idx - S]) * invTwoStep;
                float nx = -dhdx;
                float ny = 1.0f;
                float nz = -dhdz;
                float nLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (nLen > 1e-5f) {
                    float invN = 1.0f / nLen;
                    nx *= invN; ny *= invN; nz *= invN;
                }
                gridNy[vRow + ix] = ny;

                // Pack border edge bitflags into aColor.a so VSH locks any edge touching a coarser (L+1) neighbor
                int edgeFlags = 0;
                if (iz == 0)     edgeFlags |= EDGE_NORTH;
                if (iz == gridN) edgeFlags |= EDGE_SOUTH;
                if (ix == 0)     edgeFlags |= EDGE_WEST;
                if (ix == gridN) edgeFlags |= EDGE_EAST;

                int gCol = grass[idx];
                float sn = wSnow[idx], sa = wSand[idx], st = wStone[idx], sc = wScorched[idx];
                float sum = sn + sa + st + sc;
                if (sum > 1.0f) {
                    float invS = 1.0f / sum;
                    sn *= invS; sa *= invS; st *= invS; sc *= invS;
                }

                // 2-ring Horizon-Based Ambient Occlusion (HBAO) + 3x3 smoothed forest canopy grounding (Issue 21)
                // Packs directly into unused aNormal.w byte -> zero extra vertex stride & zero seams across patch borders!
                float h0 = yFine;
                float skyVis = hbaoRayVis(h0, h[idx + 1],         h[idx + 2],         invStep1,     invStep2)
                             + hbaoRayVis(h0, h[idx - 1],         h[idx - 2],         invStep1,     invStep2)
                             + hbaoRayVis(h0, h[idx + S],         h[idx + 2 * S],     invStep1,     invStep2)
                             + hbaoRayVis(h0, h[idx - S],         h[idx - 2 * S],     invStep1,     invStep2)
                             + hbaoRayVis(h0, h[idx + S + 1],     h[idx + 2 * S + 2], invStep1Diag, invStep2Diag)
                             + hbaoRayVis(h0, h[idx + S - 1],     h[idx + 2 * S - 2], invStep1Diag, invStep2Diag)
                             + hbaoRayVis(h0, h[idx - S + 1],     h[idx - 2 * S + 2], invStep1Diag, invStep2Diag)
                             + hbaoRayVis(h0, h[idx - S - 1],     h[idx - 2 * S - 2], invStep1Diag, invStep2Diag);
                skyVis *= 0.125f;

                int forestCnt = 0;
                for (int oz = -1; oz <= 1; oz++) {
                    int rOff = idx + oz * S;
                    if (land[rOff - 1] && FastTerrainSampler.isForestBiome(biomes[rOff - 1])) forestCnt++;
                    if (land[rOff]     && FastTerrainSampler.isForestBiome(biomes[rOff]))     forestCnt++;
                    if (land[rOff + 1] && FastTerrainSampler.isForestBiome(biomes[rOff + 1])) forestCnt++;
                }
                float canopyAo = 1.0f - 0.07f * (forestCnt * (1.0f / 9.0f));
                float vertexAo = Math.max(0.55f, Math.min(1.0f, skyVis * canopyAo));

                // Loc 0: vec4 aPosCoarse (16 bytes)
                vertBuf.putFloat(wx);
                vertBuf.putFloat(yFine);
                vertBuf.putFloat(wz);
                vertBuf.putFloat(yCoarse);
                // Loc 1: ubyte4 aColor (4 bytes: pure BTA grass RGB + packed edgeFlags in alpha)
                vertBuf.put((byte) ((gCol >> 16) & 0xFF));
                vertBuf.put((byte) ((gCol >> 8) & 0xFF));
                vertBuf.put((byte) (gCol & 0xFF));
                vertBuf.put((byte) (edgeFlags & 0xFF));
                // Loc 2: byte4 aNormal (4 bytes: smooth shared vertex normal + packed HBAO/canopy AO in w)
                vertBuf.put((byte) clamp127(nx));
                vertBuf.put((byte) clamp127(ny));
                vertBuf.put((byte) clamp127(nz));
                vertBuf.put((byte) clamp127(vertexAo));
                // Loc 3: ubyte4 aMatWeights (4 bytes: snow, sand, stone, scorched)
                vertBuf.put(clamp255(sn));
                vertBuf.put(clamp255(sa));
                vertBuf.put(clamp255(st));
                vertBuf.put(clamp255(sc));
            }
        }
        vertBuf.flip();

        // 4. Emit indexed triangles for any quad where fine OR morphed coarse surface rises above sea level
        int maxIndices = gridN * gridN * 6;
        ShortBuffer idxBuf = MemoryUtil.memAllocShort(maxIndices);
        int idxCount = 0;
        for (int iz = 0; iz < gridN; iz++) {
            int vRow0 = iz * vDim;
            int vRow1 = (iz + 1) * vDim;
            for (int ix = 0; ix < gridN; ix++) {
                int i00 = vRow0 + ix;
                int i10 = vRow0 + ix + 1;
                int i01 = vRow1 + ix;
                int i11 = vRow1 + ix + 1;
                if (!vertAboveSea[i00] && !vertAboveSea[i10] && !vertAboveSea[i01] && !vertAboveSea[i11]) continue;

                short v00 = (short) i00;
                short v10 = (short) i10;
                short v01 = (short) i01;
                short v11 = (short) i11;

                // Fixed (v00 -- v11) diagonal with CCW (+Y normal) winding matching CDLOD parent planes!
                idxBuf.put(v00); idxBuf.put(v01); idxBuf.put(v11);
                idxBuf.put(v00); idxBuf.put(v11); idxBuf.put(v10);
                idxCount += 6;
            }
        }
        idxBuf.flip();

        if (idxCount == 0) {
            MemoryUtil.memFree(vertBuf);
            MemoryUtil.memFree(idxBuf);
            return new PatchMeshData(key, level, px, pz, gridN, sessionId, false, seaFloorY, seaFloorY, null, null, 0, null, 0);
        }

        // 5. Generate compact world-anchored 2D billboard sapling tree instances matching exact patch triangles & biomes!
        ByteBuffer treeBuf = null;
        int treeCount = 0;
        if (DistantAdventuresConfig.getInstance().billboardTreeLods) {
            World world = manager.getCurrentWorld();
            long worldSeed = (world != null) ? world.getRandomSeed() : 0L;
            int cellSize = TREE_CELL_SIZE[Math.max(0, Math.min(TREE_CELL_SIZE.length - 1, level))];
            float densityMul = TREE_DENSITY_MUL[Math.max(0, Math.min(TREE_DENSITY_MUL.length - 1, level))];

            int minTcX = Math.floorDiv((int) Math.floor(originX), cellSize);
            int maxTcX = Math.floorDiv((int) Math.ceil(originX + patchBlocks) - 1, cellSize);
            int minTcZ = Math.floorDiv((int) Math.floor(originZ), cellSize);
            int maxTcZ = Math.floorDiv((int) Math.ceil(originZ + patchBlocks) - 1, cellSize);
            int maxTrees = Math.max(1, (maxTcX - minTcX + 1) * (maxTcZ - minTcZ + 1));

            ByteBuffer tmpTrees = MemoryUtil.memAlloc(maxTrees * BillboardTreeLodShader.INSTANCE_STRIDE);
            float[] scaleOut = new float[2];
            double invCellStep = 1.0 / cellStep;

            for (int tcz = minTcZ; tcz <= maxTcZ; tcz++) {
                for (int tcx = minTcX; tcx <= maxTcX; tcx++) {
                    long cellSeed = ProceduralTreeSynthesizer.hashTreeCell(tcx, tcz, worldSeed);
                    int offX = (int) Math.floorMod(cellSeed, cellSize);
                    int offZ = (int) Math.floorMod(cellSeed >>> 8, cellSize);
                    int tx = tcx * cellSize + offX;
                    int tz = tcz * cellSize + offZ;

                    if (tx < originX || tx >= originX + patchBlocks || tz < originZ || tz >= originZ + patchBlocks) {
                        continue;
                    }

                    double fx = (tx - originX) * invCellStep;
                    double fz = (tz - originZ) * invCellStep;
                    int cIx = Math.max(0, Math.min(gridN - 1, (int) Math.floor(fx)));
                    int cIz = Math.max(0, Math.min(gridN - 1, (int) Math.floor(fz)));
                    float ux = (float) Math.max(0.0, Math.min(1.0, fx - cIx));
                    float uz = (float) Math.max(0.0, Math.min(1.0, fz - cIz));

                    // Strict all-land triangle check: EVERY vertex of the containing triangle MUST be solid dry land!
                    // Prevents coastal-slope triangles (spanning a land corner and an ocean corner) from EVER spawning
                    // trees out over ocean water, even on coarse L2/L3 patches.
                    int g00 = (cIz + HALO) * S + (cIx + HALO);
                    int g10 = g00 + 1;
                    int g01 = g00 + S;
                    int g11 = g01 + 1;
                    int gThird = (uz >= ux) ? g01 : g10;
                    if (!land[g00] || !land[g11] || !land[gThird]) continue;

                    // Nearest grid sample for biome/material lookup
                    int nearIx = Math.max(0, Math.min(gridN, (int) Math.round(fx)));
                    int nearIz = Math.max(0, Math.min(gridN, (int) Math.round(fz)));
                    int gIdx = (nearIz + HALO) * S + (nearIx + HALO);
                    if (!land[gIdx]) continue;
                    Biome biome = biomes[gIdx];
                    if (biome == null) continue;

                    // Reject steep rock cliffs (ny < 0.72) so trees never jut horizontally out of cliff faces
                    int v00 = cIz * vDim + cIx;
                    int v10 = v00 + 1;
                    int v01 = v00 + vDim;
                    int v11 = v01 + 1;
                    if (!vertAboveSea[v00] && !vertAboveSea[v10] && !vertAboveSea[v01] && !vertAboveSea[v11]) continue;

                    float nyInterp = 0.25f * (gridNy[v00] + gridNy[v10] + gridNy[v01] + gridNy[v11]);
                    if (nyInterp < 0.72f) continue;

                    // Exact barycentric height on the matching CDLOD triangle (fixed (0,0)-(1,1) diagonal)
                    float yFine;
                    float yCoarse;
                    if (uz >= ux) {
                        float w00 = 1.0f - uz;
                        float w01 = uz - ux;
                        float w11 = ux;
                        yFine   = gridYFine[v00]   * w00 + gridYFine[v01]   * w01 + gridYFine[v11]   * w11;
                        yCoarse = gridYCoarse[v00] * w00 + gridYCoarse[v01] * w01 + gridYCoarse[v11] * w11;
                    } else {
                        float w00 = 1.0f - ux;
                        float w10 = ux - uz;
                        float w11 = uz;
                        yFine   = gridYFine[v00]   * w00 + gridYFine[v10]   * w10 + gridYFine[v11]   * w11;
                        yCoarse = gridYCoarse[v00] * w00 + gridYCoarse[v10] * w10 + gridYCoarse[v11] * w11;
                    }
                    // Require BOTH fine and morphed coarse elevation safely above sea level
                    if (yFine <= seaLevel + 1.25f || yCoarse <= seaLevel + 0.75f) continue;

                    boolean nearWater = (yFine <= seaLevel + 8.0f)
                            && (!land[g00 - 1] || !land[g10 + 1] || !land[g00 - S] || !land[g01 + S]
                                || !land[g01 - 1] || !land[g11 + 1] || !land[g10 - S] || !land[g11 + S]
                                || !land[g10] || !land[g01]);
                    int sapling = ProceduralTreeSynthesizer.pickBillboardTree(
                            biome, mat[gIdx], tx, tz, cellSeed, worldSeed, nearWater, densityMul, scaleOut);
                    if (sapling < 0) continue;

                    // Store natural un-inflated size; BillboardTreeLodShader scales strictly by player distance (closer = bigger!)
                    float w = scaleOut[0];
                    float th = scaleOut[1];
                    int flipX = (int) ((cellSeed >>> 32) & 1L);
                    int shadeByte = (int) ((cellSeed >>> 40) & 0xFFL);
                    int edgeFlags = 0;
                    if (cIz == 0)         edgeFlags |= EDGE_NORTH;
                    if (cIz == gridN - 1) edgeFlags |= EDGE_SOUTH;
                    if (cIx == 0)         edgeFlags |= EDGE_WEST;
                    if (cIx == gridN - 1) edgeFlags |= EDGE_EAST;

                    tmpTrees.putFloat((float) tx + 0.5f);
                    tmpTrees.putFloat(yFine);
                    tmpTrees.putFloat((float) tz + 0.5f);
                    tmpTrees.putFloat(yCoarse);
                    tmpTrees.putFloat(w);
                    tmpTrees.putFloat(th);
                    tmpTrees.put((byte) (sapling & 0xFF));
                    tmpTrees.put((byte) (flipX & 0xFF));
                    tmpTrees.put((byte) (shadeByte & 0xFF));
                    tmpTrees.put((byte) (edgeFlags & 0xFF));
                    treeCount++;
                    if (yFine + th > maxY) maxY = yFine + th;
                }
            }
            tmpTrees.flip();
            if (treeCount > 0) {
                treeBuf = MemoryUtil.memAlloc(tmpTrees.remaining());
                treeBuf.put(tmpTrees).flip();
            }
            MemoryUtil.memFree(tmpTrees);
        }

        return new PatchMeshData(key, level, px, pz, gridN, sessionId, true, minY, maxY, vertBuf, idxBuf, idxCount, treeBuf, treeCount);
    }

    /**
     * Top-down CDLOD quadtree node selection:
     * Splits individual world-space patches progressively into 4 finer children ONLY when closer than
     * SPLIT_RADIUS[level - 1] AND all 4 children have finished building (otherwise renders parent cleanly
     * while scheduling the missing children asynchronously — ZERO holes while streaming!).
     */
    private void selectQuadtreeNode(int level, int px, int pz, double camX, double camZ, double maxDistSq) {
        int size = PATCH_SIZE[level];
        double minX = px * (double) size;
        double minZ = pz * (double) size;
        double maxX = minX + size;
        double maxZ = minZ + size;

        // Closest horizontal point on patch AABB to camera
        double cdx = Math.max(0.0, Math.max(minX - camX, camX - maxX));
        double cdz = Math.max(0.0, Math.max(minZ - camZ, camZ - maxZ));
        double closestDistSq = cdx * cdx + cdz * cdz;
        if (closestDistSq > maxDistSq) {
            return;
        }

        // Should this section subdivide to level - 1?
        if (level > 0) {
            double splitR = SPLIT_RADIUS[level - 1];
            double centerX = minX + size * 0.5;
            double centerZ = minZ + size * 0.5;
            double centerDistSq = (centerX - camX) * (centerX - camX) + (centerZ - camZ) * (centerZ - camZ);
            if (centerDistSq < splitR * splitR) {
                int childLevel = level - 1;
                int cpx0 = px << 1;
                int cpz0 = pz << 1;

                long k00 = packKey(childLevel, cpx0,     cpz0);
                long k10 = packKey(childLevel, cpx0 + 1, cpz0);
                long k01 = packKey(childLevel, cpx0,     cpz0 + 1);
                long k11 = packKey(childLevel, cpx0 + 1, cpz0 + 1);

                LowPolyPatch p00 = patchCache.get(k00);
                LowPolyPatch p10 = patchCache.get(k10);
                LowPolyPatch p01 = patchCache.get(k01);
                LowPolyPatch p11 = patchCache.get(k11);

                if (p00 != null && p10 != null && p01 != null && p11 != null) {
                    // All 4 finer sections are ready -> recurse progressively into each child!
                    selectQuadtreeNode(childLevel, cpx0,     cpz0,     camX, camZ, maxDistSq);
                    selectQuadtreeNode(childLevel, cpx0 + 1, cpz0,     camX, camZ, maxDistSq);
                    selectQuadtreeNode(childLevel, cpx0,     cpz0 + 1, camX, camZ, maxDistSq);
                    selectQuadtreeNode(childLevel, cpx0 + 1, cpz0 + 1, camX, camZ, maxDistSq);
                    return;
                } else {
                    // Queue any missing children asynchronously while keeping the parent visible with ZERO hole!
                    long distPriority = (long) Math.min(Integer.MAX_VALUE, Math.round(centerDistSq));
                    if (p00 == null) buildRequests.add(new long[]{ k00, childLevel, cpx0,     cpz0,     distPriority });
                    if (p10 == null) buildRequests.add(new long[]{ k10, childLevel, cpx0 + 1, cpz0,     distPriority });
                    if (p01 == null) buildRequests.add(new long[]{ k01, childLevel, cpx0,     cpz0 + 1, distPriority });
                    if (p11 == null) buildRequests.add(new long[]{ k11, childLevel, cpx0 + 1, cpz0 + 1, distPriority });
                }
            }
        }

        long key = packKey(level, px, pz);
        LowPolyPatch patch = patchCache.get(key);
        if (patch != null) {
            patch.lastUsedFrame = frameCounter;
            selectedKeySet.add(key);
            if (patch.hasLand && patch.vao != 0 && patch.indexCount > 0) {
                selectedPatches.add(patch);
            }
        } else {
            double cx = minX + size * 0.5;
            double cz = minZ + size * 0.5;
            long distPriority = (long) Math.min(Integer.MAX_VALUE, Math.round((cx - camX) * (cx - camX) + (cz - camZ) * (cz - camZ)));
            buildRequests.add(new long[]{ key, level, px, pz, distPriority });
        }
    }

    /**
     * Computes exact 4-bit edge-coarse mask telling the vertex shader which sides of this patch touch
     * a coarser (L+1) selected neighbor patch -> mathematically guarantees 0 holes / 0 T-junctions!
     */
    private int computeEdgeCoarseMask(LowPolyPatch patch) {
        int level = patch.level;
        if (level >= MAX_LEVEL) return 0;

        int mask = 0;
        int px = patch.px;
        int pz = patch.pz;
        int parentPx = floorDiv2(px);
        int parentPz = floorDiv2(pz);

        // North (-Z): only check if pz - 1 crosses into a different parent node
        int nPz = floorDiv2(pz - 1);
        if (nPz != parentPz && isAncestorSelected(level + 1, parentPx, nPz)) {
            mask |= EDGE_NORTH;
        }
        // South (+Z)
        int sPz = floorDiv2(pz + 1);
        if (sPz != parentPz && isAncestorSelected(level + 1, parentPx, sPz)) {
            mask |= EDGE_SOUTH;
        }
        // West (-X)
        int wPx = floorDiv2(px - 1);
        if (wPx != parentPx && isAncestorSelected(level + 1, wPx, parentPz)) {
            mask |= EDGE_WEST;
        }
        // East (+X)
        int ePx = floorDiv2(px + 1);
        if (ePx != parentPx && isAncestorSelected(level + 1, ePx, parentPz)) {
            mask |= EDGE_EAST;
        }
        return mask;
    }

    private boolean isAncestorSelected(int level, int px, int pz) {
        int curL = level;
        int curPx = px;
        int curPz = pz;
        while (curL <= MAX_LEVEL) {
            if (selectedKeySet.contains(packKey(curL, curPx, curPz))) {
                return true;
            }
            curPx = floorDiv2(curPx);
            curPz = floorDiv2(curPz);
            curL++;
        }
        return false;
    }

    /**
     * Updates the 32x32 GL_R8 GPU readiness texture (1 KB!) synchronized 1:1 with Voxel LOD rise timing:
     * - Unloaded Voxel LOD regions -> ready = 0.0 (Low-Poly stays at 100% full height, ZERO premature gap!)
     * - Loading/approaching Voxel LOD regions -> ready ramps 0.0 -> 1.0 over the EXACT same 650ms upload rise
     *   and tight 44m [convDist - 44 .. convDist] band as LodRegion.computeYAnimOffset(), so Low-Poly dives
     *   into the sea AT THE EXACT SAME TIME Voxel LOD rises out of the sea!
     */
    private void updateAndBindVoxelReadyTexture(double camX, double camZ, double vanillaRadius, DistantAdventuresConfig cfg) {
        if (voxelReadyTex == 0) {
            voxelReadyTex = GL41.glGenTextures();
            GL41.glActiveTexture(GL41.GL_TEXTURE5);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, voxelReadyTex);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_MIN_FILTER, GL41.GL_LINEAR);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_MAG_FILTER, GL41.GL_LINEAR);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_WRAP_S, GL41.GL_CLAMP_TO_EDGE);
            GL41.glTexParameteri(GL41.GL_TEXTURE_2D, GL41.GL_TEXTURE_WRAP_T, GL41.GL_CLAMP_TO_EDGE);
            GL41.glPixelStorei(GL41.GL_UNPACK_ALIGNMENT, 1);
            voxelReadyBuf.clear();
            for (int i = 0; i < READY_GRID_SIZE * READY_GRID_SIZE; i++) voxelReadyBuf.put((byte) 0);
            voxelReadyBuf.flip();
            GL41.glTexImage2D(GL41.GL_TEXTURE_2D, 0, GL41.GL_R8, READY_GRID_SIZE, READY_GRID_SIZE, 0,
                    GL41.GL_RED, GL41.GL_UNSIGNED_BYTE, voxelReadyBuf);
            GL41.glPixelStorei(GL41.GL_UNPACK_ALIGNMENT, 4);
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
        }

        long nowMs = System.currentTimeMillis();
        int convDist = cfg.conventionalLodDistance;
        double moveDx = Double.isNaN(lastReadyCamX) ? 9999.0 : (camX - lastReadyCamX);
        double moveDz = Double.isNaN(lastReadyCamZ) ? 9999.0 : (camZ - lastReadyCamZ);
        boolean moved = (moveDx * moveDx + moveDz * moveDz) >= 4.0;
        boolean cfgChanged = (convDist != lastReadyConvDist) || Math.abs(vanillaRadius - lastReadyVanillaRad) > 1.0;
        boolean animTick = voxelReadyAnimating && (nowMs - lastReadyUpdateMs >= 33L);
        if (!voxelReadyDirty && !moved && !cfgChanged && !animTick) {
            return;
        }
        voxelReadyDirty = false;
        lastReadyCamX = camX;
        lastReadyCamZ = camZ;
        lastReadyConvDist = convDist;
        lastReadyVanillaRad = vanillaRadius;
        lastReadyUpdateMs = nowMs;

        int camRx = (int) Math.floor(camX / (double) LodRegion.REGION_BLOCKS);
        int camRz = (int) Math.floor(camZ / (double) LodRegion.REGION_BLOCKS);
        this.readyOriginRx = camRx - (READY_GRID_SIZE / 2);
        this.readyOriginRz = camRz - (READY_GRID_SIZE / 2);

        LodManager manager = LodManager.getInstance();
        double convDistSq = (double) convDist * convDist;
        double vanillaInner = Math.max(0.0, vanillaRadius - 12.0);
        double vanillaInnerSq = vanillaInner * vanillaInner;
        boolean diveRise = cfg.voxelLodRiseAnimation || cfg.multiplaneCarouselAnimation;
        boolean anyAnimating = false;

        voxelReadyBuf.clear();
        for (int gz = 0; gz < READY_GRID_SIZE; gz++) {
            int rz = readyOriginRz + gz;
            double centerZ = rz * (double) LodRegion.REGION_BLOCKS + 64.0;
            double dz = centerZ - camZ;
            double dzSq = dz * dz;
            for (int gx = 0; gx < READY_GRID_SIZE; gx++) {
                int rx = readyOriginRx + gx;
                double centerX = rx * (double) LodRegion.REGION_BLOCKS + 64.0;
                double dx = centerX - camX;
                double dSq = dx * dx + dzSq;

                float ready = 0.0f;
                if (dSq <= vanillaInnerSq) {
                    ready = 1.0f;
                } else if (dSq <= convDistSq) {
                    LodRegion reg = manager.getRegion(rx, rz);
                    if (reg != null && reg.hasUploadedMesh()) {
                        float timeReady = 1.0f;
                        if (diveRise) {
                            long upTs = reg.getUploadTimestampMs();
                            if (upTs > 0L) {
                                long elapsed = nowMs - upTs;
                                if (elapsed < 900L) {
                                    anyAnimating = true;
                                    float t = Math.max(0.0f, Math.min(1.0f, (float) elapsed / 900.0f));
                                    timeReady = t * t * (3.0f - 2.0f * t);
                                }
                            }
                        }
                        float distReady = 1.0f;
                        double fadeStart = convDist - 48.0;
                        if (dSq > fadeStart * fadeStart) {
                            double dist = Math.sqrt(dSq);
                            float dt = (float) Math.max(0.0, Math.min(1.0, (convDist - dist) / 48.0));
                            distReady = dt * dt * (3.0f - 2.0f * dt);
                        }
                        ready = Math.min(timeReady, distReady);
                    }
                }
                voxelReadyBuf.put(clamp255(ready));
            }
        }
        voxelReadyBuf.flip();
        this.voxelReadyAnimating = anyAnimating;

        GL41.glActiveTexture(GL41.GL_TEXTURE5);
        GL41.glBindTexture(GL41.GL_TEXTURE_2D, voxelReadyTex);
        GL41.glPixelStorei(GL41.GL_UNPACK_ALIGNMENT, 1);
        GL41.glTexSubImage2D(GL41.GL_TEXTURE_2D, 0, 0, 0, READY_GRID_SIZE, READY_GRID_SIZE,
                GL41.GL_RED, GL41.GL_UNSIGNED_BYTE, voxelReadyBuf);
        GL41.glPixelStorei(GL41.GL_UNPACK_ALIGNMENT, 4);
        GL41.glActiveTexture(GL41.GL_TEXTURE0);
    }

    private void clearPatchCache() {
        for (LowPolyPatch patch : patchCache.values()) {
            patch.delete();
        }
        patchCache.clear();
        inFlightKeys.clear();
        PatchMeshData data;
        while ((data = readyUploads.poll()) != null) {
            data.free();
        }
        lastRenderedVertexCount = 0;
    }

    public void render(ICamera camera, float partialTicks) {
        if (camera == null) return;

        double vanillaRadius = LodManager.getInstance().getVanillaRadiusBlocks();
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!cfg.isLowPolyHorizonActive(vanillaRadius)) {
            if (!patchCache.isEmpty() || voxelReadyTex != 0) {
                delete();
            }
            return;
        }

        frameCounter++;
        long currentSession = LodManager.getInstance().getWorldSessionId();
        int density = Math.max(1, Math.min(DENSITY_GRID_N.length, cfg.lowPolyDensity));
        int desiredN = DENSITY_GRID_N[density - 1];

        if (currentSession != activeSessionId || desiredN != activeGridN || cacheDirty) {
            clearPatchCache();
            activeSessionId = currentSession;
            activeGridN = desiredN;
            cacheDirty = false;
        }

        // 1. Drain completed background patch builds onto GPU (up to 12 patches / 1.5ms per frame -> zero frame spikes!)
        long uploadStartNs = System.nanoTime();
        for (int i = 0; i < 12; i++) {
            if (i > 0 && (System.nanoTime() - uploadStartNs) >= 1_500_000L) break;
            PatchMeshData built = readyUploads.poll();
            if (built == null) break;
            try {
                if (built.sessionId == currentSession && built.gridN == activeGridN) {
                    LowPolyPatch old = patchCache.get(built.key);
                    if (old != null) old.delete();
                    LowPolyPatch patch = new LowPolyPatch(built);
                    patch.upload(built);
                    patch.lastUsedFrame = frameCounter;
                    patchCache.put(built.key, patch);
                }
            } finally {
                built.free();
            }
        }

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);
        int maxDist = cfg.maxRenderDistance;

        // 2. Select active world-anchored CDLOD quadtree patches around camera
        selectedPatches.clear();
        selectedKeySet.clear();
        buildRequests.clear();

        int rootSize = PATCH_SIZE[MAX_LEVEL];
        double reach = maxDist + rootSize * 0.5;
        double maxDistSq = (double) (maxDist + 128) * (maxDist + 128);
        int minPx = (int) Math.floor((camX - reach) / (double) rootSize);
        int maxPx = (int) Math.floor((camX + reach) / (double) rootSize);
        int minPz = (int) Math.floor((camZ - reach) / (double) rootSize);
        int maxPz = (int) Math.floor((camZ + reach) / (double) rootSize);

        for (int pz = minPz; pz <= maxPz; pz++) {
            for (int px = minPx; px <= maxPx; px++) {
                selectQuadtreeNode(MAX_LEVEL, px, pz, camX, camZ, maxDistSq);
            }
        }

        // Submit nearest missing patches first (prioritizes closer detail splits!)
        if (!buildRequests.isEmpty() && inFlightKeys.size() < MAX_IN_FLIGHT_BUILDS) {
            buildRequests.sort((a, b) -> Long.compare(a[4], b[4]));
            for (int i = 0; i < buildRequests.size() && inFlightKeys.size() < MAX_IN_FLIGHT_BUILDS; i++) {
                long[] req = buildRequests.get(i);
                submitPatchBuild(req[0], (int) req[1], (int) req[2], (int) req[3], activeGridN, currentSession);
            }
        }

        // Evict stale distant patches if cache exceeds budget
        if (patchCache.size() > MAX_CACHED_PATCHES) {
            double evictDistSq = (maxDist + 1536.0) * (maxDist + 1536.0);
            Iterator<Map.Entry<Long, LowPolyPatch>> it = patchCache.entrySet().iterator();
            while (it.hasNext() && patchCache.size() > MAX_CACHED_PATCHES - 128) {
                LowPolyPatch p = it.next().getValue();
                if (frameCounter - p.lastUsedFrame < 60L) continue;
                double cx = (p.worldMinX + p.worldMaxX) * 0.5;
                double cz = (p.worldMinZ + p.worldMaxZ) * 0.5;
                double dSq = (cx - camX) * (cx - camX) + (cz - camZ) * (cz - camZ);
                if (dSq > evictDistSq || frameCounter - p.lastUsedFrame > 300L) {
                    p.delete();
                    it.remove();
                }
            }
        }

        if (selectedPatches.isEmpty()) {
            lastRenderedVertexCount = 0;
            return;
        }

        LowPolyTriangleLodShader shader = LowPolyTriangleLodShader.getInstance();
        if (shader == null || !shader.isEnabled()) return;

        boolean voxelsActive = cfg.isVoxelLodActive(vanillaRadius);
        if (voxelsActive) {
            updateAndBindVoxelReadyTexture(camX, camZ, vanillaRadius, cfg);
        }

        FrustumIntersection frustum = null;
        try { frustum = CameraFrustum.getFrustum(); } catch (Throwable ignored) {}

        GLRenderer.pushFrame();
        GLRenderer.enableState(State.DEPTH_TEST);
        GLRenderer.setDepthFunc(CompareFunc.LESS_EQUAL);
        GLRenderer.setDepthMask(true);
        GLRenderer.enableState(State.CULL_FACE);
        GLRenderer.setCullFace(CullFace.BACK);

        GLRenderer.setShader(shader);
        GLRenderer.modelM4f().identity().translate((float) -camX, (float) -camY, (float) -camZ);
        GLRenderer.globalSetUniforms(shader);

        shader.bindAtlasAndTextureBounds();
        LightmapHelper lmHelper = LightmapHelper.instance;
        boolean hasLm = (lmHelper != null && lmHelper.lightmapTexture > 0);
        if (hasLm) {
            GL41.glActiveTexture(GL41.GL_TEXTURE1);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, lmHelper.lightmapTexture);
            shader.uniformInt("uLightMap", 1);
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
        }
        shader.uniformInt("uHasLightMap", hasLm ? 1 : 0);
        boolean smoothLightingOn = GameSettings.AMBIENT_OCCLUSION != null
                && Boolean.TRUE.equals(GameSettings.AMBIENT_OCCLUSION.value);
        shader.uniformInt("uSmoothLighting", smoothLightingOn ? 1 : 0);
        shader.uniformInt("uDynamicDayNight", cfg.dynamicDayNightLighting ? 1 : 0);
        shader.uniformFloat("uLodBrightness", cfg.lodBrightness);

        if (voxelsActive && voxelReadyTex != 0) {
            GL41.glActiveTexture(GL41.GL_TEXTURE5);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, voxelReadyTex);
            shader.uniformInt("uVoxelReadyTex", 5);
            shader.uniformVec2f("uReadyOrigin", (float) readyOriginRx, (float) readyOriginRz);
            shader.uniformInt("uHasVoxelReadyTex", 1);
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
        } else {
            shader.uniformInt("uHasVoxelReadyTex", 0);
        }

        float vanillaCut = Math.max(32.0f, (float) vanillaRadius - 12.0f);
        shader.uniformFloat("uVanillaCutRadius", vanillaCut);
        shader.uniformFloat("uMaxHorizonDist", (float) maxDist);
        shader.uniformFloat("uSeaLevel", (float) LodManager.getInstance().seaLevel);
        shader.uniformInt("uDiveRiseEnabled", (cfg.voxelLodRiseAnimation || cfg.multiplaneCarouselAnimation) ? 1 : 0);

        float[] lightRgb = LodManager.getInstance().calculateDayNightLighting(partialTicks);
        float undergroundAlpha = LodManager.getInstance().getUndergroundVisibility();
        shader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

        GLRenderer.enableState(State.POLYGON_OFFSET_FILL);
        GLRenderer.setPolygonOffset(3.0f, 3.0f);

        // Precompute squared patch distances ONCE before sorting (avoids O(N log N) center math inside comparator!)
        for (int i = 0, n = selectedPatches.size(); i < n; i++) {
            LowPolyPatch p = selectedPatches.get(i);
            float dx = (float) ((p.worldMinX + p.worldMaxX) * 0.5 - camX);
            float dz = (float) ((p.worldMinZ + p.worldMaxZ) * 0.5 - camZ);
            p.lastDistSq = dx * dx + dz * dz;
        }
        selectedPatches.sort((a, b) -> Float.compare(a.lastDistSq, b.lastDistSq));

        int totalVertsDrawn = 0;
        int lastLevel = -1;
        int lastEdgeMask = -1;
        double innerSkipSq = Math.max(0.0, vanillaCut - 4.0) * Math.max(0.0, vanillaCut - 4.0);
        float seaFloorClip = LodManager.getInstance().seaLevel - 16.0f;

        visiblePatchesThisFrame.clear();
        if (visibleEdgeMasks.length < selectedPatches.size()) {
            visibleEdgeMasks = new int[selectedPatches.size() + 64];
        }

        for (int i = 0, n = selectedPatches.size(); i < n; i++) {
            LowPolyPatch patch = selectedPatches.get(i);
            // Skip patches 100% enclosed inside vanillaCut (every fragment would be discarded by shader!)
            double fdx = Math.max(Math.abs(patch.worldMinX - camX), Math.abs(patch.worldMaxX - camX));
            double fdz = Math.max(Math.abs(patch.worldMinZ - camZ), Math.abs(patch.worldMaxZ - camZ));
            if (fdx * fdx + fdz * fdz < innerSkipSq) {
                continue;
            }
            if (frustum != null) {
                float minX = (float) (patch.worldMinX - camX);
                float minZ = (float) (patch.worldMinZ - camZ);
                float maxX = (float) (patch.worldMaxX - camX);
                float maxZ = (float) (patch.worldMaxZ - camZ);
                float minY = (float) (Math.min(patch.minY, seaFloorClip) - camY);
                float maxY = (float) (patch.maxY + 8.0f - camY);
                if (!frustum.testAab(minX, minY, minZ, maxX, maxY, maxZ)) {
                    continue;
                }
            }

            if (patch.level != lastLevel) {
                lastLevel = patch.level;
                shader.setMorphRange(MORPH_START[lastLevel], MORPH_END[lastLevel]);
            }
            int edgeMask = computeEdgeCoarseMask(patch);
            if (edgeMask != lastEdgeMask) {
                lastEdgeMask = edgeMask;
                shader.setEdgeCoarseMask(edgeMask);
            }

            GL41.glBindVertexArray(patch.vao);
            GL41.glDrawElements(GL41.GL_TRIANGLES, patch.indexCount, GL41.GL_UNSIGNED_SHORT, 0);
            totalVertsDrawn += patch.indexCount;

            if (patch.treeVao != 0 && patch.treeCount > 0) {
                int visIdx = visiblePatchesThisFrame.size();
                visiblePatchesThisFrame.add(patch);
                visibleEdgeMasks[visIdx] = edgeMask;
            }
        }

        GL41.glBindVertexArray(0);
        GLRenderer.disableState(State.POLYGON_OFFSET_FILL);

        // Render instanced 2D camera-facing sapling billboard trees on visible Low-Poly patches!
        if (cfg.billboardTreeLods && !visiblePatchesThisFrame.isEmpty()) {
            BillboardTreeLodShader treeShader = BillboardTreeLodShader.getInstance();
            if (treeShader != null && treeShader.isEnabled()) {
                GLRenderer.disableState(State.CULL_FACE);
                GLRenderer.setShader(treeShader);
                GLRenderer.globalSetUniforms(treeShader);

                treeShader.bindAtlasAndSaplingBounds();
                treeShader.uniformInt("uMode", 0);
                if (voxelsActive && voxelReadyTex != 0) {
                    GL41.glActiveTexture(GL41.GL_TEXTURE5);
                    GL41.glBindTexture(GL41.GL_TEXTURE_2D, voxelReadyTex);
                    treeShader.uniformInt("uVoxelReadyTex", 5);
                    treeShader.uniformVec2f("uReadyOrigin", (float) readyOriginRx, (float) readyOriginRz);
                    treeShader.uniformInt("uHasVoxelReadyTex", 1);
                    GL41.glActiveTexture(GL41.GL_TEXTURE0);
                } else {
                    treeShader.uniformInt("uHasVoxelReadyTex", 0);
                }
                treeShader.uniformFloat("uVanillaCutRadius", vanillaCut);
                treeShader.uniformFloat("uMaxHorizonDist", (float) maxDist);
                treeShader.uniformFloat("uSeaLevel", (float) LodManager.getInstance().seaLevel);
                treeShader.uniformInt("uDiveRiseEnabled", (cfg.voxelLodRiseAnimation || cfg.multiplaneCarouselAnimation) ? 1 : 0);
                treeShader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

                int tLastLevel = -1;
                int tLastMask = -1;
                for (int i = 0, n = visiblePatchesThisFrame.size(); i < n; i++) {
                    LowPolyPatch patch = visiblePatchesThisFrame.get(i);
                    if (patch.level != tLastLevel) {
                        tLastLevel = patch.level;
                        treeShader.setMorphRange(MORPH_START[tLastLevel], MORPH_END[tLastLevel]);
                    }
                    int em = visibleEdgeMasks[i];
                    if (em != tLastMask) {
                        tLastMask = em;
                        treeShader.setEdgeCoarseMask(em);
                    }
                    GL41.glBindVertexArray(patch.treeVao);
                    GL41.glDrawArraysInstanced(GL41.GL_TRIANGLES, 0, 6, patch.treeCount);
                    totalVertsDrawn += patch.treeCount * 6;
                }
                GL41.glBindVertexArray(0);
            }
        }

        this.lastRenderedVertexCount = totalVertsDrawn;

        GLRenderer.modelM4f().identity();
        GL41.glUseProgram(0);
        GLRenderer.popFrame();
    }

    public int getVertexCount() {
        return lastRenderedVertexCount;
    }

    public void delete() {
        clearPatchCache();
        if (voxelReadyTex != 0) {
            GL41.glDeleteTextures(voxelReadyTex);
            voxelReadyTex = 0;
        }
        voxelReadyDirty = true;
        voxelReadyAnimating = true;
        lastReadyCamX = Double.NaN;
        lastReadyCamZ = Double.NaN;
        activeSessionId = -1L;
    }

    public void invalidateAndRebuild() {
        // World-anchored patches remain valid across pure distance changes! Only Density or markDirty() flushes cache.
        int density = Math.max(1, Math.min(DENSITY_GRID_N.length, DistantAdventuresConfig.getInstance().lowPolyDensity));
        int desiredN = DENSITY_GRID_N[density - 1];
        if (desiredN != activeGridN) {
            this.cacheDirty = true;
        }
    }
}
