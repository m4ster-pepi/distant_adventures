package turniplabs.distantadventures.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.options.ScreenOptions;
import net.minecraft.client.gui.options.components.OptionsComponent;
import net.minecraft.client.option.GameSettings;
import net.minecraft.client.render.Scissor;
import net.minecraft.client.render.font.FontRenderer;
import net.minecraft.client.render.renderer.BlendFactor;
import net.minecraft.client.render.renderer.DrawMode;
import net.minecraft.client.render.renderer.GLRenderer;
import net.minecraft.client.render.renderer.Shaders;
import net.minecraft.client.render.renderer.State;
import net.minecraft.client.render.tessellator.TessellatorGeneral;
import net.minecraft.client.render.texture.stitcher.IconCoordinate;
import net.minecraft.client.render.texture.stitcher.TextureRegistry;
import net.minecraft.client.render.window.CursorShape;
import net.minecraft.core.net.command.TextFormatting;
import net.minecraft.core.sound.SoundCategory;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.config.DistantAdventuresConfig.LodPreset;
import turniplabs.distantadventures.lod.LodManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Embedded Interactive Radial LOD Distance Configuration Graph Component for BTA's Video Settings.
 *
 * <p>Lives directly inside {@code OptionsPages.VIDEO} under "Distant Adventures (LOD)", rendered
 * using BTA's live resource-pack 9-slice GUI widgets ({@code button}, {@code button_highlighted},
 * {@code slider_background}) and {@link Scissor} clipping so it scrolls smoothly inside the native
 * options list.</p>
 *
 * <h3>Interactive Capabilities</h3>
 * <ul>
 *   <li>Player-centered 2D top-down radar showing the Vanilla Render Distance square alongside
 *       draggable concentric rings (Ocean Blend, Full-Detail Voxels, Subsampled Voxels, Horizon
 *       Max Distance up to 256 chunks / 4,096 blocks) with staggered grab handles.</li>
 *   <li>Shrink-to-zero layer support (e.g., shrinking Voxels to {@code 0} runs Horizon-Only mode;
 *       shrinking Horizon to match Voxels runs Voxel-Only mode).</li>
 *   <li>Horizon style switcher ({@code Multiplane} vs. {@code Low-Poly}), ring count ({@code 0..16})
 *       or Low-Poly polygon density ({@code Lowest..Insane}), Flat Ocean toggle, zoom ({@code 32..256} ch),
 *       {@code Sqrt / Lin} radial scale toggle, fine {@code +/-} sidebar controls, and 6 one-click presets
 *       ({@code Light}, {@code Medium}, {@code High}, {@code Ultra 256}, {@code Only Voxels}, {@code Multiplanes}).</li>
 * </ul>
 */
public class LodDistanceGraphComponent extends Gui implements OptionsComponent {

    private enum Layer {
        NONE,
        FULL_DETAIL,
        SUBSAMPLED,
        MULTIPLANE,
        OCEAN_BLEND
    }

    private static final int COMPONENT_HEIGHT = 198;
    private static final int[] ZOOM_STEPS = { 32, 64, 128, 256 };

    // Classic Minecraft / BTA UI palette (paired with live texture-pack GUI sprites!)
    private static final int COL_CARD_BG        = 0xCC1E1E1E;
    private static final int COL_PLOT_BG        = 0x44000000;
    private static final int COL_BORDER         = 0xFF000000;
    private static final int COL_DIVIDER_DARK   = 0xAA000000;
    private static final int COL_DIVIDER_LIGHT  = 0x26FFFFFF;
    private static final int COL_GRID_MINOR     = 0x2AFFFFFF;
    private static final int COL_GRID_MAJOR     = 0x4EFFFFFF;
    private static final int COL_AXIS           = 0x55CCCCCC;

    private static final int COL_VANILLA_FILL   = 0x2EFFFFFF;
    private static final int COL_VANILLA_EDGE   = 0xFFFFE082;

    private static final int COL_FULL_FILL      = 0x383CD070;
    private static final int COL_FULL_EDGE      = 0xFF5CE68A;

    private static final int COL_SUB_FILL       = 0x32F5A623;
    private static final int COL_SUB_EDGE       = 0xFFFFCA58;

    private static final int COL_MULTI_FILL     = 0x2A8B6BFF;
    private static final int COL_MULTI_EDGE     = 0xFFB8A1FF;
    private static final int COL_MULTI_RING     = 0x42A68DFF;

    private static final int COL_OCEAN_FILL     = 0x4626C6DA;
    private static final int COL_OCEAN_EDGE     = 0xFF4DD0E1;

    private Minecraft mc = Minecraft.getMinecraft();

    // Live texture-pack GUI sprites (re-resolved whenever TextureRegistry.reloadGeneration changes!)
    private IconCoordinate texButtonDefault = null;
    private IconCoordinate texButtonHovered = null;
    private IconCoordinate texButtonDisabled = null;
    private IconCoordinate texSliderBg = null;
    private int lastGuiAtlasGen = -1;

    private void ensureGuiTextures() {
        int gen = TextureRegistry.reloadGeneration;
        if (gen != lastGuiAtlasGen || texButtonDefault == null) {
            lastGuiAtlasGen = gen;
            try {
                texButtonDefault  = TextureRegistry.getTexture("minecraft:gui/widgets/button/button");
                texButtonHovered  = TextureRegistry.getTexture("minecraft:gui/widgets/button/button_highlighted");
                texButtonDisabled = TextureRegistry.getTexture("minecraft:gui/widgets/button/button_disabled");
                texSliderBg       = TextureRegistry.getTexture("minecraft:gui/widgets/slider/slider_background");
            } catch (Throwable ignored) {}
        }
    }

    private void drawTexturedStoneBox(int ax, int ay, int w, int h, IconCoordinate icon, float r, float g, float b) {
        if (icon != null) {
            GLRenderer.pushFrame();
            GLRenderer.enableState(State.BLEND);
            GLRenderer.setShader(Shaders.INTERFACE);
            GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
            GLRenderer.setColor4f(r, g, b, 1.0f);
            drawGuiIcon(ax, ay, w, h, icon);
            GLRenderer.setColor4f(1.0f, 1.0f, 1.0f, 1.0f);
            GLRenderer.popFrame();
        } else {
            drawRect(ax, ay, ax + w, ay + h, COL_BORDER);
            drawRect(ax + 1, ay + 1, ax + w - 1, ay + h - 1, COL_CARD_BG);
        }
    }

    // View & interaction state
    private int viewMaxChunks = 128;
    private boolean sqrtScale = true;
    private Layer draggingLayer = Layer.NONE;
    private Layer hoveredLayer = Layer.NONE;
    private Layer selectedLayer = Layer.SUBSAMPLED;
    private boolean dragWasOnlyVoxels = false;
    private boolean dragDirty = false;

    // Component-relative layout (recalculated from width each render/click)
    private int relPlotX, relPlotY, plotSize;
    private float relCenterX, relCenterY, plotRadiusPx;
    private int relSideX, relSideY, sideW, sideH;

    private static final class MiniHitbox {
        final int rx, ry, w, h;
        final Runnable onClick;

        MiniHitbox(int rx, int ry, int w, int h, Runnable onClick) {
            this.rx = rx;
            this.ry = ry;
            this.w = w;
            this.h = h;
            this.onClick = onClick;
        }

        boolean contains(int mx, int my) {
            return mx >= rx && mx < rx + w && my >= ry && my < ry + h;
        }
    }

    private final List<MiniHitbox> miniHitboxes = new ArrayList<>();

    public LodDistanceGraphComponent() {
        autoFitZoom();
    }

    @Override
    public void init(Minecraft mc) {
        if (mc != null) {
            this.mc = mc;
        }
        draggingLayer = Layer.NONE;
        dragDirty = false;
        autoFitZoom();
    }

    @Override
    public String getTooltipTranslationKey() {
        return null;
    }

    @Override
    public int getHeight() {
        return COMPONENT_HEIGHT;
    }

    @Override
    public void onKeyPress(int keyCode, char character) {
        // No text input needed
    }

    @Override
    public void onClose() {
        if (dragDirty) {
            commitLive(false);
        }
        draggingLayer = Layer.NONE;
    }

    @Override
    public boolean matchesSearchTerm(String term) {
        if (term == null || term.isEmpty()) return true;
        String t = term.toLowerCase(Locale.ROOT);
        return "lod distance graph preset full detail subsampled voxel multiplane low poly triangle density horizon ocean blend rings light medium high ultra".contains(t)
                || t.contains("lod") || t.contains("graph") || t.contains("preset")
                || t.contains("dist") || t.contains("multi") || t.contains("voxel")
                || t.contains("poly") || t.contains("tri") || t.contains("dens")
                || t.contains("ocean") || t.contains("horizon") || t.contains("ring");
    }

    // =========================================================================
    // CONFIG HELPERS & LAYOUT
    // =========================================================================

    private int getVanillaChunks() {
        int ch = 12;
        try {
            if (GameSettings.RENDER_DISTANCE != null && GameSettings.RENDER_DISTANCE.value != null) {
                ch = ((Number) GameSettings.RENDER_DISTANCE.value).intValue();
            }
        } catch (Throwable ignored) {}
        return Math.max(2, Math.min(64, ch));
    }

    private int getFullChunks() {
        return DistantAdventuresConfig.getInstance().fullDetailDistance / 16;
    }

    private int getSubChunks() {
        return DistantAdventuresConfig.getInstance().conventionalLodDistance / 16;
    }

    private int getHorizonChunks() {
        return DistantAdventuresConfig.getInstance().maxRenderDistance / 16;
    }

    private boolean isVoxelsActive() {
        int sub = getSubChunks();
        return sub > 0 && sub > getVanillaChunks();
    }

    private boolean isHorizonActive() {
        return DistantAdventuresConfig.getInstance().isAnyHorizonActive(getVanillaChunks() * 16.0);
    }

    private boolean isLowPolyMode() {
        return DistantAdventuresConfig.getInstance().horizonStyle == DistantAdventuresConfig.HORIZON_LOW_POLY;
    }

    private void autoFitZoom() {
        int peak = Math.max(getVanillaChunks() + 8, Math.max(getSubChunks(), getHorizonChunks()));
        for (int z : ZOOM_STEPS) {
            if (z >= peak) {
                viewMaxChunks = z;
                return;
            }
        }
        viewMaxChunks = 256;
    }

    private void zoomIn() {
        for (int i = ZOOM_STEPS.length - 1; i >= 0; i--) {
            if (ZOOM_STEPS[i] < viewMaxChunks) {
                viewMaxChunks = ZOOM_STEPS[i];
                playClick();
                return;
            }
        }
    }

    private void zoomOut() {
        for (int z : ZOOM_STEPS) {
            if (z > viewMaxChunks) {
                viewMaxChunks = z;
                playClick();
                return;
            }
        }
    }

    private void commitLive(boolean playSound) {
        dragDirty = false;
        LodManager.getInstance().applyDistanceConfigChange();
        if (playSound) playClick();
    }

    private void playClick() {
        try {
            Minecraft m = (this.mc != null) ? this.mc : Minecraft.getMinecraft();
            if (m != null && m.sndManager != null) {
                m.sndManager.playSound("random.click", SoundCategory.GUI_SOUNDS, 1.0f, 1.0f);
            }
        } catch (Throwable ignored) {}
    }

    private void computeLayout(int width) {
        int headerH = 16;
        int pad = 5;
        int bodyH = COMPONENT_HEIGHT - headerH - pad * 2; // 160

        this.sideW = Math.min(182, Math.max(134, (int) (width * 0.48f)));
        int availLeftW = Math.max(96, width - sideW - pad * 3);
        this.plotSize = Math.max(96, Math.min(bodyH, availLeftW));

        this.relPlotX = pad + (availLeftW - plotSize) / 2;
        this.relPlotY = headerH + pad + (bodyH - plotSize) / 2;
        this.relCenterX = relPlotX + plotSize * 0.5f;
        this.relCenterY = relPlotY + plotSize * 0.5f;
        this.plotRadiusPx = Math.max(24.0f, (plotSize * 0.5f) - 10.0f);

        this.relSideX = width - sideW - pad;
        this.relSideY = headerH + pad;
        this.sideH = bodyH;
    }

    // =========================================================================
    // COORDINATE MAPPING & HIT TESTING (COMPONENT-RELATIVE COORDS)
    // =========================================================================

    private float chunksToPx(float chunks) {
        if (chunks <= 0.0f) return 0.0f;
        float norm = chunks / (float) viewMaxChunks;
        if (sqrtScale) {
            return (float) (Math.sqrt(Math.max(0.0, norm)) * plotRadiusPx);
        }
        return norm * plotRadiusPx;
    }

    private float pxToChunks(float px) {
        if (px <= 0.0f || plotRadiusPx <= 1.0f) return 0.0f;
        float norm = px / plotRadiusPx;
        if (sqrtScale) {
            return norm * norm * (float) viewMaxChunks;
        }
        return norm * (float) viewMaxChunks;
    }

    private float getOceanOuterChunks() {
        int vanillaCh = getVanillaChunks();
        if (isVoxelsActive()) {
            return Math.max(vanillaCh + 1.0f, getSubChunks() - 4.0f);
        }
        float overlapCh = DistantAdventuresConfig.getInstance().oceanOverlapBufferChunks;
        return Math.max(vanillaCh * 0.5f + 1.0f, vanillaCh - overlapCh);
    }

    private float getOceanInnerChunks() {
        float outer = getOceanOuterChunks();
        float blendCh = Math.max(1.0f, DistantAdventuresConfig.getInstance().oceanBlendWidth / 16.0f);
        return Math.max(1.0f, outer - blendCh);
    }

    private float[] getRelHandlePos(Layer layer) {
        double angleDeg;
        float ch;
        switch (layer) {
            case FULL_DETAIL:
                angleDeg = -45.0;
                ch = getFullChunks();
                break;
            case SUBSAMPLED:
                angleDeg = -12.0;
                ch = getSubChunks();
                break;
            case MULTIPLANE:
                angleDeg = 22.0;
                ch = getHorizonChunks();
                break;
            case OCEAN_BLEND:
                angleDeg = 145.0;
                ch = getOceanInnerChunks();
                break;
            default:
                return null;
        }
        float r = chunksToPx(ch);
        double rad = Math.toRadians(angleDeg);
        return new float[]{ relCenterX + (float) (Math.cos(rad) * r), relCenterY + (float) (Math.sin(rad) * r) };
    }

    private boolean isInsidePlot(int rmx, int rmy) {
        return rmx >= relPlotX && rmx <= relPlotX + plotSize && rmy >= relPlotY && rmy <= relPlotY + plotSize;
    }

    private Layer hitTestGraph(int rmx, int rmy) {
        if (!isInsidePlot(rmx, rmy)) return Layer.NONE;
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();

        // 1. Check staggered handles first (grabbable even when rings overlap or are collapsed to 0!)
        Layer[] handleOrder = { Layer.MULTIPLANE, Layer.SUBSAMPLED, Layer.FULL_DETAIL, Layer.OCEAN_BLEND };
        Layer bestHandle = Layer.NONE;
        float bestDistSq = 9.5f * 9.5f;
        for (Layer l : handleOrder) {
            if (l == Layer.OCEAN_BLEND && (!cfg.flatOceanEnabled || (!isVoxelsActive() && !isHorizonActive()))) continue;
            float[] pos = getRelHandlePos(l);
            if (pos == null) continue;
            float dx = rmx - pos[0];
            float dy = rmy - pos[1];
            float dSq = dx * dx + dy * dy;
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                bestHandle = l;
            }
        }
        if (bestHandle != Layer.NONE) return bestHandle;

        // 2. Check circular ring outlines
        float mouseR = (float) Math.hypot(rmx - relCenterX, rmy - relCenterY);
        float bestDelta = 7.0f;
        Layer bestRing = Layer.NONE;

        if (getHorizonChunks() > 0) {
            float d = Math.abs(mouseR - chunksToPx(getHorizonChunks()));
            if (d < bestDelta) { bestDelta = d; bestRing = Layer.MULTIPLANE; }
        }
        if (getSubChunks() > 0) {
            float d = Math.abs(mouseR - chunksToPx(getSubChunks()));
            if (d < bestDelta) { bestDelta = d; bestRing = Layer.SUBSAMPLED; }
        }
        if (getFullChunks() > 0) {
            float d = Math.abs(mouseR - chunksToPx(getFullChunks()));
            if (d < bestDelta) { bestDelta = d; bestRing = Layer.FULL_DETAIL; }
        }
        if (cfg.flatOceanEnabled && (isVoxelsActive() || isHorizonActive())) {
            float d = Math.abs(mouseR - chunksToPx(getOceanInnerChunks()));
            if (d < bestDelta) { bestDelta = d; bestRing = Layer.OCEAN_BLEND; }
        }
        return bestRing;
    }

    private void updateDrag(int rmx, int rmy) {
        if (draggingLayer == Layer.NONE) return;
        float mouseR = (float) Math.hypot(rmx - relCenterX, rmy - relCenterY);

        if (mouseR >= plotRadiusPx - 2.0f && viewMaxChunks < 256) {
            for (int z : ZOOM_STEPS) {
                if (z > viewMaxChunks) {
                    viewMaxChunks = z;
                    break;
                }
            }
        }

        boolean fineStep = Keyboard.isKeyDown(Keyboard.KEY_LSHIFT) || Keyboard.isKeyDown(Keyboard.KEY_RSHIFT);
        int snap = fineStep ? 1 : 4;
        float rawCh = pxToChunks(Math.min(mouseR, plotRadiusPx * 1.05f));
        int snappedCh = Math.max(0, Math.min(256, Math.round(rawCh / (float) snap) * snap));
        int vanillaCh = getVanillaChunks();

        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int fullCh = getFullChunks();
        int subCh = getSubChunks();
        int horCh = getHorizonChunks();

        switch (draggingLayer) {
            case FULL_DETAIL: {
                if (snappedCh < Math.max(4, vanillaCh - 2)) {
                    fullCh = 0;
                } else {
                    fullCh = snappedCh;
                    if (subCh < fullCh) subCh = fullCh;
                    if (horCh < subCh) horCh = subCh;
                }
                break;
            }
            case SUBSAMPLED: {
                if (snappedCh < vanillaCh) {
                    subCh = 0;
                    fullCh = 0;
                } else {
                    subCh = snappedCh;
                    if (fullCh > subCh) fullCh = subCh;
                    if (dragWasOnlyVoxels || horCh < subCh) horCh = subCh;
                }
                break;
            }
            case MULTIPLANE: {
                boolean wasHorActive = isHorizonActive();
                int innerBound = Math.max(vanillaCh, subCh);
                if (snappedCh <= innerBound + 2) {
                    horCh = subCh;
                    if (!isLowPolyMode()) {
                        cfg.multiplaneRings = 0;
                    }
                } else {
                    horCh = snappedCh;
                    if (!isLowPolyMode() && cfg.multiplaneRings <= 0) {
                        cfg.multiplaneRings = 8;
                    }
                    // Issue 18: Auto-enable Flat Ocean when expanding Horizon from an inactive state (e.g. after Only Voxels)
                    if (!wasHorActive || dragWasOnlyVoxels) {
                        cfg.flatOceanEnabled = true;
                    }
                }
                break;
            }
            case OCEAN_BLEND: {
                float outerCh = getOceanOuterChunks();
                int blendBlocks = Math.round((outerCh - rawCh) * 16.0f / 8.0f) * 8;
                cfg.oceanBlendWidth = Math.max(16, Math.min(96, blendBlocks));
                break;
            }
            default:
                break;
        }

        cfg.fullDetailDistance = fullCh * 16;
        cfg.conventionalLodDistance = subCh * 16;
        cfg.maxRenderDistance = horCh * 16;
        cfg.clampAndNormalizeDistances();
        dragDirty = true;
    }

    // =========================================================================
    // MOUSE EVENTS (OPTIONSCOMPONENT API)
    // =========================================================================

    @Override
    public void onMouseClick(int mouseButton, int x, int y, int width, int relMouseX, int relMouseY) {
        if (mouseButton != 0) return;
        computeLayout(width);

        for (int i = 0; i < miniHitboxes.size(); i++) {
            MiniHitbox hb = miniHitboxes.get(i);
            if (hb.contains(relMouseX, relMouseY)) {
                hb.onClick.run();
                return;
            }
        }

        Layer hit = hitTestGraph(relMouseX, relMouseY);
        if (hit != Layer.NONE) {
            draggingLayer = hit;
            selectedLayer = hit;
            dragWasOnlyVoxels = !isHorizonActive() && getHorizonChunks() <= getSubChunks();
            updateDrag(relMouseX, relMouseY);
        }
    }

    @Override
    public void onMouseMove(int x, int y, int width, int relMouseX, int relMouseY) {
        if (draggingLayer != Layer.NONE) {
            computeLayout(width);
            updateDrag(relMouseX, relMouseY);
        }
    }

    @Override
    public void onMouseRelease(int mouseButton, int x, int y, int width, int relMouseX, int relMouseY) {
        if (draggingLayer != Layer.NONE) {
            draggingLayer = Layer.NONE;
            if (dragDirty) {
                commitLive(true);
            }
        }
    }

    // =========================================================================
    // RENDERING
    // =========================================================================

    @Override
    public void render(ScreenOptions screen, int x, int y, int width, int relMouseX, int relMouseY) {
        Minecraft m = (this.mc != null) ? this.mc : Minecraft.getMinecraft();
        FontRenderer font = (m != null) ? m.font : null;
        if (font == null) return;

        computeLayout(width);
        ensureGuiTextures();
        miniHitboxes.clear();

        // Safety release if mouse button released outside component bounds
        if (draggingLayer != Layer.NONE && !Mouse.isButtonDown(0)) {
            draggingLayer = Layer.NONE;
            if (dragDirty) {
                commitLive(false);
            }
        }

        boolean mouseValid = (relMouseX >= 0 && relMouseX < width && relMouseY >= 0 && relMouseY < COMPONENT_HEIGHT);
        this.hoveredLayer = (draggingLayer != Layer.NONE)
                ? draggingLayer
                : (mouseValid ? hitTestGraph(relMouseX, relMouseY) : Layer.NONE);

        // Native Minecraft dark stone panel background (matches BTA slider/container texture from active texture pack!)
        drawTexturedStoneBox(x, y, width, COMPONENT_HEIGHT, (texSliderBg != null ? texSliderBg : texButtonDisabled), 0.92f, 0.92f, 0.92f);
        drawRect(x + 2, y + 15, x + width - 2, y + 16, COL_DIVIDER_DARK);
        drawRect(x + 2, y + 16, x + width - 2, y + 17, COL_DIVIDER_LIGHT);

        // Compact Minecraft header strip
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        LodPreset activePreset = cfg.detectActivePreset();
        String presetName = (activePreset != null) ? activePreset.label : "Custom";
        int effMaxCh = cfg.getEffectiveHorizonBlocks(getVanillaChunks() * 16.0) / 16;

        drawStringShadow(font,
                TextFormatting.WHITE + "LOD Graph " + TextFormatting.LIGHT_GRAY + "| " + TextFormatting.YELLOW + presetName,
                x + 6, y + 4, 0xFFFFFFFF);
        String rangeLbl = TextFormatting.LIGHT_GRAY + "Max: " + TextFormatting.YELLOW + effMaxCh + "ch "
                + TextFormatting.LIGHT_GRAY + "(" + (effMaxCh * 16) + "m)";
        int rlw = font.stringWidth(rangeLbl);
        drawStringShadow(font, rangeLbl, x + width - rlw - 6, y + 4, 0xFFFFFFFF);

        // Render left radar plot + right presets & layer controls
        renderRadarPlot(screen, font, x, y, relMouseX, relMouseY, mouseValid);
        renderSidebar(font, x, y, relMouseX, relMouseY, mouseValid, activePreset);

        // Update cursor feedback when hovering interactive rings/buttons
        if (mouseValid && screen != null) {
            boolean overMini = false;
            for (int i = 0; i < miniHitboxes.size(); i++) {
                if (miniHitboxes.get(i).contains(relMouseX, relMouseY)) {
                    overMini = true;
                    break;
                }
            }
            if (draggingLayer != Layer.NONE) {
                screen.setDesiredCursor(CursorShape.CROSSHAIR);
            } else if (hoveredLayer != Layer.NONE || overMini) {
                screen.setDesiredCursor(CursorShape.HAND);
            }
        }
    }

    private void renderRadarPlot(ScreenOptions screen, FontRenderer font, int x, int y,
                                 int relMouseX, int relMouseY, boolean mouseValid) {
        int absPlotX = x + relPlotX;
        int absPlotY = y + relPlotY;
        float cx = x + relCenterX;
        float cy = y + relCenterY;

        // Recessed Minecraft dark stone textured radar panel (exact native BTA widget background!)
        drawTexturedStoneBox(absPlotX - 1, absPlotY - 1, plotSize + 2, plotSize + 2, texSliderBg, 0.78f, 0.78f, 0.78f);
        drawRect(absPlotX, absPlotY, absPlotX + plotSize, absPlotY + plotSize, COL_PLOT_BG);

        // Intersect radar scissor rect with ScreenOptions' active scroll viewport so we never break menu scrolling!
        int clipX0 = Math.max(0, absPlotX);
        int clipY0 = Math.max(screen.top, absPlotY);
        int clipX1 = Math.min(screen.width, absPlotX + plotSize);
        int clipY1 = Math.min(screen.bottom, absPlotY + plotSize);

        if (clipX1 > clipX0 && clipY1 > clipY0) {
            Scissor.enable(clipX0, clipY0, clipX1 - clipX0, clipY1 - clipY0);
            try {
                int vanillaCh = getVanillaChunks();
                int fullCh = getFullChunks();
                int subCh = getSubChunks();
                int horCh = getHorizonChunks();
                DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();

                // 1. Scale grid circles & cardinal axes
                int[] scaleTicks = (viewMaxChunks <= 32) ? new int[]{ 8, 16, 24, 32 }
                        : (viewMaxChunks <= 64) ? new int[]{ 16, 32, 48, 64 }
                        : (viewMaxChunks <= 128) ? new int[]{ 16, 32, 64, 96, 128 }
                        : new int[]{ 16, 32, 64, 128, 192, 256 };

                for (int tick : scaleTicks) {
                    float r = chunksToPx(tick);
                    boolean major = (tick == 64 || tick == 128 || tick == 256 || tick == viewMaxChunks);
                    drawDashedCircle(cx, cy, r, 1.0f, 44, major ? COL_GRID_MAJOR : COL_GRID_MINOR);
                }
                drawQuadLine(cx - plotRadiusPx, cy, cx + plotRadiusPx, cy, 1.0f, COL_AXIS);
                drawQuadLine(cx, cy - plotRadiusPx, cx, cy + plotRadiusPx, 1.0f, COL_AXIS);

                float rVanilla = chunksToPx(vanillaCh);
                float rFull = chunksToPx(fullCh);
                float rSub = chunksToPx(subCh);
                float rHorizon = chunksToPx(horCh);

                boolean voxelsActive = isVoxelsActive();
                boolean horizonActive = isHorizonActive();
                boolean lowPoly = isLowPolyMode();
                float multiInnerPx = voxelsActive ? rSub : rVanilla;

                // 2. Layer 3: Multiplane Horizon Rings OR Low-Poly Triangle Mesh preview
                if (horizonActive && rHorizon > multiInnerPx) {
                    boolean hl = (hoveredLayer == Layer.MULTIPLANE || selectedLayer == Layer.MULTIPLANE);
                    fillAnnulus(cx, cy, multiInnerPx, rHorizon, 84, hl ? 0x3D8B6BFF : COL_MULTI_FILL);

                    if (lowPoly) {
                        // Draw radial spokes + concentric subdivision rings scaling live with cfg.lowPolyDensity (1..7)!
                        int density = Math.max(1, Math.min(7, cfg.lowPolyDensity));
                        int spokes = 8 + density * 4;
                        for (int s = 0; s < spokes; s++) {
                            double a = (Math.PI * 2.0 * s) / spokes;
                            float cos = (float) Math.cos(a), sin = (float) Math.sin(a);
                            drawQuadLine(cx + cos * multiInnerPx, cy + sin * multiInnerPx,
                                    cx + cos * rHorizon, cy + sin * rHorizon, 0.8f, COL_MULTI_RING);
                        }
                        int subRings = 1 + density;
                        for (int k = 1; k <= subRings; k++) {
                            float t = (float) k / (float) (subRings + 1);
                            float rr = multiInnerPx + (rHorizon - multiInnerPx) * (t * 0.65f + t * t * 0.35f);
                            drawCircleOutline(cx, cy, rr, 0.8f, 32, COL_MULTI_RING);
                        }
                    } else {
                        int rings = Math.max(2, cfg.multiplaneRings);
                        double innerCh = Math.max(4.0, voxelsActive ? subCh : vanillaCh);
                        double ratio = Math.pow((double) horCh / innerCh, 1.0 / Math.max(1, rings - 1));
                        double curCh = innerCh;
                        for (int i = 0; i < rings; i++) {
                            float rr = chunksToPx((float) curCh);
                            if (rr > multiInnerPx + 2.0f && rr < rHorizon - 2.0f) {
                                drawDashedCircle(cx, cy, rr, 0.9f, 48, COL_MULTI_RING);
                            }
                            curCh *= ratio;
                        }
                    }
                    drawCircleOutline(cx, cy, rHorizon, hl ? 2.2f : 1.5f, 84, hl ? 0xFFD9CCFF : COL_MULTI_EDGE);
                }

                // 3. Layer 2: Subsampled Voxel LODs
                if (voxelsActive && rSub > 0.5f) {
                    boolean hl = (hoveredLayer == Layer.SUBSAMPLED || selectedLayer == Layer.SUBSAMPLED);
                    float subInnerPx = (fullCh > 0) ? rFull : 0.0f;
                    fillAnnulus(cx, cy, subInnerPx, rSub, 84, hl ? 0x45F5A623 : COL_SUB_FILL);
                    drawCircleOutline(cx, cy, rSub, hl ? 2.2f : 1.5f, 84, hl ? 0xFFFFE599 : COL_SUB_EDGE);
                }

                // 4. Layer 1: Full-Detail 1:1 Voxel LODs
                if (voxelsActive && fullCh > 0 && rFull > 0.5f) {
                    boolean hl = (hoveredLayer == Layer.FULL_DETAIL || selectedLayer == Layer.FULL_DETAIL);
                    fillAnnulus(cx, cy, 0.0f, rFull, 84, hl ? 0x4D3CD070 : COL_FULL_FILL);
                    drawCircleOutline(cx, cy, rFull, hl ? 2.2f : 1.5f, 84, hl ? 0xFF9EFFBE : COL_FULL_EDGE);
                }

                // 5. Ocean Transition / Blend Ring (Cyan)
                if (cfg.flatOceanEnabled && (voxelsActive || horizonActive)) {
                    float rOceanIn = chunksToPx(getOceanInnerChunks());
                    float rOceanOut = chunksToPx(getOceanOuterChunks());
                    if (rOceanOut > rOceanIn + 0.5f) {
                        boolean hl = (hoveredLayer == Layer.OCEAN_BLEND || selectedLayer == Layer.OCEAN_BLEND);
                        fillAnnulus(cx, cy, rOceanIn, rOceanOut, 72, hl ? 0x6226C6DA : COL_OCEAN_FILL);
                        drawDashedCircle(cx, cy, rOceanIn, hl ? 1.8f : 1.1f, 36, COL_OCEAN_EDGE);
                        drawCircleOutline(cx, cy, rOceanOut, hl ? 1.8f : 1.0f, 72, COL_OCEAN_EDGE);
                    }
                }

                // 6. Vanilla Render Distance SQUARE
                drawRectDouble(cx - rVanilla, cy - rVanilla, cx + rVanilla, cy + rVanilla, COL_VANILLA_FILL);
                drawQuadLine(cx - rVanilla, cy - rVanilla, cx + rVanilla, cy - rVanilla, 1.4f, COL_VANILLA_EDGE);
                drawQuadLine(cx - rVanilla, cy + rVanilla, cx + rVanilla, cy + rVanilla, 1.4f, COL_VANILLA_EDGE);
                drawQuadLine(cx - rVanilla, cy - rVanilla, cx - rVanilla, cy + rVanilla, 1.4f, COL_VANILLA_EDGE);
                drawQuadLine(cx + rVanilla, cy - rVanilla, cx + rVanilla, cy + rVanilla, 1.4f, COL_VANILLA_EDGE);

                // 7. Player dot at center
                fillAnnulus(cx, cy, 0.0f, 2.6f, 14, 0xFFFFFFFF);
                drawCircleOutline(cx, cy, 3.1f, 0.9f, 14, 0xFF00E5FF);

                // 8. Interactive staggered grab handles
                drawHandle(x, y, Layer.MULTIPLANE, COL_MULTI_EDGE);
                drawHandle(x, y, Layer.SUBSAMPLED, COL_SUB_EDGE);
                drawHandle(x, y, Layer.FULL_DETAIL, COL_FULL_EDGE);
                if (cfg.flatOceanEnabled && (voxelsActive || horizonActive)) {
                    drawHandle(x, y, Layer.OCEAN_BLEND, COL_OCEAN_EDGE);
                }

                // 9. Tick labels along bottom axis
                for (int tick : scaleTicks) {
                    float r = chunksToPx(tick);
                    if (r > 16.0f && r < plotRadiusPx + 1.0f) {
                        String lbl = String.valueOf(tick);
                        int lw = font.stringWidth(lbl);
                        drawStringShadow(font, lbl, (int) (cx - lw * 0.5f), (int) (cy + r - 8), 0xCCCCCC);
                    }
                }
            } finally {
                // ALWAYS restore ScreenOptions' exact scroll-region scissor!
                Scissor.enable(0, screen.top, screen.width, screen.bottom - screen.top);
            }
        }

        // Corner overlay micro-controls (Zoom -, Zoom +, Fit, Sqrt/Lin)
        int btnRy = relPlotY + 3;
        addAndDrawMiniButton(font, x, y, relPlotX + 3, btnRy, 13, 11, "-", false, 0xFF607D8B, this::zoomOut, relMouseX, relMouseY, mouseValid);
        addAndDrawMiniButton(font, x, y, relPlotX + 18, btnRy, 13, 11, "+", false, 0xFF607D8B, this::zoomIn, relMouseX, relMouseY, mouseValid);
        addAndDrawMiniButton(font, x, y, relPlotX + 33, btnRy, 20, 11, "Fit", false, 0xFF607D8B, () -> { autoFitZoom(); playClick(); }, relMouseX, relMouseY, mouseValid);

        String scaleLbl = sqrtScale ? "Sqrt" : "Lin";
        addAndDrawMiniButton(font, x, y, relPlotX + plotSize - 29, btnRy, 26, 11, scaleLbl, sqrtScale, COL_OCEAN_EDGE, () -> {
            sqrtScale = !sqrtScale;
            playClick();
        }, relMouseX, relMouseY, mouseValid);

        // Bottom-left view scale & live hovered/dragged layer status inside plot
        String statusText;
        if (hoveredLayer != Layer.NONE) {
            statusText = getShortLayerStatus(hoveredLayer);
        } else {
            statusText = TextFormatting.LIGHT_GRAY.toString() + viewMaxChunks + "ch view";
        }
        drawStringShadow(font, statusText, absPlotX + 3, absPlotY + plotSize - 10, 0xFFFFFFFF);
    }

    private String getShortLayerStatus(Layer layer) {
        switch (layer) {
            case FULL_DETAIL:
                return (isVoxelsActive() && getFullChunks() > 0)
                        ? (TextFormatting.LIME + "Full 1:1: " + getFullChunks() + "ch")
                        : (TextFormatting.LIME + "Full 1:1: OFF");
            case SUBSAMPLED:
                return isVoxelsActive()
                        ? (TextFormatting.ORANGE + "Voxels: " + getSubChunks() + "ch")
                        : (TextFormatting.ORANGE + "Voxels: OFF");
            case MULTIPLANE:
                String modeTag = isLowPolyMode() ? "Low-Poly" : "Horizon";
                return isHorizonActive()
                        ? (TextFormatting.MAGENTA + modeTag + ": " + getHorizonChunks() + "ch")
                        : (TextFormatting.MAGENTA + modeTag + ": OFF");
            case OCEAN_BLEND:
                return TextFormatting.CYAN + "Blend: " + DistantAdventuresConfig.getInstance().oceanBlendWidth + "m";
            default:
                return "";
        }
    }

    private void drawHandle(int baseX, int baseY, Layer layer, int edgeCol) {
        float[] pos = getRelHandlePos(layer);
        if (pos == null) return;
        boolean active = (hoveredLayer == layer || draggingLayer == layer || selectedLayer == layer);
        float r = active ? 4.2f : 3.1f;
        fillAnnulus(baseX + pos[0], baseY + pos[1], 0.0f, r, 14, active ? 0xFFFFFFFF : edgeCol);
        drawCircleOutline(baseX + pos[0], baseY + pos[1], r + 0.7f, 1.1f, 14, active ? edgeCol : 0xFF09101C);
    }

    private void renderSidebar(FontRenderer font, int x, int y, int relMouseX, int relMouseY,
                               boolean mouseValid, LodPreset activePreset) {
        int rx = relSideX;
        int ry = relSideY;
        int w = sideW;

        // 1. 6 Presets (2 columns x 3 rows)
        LodPreset[] presets = LodPreset.values();
        String[] shortNames = { "Light", "Medium", "High", "Ultra 256", "Only Voxels", "Multiplanes" };
        int colGap = 3;
        int pw = (w - colGap) / 2;
        int ph = 13;
        int pGap = 2;

        for (int i = 0; i < presets.length; i++) {
            final LodPreset p = presets[i];
            int px = rx + (i % 2) * (pw + colGap);
            int py = ry + (i / 2) * (ph + pGap);
            boolean isCurrent = (activePreset == p);
            String lbl = (i < shortNames.length) ? shortNames[i] : p.label;
            addAndDrawMiniButton(font, x, y, px, py, pw, ph, lbl, isCurrent, COL_FULL_EDGE, () -> {
                DistantAdventuresConfig.getInstance().applyPreset(p);
                autoFitZoom();
                commitLive(true);
            }, relMouseX, relMouseY, mouseValid);
        }
        ry += 3 * (ph + pGap) + 3;

        // Divider (classic Minecraft etched groove)
        drawRect(x + rx, y + ry, x + rx + w, y + ry + 1, COL_DIVIDER_DARK);
        drawRect(x + rx, y + ry + 1, x + rx + w, y + ry + 2, COL_DIVIDER_LIGHT);
        ry += 4;

        // 2. Vanilla readout (live from BTA GameSettings)
        int vanCh = getVanillaChunks();
        drawSwatch(x + rx, y + ry + 2, COL_VANILLA_EDGE, true);
        drawStringShadow(font, "Vanilla", x + rx + 9, y + ry + 1, 0xFFE082);
        String vanVal = vanCh + "ch (" + (vanCh * 16) + "m)";
        drawStringShadow(font, vanVal, x + rx + w - font.stringWidth(vanVal), y + ry + 1, 0xFFE082);
        ry += 12;

        // 3. Layer rows with compact [-] [+] steppers
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int rowStep = 14;
        int miniH = 12;

        ry = drawLayerRow(font, x, y, rx, ry, w, rowStep, miniH, Layer.FULL_DETAIL, COL_FULL_EDGE, "Full 1:1",
                (isVoxelsActive() && getFullChunks() > 0) ? (getFullChunks() + "ch") : "OFF",
                () -> stepFullDetail(-4), () -> stepFullDetail(4), relMouseX, relMouseY, mouseValid);

        ry = drawLayerRow(font, x, y, rx, ry, w, rowStep, miniH, Layer.SUBSAMPLED, COL_SUB_EDGE, "Voxels",
                isVoxelsActive() ? (getSubChunks() + "ch") : "OFF",
                () -> stepSubsampled(-4), () -> stepSubsampled(4), relMouseX, relMouseY, mouseValid);

        ry = drawLayerRow(font, x, y, rx, ry, w, rowStep, miniH, Layer.MULTIPLANE, COL_MULTI_EDGE, "Horizon",
                isHorizonActive() ? (getHorizonChunks() + "ch") : "OFF",
                () -> stepHorizon(-8), () -> stepHorizon(8), relMouseX, relMouseY, mouseValid);

        // Horizon Style Toggle: Multiplanes vs Low-Poly Triangles!
        boolean lowPoly = isLowPolyMode();
        drawSwatch(x + rx, y + ry + 3, COL_MULTI_EDGE, lowPoly);
        drawStringShadow(font, "Style", x + rx + 9, y + ry + 2, 0xE0E0E0);
        addAndDrawMiniButton(font, x, y, rx + w - 58, ry, 58, miniH, lowPoly ? "Low-Poly" : "Multiplane",
                true, COL_MULTI_EDGE, () -> {
                    boolean wasHorActive = isHorizonActive();
                    cfg.horizonStyle = lowPoly ? DistantAdventuresConfig.HORIZON_MULTIPLANE : DistantAdventuresConfig.HORIZON_LOW_POLY;
                    if (cfg.horizonStyle == DistantAdventuresConfig.HORIZON_MULTIPLANE && cfg.multiplaneRings <= 0
                            && getHorizonChunks() > Math.max(getVanillaChunks(), getSubChunks()) + 1) {
                        cfg.multiplaneRings = 8;
                    }
                    if (!wasHorActive && isHorizonActive()) {
                        cfg.flatOceanEnabled = true;
                    }
                    commitLive(true);
                }, relMouseX, relMouseY, mouseValid);
        ry += rowStep;

        if (!lowPoly) {
            ry = drawSimpleRow(font, x, y, rx, ry, w, rowStep, miniH, COL_MULTI_RING, "Rings",
                    isHorizonActive() ? String.valueOf(cfg.multiplaneRings) : "OFF",
                    () -> stepRings(-1), () -> stepRings(1), relMouseX, relMouseY, mouseValid);
        } else {
            ry = drawSimpleRow(font, x, y, rx, ry, w, rowStep, miniH, COL_MULTI_RING, "Density",
                    isHorizonActive() ? cfg.getLowPolyDensityLabel() : "OFF",
                    () -> stepDensity(-1), () -> stepDensity(1), relMouseX, relMouseY, mouseValid);
        }

        // Flat Ocean ON/OFF + Blend width
        drawSwatch(x + rx, y + ry + 3, COL_OCEAN_EDGE, false);
        drawStringShadow(font, "Flat Ocean", x + rx + 9, y + ry + 2, 0xE0E0E0);
        addAndDrawMiniButton(font, x, y, rx + w - 34, ry, 34, miniH, cfg.flatOceanEnabled ? "ON" : "OFF",
                cfg.flatOceanEnabled, COL_OCEAN_EDGE, () -> {
                    cfg.flatOceanEnabled = !cfg.flatOceanEnabled;
                    commitLive(true);
                }, relMouseX, relMouseY, mouseValid);
        ry += rowStep;

        drawSimpleRow(font, x, y, rx, ry, w, rowStep, miniH, COL_OCEAN_EDGE, "Blend",
                cfg.flatOceanEnabled ? (cfg.oceanBlendWidth + "m") : "OFF",
                () -> {
                    cfg.oceanBlendWidth = Math.max(16, cfg.oceanBlendWidth - 8);
                    commitLive(true);
                },
                () -> {
                    cfg.oceanBlendWidth = Math.min(96, cfg.oceanBlendWidth + 8);
                    commitLive(true);
                }, relMouseX, relMouseY, mouseValid);
    }

    private int drawLayerRow(FontRenderer font, int x, int y, int rx, int ry, int w, int rowStep, int miniH,
                             Layer layer, int color, String name, String valText,
                             Runnable onDec, Runnable onInc, int relMouseX, int relMouseY, boolean mouseValid) {
        boolean sel = (selectedLayer == layer || hoveredLayer == layer);
        if (sel) {
            drawRect(x + rx - 2, y + ry - 1, x + rx + w + 2, y + ry + miniH + 1, 0x24FFFFFF);
        }
        miniHitboxes.add(new MiniHitbox(rx - 2, ry - 1, w - 30, miniH + 2, () -> {
            selectedLayer = layer;
            playClick();
        }));

        drawSwatch(x + rx, y + ry + (miniH - 6) / 2, color, false);
        drawStringShadow(font, name, x + rx + 9, y + ry + (miniH - 8) / 2, sel ? 0xFFFFA0 : 0xE0E0E0);

        int valColor = "OFF".equals(valText) ? 0xFF999999 : (sel ? 0xFFFFFFA0 : 0xFFFFFFFF);
        int vw = font.stringWidth(valText);
        drawStringShadow(font, valText, x + rx + w - 31 - vw, y + ry + (miniH - 8) / 2, valColor);

        addAndDrawMiniButton(font, x, y, rx + w - 28, ry, 13, miniH, "-", false, color, onDec, relMouseX, relMouseY, mouseValid);
        addAndDrawMiniButton(font, x, y, rx + w - 13, ry, 13, miniH, "+", false, color, onInc, relMouseX, relMouseY, mouseValid);
        return ry + rowStep;
    }

    private int drawSimpleRow(FontRenderer font, int x, int y, int rx, int ry, int w, int rowStep, int miniH,
                              int color, String name, String valText,
                              Runnable onDec, Runnable onInc, int relMouseX, int relMouseY, boolean mouseValid) {
        drawSwatch(x + rx, y + ry + (miniH - 6) / 2, color, false);
        drawStringShadow(font, name, x + rx + 9, y + ry + (miniH - 8) / 2, 0xE0E0E0);

        int valColor = "OFF".equals(valText) ? 0xFF999999 : 0xFFFFFFFF;
        int vw = font.stringWidth(valText);
        drawStringShadow(font, valText, x + rx + w - 31 - vw, y + ry + (miniH - 8) / 2, valColor);

        addAndDrawMiniButton(font, x, y, rx + w - 28, ry, 13, miniH, "-", false, color, onDec, relMouseX, relMouseY, mouseValid);
        addAndDrawMiniButton(font, x, y, rx + w - 13, ry, 13, miniH, "+", false, color, onInc, relMouseX, relMouseY, mouseValid);
        return ry + rowStep;
    }

    private void stepFullDetail(int delta) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int van = getVanillaChunks();
        int fullCh = getFullChunks();
        int subCh = getSubChunks();
        int horCh = getHorizonChunks();

        if (delta > 0 && fullCh == 0) {
            fullCh = Math.min(256, Math.max(van + 4, 12));
        } else {
            fullCh = Math.max(0, Math.min(256, fullCh + delta));
            if (fullCh > 0 && fullCh < van) {
                fullCh = (delta < 0) ? 0 : van;
            }
        }
        if (subCh < fullCh) subCh = fullCh;
        if (horCh < subCh) horCh = subCh;

        cfg.fullDetailDistance = fullCh * 16;
        cfg.conventionalLodDistance = subCh * 16;
        cfg.maxRenderDistance = horCh * 16;
        if (fullCh > viewMaxChunks) autoFitZoom();
        selectedLayer = Layer.FULL_DETAIL;
        commitLive(true);
    }

    private void stepSubsampled(int delta) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int van = getVanillaChunks();
        int fullCh = getFullChunks();
        int subCh = getSubChunks();
        int horCh = getHorizonChunks();
        boolean wasOnlyVoxels = !isHorizonActive() && horCh <= subCh;

        if (delta > 0 && !isVoxelsActive()) {
            subCh = Math.min(256, Math.max(van + 8, 24));
        } else {
            int next = Math.max(0, Math.min(256, subCh + delta));
            if (next < van) {
                subCh = 0;
                fullCh = 0;
            } else {
                subCh = next;
            }
        }
        if (fullCh > subCh) fullCh = subCh;
        if (wasOnlyVoxels || horCh < subCh) horCh = subCh;

        cfg.fullDetailDistance = fullCh * 16;
        cfg.conventionalLodDistance = subCh * 16;
        cfg.maxRenderDistance = horCh * 16;
        if (subCh > viewMaxChunks) autoFitZoom();
        selectedLayer = Layer.SUBSAMPLED;
        commitLive(true);
    }

    private void stepHorizon(int delta) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        int inner = Math.max(getVanillaChunks(), getSubChunks());
        int subCh = getSubChunks();
        int horCh = getHorizonChunks();

        if (delta > 0 && !isHorizonActive()) {
            horCh = Math.min(256, inner + 32);
            if (!isLowPolyMode() && cfg.multiplaneRings < 3) cfg.multiplaneRings = 8;
            cfg.flatOceanEnabled = true;
        } else {
            int next = Math.max(0, Math.min(256, horCh + delta));
            if (next <= inner + 2) {
                horCh = subCh;
                if (!isLowPolyMode()) cfg.multiplaneRings = 0;
            } else {
                horCh = next;
                if (!isLowPolyMode() && cfg.multiplaneRings < 3) cfg.multiplaneRings = 8;
            }
        }

        cfg.maxRenderDistance = horCh * 16;
        if (horCh > viewMaxChunks) autoFitZoom();
        selectedLayer = Layer.MULTIPLANE;
        commitLive(true);
    }

    private void stepRings(int delta) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (delta > 0) {
            if (!isHorizonActive()) {
                int inner = Math.max(getVanillaChunks(), getSubChunks());
                cfg.maxRenderDistance = Math.min(256, Math.max(getHorizonChunks(), inner + 32)) * 16;
                cfg.multiplaneRings = 6;
                cfg.flatOceanEnabled = true;
            } else {
                cfg.multiplaneRings = Math.min(16, Math.max(3, cfg.multiplaneRings + delta));
            }
        } else {
            if (cfg.multiplaneRings <= 3) {
                cfg.multiplaneRings = 0;
                cfg.maxRenderDistance = cfg.conventionalLodDistance;
            } else {
                cfg.multiplaneRings = cfg.multiplaneRings + delta;
            }
        }
        commitLive(true);
    }

    private void stepDensity(int delta) {
        DistantAdventuresConfig cfg = DistantAdventuresConfig.getInstance();
        if (!isHorizonActive() && delta > 0) {
            int inner = Math.max(getVanillaChunks(), getSubChunks());
            cfg.maxRenderDistance = Math.min(256, Math.max(getHorizonChunks(), inner + 32)) * 16;
            cfg.lowPolyDensity = 3;
            cfg.flatOceanEnabled = true;
        } else {
            cfg.lowPolyDensity = Math.max(1, Math.min(7, cfg.lowPolyDensity + delta));
        }
        commitLive(true);
    }

    private void drawSwatch(int absX, int absY, int argb, boolean square) {
        drawRect(absX - 1, absY - 1, absX + 7, absY + 7, 0xFF000000);
        drawRect(absX, absY, absX + 6, absY + 6, argb);
        if (!square) {
            drawRect(absX + 1, absY + 1, absX + 5, absY + 5, (argb & 0x00FFFFFF) | 0x99000000);
        }
    }

    private void addAndDrawMiniButton(FontRenderer font, int baseX, int baseY, int rx, int ry, int w, int h,
                                      String label, boolean active, int accent, Runnable onClick,
                                      int relMouseX, int relMouseY, boolean mouseValid) {
        MiniHitbox hb = new MiniHitbox(rx, ry, w, h, onClick);
        miniHitboxes.add(hb);
        boolean hover = mouseValid && hb.contains(relMouseX, relMouseY);

        int ax = baseX + rx;
        int ay = baseY + ry;

        // Native BTA / Minecraft 9-slice stone button textures (automatically respects active texture packs!)
        IconCoordinate btnIcon = hover ? texButtonHovered : texButtonDefault;
        if (btnIcon != null) {
            float tr = 1.0f, tg = 1.0f, tb = 1.0f;
            if (active && !hover) {
                // Subtle Minecraft-style emerald/gold stone tint on selected presets & ON buttons
                tr = 0.84f; tg = 1.0f; tb = 0.84f;
            }
            drawTexturedStoneBox(ax, ay, w, h, btnIcon, tr, tg, tb);
        } else {
            int bg = hover ? 0xFF6B6B6B : (active ? 0xFF556B55 : 0xFF4A4A4A);
            drawRect(ax, ay, ax + w, ay + h, 0xFF000000);
            drawRect(ax + 1, ay + 1, ax + w - 1, ay + h - 1, bg);
            drawRect(ax + 1, ay + 1, ax + w - 1, ay + 2, 0x44FFFFFF);
            drawRect(ax + 1, ay + h - 2, ax + w - 1, ay + h - 1, 0x44000000);
        }

        // Exact BTA ButtonElement text colors: hover/active = Minecraft yellow (0xFFFFA0), idle = 0xE0E0E0
        int textColor = hover ? 0xFFFFFFA0 : (active ? 0xFFFFFFA0 : 0xFFE0E0E0);
        int lw = font.stringWidth(label);
        drawStringShadow(font, label, ax + (w - lw) / 2, ay + (h - 8) / 2, textColor);
    }

    // =========================================================================
    // OPENGL 4.1 CORE 2D VECTOR PRIMITIVES
    // =========================================================================

    private void fillAnnulus(float cx, float cy, float rInner, float rOuter, int segments, int argb) {
        if (rOuter <= rInner + 0.05f || segments < 6) return;
        TessellatorGeneral tess = GLRenderer.getTessellator();
        GLRenderer.pushFrame();
        GLRenderer.enableState(State.BLEND);
        GLRenderer.disableState(State.CULL_FACE);
        GLRenderer.setShader(Shaders.COLOR);
        GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.setColor1i(argb);

        tess.startDrawing(DrawMode.TRIANGLE_STRIP);
        double step = (Math.PI * 2.0) / segments;
        for (int i = 0; i <= segments; i++) {
            double a = i * step;
            double cos = Math.cos(a);
            double sin = Math.sin(a);
            tess.addVertex(cx + cos * rOuter, cy + sin * rOuter, this.zLevel);
            tess.addVertex(cx + cos * rInner, cy + sin * rInner, this.zLevel);
        }
        tess.draw();
        GLRenderer.popFrame();
    }

    private void drawCircleOutline(float cx, float cy, float radius, float thickness, int segments, int argb) {
        float half = thickness * 0.5f;
        fillAnnulus(cx, cy, Math.max(0.0f, radius - half), radius + half, segments, argb);
    }

    private void drawDashedCircle(float cx, float cy, float radius, float thickness, int dashes, int argb) {
        if (radius <= 1.0f || dashes < 4) return;
        float half = thickness * 0.5f;
        float rIn = Math.max(0.0f, radius - half);
        float rOut = radius + half;

        TessellatorGeneral tess = GLRenderer.getTessellator();
        GLRenderer.pushFrame();
        GLRenderer.enableState(State.BLEND);
        GLRenderer.disableState(State.CULL_FACE);
        GLRenderer.setShader(Shaders.COLOR);
        GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.setColor1i(argb);

        tess.startDrawing(DrawMode.TRIANGLES);
        double dashPeriod = (Math.PI * 2.0) / dashes;
        double dashSpan = dashPeriod * 0.55;
        for (int i = 0; i < dashes; i++) {
            double a0 = i * dashPeriod;
            double a1 = a0 + dashSpan;
            double c0 = Math.cos(a0), s0 = Math.sin(a0);
            double c1 = Math.cos(a1), s1 = Math.sin(a1);

            double ox0 = cx + c0 * rOut, oy0 = cy + s0 * rOut;
            double ix0 = cx + c0 * rIn,  iy0 = cy + s0 * rIn;
            double ox1 = cx + c1 * rOut, oy1 = cy + s1 * rOut;
            double ix1 = cx + c1 * rIn,  iy1 = cy + s1 * rIn;

            tess.addVertex(ox0, oy0, this.zLevel);
            tess.addVertex(ix0, iy0, this.zLevel);
            tess.addVertex(ox1, oy1, this.zLevel);

            tess.addVertex(ox1, oy1, this.zLevel);
            tess.addVertex(ix0, iy0, this.zLevel);
            tess.addVertex(ix1, iy1, this.zLevel);
        }
        tess.draw();
        GLRenderer.popFrame();
    }

    private void drawQuadLine(float x0, float y0, float x1, float y1, float thickness, int argb) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.hypot(dx, dy);
        if (len < 0.01f) return;
        float nx = (-dy / len) * (thickness * 0.5f);
        float ny = (dx / len) * (thickness * 0.5f);

        TessellatorGeneral tess = GLRenderer.getTessellator();
        GLRenderer.pushFrame();
        GLRenderer.enableState(State.BLEND);
        GLRenderer.disableState(State.CULL_FACE);
        GLRenderer.setShader(Shaders.COLOR);
        GLRenderer.setBlendFunc(BlendFactor.SRC_ALPHA, BlendFactor.ONE_MINUS_SRC_ALPHA);
        GLRenderer.setColor1i(argb);

        tess.startDrawingQuads();
        tess.addVertex(x0 + nx, y0 + ny, this.zLevel);
        tess.addVertex(x1 + nx, y1 + ny, this.zLevel);
        tess.addVertex(x1 - nx, y1 - ny, this.zLevel);
        tess.addVertex(x0 - nx, y0 - ny, this.zLevel);
        tess.draw();
        GLRenderer.popFrame();
    }
}
