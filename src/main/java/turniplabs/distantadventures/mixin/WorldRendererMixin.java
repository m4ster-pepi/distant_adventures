package turniplabs.distantadventures.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.render.FogManager;
import net.minecraft.client.render.RenderGlobal;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.renderer.CompareFunc;
import net.minecraft.client.render.renderer.GLRenderer;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.stylized.FlatOceanLodRenderer;

/**
 * Primary rendering integration hook into BTA's {@link WorldRenderer}.
 *
 * <p>Coordinates four distinct phases each frame:</p>
 * <ol>
 *   <li><b>Frame start:</b> Resets per-frame LOD and ocean transition wall flags.</li>
 *   <li><b>Pre-sky ocean occlusion:</b> Draws the opaque ocean transition wall inside an
 *       isolated {@code GLRenderer.pushFrame()/popFrame()} block before {@code renderSky},
 *       then maps the sky/sun/moon/stars to depth {@code [1.0, 1.0]} so celestial bodies
 *       never bleed beneath the horizon waterline.</li>
 *   <li><b>Solid &amp; translucent LOD passes:</b> Injects {@link LodManager#renderSolid}
 *       immediately after vanilla solid terrain and {@link LodManager#renderWater} immediately
 *       after vanilla translucent terrain.</li>
 *   <li><b>Projection clip extension &amp; zoom tracking:</b> Extends perspective {@code zFar}
 *       (and orthographic clip planes in Isometric Photo Mode) to the active LOD horizon while
 *       measuring BTA's {@code C}-key optical zoom magnification (inspired by Distant Horizons'
 *       zoom-aware detail scaling).</li>
 * </ol>
 */
@Mixin(value = WorldRenderer.class, remap = false)
public abstract class WorldRendererMixin {
    @Shadow
    public Minecraft mc;

    @Shadow
    public FogManager fogManager;

    @Shadow
    public float farPlaneDistance;

    @Shadow
    public boolean zooming;

    private float lastUnzoomedFovRad = (float) Math.toRadians(70.0);

    @Inject(
            method = "renderWorld",
            at = @At("HEAD")
    )
    private void distantAdventures$onRenderWorldStart(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        LodManager.getInstance().beginFrame();
        FlatOceanLodRenderer.getInstance().resetFrame();
    }

    @Redirect(
            method = "renderWorld",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/RenderGlobal;renderSky(F)V"
            )
    )
    private void distantAdventures$renderSkyAfterOceanWall(RenderGlobal renderGlobal, float partialTicks) {
        if (this.mc != null && this.mc.activeCamera != null) {
            // CRITICAL: Isolate the pre-sky ocean transition wall inside pushFrame()/popFrame()!
            // RenderGlobal.renderSky() expects the parent FogState to remain DISABLED when drawing sun.png
            // and moon.png (which use additive blending over black borders). Mutating FogState outside pushFrame()
            // applies linear fog to the black borders of the 60x60 sun and 40x40 moon quads, turning them into
            // giant solid white squares! Also reset modelM4f() since pushFrame() does not save matrices.
            GLRenderer.pushFrame();
            try {
                if (this.fogManager != null) {
                    this.fogManager.setupFog(0, this.farPlaneDistance, partialTicks, GLRenderer.getFogState());
                }
                LodManager.getInstance().renderOceanTransitionWall(this.mc.activeCamera, partialTicks);
            } finally {
                GLRenderer.modelM4f().identity();
                GLRenderer.popFrame();
            }
        }

        // Celestial Layer Render Order:
        // Render sky, sun, moon, and stars layers AFTER the inner ocean LOD vertical wall.
        // Map depth range to [1.0, 1.0] and compare with LESS_EQUAL so celestial bodies
        // pass in open sky (where depth is 1.0) but are occluded by the opaque ocean wall
        // (which has written depth < 1.0) beneath the water line/horizon.
        GL11.glDepthRange(1.0, 1.0);
        CompareFunc prevDepthFunc = GLRenderer.getDepthFunc();
        GLRenderer.setDepthFunc(CompareFunc.LESS_EQUAL);
        try {
            renderGlobal.renderSky(partialTicks);
        } finally {
            GLRenderer.setDepthFunc(prevDepthFunc);
            GL11.glDepthRange(0.0, 1.0);
        }
    }

    @Inject(
            method = "renderWorld",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/RenderGlobal;renderAurora(Lnet/minecraft/client/render/camera/ICamera;F)V",
                    shift = At.Shift.AFTER
            )
    )
    private void distantAdventures$renderDistantAuroras(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        if (this.mc != null && this.mc.activeCamera != null) {
            LodManager.getInstance().renderDistantAuroras(this.mc.activeCamera, partialTicks);
        }
    }

    @Inject(
            method = "renderWorld",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/terrain/TerrainRenderer;renderSolidTerrain(F)V",
                    shift = At.Shift.AFTER
            )
    )
    private void distantAdventures$renderSolidLods(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        if (this.mc != null && this.mc.activeCamera != null) {
            LodManager.getInstance().renderSolid(this.mc.activeCamera, partialTicks);
        }
    }

    @Inject(
            method = "renderWorld",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/render/terrain/TerrainRenderer;renderTranslucentTerrain(F)V",
                    shift = At.Shift.AFTER
            )
    )
    private void distantAdventures$renderWaterLods(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        if (this.mc != null && this.mc.activeCamera != null) {
            LodManager.getInstance().renderWater(this.mc.activeCamera, partialTicks);
        }
    }

    /**
     * Extends perspective zFar to the LOD horizon while preserving Zoom ('C').
     */
    @Redirect(
            method = "getProjectionMatrix",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/joml/Matrix4f;perspective(FFFF)Lorg/joml/Matrix4f;"
            )
    )
    private Matrix4f distantAdventures$extendPerspectiveFarPlane(Matrix4f matrix, float fovRad, float aspect, float zNear, float zFar) {
        if (this.zooming) {
            float baseFov = (lastUnzoomedFovRad > 0.0f) ? lastUnzoomedFovRad : (float) Math.toRadians(70.0);
            float zoomMag = (float) (Math.tan(baseFov * 0.5) / Math.tan(Math.max(0.01, fovRad) * 0.5));
            LodManager.getInstance().setZoomMagnification(Math.max(1.0f, zoomMag));
        } else {
            lastUnzoomedFovRad = fovRad;
            LodManager.getInstance().setZoomMagnification(1.0f);
        }

        if (LodManager.getInstance().isActiveForRendering()) {
            float maxDist = LodManager.getInstance().getFarClipPlane();
            if (zFar < maxDist) {
                zFar = maxDist;
            }
        }
        return matrix.perspective(fovRad, aspect, zNear, zFar);
    }

    /**
     * Extends Isometric Photo Mode orthographic zNear/zFar clip planes to cover the full LOD horizon
     * when Photo Mode LODs are enabled, while preserving crisp 24-bit linear orthographic depth precision.
     */
    @Redirect(
            method = "getProjectionMatrix",
            at = @At(
                    value = "INVOKE",
                    target = "Lorg/joml/Matrix4f;ortho(FFFFFF)Lorg/joml/Matrix4f;"
            )
    )
    private Matrix4f distantAdventures$extendPhotoModeOrthoPlanes(Matrix4f matrix, float left, float right, float bottom, float top, float zNear, float zFar) {
        if (LodManager.getInstance().isActiveForRendering()) {
            float lodClip = LodManager.getInstance().getLodRenderDistanceBlocks() * 2.0f + 512.0f;
            float clip = Math.max(Math.abs(zFar), lodClip);
            zNear = -clip;
            zFar = clip;
            LodManager.getInstance().setZoomMagnification(1.0f);
        }
        return matrix.ortho(left, right, bottom, top, zNear, zFar);
    }
}
