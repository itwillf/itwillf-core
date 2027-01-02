package com.itwillf.core.event;

import com.itwillf.core.coin.CoinIdentity;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Turns the detections of all exchanges into one event per coin, and follows each until it is over
 * (intent/spec.md, 7.3 and 7.4). Time comes from the seconds themselves. Not thread-safe.
 */
public final class EventBook {

    /** For this long after its end an event may reopen, and its start still counts. */
    private static final long AFTER_END_MS = 30 * 60_000;
    private static final Comparator<Detection> STRONGEST_FIRST =
            Comparator.comparingDouble(Detection::strength).reversed();
    /** The older of two events goes on when their coins are joined. */
    private static final Comparator<CoinEvent> OLDEST_FIRST =
            Comparator.comparingLong(CoinEvent::startMs).thenComparingLong(CoinEvent::detectedMs);
    /** An exchange that was last heard of longer ago may be down, though nobody has noticed. */
    private static final long HEARD_MS = 15_000;
    private static final long SECOND_MS = 1_000;

    private final DetectionSettings settings;
    private final Coins coins;
    private final Supplier<UUID> ids;
    private final AlertBar alertBar;
    private final RecentMoves recentMoves = new RecentMoves();
    /** Open ones, and those that were over not long ago. The last to open or reopen is last. */
    private final List<CoinEvent> events = new ArrayList<>();
    /** The latest second of any connection. */
    private long nowMs = Long.MIN_VALUE;
    /** The identities for which no two open events are about the same coin. */
    private long mergedVersion = -1;

    /** @param coins of each exchange, in order; prices name coins by the key that identity gives */
    public EventBook(DetectionSettings settings, CoinIdentity identity, Map<String, CoinTable> coins,
                     Supplier<UUID> ids) {
        this.coins = new Coins(identity, coins, settings);
        this.settings = settings;
        this.ids = ids;
        alertBar = new AlertBar(settings);
    }

    /** Open events, and those that ended within the past hour, whose alerts count for the bar. */
    public void resume(List<TrackedEvent> recent) {
        mergedVersion = -1;
        Set<Instant> alerts = new HashSet<>();
        recent.stream().map(TrackedEvent::event)
                .filter(event -> event.endReason() != EndReason.MERGED && event.alertedAt() != null)
                .forEach(event -> alerts.add(event.alertedAt()));
        recent.stream()
                // Its alert went to the one that took it in, and counts once.
                .filter(stored -> stored.event().endReason() != EndReason.MERGED
                        || !alerts.contains(stored.event().alertedAt()))
                .sorted(Comparator.comparing((TrackedEvent stored) -> stored.event().endedAt(),
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .forEach(this::resume);
    }

    private void resume(TrackedEvent stored) {
        Event event = stored.event();
        if (event.venues().stream().noneMatch(venue -> coins.isWatched(venue.exchange()))) {
            return;
        }
        nowMs = Math.max(nowMs, event.updatedAt().toEpochMilli());
        if (event.alertedAt() != null) {
            alertBar.add(event.alertedAt().toEpochMilli());
        }
        if (event.endReason() == null || isHeldAfterEnd(event.endReason())) {
            events.add(new CoinEvent(stored, coins));
        }
    }

    /** An event that was replaced leaves everything to the one that replaced it. */
    private static boolean isHeldAfterEnd(EndReason reason) {
        return reason == EndReason.QUIET || reason == EndReason.DATA_LOST;
    }

    /**
     * Everything that must be published after this second. To be called for every closed second of
     * every connection, which may be a little apart.
     *
     * @param prices of all exchanges, by the coins' keys
     */
    public List<TrackedEvent> second(long endMs, List<Detection> detections, Prices prices) {
        nowMs = Math.max(nowMs, endMs);
        events.removeIf(event -> event.isOverSince(nowMs - AFTER_END_MS));
        events.forEach(CoinEvent::identify);
        events.forEach(event -> event.follow(nowMs, prices));
        mergeJoined(prices);
        List<Detection> inTime = detections.stream()
                .filter(detection -> nowMs - detection.atMs() < CoinEvent.QUIET_MS).toList();
        inTime.forEach(detection -> recentMoves.add(coins.listingOf(detection), detection));
        inTime.stream().map(this::counted).sorted(STRONGEST_FIRST)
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

    /** Two open events can only come to be about one coin by a new link, or a restart after it. */
    private void mergeJoined(Prices prices) {
        if (mergedVersion == coins.version()) {
            return;
        }
        mergedVersion = coins.version();
        Map<String, CoinEvent> oldest = new HashMap<>();
        for (CoinEvent event : events.stream().filter(CoinEvent::isOpen).sorted(OLDEST_FIRST).toList()) {
            CoinEvent older = oldest.putIfAbsent(event.key(), event);
            if (older != null) {
                older.takeIn(event, nowMs, prices);
                event.end(EndReason.MERGED, nowMs);
            }
        }
    }

    /**
     * With its price for one unit of the coin, and stronger if another exchange confirms it. An
     * earlier detection never counts again: the price may have come back since.
     */
    private Detection counted(Detection detection) {
        Instrument pair = detection.pair();
        OptionalDouble other = confirming(detection);
        double bonus = other.isEmpty() ? 0 : settings.secondExchangeBonus()
                * Math.min(detection.strength(), other.getAsDouble());
        return detection.with(detection.startPrice() / coins.units(pair.exchange(), pair.base()),
                detection.strength() + bonus);
    }

    private OptionalDouble confirming(Detection detection) {
        return recentMoves.confirming(detection, coins.elsewhere(coins.listingOf(detection)));
    }

    /**
     * Whether the price moves on this exchange only, though the coin is liquid on another one, where
     * a move would be found. It moves there too if there is a detection, or if the price alone went
     * far enough in the same window: a thin pair may follow with too little trade for a detection.
     * Nobody can tell for a while after an outage there; then the move is not alone.
     */
    private boolean isAlone(Detection detection, String coin, Prices prices) {
        if (!detection.price() || confirming(detection).isPresent()) {
            return false;
        }
        Instrument other = coins.liquidElsewhere(coin, detection.pair().exchange(), prices::canDetect,
                nowMs - HEARD_MS, nowMs, prices);
        return other != null && standsStill(other, detection, prices);
    }

    /**
     * In the detection's window, or if this exchange is behind, in its last one of that length.
     * False if its price at either end of the window is unknown.
     */
    private boolean standsStill(Instrument other, Detection detection, Prices prices) {
        long endMs = Math.min(detection.atMs(), Coins.lastKnownMs(other, nowMs - HEARD_MS, nowMs, prices));
        double before = prices.priceAt(other, endMs - detection.windowSeconds() * SECOND_MS);
        double change = prices.priceAt(other, endMs) / before - 1;
        return (detection.change() < 0 ? -change : change) < minMove(detection); // Never if it is NaN.
    }

    private void handle(Detection detection, Prices prices) {
        String coin = coins.key(coins.listingOf(detection));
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
                        startPrices.get(Coins.keyOf(detection.pair())), prices);
                if (beyond.strength() < settings.pageBar()) {
                    return;
                }
                forgetMoves(coin);
                if (open != null) {
                    open.end(EndReason.OPPOSITE_MOVE, nowMs);
                }
                add(new CoinEvent(ids.get(), beyond, move.pastStartMs(), startPrices, true, nowMs,
                        coins, prices), beyond, prices);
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
                        startPrices(detection, coin, prices), false, nowMs, coins, prices),
                        detection, prices);
            }
        }
    }

    /** Those that are over, once the price moved the other way. */
    private void forgetMoves(String coin) {
        events.removeIf(event -> !event.isOpen() && event.key().equals(coin)
                && event.direction() != Direction.NONE);
    }

    private CoinEvent latest(String coin, Predicate<CoinEvent> condition) {
        for (CoinEvent event : events.reversed()) {
            if (event.key().equals(coin) && condition.test(event)) {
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
        double bar = alertBar.current(nowMs);
        if (event.level() != Level.ALERT && detection.strength() >= bar
                && !isAlone(detection, event.key(), prices)) {
            promote(event, () -> event.promote(detection, bar, nowMs, prices));
        }
    }

    private void promote(CoinEvent event, Runnable rule) {
        Level before = event.level();
        rule.run();
        if (event.level() != before) {
            alertBar.add(nowMs);
        }
    }

    /** Of all pairs of the coin, as far as known. */
    private static Map<String, Double> startPrices(Detection detection, String coin,
                                                   Prices prices) {
        Map<String, Double> startPrices = new HashMap<>();
        for (Instrument pair : prices.pairsOf(coin)) {
            double price = prices.priceAt(pair, detection.startMs());
            if (price > 0) {
                startPrices.put(Coins.keyOf(pair), price);
            }
        }
        startPrices.put(Coins.keyOf(detection.pair()), detection.startPrice());
        return startPrices;
    }

    /** The least change that counts as a move in the detection's window. */
    private double minMove(Detection detection) {
        Window window = settings.windows().stream()
                .filter(candidate -> candidate.seconds() == detection.windowSeconds())
                .findFirst().orElseThrow();
        String ticker = coins.listingOf(detection).ticker();
        boolean leader = ticker.equals(MarketSince.BTC) || ticker.equals(MarketSince.ETH);
        return leader ? window.minMoveLeader() : window.minMove();
    }
}
