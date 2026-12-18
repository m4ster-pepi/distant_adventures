package turniplabs.distantadventures.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;

/**
 * Persistent singleton configuration for Distant Adventures, stored in
 * {@code config/distant_adventures.properties}.
 *
 * <p>Controls the 3-layer hybrid LOD distance hierarchy (full-detail voxels, subsampled voxels,
 * and stylized horizon rings / low-poly terrain), horizon animation parameters, weather-synced
 * fog behavior, isometric photo-mode visibility, and background worker thread concurrency.
 * All public distance fields are stored in blocks (16 blocks = 1 chunk) and normalized via
 * {@link #clampAndNormalizeDistances()} so inner layers can never exceed outer layers.</p>
 */
public class DistantAdventuresConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("DistantAdventures");
    private static final DistantAdventuresConfig INSTANCE = new DistantAdventuresConfig();

    public static DistantAdventuresConfig getInstance() {
        return INSTANCE;
    }

    private final File configFile = new File("config", "distant_adventures.properties");

    // Master enable
    public boolean enabled = true;
    public boolean photoModeLodsEnabled = true;

    // LOD Distance Hierarchy (in blocks)
    // Layer 1: Full Detail Surface LODs (16 to 48 chunks, default 32 chunks = 512m)
    public int fullDetailDistance = 512;

    // Layer 2: Subsampled Conventional LODs (24 to 96 chunks, default 48 chunks = 768m)
    public int conventionalLodDistance = 768;

    // Layer 3: Multiplane Cutout Horizon Rings (48 to 256 chunks, default 64 chunks = 1024m)
    public int maxRenderDistance = 1024;

    // Progressive Texture Subsampling
    public int subsamplingDistance = 160;

    // Flat Ocean Plane LOD & Transition Overlap
    public boolean flatOceanEnabled = true;
    public int oceanBlendWidth = 32;
    public int oceanOverlapBufferChunks = 2; // Default 2 chunks (32 blocks) buffer superimposing vanilla boundary

    // Stylized Horizon Style (Layer 3: Multiplane 2D Cutout Rings vs. Low-Poly Continuous Triangles)
    public static final int HORIZON_MULTIPLANE = 0;
    public static final int HORIZON_LOW_POLY   = 1;
    public int horizonStyle = HORIZON_MULTIPLANE;
    public int lowPolyDensity = 3; // 1=Lowest, 2=Low, 3=Med (Default), 4=High, 5=Ultra, 6=Extreme, 7=Insane

    // Stylized Multiplane Rings
    public int multiplaneRings = 8; // Number of horizon rings (0 = disabled, 3 to 16 active, default 8)
    public boolean multiplaneCarouselAnimation = true; // Sinking & rising carousel transition animation
    /**
     * Smooth distance-based vertical exaggeration on distant multiplane rings.
     * Range: {@code 0.0f} (OFF / pure 1:1 terrain height) to {@code 1.0f} (100% maximum boost).
     */
    public float multiplaneHeightBoost = 1.0f;
    public boolean voxelLodRiseAnimation = true; // Voxel LOD smooth rise from the sea on load / sink at boundary
    /** Enables 2D camera-facing sapling billboard tree LODs on Low-Poly &amp; Multiplane horizons. */
    public boolean billboardTreeLods = true;
    public boolean stylizedInkOutlines = true;
    public float lodBrightness = 1.0f;
    public boolean dynamicDayNightLighting = true;
    public boolean treeLodsEnabled = true;

    // Fog & Weather Sync (Issue 15) & Distant Night Auroras (Issue 23)
    public boolean weatherFogSync = true; // true: sync fog smoothly with BTA weather (Slight -> Real Render Distance); false: always Slight Fog (max range)
    public boolean distantAuroras = true; // Renders distant night-sky auroras above cold biomes across the observable LOD horizon

    // Advanced & System
    public int workerThreads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
    public boolean diskCacheEnabled = true;
    public boolean proceduralGenEnabled = true;
    public float lodCullDelaySeconds = 0.0f; // Legacy post-compile delay (0.0s: exact per-section compiled+visible atomic handoff)
    public int fogPreset = 3; // Legacy preset index (3 = Slight / Subtle Haze)
    public float fogStartDistance = 32.0f;
    public float fogDistanceRatio = 0.85f;

    // Legacy fields maintained for binary compatibility
    public int triangleLodDistance = 1024;
    public boolean atmosphericSilhouetteEnabled = true;
    public boolean waterLodsEnabled = true;
    public boolean renderTranslucentWater = true;
    public int lodDetailPreset = 0;
    public float treeLodDensity = 0.40f;

    private DistantAdventuresConfig() {
        load();
    }

    public void load() {
        if (!configFile.exists()) {
            save();
            return;
        }

        try (FileInputStream in = new FileInputStream(configFile)) {
            Properties props = new Properties();
            props.load(in);

            enabled = Boolean.parseBoolean(props.getProperty("enabled", "true"));
            photoModeLodsEnabled = Boolean.parseBoolean(props.getProperty("photoModeLodsEnabled", "true"));
            fullDetailDistance = Integer.parseInt(props.getProperty("fullDetailDistance", "512"));
            conventionalLodDistance = Integer.parseInt(props.getProperty("conventionalLodDistance", "768"));
            maxRenderDistance = Integer.parseInt(props.getProperty("maxRenderDistance", "1024"));
            subsamplingDistance = Integer.parseInt(props.getProperty("subsamplingDistance", "160"));
            flatOceanEnabled = Boolean.parseBoolean(props.getProperty("flatOceanEnabled", "true"));
            oceanBlendWidth = Integer.parseInt(props.getProperty("oceanBlendWidth", "32"));
            oceanOverlapBufferChunks = Integer.parseInt(props.getProperty("oceanOverlapBufferChunks", "2"));
            horizonStyle = Integer.parseInt(props.getProperty("horizonStyle", "0"));
            if (horizonStyle != HORIZON_LOW_POLY) horizonStyle = HORIZON_MULTIPLANE;
            lowPolyDensity = Integer.parseInt(props.getProperty("lowPolyDensity", "3"));
            if (lowPolyDensity < 1) lowPolyDensity = 1;
            if (lowPolyDensity > 7) lowPolyDensity = 7;
            multiplaneRings = Integer.parseInt(props.getProperty("multiplaneRings", "8"));
            if (multiplaneRings < 0) multiplaneRings = 0;
            if (multiplaneRings > 16) multiplaneRings = 16;
            multiplaneCarouselAnimation = Boolean.parseBoolean(props.getProperty("multiplaneCarouselAnimation", "true"));
            // Backwards-compatible migration: legacy configs stored boolean "true"/"false" before the 0..1 slider.
            String hbRaw = props.getProperty("multiplaneHeightBoost", "1.0").trim();
            if ("true".equalsIgnoreCase(hbRaw)) {
                multiplaneHeightBoost = 1.0f;
            } else if ("false".equalsIgnoreCase(hbRaw)) {
                multiplaneHeightBoost = 0.0f;
            } else {
                try {
                    multiplaneHeightBoost = Float.parseFloat(hbRaw);
                } catch (NumberFormatException ignored) {
                    multiplaneHeightBoost = 1.0f;
                }
            }
            voxelLodRiseAnimation = Boolean.parseBoolean(props.getProperty("voxelLodRiseAnimation", "true"));
            billboardTreeLods = Boolean.parseBoolean(props.getProperty("billboardTreeLods", "true"));
            stylizedInkOutlines = Boolean.parseBoolean(props.getProperty("stylizedInkOutlines", "true"));
            lodBrightness = Float.parseFloat(props.getProperty("lodBrightness", "1.0"));
            dynamicDayNightLighting = Boolean.parseBoolean(props.getProperty("dynamicDayNightLighting", "true"));
            treeLodsEnabled = Boolean.parseBoolean(props.getProperty("treeLodsEnabled", "true"));
            weatherFogSync = Boolean.parseBoolean(props.getProperty("weatherFogSync", "true"));
            distantAuroras = Boolean.parseBoolean(props.getProperty("distantAuroras", "true"));

            workerThreads = Integer.parseInt(props.getProperty("workerThreads", String.valueOf(workerThreads)));
            diskCacheEnabled = Boolean.parseBoolean(props.getProperty("diskCacheEnabled", "true"));
            proceduralGenEnabled = Boolean.parseBoolean(props.getProperty("proceduralGenEnabled", "true"));
            lodCullDelaySeconds = Float.parseFloat(props.getProperty("lodCullDelaySeconds", "0.0"));
            fogPreset = Integer.parseInt(props.getProperty("fogPreset", "3"));
            fogStartDistance = Float.parseFloat(props.getProperty("fogStartDistance", "32.0"));
            fogDistanceRatio = Float.parseFloat(props.getProperty("fogDistanceRatio", "0.85"));

            clampAndNormalizeDistances();

            triangleLodDistance = Integer.parseInt(props.getProperty("triangleLodDistance", "1024"));
            atmosphericSilhouetteEnabled = Boolean.parseBoolean(props.getProperty("atmosphericSilhouetteEnabled", "true"));
            waterLodsEnabled = Boolean.parseBoolean(props.getProperty("waterLodsEnabled", "true"));
            renderTranslucentWater = Boolean.parseBoolean(props.getProperty("renderTranslucentWater", "true"));
            lodDetailPreset = Integer.parseInt(props.getProperty("lodDetailPreset", "0"));
            treeLodDensity = Float.parseFloat(props.getProperty("treeLodDensity", "0.40"));
        } catch (Throwable t) {
            LOGGER.error("Failed to load Distant Adventures config", t);
        }
    }

    public void save() {
        try {
            File parent = configFile.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }

            Properties props = new Properties();
            props.setProperty("enabled", String.valueOf(enabled));
            props.setProperty("photoModeLodsEnabled", String.valueOf(photoModeLodsEnabled));
            props.setProperty("fullDetailDistance", String.valueOf(fullDetailDistance));
            props.setProperty("conventionalLodDistance", String.valueOf(conventionalLodDistance));
            props.setProperty("maxRenderDistance", String.valueOf(maxRenderDistance));
            props.setProperty("subsamplingDistance", String.valueOf(subsamplingDistance));
            props.setProperty("flatOceanEnabled", String.valueOf(flatOceanEnabled));
            props.setProperty("oceanBlendWidth", String.valueOf(oceanBlendWidth));
            props.setProperty("oceanOverlapBufferChunks", String.valueOf(oceanOverlapBufferChunks));
            props.setProperty("horizonStyle", String.valueOf(horizonStyle));
            props.setProperty("lowPolyDensity", String.valueOf(lowPolyDensity));
            props.setProperty("multiplaneRings", String.valueOf(multiplaneRings));
            props.setProperty("multiplaneCarouselAnimation", String.valueOf(multiplaneCarouselAnimation));
            props.setProperty("multiplaneHeightBoost", String.valueOf(multiplaneHeightBoost));
            props.setProperty("voxelLodRiseAnimation", String.valueOf(voxelLodRiseAnimation));
            props.setProperty("billboardTreeLods", String.valueOf(billboardTreeLods));
            props.setProperty("stylizedInkOutlines", String.valueOf(stylizedInkOutlines));
            props.setProperty("lodBrightness", String.valueOf(lodBrightness));
            props.setProperty("dynamicDayNightLighting", String.valueOf(dynamicDayNightLighting));
            props.setProperty("treeLodsEnabled", String.valueOf(treeLodsEnabled));
            props.setProperty("weatherFogSync", String.valueOf(weatherFogSync));
            props.setProperty("distantAuroras", String.valueOf(distantAuroras));

            props.setProperty("workerThreads", String.valueOf(workerThreads));
            props.setProperty("diskCacheEnabled", String.valueOf(diskCacheEnabled));
            props.setProperty("proceduralGenEnabled", String.valueOf(proceduralGenEnabled));
            props.setProperty("lodCullDelaySeconds", String.valueOf(lodCullDelaySeconds));
            props.setProperty("fogPreset", String.valueOf(fogPreset));
            props.setProperty("fogStartDistance", String.valueOf(fogStartDistance));
            props.setProperty("fogDistanceRatio", String.valueOf(fogDistanceRatio));

            props.setProperty("triangleLodDistance", String.valueOf(triangleLodDistance));
            props.setProperty("atmosphericSilhouetteEnabled", String.valueOf(atmosphericSilhouetteEnabled));
            props.setProperty("waterLodsEnabled", String.valueOf(waterLodsEnabled));
            props.setProperty("renderTranslucentWater", String.valueOf(renderTranslucentWater));
            props.setProperty("lodDetailPreset", String.valueOf(lodDetailPreset));
            props.setProperty("treeLodDensity", String.valueOf(treeLodDensity));

            try (FileOutputStream out = new FileOutputStream(configFile)) {
                props.store(out, "Distant Adventures Configuration");
            }
        } catch (Throwable t) {
            LOGGER.error("Failed to save Distant Adventures config", t);
        }
    }

    /**
     * Built-in LOD distance & layer presets for the Interactive Radial LOD Distance Graph UI (Issue 14).
     */
    public enum LodPreset {
        LIGHT("Light", "Low GPU / Fast", 12, 24, 64, 6, true),
        MEDIUM("Medium", "Balanced", 24, 48, 96, 8, true),
        HIGH("High Range", "Far Vista", 32, 64, 160, 12, true),
        ULTRA("Ultra 256", "Max Horizon", 48, 96, 256, 16, true),
        ONLY_VOXELS("Only Voxels", "No Multiplanes", 32, 64, 64, 0, false),
        ONLY_MULTIPLANES("Only Multiplanes", "Ultra Light", 0, 0, 128, 12, true);

        public final String label;
        public final String subtitle;
        public final int fullDetailChunks;
        public final int subsampledChunks;
        public final int horizonChunks;
        public final int multiplaneRings;
        public final boolean flatOceanEnabled;

        LodPreset(String label, String subtitle, int fullDetailChunks, int subsampledChunks,
                  int horizonChunks, int multiplaneRings, boolean flatOceanEnabled) {
            this.label = label;
            this.subtitle = subtitle;
            this.fullDetailChunks = fullDetailChunks;
            this.subsampledChunks = subsampledChunks;
            this.horizonChunks = horizonChunks;
            this.multiplaneRings = multiplaneRings;
            this.flatOceanEnabled = flatOceanEnabled;
        }
    }

    public void applyPreset(LodPreset preset) {
        if (preset == null) return;
        this.fullDetailDistance = preset.fullDetailChunks * 16;
        this.conventionalLodDistance = preset.subsampledChunks * 16;
        this.maxRenderDistance = preset.horizonChunks * 16;
        this.multiplaneRings = preset.multiplaneRings;
        this.flatOceanEnabled = preset.flatOceanEnabled;
        if (preset == LodPreset.ONLY_MULTIPLANES) {
            this.horizonStyle = HORIZON_MULTIPLANE;
        }
        clampAndNormalizeDistances();
        save();
    }

    public LodPreset detectActivePreset() {
        int fullCh = fullDetailDistance / 16;
        int convCh = conventionalLodDistance / 16;
        int horCh = maxRenderDistance / 16;
        for (LodPreset p : LodPreset.values()) {
            if (p.fullDetailChunks == fullCh
                    && p.subsampledChunks == convCh
                    && p.horizonChunks == horCh
                    && p.flatOceanEnabled == flatOceanEnabled
                    && (horizonStyle == HORIZON_LOW_POLY
                        || p.multiplaneRings == multiplaneRings
                        || (p.multiplaneRings == 0 && horCh <= convCh))) {
                return p;
            }
        }
        return null;
    }

    public void clampAndNormalizeDistances() {
        fullDetailDistance = Math.max(0, Math.min(4096, fullDetailDistance));
        conventionalLodDistance = Math.max(0, Math.min(4096, conventionalLodDistance));
        maxRenderDistance = Math.max(0, Math.min(4096, maxRenderDistance));
        if (fullDetailDistance > conventionalLodDistance) {
            fullDetailDistance = conventionalLodDistance;
        }
        if (maxRenderDistance < conventionalLodDistance) {
            maxRenderDistance = conventionalLodDistance;
        }
        multiplaneRings = Math.max(0, Math.min(16, multiplaneRings));
        if (Float.isNaN(multiplaneHeightBoost) || multiplaneHeightBoost < 0.0f) {
            multiplaneHeightBoost = 0.0f;
        } else if (multiplaneHeightBoost > 1.0f) {
            multiplaneHeightBoost = 1.0f;
        }
        lowPolyDensity = Math.max(1, Math.min(7, lowPolyDensity));
        oceanBlendWidth = Math.max(16, Math.min(96, oceanBlendWidth));
        oceanOverlapBufferChunks = Math.max(0, Math.min(4, oceanOverlapBufferChunks));
    }

    public boolean isVoxelLodActive(double vanillaRadiusBlocks) {
        return conventionalLodDistance > 0 && conventionalLodDistance > vanillaRadiusBlocks;
    }

    public boolean isMultiplaneActive(double vanillaRadiusBlocks) {
        if (horizonStyle != HORIZON_MULTIPLANE || multiplaneRings <= 0) return false;
        double innerEdge = Math.max(vanillaRadiusBlocks, (double) conventionalLodDistance);
        return maxRenderDistance > innerEdge + 16.0;
    }

    public boolean isLowPolyHorizonActive(double vanillaRadiusBlocks) {
        if (horizonStyle != HORIZON_LOW_POLY) return false;
        double innerEdge = Math.max(vanillaRadiusBlocks, (double) conventionalLodDistance);
        return maxRenderDistance > innerEdge + 16.0;
    }

    public boolean isAnyHorizonActive(double vanillaRadiusBlocks) {
        return isMultiplaneActive(vanillaRadiusBlocks) || isLowPolyHorizonActive(vanillaRadiusBlocks);
    }

    public int getEffectiveHorizonBlocks(double vanillaRadiusBlocks) {
        int farthest = (int) Math.round(vanillaRadiusBlocks);
        if (isVoxelLodActive(vanillaRadiusBlocks)) {
            farthest = Math.max(farthest, conventionalLodDistance);
        }
        if (isAnyHorizonActive(vanillaRadiusBlocks) || (flatOceanEnabled && maxRenderDistance > farthest)) {
            farthest = Math.max(farthest, maxRenderDistance);
        }
        return farthest;
    }

    public static final int[] DISTANCE_OPTIONS_CHUNKS = { 48, 64, 96, 128, 192, 256 };

    public void cycleDistance() {
        int curChunks = Math.max(48, maxRenderDistance / 16);
        int nextChunks = DISTANCE_OPTIONS_CHUNKS[0];
        for (int opt : DISTANCE_OPTIONS_CHUNKS) {
            if (opt > curChunks) {
                nextChunks = opt;
                break;
            }
        }
        maxRenderDistance = Math.max(conventionalLodDistance, nextChunks * 16);
        if (maxRenderDistance > conventionalLodDistance && multiplaneRings == 0) {
            multiplaneRings = 8;
        }
        save();
    }

    public String getFullDetailDistanceLabel() {
        if (fullDetailDistance <= 0) return "OFF";
        int chunks = fullDetailDistance / 16;
        return chunks + " Chunks (" + fullDetailDistance + "m)";
    }

    public String getConventionalDistanceLabel() {
        if (conventionalLodDistance <= 0) return "OFF";
        int chunks = conventionalLodDistance / 16;
        return chunks + " Chunks (" + conventionalLodDistance + "m)";
    }

    public String getHorizonDistanceLabel() {
        if (maxRenderDistance <= 0) return "OFF";
        int chunks = maxRenderDistance / 16;
        return chunks + " Chunks (" + maxRenderDistance + "m)";
    }

    public void cycleFog() {
        weatherFogSync = !weatherFogSync;
        save();
    }

    public String getLowPolyDensityLabel() {
        switch (lowPolyDensity) {
            case 1: return "Lowest";
            case 2: return "Low";
            case 3: return "Med";
            case 4: return "High";
            case 5: return "Ultra";
            case 6: return "Extreme";
            case 7: return "Insane";
            default: return "Med";
        }
    }

    public String getFogPresetName() {
        return weatherFogSync ? "Weather Sync" : "Always Slight (Max Range)";
    }
}
