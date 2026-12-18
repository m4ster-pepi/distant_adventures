package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.render.camera.ICamera;
import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.Shaders;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.core.world.World;
import net.minecraft.core.world.biome.Biome;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.procedural.ProceduralTreeSynthesizer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Multiplane 2D Cutout Horizon Rings ("Cartoon Multiplane" approach) — Layer 3 horizon renderer.
 *
 * <p>Original clean-room stylized horizon system designed specifically for Distant Adventures
 * (not derived from Distant Horizons). Renders concentric terrain silhouettes beyond the voxel
 * LOD boundary using lightweight cylindrical triangle ribbons built asynchronously off-thread.</p>
 *
 * <h3>Key Architecture Features</h3>
 * <ul>
 *   <li><b>Non-blocking background builder:</b> Ring terrain sampling is parallelized across a
 *       dedicated sampler pool and uploaded atomically on the GL thread (zero frame-1 freeze).</li>
 *   <li><b>Full 1-block vertical granularity:</b> Every ring—near and far—keeps full 1-block
 *       vertical steps with radius-proportional angular sampling (240–2048 samples, up to 7200
 *       ribbon columns) so distant mountains retain crisp terrain silhouettes.</li>
 *   <li><b>Per-column 5-material rugged blending:</b> Interpolates Grass, Snow, Sand, Stone, and
 *       Scorched Earth weights with 3-tap Gaussian smoothing and resolves them per native 16×16
 *       texel in {@link MultiplaneLodShader} using live {@code worldAtlas} textures.</li>
 *   <li><b>Continuous GPU height boost &amp; carousel animation:</b> Vertices store true un-boosted
 *       heights; {@link MultiplaneLodShader} continuously scales elevation by {@code uHeightBoostAmount}
 *       (0%–100%) and distance so approaching rings smoothly return to 1:1 height before diving
 *       simultaneously as Voxel LODs rise.</li>
 * </ul>
 */
public class MultiplaneLodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final MultiplaneLodRenderer INSTANCE = new MultiplaneLodRenderer();

    public static MultiplaneLodRenderer getInstance() {
        return INSTANCE;
    }

    private static final int MIN_RING_SAMPLES = 240;  // Minimum angular samples for inner rings
    private static final int MAX_RING_SAMPLES = 2048; // High-detail angular samples for far 256-chunk rings (~14m spacing!)
    private static final int VERTEX_STRIDE = 36; // 12 pos + 4 pureGrassColor + 16 params + 4 matWeights

    // Light 3-tap Gaussian smoothing preserves real mountain peaks & fine ridges while smoothing 1-sample noise
    private static final float[] GAUSS_WEIGHTS = {
            0.25f, 0.50f, 0.25f
    };
    private static final int KERNEL_RADIUS = 1;

    private int vao = 0;
    private int vbo = 0;
    private int vertexCount = 0;
    private int treeVao = 0;
    private int treeVbo = 0;
    private int treeCount = 0;

    private double meshCenterX = Double.NaN;
    private double meshCenterZ = Double.NaN;
    private double lastRebuildX = Double.NaN;
    private double lastRebuildZ = Double.NaN;
    private int lastMaxDistance = -1;
    private int lastConvDistance = -1;
    private int lastNumRings = -1;
    private double lastVanillaRadius = -1.0;
    private float lastHeightBoost = -1.0f;
    private boolean lastBillboardTrees = true;
    private volatile boolean isBuilding = false;
    private volatile boolean isDirty = true;

    private final ExecutorService buildExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DistantAdventures-MultiplaneWorker");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private final ExecutorService ringSamplerPool = Executors.newFixedThreadPool(
            Math.max(1, Math.min(2, Runtime.getRuntime().availableProcessors() / 4)),
            r -> {
                Thread t = new Thread(r, "DistantAdventures-MultiplaneSampler");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            }
    );

    private static final ThreadLocal<ByteBuffer> DIRECT_BUFFER = ThreadLocal.withInitial(() ->
            org.lwjgl.BufferUtils.createByteBuffer(4 * 1024 * 1024)
    );
    private static final ThreadLocal<ByteBuffer> TREE_DIRECT_BUFFER = ThreadLocal.withInitial(() ->
            org.lwjgl.BufferUtils.createByteBuffer(512 * 1024)
    );

    private static byte clamp255(float v) {
        int n = Math.round(v * 255.0f);
        return (byte) Math.max(0, Math.min(255, n));
    }

    private static int lerpRgb(int c0, int c1, float t) {
        int r0 = (c0 >> 16) & 0xFF, g0 = (c0 >> 8) & 0xFF, b0 = c0 & 0xFF;
        int r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        int r = Math.round(r0 + (r1 - r0) * t);
        int g = Math.round(g0 + (g1 - g0) * t);
        int b = Math.round(b0 + (b1 - b0) * t);
        return (Math.max(0, Math.min(255, r)) << 16)
                | (Math.max(0, Math.min(255, g)) << 8)
                | Math.max(0, Math.min(255, b));
    }

    private static class VertexWriter {
        ByteBuffer buf;

        VertexWriter(ByteBuffer buf) {
            this.buf = buf;
        }

        void put(float x, float y, float z, int grassRgb, float u, float v, float radius, float isBorder,
                 float wSnow, float wSand, float wStone, float wScorched) {
            if (buf.remaining() < VERTEX_STRIDE) {
                int newCap = Math.max(buf.capacity() * 2, buf.capacity() + 2 * 1024 * 1024);
                ByteBuffer newBuf = org.lwjgl.BufferUtils.createByteBuffer(newCap);
                buf.flip();
                newBuf.put(buf);
                DIRECT_BUFFER.set(newBuf);
                this.buf = newBuf;
            }

            // Location 0: aPos (12 bytes)
            buf.putFloat(x);
            buf.putFloat(y);
            buf.putFloat(z);

            // Location 1: aColor (4 bytes ubyte normalized: pure BTA biome grass RGB)
            buf.put((byte) ((grassRgb >> 16) & 0xFF));
            buf.put((byte) ((grassRgb >> 8) & 0xFF));
            buf.put((byte) (grassRgb & 0xFF));
            buf.put((byte) 255);

            // Location 2: aParams (16 bytes: u, v, radius, isBorder)
            buf.putFloat(u);
            buf.putFloat(v);
            buf.putFloat(radius);
            buf.putFloat(isBorder);

            // Location 3: aMatWeights (4 bytes ubyte normalized: snow, sand, stone, scorched)
            float sum = wSnow + wSand + wStone + wScorched;
            if (sum > 1.0f) {
                float inv = 1.0f / sum;
                wSnow *= inv;
                wSand *= inv;
                wStone *= inv;
                wScorched *= inv;
            }
            buf.put(clamp255(wSnow));
            buf.put(clamp255(wSand));
            buf.put(clamp255(wStone));
            buf.put(clamp255(wScorched));
        }
    }

    private static class BuiltRibbons {
        final ByteBuffer buffer;
        final int vertexCount;
        final ByteBuffer treeBuffer;
        final int treeCount;
        final double centerX;
        final double centerZ;
        final long sessionId;
        final long buildTimeMs;

        BuiltRibbons(ByteBuffer buffer, int vertexCount, ByteBuffer treeBuffer, int treeCount,
                     double centerX, double centerZ, long sessionId, long buildTimeMs) {
            this.buffer = buffer;
            this.vertexCount = vertexCount;
            this.treeBuffer = treeBuffer;
            this.treeCount = treeCount;
            this.centerX = centerX;
            this.centerZ = centerZ;
            this.sessionId = sessionId;
            this.buildTimeMs = buildTimeMs;
        }

        void free() {
            if (buffer != null) {
                MemoryUtil.memFree(buffer);
            }
            if (treeBuffer != null) {
                MemoryUtil.memFree(treeBuffer);
            }
        }
    }

    private volatile BuiltRibbons pendingUpload = null;

    private synchronized void setPendingUpload(BuiltRibbons next) {
        BuiltRibbons prev = this.pendingUpload;
        this.pendingUpload = next;
        if (prev != null && prev != next) {
            prev.free();
        }
    }

    private synchronized BuiltRibbons takePendingUpload() {
        BuiltRibbons cur = this.pendingUpload;
        this.pendingUpload = null;
        return cur;
    }

    private MultiplaneLodRenderer() {}

    public void markDirty() {
        this.isDirty = true;
    }

    public void update(double camX, double camZ, double vanillaRadius, int maxDistance) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!cfg.isMultiplaneActive(vanillaRadius)) {
            return;
        }
        int convDist = cfg.conventionalLodDistance;
        int numRings = Math.max(2, Math.min(16, cfg.multiplaneRings));

        double distMoved = (Double.isNaN(lastRebuildX)) ? Double.MAX_VALUE : Math.hypot(camX - lastRebuildX, camZ - lastRebuildZ);
        float heightBoost = cfg.multiplaneHeightBoost;
        // GPU uniform uHeightBoostAmount updates immediately every frame; only rebuild coastal
        // descent ramps on CPU when the slider moves substantially (>= 15%) or toggles OFF/ON.
        boolean boostChanged = (lastHeightBoost < 0.0f)
                || Math.abs(heightBoost - lastHeightBoost) >= 0.15f
                || ((heightBoost <= 0.005f) != (lastHeightBoost <= 0.005f));
        boolean treesEnabled = cfg.billboardTreeLods;
        boolean treesTurnedOn = treesEnabled && !lastBillboardTrees;
        boolean distChanged = maxDistance != lastMaxDistance
                || convDist != lastConvDistance
                || numRings != lastNumRings
                || boostChanged
                || treesTurnedOn
                || Math.abs(vanillaRadius - lastVanillaRadius) > 1.0;

        if ((distMoved >= 160.0 || distChanged || isDirty) && !isBuilding) {
            isBuilding = true;
            isDirty = false;
            lastRebuildX = camX;
            lastRebuildZ = camZ;
            lastMaxDistance = maxDistance;
            lastConvDistance = convDist;
            lastNumRings = numRings;
            lastVanillaRadius = vanillaRadius;
            lastHeightBoost = heightBoost;
            lastBillboardTrees = treesEnabled;

            final double buildX = camX;
            final double buildZ = camZ;
            final long sessionId = LodManager.getInstance().getWorldSessionId();

            buildExecutor.submit(() -> {
                try {
                    if (sessionId != LodManager.getInstance().getWorldSessionId()) return;
                    BuiltRibbons ribbons = buildRibbons(buildX, buildZ, vanillaRadius, maxDistance, sessionId);
                    if (ribbons != null) {
                        if (sessionId == LodManager.getInstance().getWorldSessionId()) {
                            setPendingUpload(ribbons);
                        } else {
                            ribbons.free();
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.error("Error building Multiplane ribbons", t);
                } finally {
                    isBuilding = false;
                }
            });
        }
    }

    public BuiltRibbons buildRibbons(double centerX, double centerZ, double vanillaRadius, int maxDist, long sessionId) {
        long startNs = System.nanoTime();
        VertexWriter writer = new VertexWriter(DIRECT_BUFFER.get());
        writer.buf.clear();

        FastTerrainSampler sampler = FastTerrainSampler.getInstance();
        LodManager manager = LodManager.getInstance();
        int seaLevel = manager.seaLevel;

        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int convDist = cfg.conventionalLodDistance;
        boolean voxelsActive = cfg.isVoxelLodActive(vanillaRadius);
        int numRings = Math.max(2, Math.min(16, cfg.multiplaneRings));
        double innerBase = voxelsActive ? (double) convDist : vanillaRadius;
        double minRadius = Math.max(64.0, voxelsActive ? (innerBase - 52.0) : (innerBase - 24.0));
        double maxRadius = Math.max(minRadius + 32.0, (double) maxDist);
        double[] radii = new double[numRings];

        double ratio = Math.pow(maxRadius / minRadius, 1.0 / Math.max(1, numRings - 1));
        radii[0] = minRadius;
        for (int i = 1; i < numRings; i++) {
            radii[i] = radii[i - 1] * ratio;
        }

        // Sample all rings in parallel with radius-proportional angular density (~14m arc spacing even at 256 chunks!)
        final int[] ringSampleCounts = new int[numRings];
        final float[][] allRawH = new float[numRings][];
        final int[][] allRawGrass = new int[numRings][];
        final byte[][] allRawMat = new byte[numRings][];
        final boolean[][] allRawLand = new boolean[numRings][];
        final Biome[][] allRawBiome = new Biome[numRings][];
        for (int rIdx = 0; rIdx < numRings; rIdx++) {
            int sCount = (int) Math.round((2.0 * Math.PI * radii[rIdx]) / 14.0);
            sCount = Math.max(MIN_RING_SAMPLES, Math.min(MAX_RING_SAMPLES, sCount));
            ringSampleCounts[rIdx] = sCount;
            allRawH[rIdx] = new float[sCount];
            allRawGrass[rIdx] = new int[sCount];
            allRawMat[rIdx] = new byte[sCount];
            allRawLand[rIdx] = new boolean[sCount];
            allRawBiome[rIdx] = new Biome[sCount];
        }
        CountDownLatch latch = new CountDownLatch(numRings);
        for (int rIdx = 0; rIdx < numRings; rIdx++) {
            final int ring = rIdx;
            final double radius = radii[ring];
            final int sCount = ringSampleCounts[ring];
            final double sampleAngleStep = (2.0 * Math.PI) / (double) sCount;
            ringSamplerPool.submit(() -> {
                try {
                    float[] rh = allRawH[ring];
                    int[] rg = allRawGrass[ring];
                    byte[] rm = allRawMat[ring];
                    boolean[] rl = allRawLand[ring];
                    Biome[] rb = allRawBiome[ring];
                    FastTerrainSampler.HorizonPointSample sample = new FastTerrainSampler.HorizonPointSample();
                    for (int s = 0; s < sCount; s++) {
                        if ((s & 63) == 0 && sessionId != manager.getWorldSessionId()) return;
                        double angle = s * sampleAngleStep;
                        int wx = (int) Math.round(centerX + radius * Math.cos(angle));
                        int wz = (int) Math.round(centerZ + radius * Math.sin(angle));
                        sampler.sampleHorizonPoint(wx, wz, sample);
                        rh[s] = sample.height;
                        rg[s] = sample.grassRgb;
                        rm[s] = sample.material;
                        rl[s] = !sample.isWater && sample.height > seaLevel + 0.25f;
                        rb[s] = rl[s] ? sample.biome : null;
                    }
                } catch (Throwable t) {
                    LOGGER.error("Error sampling Multiplane ring at radius {}", radius, t);
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (sessionId != manager.getWorldSessionId()) {
            return null;
        }

        int vertices = 0;
        int colBlack = 0x050505;
        float yBot = (float) (seaLevel - 2.0f);

        boolean buildTrees = cfg.billboardTreeLods;
        ByteBuffer treeScratch = buildTrees ? TREE_DIRECT_BUFFER.get() : null;
        if (treeScratch != null) treeScratch.clear();
        int builtTreeCount = 0;
        World world = manager.getCurrentWorld();
        long worldSeed = (world != null) ? world.getRandomSeed() : 0L;
        float[] treeScaleOut = new float[2];

        boolean nearToFar = DistantAdventuresConfig.getInstance().multiplaneCarouselAnimation;
        for (int rIter = 0; rIter < numRings; rIter++) {
            int r = nearToFar ? rIter : (numRings - 1 - rIter);
            if (sessionId != manager.getWorldSessionId()) {
                return null;
            }
            double radius = radii[r];
            float rad = (float) radius;

            // Expected distant height scale (evaluated continuously per-frame in MultiplaneLodShader from live `dist`
            // and `uHeightBoostAmount` so rings smoothly decrease in height during carousel approach with ZERO snapping!).
            // Used here only to size smooth coastal descent ramps generously so boosted outer peaks slope cleanly into the ocean.
            float heightBoost = Math.max(0.0f, Math.min(1.0f, cfg.multiplaneHeightBoost));
            float ringNorm = (numRings > 1) ? ((float) r / (float) (numRings - 1)) : 0.0f;
            float approxBoostScale = 1.0f + (1.95f * heightBoost) * (float) Math.pow(ringNorm, 1.10);
            float approxFarLift = (26.0f * heightBoost) * ringNorm * ringNorm;

            // Full 1-block vertical granularity on EVERY ring (near AND far!) so distant boosted mountains stay
            // crisp and faithful to the real terrain instead of quantizing into giant blocky rectangles!
            float vertStep = 1.0f;
            float borderThick = Math.max(1.0f, (float) (radius / 640.0));
            float targetColStep = Math.max(1.0f, (float) (radius / 1200.0));

            int sCount = ringSampleCounts[r];
            double sampleAngleStep = (2.0 * Math.PI) / (double) sCount;
            int numCols = (int) Math.round((2.0 * Math.PI * radius) / targetColStep);
            numCols = Math.max(sCount, Math.min(7200, numCols));
            double colAngleStep = (2.0 * Math.PI) / (double) numCols;
            double colWidth = (2.0 * Math.PI * radius) / (double) numCols;

            float[] rawH = allRawH[r];
            int[] rawGrass = allRawGrass[r];
            byte[] rawMat = allRawMat[r];
            boolean[] rawLand = allRawLand[r];

            // Gaussian smooth BOTH terrain heights AND per-column 5-material weights + pure BTA grass RGB!
            float[] smoothedH = new float[sCount];
            float[] smSnow = new float[sCount];
            float[] smSand = new float[sCount];
            float[] smStone = new float[sCount];
            float[] smScorched = new float[sCount];
            int[] smGrassRgb = new int[sCount];

            for (int s = 0; s < sCount; s++) {
                float sumH = 0.0f;
                float weightSumH = 0.0f;
                float sumSn = 0.0f, sumSa = 0.0f, sumSt = 0.0f, sumSc = 0.0f;
                float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
                float landW = 0.0f;

                for (int k = -KERNEL_RADIUS; k <= KERNEL_RADIUS; k++) {
                    int idx = (s + k + sCount) % sCount;
                    float w = GAUSS_WEIGHTS[k + KERNEL_RADIUS];
                    sumH += rawH[idx] * w;
                    weightSumH += w;

                    if (rawLand[idx]) {
                        byte m = rawMat[idx];
                        if (m == FastTerrainSampler.MAT_SNOW)     sumSn += w;
                        if (m == FastTerrainSampler.MAT_SAND)     sumSa += w;
                        if (m == FastTerrainSampler.MAT_STONE)    sumSt += w;
                        if (m == FastTerrainSampler.MAT_SCORCHED) sumSc += w;
                        int gc = rawGrass[idx];
                        sumR += ((gc >> 16) & 0xFF) * w;
                        sumG += ((gc >> 8) & 0xFF) * w;
                        sumB += (gc & 0xFF) * w;
                        landW += w;
                    }
                }
                smoothedH[s] = sumH / weightSumH;
                if (landW > 0.001f) {
                    float invL = 1.0f / landW;
                    smSnow[s] = sumSn * invL;
                    smSand[s] = sumSa * invL;
                    smStone[s] = sumSt * invL;
                    smScorched[s] = sumSc * invL;
                    int gr = Math.max(0, Math.min(255, Math.round(sumR * invL)));
                    int gg = Math.max(0, Math.min(255, Math.round(sumG * invL)));
                    int gb = Math.max(0, Math.min(255, Math.round(sumB * invL)));
                    smGrassRgb[s] = (gr << 16) | (gg << 8) | gb;
                } else {
                    smGrassRgb[s] = (rawGrass[s] != 0) ? rawGrass[s] : LodColorResolver.COLOR_GRASS;
                }
            }

            float[] colX = new float[numCols + 1];
            float[] colZ = new float[numCols + 1];
            float[] colYTop = new float[numCols + 1];
            int[] colGrass = new int[numCols + 1];
            float[] colSnow = new float[numCols + 1];
            float[] colSand = new float[numCols + 1];
            float[] colStone = new float[numCols + 1];
            float[] colScorched = new float[numCols + 1];
            boolean[] colIsLand = new boolean[numCols];
            int landCount = 0;

            for (int p = 0; p < numCols; p++) {
                double angle = p * colAngleStep;
                colX[p] = (float) (radius * Math.cos(angle));
                colZ[p] = (float) (radius * Math.sin(angle));

                double sFloat = angle / sampleAngleStep;
                int s0 = ((int) Math.floor(sFloat)) % sCount;
                int s1 = (s0 + 1) % sCount;
                float t = (float) (sFloat - Math.floor(sFloat));
                float smoothT = t * t * (3.0f - 2.0f * t);
                float contH = smoothedH[s0] * (1.0f - smoothT) + smoothedH[s1] * smoothT;

                colSnow[p]     = smSnow[s0]     * (1.0f - smoothT) + smSnow[s1]     * smoothT;
                colSand[p]     = smSand[s0]     * (1.0f - smoothT) + smSand[s1]     * smoothT;
                colStone[p]    = smStone[s0]    * (1.0f - smoothT) + smStone[s1]    * smoothT;
                colScorched[p] = smScorched[s0] * (1.0f - smoothT) + smScorched[s1] * smoothT;
                colGrass[p]    = lerpRgb(smGrassRgb[s0], smGrassRgb[s1], smoothT);

                float aboveSea = contH - seaLevel;
                if (aboveSea <= 0.5f) {
                    colYTop[p] = (float) (seaLevel - 16.0f);
                    colIsLand[p] = false;
                } else {
                    // Store true un-boosted height at full 1-block granularity with smooth 14-block shoreline ease-in;
                    // the vertex shader applies the live distance-based height boost continuously (ZERO carousel snap!)
                    float seaTaper = Math.min(1.0f, aboveSea / 14.0f);
                    seaTaper = seaTaper * seaTaper * (3.0f - 2.0f * seaTaper);
                    float taperedH = seaLevel + aboveSea * seaTaper;
                    float qH = (float) (Math.round((taperedH - seaLevel) / vertStep) * vertStep + seaLevel);
                    if (qH <= seaLevel + 0.2f) {
                        colYTop[p] = (float) (seaLevel - 16.0f);
                        colIsLand[p] = false;
                    } else {
                        colYTop[p] = qH;
                        colIsLand[p] = true;
                        landCount++;
                    }
                }
            }
            colX[numCols] = colX[0];
            colZ[numCols] = colZ[0];
            colYTop[numCols] = colYTop[0];
            colGrass[numCols] = colGrass[0];
            colSnow[numCols] = colSnow[0];
            colSand[numCols] = colSand[0];
            colStone[numCols] = colStone[0];
            colScorched[numCols] = colScorched[0];

            if (landCount == 0) continue;

            // Emit 2D camera-facing sapling billboard trees BOTH along forested crests AND across interior mountain slopes!
            // Uses high-contrast grove/clearing zones so distant mountains show lush forest bands & tree lines.
            if (buildTrees && treeScratch != null) {
                Biome[] rawBiome = allRawBiome[r];
                double treeSpacing = Math.max(5.5, radius / 110.0);
                int numTreeSlots = Math.max(64, Math.min(1400, (int) Math.round((2.0 * Math.PI * radius) / treeSpacing)));
                double slotToCol = (double) numCols / (double) numTreeSlots;

                for (int ts = 0; ts < numTreeSlots; ts++) {
                    long slotHash = ProceduralTreeSynthesizer.hashTreeCell(r * 2048 + ts, (int) Math.round(radius), worldSeed);
                    double jitter = (((int) (slotHash & 0xFFL)) / 255.0 - 0.5) * 0.72;
                    int p = ((int) Math.floor((ts + 0.5 + jitter) * slotToCol) % numCols + numCols) % numCols;
                    if (!colIsLand[p]) continue;
                    // Require adjacent columns to also be solid land so trees never perch on 1-column water-edge tips
                    if (!colIsLand[(p + numCols - 1) % numCols] || !colIsLand[(p + 1) % numCols]) continue;
                    float yTop = colYTop[p];
                    float aboveSea = yTop - seaLevel;
                    if (aboveSea < 2.5f) continue;

                    double angle = p * colAngleStep;
                    int sIdx = ((int) Math.round(angle / sampleAngleStep) % sCount + sCount) % sCount;
                    if (!rawLand[sIdx]) continue;
                    Biome biome = rawBiome[sIdx];
                    if (biome == null) continue;

                    int baseWx = (int) Math.round(centerX + colX[p]);
                    int baseWz = (int) Math.round(centerZ + colZ[p]);
                    int sPrev = (sIdx + sCount - 1) % sCount;
                    int sNext = (sIdx + 1) % sCount;
                    boolean nearWater = (aboveSea <= 8.0f) && (!rawLand[sPrev] || !rawLand[sNext]);

                    // Row 0 = mountain ridge crest (heightFrac = 1.0); rows 1..numInterior = hillside forest bands
                    // inside the plane (only on hills >= 9m tall, clamped safely >= 3.5m above sea level!)
                    int numInterior = (aboveSea >= 9.0f) ? Math.min(6, (int) ((aboveSea - 3.5f) / 6.0f)) : 0;
                    int totalRows = 1 + numInterior;
                    for (int row = 0; row < totalRows; row++) {
                        long rowSeed = ProceduralTreeSynthesizer.hashTreeCell(
                                Math.floorDiv(baseWx, 5) + row * 17,
                                Math.floorDiv(baseWz, 5) - row * 23,
                                worldSeed ^ (r * 97L + row * 31L)
                        );
                        // Resolve target column first (for interior rows, apply gentle horizontal jitter while verifying solid land!)
                        int colP = p;
                        if (row > 0) {
                            int colShift = (int) (((((rowSeed >>> 8) & 0xFFL) / 255.0) - 0.5) * Math.max(2.0, slotToCol * 0.8));
                            int candP = ((p + colShift) % numCols + numCols) % numCols;
                            int candPrev = (candP + numCols - 1) % numCols;
                            int candNext = (candP + 1) % numCols;
                            int candS = ((int) Math.round((candP * colAngleStep) / sampleAngleStep) % sCount + sCount) % sCount;
                            if (colIsLand[candP] && colIsLand[candPrev] && colIsLand[candNext]
                                    && rawLand[candS] && colYTop[candP] >= seaLevel + 9.0f) {
                                colP = candP;
                            }
                        }
                        float colAbove = colYTop[colP] - seaLevel;
                        if (colAbove < 2.5f) continue;

                        float heightFrac;
                        if (row == 0) {
                            heightFrac = 1.0f;
                        } else {
                            float minSafeFrac = Math.min(0.88f, 3.5f / Math.max(3.5f, colAbove));
                            float span = Math.max(0.05f, 0.90f - minSafeFrac);
                            float baseFrac = minSafeFrac + span * ((float) (row - 1) + 0.5f) / (float) Math.max(1, numInterior);
                            float fracJitter = ((((int) ((rowSeed >>> 48) & 0xFFL)) / 255.0f) - 0.5f) * (span * 0.55f / Math.max(1, numInterior));
                            heightFrac = Math.max(minSafeFrac, Math.min(0.94f, baseFrac + fracJitter));
                            if (colAbove * heightFrac < 3.0f) continue;
                        }

                        // Offset grove lookup slightly per slope elevation so forest bands & clearings sweep naturally across hillsides
                        int sampleWx = baseWx + row * 14;
                        int sampleWz = baseWz - row * 11;
                        int sapling = ProceduralTreeSynthesizer.pickBillboardTree(
                                biome, rawMat[sIdx], sampleWx, sampleWz, rowSeed, worldSeed, nearWater, 1.55f, treeScaleOut);
                        if (sapling < 0) continue;

                        if (treeScratch.remaining() < BillboardTreeLodShader.INSTANCE_STRIDE) {
                            int newCap = Math.max(treeScratch.capacity() * 2, treeScratch.capacity() + 512 * 1024);
                            ByteBuffer grown = org.lwjgl.BufferUtils.createByteBuffer(newCap);
                            treeScratch.flip();
                            grown.put(treeScratch);
                            TREE_DIRECT_BUFFER.set(grown);
                            treeScratch = grown;
                        }

                        int flipX = (int) ((rowSeed >>> 32) & 1L);
                        int shadeByte = (int) ((rowSeed >>> 40) & 0xFFL);
                        int heightFracByte = Math.max(20, Math.min(255, Math.round(heightFrac * 255.0f)));
                        treeScratch.putFloat(colX[colP]);
                        treeScratch.putFloat(colYTop[colP]);
                        treeScratch.putFloat(colZ[colP]);
                        treeScratch.putFloat(rad);
                        // Natural base size; BillboardTreeLodShader scales strictly by player distance (closer = bigger!)
                        treeScratch.putFloat(treeScaleOut[0]);
                        treeScratch.putFloat(treeScaleOut[1]);
                        treeScratch.put((byte) (sapling & 0xFF));
                        treeScratch.put((byte) (flipX & 0xFF));
                        treeScratch.put((byte) (shadeByte & 0xFF));
                        treeScratch.put((byte) (heightFracByte & 0xFF));
                        builtTreeCount++;
                    }
                }
            }

            List<int[]> segments = new ArrayList<>();
            if (landCount == numCols) {
                int[] allCols = new int[numCols];
                for (int i = 0; i < numCols; i++) allCols[i] = i;
                segments.add(allCols);
            } else {
                int startOcean = 0;
                while (colIsLand[startOcean]) startOcean++;

                List<Integer> curSeg = new ArrayList<>();
                for (int i = 0; i < numCols; i++) {
                    int p = (startOcean + i) % numCols;
                    if (colIsLand[p]) {
                        curSeg.add(p);
                    } else if (!curSeg.isEmpty()) {
                        int[] arr = new int[curSeg.size()];
                        for (int k = 0; k < curSeg.size(); k++) arr[k] = curSeg.get(k);
                        segments.add(arr);
                        curSeg.clear();
                    }
                }
                if (!curSeg.isEmpty()) {
                    int[] arr = new int[curSeg.size()];
                    for (int k = 0; k < curSeg.size(); k++) arr[k] = curSeg.get(k);
                    segments.add(arr);
                }
            }

            for (int[] seg : segments) {
                if (seg.length == 0) continue;

                int[] fullCols;
                float[] fullYTop;
                int[] fullGrass;
                float[] fullSnow, fullSand, fullStone, fullScorched;

                if (landCount == numCols) {
                    fullCols = seg;
                    int n = seg.length;
                    fullYTop = new float[n];
                    fullGrass = new int[n];
                    fullSnow = new float[n];
                    fullSand = new float[n];
                    fullStone = new float[n];
                    fullScorched = new float[n];
                    for (int i = 0; i < n; i++) {
                        int p = seg[i];
                        fullYTop[i] = colYTop[p];
                        fullGrass[i] = colGrass[p];
                        fullSnow[i] = colSnow[p];
                        fullSand[i] = colSand[p];
                        fullStone[i] = colStone[p];
                        fullScorched[i] = colScorched[p];
                    }
                } else {
                    int pFirst = seg[0];
                    int pLast = seg[seg.length - 1];
                    float hStart = colYTop[pFirst];
                    float hEnd = colYTop[pLast];
                    float hSubmerged = (float) (seaLevel - 2.0f);

                    // Dynamically scale smooth coastal descent ramps to the boosted endpoint heights -> ZERO artificial cliffs!
                    float rawStartAbove = Math.max(0.0f, hStart - seaLevel);
                    float rawEndAbove = Math.max(0.0f, hEnd - seaLevel);
                    float startTaper = Math.min(1.0f, rawStartAbove / 14.0f);
                    float endTaper = Math.min(1.0f, rawEndAbove / 14.0f);
                    float estStartH = rawStartAbove * approxBoostScale + approxFarLift * startTaper;
                    float estEndH = rawEndAbove * approxBoostScale + approxFarLift * endTaper;
                    int maxRamp = Math.max(16, Math.min(96, numCols / 6));
                    int nExtLeft = Math.max(8, Math.min(maxRamp, (int) Math.round((24.0 + estStartH * 1.30) / Math.max(1.0, colWidth))));
                    int nExtRight = Math.max(8, Math.min(maxRamp, (int) Math.round((24.0 + estEndH * 1.30) / Math.max(1.0, colWidth))));

                    int totalLen = seg.length + nExtLeft + nExtRight;
                    fullCols = new int[totalLen];
                    fullYTop = new float[totalLen];
                    fullGrass = new int[totalLen];
                    fullSnow = new float[totalLen];
                    fullSand = new float[totalLen];
                    fullStone = new float[totalLen];
                    fullScorched = new float[totalLen];

                    for (int k = 0; k < nExtLeft; k++) {
                        int p = (pFirst - nExtLeft + k + numCols) % numCols;
                        float tRamp = (float) (k + 1) / (float) (nExtLeft + 1);
                        float smoothRamp = tRamp * tRamp * (3.0f - 2.0f * tRamp);
                        float targetH = hSubmerged + (hStart - hSubmerged) * smoothRamp;
                        fullYTop[k] = (float) (Math.round((targetH - seaLevel) / vertStep) * vertStep + seaLevel);
                        fullCols[k] = p;
                        fullGrass[k] = colGrass[pFirst];
                        fullSnow[k] = colSnow[pFirst];
                        fullSand[k] = colSand[pFirst];
                        fullStone[k] = colStone[pFirst];
                        fullScorched[k] = colScorched[pFirst];
                    }
                    for (int i = 0; i < seg.length; i++) {
                        int p = seg[i];
                        int dst = nExtLeft + i;
                        fullCols[dst] = p;
                        fullYTop[dst] = colYTop[p];
                        fullGrass[dst] = colGrass[p];
                        fullSnow[dst] = colSnow[p];
                        fullSand[dst] = colSand[p];
                        fullStone[dst] = colStone[p];
                        fullScorched[dst] = colScorched[p];
                    }
                    for (int k = 0; k < nExtRight; k++) {
                        int p = (pLast + 1 + k) % numCols;
                        float tRamp = 1.0f - ((float) (k + 1) / (float) (nExtRight + 1));
                        float smoothRamp = tRamp * tRamp * (3.0f - 2.0f * tRamp);
                        float targetH = hSubmerged + (hEnd - hSubmerged) * smoothRamp;
                        int dst = nExtLeft + seg.length + k;
                        fullYTop[dst] = (float) (Math.round((targetH - seaLevel) / vertStep) * vertStep + seaLevel);
                        fullCols[dst] = p;
                        fullGrass[dst] = colGrass[pLast];
                        fullSnow[dst] = colSnow[pLast];
                        fullSand[dst] = colSand[pLast];
                        fullStone[dst] = colStone[pLast];
                        fullScorched[dst] = colScorched[pLast];
                    }
                }

                // Horizontal run-merging across flat equal-height spans (breaking runs across biome material transitions!)
                int i = 0;
                while (i < fullCols.length) {
                    float yTop = fullYTop[i];
                    int runEnd = i;
                    while (runEnd + 1 < fullCols.length
                            && (runEnd - i) < 16
                            && Math.abs(fullYTop[runEnd + 1] - yTop) < 0.01f
                            && ((fullCols[runEnd] + 1) % numCols == fullCols[runEnd + 1])
                            && fullCols[runEnd + 1] > fullCols[runEnd]
                            && Math.abs(fullSnow[runEnd + 1] - fullSnow[i]) < 0.22f
                            && Math.abs(fullSand[runEnd + 1] - fullSand[i]) < 0.22f
                            && Math.abs(fullStone[runEnd + 1] - fullStone[i]) < 0.22f
                            && Math.abs(fullScorched[runEnd + 1] - fullScorched[i]) < 0.22f) {
                        runEnd++;
                    }

                    int pStart = fullCols[i];
                    int pEnd = fullCols[runEnd];
                    float x0 = colX[pStart];
                    float z0 = colZ[pStart];
                    float x1 = colX[pEnd + 1];
                    float z1 = colZ[pEnd + 1];
                    // Encode borderDrop in aParams.w (+(2+borderThick) for border bottom, -(2+borderThick) for body top)
                    // so the GPU keeps top black outline exact constant thickness regardless of dynamic height scaling!
                    float borderBotParam = 2.0f + borderThick;
                    float bodyTopParam = -(2.0f + borderThick);

                    float u0 = (float) pStart / (float) numCols;
                    float u1 = (float) (pEnd + 1) / (float) numCols;

                    int nextIdx = Math.min(fullCols.length - 1, runEnd + 1);
                    int g0 = fullGrass[i];
                    int g1 = fullGrass[nextIdx];
                    float sn0 = fullSnow[i], sa0 = fullSand[i], st0 = fullStone[i], sc0 = fullScorched[i];
                    float sn1 = fullSnow[nextIdx], sa1 = fullSand[nextIdx], st1 = fullStone[nextIdx], sc1 = fullScorched[nextIdx];

                    // 1. Top black outline quad
                    writer.put(x0, yTop, z0, colBlack, u0, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                    writer.put(x0, yTop, z0, colBlack, u0, 1.0f, rad, borderBotParam, 0, 0, 0, 0);
                    writer.put(x1, yTop, z1, colBlack, u1, 1.0f, rad, borderBotParam, 0, 0, 0, 0);

                    writer.put(x0, yTop, z0, colBlack, u0, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                    writer.put(x1, yTop, z1, colBlack, u1, 1.0f, rad, borderBotParam, 0, 0, 0, 0);
                    writer.put(x1, yTop, z1, colBlack, u1, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                    vertices += 6;

                    // 2. Main ribbon body quad (smoothly interpolated pure BTA grass RGB & 5-material weights!)
                    writer.put(x0, yTop, z0, g0, u0, 1.0f, rad, bodyTopParam, sn0, sa0, st0, sc0);
                    writer.put(x0, yBot, z0, g0, u0, 0.0f, rad, 0.0f, sn0, sa0, st0, sc0);
                    writer.put(x1, yBot, z1, g1, u1, 0.0f, rad, 0.0f, sn1, sa1, st1, sc1);

                    writer.put(x0, yTop, z0, g0, u0, 1.0f, rad, bodyTopParam, sn0, sa0, st0, sc0);
                    writer.put(x1, yBot, z1, g1, u1, 0.0f, rad, 0.0f, sn1, sa1, st1, sc1);
                    writer.put(x1, yTop, z1, g1, u1, 1.0f, rad, bodyTopParam, sn1, sa1, st1, sc1);
                    vertices += 6;

                    // 3. Vertical staircase riser if next column changes height
                    if (runEnd < fullCols.length - 1) {
                        float yNext = fullYTop[runEnd + 1];
                        if (Math.abs(yTop - yNext) > 0.01f) {
                            float yLow = Math.min(yTop, yNext);
                            float yHigh = Math.max(yTop, yNext);

                            float dx = x1 - x0;
                            float dz = z1 - z0;
                            float len = (float) Math.sqrt(dx * dx + dz * dz);
                            float tx = (len > 0.001f) ? (dx / len) : 0.0f;
                            float tz = (len > 0.001f) ? (dz / len) : 1.0f;
                            float halfW = borderThick * 0.5f;

                            float stepX0 = x1 - tx * halfW;
                            float stepZ0 = z1 - tz * halfW;
                            float stepX1 = x1 + tx * halfW;
                            float stepZ1 = z1 + tz * halfW;

                            writer.put(stepX0, yHigh, stepZ0, colBlack, u1, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                            writer.put(stepX0, yLow, stepZ0, colBlack, u1, 0.0f, rad, 1.0f, 0, 0, 0, 0);
                            writer.put(stepX1, yLow, stepZ1, colBlack, u1, 0.0f, rad, 1.0f, 0, 0, 0, 0);

                            writer.put(stepX0, yHigh, stepZ0, colBlack, u1, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                            writer.put(stepX1, yLow, stepZ1, colBlack, u1, 0.0f, rad, 1.0f, 0, 0, 0, 0);
                            writer.put(stepX1, yHigh, stepZ1, colBlack, u1, 1.0f, rad, 1.0f, 0, 0, 0, 0);
                            vertices += 6;
                        }
                    }

                    i = runEnd + 1;
                }
            }
        }

        writer.buf.flip();
        ByteBuffer finalBuf = MemoryUtil.memAlloc(writer.buf.remaining());
        finalBuf.put(writer.buf);
        finalBuf.flip();

        ByteBuffer finalTreeBuf = null;
        if (treeScratch != null && builtTreeCount > 0) {
            treeScratch.flip();
            finalTreeBuf = MemoryUtil.memAlloc(treeScratch.remaining());
            finalTreeBuf.put(treeScratch);
            finalTreeBuf.flip();
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        return new BuiltRibbons(finalBuf, vertices, finalTreeBuf, builtTreeCount, centerX, centerZ, sessionId, elapsedMs);
    }

    public void render(ICamera camera, float partialTicks) {
        if (camera == null) return;

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);

        double vanillaRadius = LodManager.getInstance().getVanillaRadiusBlocks();
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!cfg.isMultiplaneActive(vanillaRadius)) {
            if (vao != 0 || pendingUpload != null) {
                delete();
            }
            return;
        }
        int maxDist = cfg.maxRenderDistance;

        BuiltRibbons pending = takePendingUpload();
        if (pending != null) {
            try {
                if (pending.sessionId == LodManager.getInstance().getWorldSessionId()) {
                    uploadGpu(pending);
                }
            } finally {
                pending.free();
            }
        }
        update(camX, camZ, vanillaRadius, maxDist);

        if (vao == 0 || vertexCount == 0) return;

        MultiplaneLodShader shader = MultiplaneLodShader.getInstance();
        Shader activeShader = (shader != null && shader.isEnabled()) ? shader : Shaders.COLOR_WORLD;

        GLRenderer.pushFrame();
        GLRenderer.enableState(State.DEPTH_TEST);
        GLRenderer.setDepthFunc(net.minecraft.client.render.renderer.CompareFunc.LESS_EQUAL);
        GLRenderer.setDepthMask(true);
        GLRenderer.enableState(State.BLEND);
        GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.disableState(State.CULL_FACE);

        GLRenderer.setShader(activeShader);
        GLRenderer.modelM4f().identity().translate(0.0f, (float) -camY, 0.0f);
        GLRenderer.globalSetUniforms(activeShader);

        int convDist = cfg.conventionalLodDistance;
        boolean voxelsActive = cfg.isVoxelLodActive(vanillaRadius);
        double innerBase = voxelsActive ? (double) convDist : vanillaRadius;
        // Tight simultaneous Dive-and-Rise exchange band: Multiplane dives across [convDist - 48 .. convDist]
        // at the EXACT same moment Voxel LODs rise across [convDist .. convDist - 48]!
        float innerFade = (float) Math.max(48.0, voxelsActive ? (innerBase - 48.0) : (innerBase - 24.0));
        float outerFade = (float) (voxelsActive ? innerBase : (innerBase + 16.0));
        double minRingR = Math.max(64.0, voxelsActive ? (innerBase - 52.0) : (innerBase - 24.0));
        float effMaxHorizon = (float) Math.max(minRingR + 32.0, (double) maxDist);

        float deltaX = 0.0f;
        float deltaZ = 0.0f;
        if (!Double.isNaN(meshCenterX) && !Double.isNaN(meshCenterZ)) {
            deltaX = (float) (camX - meshCenterX);
            deltaZ = (float) (camZ - meshCenterZ);
        }

        float[] lightRgb = LodManager.getInstance().calculateDayNightLighting(partialTicks);
        float undergroundAlpha = LodManager.getInstance().getUndergroundVisibility();
        int carousel = cfg.multiplaneCarouselAnimation ? 1 : 0;
        float heightBoost = Math.max(0.0f, Math.min(1.0f, cfg.multiplaneHeightBoost));
        float seaLevelF = (float) LodManager.getInstance().seaLevel;

        if (activeShader == shader) {
            shader.bindAtlasAndTextureBounds();
            shader.uniformFloat("uInnerFadeDist", innerFade);
            shader.uniformFloat("uOuterFadeDist", outerFade);
            shader.uniformFloat("uMaxHorizonDist", effMaxHorizon);
            shader.uniformVec2f("uPlayerDelta", deltaX, deltaZ);
            shader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

            int ddn = cfg.dynamicDayNightLighting ? 1 : 0;
            shader.uniformInt("uDynamicDayNight", ddn);
            shader.uniformInt("uCarouselEnabled", carousel);
            shader.uniformFloat("uHeightBoostAmount", heightBoost);
            shader.uniformFloat("uInkOutlineWidth", 0.0f);
            shader.uniformFloat("uSeaLevel", seaLevelF);

            net.minecraft.core.world.World world = LodManager.getInstance().getCurrentWorld();
            if (world != null) {
                float celestialAngle = world.getCelestialAngle(partialTicks);
                float sunRad = celestialAngle * (float) (Math.PI * 2.0);
                shader.uniformVec3f("uSunDir", -(float) Math.sin(sunRad), (float) Math.cos(sunRad), 0.0f);
            } else {
                shader.uniformVec3f("uSunDir", 0.0f, 1.0f, 0.0f);
            }
        }

        GL41.glBindVertexArray(vao);
        GL41.glDrawArrays(GL41.GL_TRIANGLES, 0, vertexCount);
        GL41.glBindVertexArray(0);
        GLRenderer.disableState(State.BLEND);

        // Render instanced 2D camera-facing sapling billboard trees along forested Multiplane ring crests!
        if (cfg.billboardTreeLods && treeVao != 0 && treeCount > 0) {
            BillboardTreeLodShader treeShader = BillboardTreeLodShader.getInstance();
            if (treeShader != null && treeShader.isEnabled()) {
                GLRenderer.setShader(treeShader);
                GLRenderer.globalSetUniforms(treeShader);
                treeShader.bindAtlasAndSaplingBounds();
                treeShader.uniformInt("uMode", 1);
                treeShader.uniformVec2f("uPlayerDelta", deltaX, deltaZ);
                treeShader.uniformFloat("uInnerFadeDist", innerFade);
                treeShader.uniformFloat("uOuterFadeDist", outerFade);
                treeShader.uniformFloat("uMaxHorizonDist", effMaxHorizon);
                treeShader.uniformFloat("uHeightBoostAmount", heightBoost);
                treeShader.uniformInt("uDiveRiseEnabled", carousel);
                treeShader.uniformFloat("uSeaLevel", seaLevelF);
                treeShader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

                GL41.glBindVertexArray(treeVao);
                GL41.glDrawArraysInstanced(GL41.GL_TRIANGLES, 0, 6, treeCount);
                GL41.glBindVertexArray(0);
            }
        }

        GLRenderer.modelM4f().identity();
        GL41.glUseProgram(0);
        GLRenderer.popFrame();
    }

    private void uploadGpu(BuiltRibbons ribbons) {
        if (ribbons == null || ribbons.vertexCount == 0) return;

        this.meshCenterX = ribbons.centerX;
        this.meshCenterZ = ribbons.centerZ;

        if (vao == 0) {
            vao = GL41.glGenVertexArrays();
            vbo = GL41.glGenBuffers();
        }

        GL41.glBindVertexArray(vao);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
        GL41.glBufferData(GL41.GL_ARRAY_BUFFER, ribbons.buffer, GL41.GL_DYNAMIC_DRAW);

        GL41.glEnableVertexAttribArray(0);
        GL41.glVertexAttribPointer(0, 3, GL41.GL_FLOAT, false, VERTEX_STRIDE, 0);

        GL41.glEnableVertexAttribArray(1);
        GL41.glVertexAttribPointer(1, 4, GL41.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE, 12);

        GL41.glEnableVertexAttribArray(2);
        GL41.glVertexAttribPointer(2, 4, GL41.GL_FLOAT, false, VERTEX_STRIDE, 16);

        GL41.glEnableVertexAttribArray(3);
        GL41.glVertexAttribPointer(3, 4, GL41.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE, 32);

        GL41.glBindVertexArray(0);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);

        this.vertexCount = ribbons.vertexCount;

        if (ribbons.treeCount > 0 && ribbons.treeBuffer != null) {
            if (treeVao == 0) {
                treeVao = GL41.glGenVertexArrays();
                treeVbo = GL41.glGenBuffers();
                BillboardTreeLodShader.setupInstancedVao(treeVao, treeVbo);
            }
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, treeVbo);
            GL41.glBufferData(GL41.GL_ARRAY_BUFFER, ribbons.treeBuffer, GL41.GL_DYNAMIC_DRAW);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
            this.treeCount = ribbons.treeCount;
        } else {
            this.treeCount = 0;
        }

        LOGGER.info("Distant Adventures: Uploaded Multiplane ribbons ({} vertices, {} KB, {} billboard trees, built in {} ms)",
                this.vertexCount, (this.vertexCount * VERTEX_STRIDE) / 1024, this.treeCount, ribbons.buildTimeMs);
    }

    public int getVertexCount() {
        return vertexCount;
    }

    public void delete() {
        if (vbo != 0) { GL41.glDeleteBuffers(vbo); vbo = 0; }
        if (vao != 0) { GL41.glDeleteVertexArrays(vao); vao = 0; }
        if (treeVbo != 0) { GL41.glDeleteBuffers(treeVbo); treeVbo = 0; }
        if (treeVao != 0) { GL41.glDeleteVertexArrays(treeVao); treeVao = 0; }
        vertexCount = 0;
        treeCount = 0;
        setPendingUpload(null);
        meshCenterX = Double.NaN;
        meshCenterZ = Double.NaN;
        lastRebuildX = Double.NaN;
        lastRebuildZ = Double.NaN;
        isDirty = true;
    }

    public void invalidateAndRebuild() {
        this.lastMaxDistance = -1;
        this.lastConvDistance = -1;
        this.lastNumRings = -1;
        this.lastVanillaRadius = -1.0;
        this.lastHeightBoost = -1.0f;
        delete();
    }
}
