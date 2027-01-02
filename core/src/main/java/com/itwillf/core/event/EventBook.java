package com.itwillf.core.event;

import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Turns the detections of one exchange into one event per coin, and follows each until it is over
 * (intent/spec.md, 7.3 and 7.4). Time comes from the seconds themselves. Not thread-safe.
 */
public final class EventBook {

    /** For this long after its end an event may reopen, and its start still counts. */
    private static final long AFTER_END_MS = 30 * 60_000;
    private static final Comparator<Detection> STRONGEST_FIRST =
            Comparator.comparingDouble(Detection::strength).reversed();

    private final String exchange;
    private final DetectionSettings settings;
    private final Supplier<UUID> ids;
    private final AlertBar alertBar;
    /** Open ones, and those that were over not long ago. The last to open or reopen is last. */
    private final List<CoinEvent> events = new ArrayList<>();
    /** The latest second of any connection. */
    private long nowMs = Long.MIN_VALUE;

    public EventBook(String exchange, DetectionSettings settings, Supplier<UUID> ids) {
        this.exchange = exchange;
        this.settings = settings;
        this.ids = ids;
        alertBar = new AlertBar(settings);
    }

    /** Open events, and those that ended within the past hour, whose alerts count for the bar. */
    public void resume(List<TrackedEvent> recent) {
        recent.stream()
                .sorted(Comparator.comparing((TrackedEvent stored) -> stored.event().endedAt(),
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(this::resume);
    }

    private void resume(TrackedEvent stored) {
        Event event = stored.event();
        if (event.venues().stream().noneMatch(venue -> venue.exchange().equals(exchange))) {
            return;
        }
        nowMs = Math.max(nowMs, event.updatedAt().toEpochMilli());
        if (event.alertedAt() != null) {
            alertBar.add(event.alertedAt().toEpochMilli());
        }
        if (event.endReason() == null || isHeldAfterEnd(event.endReason())) {
            events.add(new CoinEvent(stored));
        }
    }

    /** An event that was replaced leaves everything to the one that replaced it. */
    private static boolean isHeldAfterEnd(EndReason reason) {
        return reason == EndReason.QUIET || reason == EndReason.DATA_LOST;
    }

    /**
     * Everything that must be published after this second. To be called for every closed second of
     * every connection, which may be a little apart.
     */
    public List<TrackedEvent> second(long endMs, List<Detection> detections, Prices prices) {
        nowMs = Math.max(nowMs, endMs);
        events.removeIf(event -> event.isOverSince(nowMs - AFTER_END_MS));
        events.forEach(event -> event.follow(nowMs, prices));
        detections.stream().sorted(STRONGEST_FIRST)
                .filter(detection -> nowMs - detection.atMs() < CoinEvent.QUIET_MS)
                .forEach(detection -> handle(detection, prices));

        List<TrackedEvent> changed = new ArrayList<>();
        for (CoinEvent event : events) {
            promote(event, () -> event.promoteBySize(settings.alertMove(), nowMs, prices));
            event.endIfQuiet(nowMs);
            TrackedEvent report = event.report(nowMs, prices);
            if (report != null) {
                changed.add(report);
            }
        }
        events.removeIf(event -> !event.isOpen() && !isHeldAfterEnd(event.endReason()));
        return changed;
    }

    public int openEvents() {
        return (int) events.stream().filter(CoinEvent::isOpen).count();
    }

    private void handle(Detection detection, Prices prices) {
        String coin = detection.coin();
        Direction direction = CoinEvent.directionOf(detection);
        boolean opens = detection.strength() >= settings.pageBar();
        CoinEvent open = latest(coin, CoinEvent::isOpen);
        if (open != null) {
            open.detected(detection.atMs());
        }

        // Its newest move, which may be over, decides what counts as the other way.
        CoinEvent move = open != null && open.direction() != Direction.NONE ? open
                : latest(coin, event -> event.direction() != Direction.NONE);
        if (move != null && move.isAgainst(direction)) {
            if (!move.isOpen()) {
                move.replaceUnknownLead(detection.pair(), nowMs, prices);
            }
            if (!opens || !move.isPastStartBy(minMove(detection))) {
                return;
            }
            if (open == null || open == move) {
                Map<String, Double> startPrices = move.startPrices(detection.pair(), prices);
                Detection beyond = CoinEvent.beyondStart(detection, direction,
                        startPrices.get(detection.pair().symbol()), prices);
                if (beyond.strength() < settings.pageBar()) {
                    return;
                }
                forgetMoves(coin);
                if (open != null) {
                    open.end(EndReason.OPPOSITE_MOVE, nowMs);
                }
                add(new CoinEvent(ids.get(), beyond, move.pastStartMs(), startPrices, true, nowMs,
                        prices), beyond, prices);
                return;
            }
        }

        if (open != null) {
            Detection counted = open.counted(detection, prices);
            open.add(counted, nowMs, prices);
            if (move != open && move != null && move.isAgainst(open.direction())) {
                forgetMoves(coin);
            }
            promote(open, counted, prices);
        } else if (opens) {
            CoinEvent again = latest(coin, event -> isMoreOf(event, detection, direction));
            if (again != null) {
                events.remove(again);
                events.add(again);
                again.reopen(detection, nowMs, prices);
                promote(again, detection, prices);
            } else if (detection.startPrice() > 0) {
                add(new CoinEvent(ids.get(), detection, detection.startMs(),
                        startPrices(detection, prices), false, nowMs, prices), detection, prices);
            }
        }
    }

    /** Those that are over, once the price moved the other way. */
    private void forgetMoves(String coin) {
        events.removeIf(event -> !event.isOpen() && event.coin().equals(coin)
                && event.direction() != Direction.NONE);
    }

    private CoinEvent latest(String coin, Predicate<CoinEvent> condition) {
        for (CoinEvent event : events.reversed()) {
            if (event.coin().equals(coin) && condition.test(event)) {
                return event;
            }
        }
        return null;
    }

    private static boolean isMoreOf(CoinEvent over, Detection detection, Direction direction) {
        return over.endReason() == EndReason.QUIET && (over.direction() == Direction.NONE
                ? detection.volume() : over.direction() == direction);
    }

    private void add(CoinEvent event, Detection detection, Prices prices) {
        events.add(event);
        promote(event, detection, prices);
    }

    private void promote(CoinEvent event, Detection detection, Prices prices) {
        promote(event, () -> event.promote(detection, alertBar.current(nowMs), nowMs, prices));
    }

    private void promote(CoinEvent event, Runnable rule) {
        Level before = event.level();
        rule.run();
        if (event.level() != before) {
            alertBar.add(nowMs);
        }
    }

    /** Of all pairs of the coin, as far as known. */
    private static Map<String, Double> startPrices(Detection detection, Prices prices) {
        Map<String, Double> startPrices = new HashMap<>();
        for (Instrument pair : prices.pairsOf(detection.coin())) {
            double price = prices.priceAt(pair, detection.startMs());
            if (price > 0) {
                startPrices.put(pair.symbol(), price);
            }
        }
        startPrices.put(detection.pair().symbol(), detection.startPrice());
        return startPrices;
    }

    /** The least change that counts as a move in the detection's window. */
    private double minMove(Detection detection) {
        Window window = settings.windows().stream()
                .filter(candidate -> candidate.seconds() == detection.windowSeconds())
                .findFirst().orElseThrow();
        boolean leader = detection.coin().equals(MarketSince.BTC)
                || detection.coin().equals(MarketSince.ETH);
        return leader ? window.minMoveLeader() : window.minMove();
    }
}
