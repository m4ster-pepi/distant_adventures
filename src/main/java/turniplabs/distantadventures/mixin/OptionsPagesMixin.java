package turniplabs.distantadventures.mixin;

import net.minecraft.client.gui.options.components.BooleanToggleComponent;
import net.minecraft.client.gui.options.components.FloatSliderComponent;
import net.minecraft.client.gui.options.components.OptionsCategory;
import net.minecraft.client.gui.options.data.OptionsPage;
import net.minecraft.client.gui.options.data.OptionsPages;
import net.minecraft.core.item.ItemStack;
import net.minecraft.core.item.Items;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import turniplabs.distantadventures.config.DistantAdventuresConfig;
import turniplabs.distantadventures.gui.ActionButtonComponent;
import turniplabs.distantadventures.gui.LodDistanceGraphComponent;
import turniplabs.distantadventures.lod.LodManager;
import turniplabs.distantadventures.lod.stylized.LowPolyTriangleLodRenderer;
import turniplabs.distantadventures.lod.stylized.MultiplaneLodRenderer;

/**
 * Registers a dedicated top-level "Distant Adventures" {@link OptionsPage} (with the Compass icon)
 * alongside BTA's native General, Player, Audio, Video, and Controls pages (Issue 24).
 *
 * <p>Organizes the master enable toggle, interactive radial LOD distance graph
 * ({@link LodDistanceGraphComponent}), atmosphere/aurora toggles, horizon style and animation
 * controls, and the cache recalculation button into clean native categories.</p>
 */
@Mixin(value = OptionsPages.class, remap = false)
public class OptionsPagesMixin {

    @Inject(method = "init", at = @At("TAIL"))
    private static void distantadventures_addOptions(CallbackInfo ci) {
        OptionsPage page = new OptionsPage(
                "gui.options.page.distant_adventures.title",
                new ItemStack(Items.TOOL_COMPASS)
        );

        // 1. Core & LOD Distances
        OptionsCategory coreCategory = new OptionsCategory("gui.options.page.distant_adventures.category.core");
        coreCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.enabled",
                true,
                () -> DistantAdventuresConfig.getInstance().enabled,
                val -> {
                    DistantAdventuresConfig.getInstance().enabled = val;
                    DistantAdventuresConfig.getInstance().save();
                    LodManager.getInstance().markAllRegionsDirty();
                }
        ));
        coreCategory.withComponent(new LodDistanceGraphComponent());
        page.withComponent(coreCategory);

        // 2. Atmosphere & Sky
        OptionsCategory atmosphereCategory = new OptionsCategory("gui.options.page.distant_adventures.category.atmosphere");
        atmosphereCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.weather_fog_sync",
                true,
                () -> DistantAdventuresConfig.getInstance().weatherFogSync,
                val -> {
                    DistantAdventuresConfig.getInstance().weatherFogSync = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));
        atmosphereCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.distant_auroras",
                true,
                () -> DistantAdventuresConfig.getInstance().distantAuroras,
                val -> {
                    DistantAdventuresConfig.getInstance().distantAuroras = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));
        page.withComponent(atmosphereCategory);

        // 3. Horizon Style & Animations
        OptionsCategory horizonCategory = new OptionsCategory("gui.options.page.distant_adventures.category.horizon");
        horizonCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.carousel_anim",
                true,
                () -> DistantAdventuresConfig.getInstance().multiplaneCarouselAnimation,
                val -> {
                    DistantAdventuresConfig.getInstance().multiplaneCarouselAnimation = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));
        horizonCategory.withComponent(new FloatSliderComponent(
                "gui.options.distant_adventures.multiplane_height_boost",
                1.0f,
                0.0f,
                1.0f,
                () -> DistantAdventuresConfig.getInstance().multiplaneHeightBoost,
                val -> {
                    float clamped = Math.max(0.0f, Math.min(1.0f, val));
                    if (clamped < 0.005f) clamped = 0.0f;
                    DistantAdventuresConfig.getInstance().multiplaneHeightBoost = clamped;
                    DistantAdventuresConfig.getInstance().save();
                },
                val -> (val <= 0.005f) ? "OFF" : (Math.round(val * 100.0f) + "%")
        ));
        horizonCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.voxel_rise_anim",
                true,
                () -> DistantAdventuresConfig.getInstance().voxelLodRiseAnimation,
                val -> {
                    DistantAdventuresConfig.getInstance().voxelLodRiseAnimation = val;
                    DistantAdventuresConfig.getInstance().save();
                }
        ));
        horizonCategory.withComponent(new BooleanToggleComponent(
                "gui.options.distant_adventures.billboard_trees",
                true,
                () -> DistantAdventuresConfig.getInstance().billboardTreeLods,
                val -> {
                    DistantAdventuresConfig.getInstance().billboardTreeLods = val;
                    DistantAdventuresConfig.getInstance().save();
                    if (val) {
                        MultiplaneLodRenderer.getInstance().markDirty();
                        LowPolyTriangleLodRenderer.getInstance().markDirty();
                    }
                }
        ));
        page.withComponent(horizonCategory);

        // 4. Cache & Maintenance
        OptionsCategory maintenanceCategory = new OptionsCategory("gui.options.page.distant_adventures.category.maintenance");
        maintenanceCategory.withComponent(new ActionButtonComponent(
                "gui.options.distant_adventures.apply_label",
                "gui.options.distant_adventures.apply_button",
                () -> LodManager.getInstance().nukeAndRecalculate()
        ));
        page.withComponent(maintenanceCategory);

        OptionsPages.register(page);
    }
}
