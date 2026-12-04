package dev.comfyfluffy.caustica.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.comfyfluffy.caustica.CausticaMod;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.resources.Identifier;

/** Registers and polls the keybinding that opens the Caustica settings screen. */
public final class CausticaKeyMappings {
    private static final KeyMapping.Category CATEGORY = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath(CausticaMod.MOD_ID, "settings"));

    public static final KeyMapping OPEN_SETTINGS = new KeyMapping(
            "key.caustica.open_settings",
            InputConstants.Type.KEYSYM,
            InputConstants.KEY_F6,
            CATEGORY);

    private CausticaKeyMappings() {
    }

    public static void register() {
        KeyMappingHelper.registerKeyMapping(OPEN_SETTINGS);
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (screen instanceof TitleScreen) {
                ScreenKeyboardEvents.allowKeyPress(screen).register((titleScreen, event) -> {
                    if (!OPEN_SETTINGS.matches(event)) {
                        return true;
                    }
                    client.gui.setScreen(new CausticaSettingsScreen(titleScreen, client.options));
                    return false;
                });
            }
        });
    }

    /**
     * Opens the settings screen from gameplay and drains every queued press so a swallowed click cannot fire
     * after the active screen closes. The title screen receives its shortcut through a per-screen keyboard
     * event because vanilla does not queue key mappings while a screen is open.
     */
    public static void handleClientTick(Minecraft client) {
        while (OPEN_SETTINGS.consumeClick()) {
            Screen currentScreen = client.gui.screen();
            if (currentScreen == null && client.level != null) {
                client.gui.setScreen(new CausticaSettingsScreen(null, client.options));
            }
        }
    }
}
