package dev.bzflip;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Learns from finished flips. For every item it tracks how the REAL profit per hour compared with what the
 * analyzer predicted, and turns that into a multiplier for future ranking. Items that keep losing money are
 * benched for a while. Stored in config/bzflip-stats.json so it survives restarts.
 */
public final class Learner {
    static final class Stat {
        int flips;
        double profit;
        double ratio = 1.0;   // moving average of realised / predicted profit per hour
        long lastAt;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final long BENCH_MS = 6L * 60 * 60 * 1000;

    private Map<String, Stat> stats = new HashMap<>();
    private double globalRatio = 1.0;
    private int globalFlips;

    public Learner() {
        try {
            Path p = path();
            if (Files.exists(p)) {
                Map<String, Stat> m = GSON.fromJson(Files.readString(p), new TypeToken<Map<String, Stat>>() {}.getType());
                if (m != null) stats = m;
            }
            double sum = 0; int n = 0;
            for (Stat s : stats.values()) { sum += s.ratio * s.flips; n += s.flips; }
            if (n > 0) { globalRatio = Math.max(0.1, sum / n); globalFlips = n; }
        } catch (Exception e) {
            BzFlipMod.LOGGER.warn("Could not read stats", e);
        }
    }

    private static Path path() {
        return FabricLoader.getInstance().getConfigDir().resolve("bzflip-stats.json");
    }

    /** Multiplier for the ranking score. 1.0 = no information. */
    public synchronized double factor(String id) {
        if (!Config.get().learnFromResults) return 1.0;
        Stat s = stats.get(id);
        if (s == null || s.flips == 0) return 1.0;
        double relative = s.ratio / Math.max(0.1, globalRatio);       // better/worse than my average item
        double confidence = Math.min(1.0, s.flips / 4.0);               // trust grows with sample size
        double f = 1.0 + (relative - 1.0) * confidence;
        return Math.max(0.3, Math.min(2.0, f));
    }

    /** True while an item is benched for repeatedly losing money. */
    public synchronized boolean benched(String id, long now) {
        if (!Config.get().learnFromResults) return false;
        Stat s = stats.get(id);
        return s != null && s.flips >= 3 && s.profit < 0 && now - s.lastAt < BENCH_MS;
    }

    public synchronized void record(String id, double profit, double actualPerHour, double predictedPerHour, long now) {
        Stat s = stats.computeIfAbsent(id, k -> new Stat());
        double r = predictedPerHour > 1 ? actualPerHour / predictedPerHour : 1.0;
        r = Math.max(0.05, Math.min(3.0, r));
        s.ratio = s.flips == 0 ? r : s.ratio * 0.6 + r * 0.4;
        s.flips++;
        s.profit += profit;
        s.lastAt = now;
        globalRatio = globalFlips == 0 ? r : globalRatio * 0.9 + r * 0.1;
        globalFlips++;
        try {
            Files.writeString(path(), GSON.toJson(stats));
        } catch (Exception e) {
            BzFlipMod.LOGGER.warn("Could not save stats", e);
        }
    }
}
