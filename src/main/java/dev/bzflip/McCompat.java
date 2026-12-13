package dev.bzflip;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Every Minecraft-version-sensitive call lives in this one file. If a Minecraft update renames
 * something, this is the only place that should need touching.
 */
public final class McCompat {
    private McCompat() {}

    public static String strip(String s) {
        return s == null ? "" : s.replaceAll("§.", "").trim();
    }

    public static boolean inWorld(Minecraft mc) {
        return mc.player != null && mc.level != null && mc.getConnection() != null && mc.gameMode != null;
    }

    public static boolean onHypixel(Minecraft mc) {
        ServerData sd = mc.getCurrentServer();
        return sd != null && sd.ip != null && sd.ip.toLowerCase(Locale.ROOT).contains("hypixel.net");
    }

    public static boolean inSkyblock(Minecraft mc) {
        try {
            Objective o = mc.level.getScoreboard().getDisplayObjective(DisplaySlot.SIDEBAR);
            if (o == null) return false;
            return strip(o.getDisplayName().getString()).toUpperCase(Locale.ROOT).contains("SKYBLOCK");
        } catch (Throwable t) {
            return true; // cannot tell -> do not block
        }
    }

    public static void sendCommand(Minecraft mc, String commandNoSlash) {
        mc.player.connection.sendCommand(commandNoSlash);
    }

    public static void msg(Minecraft mc, String text, boolean actionBar) {
        if (mc.player != null) mc.player.sendSystemMessage(Component.literal(text));
    }

    /** 26.2 moved the current screen from Minecraft to Minecraft.gui */
    public static Screen screen(Minecraft mc) {
        return mc.gui.screen();
    }

    public static void setScreen(Minecraft mc, Screen s) {
        mc.gui.setScreen(s);
    }

    public static AbstractContainerScreen<?> container(Minecraft mc) {
        Screen s = screen(mc);
        return s instanceof AbstractContainerScreen<?> cs ? cs : null;
    }

    public static boolean isSignScreen(Screen s) {
        return s instanceof AbstractSignEditScreen;
    }

    public static String title(AbstractContainerScreen<?> cs) {
        return strip(cs.getTitle().getString());
    }

    /** Slots of the opened container only (not the player's inventory). */
    public static List<Slot> topSlots(AbstractContainerScreen<?> cs) {
        AbstractContainerMenu m = cs.getMenu();
        int n = Math.max(0, m.slots.size() - 36);
        return new ArrayList<>(m.slots.subList(0, n));
    }

    public static String itemName(ItemStack st) {
        return strip(st.getHoverName().getString());
    }

    public static String itemLore(ItemStack st) {
        ItemLore lore = st.getOrDefault(DataComponents.LORE, ItemLore.EMPTY);
        StringBuilder sb = new StringBuilder();
        for (Component line : lore.lines()) sb.append(strip(line.getString())).append('\n');
        return sb.toString();
    }

    public static void click(Minecraft mc, AbstractContainerScreen<?> cs, Slot slot) {
        mc.gameMode.handleContainerInput(cs.getMenu().containerId, slot.index, 0, ContainerInput.PICKUP, mc.player);
    }

    /** Fill the first line of the open sign editor and close it (the screen's removed() sends the update packet). */
    public static boolean submitSign(Minecraft mc, String text) {
        try {
            Screen s = screen(mc);
            if (!(s instanceof AbstractSignEditScreen)) return false;
            Field f = AbstractSignEditScreen.class.getDeclaredField("messages");
            f.setAccessible(true);
            String[] messages = (String[]) f.get(s);
            messages[0] = text;
            setScreen(mc, null);
            return true;
        } catch (Throwable t) {
            BzFlipMod.LOGGER.error("Could not fill sign", t);
            return false;
        }
    }

    public static int freeInventorySlots(Minecraft mc) {
        int free = 0;
        for (int i = 0; i < 36; i++) if (mc.player.getInventory().getItem(i).isEmpty()) free++;
        return free;
    }

    /** How many of an item (by display name) are in the main inventory. */
    public static int countItem(Minecraft mc, String name) {
        int n = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = mc.player.getInventory().getItem(i);
            if (!st.isEmpty() && itemName(st).equalsIgnoreCase(strip(name))) n += st.getCount();
        }
        return n;
    }

    private static final Pattern PURSE = Pattern.compile("(?i)(purse|piggy)\\s*:\\s*([\\d,\\.]+)");
    private static boolean purseWarned;

    /**
     * Coins in the purse, read from the SkyBlock sidebar ("Purse: 1,234,567"). Reflection is used so a renamed
     * scoreboard method degrades to "unknown" (-1) instead of breaking the whole build.
     */
    public static double purse(Minecraft mc) {
        try {
            var sb = mc.level.getScoreboard();
            Objective o = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
            if (o == null) return -1;
            Object entries = sb.getClass().getMethod("listPlayerScores", Objective.class).invoke(sb, o);
            Method teamOf = sb.getClass().getMethod("getPlayersTeam", String.class);
            Method owner = null, fmt = null;
            for (Object e : (Iterable<?>) entries) {
                if (owner == null) owner = e.getClass().getMethod("owner");
                String name = (String) owner.invoke(e);
                String line = name;
                Object team = teamOf.invoke(sb, name);
                if (team != null) {
                    if (fmt == null) {
                        for (Method m : team.getClass().getMethods()) {
                            if (m.getName().equals("formatNameForTeam") && m.getParameterCount() == 2) fmt = m;
                        }
                    }
                    if (fmt != null) line = ((Component) fmt.invoke(null, team, Component.literal(name))).getString();
                }
                Matcher m = PURSE.matcher(strip(line));
                if (m.find()) return Double.parseDouble(m.group(2).replace(",", ""));
            }
        } catch (Throwable t) {
            if (!purseWarned) {
                purseWarned = true;
                BzFlipMod.LOGGER.warn("Could not read the purse from the scoreboard", t);
            }
        }
        return -1;
    }

    public static void closeScreen(Minecraft mc) {
        if (screen(mc) != null) setScreen(mc, null);
    }

    /** Human-readable dump of the open container, for fixing GUI labels. */
    public static String dump(AbstractContainerScreen<?> cs) {
        StringBuilder sb = new StringBuilder();
        sb.append("TITLE: ").append(title(cs)).append('\n');
        for (Slot sl : topSlots(cs)) {
            ItemStack st = sl.getItem();
            if (st.isEmpty()) continue;
            sb.append("  [").append(sl.index).append("] ").append(itemName(st)).append('\n');
            for (String line : itemLore(st).split("\n")) if (!line.isBlank()) sb.append("       | ").append(line).append('\n');
        }
        return sb.toString();
    }
}
