package dev.bzflip;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;

/** Settings menu (opens with M). Rows are  [<<] [-]  label: value  [+] [>>]. */
public final class SettingsScreen extends Screen {
    private static final int BTN = 14, LABEL_W = 122, ROW = 22;

    private final Screen parent;

    // scrolling: everything except the title and the footer buttons moves with the mouse wheel / arrow buttons
    private final List<AbstractWidget> scrollWidgets = new ArrayList<>();
    private final List<Integer> baseY = new ArrayList<>();
    private int scroll, maxScroll, viewTop, viewBottom;
    private double scrollAcc;

    public SettingsScreen(Screen parent) {
        super(Component.literal("BzFlip Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        Config c = Config.get();
        int rowW = BTN * 4 + LABEL_W;
        boolean narrow = this.width < rowW * 2 + 24;          // not enough room for two columns -> stack them
        int left = narrow ? (this.width - rowW) / 2 : this.width / 2 - rowW - 6;
        int right = narrow ? left : this.width / 2 + 6;
        int top = 34;
        scrollWidgets.clear();
        baseY.clear();

        addRenderableWidget(new StringWidget(this.width / 2 - 100, 12, 200, 14, this.title, this.font));

        int y = top;
        num(left, y, "Flips at once", () -> c.maxConcurrentFlips, v -> c.maxConcurrentFlips = (int) v, 1, 1, 1, 6, "%.0f"); y += ROW;
        coinBox(left, y); y += ROW;
        num(left, y, "Min margin %", () -> c.minMarginPct, v -> c.minMarginPct = v, 0.5, 2, 0.5, 50, "%.1f"); y += ROW;
        num(left, y, "Max margin %", () -> c.maxMarginPct, v -> c.maxMarginPct = v, 1, 5, 2, 100, "%.0f"); y += ROW;
        num(left, y, "Min weekly vol (k)", () -> c.minWeeklyVolume / 1000.0, v -> c.minWeeklyVolume = (long) (v * 1000), 50, 500, 0, 500_000, "%.0f"); y += ROW;
        num(left, y, "Min profit/flip (k)", () -> c.minTotalProfit / 1000, v -> c.minTotalProfit = v * 1000, 5, 25, 0, 50_000, "%.0f"); y += ROW;
        num(left, y, "Manip. strictness", () -> c.manipulationSensitivity, v -> c.manipulationSensitivity = (int) v, 1, 1, 1, 5, "%.0f"); y += ROW;
        num(left, y, "Bazaar tax %", () -> c.taxPct, v -> c.taxPct = v, 0.125, 0.5, 0, 5, "%.3f");

        y = narrow ? y + ROW : top;
        num(right, y, "Action delay ms", () -> c.baseDelayMs, v -> c.baseDelayMs = (int) v, 50, 250, 250, 5000, "%.0f"); y += ROW;
        num(right, y, "Delay jitter %", () -> c.jitterPct, v -> c.jitterPct = (int) v, 5, 20, 0, 100, "%.0f"); y += ROW;
        num(right, y, "Buy timeout min", () -> c.buyTimeoutMin, v -> c.buyTimeoutMin = (int) v, 1, 5, 1, 240, "%.0f"); y += ROW;
        num(right, y, "Sell timeout min", () -> c.sellTimeoutMin, v -> c.sellTimeoutMin = (int) v, 1, 5, 1, 600, "%.0f"); y += ROW;
        num(right, y, "Session min (0=inf)", () -> c.sessionMinutes, v -> c.sessionMinutes = (int) v, 10, 60, 0, 1440, "%.0f"); y += ROW;
        num(right, y, "Break every min", () -> c.breakEveryMin, v -> c.breakEveryMin = (int) v, 5, 15, 0, 600, "%.0f"); y += ROW;
        num(right, y, "Break length min", () -> c.breakLengthMin, v -> c.breakLengthMin = (int) v, 1, 5, 1, 60, "%.0f"); y += ROW;
        num(right, y, "Warm-up sec", () -> c.warmupSeconds, v -> c.warmupSeconds = (int) v, 30, 120, 0, 3600, "%.0f");

        int by = (narrow ? y + ROW : top + ROW * 8) + 4;
        int bw = rowW;
        toggle(left, by, bw, "Stop if I leave SkyBlock", () -> c.stopOnLeaveSkyblock, v -> c.stopOnLeaveSkyblock = v);
        if (narrow) by += ROW;
        toggle(right, by, bw, "Stop on suspicious chat", () -> c.stopOnSuspiciousChat, v -> c.stopOnSuspiciousChat = v);
        by += ROW;
        toggle(left, by, bw, "Check orders by polling", () -> c.pollClaims, v -> c.pollClaims = v);
        if (narrow) by += ROW;
        toggle(right, by, bw, "Relist outbid orders", () -> c.outbidRelist, v -> c.outbidRelist = v);
        by += ROW;
        toggle(left, by, bw, "Size orders from purse", () -> c.sizeFromPurse, v -> c.sizeFromPurse = v);
        if (narrow) by += ROW;
        toggle(right, by, bw, "Show profit HUD", () -> c.showHud, v -> c.showHud = v);
        by += ROW;
        num(left, by, "Purse use %", () -> c.purseUsePct, v -> c.purseUsePct = (int) v, 5, 20, 5, 95, "%.0f");
        by += ROW;
        toggle(left, by, bw, "Never stop (auto-recover)", () -> c.neverStop, v -> c.neverStop = v);
        if (narrow) by += ROW;
        toggle(right, by, bw, "Auto-rejoin SkyBlock", () -> c.autoRejoin, v -> c.autoRejoin = v);
        by += ROW;
        num(left, by, "Retries, then re-check", () -> c.retriesBeforeReconcile, v -> c.retriesBeforeReconcile = (int) v, 1, 2, 2, 20, "%.0f");

        // footer is pinned to the bottom of the screen, the rest scrolls in between
        int contentBottom = by + 20;
        viewTop = top - 2;
        viewBottom = this.height - 34;
        maxScroll = Math.max(0, contentBottom - viewBottom);
        scroll = Math.max(0, Math.min(scroll, maxScroll));

        addRenderableWidget(Button.builder(Component.literal("Done"), b -> onClose())
                .bounds(this.width / 2 - 60, this.height - 28, 120, 20).build());
        addRenderableWidget(Button.builder(Component.literal("^"), b -> scrollBy(-ROW * 3))
                .bounds(this.width / 2 + 66, this.height - 28, 20, 20).build());
        addRenderableWidget(Button.builder(Component.literal("v"), b -> scrollBy(ROW * 3))
                .bounds(this.width / 2 + 90, this.height - 28, 20, 20).build());
        applyScroll();
    }

    /** Registers a widget that moves with the scroll position. */
    private <T extends AbstractWidget> T add(T w) {
        addRenderableWidget(w);
        scrollWidgets.add(w);
        baseY.add(w.getY());
        return w;
    }

    private void scrollBy(int delta) {
        scroll = Math.max(0, Math.min(maxScroll, scroll + delta));
        applyScroll();
    }

    private void applyScroll() {
        for (int i = 0; i < scrollWidgets.size(); i++) {
            AbstractWidget w = scrollWidgets.get(i);
            int y = baseY.get(i) - scroll;
            w.setY(y);
            w.visible = y >= viewTop && y + w.getHeight() <= viewBottom; // hide rows that would overlap title/footer
        }
    }

    /** Mouse wheel AND laptop trackpads: trackpads send many tiny fractional steps, so they are accumulated. */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        double d = scrollY != 0 ? scrollY : scrollX;   // some trackpads report sideways swipes
        scrollAcc += -d * ROW;
        int whole = (int) scrollAcc;
        if (whole != 0) {
            scrollAcc -= whole;
            scrollBy(whole);
        }
        return true;
    }

    /** Keyboard scrolling: Up/Down, Page Up/Down, Home/End (called from BzFlipMod's key hook). */
    boolean handleKey(int key) {
        boolean typing = this.getFocused() instanceof EditBox;
        switch (key) {
            case 265 -> scrollBy(-ROW);                       // up
            case 264 -> scrollBy(ROW);                        // down
            case 266 -> scrollBy(-(viewBottom - viewTop));    // page up
            case 267 -> scrollBy(viewBottom - viewTop);       // page down
            case 268 -> { if (typing) return false; scrollBy(-maxScroll); }   // home
            case 269 -> { if (typing) return false; scrollBy(maxScroll); }    // end
            default -> { return false; }
        }
        return true;
    }

    /** Type an exact amount: 2500000, 2,500,000 or 2.5m / 800k / 1b. */
    private void coinBox(int x, int y) {
        Config c = Config.get();
        int lw = 74;
        add(new StringWidget(x, y, lw, 20, Component.literal("Coins per flip:"), this.font));
        EditBox box = new EditBox(this.font, x + lw + 2, y, BTN * 4 + LABEL_W - lw - 2, 20, Component.literal("Coins per flip"));
        box.setMaxLength(18);
        box.setValue(String.format(Locale.ROOT, "%.0f", c.maxCoinsPerOrder));
        box.setResponder(s -> {
            double v = parseCoins(s);
            if (v > 0) c.maxCoinsPerOrder = v;
        });
        add(box);
    }

    static double parseCoins(String raw) {
        try {
            String t = raw.replace(",", "").trim().toLowerCase(Locale.ROOT);
            if (t.isEmpty()) return -1;
            double mul = 1;
            char last = t.charAt(t.length() - 1);
            if (last == 'k') mul = 1e3; else if (last == 'm') mul = 1e6; else if (last == 'b') mul = 1e9;
            if (mul != 1) t = t.substring(0, t.length() - 1);
            return Double.parseDouble(t) * mul;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void num(int x, int y, String label, DoubleSupplier get, DoubleConsumer set,
                     double small, double big, double min, double max, String fmt) {
        StringWidget text = new StringWidget(x + BTN * 2, y, LABEL_W, 20, Component.empty(), this.font);
        Runnable refresh = () -> text.setMessage(Component.literal(label + ": " + String.format(Locale.ROOT, fmt, get.getAsDouble())));
        refresh.run();
        add(text);
        step(x, y, "<<", -big, get, set, min, max, refresh);
        step(x + BTN, y, "-", -small, get, set, min, max, refresh);
        step(x + BTN * 2 + LABEL_W, y, "+", small, get, set, min, max, refresh);
        step(x + BTN * 3 + LABEL_W, y, ">>", big, get, set, min, max, refresh);
    }

    private void step(int x, int y, String label, double delta, DoubleSupplier get, DoubleConsumer set,
                      double min, double max, Runnable refresh) {
        add(Button.builder(Component.literal(label), b -> {
            double v = Math.max(min, Math.min(max, get.getAsDouble() + delta));
            set.accept(Math.round(v * 1000.0) / 1000.0);
            Config.get().sanitize();
            refresh.run();
        }).bounds(x, y, BTN, 20).build());
    }

    private void toggle(int x, int y, int w, String label, java.util.function.BooleanSupplier get,
                        java.util.function.Consumer<Boolean> set) {
        add(Button.builder(Component.literal(label + ": " + (get.getAsBoolean() ? "ON" : "OFF")), b -> {
            set.accept(!get.getAsBoolean());
            b.setMessage(Component.literal(label + ": " + (get.getAsBoolean() ? "ON" : "OFF")));
        }).bounds(x, y, w, 20).build());
    }

    @Override
    public void onClose() {
        Config.save();
        McCompat.setScreen(Minecraft.getInstance(), parent);
    }
}
