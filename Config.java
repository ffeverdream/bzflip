package dev.bzflip;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Persistent settings, stored in config/bzflip.json. */
public final class Config {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Config instance = new Config();

    public static Config get() {
        return instance;
    }

    // ---- selection ----
    public int maxConcurrentFlips = 3;
    public double maxCoinsPerOrder = 1_000_000;
    public double minMarginPct = 4.0;
    public double maxMarginPct = 30.0;
    public double minTotalProfit = 20_000;
    public double minItemPrice = 100.0;
    public long minWeeklyVolume = 400_000;
    public int minOrdersPerSide = 15;
    /** 1 (lenient) .. 5 (paranoid) */
    public int manipulationSensitivity = 3;
    public double taxPct = 1.125;
    public double undercut = 0.1;
    public int warmupSeconds = 240;
    public int targetFillMinutes = 8;

    // ---- pacing / humanisation ----
    public int baseDelayMs = 600;
    public int jitterPct = 40;
    public int minCommandGapMs = 3500;

    // ---- order lifecycle ----
    public int buyTimeoutMin = 12;
    public int sellTimeoutMin = 25;
    public boolean pollClaims = true;
    /** cancel + relist orders another player has outbid */
    public boolean outbidRelist = true;
    public int outbidMinAgeSec = 90;
    public int maxRelistsPerOrder = 8;
    /** failed attempts on one order before the mod stops retrying blindly and checks Manage Orders + inventory */
    public int retriesBeforeReconcile = 5;
    /** consecutive failed tasks (of any kind) before the whole macro stops */
    public int stopAfterFailures = 10;

    // ---- never stop ----
    /** Only the B key stops the macro. Problems never stop or pause it - it clears the problem and carries on. */
    public boolean neverStop = true;
    /** when on Hypixel but outside SkyBlock, send /play skyblock (and /lobby) to get back */
    public boolean autoRejoin = true;

    // ---- sizing / learning / HUD ----
    /** spend a share of the coins in the purse (split across free flip slots) instead of a fixed amount */
    public boolean sizeFromPurse = false;
    public int purseUsePct = 60;
    public boolean learnFromResults = true;
    public boolean showHud = true;

    // ---- session ----
    public int sessionMinutes = 150;
    public int breakEveryMin = 45;
    public int breakLengthMin = 4;
    public boolean stopOnLeaveSkyblock = true;
    public boolean stopOnSuspiciousChat = true;
    public List<String> stopKeywords = new ArrayList<>(List.of(
            "macro", "autoclick", "watchdog", "are you there", "are you real", "afk check"));

    // ---- item filters ----
    public List<String> blacklist = new ArrayList<>();
    public List<String> blacklistPrefixes = new ArrayList<>(List.of("ENCHANTMENT_"));
    public List<String> whitelist = new ArrayList<>();

    // ---- GUI labels (case-insensitive "contains"). Fix these with the Dump key if Hypixel changes wording ----
    public String lblCreateBuy = "Create Buy Order";
    public String lblCreateSell = "Create Sell Offer";
    public String lblCustomAmount = "Custom Amount";
    public String lblCustomPrice = "Custom Price";
    public String lblManageOrders = "Manage Orders";

    public static void load() {
        try {
            Path p = path();
            if (Files.exists(p)) {
                Config c = GSON.fromJson(Files.readString(p), Config.class);
                if (c != null) instance = c;
            }
        } catch (Exception e) {
            BzFlipMod.LOGGER.warn("Could not read config, using defaults", e);
        }
        instance.sanitize();
        save();
    }

    public static void save() {
        try {
            instance.sanitize();
            Files.writeString(path(), GSON.toJson(instance));
        } catch (Exception e) {
            BzFlipMod.LOGGER.warn("Could not save config", e);
        }
    }

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("bzflip.json");
    }

    public void sanitize() {
        maxConcurrentFlips = clamp(maxConcurrentFlips, 1, 6);
        maxCoinsPerOrder = clamp(maxCoinsPerOrder, 10_000, 2_000_000_000);
        minMarginPct = clamp(minMarginPct, 0.5, 50);
        maxMarginPct = clamp(maxMarginPct, minMarginPct + 1, 100);
        minTotalProfit = clamp(minTotalProfit, 0, 50_000_000);
        minWeeklyVolume = (long) clamp(minWeeklyVolume, 0, 500_000_000);
        minOrdersPerSide = clamp(minOrdersPerSide, 1, 500);
        manipulationSensitivity = clamp(manipulationSensitivity, 1, 5);
        taxPct = clamp(taxPct, 0, 5);
        undercut = clamp(undercut, 0.1, 10);
        warmupSeconds = clamp(warmupSeconds, 0, 3600);
        targetFillMinutes = clamp(targetFillMinutes, 1, 60);
        baseDelayMs = clamp(baseDelayMs, 250, 5000);
        jitterPct = clamp(jitterPct, 0, 100);
        minCommandGapMs = clamp(minCommandGapMs, 1500, 30000);
        purseUsePct = clamp(purseUsePct, 5, 95);
        retriesBeforeReconcile = clamp(retriesBeforeReconcile, 2, 20);
        stopAfterFailures = clamp(stopAfterFailures, 4, 50);
        outbidMinAgeSec = clamp(outbidMinAgeSec, 30, 3600);
        maxRelistsPerOrder = clamp(maxRelistsPerOrder, 0, 50);
        buyTimeoutMin = clamp(buyTimeoutMin, 1, 240);
        sellTimeoutMin = clamp(sellTimeoutMin, 1, 600);
        sessionMinutes = clamp(sessionMinutes, 0, 1440);
        breakEveryMin = clamp(breakEveryMin, 0, 600);
        breakLengthMin = clamp(breakLengthMin, 1, 60);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
