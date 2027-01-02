package com.itwillf.devweb;

import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Market;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.Venue;
import com.itwillf.core.status.ExchangeStatus;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.web.testing.FakeScanner;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Plays a made-up story over and over, one change every 2 seconds, and keeps the heartbeat going:
 * every phase and level, a new listing, volume without price, interrupted data and two rows merged.
 */
@Component
@ConditionalOnProperty(name = "demo", havingValue = "true")
class DemoFeed {

    private static final Logger log = LoggerFactory.getLogger(DemoFeed.class);
    private static final Duration STEP = Duration.ofSeconds(2);
    private static final List<String> BOTH = List.of("binance", "bybit");
    private static final List<String> BINANCE = List.of("binance");
    private static final List<String> BYBIT = List.of("bybit");

    /**
     * One change to one row. {@code row} tells apart the events of a story; {@code end} is null
     * while the event runs. {@code buySharePct} and {@code volume} may be null.
     */
    private record Change(String row, String coin, List<String> exchanges, Level level, Phase phase,
                          Direction direction, double pricePct, Double volume, Double buySharePct,
                          boolean newListing, boolean interrupted, EndReason end) {

        static Change of(String coin, Level level, Phase phase, Direction direction,
                         double pricePct, double volume, Double buySharePct) {
            return new Change(coin, coin, BOTH, level, phase, direction, pricePct, volume,
                    buySharePct, false, false, null);
        }

        Change on(List<String> exchanges) {
            return new Change(row, coin, exchanges, level, phase, direction, pricePct, volume,
                    buySharePct, newListing, interrupted, end);
        }

        Change row(String row) {
            return new Change(row, coin, exchanges, level, phase, direction, pricePct, volume,
                    buySharePct, newListing, interrupted, end);
        }

        Change listedJustNow() {
            return new Change(row, coin, exchanges, level, phase, direction, pricePct, volume,
                    buySharePct, true, interrupted, end);
        }

        Change interruptedData() {
            return new Change(row, coin, exchanges, level, phase, direction, pricePct, volume,
                    buySharePct, newListing, true, end);
        }

        Change ended(EndReason end) {
            return new Change(row, coin, exchanges, level, Phase.OVER, direction, pricePct, volume,
                    buySharePct, newListing, interrupted, end);
        }
    }

    private static final List<Change> STORY = story();

    private static List<Change> story() {
        var move = Level.MOVE;
        var alert = Level.ALERT;
        var building = Phase.BUILDING;
        var peaking = Phase.PEAKING;
        var fading = Phase.FADING;
        var up = Direction.UP;
        var down = Direction.DOWN;
        var none = Direction.NONE;
        return List.of(
                Change.of("ABC", move, building, down, -4.1, 6, 38.0).on(BYBIT),
                Change.of("XYZ", move, building, up, 7, 5, 68.0),
                Change.of("QRS", move, building, up, 5.2, 4, 51.0).on(BINANCE),
                Change.of("NEWCO", move, building, up, 24, 9, 63.0).on(BYBIT).listedJustNow(),
                Change.of("XYZ", alert, building, up, 18, 12, 70.0),
                Change.of("VOL", move, building, none, 0.4, 8, null).on(BINANCE),
                Change.of("ABC", move, fading, down, -4.1, 6, 45.0).on(BYBIT),
                Change.of("DUO", move, building, up, 6, 5, 60.0).on(BINANCE),
                Change.of("DUO", move, building, up, 6.4, 4, 58.0).on(BYBIT).row("DUO on Bybit"),
                Change.of("GAP", alert, building, down, -13, 11, 30.0),
                // The two rows for DUO turn out to be one coin: one is merged into the other.
                Change.of("DUO", move, building, up, 6.4, 4, 58.0).on(BYBIT).row("DUO on Bybit")
                        .ended(EndReason.MERGED),
                Change.of("DUO", move, peaking, up, 8, 7, 59.0),
                Change.of("XYZ", alert, peaking, up, 26, 19, 66.0),
                Change.of("GAP", alert, peaking, down, -15, 9, 33.0).interruptedData(),
                Change.of("QRS", move, peaking, up, 6.1, 5, 52.0).on(BINANCE),
                Change.of("XYZ", alert, fading, up, 15, 8, 52.0),
                Change.of("VOL", move, fading, none, 0.6, 4, null).on(BINANCE),
                Change.of("GAP", alert, peaking, down, -15, 9, 33.0).interruptedData()
                        .ended(EndReason.DATA_LOST),
                Change.of("ABC", move, fading, down, -2.2, 2, 49.0).on(BYBIT).ended(EndReason.QUIET),
                Change.of("XYZ", alert, fading, up, 9, 3, 47.0).ended(EndReason.QUIET));
    }

    /** What a row keeps from one change to the next. */
    private record Row(UUID id, Instant startedAt, Instant alertedAt, double peakPct) {
    }

    private final FakeScanner scanner;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("demo-feed").daemon().factory());
    // Used by the timer's thread only.
    private final Map<String, Row> rows = new HashMap<>();
    private int next;

    DemoFeed(FakeScanner scanner) {
        this.scanner = scanner;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        timer.scheduleWithFixedDelay(this::step, 0, STEP.toMillis(), TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
    }

    private void step() {
        try {
            Instant now = Instant.now();
            scanner.heartbeat(new ScannerStatus(now, 2914,
                    List.of(new ExchangeStatus("binance", true), new ExchangeStatus("bybit", true))));
            if (next == STORY.size()) {
                next = 0;
                rows.clear(); // the story starts again as new events
            }
            scanner.publish(List.of(event(STORY.get(next++), now)));
        } catch (RuntimeException e) {
            // Thrown on, it would end the schedule.
            log.warn("The demo feed could not publish", e);
        }
    }

    private Event event(Change c, Instant now) {
        Row before = rows.get(c.row());
        Row row = new Row(
                before == null ? UUID.randomUUID() : before.id(),
                before == null ? now : before.startedAt(),
                before != null && before.alertedAt() != null ? before.alertedAt()
                        : c.level() == Level.ALERT ? now : null,
                before == null || Math.abs(c.pricePct()) > Math.abs(before.peakPct())
                        ? c.pricePct() : before.peakPct());
        rows.put(c.row(), row);
        List<Venue> venues = c.exchanges().stream()
                .map(exchange -> new Venue(exchange, c.coin() + "USDT", c.pricePct(), c.volume(),
                        url(exchange, c.coin())))
                .toList();
        return new Event(
                row.id(), 0, c.coin(), c.level(), c.phase(), c.direction(), headline(c),
                row.startedAt(), row.startedAt(), row.alertedAt(), now,
                c.end() == null ? null : now, c.end(), 2.0, 2.0 * (1 + c.pricePct() / 100),
                c.pricePct(), row.peakPct(), c.volume(), 300, c.buySharePct(), 5.0,
                venues, new Market(0.1, 0.3, 0.2), venues.getFirst().url(),
                c.newListing() ? row.startedAt().minus(Duration.ofMinutes(12)) : null,
                c.interrupted());
    }

    /** The templates of intent/spec.md, 7.6. */
    private static String headline(Change c) {
        Double buyers = c.buySharePct();
        String template = switch (c.direction()) {
            case UP -> buyers != null && buyers >= 55 ? "\uD83D\uDD3A Unusual buying on " : "\uD83D\uDD3A Sharp rise on ";
            case DOWN -> buyers != null && 100 - buyers >= 55
                    ? "\uD83D\uDD3B Unusual selling on " : "\uD83D\uDD3B Sharp drop on ";
            case NONE -> "\uD83D\uDD39 Unusual volume on ";
        };
        return template + c.coin();
    }

    private static String url(String exchange, String coin) {
        return exchange.equals("binance")
                ? "https://www.binance.com/en/trade/" + coin + "_USDT"
                : "https://www.bybit.com/trade/spot/" + coin + "/USDT";
    }
}
