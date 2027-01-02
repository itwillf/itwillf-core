package com.itwillf.core.event;

import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** One event while it develops, and for a while after it is over, since it may go on. */
final class CoinEvent {

    static final long QUIET_MS = 5 * 60_000;
    private static final long LOST_MS = 5 * 60_000;
    /** How long the lead's price may be unknown before the event counts as interrupted. */
    private static final long INTERRUPTED_MS = 5_000;
    /** Numbers are not reported more often than this. */
    private static final long NUMBERS_MS = 2_000;
    private static final int MAX_VENUES = 5;

    private final UUID id;
    private final String coin;
    private final long startMs;
    private final long detectedMs;
    private final Instant listedAt;
    /** Whether it took over the start of a move the other way. */
    private final boolean afterOpposite;
    /** Dollars at the start, by symbol. */
    private final Map<String, Double> startPrices;
    private final MarketSince market;
    private final LeadPrice lead;
    /** Whether the lead is known to be the liquid dollar pair. */
    private boolean liquidLead;

    private Level level = Level.MOVE;
    private String headline;
    private double strength;
    private Double multiple;
    /** The pairs that were detected, in that order, by symbol. */
    private final Map<String, Venue> venues = new LinkedHashMap<>();
    private String chartUrl;

    private Instant alertedAt;
    private Instant endedAt;
    private EndReason endReason;
    private long lastDetectionMs;
    /** When the lead's price last became known. */
    private long knownMs;
    private boolean interrupted;
    /** Until the first second after a restart. */
    private boolean resumed;

    private Event reported;
    /** Whether a number may differ from what was reported. */
    private boolean changed;

    /** @param startPrices of the coin's pairs, with that of the detected one */
    CoinEvent(UUID id, Detection first, long startMs, Map<String, Double> startPrices,
              boolean afterOpposite, long nowMs, Prices prices) {
        this.afterOpposite = afterOpposite;
        this.id = id;
        this.startMs = startMs;
        this.startPrices = new HashMap<>(startPrices);
        coin = first.coin();
        detectedMs = first.atMs();
        listedAt = first.listedAtMs() < 0 ? null : Instant.ofEpochMilli(first.listedAtMs());
        lastDetectionMs = first.atMs();
        knownMs = nowMs;
        market = MarketSince.start(startMs, prices);
        lead = new LeadPrice(coin, first.pair(), startMs,
                startPrices.get(first.pair().symbol()), directionOf(first),
                first.windowSeconds());
        liquidLead = isLiquid(first.pair(), prices);
        chartUrl = Links.chart(first.pair());
        lead.read(nowMs, prices);
        add(first, nowMs, prices);
    }

    /** Goes on after a restart. */
    CoinEvent(TrackedEvent stored) {
        Event event = stored.event();
        EventMemory memory = stored.memory();
        afterOpposite = memory.afterOpposite();
        id = event.id();
        coin = event.coin();
        startMs = event.startedAt().toEpochMilli();
        detectedMs = event.detectedAt().toEpochMilli();
        listedAt = event.listedAt();
        startPrices = new HashMap<>(memory.startPrices());
        market = new MarketSince(memory.marketAtStart(), event.market());
        lead = new LeadPrice(event, memory);
        level = event.level();
        headline = event.headline();
        strength = event.strength();
        multiple = event.volumeMultiple();
        event.venues().forEach(venue -> venues.put(venue.pair(), venue));
        chartUrl = event.chartUrl();
        alertedAt = event.alertedAt();
        endedAt = event.endedAt();
        endReason = event.endReason();
        lastDetectionMs = memory.lastDetectionMs();
        interrupted = memory.interruptedSinceMs() != EventMemory.NOT_INTERRUPTED;
        knownMs = memory.interruptedSinceMs();
        resumed = true;
        reported = event;
    }

    static Direction directionOf(Detection detection) {
        return !detection.price() ? Direction.NONE
                : detection.change() < 0 ? Direction.DOWN : Direction.UP;
    }

    /**
     * A window may also have the way back to this start price, such as the end of the move before.
     * Only what is beyond the start counts, which is all of a move that began there.
     */
    static Detection beyondStart(Detection detection, Direction direction, double startPrice,
                                 Prices prices) {
        int side = direction == Direction.DOWN ? -1 : 1;
        double whole = side * detection.change();
        if (!(whole > 0)) {
            return detection;
        }
        double beyond = side * (prices.priceAt(detection.pair(), detection.atMs()) / startPrice - 1);
        return beyond < whole
                ? detection.withShareOfChange(Math.max(0, beyond) / whole) : detection;
    }

    /** What of a detection counts for this event. */
    Detection counted(Detection detection, Prices prices) {
        return !afterOpposite ? detection : beyondStart(detection, direction(),
                startPrices(detection.pair(), prices).get(detection.pair().symbol()), prices);
    }

    // Every second

    /** Reads what became known of the lead's price. */
    void follow(long nowMs, Prices prices) {
        if (resumed) {
            resumed = false;
            // There may have been detections that did not change what the page shows.
            detected(nowMs);
            if (!interrupted) {
                // Whether there is data is not known before this second.
                knownMs = nowMs;
                interrupted = true;
            }
        }
        if (isOpen() && nowMs - knownMs >= LOST_MS) {
            end(EndReason.DATA_LOST, nowMs);
            return;
        }
        if (lead.read(nowMs, prices)) {
            if (interrupted) {
                // Nobody can tell whether it was quiet meanwhile.
                lastDetectionMs = Math.min(nowMs, lastDetectionMs + nowMs - knownMs);
            }
            known(nowMs);
        } else if (nowMs - knownMs > INTERRUPTED_MS) {
            interrupted = true;
        }
        if (!interrupted) {
            lead.judge(nowMs);
        }
    }

    private void known(long nowMs) {
        knownMs = nowMs;
        interrupted = false;
        changed = true;
    }

    /** There was a detection on the coin, whatever it means for this event. */
    void detected(long atMs) {
        lastDetectionMs = Math.max(lastDetectionMs, atMs);
    }

    /** A detection that belongs to this event. */
    void add(Detection detection, long nowMs, Prices prices) {
        Instrument pair = detection.pair();
        startPrices.computeIfAbsent(pair.symbol(), symbol -> startPriceOf(pair, prices));
        boolean isLiquid = isLiquid(pair, prices);
        if (isLiquid && !liquidLead && !pair.symbol().equals(lead.symbol())) {
            leadBy(pair, nowMs, prices);
        }
        liquidLead |= isLiquid;

        boolean turns = direction() == Direction.NONE && detection.price() && !interrupted
                && lead.isTowards(directionOf(detection));
        if (turns) {
            lead.turn(directionOf(detection));
        }
        boolean strongest = detection.strength() > strength;
        if (strongest) {
            strength = detection.strength();
            multiple = finite(detection.multiple());
            lead.window(detection.windowSeconds(), interrupted, prices);
        }
        if (turns || strongest) {
            headline = Wording.headline(direction(), lead.buySharePct(), coin);
        }
        if (strongest || !venues.containsKey(pair.symbol())) {
            Venue known = venues.get(pair.symbol());
            venues.put(pair.symbol(), new Venue(pair.exchange(), pair.symbol(),
                    known == null ? 0 : known.priceChangePct(), finite(detection.multiple()),
                    Links.trade(pair)));
        }
        if (!interrupted) {
            lead.judge(nowMs);
        }
        changed = true;
    }

    private void leadBy(Instrument pair, long nowMs, Prices prices) {
        double startPrice = startPrices.computeIfAbsent(pair.symbol(),
                symbol -> startPriceOf(pair, prices));
        lead.passTo(pair, startPrice, nowMs, prices);
        liquidLead = isLiquid(pair, prices);
        chartUrl = Links.chart(pair);
        known(nowMs);
    }

    /** A fading move never starts an alert, and nobody can tell while there is no data. */
    void promote(Detection detection, double alertBar, long nowMs, Prices prices) {
        boolean dollars = detection.dollarPair() || !prices.liquid().containsKey(coin);
        if (level == Level.MOVE && dollars && detection.strength() >= alertBar && !interrupted
                && lead.phase() != Phase.FADING) {
            level = Level.ALERT;
            alertedAt = Instant.ofEpochMilli(nowMs);
        }
    }

    /** A move that grows slowly has no strong window, and is an alert once it is large. */
    void promoteBySize(double alertMove, long nowMs, Prices prices) {
        Instrument liquid = prices.liquid().get(coin);
        boolean dollars = liquid == null || liquid.symbol().equals(lead.symbol());
        if (level == Level.MOVE && isOpen() && dollars && !interrupted
                && lead.phase() != Phase.FADING && lead.isMoveOf(alertMove)) {
            level = Level.ALERT;
            alertedAt = Instant.ofEpochMilli(nowMs);
        }
    }

    void endIfQuiet(long nowMs) {
        if (isOpen() && !interrupted && nowMs - lastDetectionMs >= QUIET_MS) {
            end(EndReason.QUIET, nowMs);
        }
    }

    void end(EndReason reason, long nowMs) {
        endReason = reason;
        endedAt = Instant.ofEpochMilli(nowMs);
    }

    void reopen(Detection detection, long nowMs, Prices prices) {
        endReason = null;
        endedAt = null;
        detected(detection.atMs());
        replaceUnknownLead(detection.pair(), nowMs, prices);
        add(detection, nowMs, prices);
    }

    /** An event that is over has nothing to freeze, and must not wait for a pair that is gone. */
    void replaceUnknownLead(Instrument pair, long nowMs, Prices prices) {
        if (interrupted) {
            leadBy(pair, nowMs, prices);
        }
    }

    // Questions

    boolean isOpen() {
        return endReason == null;
    }

    boolean isOverSince(long ms) {
        return !isOpen() && endedAt.toEpochMilli() < ms;
    }

    EndReason endReason() {
        return endReason;
    }

    String coin() {
        return coin;
    }

    Level level() {
        return level;
    }

    Direction direction() {
        return lead.direction();
    }

    boolean isAgainst(Direction other) {
        return direction() != Direction.NONE && other != Direction.NONE && direction() != other;
    }

    /** Whether the price moved through the start and beyond it by at least this fraction. */
    boolean isPastStartBy(double move) {
        return !interrupted && lead.isPastStartBy(move);
    }

    long pastStartMs() {
        return lead.pastStartMs();
    }

    /** With that of this pair. */
    Map<String, Double> startPrices(Instrument pair, Prices prices) {
        Map<String, Double> all = new HashMap<>(startPrices);
        all.computeIfAbsent(pair.symbol(), symbol -> startPriceOf(pair, prices));
        return all;
    }

    /** If unknown, as if the pair had moved as much as the lead. */
    private double startPriceOf(Instrument pair, Prices prices) {
        double estimate = prices.price(pair) * lead.startPrice() / lead.price();
        return estimate > 0 ? estimate : lead.startPrice();
    }

    private static boolean isLiquid(Instrument pair, Prices prices) {
        return pair.equals(prices.liquid().get(pair.base()));
    }

    private static Double finite(double value) {
        return Double.isFinite(value) ? value : null;
    }

    // Reporting

    /** Null if there is nothing to publish. */
    TrackedEvent report(long nowMs, Prices prices) {
        boolean atOnce = reported == null || reported.phase() != phase()
                || reported.level() != level || reported.direction() != direction()
                || !reported.headline().equals(headline)
                || reported.dataInterrupted() != isInterrupted()
                || !Objects.equals(reported.endReason(), endReason);
        if (!atOnce && (!isOpen() || !changed
                || nowMs - reported.updatedAt().toEpochMilli() < NUMBERS_MS)) {
            return null;
        }
        changed = false;
        Event event = event(nowMs, prices);
        if (!atOnce && PageNumbers.of(event).equals(PageNumbers.of(reported))) {
            return null;
        }
        reported = event;
        return new TrackedEvent(event, memory());
    }

    private Phase phase() {
        return isOpen() ? lead.phase() : Phase.OVER;
    }

    private boolean isInterrupted() {
        return interrupted && isOpen();
    }

    private Event event(long nowMs, Prices prices) {
        return new Event(id, 0, coin, level, phase(), direction(), headline,
                Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(detectedMs), alertedAt,
                Instant.ofEpochMilli(nowMs), endedAt, endReason, lead.startPrice(),
                lead.price(), lead.changePct(), lead.peakChangePct(), multiple, lead.windowSeconds(), lead.buySharePct(), strength,
                currentVenues(prices), market.changes(prices), chartUrl, listedAt,
                isInterrupted());
    }

    /** The lead first. A price that is not known now stays as it was. */
    private List<Venue> currentVenues(Prices prices) {
        for (Instrument pair : prices.pairsOf(coin)) {
            Venue venue = venues.get(pair.symbol());
            if (venue != null) {
                double change = pair.symbol().equals(lead.symbol()) ? lead.changePct()
                        : 100 * (prices.price(pair) / startPrices.get(pair.symbol()) - 1);
                if (Double.isFinite(change)) {
                    venues.put(pair.symbol(), new Venue(venue.exchange(), venue.pair(), change,
                            venue.volumeMultiple(), venue.url()));
                }
            }
        }
        List<Venue> ordered = new ArrayList<>(venues.values());
        Venue first = venues.get(lead.symbol());
        if (first != null) {
            ordered.remove(first);
            ordered.addFirst(first);
        }
        return ordered.subList(0, Math.min(MAX_VENUES, ordered.size()));
    }

    private EventMemory memory() {
        return new EventMemory(lead.symbol(), startPrices, lead.peakPrice(), lead.peakVolume(),
                lead.extremeMs(), lastDetectionMs,
                isInterrupted() ? knownMs : EventMemory.NOT_INTERRUPTED, market.atStart(),
                lead.buyVolume(), lead.totalVolume(), lead.pastStartMs(),
                lead.highest(), lead.lowest(), afterOpposite);
    }
}
