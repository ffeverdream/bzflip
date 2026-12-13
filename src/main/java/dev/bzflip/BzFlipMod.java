package dev.bzflip;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.resources.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.StandardOpenOption;

public final class BzFlipMod implements ClientModInitializer {
    public static final String ID = "bzflip";
    public static final Logger LOGGER = LoggerFactory.getLogger(ID);

    public static final FlipEngine ENGINE = new FlipEngine();

    private static KeyMapping toggleKey, settingsKey, dumpKey;

    @Override
    public void onInitializeClient() {
        Config.load();

        KeyMapping.Category category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath(ID, "main"));
        toggleKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.bzflip.toggle", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_B, category));
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.bzflip.settings", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_M, category));
        dumpKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.bzflip.dump", InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_K, category));

        // Profit tracker, top-left. Parameter types are inferred so only the method names matter.
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT, Identifier.fromNamespaceAndPath(ID, "profit_hud"),
                (graphics, delta) -> {
                    if (!Config.get().showHud || !ENGINE.session().hasData()) return;
                    Minecraft mc = Minecraft.getInstance();
                    java.util.List<String> lines = ENGINE.session().lines(System.currentTimeMillis());
                    int w = 0;
                    for (String l : lines) w = Math.max(w, mc.font.width(l));
                    int x = 6, y = 6;
                    graphics.fill(x - 3, y - 3, x + w + 3, y + lines.size() * 10 + 1, 0x90000000);
                    for (int i = 0; i < lines.size(); i++) graphics.text(mc.font, lines.get(i), x, y + i * 10, 0xFFFFFFFF);
                });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            // B / M while no screen is open
            while (toggleKey.consumeClick()) toggle(mc);
            while (settingsKey.consumeClick()) {
                if (McCompat.screen(mc) == null) McCompat.setScreen(mc, new SettingsScreen(null));
            }
            ENGINE.tick(mc);
        });

        // While the macro drives Bazaar menus a screen is always open, so B must also work inside screens.
        ScreenEvents.AFTER_INIT.register((mc, screen, w, h) -> {
            ScreenKeyboardEvents.allowKeyPress(screen).register((s, keyEvent) -> {
                if (s instanceof SettingsScreen ss && ss.handleKey(keyEvent.key())) return false;
                if (toggleKey.matches(keyEvent) && ENGINE.isRunning()) {
                    ENGINE.stop(mc, "stopped with hotkey");
                    return false; // swallow the key press
                }
                if (dumpKey.matches(keyEvent) && s instanceof AbstractContainerScreen<?> cs) {
                    dump(mc, cs);
                    return false;
                }
                return true;
            });
        });

        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) ENGINE.onChat(Minecraft.getInstance(), message.getString());
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> ENGINE.onDisconnect());
    }

    private static void toggle(Minecraft mc) {
        if (ENGINE.isRunning()) ENGINE.stop(mc, "stopped with hotkey");
        else ENGINE.start(mc);
    }

    /** Debug aid: prints / saves the title + item names + lore of the open menu so GUI labels can be corrected. */
    private static void dump(Minecraft mc, AbstractContainerScreen<?> cs) {
        String text = McCompat.dump(cs);
        try {
            var file = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir().resolve("bzflip-dump.txt");
            Files.writeString(file, text + "\n----\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            McCompat.msg(mc, "§b[BzFlip] §7Dumped menu '" + McCompat.title(cs) + "' to config/bzflip-dump.txt", false);
        } catch (Exception e) {
            LOGGER.warn("dump failed", e);
        }
    }
}
