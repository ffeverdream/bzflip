package dev.bzflip;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Public Hypixel endpoints (no API key needed):
 *   /v2/skyblock/bazaar              -> order books + quick_status
 *   /v2/resources/skyblock/items     -> product id -> display name
 *
 * NOTE the Hypixel naming: sell_summary = the BUY ORDERS (highest first),
 *                          buy_summary  = the SELL OFFERS (lowest first).
 */
public final class BazaarApi {
    public record Level(long amount, double price, int orders) {}

    public static final class Product {
        public String id;
        /** buy orders, best (highest) first */
        public List<Level> bid = new ArrayList<>();
        /** sell offers, best (lowest) first */
        public List<Level> ask = new ArrayList<>();
        public double qsBuyPrice, qsSellPrice;
        /** instasells last 7 days (these fill BUY orders) */
        public long sellMovingWeek;
        /** instabuys last 7 days (these fill SELL offers) */
        public long buyMovingWeek;
        public int sellOrders, buyOrders;
        public long sellVolume, buyVolume;
    }

    public record Snapshot(long lastUpdated, long fetchedAt, Map<String, Product> products) {}

    private static final URI BAZAAR = URI.create("https://api.hypixel.net/v2/skyblock/bazaar");
    private static final URI ITEMS = URI.create("https://api.hypixel.net/v2/resources/skyblock/items");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private CompletableFuture<String> get(URI uri) {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "bzflip/1.0")
                .GET().build();
        return http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).thenApply(r -> {
            if (r.statusCode() != 200) throw new IllegalStateException("HTTP " + r.statusCode());
            return r.body();
        });
    }

    public CompletableFuture<Snapshot> fetchBazaar() {
        return get(BAZAAR).thenApply(BazaarApi::parseBazaar);
    }

    public CompletableFuture<Map<String, String>> fetchNames() {
        return get(ITEMS).thenApply(body -> {
            Map<String, String> out = new HashMap<>();
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            JsonArray arr = root.getAsJsonArray("items");
            if (arr != null) {
                for (JsonElement e : arr) {
                    JsonObject o = e.getAsJsonObject();
                    if (o.has("id") && o.has("name")) out.put(o.get("id").getAsString(), o.get("name").getAsString());
                }
            }
            return out;
        });
    }

    static Snapshot parseBazaar(String body) {
        JsonObject root = JsonParser.parseString(body).getAsJsonObject();
        if (!root.has("success") || !root.get("success").getAsBoolean()) throw new IllegalStateException("success=false");
        long updated = root.has("lastUpdated") ? root.get("lastUpdated").getAsLong() : 0;
        Map<String, Product> map = new HashMap<>();
        JsonObject prods = root.getAsJsonObject("products");
        for (Map.Entry<String, JsonElement> en : prods.entrySet()) {
            JsonObject o = en.getValue().getAsJsonObject();
            Product p = new Product();
            p.id = en.getKey();
            p.bid = levels(o.getAsJsonArray("sell_summary"));
            p.ask = levels(o.getAsJsonArray("buy_summary"));
            JsonObject qs = o.getAsJsonObject("quick_status");
            if (qs != null) {
                p.qsBuyPrice = d(qs, "buyPrice");
                p.qsSellPrice = d(qs, "sellPrice");
                p.sellMovingWeek = (long) d(qs, "sellMovingWeek");
                p.buyMovingWeek = (long) d(qs, "buyMovingWeek");
                p.sellOrders = (int) d(qs, "sellOrders");
                p.buyOrders = (int) d(qs, "buyOrders");
                p.sellVolume = (long) d(qs, "sellVolume");
                p.buyVolume = (long) d(qs, "buyVolume");
            }
            map.put(p.id, p);
        }
        return new Snapshot(updated, System.currentTimeMillis(), map);
    }

    private static List<Level> levels(JsonArray arr) {
        List<Level> out = new ArrayList<>();
        if (arr == null) return out;
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            out.add(new Level((long) d(o, "amount"), d(o, "pricePerUnit"), (int) d(o, "orders")));
        }
        return out;
    }

    private static double d(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsDouble() : 0;
    }
}
