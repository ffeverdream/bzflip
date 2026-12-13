package dev.bzflip;

import dev.bzflip.BazaarApi.Product;
import dev.bzflip.BazaarApi.Snapshot;
import dev.bzflip.MarketAnalyzer.Candidate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Drives the Bazaar GUI step by step: place buy order -> wait for fill -> claim -> place sell offer ->
 * wait for fill -> claim coins. Each GUI interaction is one click / sign entry with human-ish pacing.
 */
public final class FlipEngine {
    enum Phase { BUY_PLACED, BUY_FILLED, HELD, SELL_PLACED, SELL_FILLED }
    enum Res { WAIT, DONE, FAIL }
    enum Missing { FAIL, SKIP, END }

    static final class Order {
        final String id, name;
        int amount;
        final double buyPrice;
        int relists;
        double estPerHour;
        final long createdAt = System.currentTimeMillis();
        boolean outbid;
        boolean needsVerify;
        int sellFails;
        long retryAt;
        double sellPrice;
        Phase phase = Phase.BUY_PLACED;
        long phaseAt = System.currentTimeMillis();
        long lastCheckAt = phaseAt;

        Order(String id, String name, int amount, double buyPrice, double sellPrice) {
            this.id = id; this.name = name; this.amount = amount; this.buyPrice = buyPrice; this.sellPrice = sellPrice;
        }
        void set(Phase p) { phase = p; phaseAt = System.currentTimeMillis(); }
    }

    private static final Pattern FILLED = Pattern.compile(
            "(?i)your (buy order|sell offer) for ([\\d,]+)x? (.+?) (?:was|has been) filled");
    private static final Pattern LOW_FUNDS = Pattern.compile(
            "(?i)(not enough coins|don't have enough|do not have enough|insufficient)");

    private final BazaarApi api = new BazaarApi();
    private final MarketAnalyzer analyzer = new MarketAnalyzer();
    private final Learner learner = new Learner();
    private final SessionStats session = new SessionStats();
    { analyzer.learner = learner; }
    private boolean purseWarned;
    private final AtomicBoolean fetching = new AtomicBoolean(false);
    private final AtomicBoolean fetchingNames = new AtomicBoolean(false);
    private volatile Snapshot snapshot;
    private volatile Map<String, String> names = new HashMap<>();
    private long nextPollAt = 0;

    private final List<Order> orders = new ArrayList<>();
    private final Map<String, Long> idCooldown = new HashMap<>();
    /** products whose buy order was outbid and should be re-placed -> number of relists so far */
    private final Map<String, Integer> relistCounts = new HashMap<>();

    static final String CONFIRM_BUY = "Buy Order";
    static final String CONFIRM_SELL = "Sell Offer";
    static final String CANCEL_ORDER = "Cancel Order";
    private record ChatLine(long t, String text) {}
    private final Deque<ChatLine> chatLines = new ArrayDeque<>();

    private volatile boolean running;
    private Task current;
    private long nextActionAt, lastCommandAt, pausedUntil, nextBreakAt, sessionEndsAt, startedAt, lowFundsUntil, lastStatusAt;
    private int failStreak, lastClickedContainer = -1, completedFlips;
    private double estProfit;

    public boolean isRunning() { return running; }
    public SessionStats session() { return session; }

    // ------------------------------------------------------------------ lifecycle

    public void start(Minecraft mc) {
        Config c = Config.get();
        if (!McCompat.inWorld(mc)) return;
        if (!McCompat.onHypixel(mc)) { McCompat.msg(mc, "§b[BzFlip] §cNot connected to Hypixel.", false); return; }
        long now = System.currentTimeMillis();
        running = true;
        session.start(now);
        current = null;
        failStreak = 0;
        lastClickedContainer = -1;
        startedAt = now;
        nextActionAt = now + 1500 + Humanizer.nextInt(1500);
        sessionEndsAt = c.sessionMinutes > 0 ? now + Humanizer.around(c.sessionMinutes * 60_000L, 0.10) : Long.MAX_VALUE;
        nextBreakAt = c.breakEveryMin > 0 ? now + Humanizer.around(c.breakEveryMin * 60_000L, 0.25) : Long.MAX_VALUE;
        pausedUntil = 0;
        McCompat.msg(mc, "§b[BzFlip] §aStarted. §7(press B to stop)", false);
        if (!analyzer.warmedUp(now, c.warmupSeconds)) {
            McCompat.msg(mc, "§b[BzFlip] §7Collecting market history first (" + c.warmupSeconds + "s warm-up).", false);
        }
    }

    public void stop(Minecraft mc, String why) {
        if (!running) return;
        running = false;
        session.stop(System.currentTimeMillis());
        current = null;
        if (mc != null && mc.player != null) {
            McCompat.closeScreen(mc);
            McCompat.msg(mc, "§b[BzFlip] §cStopped: " + why + " §7(" + orders.size() + " open order(s), ~"
                    + fmt(estProfit) + " coins profit, " + completedFlips + " flips)", false);
        }
    }

    public void onDisconnect() {
        if (running) session.stop(System.currentTimeMillis());
        running = false;
        current = null;
    }

    // ------------------------------------------------------------------ data polling (runs even while stopped)

    private void pollMarket(Minecraft mc, long now) {
        if (now < nextPollAt || !McCompat.onHypixel(mc)) return;
        nextPollAt = now + Humanizer.around(45_000, 0.2);
        if (names.isEmpty() && fetchingNames.compareAndSet(false, true)) {
            api.fetchNames().whenComplete((m, e) -> {
                if (m != null) names = m;
                fetchingNames.set(false);
            });
        }
        if (fetching.compareAndSet(false, true)) {
            api.fetchBazaar().whenComplete((s, e) -> {
                if (s != null) { snapshot = s; analyzer.record(s); }
                else BzFlipMod.LOGGER.warn("Bazaar fetch failed: {}", e == null ? "?" : e.toString());
                fetching.set(false);
            });
        }
    }

    // ------------------------------------------------------------------ chat

    public void onChat(Minecraft mc, String raw) {
        String text = McCompat.strip(raw);
        long now = System.currentTimeMillis();
        synchronized (chatLines) {
            chatLines.addLast(new ChatLine(now, text));
            while (chatLines.size() > 60) chatLines.pollFirst();
        }
        if (!running) return;
        Config c = Config.get();
        String low = text.toLowerCase(Locale.ROOT);
        if (c.stopOnSuspiciousChat && !low.startsWith("[bazaar]")) {
            for (String k : c.stopKeywords) {
                if (!k.isBlank() && low.contains(k.toLowerCase(Locale.ROOT))) { stop(mc, "chat keyword '" + k + "'"); return; }
            }
        }
        Matcher m = FILLED.matcher(text);
        if (m.find()) {
            boolean buy = m.group(1).equalsIgnoreCase("buy order");
            String nm = m.group(3).trim().toLowerCase(Locale.ROOT);
            for (Order o : orders) {
                if (o.name.toLowerCase(Locale.ROOT).equals(nm)
                        && o.phase == (buy ? Phase.BUY_PLACED : Phase.SELL_PLACED)) {
                    o.set(buy ? Phase.BUY_FILLED : Phase.SELL_FILLED);
                    break;
                }
            }
        }
        if (LOW_FUNDS.matcher(text).find()) lowFundsUntil = now + 10 * 60_000L;
    }

    private boolean chatSince(Pattern p, long since) {
        synchronized (chatLines) {
            for (ChatLine l : chatLines) if (l.t() >= since && p.matcher(l.text()).find()) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ tick

    public void tick(Minecraft mc) {
        long now = System.currentTimeMillis();
        if (McCompat.inWorld(mc)) pollMarket(mc, now);
        if (!running) return;
        Config c = Config.get();

        if (!McCompat.inWorld(mc)) { running = false; current = null; return; }
        if (!McCompat.onHypixel(mc)) { stop(mc, "left Hypixel"); return; }
        if (c.stopOnLeaveSkyblock && !McCompat.inSkyblock(mc)) { stop(mc, "not in SkyBlock"); return; }
        if (now >= sessionEndsAt) { stop(mc, "session length reached"); return; }
        if (now < pausedUntil) return;
        if (current == null && now >= nextBreakAt) {
            long len = Humanizer.around(c.breakLengthMin * 60_000L, 0.3);
            pausedUntil = now + len;
            session.addPause(len);
            nextBreakAt = pausedUntil + Humanizer.around(c.breakEveryMin * 60_000L, 0.25);
            McCompat.msg(mc, "§b[BzFlip] §7Taking a " + (len / 60_000) + "m break.", false);
            return;
        }
        if (now < nextActionAt) return;

        if (now - lastStatusAt > 300_000) {
            lastStatusAt = now;
            McCompat.msg(mc, "§b[BzFlip] §f" + orders.size() + " order(s) | ~" + fmt(estProfit) + " coins | " + completedFlips + " flips", true);
        }

        if (current == null) {
            current = pickTask(mc, now);
            if (current == null) { nextActionAt = now + Humanizer.around(2500, 0.4); return; }
        }
        Step step = current.steps.peek();
        if (step == null) { finish(mc, now); return; }

        Res r = step.run(mc, now);
        if (r == Res.WAIT) return;
        if (r == Res.FAIL) {
            BzFlipMod.LOGGER.warn("Task '{}' failed at step '{}'", current.name, step.label);
            Consumer<String> onFail = current.onFail;
            String name = current.name, label = step.label;
            current = null;
            McCompat.closeScreen(mc);
            onFail.accept(label);
            failStreak++;
            nextActionAt = now + Humanizer.around(6000, 0.4);
            McCompat.msg(mc, "§b[BzFlip] §e" + name + " failed at '" + label + "'.", false);
            if (failStreak >= 4) {
                stop(mc, "4 failures in a row - menu labels probably changed. Open the Bazaar and press K to dump the menu.");
            }
            return;
        }
        current.steps.poll();
        nextActionAt = now + Humanizer.actionDelay(c);
        if (current.steps.isEmpty()) finish(mc, now);
    }

    private void finish(Minecraft mc, long now) {
        Task t = current;
        current = null;
        McCompat.closeScreen(mc);
        failStreak = 0;
        t.onSuccess.accept(t);
        nextActionAt = now + Humanizer.actionDelay(Config.get()) + 600;
    }

    // ------------------------------------------------------------------ scheduling

    private Task pickTask(Minecraft mc, long now) {
        Config c = Config.get();
        for (Order o : orders) if (o.phase == Phase.SELL_FILLED) return claimTask(o, false);
        for (Order o : orders) if (o.phase == Phase.BUY_FILLED) return claimTask(o, false);
        for (Order o : orders) {
            if (o.phase != Phase.HELD || now < o.retryAt) continue;
            return o.needsVerify ? verifyTask(o) : sellTask(o);
        }
        if (c.outbidRelist) {
            Snapshot sn = snapshot;
            if (sn != null && now - sn.fetchedAt() < 150_000) {
                for (Order o : orders) {
                    if (o.phase != Phase.BUY_PLACED && o.phase != Phase.SELL_PLACED) continue;
                    if (o.relists >= c.maxRelistsPerOrder) continue;
                    if (now - o.phaseAt < c.outbidMinAgeSec * 1000L) continue;
                    if (sn.fetchedAt() < o.phaseAt + 60_000L) continue; // book must already contain our order
                    if (isOutbid(o, sn, c, mc)) { o.outbid = true; return cancelTask(o); }
                }
            }
        }
        for (Order o : orders) {
            if (o.phase == Phase.BUY_PLACED && now - o.phaseAt > c.buyTimeoutMin * 60_000L) return cancelTask(o);
            if (o.phase == Phase.SELL_PLACED && now - o.phaseAt > c.sellTimeoutMin * 60_000L) return cancelTask(o);
        }
        if (c.pollClaims) {
            for (Order o : orders) {
                if ((o.phase == Phase.BUY_PLACED || o.phase == Phase.SELL_PLACED) && now - o.lastCheckAt > Humanizer.around(6 * 60_000L, 0.3)) {
                    o.lastCheckAt = now;
                    return claimTask(o, true);
                }
            }
        }
        Snapshot snap = snapshot;
        if (orders.size() < c.maxConcurrentFlips && now >= lowFundsUntil && snap != null && now - snap.fetchedAt() < 150_000) {
            Set<String> exclude = new HashSet<>();
            for (Order o : orders) exclude.add(o.id);
            idCooldown.entrySet().removeIf(e -> e.getValue() < now);
            exclude.addAll(idCooldown.keySet());
            for (String rid : new ArrayList<>(relistCounts.keySet())) {
                boolean open = false;
                for (Order oo : orders) if (oo.id.equals(rid)) open = true;
                if (open) continue;
                Candidate rc = analyzer.pickOne(snap, c, rid, this::nameOf, McCompat.freeInventorySlots(mc), budget(mc));
                if (rc == null) { relistCounts.remove(rid); continue; }
                return buyTask(rc);
            }
            List<Candidate> picks = analyzer.pick(snap, c, exclude, this::nameOf, McCompat.freeInventorySlots(mc), budget(mc), 1);
            if (!picks.isEmpty()) return buyTask(picks.get(0));
        }
        return null;
    }

    /** Someone else now sits ahead of us in the book AND re-listing at the new price is still worthwhile. */
    private boolean isOutbid(Order o, Snapshot sn, Config c, Minecraft mc) {
        Product p = sn.products().get(o.id);
        if (p == null) return false;
        if (o.phase == Phase.BUY_PLACED) {
            if (p.bid.isEmpty() || p.bid.get(0).price() <= o.buyPrice + 0.05) return false;
            return analyzer.pickOne(sn, c, o.id, this::nameOf, McCompat.freeInventorySlots(mc), budget(mc)) != null;
        }
        if (p.ask.isEmpty() || p.ask.get(0).price() >= o.sellPrice - 0.05) return false;
        double fresh = MarketAnalyzer.round1(p.ask.get(0).price() - c.undercut);
        double floor = MarketAnalyzer.round1(o.buyPrice / (1 - c.taxPct / 100.0) + 0.1);
        return fresh >= floor; // never chase the price below break-even
    }

    /** Coins to spend on one buy order: a fixed amount, or a share of the purse split over the free flip slots. */
    private double budget(Minecraft mc) {
        Config c = Config.get();
        if (!c.sizeFromPurse) return c.maxCoinsPerOrder;
        double purse = McCompat.purse(mc);
        if (purse <= 0) {
            if (!purseWarned) {
                purseWarned = true;
                McCompat.msg(mc, "§b[BzFlip] §eCould not read your purse from the scoreboard - using the fixed coin amount instead.", false);
            }
            return c.maxCoinsPerOrder;
        }
        int slots = Math.max(1, c.maxConcurrentFlips - orders.size());
        return Math.max(10_000, Math.min(2_000_000_000.0, purse * c.purseUsePct / 100.0 / slots));
    }

    private String nameOf(String id) {
        String n = names.get(id);
        if (n != null) return McCompat.strip(n);
        if (names.isEmpty()) return null;
        return MarketAnalyzer.titleCase(id);
    }

    // ------------------------------------------------------------------ tasks

    private Task buyTask(Candidate cd) {
        Config c = Config.get();
        Task t = new Task("buy " + cd.name());
        t.steps.add(new CmdStep("search", "bz " + cd.name()));
        t.steps.add(new ClickStep("pick item", "bazaar", (n, l) -> n.equals(norm(cd.name())), Missing.FAIL));
        t.steps.add(new ClickStep("create buy order", null, (n, l) -> has(n, c.lblCreateBuy), Missing.FAIL));
        t.steps.add(new ClickStep("custom amount", null, (n, l) -> has(n, c.lblCustomAmount), Missing.FAIL));
        t.steps.add(new SignStep("amount", () -> Integer.toString(cd.size())));
        t.steps.add(new ClickStep("custom price", null, (n, l) -> has(n, c.lblCustomPrice), Missing.FAIL));
        t.steps.add(new SignStep("price", () -> price(cd.buyPrice())));
        t.steps.add(new ClickStep("confirm", null, (n, l) -> has(n, CONFIRM_BUY), Missing.SKIP));
        t.steps.add(new ChatStep("order confirmation", Pattern.compile("(?i)buy order setup"), 7000));
        t.onSuccess = tk -> {
            Order no = new Order(cd.id(), cd.name(), cd.size(), cd.buyPrice(), cd.sellPrice());
            no.relists = relistCounts.getOrDefault(cd.id(), 0);
            no.estPerHour = cd.profitPerHour();
            relistCounts.remove(cd.id());
            orders.add(no);
            McCompat.msg(Minecraft.getInstance(), "§b[BzFlip] §7Buy " + cd.size() + "x " + cd.name() + " @ " + price(cd.buyPrice())
                    + " §8(margin " + String.format(Locale.ROOT, "%.1f", cd.marginPct()) + "%, ~" + fmt(cd.profitPerHour()) + "/h)", false);
        };
        t.onFail = lbl -> { relistCounts.remove(cd.id()); idCooldown.put(cd.id(), System.currentTimeMillis() + 15 * 60_000L); };
        return t;
    }

    private Task sellTask(Order o) {
        Config c = Config.get();
        Snapshot snap = snapshot;
        double sell = o.sellPrice;
        if (snap != null && snap.products().get(o.id) != null && !snap.products().get(o.id).ask.isEmpty()) {
            double fresh = MarketAnalyzer.round1(snap.products().get(o.id).ask.get(0).price() - c.undercut);
            double floor = MarketAnalyzer.round1(o.buyPrice / (1 - c.taxPct / 100.0) + 0.1);
            sell = Math.max(fresh, floor); // never list below break-even
        }
        final double sellPrice = sell;
        Task t = new Task("sell " + o.name);
        t.steps.add(new CmdStep("search", "bz " + o.name));
        t.steps.add(new ClickStep("pick item", "bazaar", (n, l) -> n.equals(norm(o.name)), Missing.FAIL));
        t.steps.add(new ClickStep("create sell offer", null, (n, l) -> has(n, c.lblCreateSell), Missing.FAIL));
        t.steps.add(new ClickStep("custom price", null, (n, l) -> has(n, c.lblCustomPrice), Missing.FAIL));
        t.steps.add(new SignStep("price", () -> price(sellPrice)));
        t.steps.add(new ClickStep("confirm", null, (n, l) -> has(n, CONFIRM_SELL), Missing.SKIP));
        t.steps.add(new ChatStep("offer confirmation", Pattern.compile("(?i)sell offer setup"), 7000));
        t.onSuccess = tk -> { o.sellPrice = sellPrice; o.set(Phase.SELL_PLACED); };
        t.onFail = lbl -> { o.needsVerify = true; o.retryAt = System.currentTimeMillis() + 4000; };
        return t;
    }

    /** Opens Manage Orders and claims the matching order if there is something to claim. */
    private Task claimTask(Order o, boolean pollOnly) {
        Config c = Config.get();
        boolean buy = o.phase == Phase.BUY_PLACED || o.phase == Phase.BUY_FILLED;
        String kind = buy ? "buy" : "sell";
        Task t = new Task((pollOnly ? "check " : "claim ") + o.name);
        t.steps.add(new CmdStep("open bazaar", "bz"));
        t.steps.add(new ClickStep("manage orders", null, (n, l) -> has(n, c.lblManageOrders), Missing.FAIL));
        t.steps.add(new ClickStep("claim order", null, (n, l) ->
                n.equals(kind + " " + norm(o.name)) && l.contains("claim")
                        && (!pollOnly || l.contains("100%") || l.contains("filled!")), pollOnly ? Missing.END : Missing.END));
        t.steps.add(new WaitStep("claim settle", 700));
        t.onSuccess = tk -> {
            if (tk.noMatch) {
                // chat said "filled" but nothing claimable (or poll found nothing) -> go back to waiting
                if (o.phase == Phase.BUY_FILLED) o.set(Phase.BUY_PLACED);
                if (o.phase == Phase.SELL_FILLED) o.set(Phase.SELL_PLACED);
                return;
            }
            if (buy) {
                o.set(Phase.HELD);
            } else {
                double profit = (o.sellPrice * (1 - c.taxPct / 100.0) - o.buyPrice) * o.amount;
                estProfit += profit;
                completedFlips++;
                session.recordFlip(profit);
                long doneAt = System.currentTimeMillis();
                double hrs = Math.max(0.02, (doneAt - o.createdAt) / 3_600_000.0);
                learner.record(o.id, profit, profit / hrs, o.estPerHour, doneAt);
                orders.remove(o);
                McCompat.msg(Minecraft.getInstance(), "§b[BzFlip] §aFlipped " + o.amount + "x " + o.name + " ~+" + fmt(profit) + " coins", false);
            }
        };
        t.onFail = lbl -> {};
        return t;
    }

    /** Opens Manage Orders (no clicking) and checks whether a "SELL <item>" order already exists. */
    private Task verifyTask(Order o) {
        Config c = Config.get();
        Task t = new Task("check listing of " + o.name);
        t.steps.add(new CmdStep("open bazaar", "bz"));
        t.steps.add(new ClickStep("manage orders", null, (n, l) -> has(n, c.lblManageOrders), Missing.FAIL));
        t.steps.add(new FindStep("find sell offer", (n, l) -> n.equals("sell " + norm(o.name))));
        t.onSuccess = tk -> {
            Minecraft mc = Minecraft.getInstance();
            o.needsVerify = false;
            if (tk.found) {
                o.set(Phase.SELL_PLACED);
                o.sellFails = 0;
                McCompat.msg(mc, "§b[BzFlip] §7" + o.name + " was already listed - tracking it again.", false);
            } else {
                registerSellFailure(mc, o);
            }
        };
        t.onFail = lbl -> { o.needsVerify = false; registerSellFailure(Minecraft.getInstance(), o); };
        return t;
    }

    private void registerSellFailure(Minecraft mc, Order o) {
        o.sellFails++;
        o.retryAt = System.currentTimeMillis() + 15_000L * o.sellFails;
        if (o.sellFails >= 3) {
            stop(mc, "could not list " + o.name + " after 3 tries - press K on the failing menu and send me the dump.");
        }
    }

    private Task cancelTask(Order o) {
        boolean buy = o.phase == Phase.BUY_PLACED;
        boolean outbid = o.outbid;
        String kind = buy ? "buy" : "sell";
        Task t = new Task((outbid ? "relist " : "cancel ") + o.name);
        Config c = Config.get();
        t.steps.add(new CmdStep("open bazaar", "bz"));
        t.steps.add(new ClickStep("manage orders", null, (n, l) -> has(n, c.lblManageOrders), Missing.FAIL));
        // orders are listed as "BUY <item>" / "SELL <item>"; clicking one opens a menu with a "Cancel Order" button
        t.steps.add(new ClickStep("open order", null, (n, l) -> n.equals(kind + " " + norm(o.name)), Missing.END));
        t.steps.add(new ClickStep("cancel order", null, (n, l) -> has(n, CANCEL_ORDER), Missing.FAIL));
        t.steps.add(new WaitStep("cancel settle", 800));
        t.onSuccess = tk -> {
            Minecraft mc = Minecraft.getInstance();
            o.outbid = false;
            if (tk.noMatch) { o.set(buy ? Phase.BUY_PLACED : Phase.SELL_PLACED); o.lastCheckAt = 0; return; }
            if (buy) {
                int held = Math.min(o.amount, McCompat.countItem(mc, o.name));
                if (outbid) relistCounts.put(o.id, o.relists + 1);
                else idCooldown.put(o.id, System.currentTimeMillis() + 20 * 60_000L);
                if (held > 0) {
                    o.amount = held;      // partly filled: keep and sell what we got
                    o.set(Phase.HELD);
                } else {
                    orders.remove(o);
                }
                McCompat.msg(mc, "§b[BzFlip] §7" + (outbid ? "Outbid on " : "Cancelled stale buy order for ") + o.name
                        + (outbid ? " - relisting at the new price." : "."), false);
            } else {
                o.relists++;
                o.set(Phase.HELD);        // items are back in the inventory -> relist at a fresh price
                McCompat.msg(mc, "§b[BzFlip] §7" + (outbid ? "Undercut on " + o.name + " - relisting." : "Relisting stale sell offer for " + o.name + "."), false);
            }
        };
        t.onFail = lbl -> { o.outbid = false; };
        return t;
    }

    // ------------------------------------------------------------------ task + steps

    final class Task {
        final String name;
        final Deque<Step> steps = new ArrayDeque<>();
        Consumer<Task> onSuccess = t -> {};
        Consumer<String> onFail = s -> {};
        boolean noMatch;
        boolean found;
        final long createdAt = System.currentTimeMillis();
        Task(String name) { this.name = name; }
    }

    abstract class Step {
        final String label;
        final long timeoutMs;
        long t0 = -1;
        Step(String label, long timeoutMs) { this.label = label; this.timeoutMs = timeoutMs; }
        Res run(Minecraft mc, long now) {
            if (t0 < 0) t0 = now;
            if (now - t0 > timeoutMs) return onTimeout(mc, now);
            return tick(mc, now);
        }
        Res onTimeout(Minecraft mc, long now) { return Res.FAIL; }
        abstract Res tick(Minecraft mc, long now);
    }

    final class CmdStep extends Step {
        final String cmd;
        CmdStep(String label, String cmd) { super(label, 15_000); this.cmd = cmd; }
        Res tick(Minecraft mc, long now) {
            long gap = Humanizer.around(Config.get().minCommandGapMs, 0.3);
            if (now - lastCommandAt < gap) return Res.WAIT;
            McCompat.closeScreen(mc);
            lastClickedContainer = -1;
            McCompat.sendCommand(mc, cmd);
            lastCommandAt = now;
            return Res.DONE;
        }
    }

    final class ClickStep extends Step {
        final String titleHas;
        final BiPredicate<String, String> match;
        final Missing missing;
        long seenAt = -1;
        ClickStep(String label, String titleHas, BiPredicate<String, String> match, Missing missing) {
            super(label, missing == Missing.FAIL ? 10_000 : 5_000);
            this.titleHas = titleHas; this.match = match; this.missing = missing;
        }
        @Override Res onTimeout(Minecraft mc, long now) {
            if (missing == Missing.SKIP) return Res.DONE;
            if (missing == Missing.END) { current.noMatch = true; current.steps.clear(); return Res.WAIT; }
            return Res.FAIL;
        }
        Res tick(Minecraft mc, long now) {
            AbstractContainerScreen<?> cs = McCompat.container(mc);
            if (cs == null || cs.getMenu().containerId == lastClickedContainer) return Res.WAIT;
            if (titleHas != null && !McCompat.title(cs).toLowerCase(Locale.ROOT).contains(titleHas)) return Res.WAIT;
            if (seenAt < 0) { seenAt = now; return Res.WAIT; }
            if (now - seenAt < 350) return Res.WAIT; // let the server finish filling the menu
            for (Slot sl : McCompat.topSlots(cs)) {
                ItemStack st = sl.getItem();
                if (st.isEmpty()) continue;
                String name = McCompat.itemName(st).toLowerCase(Locale.ROOT);
                String lore = McCompat.itemLore(st).toLowerCase(Locale.ROOT);
                if (match.test(name, lore)) {
                    lastClickedContainer = cs.getMenu().containerId;
                    McCompat.click(mc, cs, sl);
                    return Res.DONE;
                }
            }
            return Res.WAIT;
        }
    }

    final class FindStep extends Step {
        final BiPredicate<String, String> match;
        long seenAt = -1;
        FindStep(String label, BiPredicate<String, String> match) { super(label, 6_000); this.match = match; }
        @Override Res onTimeout(Minecraft mc, long now) { return Res.DONE; } // not found = fine, task decides
        Res tick(Minecraft mc, long now) {
            AbstractContainerScreen<?> cs = McCompat.container(mc);
            if (cs == null || cs.getMenu().containerId == lastClickedContainer) return Res.WAIT;
            if (seenAt < 0) { seenAt = now; return Res.WAIT; }
            if (now - seenAt < 600) return Res.WAIT;
            for (Slot sl : McCompat.topSlots(cs)) {
                ItemStack st = sl.getItem();
                if (st.isEmpty()) continue;
                if (match.test(McCompat.itemName(st).toLowerCase(Locale.ROOT), "")) { current.found = true; return Res.DONE; }
            }
            return Res.WAIT;
        }
    }

    final class SignStep extends Step {
        final Supplier<String> text;
        long seenAt = -1;
        SignStep(String label, Supplier<String> text) { super(label, 10_000); this.text = text; }
        Res tick(Minecraft mc, long now) {
            if (!McCompat.isSignScreen(McCompat.screen(mc))) return Res.WAIT;
            if (seenAt < 0) { seenAt = now; return Res.WAIT; }
            if (now - seenAt < 300 + Humanizer.nextInt(250)) return Res.WAIT;
            return McCompat.submitSign(mc, text.get()) ? Res.DONE : Res.FAIL;
        }
    }

    final class ChatStep extends Step {
        final Pattern p;
        ChatStep(String label, Pattern p, long timeoutMs) { super(label, timeoutMs); this.p = p; }
        Res tick(Minecraft mc, long now) { return chatSince(p, current.createdAt) ? Res.DONE : Res.WAIT; }
        @Override Res onTimeout(Minecraft mc, long now) { return Res.DONE; } // soft: verified later by polling
    }

    final class WaitStep extends Step {
        final long ms;
        WaitStep(String label, long ms) { super(label, ms + 5000); this.ms = ms; }
        Res tick(Minecraft mc, long now) { return now - t0 >= ms ? Res.DONE : Res.WAIT; }
    }

    // ------------------------------------------------------------------ small helpers

    private static boolean has(String nameLower, String label) {
        return nameLower.contains(label.toLowerCase(Locale.ROOT));
    }

    private static String norm(String s) {
        return McCompat.strip(s).toLowerCase(Locale.ROOT);
    }

    private static String price(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    public static String fmt(double v) {
        double a = Math.abs(v);
        if (a >= 1_000_000) return String.format(Locale.ROOT, "%.2fM", v / 1_000_000);
        if (a >= 1_000) return String.format(Locale.ROOT, "%.1fk", v / 1_000);
        return String.format(Locale.ROOT, "%.0f", v);
    }
}
