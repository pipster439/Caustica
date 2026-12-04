package dev.comfyfluffy.caustica.mixin;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.client.CausticaSettingsScreen;
import dev.comfyfluffy.caustica.client.RtVideoOptions;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds Caustica entries to the vanilla Video Settings screen while leaving its controls in place:
 *
 * <ul>
 *   <li>The Quality section drops the vanilla options the path tracer supersedes (Ambient Occlusion and
 *       Entity Shadows are computed by RT global illumination / RT shadows) when RT is enabled.</li>
 *   <li>A leading "Caustica" section opens the weather, cloud, and fog settings screen.</li>
 *   <li>A "Ray Tracing" section adds the {@link RtVideoOptions} controls when RT is enabled.</li>
 * </ul>
 *
 * The Caustica settings entry is present whether RT is enabled or disabled.
 */
@Mixin(VideoSettingsScreen.class)
public abstract class VideoSettingsScreenMixin {
    @Shadow
    private static OptionInstance<?>[] qualityOptions(Options options) {
        throw new AssertionError("mixin stub");
    }

    private static final Component CAUSTICA$RT_HEADER = Component.translatable("caustica.options.rt.header");
    private static final Component CAUSTICA$SETTINGS_HEADER = Component.translatable("caustica.options.header");

    @Redirect(
        method = "addOptions",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/gui/screens/options/VideoSettingsScreen;qualityOptions(Lnet/minecraft/client/Options;)[Lnet/minecraft/client/OptionInstance;"))
    private OptionInstance<?>[] caustica$filterQualityOptions(Options options) {
        OptionInstance<?>[] base = qualityOptions(options);
        if (!CausticaConfig.Rt.ENABLED.value()) {
            return base;
        }
        List<OptionInstance<?>> kept = new ArrayList<>(base.length);
        for (OptionInstance<?> option : base) {
            // Path-traced GI + RT shadows make these vanilla raster controls inert under RT.
            if (option == options.ambientOcclusion() || option == options.entityShadows()) {
                continue;
            }
            kept.add(option);
        }
        return kept.toArray(OptionInstance<?>[]::new);
    }

    @Inject(method = "addOptions", at = @At("HEAD"))
    private void caustica$addCausticaOptions(CallbackInfo ci) {
        OptionsList list = ((OptionsSubScreenAccessor) (Object) this).getList();
        if (list == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        list.addHeader(CAUSTICA$SETTINGS_HEADER);
        list.addBig(Button.builder(
                        Component.translatable("caustica.options.video.button"),
                        button -> minecraft.gui.setScreen(
                                new CausticaSettingsScreen((Screen) (Object) this, minecraft.options)))
                .width(310)
                .build());
        if (CausticaConfig.Rt.ENABLED.value()) {
            list.addHeader(CAUSTICA$RT_HEADER);
            list.addSmall(RtVideoOptions.runtimeOptions());
        }
    }

    @Inject(method = "removed", at = @At("TAIL"))
    private void caustica$saveConfig(CallbackInfo ci) {
        // Persist any RT settings the player changed in this screen to the TOML config.
        if (CausticaConfig.hasLoadFailure()) {
            CausticaMod.LOGGER.warn("Skipping automatic Caustica config save from Video Settings because "
                    + "the config file was not loaded successfully");
            return;
        }
        try {
            CausticaConfig.save();
        } catch (RuntimeException e) {
            CausticaMod.LOGGER.error("Failed to save Caustica config from Video Settings to {}",
                    CausticaConfig.configPath(), e);
        }
    }
}
