package turniplabs.distantadventures.lod.stylized;

import net.minecraft.client.render.camera.ICamera;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.shader.Shader;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL41;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.color.LodColorResolver;
import turniplabs.distantadventures.lod.shader.LodWaterShader;

import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Distant 3D Flat Ocean LOD &amp; Pre-Sky Ocean Transition Wall renderer.
 *
 * <p>Original clean-room ocean horizon subsystem built for Distant Adventures. Comprises two
 * complementary meshes rendered via {@link LodWaterShader}:</p>
 * <ol>
 *   <li><b>3D Ocean Prism ({@code vao}):</b> Built asynchronously on a background worker around a
 *       128-block snapped world origin using 16 concentric rings × 72 radial wedges (top water/ice/glacier
 *       surface, dark seabed floor at {@code Y=0}, and outer horizon wall). Each vertex encodes
 *       smooth Gouraud ocean/ice color plus a continuous frozen/glacier coverage weight in
 *       {@code aNormal.w} so normal ocean, frozen ocean, and Glacier Voronoi snow floes blend cleanly.</li>
 *   <li><b>Static Unit-Cylinder Transition Wall ({@code wallVao}):</b> Built once at unit radius
 *       and scaled per frame via the model matrix to the adaptive uncompiled-chunk radius. Rendered
 *       prior to {@code RenderGlobal.renderSky} via {@link #renderTransitionWallStandalone} to
 *       occlude underwater chunk voids and sub-horizon sun/moon/stars.</li>
 * </ol>
 */
public class FlatOceanLodRenderer {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final FlatOceanLodRenderer INSTANCE = new FlatOceanLodRenderer();

    public static FlatOceanLodRenderer getInstance() {
        return INSTANCE;
    }

    private static final double SNAP_GRID = 128.0;
    private static final int RADIAL_STEPS = 72; // Smooth 360-degree circle (5-degree wedges)
    private static final int NUM_OCEAN_RINGS = 16;

    // Main ocean 3D volume mesh (top faces, bottom faces, outer horizon wall)
    private int vao = 0;
    private int vbo = 0;
    private int vertexCount = 0;

    // Dedicated static unit-cylinder transition wall (radius=1.0, y in [0..1]):
    // Built ONCE and scaled via model matrix + tinted via uColor -> ZERO per-frame VBO rebuilds or glBufferData stalls!
    private int wallVao = 0;
    private int wallVbo = 0;
    private int wallVertexCount = 0;
    private int lastWallChunkX = Integer.MIN_VALUE;
    private int lastWallChunkZ = Integer.MIN_VALUE;
    private int cachedWallColor = LodColorResolver.COLOR_WATER;
    private boolean transitionWallRenderedThisFrame = false;

    private double lastSnapX = Double.NaN;
    private double lastSnapZ = Double.NaN;
    private int lastMaxDistance = -1;
    private int uploadedMaxDistance = -1;
    private float lastInnerRadius = -1.0f;
    private float lastOuterRadius = -1.0f;
    private volatile boolean isBuilding = false;
    private volatile boolean isDirty = true;
    private final AtomicLong buildGeneration = new AtomicLong(0L);

    private final ExecutorService buildExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "DistantAdventures-FlatOceanWorker");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private static final ThreadLocal<ByteBuffer> DIRECT_BUFFER = ThreadLocal.withInitial(() ->
            BufferUtils.createByteBuffer(1024 * 1024) // 1 MB reusable scratch buffer (ocean is ~260 KB)
    );

    private static class BuiltOcean {
        final ByteBuffer buffer;
        final int vertexCount;
        final double snapX;
        final double snapZ;
        final int builtMaxDist;
        final long sessionId;
        final long generation;

        BuiltOcean(ByteBuffer buffer, int vertexCount, double snapX, double snapZ, int builtMaxDist, long sessionId, long generation) {
            this.buffer = buffer;
            this.vertexCount = vertexCount;
            this.snapX = snapX;
            this.snapZ = snapZ;
            this.builtMaxDist = builtMaxDist;
            this.sessionId = sessionId;
            this.generation = generation;
        }

        void free() {
            if (buffer != null) MemoryUtil.memFree(buffer);
        }
    }

    private volatile BuiltOcean pendingUpload = null;

    private synchronized void setPendingUpload(BuiltOcean next) {
        BuiltOcean prev = this.pendingUpload;
        this.pendingUpload = next;
        if (prev != null && prev != next) {
            prev.free();
        }
    }

    private synchronized BuiltOcean takePendingUpload() {
        BuiltOcean cur = this.pendingUpload;
        this.pendingUpload = null;
        return cur;
    }

    private FlatOceanLodRenderer() {}

    public void markDirty() {
        this.isDirty = true;
    }

    public void prewarmAsync(double camX, double camZ, float innerRadius, float outerRadius, int maxDist) {
        update(camX, camZ, innerRadius, outerRadius, maxDist);
    }

    public void update(double camX, double camZ, float innerRadius, float outerRadius, int maxDist) {
        double snapX = Math.floor(camX / SNAP_GRID) * SNAP_GRID;
        double snapZ = Math.floor(camZ / SNAP_GRID) * SNAP_GRID;

        boolean moved = Double.isNaN(lastSnapX) || snapX != lastSnapX || snapZ != lastSnapZ;
        // Shader clips dynamically to exact uInnerRadius/uOuterRadius every frame; only rebuild mesh on large shifts (>= 96m)
        boolean radiusChanged = Math.abs(innerRadius - lastInnerRadius) >= 96.0f || Math.abs(outerRadius - lastOuterRadius) >= 96.0f;
        boolean distChanged = maxDist != lastMaxDistance || maxDist != uploadedMaxDistance || radiusChanged;

        if ((moved || distChanged || isDirty) && !isBuilding) {
            isBuilding = true;
            isDirty = false;
            lastSnapX = snapX;
            lastSnapZ = snapZ;
            lastMaxDistance = maxDist;
            lastInnerRadius = innerRadius;
            lastOuterRadius = outerRadius;
            final long sessionId = LodManager.getInstance().getWorldSessionId();
            final long gen = buildGeneration.get();

            buildExecutor.submit(() -> {
                try {
                    if (sessionId != LodManager.getInstance().getWorldSessionId() || gen != buildGeneration.get()) return;
                    BuiltOcean ocean = buildMesh(snapX, snapZ, innerRadius, outerRadius, maxDist, sessionId, gen);
                    if (ocean != null) {
                        if (sessionId == LodManager.getInstance().getWorldSessionId() && gen == buildGeneration.get()) {
                            setPendingUpload(ocean);
                        } else {
                            ocean.free();
                        }
                    }
                } catch (Throwable t) {
                    LOGGER.error("Error building flat ocean plane mesh", t);
                } finally {
                    isBuilding = false;
                }
            });
        }
    }

    private static int darken(int rgb, float factor) {
        int r = (int) (((rgb >> 16) & 0xFF) * factor);
        int g = (int) (((rgb >> 8) & 0xFF) * factor);
        int b = (int) ((rgb & 0xFF) * factor);
        return (Math.min(255, r) << 16) | (Math.min(255, g) << 8) | Math.min(255, b);
    }

    public BuiltOcean buildMesh(double snapX, double snapZ, float innerRadius, float outerRadius, int maxDist, long sessionId, long generation) {
        ByteBuffer buf = DIRECT_BUFFER.get();
        buf.clear();

        int seaLevel = LodManager.getInstance().seaLevel;
        // Exact match with vanilla BTA 14/16 fluid surface height & translucent voxel water (seaLevel - 0.125f)
        float yTop = (float) seaLevel - 0.125f;
        float yBot = 0.0f;

        // Start mesh generously inside innerRadius and pad maxRadius beyond maxDist + snap-grid diagonal (~181m) + fade margin
        // so the 128m-snapped ocean prism NEVER ends short of the camera-centered horizon in any direction (Issue 18)!
        double minRadius = Math.max(16.0, (double) innerRadius - 192.0);
        double maxRadius = Math.max(minRadius + 64.0, (double) maxDist + SNAP_GRID * 1.5 + 128.0);

        double[] radii = new double[NUM_OCEAN_RINGS];
        double ratio = Math.pow(maxRadius / minRadius, 1.0 / (NUM_OCEAN_RINGS - 1));
        radii[0] = minRadius;
        for (int i = 1; i < NUM_OCEAN_RINGS; i++) {
            radii[i] = radii[i - 1] * ratio;
        }

        double angleStep = (2.0 * Math.PI) / (double) RADIAL_STEPS;
        float[] cosTable = new float[RADIAL_STEPS];
        float[] sinTable = new float[RADIAL_STEPS];
        for (int s = 0; s < RADIAL_STEPS; s++) {
            double a = s * angleStep;
            cosTable[s] = (float) Math.cos(a);
            sinTable[s] = (float) Math.sin(a);
        }

        // Pre-sample the (NUM_OCEAN_RINGS x RADIAL_STEPS) vertex grid ONCE instead of 4x per quad (~4x faster builds!)
        net.minecraft.core.world.World world = LodManager.getInstance().getCurrentWorld();
        LodColorResolver colorResolver = LodColorResolver.getInstance();
        int gridN = NUM_OCEAN_RINGS * RADIAL_STEPS;
        float[] gridX = new float[gridN];
        float[] gridZ = new float[gridN];
        int[] gridCol = new int[gridN];
        byte[] gridIce = new byte[gridN];

        for (int r = 0; r < NUM_OCEAN_RINGS; r++) {
            double rad = radii[r];
            int rowBase = r * RADIAL_STEPS;
            for (int s = 0; s < RADIAL_STEPS; s++) {
                int idx = rowBase + s;
                float wx = (float) (snapX + rad * cosTable[s]);
                float wz = (float) (snapZ + rad * sinTable[s]);
                gridX[idx] = wx;
                gridZ[idx] = wz;
                int surfaceKind = colorResolver.getOceanSurfaceKindAt(world, (int) wx, (int) wz);
                if (surfaceKind == 2) {
                    // Glacier Voronoi snow platforms sitting on top of frozen ocean ice (Blocks.ICE)!
                    gridIce[idx] = (byte) 127;
                    gridCol[idx] = LodColorResolver.COLOR_ICE;
                } else if (surfaceKind == 1) {
                    // Regular frozen ocean ice (Taiga/Tundra)
                    gridIce[idx] = (byte) 64;
                    gridCol[idx] = LodColorResolver.COLOR_ICE;
                } else {
                    gridIce[idx] = (byte) 0;
                    gridCol[idx] = colorResolver.getWaterTintColor(world, (int) wx, (int) wz);
                }
            }
        }

        int vertices = 0;
        for (int r = 0; r < NUM_OCEAN_RINGS - 1; r++) {
            double rOut = radii[r + 1];
            int inRow = r * RADIAL_STEPS;
            int outRow = (r + 1) * RADIAL_STEPS;

            for (int s = 0; s < RADIAL_STEPS; s++) {
                int s1 = (s + 1) % RADIAL_STEPS;
                int i00 = inRow + s;
                int i01 = inRow + s1;
                int i10 = outRow + s;
                int i11 = outRow + s1;

                float xIn0 = gridX[i00], zIn0 = gridZ[i00];
                float xIn1 = gridX[i01], zIn1 = gridZ[i01];
                float xOut0 = gridX[i10], zOut0 = gridZ[i10];
                float xOut1 = gridX[i11], zOut1 = gridZ[i11];

                int colIn0 = gridCol[i00], colIn1 = gridCol[i01];
                int colOut0 = gridCol[i10], colOut1 = gridCol[i11];
                byte fIceIn0 = gridIce[i00], fIceIn1 = gridIce[i01];
                byte fIceOut0 = gridIce[i10], fIceOut1 = gridIce[i11];

                // 1. Top face (Y = yTop, normal UP):
                putVertex(buf, xIn0, yTop, zIn0, colIn0, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceIn0);
                putVertex(buf, xIn1, yTop, zIn1, colIn1, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceIn1);
                putVertex(buf, xOut0, yTop, zOut0, colOut0, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceOut0);

                putVertex(buf, xIn1, yTop, zIn1, colIn1, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceIn1);
                putVertex(buf, xOut1, yTop, zOut1, colOut1, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceOut1);
                putVertex(buf, xOut0, yTop, zOut0, colOut0, 1.0f, (byte) 0, (byte) 127, (byte) 0, fIceOut0);
                vertices += 6;

                // 2. Bottom face (Y = yBot = 0.0f, normal DOWN):
                if (rOut >= outerRadius) {
                    int colBotIn0 = darken(colIn0, 0.40f);
                    int colBotIn1 = darken(colIn1, 0.40f);
                    int colBotOut0 = darken(colOut0, 0.40f);
                    int colBotOut1 = darken(colOut1, 0.40f);

                    putVertex(buf, xIn0, yBot, zIn0, colBotIn0, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);
                    putVertex(buf, xOut0, yBot, zOut0, colBotOut0, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);
                    putVertex(buf, xIn1, yBot, zIn1, colBotIn1, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);

                    putVertex(buf, xIn1, yBot, zIn1, colBotIn1, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);
                    putVertex(buf, xOut0, yBot, zOut0, colBotOut0, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);
                    putVertex(buf, xOut1, yBot, zOut1, colBotOut1, 0.40f, (byte) 0, (byte) -127, (byte) 0, (byte) 0);
                    vertices += 6;
                }

                // 3. Outer vertical wall at outermost boundary (horizon)
                if (r == NUM_OCEAN_RINGS - 2) {
                    int colBotOut0 = darken(colOut0, 0.40f);
                    int colBotOut1 = darken(colOut1, 0.40f);
                    byte outNx = (byte) (cosTable[s] * 127.0f);
                    byte outNz = (byte) (sinTable[s] * 127.0f);

                    putVertex(buf, xOut0, yTop, zOut0, colOut0, 0.85f, outNx, (byte) 0, outNz, (byte) 0);
                    putVertex(buf, xOut1, yTop, zOut1, colOut1, 0.85f, outNx, (byte) 0, outNz, (byte) 0);
                    putVertex(buf, xOut0, yBot, zOut0, colBotOut0, 0.50f, outNx, (byte) 0, outNz, (byte) 0);

                    putVertex(buf, xOut1, yTop, zOut1, colOut1, 0.85f, outNx, (byte) 0, outNz, (byte) 0);
                    putVertex(buf, xOut1, yBot, zOut1, colBotOut1, 0.50f, outNx, (byte) 0, outNz, (byte) 0);
                    putVertex(buf, xOut0, yBot, zOut0, colBotOut0, 0.50f, outNx, (byte) 0, outNz, (byte) 0);
                    vertices += 6;
                }
            }
        }

        buf.flip();
        ByteBuffer finalBuf = MemoryUtil.memAlloc(buf.remaining());
        finalBuf.put(buf);
        finalBuf.flip();
        return new BuiltOcean(finalBuf, vertices, snapX, snapZ, maxDist, sessionId, generation);
    }

    /**
     * Builds the transition wall ONCE as a static white unit cylinder (radius = 1.0, y in [0.0..1.0]).
     * Scaled dynamically by model matrix (outerRadius, yTop - yBot, outerRadius) and tinted via uColor!
     */
    private void ensureStaticUnitWallMesh() {
        if (wallVao != 0) return;

        int count = RADIAL_STEPS * 12;
        ByteBuffer buf = MemoryUtil.memAlloc(count * 20);
        try {
            double angleStep = (2.0 * Math.PI) / (double) RADIAL_STEPS;
            int white = 0xFFFFFF;

            for (int s = 0; s < RADIAL_STEPS; s++) {
                double a0 = s * angleStep;
                double a1 = ((s + 1) % RADIAL_STEPS) * angleStep;
                double aMid = s * angleStep + (angleStep * 0.5);

                float x0 = (float) Math.cos(a0);
                float z0 = (float) Math.sin(a0);
                float x1 = (float) Math.cos(a1);
                float z1 = (float) Math.sin(a1);

                byte inNx = (byte) (-Math.cos(aMid) * 127.0);
                byte inNz = (byte) (-Math.sin(aMid) * 127.0);

                // Inward-facing
                putVertex(buf, x0, 1.0f, z0, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);
                putVertex(buf, x0, 0.0f, z0, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);
                putVertex(buf, x1, 1.0f, z1, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);

                putVertex(buf, x1, 1.0f, z1, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);
                putVertex(buf, x0, 0.0f, z0, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);
                putVertex(buf, x1, 0.0f, z1, white, 1.0f, inNx, (byte) 0, inNz, (byte) 0);

                // Outward-facing
                putVertex(buf, x0, 1.0f, z0, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);
                putVertex(buf, x1, 1.0f, z1, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);
                putVertex(buf, x0, 0.0f, z0, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);

                putVertex(buf, x1, 1.0f, z1, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);
                putVertex(buf, x1, 0.0f, z1, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);
                putVertex(buf, x0, 0.0f, z0, white, 1.0f, (byte) -inNx, (byte) 0, (byte) -inNz, (byte) 0);
            }

            buf.flip();

            wallVao = GL41.glGenVertexArrays();
            wallVbo = GL41.glGenBuffers();

            GL41.glBindVertexArray(wallVao);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, wallVbo);
            GL41.glBufferData(GL41.GL_ARRAY_BUFFER, buf, GL41.GL_STATIC_DRAW);

            int stride = 20;
            GL41.glEnableVertexAttribArray(0);
            GL41.glVertexAttribPointer(0, 3, GL41.GL_FLOAT, false, stride, 0);
            GL41.glEnableVertexAttribArray(1);
            GL41.glVertexAttribPointer(1, 4, GL41.GL_UNSIGNED_BYTE, true, stride, 12);
            GL41.glEnableVertexAttribArray(2);
            GL41.glVertexAttribPointer(2, 4, GL41.GL_BYTE, true, stride, 16);

            GL41.glBindVertexArray(0);
            GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);

            this.wallVertexCount = count;
        } finally {
            MemoryUtil.memFree(buf);
        }
    }

    private int getCachedWallColor(double camX, double camZ) {
        int cx = ((int) Math.floor(camX)) >> 4;
        int cz = ((int) Math.floor(camZ)) >> 4;
        if (cx != lastWallChunkX || cz != lastWallChunkZ) {
            lastWallChunkX = cx;
            lastWallChunkZ = cz;
            cachedWallColor = LodColorResolver.getInstance().getWaterTintColor(
                    LodManager.getInstance().getCurrentWorld(), (cx << 4) + 8, (cz << 4) + 8);
        }
        return cachedWallColor;
    }

    public void resetFrame() {
        this.transitionWallRenderedThisFrame = false;
    }

    public void renderTransitionWallStandalone(ICamera camera, float partialTicks, float outerRadius) {
        if (camera == null) return;
        if (!DistantAdventuresConfig.getInstance().flatOceanEnabled) return;

        LodWaterShader waterShader = LodWaterShader.getInstance();
        Shader activeShader = (waterShader != null && waterShader.isEnabled()) ? waterShader : null;
        if (activeShader == null) return;

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);

        int seaLevel = LodManager.getInstance().seaLevel;
        float yBot = 0.0f;

        GLRenderer.pushFrame();
        GLRenderer.enableState(net.minecraft.client.render.renderer.State.DEPTH_TEST);
        GLRenderer.setDepthFunc(net.minecraft.client.render.renderer.CompareFunc.LESS_EQUAL);
        GLRenderer.setDepthMask(true);
        GLRenderer.enableState(net.minecraft.client.render.renderer.State.BLEND);
        GLRenderer.setBlendFunc(net.minecraft.client.render.renderer.BlendFactor.SRC_ALPHA, net.minecraft.client.render.renderer.BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.disableState(net.minecraft.client.render.renderer.State.CULL_FACE);

        GLRenderer.setShader(activeShader);
        waterShader.bind();

        waterShader.uniformFloat("uInnerRadius", outerRadius);
        waterShader.uniformFloat("uOuterRadius", outerRadius);
        waterShader.uniformFloat("uMaxRadius", 0.0f);
        waterShader.uniformFloat("uSeaLevel", (float) seaLevel);
        waterShader.uniformVec2f("uPlayerPos", (float) camX, (float) camZ);

        waterShader.uniformFloat("uTime", LodManager.getInstance().getRenderTimeSeconds());
        waterShader.uniformFloat("uZoomMagnification", LodManager.getInstance().getZoomMagnification());
        waterShader.uniformInt("uBiomeWaterEnabled", LodColorResolver.isBiomeWaterEnabled(LodManager.getInstance().getCurrentWorld()) ? 1 : 0);

        float[] lightRgb = LodManager.getInstance().calculateDayNightLighting(partialTicks);
        float undergroundAlpha = LodManager.getInstance().getUndergroundVisibility();
        GLRenderer.setColor4f(lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);
        waterShader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

        if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            waterShader.uniformInt("uTerrainTexture", 0);
            waterShader.setupTextureBounds();
        }

        renderTransitionWall(camX, camY, camZ, outerRadius, (float) seaLevel - 0.125f, yBot, waterShader, lightRgb, undergroundAlpha);

        GLRenderer.disableState(net.minecraft.client.render.renderer.State.BLEND);
        GL41.glUseProgram(0);
        GLRenderer.popFrame();

        this.transitionWallRenderedThisFrame = true;
    }

    private void renderTransitionWall(double camX, double camY, double camZ, float outerRadius, float yTop, float yBot,
                                      LodWaterShader waterShader, float[] lightRgb, float undergroundAlpha) {
        ensureStaticUnitWallMesh();
        if (wallVao == 0 || wallVertexCount == 0) return;

        int wallCol = getCachedWallColor(camX, camZ);
        float wr = ((wallCol >> 16) & 0xFF) / 255.0f;
        float wg = ((wallCol >> 8) & 0xFF) / 255.0f;
        float wb = (wallCol & 0xFF) / 255.0f;

        // Static unit cylinder: y in [0..1], radius = 1.0 -> scale via model matrix & tint via uColor!
        GLRenderer.modelM4f().identity()
                .translate(0.0f, (float) (yBot - camY), 0.0f)
                .scale(outerRadius, Math.max(1.0f, yTop - yBot), outerRadius);
        GLRenderer.globalSetUniforms(waterShader);
        waterShader.uniformFloat("uSeaLevel", 1.0f);
        waterShader.uniformVec4f("uColor", lightRgb[0] * wr, lightRgb[1] * wg, lightRgb[2] * wb, undergroundAlpha);

        GL41.glBindVertexArray(wallVao);
        GL41.glDrawArrays(GL41.GL_TRIANGLES, 0, wallVertexCount);
        GL41.glBindVertexArray(0);

        // CRITICAL: GLRenderer.pushFrame()/popFrame() does NOT save/restore modelM4f()!
        // Leaving scale(outerRadius, seaLevel, outerRadius) in modelM4f() leaks into RenderGlobal.renderSky()
        // and scales the sun and moon up by ~200x! Always restore identity immediately.
        GLRenderer.modelM4f().identity();
    }

    private void putVertex(ByteBuffer buf, float x, float y, float z, int rgb, float light, byte nx, byte ny, byte nz, byte isIceFlag) {
        // Location 0: aPos (vec3 float) - 12 bytes
        buf.putFloat(x);
        buf.putFloat(y);
        buf.putFloat(z);

        // Location 1: aColor (vec4 ubyte) - 4 bytes
        int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * light));
        int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * light));
        int b = Math.min(255, (int) ((rgb & 0xFF) * light));

        buf.put((byte) r);
        buf.put((byte) g);
        buf.put((byte) b);
        buf.put((byte) 255); // Alpha

        // Location 2: aNormal (vec4 signed byte normalized) - 4 bytes (xyz normal + w isIce flag)
        buf.put(nx);
        buf.put(ny);
        buf.put(nz);
        buf.put(isIceFlag);
    }

    public void render(ICamera camera, float partialTicks, float innerRadius, float outerRadius) {
        if (camera == null) return;
        if (!DistantAdventuresConfig.getInstance().flatOceanEnabled) return;

        double camX = camera.getX(partialTicks);
        double camY = camera.getY(partialTicks);
        double camZ = camera.getZ(partialTicks);

        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        double vanillaRadius = LodManager.getInstance().getVanillaRadiusBlocks();
        int maxDist = cfg.getEffectiveHorizonBlocks(vanillaRadius);
        if (maxDist <= vanillaRadius + 16.0) return;

        double snapX = Math.floor(camX / SNAP_GRID) * SNAP_GRID;
        double snapZ = Math.floor(camZ / SNAP_GRID) * SNAP_GRID;

        // Check session, build generation & non-blocking async build
        BuiltOcean pending = takePendingUpload();
        if (pending != null) {
            try {
                if (pending.sessionId == LodManager.getInstance().getWorldSessionId()
                        && pending.generation == buildGeneration.get()) {
                    uploadGpu(pending);
                }
            } finally {
                pending.free();
            }
        }
        update(camX, camZ, innerRadius, outerRadius, maxDist);

        if (vao == 0 || vertexCount == 0) return;

        LodWaterShader waterShader = LodWaterShader.getInstance();
        Shader activeShader = (waterShader != null && waterShader.isEnabled()) ? waterShader : null;
        if (activeShader == null) return;

        int seaLevel = LodManager.getInstance().seaLevel;
        // Exact match with vanilla BTA 14/16 fluid surface height & translucent voxel water (seaLevel - 0.125f)
        float yTop = (float) seaLevel - 0.125f;
        float yBot = 0.0f;
        boolean voxelsActive = cfg.isVoxelLodActive(vanillaRadius);

        GLRenderer.pushFrame();
        GLRenderer.enableState(net.minecraft.client.render.renderer.State.DEPTH_TEST);
        GLRenderer.setDepthFunc(net.minecraft.client.render.renderer.CompareFunc.LESS_EQUAL);
        GLRenderer.setDepthMask(true);
        GLRenderer.enableState(net.minecraft.client.render.renderer.State.BLEND);
        GLRenderer.setBlendFunc(net.minecraft.client.render.renderer.BlendFactor.SRC_ALPHA, net.minecraft.client.render.renderer.BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.disableState(net.minecraft.client.render.renderer.State.CULL_FACE);

        GLRenderer.setShader(activeShader);
        waterShader.bind();

        // Pad shader outer clip by +48m so the 48m edge fade sits outside the outermost horizon terrain (Issue 18)
        float oceanMaxRadius = (float) Math.max(outerRadius + 64.0f, (double) maxDist + 48.0);
        waterShader.uniformFloat("uInnerRadius", innerRadius);
        waterShader.uniformFloat("uOuterRadius", outerRadius);
        waterShader.uniformFloat("uMaxRadius", oceanMaxRadius);
        waterShader.uniformFloat("uSeaLevel", (float) seaLevel);
        waterShader.uniformVec2f("uPlayerPos", (float) camX, (float) camZ);

        waterShader.uniformFloat("uTime", LodManager.getInstance().getRenderTimeSeconds());
        waterShader.uniformFloat("uZoomMagnification", LodManager.getInstance().getZoomMagnification());
        waterShader.uniformInt("uBiomeWaterEnabled", LodColorResolver.isBiomeWaterEnabled(LodManager.getInstance().getCurrentWorld()) ? 1 : 0);

        float[] lightRgb = LodManager.getInstance().calculateDayNightLighting(partialTicks);
        float undergroundAlpha = LodManager.getInstance().getUndergroundVisibility();
        GLRenderer.setColor4f(lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);
        waterShader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);

        if (TextureRegistry.worldAtlas != null && TextureRegistry.worldAtlas.colorTexture != null) {
            GL41.glActiveTexture(GL41.GL_TEXTURE0);
            GL41.glBindTexture(GL41.GL_TEXTURE_2D, TextureRegistry.worldAtlas.colorTexture.id());
            waterShader.uniformInt("uTerrainTexture", 0);
            waterShader.setupTextureBounds();
        }

        // 1. Draw outer transition ring vertical wall FIRST (camera-centered at exact outerRadius)
        if (!transitionWallRenderedThisFrame) {
            renderTransitionWall(camX, camY, camZ, outerRadius, yTop, yBot, waterShader, lightRgb, undergroundAlpha);
            transitionWallRenderedThisFrame = true;
            // Restore sea level & light uColor for the horizontal ocean volume mesh
            waterShader.uniformFloat("uSeaLevel", (float) seaLevel);
            waterShader.uniformVec4f("uColor", lightRgb[0], lightRgb[1], lightRgb[2], undergroundAlpha);
        }

        // 2. Draw main 3D ocean volume (horizontal water top faces, bottom faces, horizon boundary)
        // Issue 20 (Horizon-only mode quick fix): when Voxel LODs are OFF, Flat Ocean overlaps loaded vanilla chunks
        // at coplanar Y = seaLevel - 0.125f. Using strict LESS + positive polygon offset + depthMask(false) lets
        // hardware depth testing cleanly reject Flat Ocean wherever vanilla water already drew, eliminating Z-fighting!
        if (!voxelsActive) {
            GLRenderer.setDepthFunc(net.minecraft.client.render.renderer.CompareFunc.LESS);
            GLRenderer.setDepthMask(false);
            GLRenderer.enableState(net.minecraft.client.render.renderer.State.POLYGON_OFFSET_FILL);
            GLRenderer.setPolygonOffset(1.0f, 2.0f);
        }

        GLRenderer.modelM4f().identity().translate((float) -camX, (float) -camY, (float) -camZ);
        GLRenderer.globalSetUniforms(activeShader);

        GL41.glBindVertexArray(vao);
        GL41.glDrawArrays(GL41.GL_TRIANGLES, 0, vertexCount);
        GL41.glBindVertexArray(0);
        GLRenderer.modelM4f().identity();

        if (!voxelsActive) {
            GLRenderer.disableState(net.minecraft.client.render.renderer.State.POLYGON_OFFSET_FILL);
            GLRenderer.setDepthMask(true);
        }
        GLRenderer.disableState(net.minecraft.client.render.renderer.State.BLEND);
        GL41.glUseProgram(0);
        GLRenderer.popFrame();
    }

    private void uploadGpu(BuiltOcean ocean) {
        if (ocean == null || ocean.vertexCount == 0) return;

        if (vao == 0) {
            vao = GL41.glGenVertexArrays();
            vbo = GL41.glGenBuffers();
        }

        GL41.glBindVertexArray(vao);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, vbo);
        GL41.glBufferData(GL41.GL_ARRAY_BUFFER, ocean.buffer, GL41.GL_DYNAMIC_DRAW);

        int stride = 20; // 3 floats pos (12), 4 ubytes col (4), 4 bytes normal (4) = 20 bytes

        // Pos (attribute 0)
        GL41.glEnableVertexAttribArray(0);
        GL41.glVertexAttribPointer(0, 3, GL41.GL_FLOAT, false, stride, 0);

        // Color (attribute 1)
        GL41.glEnableVertexAttribArray(1);
        GL41.glVertexAttribPointer(1, 4, GL41.GL_UNSIGNED_BYTE, true, stride, 12);

        // Normal (attribute 2)
        GL41.glEnableVertexAttribArray(2);
        GL41.glVertexAttribPointer(2, 4, GL41.GL_BYTE, true, stride, 16);

        GL41.glBindVertexArray(0);
        GL41.glBindBuffer(GL41.GL_ARRAY_BUFFER, 0);

        this.vertexCount = ocean.vertexCount;
        this.uploadedMaxDistance = ocean.builtMaxDist;
        LOGGER.debug("Distant Adventures: Uploaded flat ocean plane ({} vertices, {} KB)",
                this.vertexCount, (this.vertexCount * stride) / 1024);
    }

    public int getVertexCount() {
        return vertexCount;
    }

    public void delete() {
        if (vbo != 0) {
            GL41.glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (vao != 0) {
            GL41.glDeleteVertexArrays(vao);
            vao = 0;
        }
        vertexCount = 0;

        if (wallVbo != 0) {
            GL41.glDeleteBuffers(wallVbo);
            wallVbo = 0;
        }
        if (wallVao != 0) {
            GL41.glDeleteVertexArrays(wallVao);
            wallVao = 0;
        }
        wallVertexCount = 0;
        uploadedMaxDistance = -1;
        lastWallChunkX = Integer.MIN_VALUE;
        lastWallChunkZ = Integer.MIN_VALUE;
        transitionWallRenderedThisFrame = false;
        buildGeneration.incrementAndGet();
        setPendingUpload(null);
    }

    public void invalidateAndRebuild() {
        buildGeneration.incrementAndGet();
        this.lastSnapX = Double.NaN;
        this.lastSnapZ = Double.NaN;
        this.lastMaxDistance = -1;
        this.uploadedMaxDistance = -1;
        this.lastInnerRadius = -1.0f;
        this.lastOuterRadius = -1.0f;
        this.isDirty = true;
        setPendingUpload(null);
        delete();
    }
}
