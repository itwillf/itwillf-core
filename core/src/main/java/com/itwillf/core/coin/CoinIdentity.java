package com.itwillf.core.coin;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Decides by their prices whether a ticker on two exchanges is the same coin (intent/spec.md, 5.2).
 * Not thread-safe.
 */
public final class CoinIdentity {

    /** The checks in a row that join two listings: a minute apart, so 10 minutes from the first. */
    private static final int CHECKS = 11;
    private static final double MAX_PRICE_RATIO = 1.05;

    private final List<String> exchanges;
    private final CoinRules rules;
    /** By ticker, the sets of exchanges that stored links connect. */
    private final Map<String, List<Set<String>>> linked = new HashMap<>();
    /** Grows with every link. */
    private long version;
    /** The listings on their way to being joined, as of the latest check. */
    private Map<Pair, Run> runs = new HashMap<>();
    /** By ticker, the exchanges that listed it at the latest check. */
    private Map<String, Map<String, Quote>> listed = Map.of();
    /** The exchanges that had any listing since the start. */
    private final Set<String> seen = new HashSet<>();
    /** What was asked for since links or listings last changed. */
    private final Map<Listing, String> keys = new HashMap<>();
    private final Map<Listing, String> names = new HashMap<>();

    /** @param exchanges the first of them gives a joined coin its key */
    public CoinIdentity(List<String> exchanges, CoinRules rules) {
        this.exchanges = List.copyOf(exchanges);
        this.rules = rules;
    }

    public void load(Collection<CoinLink> stored) {
        stored.forEach(this::add);
        keys.clear();
        names.clear();
    }

    /** Once a minute, with every listing there is. Returns what was joined just now. */
    public List<CoinLink> compare(long nowMs, Map<Listing, Quote> listings) {
        // In the same order in every run, as what is joined is returned in it.
        Map<String, Map<String, Quote>> byTicker = new TreeMap<>();
        listings.forEach((listing, quote) -> byTicker
                .computeIfAbsent(listing.ticker(), ticker -> new TreeMap<>())
                .put(listing.exchange(), quote));
        listed = byTicker;
        listings.keySet().forEach(listing -> seen.add(listing.exchange()));

        List<CoinLink> joined = new ArrayList<>();
        Map<Pair, Run> going = new HashMap<>();
        byTicker.forEach((ticker, quotes) -> {
            if (quotes.size() < 2 || rules.separate().contains(ticker)) {
                return;
            }
            List<String> here = List.copyOf(quotes.keySet());
            for (int i = 0; i < here.size(); i++) {
                for (int j = i + 1; j < here.size(); j++) {
                    Pair pair = new Pair(ticker, here.get(i), here.get(j));
                    Quote quote = quotes.get(pair.exchange());
                    Quote other = quotes.get(pair.otherExchange());
                    if (same(ticker, pair.exchange(), pair.otherExchange())
                            || !close(quote.price(), other.price())) {
                        continue;
                    }
                    Run before = runs.get(pair);
                    Run run = before == null ? new Run(nowMs, 1)
                            : new Run(before.sinceMs(), before.checks() + 1);
                    if (run.checks() >= CHECKS && quote.lastTradeMs() >= run.sinceMs()
                            && other.lastTradeMs() >= run.sinceMs()) {
                        CoinLink link = new CoinLink(ticker, pair.exchange(), pair.otherExchange(),
                                Instant.ofEpochMilli(nowMs), quote.price(), other.price());
                        add(link);
                        joined.add(link);
                    } else {
                        going.put(pair, run);
                    }
                }
            }
        });
        runs = going;
        keys.clear();
        names.clear();
        return joined;
    }

    /** The checks so far do not count any more. */
    public void startOver() {
        runs = new HashMap<>();
    }

    /** Changes whenever a key may have. */
    public long version() {
        return version;
    }

    /** The same for joined ones. */
    public String key(Listing listing) {
        return keys.computeIfAbsent(listing, this::newKey);
    }

    /** "XYZ", or "XYZ (Bybit)" while another exchange lists a different XYZ. */
    public String name(Listing listing) {
        return names.computeIfAbsent(listing, this::newName);
    }

    /** False while an exchange that may list another XYZ has not been seen since the start. */
    public boolean isNameKnown(Listing listing) {
        return exchanges.stream().allMatch(other -> seen.contains(other)
                || same(listing.ticker(), listing.exchange(), other));
    }

    private String newKey(Listing listing) {
        Set<String> group = group(listing.ticker(), listing.exchange());
        String first = exchanges.stream().filter(group::contains).findFirst()
                .orElse(listing.exchange());
        return Listing.key(first, listing.ticker());
    }

    private String newName(Listing listing) {
        String ticker = listing.ticker();
        String exchange = listing.exchange();
        boolean another = listed.getOrDefault(ticker, Map.of()).keySet().stream()
                .anyMatch(other -> !same(ticker, exchange, other));
        if (!another) {
            return ticker;
        }
        return ticker + " (" + exchange.substring(0, 1).toUpperCase(Locale.ROOT)
                + exchange.substring(1) + ")";
    }

    private boolean same(String ticker, String exchange, String other) {
        return exchange.equals(other) || group(ticker, exchange).contains(other);
    }

    /** The exchanges on which the ticker is the same coin as on this one. */
    private Set<String> group(String ticker, String exchange) {
        if (rules.separate().contains(ticker)) {
            return Set.of(exchange);
        }
        if (rules.joined().contains(ticker)) {
            Set<String> all = new HashSet<>(exchanges);
            all.add(exchange);
            return all;
        }
        for (Set<String> group : linked.getOrDefault(ticker, List.of())) {
            if (group.contains(exchange)) {
                return group;
            }
        }
        return Set.of(exchange);
    }

    private void add(CoinLink link) {
        List<Set<String>> groups = linked.computeIfAbsent(link.ticker(), ticker -> new ArrayList<>());
        Set<String> merged = new HashSet<>(List.of(link.exchange(), link.otherExchange()));
        groups.removeIf(group -> {
            boolean touches = group.contains(link.exchange())
                    || group.contains(link.otherExchange());
            if (touches) {
                merged.addAll(group);
            }
            return touches;
        });
        groups.add(merged);
        version++;
    }

    /** Whether both prices are known and near enough to be of one coin. */
    private static boolean close(double price, double other) {
        return known(price) && known(other)
                && Math.max(price, other) <= MAX_PRICE_RATIO * Math.min(price, other);
    }

    private static boolean known(double price) {
        return price > 0 && Double.isFinite(price);
    }

    private record Pair(String ticker, String exchange, String otherExchange) {
    }

    /** Checks in a row at which the prices were close, and when the first of them was. */
    private record Run(long sinceMs, int checks) {
    }
}
