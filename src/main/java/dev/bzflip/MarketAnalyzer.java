package dev.bzflip;

import dev.bzflip.BazaarApi.Level;
import dev.bzflip.BazaarApi.Product;
import dev.bzflip.BazaarApi.Snapshot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Ranks flips and filters out books that look manipulated.
 *
 * Manipulation heuristics (all tunable through the sensitivity setting):
 *  - thin books (few orders / low weekly volume)
 *  - top-of-book price gap to the next level (a lone spoof order)
 *  - current bid/ask far from the recent median seen by this client (pump / dump)
 *  - spread suddenly many times wider than its recent median
 *  - quick_status price disagreeing with the real top of book
 *  - one-sided markets (instabuy vs instasell volume wildly different)
 */
public final class MarketAnalyzer {
    public record Candidate(String id, String name, double buyPrice, double sellPrice, double netPerUnit,
                            double marginPct, int size, double profitPerHour, double score) {}

    private record Sample(long t, double bid, double ask, double spread) {}

    private static final long HISTORY_MS = 2L * 60 * 60 * 1000;
    private final Map<String, Deque<Sample>> history = new HashMap<>();
    private long firstSnapshotAt = -1;
    /** set by the engine; adjusts ranking from real results */
    public volatile Learner learner;

    public synchronized void record(Snapshot s) {
        long now = s.fetchedAt();
        if (firstSnapshotAt < 0) firstSnapshotAt = now;
        for (Product p : s.products().values()) {
            if (p.bid.isEmpty() || p.ask.isEmpty()) continue;
            double bid = p.bid.get(0).price(), ask = p.ask.get(0).price();
            Deque<Sample> q = history.computeIfAbsent(p.id, k -> new ArrayDeque<>());
            Sample last = q.peekLast();
            if (last != null && now - last.t() < 10_000) continue;
            q.addLast(new Sample(now, bid, ask, (ask - bid) / bid));
            while (!q.isEmpty() && now - q.peekFirst().t() > HISTORY_MS) q.pollFirst();
        }
    }

    public synchronized boolean warmedUp(long now, int warmupSeconds) {
        return firstSnapshotAt > 0 && now - firstSnapshotAt >= warmupSeconds * 1000L;
    }

    /** Best flips right now, most profitable first. */
    public synchronized List<Candidate> pick(Snapshot s, Config c, Set<String> exclude,
                                             Function<String, String> nameOf, int freeInvSlots, double budget, int limit) {
        List<Candidate> out = new ArrayList<>();
        long now = s.fetchedAt();
        if (!warmedUp(now, c.warmupSeconds)) return out;
        for (Product p : s.products().values()) {
            if (exclude.contains(p.id) || blocked(p.id, c)) continue;
            String name = nameOf.apply(p.id);
            if (name == null) continue;
            if (manipulationReason(p, c, now) != null) continue;
            if (learner != null && learner.benched(p.id, now)) continue;
            Candidate cand = evaluate(p, name, c, freeInvSlots, budget);
            if (cand != null) out.add(cand);
        }
        out.sort(Comparator.comparingDouble(Candidate::score).reversed());
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /** Fresh evaluation of one specific product (used for relisting). null = not worth (re)buying right now. */
    public synchronized Candidate pickOne(Snapshot s, Config c, String id, Function<String, String> nameOf, int freeInvSlots, double budget) {
        Product p = s.products().get(id);
        String name = nameOf.apply(id);
        if (p == null || name == null || blocked(id, c)) return null;
        if (manipulationReason(p, c, s.fetchedAt()) != null) return null;
        if (learner != null && learner.benched(id, s.fetchedAt())) return null;
        return evaluate(p, name, c, freeInvSlots, budget);
    }

    private static boolean blocked(String id, Config c) {
        if (!c.whitelist.isEmpty() && !c.whitelist.contains(id)) return true;
        if (c.blacklist.contains(id)) return true;
        for (String pre : c.blacklistPrefixes) if (id.startsWith(pre)) return true;
        return false;
    }

    private Candidate evaluate(Product p, String name, Config c, int freeInvSlots, double budget) {
        double bid0 = p.bid.get(0).price(), ask0 = p.ask.get(0).price();
        double buy = round1(bid0 + c.undercut);
        double sell = round1(ask0 - c.undercut);
        if (buy >= sell || buy < c.minItemPrice) return null;
        double net = sell * (1 - c.taxPct / 100.0) - buy;
        double margin = net / buy * 100.0;
        if (margin < c.minMarginPct || margin > c.maxMarginPct) return null;

        double buyFlow = p.sellMovingWeek / 10080.0;   // units/min that can fill our buy order
        double sellFlow = p.buyMovingWeek / 10080.0;   // units/min that can fill our sell offer
        double share = 0.35;                           // assume we win ~35% of the flow
        int byRate = (int) Math.max(1, Math.floor(Math.min(buyFlow, sellFlow) * c.targetFillMinutes * share));
        int byBudget = (int) Math.min(Integer.MAX_VALUE, Math.floor(budget / buy));
        int byInv = Math.max(0, freeInvSlots - 3) * 64;
        int size = Math.min(Math.min(byRate, byBudget), Math.min(byInv, 71_680));
        if (size < 1) return null;

        double buyFill = size / Math.max(0.01, buyFlow * share);
        double sellFill = size / Math.max(0.01, sellFlow * share);
        double cycleMin = buyFill + sellFill + 3.0;

        // 1) price drift: if the price is sliding, we lose on the goods while we hold them
        double drift = trendPctPerHour(p.id);                       // % per hour, negative = falling
        double driftLoss = drift < 0 ? buy * (-drift / 100.0) * ((sellFill + 2.0) / 60.0) : 0;
        double adjNet = net - driftLoss;
        if (adjNet * size < c.minTotalProfit) return null;
        double perHour = adjNet * size / cycleMin * 60.0;

        // 2) competition: big walls of orders right at the top mean slow fills and constant outbids
        double wallBuy = depthWithin(p.bid, 0.005);
        double wallSell = depthWithin(p.ask, 0.005);
        double comp = (wallBuy / Math.max(1.0, buyFlow * c.targetFillMinutes)
                + wallSell / Math.max(1.0, sellFlow * c.targetFillMinutes)) / 2.0;
        double compFactor = 1.0 / (1.0 + 0.35 * Math.min(comp, 6.0));

        // 3) spread stability: a spread that jumps around is not a reliable margin
        double stab = 1.0 / (1.0 + Math.min(spreadCv(p.id), 2.0));

        // 4) what this item has really earned for us so far
        double learned = learner == null ? 1.0 : learner.factor(p.id);

        double score = perHour * compFactor * stab * learned;
        return new Candidate(p.id, name, buy, sell, net, margin, size, perHour, score);
    }

    private static double depthWithin(List<Level> book, double tol) {
        if (book.isEmpty()) return 0;
        double top = book.get(0).price(), sum = 0;
        for (Level l : book) {
            if (Math.abs(l.price() - top) / top <= tol) sum += l.amount(); else break;
        }
        return sum;
    }

    /** Linear-regression slope of the mid price over the last hour, in percent per hour. 0 = unknown. */
    private double trendPctPerHour(String id) {
        Deque<Sample> q = history.get(id);
        if (q == null || q.size() < 8) return 0;
        long last = q.peekLast().t();
        List<Sample> win = new ArrayList<>();
        for (Sample s : q) if (last - s.t() <= 3_600_000L) win.add(s);
        if (win.size() < 8 || last - win.get(0).t() < 600_000L) return 0;
        double n = win.size(), sx = 0, sy = 0, sxx = 0, sxy = 0, t0 = win.get(0).t();
        for (Sample s : win) {
            double x = (s.t() - t0) / 3_600_000.0, y = (s.bid() + s.ask()) / 2.0;
            sx += x; sy += y; sxx += x * x; sxy += x * y;
        }
        double den = n * sxx - sx * sx;
        if (Math.abs(den) < 1e-9) return 0;
        double slope = (n * sxy - sx * sy) / den, mean = sy / n;
        return mean > 0 ? slope / mean * 100.0 : 0;
    }

    /** Coefficient of variation of the spread over recent history (0 = rock steady). */
    private double spreadCv(String id) {
        Deque<Sample> q = history.get(id);
        if (q == null || q.size() < 8) return 0.3;
        double sum = 0, sq = 0;
        for (Sample s : q) { sum += s.spread(); sq += s.spread() * s.spread(); }
        double n = q.size(), mean = sum / n;
        if (mean <= 0) return 0.3;
        double var = Math.max(0, sq / n - mean * mean);
        return Math.sqrt(var) / mean;
    }

    /** null = looks organic. */
    public synchronized String manipulationReason(Product p, Config c, long now) {
        int s = c.manipulationSensitivity; // 1..5
        if (p.bid.isEmpty() || p.ask.isEmpty()) return "empty book";
        if (p.sellOrders < c.minOrdersPerSide || p.buyOrders < c.minOrdersPerSide) return "thin book";
        if (p.sellMovingWeek < c.minWeeklyVolume || p.buyMovingWeek < c.minWeeklyVolume) return "low volume";

        double ratio = (double) p.sellMovingWeek / Math.max(1, p.buyMovingWeek);
        if (ratio < 0.25 || ratio > 4.0) return "one-sided flow";

        double bid0 = p.bid.get(0).price(), ask0 = p.ask.get(0).price();
        if (bid0 <= 0 || ask0 <= bid0) return "crossed/odd book";
        if (c.undercut / bid0 > 0.01) return "price too low for 0.1 steps";

        // lone spoof order at the top of either side
        double gapTol = new double[]{0.05, 0.04, 0.03, 0.024, 0.018}[s - 1];
        if (p.bid.size() > 1) {
            Level l1 = p.bid.get(1);
            if ((bid0 - l1.price()) / bid0 > gapTol) return "bid gap";
        }
        if (p.ask.size() > 1) {
            Level l1 = p.ask.get(1);
            if ((l1.price() - ask0) / ask0 > gapTol) return "ask gap";
        }

        // quick_status vs real top of book
        double devTol = new double[]{0.22, 0.185, 0.15, 0.115, 0.08}[s - 1];
        if (p.qsBuyPrice > 0 && Math.abs(p.qsBuyPrice - ask0) / ask0 > devTol) return "qs ask mismatch";
        if (p.qsSellPrice > 0 && Math.abs(p.qsSellPrice - bid0) / bid0 > devTol) return "qs bid mismatch";

        // recent-history checks
        Deque<Sample> q = history.get(p.id);
        if (q == null || q.size() < 6) return "no history";
        List<Double> bids = new ArrayList<>(), asks = new ArrayList<>(), spreads = new ArrayList<>();
        int n = 0, total = q.size();
        for (Sample sm : q) {
            if (++n == total) break; // exclude newest
            bids.add(sm.bid());
            asks.add(sm.ask());
            spreads.add(sm.spread());
        }
        double medBid = median(bids), medAsk = median(asks), medSpread = median(spreads);
        if (Math.abs(bid0 - medBid) / medBid > devTol) return "bid off median";
        if (Math.abs(ask0 - medAsk) / medAsk > devTol) return "ask off median";
        double spreadNow = (ask0 - bid0) / bid0;
        double spike = new double[]{3.8, 3.4, 3.0, 2.6, 2.2}[s - 1];
        if (medSpread > 0 && spreadNow > spike * medSpread && spreadNow > 0.03) return "spread spike";
        return null;
    }

    public static String debugReason(MarketAnalyzer a, Product p, Config c) {
        String r = a.manipulationReason(p, c, System.currentTimeMillis());
        return r == null ? "ok" : r;
    }

    private static double median(List<Double> v) {
        if (v.isEmpty()) return 0;
        List<Double> s = new ArrayList<>(v);
        Collections.sort(s);
        int m = s.size() / 2;
        return s.size() % 2 == 1 ? s.get(m) : (s.get(m - 1) + s.get(m)) / 2.0;
    }

    public static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    public static String titleCase(String id) {
        StringBuilder sb = new StringBuilder();
        for (String part : id.toLowerCase(Locale.ROOT).split("[_:]")) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return sb.toString();
    }
}
