package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.Minecraft;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.camera.ICamera;
import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.CompareFunc;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.texture.Texture;
import net.minecraft.client.world.WorldClient;
import net.minecraft.core.world.biome.provider.BiomeProvider;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.weather.Weather;
import net.minecraft.core.world.weather.WeatherManager;
import net.minecraft.core.world.weather.Weathers;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Distant Biome Night Aurora Renderer (Issue 23).
 *
 * <p>Samples the world's {@link BiomeProvider} temperature field across the observable LOD horizon
 * on a dedicated low-priority background thread (matching BTA's exact {@code temp <= 0.40} and
 * {@code Seasons.OVERWORLD_WINTER_ENDLESS} aurora eligibility), smooths the cold-biome field, and
 * extracts continuous sinuous 3D aurora curtain ribbons via Marching Squares contour tracing.</p>
 *
 * <h3>Design &amp; Performance</h3>
 * <ul>
 *   <li><b>Zero per-tick CPU rebuilds:</b> Rebuilds asynchronously only when the player moves
 *       {@code >= 256m}, changes LOD distance, or enters/leaves Endless Winter. All billowing motion,
 *       height waves, vertical ray shimmer, and color cycling run 100% on the GPU.</li>
 *   <li><b>Zero overhead in warm regions:</b> When no cold biomes exist within the visible horizon,
 *       0 vertices are uploaded and {@link #render} short-circuits immediately.</li>
 *   <li><b>Seamless vanilla handoff:</b> Smoothly cross-fades outside vanilla's {@code 512m} aurora
 *       zone when standing in a cold biome, and pulls inward to the vanilla horizon when looking at
 *       a distant cold biome from warmer terrain.</li>
 *   <li><b>Clean occlusion:</b> Renders immediately after {@code RenderGlobal.renderAurora} with
 *       {@code DEPTH_TEST} enabled and {@code depthMask(false)}, so the pre-sky ocean wall clips
 *       anything below the horizon and all vanilla terrain + LOD mountains silhouette in front!</li>
 * </ul>
 */
public class DistantAuroraLodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final DistantAuroraLodRenderer INSTANCE = new DistantAuroraLodRenderer();

    public static DistantAuroraLodRenderer getInstance() {
        return INSTANCE;
    }

    private static final double SNAP_GRID = 256.0;
    private static final double COLD_TEMP_THRESHOLD = 0.4000000059604645d;
    private static final int MAX_SEGMENTS = 6500; // Hard safety cap (6500 quads = 39k verts <= 780 KB)

    // GPU mesh state (render-thread only)
    private int vao = 0;
    private int vbo = 0;
    private int vertexCount = 0;

    // Build tracking state
    private double lastSnapX = Double.NaN;
    private double lastSnapZ = Double.NaN;
    private int lastBuiltRadius = -1;
    private boolean lastEndlessWinter = false;
    private long lastWorldSessionId = -1L;
    private volatile boolean dirty = true;

    // Smoothly lerped inner cross-fade distance to avoid popping when crossing a Taiga border
    private float smoothedInnerStart = -1.0f;
    private long lastRenderMs = 0L;

    // Async background builder
    private final AtomicBoolean isBuilding = new AtomicBoolean(false);
    private final AtomicLong buildGeneration = new AtomicLong(0L);
    private final AtomicReference<BuiltAurora> pendingUpload = new AtomicReference<>(null);
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DistantAdventures-AuroraWorker");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private static final class BuiltAurora {
        final ByteBuffer vertBuf;
        final int vertexCount;
        final double snapX;
        final double snapZ;
        final int radius;
        final boolean endlessWinter;
        final long sessionId;
        final long generation;

        BuiltAurora(ByteBuffer vertBuf, int vertexCount, double snapX, double snapZ,
                    int radius, boolean endlessWinter, long sessionId, long generation) {
            this.vertBuf = vertBuf;
            this.vertexCount = vertexCount;
            this.snapX = snapX;
            this.snapZ = snapZ;
            this.radius = radius;
            this.endlessWinter = endlessWinter;
            this.sessionId = sessionId;
            this.generation = generation;
        }

        void free() {
            if (vertBuf != null) {
                MemoryUtil.memFree(vertBuf);
            }
        }
    }

    private DistantAuroraLodRenderer() {}

    public void markDirty() {
        this.dirty = true;
        this.buildGeneration.incrementAndGet();
    }

    public void invalidateAndRebuild() {
        this.dirty = true;
        this.lastBuiltRadius = -1;
        this.buildGeneration.incrementAndGet();
    }

    public void delete() {
        this.dirty = true;
        this.lastSnapX = Double.NaN;
        this.lastSnapZ = Double.NaN;
        this.lastBuiltRadius = -1;
        this.lastWorldSessionId = -1L;
        this.smoothedInnerStart = -1.0f;
        this.buildGeneration.incrementAndGet();

        BuiltAurora stale = pendingUpload.getAndSet(null);
        if (stale != null) stale.free();

        if (vbo != 0) { GL41.glDeleteBuffers(vbo); vbo = 0; }
        if (vao != 0) { GL41.glDeleteVertexArrays(vao); vao = 0; }
        vertexCount = 0;
    }

    /**
     * Renders distant biome night auroras immediately after vanilla {@code RenderGlobal.renderAurora}.
     * Caller ({@link LodManager#renderDistantAuroras}) restores BTA GL texture state afterwards.
     */
    public void render(ICamera camera, float partialTicks) {
        if (camera == null) return;
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!cfg.enabled || !cfg.distantAuroras) return;
        if (GameSettings.AURORA == null || !Boolean.TRUE.equals(GameSettings.AURORA.value)) return;

        LodManager manager = LodManager.getInstance();
        if (!manager.isActiveForRendering() || manager.isPhotoModeActive()) return;

        WorldClient world = manager.getCurrentWorld();
        if (world == null) return;

        float undergroundVis = manager.getUndergroundVisibility();
        if (undergroundVis <= 0.02f) return;

        // Night-time check matching BTA AuroraProvider: celestialAngle in [0.25 .. 0.75]
        float celestialAngle = world.getCelestialAngle(partialTicks);
        if (celestialAngle < 0.25f || celestialAngle > 0.75f) return;

        float nt = (celestialAngle - 0.25f) * 2.0f;
        float rawNight = Math.max(0.0f, 1.0f - Math.abs(nt * 2.0f - 1.0f));
        float nightStrength = (float) Math.pow(rawNight, 0.72);
        if (nightStrength <= 0.005f) return;

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);
        long sessionId = manager.getWorldSessionId();

        // Drain any completed background ribbon mesh upload
        BuiltAurora ready = pendingUpload.getAndSet(null);
        if (ready != null) {
            if (ready.sessionId == sessionId && ready.generation == buildGeneration.get()) {
                uploadBuiltAurora(ready);
            }
            ready.free();
        }

        // Compute effective observable horizon radius
        int horizonDist = Math.max(cfg.maxRenderDistance, cfg.conventionalLodDistance);
        int effectiveRadius = Math.max(768, Math.min(4608, horizonDist));
        Season curSeason = (world.getSeasonManager() != null) ? world.getSeasonManager().getCurrentSeason() : null;
        boolean endlessWinter = (curSeason == Seasons.OVERWORLD_WINTER_ENDLESS);

        double snapX = Math.floor(camX / SNAP_GRID) * SNAP_GRID;
        double snapZ = Math.floor(camZ / SNAP_GRID) * SNAP_GRID;

        boolean sessionChanged = (sessionId != lastWorldSessionId);
        if (sessionChanged) {
            this.lastWorldSessionId = sessionId;
            this.vertexCount = 0;
            this.dirty = true;
            this.smoothedInnerStart = -1.0f;
        }

        boolean needRebuild = dirty
                || Double.isNaN(lastSnapX)
                || Math.abs(snapX - lastSnapX) >= SNAP_GRID
                || Math.abs(snapZ - lastSnapZ) >= SNAP_GRID
                || effectiveRadius != lastBuiltRadius
                || endlessWinter != lastEndlessWinter;

        if (needRebuild && isBuilding.compareAndSet(false, true)) {
            final long gen = buildGeneration.get();
            final WorldClient targetWorld = world;
            final double bSnapX = snapX;
            final double bSnapZ = snapZ;
            final int bRadius = effectiveRadius;
            final boolean bEndless = endlessWinter;
            final long bSession = sessionId;
            this.dirty = false;
            worker.submit(() -> {
                try {
                    if (bSession != LodManager.getInstance().getWorldSessionId() || gen != buildGeneration.get()) {
                        return;
                    }
                    BuiltAurora built = buildAuroraMeshOffThread(targetWorld, bSnapX, bSnapZ, bRadius, bEndless, bSession, gen);
                    if (built != null) {
                        if (bSession == LodManager.getInstance().getWorldSessionId() && gen == buildGeneration.get()) {
                            BuiltAurora prev = pendingUpload.getAndSet(built);
                            if (prev != null) prev.free();
                        } else {
                            built.free();
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.debug("Distant Adventures: Aurora ribbon build error: {}", t.getMessage());
                } finally {
                    isBuilding.set(false);
                }
            });
        }

        if (vao == 0 || vertexCount <= 0) return;

        DistantAuroraLodShader shader = DistantAuroraLodShader.getInstance();
        if (shader == null || !shader.isEnabled()) return;

        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.textureManager == null) return;
        Texture auroraTex = mc.textureManager.loadTexture("/assets/minecraft/textures/environment/aurora.png");
        if (auroraTex == null) return;

        // Smooth inner fade handoff: avoid double-layering with vanilla's +/-512m auroras when in a cold biome,
        // while revealing nearby cold-biome auroras right past the vanilla horizon when standing in a warm biome!
        boolean vanillaAuroraVisible = false;
        try {
            TilePos camTile = new TilePos((int) Math.floor(camX), (int) Math.floor(camY), (int) Math.floor(camZ));
            double camTemp = world.getBlockTemperature(camTile);
            boolean isWinter = endlessWinter || (curSeason == Seasons.OVERWORLD_WINTER);
            double yPct = (world.getWorldType() != null) ? world.getWorldType().getYPercentage(world, (int) Math.floor(camY)) : 0.0;
            vanillaAuroraVisible = (camTemp <= COLD_TEMP_THRESHOLD || endlessWinter)
                    || ((camTemp <= 0.6000000238418579d || isWinter) && yPct >= 0.8d);
        } catch (Throwable ignored) {}

        float vanillaRadius = (float) manager.getVanillaRadiusBlocks();
        float targetInnerStart = vanillaAuroraVisible
                ? 390.0f
                : Math.max(140.0f, Math.min(340.0f, vanillaRadius * 0.80f));
        long nowMs = System.currentTimeMillis();
        float dt = (lastRenderMs == 0L) ? 0.016f : Math.min(0.1f, (nowMs - lastRenderMs) / 1000.0f);
        lastRenderMs = nowMs;
        if (smoothedInnerStart < 0.0f) {
            smoothedInnerStart = targetInnerStart;
        } else {
            smoothedInnerStart += (targetInnerStart - smoothedInnerStart) * Math.min(1.0f, dt * 2.5f);
        }
        float innerStart = smoothedInnerStart;
        float innerEnd = innerStart + 170.0f;

        // Weather attenuation (fog/storms/rain softly veil distant auroras)
        float weatherFade = 1.0f;
        WeatherManager wm = world.getWeatherManager();
        if (wm != null) {
            Weather curW = wm.getCurrentWeather();
            if (curW != null && curW != Weathers.OVERWORLD_CLEAR
                    && curW != Weathers.OVERWORLD_HELL_CLEAR
                    && curW != Weathers.OVERWORLD_WOODS_CLEAR) {
                float power = Math.max(0.0f, Math.min(1.0f, wm.getWeatherPower()));
                float atten = (curW == Weathers.OVERWORLD_FOG) ? 0.85f
                        : ((curW == Weathers.OVERWORLD_STORM) ? 0.80f : 0.60f);
                weatherFade = Math.max(0.15f, 1.0f - power * atten);
            }
        }

        float maxY = (world.getWorldType() != null) ? (float) world.getWorldType().getMaxY(world) : 256.0f;
        float baseTopY = (maxY + 64.0f) * 2.0f; // 640 in 256-tall world, 384 in 128-tall (exact vanilla BTA height!)
        float timeSec = (float) (((world.getWorldTime() % 240000L) + partialTicks) * 0.05);
        float intensity = 0.56f * nightStrength * weatherFade * undergroundVis;

        float outerEnd = (float) effectiveRadius;
        float outerStart = Math.max(innerEnd + 64.0f, outerEnd * 0.78f);

        GLRenderer.pushFrame();
        try {
            GLRenderer.enableState(State.DEPTH_TEST);
            GLRenderer.setDepthFunc(CompareFunc.LESS_EQUAL);
            GLRenderer.setDepthMask(false);
            GLRenderer.disableState(State.CULL_FACE);
            GLRenderer.enableState(State.BLEND);
            GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE);

            GLRenderer.setShader(shader);
            GLRenderer.modelM4f().identity().translate((float) -camX, (float) -camY, (float) -camZ);
            GLRenderer.globalSetUniforms(shader);

            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, auroraTex.id());
            shader.uniformInt("uAuroraTex", 0);
            shader.uniformFloat("uBaseTopY", baseTopY);
            shader.uniformFloat("uCurtainHeight", 256.0f);
            shader.uniformFloat("uTime", timeSec);
            shader.uniformFloat("uAuroraIntensity", intensity);
            shader.uniformFloat("uInnerFadeStart", innerStart);
            shader.uniformFloat("uInnerFadeEnd", innerEnd);
            shader.uniformFloat("uOuterFadeStart", outerStart);
            shader.uniformFloat("uOuterFadeEnd", outerEnd);

            GL41.glBindVertexArray(vao);
            GL41.glDrawArrays(GL41.GL_TRIANGLES, 0, vertexCount);
            GL41.glBindVertexArray(0);
        } finally {
            GLRenderer.modelM4f().identity();
            GL41.glUseProgram(0);
            GLRenderer.popFrame();
        }
    }

    private void uploadBuiltAurora(BuiltAurora built) {
        this.lastSnapX = built.snapX;
        this.lastSnapZ = built.snapZ;
        this.lastBuiltRadius = built.radius;
        this.lastEndlessWinter = built.endlessWinter;

        if (built.vertexCount <= 0 || built.vertBuf == null) {
            this.vertexCount = 0;
            return;
        }

        if (vao == 0) {
            vao = GL41.glGenVertexArrays();
            vbo = GL41.glGenBuffers();
            GL41.glBindVertexArray(vao);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
            GL41.glEnableVertexAttribArray(0);
            GL41.glVertexAttribPointer(0, 3, GL41.GL_FLOAT, false, DistantAuroraLodShader.VERTEX_STRIDE, 0);
            GL41.glEnableVertexAttribArray(1);
            GL41.glVertexAttribPointer(1, 2, GL41.GL_FLOAT, false, DistantAuroraLodShader.VERTEX_STRIDE, 12);
            GL41.glBindVertexArray(0);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
        }

        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
        GL41.glBufferData(GL41.GL_ARRAY_BUFFER, built.vertBuf, GL41.GL_DYNAMIC_DRAW);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);
        this.vertexCount = built.vertexCount;
    }

    /**
     * Background builder: samples biome temperatures across {@code [-radius .. +radius]}, smooths
     * the cold-biome mask, and runs Marching Squares contour tracing over two interlaced world-seeded
     * simplex noise layers to generate continuous, organic 3D aurora ribbons strictly over cold biomes.
     */
    private BuiltAurora buildAuroraMeshOffThread(WorldClient world, double snapX, double snapZ,
                                                 int radius, boolean endlessWinter,
                                                 long sessionId, long generation) {
        BiomeProvider bp = world.getBiomeProvider();
        if (bp == null) {
            return new BuiltAurora(null, 0, snapX, snapZ, radius, endlessWinter, sessionId, generation);
        }

        int step = (radius <= 2560) ? 80 : 112;
        int halfCells = (int) Math.ceil((double) radius / (double) step);
        int gridDim = halfCells * 2 + 1;
        int totalPts = gridDim * gridDim;

        float[] coldRaw = new float[totalPts];
        double[] tmpTemp = new double[1];
        boolean anyCold = false;

        double originX = snapX - halfCells * (double) step;
        double originZ = snapZ - halfCells * (double) step;

        for (int gz = 0; gz < gridDim; gz++) {
            if ((gz & 7) == 0 && (sessionId != LodManager.getInstance().getWorldSessionId() || generation != buildGeneration.get())) {
                return null;
            }
            int wz = (int) Math.floor(originZ + gz * (double) step);
            int row = gz * gridDim;
            for (int gx = 0; gx < gridDim; gx++) {
                int wx = (int) Math.floor(originX + gx * (double) step);
                float c = 0.0f;
                try {
                    double t = bp.getTemperatures(tmpTemp, wx, wz, 1, 1)[0];
                    if (!Double.isNaN(t) && !Double.isInfinite(t) && t <= COLD_TEMP_THRESHOLD) {
                        c = (float) Math.max(0.0, Math.min(1.0, 1.0 - t / COLD_TEMP_THRESHOLD));
                    }
                } catch (Throwable ignored) {}
                if (endlessWinter) {
                    c = Math.max(c, 0.65f);
                }
                if (c > 0.01f) {
                    anyCold = true;
                }
                coldRaw[row + gx] = c;
            }
        }

        if (!anyCold) {
            return new BuiltAurora(null, 0, snapX, snapZ, radius, endlessWinter, sessionId, generation);
        }

        // 2-pass 3x3 box blur for wide, organic cold-biome border fade-in (~160-220m)
        float[] cold = new float[totalPts];
        float[] tmpBlur = new float[totalPts];
        System.arraycopy(coldRaw, 0, cold, 0, totalPts);
        for (int pass = 0; pass < 2; pass++) {
            for (int gz = 0; gz < gridDim; gz++) {
                int z0 = Math.max(0, gz - 1);
                int z1 = Math.min(gridDim - 1, gz + 1);
                int row = gz * gridDim;
                for (int gx = 0; gx < gridDim; gx++) {
                    int x0 = Math.max(0, gx - 1);
                    int x1 = Math.min(gridDim - 1, gx + 1);
                    float sum = 0.0f;
                    int cnt = 0;
                    for (int nz = z0; nz <= z1; nz++) {
                        int nRow = nz * gridDim;
                        for (int nx = x0; nx <= x1; nx++) {
                            sum += cold[nRow + nx];
                            cnt++;
                        }
                    }
                    tmpBlur[row + gx] = sum / (float) cnt;
                }
            }
            System.arraycopy(tmpBlur, 0, cold, 0, totalPts);
        }

        // World-seeded offsets so every world has its own distinct aurora sky geography
        long seed = world.getRandomSeed();
        double seedOffX0 = ((seed & 0xFFFFL) - 32768L) * 0.013;
        double seedOffZ0 = (((seed >>> 16) & 0xFFFFL) - 32768L) * 0.013;
        double seedOffX1 = (((seed >>> 32) & 0xFFFFL) - 32768L) * 0.017 + 137.4;
        double seedOffZ1 = (((seed >>> 48) & 0xFFFFL) - 32768L) * 0.017 - 91.2;

        float[] field0 = new float[totalPts];
        float[] field1 = new float[totalPts];
        for (int gz = 0; gz < gridDim; gz++) {
            double wz = originZ + gz * (double) step;
            int row = gz * gridDim;
            for (int gx = 0; gx < gridDim; gx++) {
                int idx = row + gx;
                // Only evaluate simplex noise near cold regions (saves work on mostly warm worlds)
                if (cold[idx] <= 0.002f) {
                    boolean neighborCold = (gx > 0 && cold[idx - 1] > 0.002f)
                            || (gx + 1 < gridDim && cold[idx + 1] > 0.002f)
                            || (gz > 0 && cold[idx - gridDim] > 0.002f)
                            || (gz + 1 < gridDim && cold[idx + gridDim] > 0.002f);
                    if (!neighborCold) continue;
                }
                double wx = originX + gx * (double) step;
                double n0 = FastSimplexNoise.noise2D(wx / 780.0 + seedOffX0, wz / 780.0 + seedOffZ0)
                        + 0.18 * FastSimplexNoise.noise2D(wx / 220.0 + seedOffX0 * 0.5, wz / 220.0 + seedOffZ0 * 0.5);
                double n1 = FastSimplexNoise.noise2D(wx / 640.0 + seedOffX1, wz / 640.0 + seedOffZ1)
                        + 0.18 * FastSimplexNoise.noise2D(wx / 190.0 + seedOffX1 * 0.5, wz / 190.0 + seedOffZ1 * 0.5);
                field0[idx] = (float) n0;
                field1[idx] = (float) n1;
            }
        }

        // Accumulate Marching Squares ribbon segments across 3 graceful contour bands
        ByteBuffer tmpBuf = MemoryUtil.memAlloc(MAX_SEGMENTS * 6 * DistantAuroraLodShader.VERTEX_STRIDE);
        int[] segCount = new int[]{ 0 };

        double maxRadSq = (double) (radius + step) * (double) (radius + step);
        extractContours(field0, cold, gridDim, originX, originZ, step, snapX, snapZ, maxRadSq, 0.0f, 0.0f, tmpBuf, segCount);
        extractContours(field1, cold, gridDim, originX, originZ, step, snapX, snapZ, maxRadSq, 0.0f, 1.37f, tmpBuf, segCount);
        extractContours(field0, cold, gridDim, originX, originZ, step, snapX, snapZ, maxRadSq, 0.46f, 2.71f, tmpBuf, segCount);

        tmpBuf.flip();
        int totalVerts = segCount[0] * 6;
        if (totalVerts <= 0) {
            MemoryUtil.memFree(tmpBuf);
            return new BuiltAurora(null, 0, snapX, snapZ, radius, endlessWinter, sessionId, generation);
        }

        ByteBuffer compact = MemoryUtil.memAlloc(tmpBuf.remaining());
        compact.put(tmpBuf).flip();
        MemoryUtil.memFree(tmpBuf);
        return new BuiltAurora(compact, totalVerts, snapX, snapZ, radius, endlessWinter, sessionId, generation);
    }

    /**
     * Extracts continuous zero-contour vertical aurora curtain quads via standard Marching Squares.
     * Shared cell edges interpolate bit-for-bit identically so adjacent segments form unbroken ribbons!
     */
    private static void extractContours(float[] field, float[] cold, int gridDim,
                                        double originX, double originZ, int step,
                                        double centerX, double centerZ, double maxRadSq,
                                        float iso, float layerPhase, ByteBuffer out, int[] segCount) {
        for (int gz = 0; gz < gridDim - 1; gz++) {
            double z0 = originZ + gz * (double) step;
            double z1 = z0 + step;
            double cz = z0 + step * 0.5 - centerZ;
            int row0 = gz * gridDim;
            int row1 = row0 + gridDim;
            for (int gx = 0; gx < gridDim - 1; gx++) {
                if (segCount[0] >= MAX_SEGMENTS) return;

                double x0 = originX + gx * (double) step;
                double cx = x0 + step * 0.5 - centerX;
                if (cx * cx + cz * cz > maxRadSq) continue;

                int i00 = row0 + gx;
                int i10 = i00 + 1;
                int i01 = row1 + gx;
                int i11 = i01 + 1;

                float c00 = cold[i00], c10 = cold[i10], c11 = cold[i11], c01 = cold[i01];
                if (c00 <= 0.015f && c10 <= 0.015f && c11 <= 0.015f && c01 <= 0.015f) continue;

                float v00 = field[i00] - iso;
                float v10 = field[i10] - iso;
                float v11 = field[i11] - iso;
                float v01 = field[i01] - iso;

                int mask = (v00 > 0.0f ? 1 : 0)
                        | (v10 > 0.0f ? 2 : 0)
                        | (v11 > 0.0f ? 4 : 0)
                        | (v01 > 0.0f ? 8 : 0);
                if (mask == 0 || mask == 15) continue;

                double x1 = x0 + step;

                // Edge indices: 0=Top(00-10), 1=Right(10-11), 2=Bottom(01-11), 3=Left(00-01)
                switch (mask) {
                    case 1: case 14:
                        emitEdgeSegment(0, 3, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 2: case 13:
                        emitEdgeSegment(0, 1, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 3: case 12:
                        emitEdgeSegment(3, 1, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 4: case 11:
                        emitEdgeSegment(1, 2, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 5:
                        emitEdgeSegment(0, 1, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        emitEdgeSegment(3, 2, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 6: case 9:
                        emitEdgeSegment(0, 2, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 7: case 8:
                        emitEdgeSegment(3, 2, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    case 10:
                        emitEdgeSegment(0, 3, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        emitEdgeSegment(1, 2, x0, x1, z0, z1, v00, v10, v11, v01, c00, c10, c11, c01, layerPhase, out, segCount);
                        break;
                    default:
                        break;
                }
            }
        }
    }

    private static void emitEdgeSegment(int edgeA, int edgeB,
                                        double x0, double x1, double z0, double z1,
                                        float v00, float v10, float v11, float v01,
                                        float c00, float c10, float c11, float c01,
                                        float layerPhase, ByteBuffer out, int[] segCount) {
        if (segCount[0] >= MAX_SEGMENTS) return;

        float ax, az, ca;
        switch (edgeA) {
            case 0: { float t = interp(v00, v10); ax = (float) (x0 + (x1 - x0) * t); az = (float) z0; ca = c00 + (c10 - c00) * t; break; }
            case 1: { float t = interp(v10, v11); ax = (float) x1; az = (float) (z0 + (z1 - z0) * t); ca = c10 + (c11 - c10) * t; break; }
            case 2: { float t = interp(v01, v11); ax = (float) (x0 + (x1 - x0) * t); az = (float) z1; ca = c01 + (c11 - c01) * t; break; }
            default:{ float t = interp(v00, v01); ax = (float) x0; az = (float) (z0 + (z1 - z0) * t); ca = c00 + (c01 - c00) * t; break; }
        }

        float bx, bz, cb;
        switch (edgeB) {
            case 0: { float t = interp(v00, v10); bx = (float) (x0 + (x1 - x0) * t); bz = (float) z0; cb = c00 + (c10 - c00) * t; break; }
            case 1: { float t = interp(v10, v11); bx = (float) x1; bz = (float) (z0 + (z1 - z0) * t); cb = c10 + (c11 - c10) * t; break; }
            case 2: { float t = interp(v01, v11); bx = (float) (x0 + (x1 - x0) * t); bz = (float) z1; cb = c01 + (c11 - c01) * t; break; }
            default:{ float t = interp(v00, v01); bx = (float) x0; bz = (float) (z0 + (z1 - z0) * t); cb = c00 + (c01 - c00) * t; break; }
        }

        if (ca <= 0.015f && cb <= 0.015f) return;
        float dx = bx - ax;
        float dz = bz - az;
        if (dx * dx + dz * dz < 1.0f) return;

        // Emit 2 triangles (vertical ribbon quad from vFrac=0.0 top to vFrac=1.0 bottom)
        // Tri 1: A-top, A-bot, B-bot
        putVert(out, ax, 0.0f, az, ca, layerPhase);
        putVert(out, ax, 1.0f, az, ca, layerPhase);
        putVert(out, bx, 1.0f, bz, cb, layerPhase);
        // Tri 2: A-top, B-bot, B-top
        putVert(out, ax, 0.0f, az, ca, layerPhase);
        putVert(out, bx, 1.0f, bz, cb, layerPhase);
        putVert(out, bx, 0.0f, bz, cb, layerPhase);
        segCount[0]++;
    }

    private static float interp(float va, float vb) {
        float denom = vb - va;
        if (Math.abs(denom) < 1e-6f) return 0.5f;
        return Math.max(0.0f, Math.min(1.0f, -va / denom));
    }

    private static void putVert(ByteBuffer buf, float wx, float vFrac, float wz, float coldWeight, float layerPhase) {
        buf.putFloat(wx);
        buf.putFloat(vFrac);
        buf.putFloat(wz);
        buf.putFloat(coldWeight);
        buf.putFloat(layerPhase);
    }
}
