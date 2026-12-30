package com.itwillf.scanner.replay;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
import com.itwillf.scanner.detect.Failures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which tickers two exchanges both have, which of them their prices joined during a replay, and how
 * far apart the prices of the others were.
 */
public final class Joins {

    private final String exchange;
    private final String other;
    private final CoinRules rules;
    /** What both had at any check, by ticker. */
    private final Map<String, Compared> compared = new TreeMap<>();
    private final Map<String, CoinLink> links = new TreeMap<>();
    /** The tickers that were joined before the replay. */
    private final Set<String> given = new HashSet<>();

    /** The checks at which both prices were known. */
    private static final class Compared {
        int minutes;
        double price = Double.NaN;
        double otherPrice = Double.NaN;
        double leastPct = Double.POSITIVE_INFINITY;
        double mostPct = Double.NEGATIVE_INFINITY;

        void add(double one, double another) {
            if (!(one > 0) || !(another > 0)) {
                return;
            }
            minutes++;
            price = one;
            otherPrice = another;
            double pct = 100 * (another / one - 1);
            leastPct = Math.min(leastPct, pct);
            mostPct = Math.max(mostPct, pct);
        }
    }

    /** @param other comes after {@code exchange} in the alphabet, as in {@link CoinLink} */
    Joins(String exchange, String other, CoinRules rules) {
        this.exchange = exchange;
        this.other = other;
        this.rules = rules;
    }

    void given(Collection<CoinLink> stored) {
        stored.forEach(link -> {
            links.put(link.ticker(), link);
            given.add(link.ticker());
        });
    }

    void joined(CoinLink link) {
        links.put(link.ticker(), link);
    }

    /** To be called for each check, with every listing. */
    void compared(Map<Listing, Quote> listings) {
        listings.forEach((listing, quote) -> {
            if (listing.exchange().equals(exchange)) {
                Quote another = listings.get(new Listing(other, listing.ticker()));
                if (another != null) {
                    compared.computeIfAbsent(listing.ticker(), ticker -> new Compared())
                            .add(quote.price(), another.price());
                }
            }
        });
    }

    // Text

    String text() {
        List<CoinLink> joined = links.values().stream().filter(link -> !given.contains(link.ticker())).toList();
        List<String> left = compared.keySet().stream().filter(ticker -> !links.containsKey(ticker)).toList();
        List<String> ruled = left.stream().filter(this::isJoinedByRule).toList();
        List<String> apart = left.stream().filter(ticker -> !isJoinedByRule(ticker)).toList();
        var text = new StringBuilder();
        text.append("\nOn ").append(exchange).append(" and ").append(other).append(": ").append(compared.size())
                .append(" tickers\n");
        text.append("  joined by their prices: ").append(joined.size()).append('\n');
        joined.forEach(link -> text.append(String.format(Locale.ROOT, "    %s  %-14s  %.6g and %.6g\n",
                minute(link.joinedAt()), Failures.printable(link.ticker()), link.price(), link.otherPrice())));
        text.append("  joined before the start: ").append(given.size()).append('\n');
        text.append("  joined by coins.yml: ").append(ruled.size()).append('\n');
        text.append("  not joined: ").append(apart.size()).append('\n');
        apart.forEach(ticker -> append(text, ticker, compared.get(ticker)));
        return text.toString();
    }

    private boolean isJoinedByRule(String ticker) {
        return rules.joined().contains(ticker) && !rules.separate().contains(ticker);
    }

    private void append(StringBuilder text, String ticker, Compared of) {
        text.append(String.format(Locale.ROOT, "    %-14s  ", Failures.printable(ticker)));
        if (of.minutes == 0) {
            text.append("never with a price on both");
        } else {
            text.append(String.format(Locale.ROOT, "%s %+.1f%% to %+.1f%% away in %d minutes, lately %.6g and %.6g",
                    other, of.leastPct, of.mostPct, of.minutes, of.price, of.otherPrice));
        }
        text.append(rules.separate().contains(ticker) ? "; kept apart by coins.yml\n" : "\n");
    }

    /** Such as 2026-12-26 14:05. */
    static String minute(Instant time) {
        return time.truncatedTo(ChronoUnit.MINUTES).toString().substring(0, 16).replace('T', ' ');
    }

    // CSV

    private static String header(String exchange, String other) {
        // The ticker is last, because it may contain anything.
        return "joined_at," + exchange + "_price," + other
                + "_price,minutes,least_difference_pct,most_difference_pct,ticker";
    }

    /**
     * One line for each ticker that both have. The prices are those at which it was joined, or the last
     * ones if it was not. Those joined before the start are among them.
     */
    void write(Path file) throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add(header(exchange, other));
        var tickers = new TreeMap<String, Compared>(compared);
        links.keySet().forEach(ticker -> tickers.putIfAbsent(ticker, new Compared()));
        tickers.forEach((ticker, of) -> {
            CoinLink link = links.get(ticker);
            lines.add(String.join(",", link == null ? "" : link.joinedAt().toString(),
                    text(link == null ? of.price : link.price()),
                    text(link == null ? of.otherPrice : link.otherPrice()),
                    String.valueOf(of.minutes), percent(of, of.leastPct), percent(of, of.mostPct),
                    Failures.printable(ticker)));
        });
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    private static String text(double price) {
        return Double.isNaN(price) ? "" : String.valueOf(price);
    }

    private static String percent(Compared of, double value) {
        return of.minutes == 0 ? "" : String.format(Locale.ROOT, "%.2f", value);
    }

    /** What was joined, from a file of {@link #write}. */
    public static List<CoinLink> read(Path file, String exchange, String other) throws IOException {
        List<String> lines = Files.readAllLines(file);
        if (lines.isEmpty() || !lines.getFirst().equals(header(exchange, other))) {
            throw new IllegalArgumentException(file + " is not a file of joins of " + exchange + " and " + other);
        }
        return lines.stream().skip(1).map(line -> line.split(",", 7)).filter(fields -> !fields[0].isEmpty())
                .map(fields -> new CoinLink(fields[6], exchange, other, Instant.parse(fields[0]),
                        Double.parseDouble(fields[1]), Double.parseDouble(fields[2])))
                .toList();
    }
}
