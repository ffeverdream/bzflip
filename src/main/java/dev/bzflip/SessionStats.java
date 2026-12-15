package dev.bzflip;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Numbers shown in the top-left HUD. Reset every time the macro is started with B. */
public final class SessionStats {
    private boolean everStarted, running;
    private long startMs, endMs, pausedMs;
    private int flips;
    private double profit;
    private String note;
    private long noteUntil;

    public synchronized void start(long now) {
        everStarted = true;
        running = true;
        startMs = now;
        endMs = 0;
        pausedMs = 0;
        flips = 0;
        profit = 0;
    }

    public synchronized void stop(long now) {
        if (!running) return;
        running = false;
        endMs = now;
    }

    /** Short status shown in the HUD header instead of "running" (e.g. "paused 5m"). */
    public synchronized void setNote(String text, long untilMs) {
        note = text;
        noteUntil = untilMs;
    }

    public synchronized void clearNote() {
        note = null;
    }

    public synchronized void addPause(long ms) {
        pausedMs += Math.max(0, ms);
    }

    public synchronized void recordFlip(double flipProfit) {
        flips++;
        profit += flipProfit;
    }

    public synchronized boolean hasData() {
        return everStarted;
    }

    private long activeMs(long now) {
        long end = running ? now : endMs;
        return Math.max(0, end - startMs - pausedMs);
    }

    public synchronized List<String> lines(long now) {
        long active = activeMs(now);
        double hours = active / 3_600_000.0;
        boolean enough = active >= 300_000; // rates are noise in the first 5 minutes
        List<String> out = new ArrayList<>();
        String state = !running ? "stopped" : (note != null && now < noteUntil ? note : "running");
        out.add("§bBzFlip §7(" + state + ")");
        out.add("§fProfit: §a" + FlipEngine.fmt(profit));
        out.add("§fProfit/hr: §a" + (enough ? FlipEngine.fmt(profit / hours) : "§7..."));
        out.add("§fFlips: §e" + flips + (enough ? " §7(" + String.format(Locale.ROOT, "%.1f", flips / hours) + "/hr)" : ""));
        long m = active / 60_000;
        out.add("§fTime: §7" + (m / 60) + "h " + (m % 60) + "m");
        return out;
    }
}
