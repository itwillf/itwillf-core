package com.itwillf.scanner.replay;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.coin.Listing;
import com.itwillf.core.coin.Quote;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.event.Venue;
import com.itwillf.scanner.detect.CoinsFile;
import com.itwillf.scanner.detect.Failures;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * What a replay found, as text and as CSV. Times are in UTC. An event counts for the day on which it
 * was detected, and its alert for the day on which it became one. With two exchanges, it counts for
 * those that it names at last.
 */
public final class ReplayReport {

    /** Longer than an event waits before it reports a new strength. */
    private static final long SCORES_KEPT_MS = 5_000;
    /** How far apart the detections of two exchanges may be if one makes the other stronger. */
    private static final long CONFIRMS_MS = 60_000;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final List<Column> COLUMNS = List.of(
            new Column("detected_at", found -> found.last.detectedAt()),
            new Column("alerted_at", found -> found.last.alertedAt()),
            new Column("started_at", found -> found.last.startedAt()),
            new Column("ended_at", found -> found.last.endedAt()),
            new Column("duration_s", found -> found.last.endedAt() == null ? null
                    : Duration.between(found.last.startedAt(), found.last.endedAt()).toSeconds()),
            new Column("end_reason", found -> found.last.endReason()),
            new Column("coin", found -> found.last.coin()),
            new Column("pair", found -> found.last.venues().getFirst().pair()),
            new Column("level", found -> found.last.level()),
            new Column("direction", found -> found.last.direction()),
            new Column("window_s", found -> found.last.windowSeconds()),
            new Column("change_at_detection_pct", found -> decimal(found.first.priceChangePct())),
            new Column("change_at_alert_pct", found -> found.alerted == null ? null
                    : decimal(found.alerted.priceChangePct())),
            new Column("peak_change_pct", found -> decimal(found.last.peakPriceChangePct())),
            new Column("last_change_pct", found -> decimal(found.last.priceChangePct())),
            new Column("volume_multiple", found -> decimal(found.last.volumeMultiple())),
            new Column("buy_share_pct", found -> decimal(found.last.buySharePct())),
            new Column("strength", found -> decimal(found.last.strength())),
            new Column("price_score", found -> decimal(found.priceScore)),
            new Column("volume_score", found -> decimal(found.volumeScore)),
            new Column("market_change_pct", found -> found.last.market() == null ? null
                    : decimal(found.last.market().medianChangePct())),
            new Column("btc_change_pct", found -> found.last.market() == null ? null
                    : decimal(found.last.market().btcChangePct())),
            new Column("listed_at", found -> found.last.listedAt()),
            new Column("venues", found -> found.last.venues().stream().map(Venue::pair)
                    .collect(Collectors.joining(" "))),
            new Column("headline", found -> found.last.headline()));
    /** Only with two exchanges. */
    private static final List<Column> EXCHANGE_COLUMNS = List.of(
            new Column("exchanges", found -> String.join(" ", exchanges(found.last))),
            new Column("exchanges_at_alert", found -> found.alerted == null ? null
                    : String.join(" ", exchanges(found.alerted))));

    private record Column(String name, Function<Found, Object> value) {
    }

    /** One event as it was first reported, when it became an alert, and at last. */
    private static final class Found {
        final Event first;
        Event alerted;
        Event last;
        /** Of the detection that gave it its strength; null if only a part of its change counted. */
        Double priceScore;
        Double volumeScore;

        Found(Event first) {
            this.first = first;
        }

        int window() {
            return last.windowSeconds();
        }

        boolean isPrice() {
            return last.direction() != Direction.NONE;
        }
    }

    private final Map<UUID, Found> events = new LinkedHashMap<>();
    private final List<String> exchanges;
    private final CoinsFile.Coins coins;
    /** Null with a single exchange. */
    private final Joins joins;
    private MarketWatch watch;
    private double secondExchangeBonus;
    /** What {@link #compared} saw last. */
    private Map<Listing, Quote> listings = Map.of();
    /** The latest of each ticker, on any exchange. */
    private final Map<String, Deque<Detection>> detections = new HashMap<>();
    private final AtomicLong lastId = new AtomicLong();

    /** @param exchanges one or two, in the scanner's order */
    public ReplayReport(List<String> exchanges) {
        this.exchanges = List.copyOf(exchanges);
        coins = CoinsFile.read(Set.copyOf(exchanges));
        joins = exchanges.size() < 2 ? null
                : new Joins(exchanges.getFirst(), exchanges.getLast(), rules());
    }

    private CoinRules rules() {
        return new CoinRules(coins.joined(), coins.separate());
    }

    /**
     * A new detection that reports here. The same input and settings always give the same events.
     *
     * @param links what is joined from the start
     */
    public MarketWatch watch(DetectionSettings settings, List<CoinLink> links) {
        secondExchangeBonus = settings.secondExchangeBonus();
        var tables = new LinkedHashMap<String, CoinTable>();
        exchanges.forEach(exchange -> tables.put(exchange, coins.byExchange().get(exchange)));
        watch = new MarketWatch(tables, rules(), settings, () -> new UUID(0, lastId.incrementAndGet()),
                this::changed, this::joined, this::detected);
        if (!links.isEmpty()) {
            joins.given(links);
            watch.resume(List.of(), links);
        }
        return watch;
    }

    private void joined(CoinLink link) {
        joins.joined(link);
    }

    /** To be called after every second or so. Looks at the prices of both exchanges once a minute. */
    public void compared() {
        if (joins != null && watch.listings() != listings) {
            listings = watch.listings();
            joins.compared(listings);
        }
    }

    void detected(Detection detection) {
        Deque<Detection> latest = detections.computeIfAbsent(ticker(detection), ticker -> new ArrayDeque<>());
        while (!latest.isEmpty() && latest.getFirst().atMs() < detection.atMs() - SCORES_KEPT_MS - CONFIRMS_MS) {
            latest.removeFirst();
        }
        latest.addLast(detection);
    }

    void changed(TrackedEvent report) {
        Event event = report.event();
        Found found = events.computeIfAbsent(event.id(), id -> new Found(event));
        if (found.last == null || found.last.strength() != event.strength()) {
            found.priceScore = null;
            found.volumeScore = null;
            String ticker = report.memory().ticker();
            Detection detection = detectionOf(ticker == null ? event.coin() : ticker, event.strength());
            if (detection != null) {
                found.priceScore = detection.priceScore();
                found.volumeScore = detection.volumeScore();
            }
        }
        if (found.alerted == null && event.alertedAt() != null) {
            found.alerted = event;
        }
        found.last = event;
    }

    private String ticker(Detection detection) {
        return coins.byExchange().get(detection.pair().exchange()).ticker(detection.coin());
    }

    /** Null if there is none, as when only a part of the change counted. */
    private Detection detectionOf(String ticker, double strength) {
        Deque<Detection> latest = detections.getOrDefault(ticker, new ArrayDeque<>());
        List<Detection> recent = latest.stream()
                .filter(detection -> detection.atMs() >= latest.getLast().atMs() - SCORES_KEPT_MS).toList();
        return recent.stream().filter(detection -> detection.strength() == strength).findFirst()
                .or(() -> recent.stream().filter(detection -> latest.stream()
                        .anyMatch(other -> isWithBonus(detection, other, strength))).findFirst())
                .orElse(null);
    }

    /** Whether it has this strength because the other one confirms it. Reckoned as EventBook does. */
    private boolean isWithBonus(Detection detection, Detection other, double strength) {
        return !detection.pair().exchange().equals(other.pair().exchange())
                && Math.abs(detection.atMs() - other.atMs()) <= CONFIRMS_MS
                && detection.strength() + secondExchangeBonus * Math.min(detection.strength(), other.strength())
                        == strength;
    }

    /** Those that the event names. */
    private static List<String> exchanges(Event event) {
        return event.venues().stream().map(Venue::exchange).distinct().sorted().toList();
    }

    // Text

    /** Of every day that this period touches, also those without events. {@code to} is excluded. */
    public String text(Instant from, Instant to) {
        List<LocalDate> days = day(from).datesUntil(day(to.minusMillis(1)).plusDays(1)).toList();
        List<Integer> windows = events.values().stream().map(Found::window).distinct().sorted().toList();
        var text = new StringBuilder();
        text.append("Events from ").append(Joins.minute(from)).append(" to ").append(Joins.minute(to)).append(" UTC\n");
        for (LocalDate day : days) {
            Counts counts = new Counts(
                    events.values().stream().filter(found -> day(found.first.detectedAt()).equals(day)).toList(),
                    events.values().stream().filter(found -> found.alerted != null
                            && day(found.alerted.alertedAt()).equals(day)).toList());
            text.append('\n').append(day);
            appendPart(text, day, from, to);
            text.append('\n');
            append(text, counts, windows);
            append(text, counts.alerts);
        }
        text.append("\nAll days\n");
        append(text, new Counts(List.copyOf(events.values()),
                events.values().stream().filter(found -> found.alerted != null).toList()), windows);
        appendMedians(text, days.stream().filter(day -> isWhole(day, from, to)).toList());
        if (joins != null) {
            text.append(joins.text());
        }
        return text.toString();
    }

    private record Counts(List<Found> events, List<Found> alerts) {
    }

    private static Instant start(LocalDate day) {
        return day.atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static boolean isWhole(LocalDate day, Instant from, Instant to) {
        return !from.isAfter(start(day)) && !to.isBefore(start(day.plusDays(1)));
    }

    /** A day that is not whole should not be compared with the others. */
    private static void appendPart(StringBuilder text, LocalDate day, Instant from, Instant to) {
        if (isWhole(day, from, to)) {
            return;
        }
        text.append(" (partial:");
        if (from.isAfter(start(day))) {
            text.append(" from ").append(Joins.minute(from).substring(11));
        }
        if (to.isBefore(start(day.plusDays(1)))) {
            text.append(" until ").append(Joins.minute(to).substring(11));
        }
        text.append(')');
    }

    private void append(StringBuilder text, Counts counts, List<Integer> windows) {
        text.append("  %-8s%7s%7s%7s".formatted("", "all", "price", "volume"));
        windows.forEach(window -> text.append("%7s".formatted(window + " s")));
        if (joins != null) {
            exchanges.forEach(exchange -> text.append("  only ").append(exchange));
            text.append("  both");
        }
        text.append("  busiest hour\n");
        append(text, "events", counts.events, windows, found -> found.first.detectedAt());
        append(text, "alerts", counts.alerts, windows, found -> found.alerted.alertedAt());
        long merged = counts.events.stream().filter(found -> found.last.endReason() == EndReason.MERGED).count();
        if (merged > 0) {
            text.append("  ").append(merged).append(merged == 1 ? " of the events was" : " of the events were")
                    .append(" merged into another one\n");
        }
    }

    private void append(StringBuilder text, String name, List<Found> of, List<Integer> windows,
                        Function<Found, Instant> time) {
        long price = of.stream().filter(Found::isPrice).count();
        text.append("  %-8s%7d%7d%7d".formatted(name, of.size(), price, of.size() - price));
        for (int window : windows) {
            text.append("%7d".formatted(of.stream().filter(found -> found.window() == window).count()));
        }
        if (joins != null) {
            for (String exchange : exchanges) {
                text.append(("%" + ("  only " + exchange).length() + "d").formatted(of.stream()
                        .filter(found -> exchanges(found.last).equals(List.of(exchange))).count()));
            }
            text.append("%6d".formatted(of.stream().filter(found -> exchanges(found.last).size() > 1).count()));
        }
        Map<Instant, Long> hours = of.stream().collect(Collectors.groupingBy(
                found -> time.apply(found).truncatedTo(ChronoUnit.HOURS), Collectors.counting()));
        hours.entrySet().stream()
                .max(Map.Entry.<Instant, Long>comparingByValue()
                        .thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder())))
                .ifPresent(busiest -> text.append("  ").append(Joins.minute(busiest.getKey()))
                        .append(" with ").append(busiest.getValue()));
        text.append('\n');
    }

    private void append(StringBuilder text, List<Found> alerts) {
        alerts.stream().sorted(Comparator.comparing(found -> found.alerted.alertedAt())).forEach(found -> {
            Event last = found.last;
            text.append(String.format(Locale.ROOT, "  %s  %-10s %+7.1f%%, at most %+7.1f%%  %7s  strength %5.1f  %s%s\n",
                    TIME.format(last.alertedAt()), Failures.printable(last.coin()), found.alerted.priceChangePct(),
                    last.peakPriceChangePct(), last.volumeMultiple() == null ? "-"
                            : String.format(Locale.ROOT, "%.1fx", last.volumeMultiple()),
                    last.strength(),
                    joins == null ? "" : "%-13s  ".formatted(String.join(" ", exchanges(last))),
                    Failures.printable(last.headline())));
        });
    }

    private void appendMedians(StringBuilder text, List<LocalDate> days) {
        if (days.isEmpty()) {
            return;
        }
        text.append("  median whole day: ")
                .append(median(days, found -> found.first.detectedAt())).append(" events, ")
                .append(median(days, found -> found.alerted == null ? null : found.alerted.alertedAt()))
                .append(" alerts\n");
    }

    private double median(List<LocalDate> days, Function<Found, Instant> time) {
        long[] counts = days.stream().mapToLong(day -> events.values().stream().map(time)
                .filter(at -> at != null && day(at).equals(day)).count()).sorted().toArray();
        return (counts[(counts.length - 1) / 2] + counts[counts.length / 2]) / 2.0;
    }

    // CSV

    /** One line for each event, in the order in which they were detected. */
    public void write(Path file) throws IOException {
        List<Column> columns = new ArrayList<>(COLUMNS);
        if (joins != null) {
            columns.addAll(EXCHANGE_COLUMNS);
        }
        List<String> lines = new ArrayList<>();
        lines.add(columns.stream().map(Column::name).collect(Collectors.joining(",")));
        for (Found found : events.values()) {
            lines.add(columns.stream().map(column -> quoted(column.value().apply(found)))
                    .collect(Collectors.joining(",")));
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    /** The tickers that both exchanges have, for another replay to start with. */
    public void writeJoins(Path file) throws IOException {
        joins.write(file);
    }

    private static String quoted(Object value) {
        String text = value == null ? "" : Failures.printable(value.toString());
        return text.contains(",") || text.contains("\"") ? '"' + text.replace("\"", "\"\"") + '"' : text;
    }

    // Helpers

    private static LocalDate day(Instant time) {
        return LocalDate.ofInstant(time, ZoneOffset.UTC);
    }

    private static String decimal(Double value) {
        return value == null ? null : String.format(Locale.ROOT, "%.2f", value);
    }
}
