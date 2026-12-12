package dev.bzflip;

import java.util.Random;

/** Timing noise so actions are not metronomic. */
public final class Humanizer {
    private static final Random R = new Random();

    private Humanizer() {}

    /** Delay between two GUI actions (log-normal around baseDelayMs, with occasional longer pauses). */
    public static long actionDelay(Config c) {
        double sigma = Math.max(0.05, c.jitterPct / 100.0 * 0.7);
        double f = Math.exp(R.nextGaussian() * sigma);
        f = Math.min(Math.max(f, 0.6), 3.0);
        double ms = c.baseDelayMs * f;
        if (R.nextDouble() < 0.04) ms += 1200 + R.nextInt(3800);
        return (long) ms;
    }

    /** value +- pct percent, uniformly. */
    public static long around(long value, double pct) {
        double f = 1.0 + (R.nextDouble() * 2 - 1) * pct;
        return Math.max(0, (long) (value * f));
    }

    public static int nextInt(int bound) {
        return R.nextInt(bound);
    }
}
