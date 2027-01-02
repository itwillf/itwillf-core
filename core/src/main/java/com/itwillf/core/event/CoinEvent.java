package com.itwillf.core.event;

import com.itwillf.core.coin.Listing;
import com.itwillf.core.detect.Detection;
import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    /** The only exchange there was when events were stored without one. */
    private static final String BEFORE_OTHERS = "binance";

    private final UUID id;
    /** Where its coin was first detected. With this it is looked up after a restart. */
    private final Listing listing;
    private final Coins coins;
    /** What the coin is called among all exchanges. Changes when it is joined with another one. */
    private String key;
    private String name;
    private final long startMs;
    private final long detectedMs;
    private final Instant listedAt;
    /** Whether it took over the start of a move the other way. */
    private final boolean afterOpposite;
    /** Dollars at the start, by the names of the pairs. */
    private final Map<String, Double> startPrices;
    private final MarketSince market;
    private final LeadPrice lead;
    /** Whether the lead is known to be the liquid dollar pair. */
    private boolean liquidLead;

    private Level level = Level.MOVE;
    private String headline;
    private double strength;
    private Double multiple;
    /** The pairs that were detected, in that order, by name. */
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
    /** Whether it took in another one, which must not be stored as merged without this. */
    private boolean hasTakenIn;

    private Event reported;
    /** Whether a number may differ from what was reported. */
    private boolean changed;

    /** @param startPrices of the coin's pairs, with that of the detected one */
    CoinEvent(UUID id, Detection first, long startMs, Map<String, Double> startPrices,
              boolean afterOpposite, long nowMs, Coins coins, Prices prices) {
        this.coins = coins;
        this.afterOpposite = afterOpposite;
        this.id = id;
        this.startMs = startMs;
        this.startPrices = new HashMap<>(startPrices);
        listing = coins.listingOf(first);
        key = coins.key(listing);
        name = coins.name(listing);
        detectedMs = first.atMs();
        listedAt = first.listedAtMs() < 0 ? null : Instant.ofEpochMilli(first.listedAtMs());
        lastDetectionMs = first.atMs();
        knownMs = nowMs;
        market = MarketSince.start(startMs, coins.exchanges(), prices);
        lead = new LeadPrice(first.pair(), startMs, startPrices.get(Coins.keyOf(first.pair())),
                directionOf(first), first.windowSeconds());
        liquidLead = isLiquid(first.pair(), prices);
        chartUrl = Links.chart(first.pair());
        lead.read(key, nowMs, prices);
        add(first, nowMs, prices);
    }

    /** Goes on after a restart. */
    CoinEvent(TrackedEvent stored, Coins coins) {
        this.coins = coins;
        Event event = stored.event();
        listing = listingOf(stored, coins);
        key = coins.key(listing);
        name = event.coin();
        // Before there was a second exchange, a price was for one of the base, as in 1000CAT.
        double units = stored.memory().ticker() != null
                ? 1 : coins.units(listing.exchange(), event.coin());
        EventMemory memory = stored.memory().perUnit(units);
        afterOpposite = memory.afterOpposite();
        id = event.id();
        startMs = event.startedAt().toEpochMilli();
        detectedMs = event.detectedAt().toEpochMilli();
        listedAt = event.listedAt();
        startPrices = new HashMap<>(memory.startPrices());
        market = new MarketSince(memory.marketAtStart(), event.market(), coins.exchanges());
        lead = new LeadPrice(event, memory, units);
        level = event.level();
        headline = event.headline();
        strength = event.strength();
        multiple = event.volumeMultiple();
        event.venues().forEach(venue -> venues.put(keyOf(venue), venue));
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

    private static Listing listingOf(TrackedEvent stored, Coins coins) {
        EventMemory memory = stored.memory();
        return memory.exchange() != null && memory.ticker() != null
                ? new Listing(memory.exchange(), memory.ticker())
                : coins.listing(BEFORE_OTHERS, stored.event().coin());
    }

    private static String keyOf(Venue venue) {
        return Listing.key(venue.exchange(), venue.pair());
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
                startPrices(detection.pair(), prices).get(Coins.keyOf(detection.pair())), prices);
    }

    // Every second

    /** Whether it is about the same coin as another one can change from one second to the next. */
    void identify() {
        key = coins.key(listing);
        if (!isOpen()) {
            // Nothing is published about it any more.
            return;
        }
        String now = coins.name(listing);
        // After a restart, "XYZ (Bybit)" does not become "XYZ" before the other exchange was heard.
        boolean isTooEarly = name.startsWith(now + " (") && !coins.isNameKnown(listing);
        if (!now.equals(name) && !isTooEarly) {
            headline = Wording.renamed(headline, name, now);
            name = now;
        }
    }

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
        if (lead.read(key, nowMs, prices) || leadByOtherExchange(nowMs, prices)) {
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

    /** So that an event goes on if only one of its exchanges falls silent. */
    private boolean leadByOtherExchange(long nowMs, Prices prices) {
        if (nowMs - knownMs <= INTERRUPTED_MS) {
            return false;
        }
        // Newer than the lead's last price, or two silent exchanges would take turns.
        Instrument other = coins.liquidElsewhere(key, leadExchange(), prices::isEvaluated,
                lead.readMs(), nowMs, prices);
        if (other == null) {
            return false;
        }
        passLeadTo(other, nowMs, prices);
        return true;
    }

    private String leadExchange() {
        if (lead.pair() != null) {
            return lead.pair().exchange();
        }
        Venue venue = venues.get(lead.name());
        return venue == null ? listing.exchange() : venue.exchange();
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
        String pairKey = Coins.keyOf(pair);
        startPrices.computeIfAbsent(pairKey, absent -> startPriceOf(pair, prices));
        boolean isLiquid = isLiquid(pair, prices);
        if (isLiquid && !liquidLead && !pairKey.equals(lead.name())) {
            leadBy(pair, nowMs, prices);
        }
        liquidLead |= isLiquid;

        boolean turns = turnTo(directionOf(detection));
        boolean strongest = detection.strength() > strength;
        if (strongest) {
            strength = detection.strength();
            multiple = finite(detection.multiple());
            lead.window(detection.windowSeconds(), interrupted, prices);
        }
        if (turns || strongest) {
            headline = Wording.headline(direction(), lead.buySharePct(), name);
        }
        if (strongest || !venues.containsKey(pairKey)) {
            Venue known = venues.get(pairKey);
            venues.put(pairKey, new Venue(pair.exchange(), pair.symbol(),
                    known == null ? 0 : known.priceChangePct(), finite(detection.multiple()),
                    Links.trade(pair)));
        }
        if (!interrupted) {
            lead.judge(nowMs);
        }
        changed = true;
    }

    /** Gives an event with volume only the direction of a move, if its price agrees. */
    private boolean turnTo(Direction direction) {
        boolean turns = direction() == Direction.NONE && direction != Direction.NONE && !interrupted
                && lead.isTowards(direction);
        if (turns) {
            lead.turn(direction);
        }
        return turns;
    }

    /**
     * Goes on for a younger event too, whose coin turned out to be the same. Of one that goes the
     * other way, nothing counts for this one.
     */
    void takeIn(CoinEvent younger, long nowMs, Prices prices) {
        hasTakenIn = true;
        detected(younger.lastDetectionMs);
        if (isAgainst(younger.direction())) {
            return;
        }
        takeOverPairs(younger, prices);
        boolean turns = turnTo(younger.direction());
        boolean stronger = younger.strength > strength;
        if (stronger) {
            strength = younger.strength;
            multiple = younger.multiple;
            lead.window(younger.lead.windowSeconds(), interrupted, prices);
        }
        if (turns || stronger) {
            headline = Wording.headline(direction(), lead.buySharePct(), name);
        }
        if (younger.level == Level.ALERT) {
            level = Level.ALERT;
            alertedAt = alertedAt == null || younger.alertedAt.isBefore(alertedAt)
                    ? younger.alertedAt : alertedAt;
        }
        if (!interrupted) {
            lead.judge(nowMs);
        }
    }

    /**
     * The younger one's start prices are from a later start. Counted from there, the change would
     * drop once such a pair leads.
     */
    private void takeOverPairs(CoinEvent younger, Prices prices) {
        Map<String, Instrument> watched = new HashMap<>();
        prices.pairsOf(key).forEach(pair -> watched.put(Coins.keyOf(pair), pair));
        younger.startPrices.forEach((pairKey, later) -> startPrices.computeIfAbsent(pairKey,
                absent -> startPriceOf(watched.get(pairKey), later, prices)));
        younger.venues.forEach((pairKey, venue) -> venues.computeIfAbsent(pairKey, absent -> {
            // Stays like this as long as the price is unknown.
            double ratio = younger.startPrices.get(pairKey) / startPrices.get(pairKey);
            return new Venue(venue.exchange(), venue.pair(),
                    100 * ((1 + venue.priceChangePct() / 100) * ratio - 1), venue.volumeMultiple(),
                    venue.url());
        }));
    }

    /** At this event's start. If that is unknown, an estimate; without any price, the later one. */
    private double startPriceOf(Instrument pair, double later, Prices prices) {
        if (pair == null) {
            return later;
        }
        double known = prices.priceAt(pair, startMs);
        if (known > 0) {
            return known;
        }
        return prices.price(pair) > 0 ? startPriceOf(pair, prices) : later;
    }

    private void leadBy(Instrument pair, long nowMs, Prices prices) {
        passLeadTo(pair, nowMs, prices);
        known(nowMs);
    }

    private void passLeadTo(Instrument pair, long nowMs, Prices prices) {
        double startPrice = startPrices.computeIfAbsent(Coins.keyOf(pair),
                absent -> startPriceOf(pair, prices));
        lead.passTo(pair, startPrice, key, nowMs, prices);
        liquidLead = isLiquid(pair, prices);
        chartUrl = Links.chart(pair);
    }

    /** A fading move never starts an alert, and nobody can tell while there is no data. */
    void promote(Detection detection, double alertBar, long nowMs, Prices prices) {
        boolean dollars = detection.dollarPair() || !prices.liquid().containsKey(key);
        if (level == Level.MOVE && dollars && detection.strength() >= alertBar && !interrupted
                && lead.phase() != Phase.FADING) {
            level = Level.ALERT;
            alertedAt = Instant.ofEpochMilli(nowMs);
        }
    }

    /** A move that grows slowly has no strong window, and is an alert once it is large. */
    void promoteBySize(double alertMove, long nowMs, Prices prices) {
        if (level == Level.MOVE && isOpen() && !interrupted && lead.phase() != Phase.FADING
                && isMoveOf(alertMove, nowMs, prices)) {
            level = Level.ALERT;
            alertedAt = Instant.ofEpochMilli(nowMs);
        }
    }

    /**
     * In the coin's liquid pair, which need not lead: the lead does not return to it after an
     * outage. While that pair is silent, or if its start price is unknown, in the lead, if that is
     * liquid too. An estimate would only repeat what the lead did.
     */
    private boolean isMoveOf(double move, long nowMs, Prices prices) {
        Instrument liquid = prices.liquid().get(key);
        if (liquid == null || Coins.keyOf(liquid).equals(lead.name())) {
            return lead.isMoveOf(move);
        }
        long heardMs = Coins.lastKnownMs(liquid, nowMs - Coins.HEARD_MS, nowMs, prices);
        // Kept, because it is soon too long ago to be asked for.
        Double start = startPrices.computeIfAbsent(Coins.keyOf(liquid), absent -> {
            double known = knownStartPrice(liquid, prices);
            return known > 0 ? known : null;
        });
        if (heardMs == Coins.UNKNOWN || start == null) {
            return lead.isMoveOf(move) && coins.isLiquidDollar(lead.pair(), prices);
        }
        return lead.isMoveOf(move, start, prices.priceAt(liquid, heardMs));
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
        identify();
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

    /** Equal for events about the same coin. */
    String key() {
        return key;
    }

    long startMs() {
        return startMs;
    }

    long detectedMs() {
        return detectedMs;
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
        all.computeIfAbsent(Coins.keyOf(pair), absent -> startPriceOf(pair, prices));
        return all;
    }

    /**
     * Not above 0 if nobody knows. An event after a move the other way counts from that one's start,
     * which was before {@code startMs}.
     */
    private double knownStartPrice(Instrument pair, Prices prices) {
        return afterOpposite ? 0 : prices.priceAt(pair, startMs);
    }

    /**
     * If unknown, as if the pair had moved as much as the lead. Both prices are of one second,
     * because one exchange may run behind the other.
     */
    private double startPriceOf(Instrument pair, Prices prices) {
        double known = knownStartPrice(pair, prices);
        if (known > 0) {
            return known;
        }
        double price = prices.price(pair);
        double leadPrice = lead.price();
        if (lead.pair() != null) {
            long ms = Coins.lastKnownMs(pair, lead.readMs() - Coins.BEHIND_MS, lead.readMs(), prices);
            double leadThen = ms == Coins.UNKNOWN ? 0 : prices.priceAt(lead.pair(), ms);
            if (leadThen > 0) {
                price = prices.priceAt(pair, ms);
                leadPrice = leadThen;
            }
        }
        double estimate = price * lead.startPrice() / leadPrice;
        return estimate > 0 ? estimate : lead.startPrice();
    }

    private boolean isLiquid(Instrument pair, Prices prices) {
        return pair.equals(prices.liquid().get(key));
    }

    private static Double finite(double value) {
        return Double.isFinite(value) ? value : null;
    }

    // Reporting

    /** Null if there is nothing to publish. */
    TrackedEvent report(long nowMs, Prices prices) {
        boolean atOnce = reported == null || hasTakenIn || reported.phase() != phase()
                || reported.level() != level || reported.direction() != direction()
                || !reported.coin().equals(name) || !reported.headline().equals(headline)
                || reported.dataInterrupted() != isInterrupted()
                || !Objects.equals(reported.endReason(), endReason);
        if (!atOnce && (!isOpen() || !changed
                || nowMs - reported.updatedAt().toEpochMilli() < NUMBERS_MS)) {
            return null;
        }
        changed = false;
        hasTakenIn = false;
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
        return new Event(id, 0, name, level, phase(), direction(), headline,
                Instant.ofEpochMilli(startMs), Instant.ofEpochMilli(detectedMs), alertedAt,
                Instant.ofEpochMilli(nowMs), endedAt, endReason, lead.startPrice(),
                lead.price(), lead.changePct(), lead.peakChangePct(), multiple, lead.windowSeconds(), lead.buySharePct(), strength,
                currentVenues(prices), market.changes(prices), chartUrl,
                listedAt != null && prices.isNew(key) ? listedAt : null,
                isInterrupted());
    }

    /** The lead first. A price that is not known now stays as it was. */
    private List<Venue> currentVenues(Prices prices) {
        for (Instrument pair : prices.pairsOf(key)) {
            String pairKey = Coins.keyOf(pair);
            Venue venue = venues.get(pairKey);
            if (venue != null) {
                double change = pairKey.equals(lead.name()) ? lead.changePct()
                        : 100 * (prices.price(pair) / startPrices.get(pairKey) - 1);
                if (Double.isFinite(change)) {
                    venues.put(pairKey, new Venue(venue.exchange(), venue.pair(), change,
                            venue.volumeMultiple(), venue.url()));
                }
            }
        }
        List<Venue> ordered = new ArrayList<>(venues.values());
        Venue first = venues.get(lead.name());
        if (first != null) {
            ordered.remove(first);
        } else if (lead.pair() != null) {
            // It leads since another exchange fell silent, and was not detected itself.
            first = new Venue(lead.pair().exchange(), lead.pair().symbol(), lead.changePct(), null,
                    Links.trade(lead.pair()));
        }
        if (first != null) {
            ordered.addFirst(first);
        }
        return withEveryExchange(ordered);
    }

    /** The first ones, but at least one of each exchange. */
    private static List<Venue> withEveryExchange(List<Venue> ordered) {
        Map<String, Venue> firsts = new LinkedHashMap<>();
        ordered.forEach(venue -> firsts.putIfAbsent(venue.exchange(), venue));
        Set<Venue> kept = new HashSet<>(firsts.values());
        for (Venue venue : ordered) {
            if (kept.size() < MAX_VENUES) {
                kept.add(venue);
            }
        }
        return ordered.stream().filter(kept::contains).toList();
    }

    private EventMemory memory() {
        return new EventMemory(lead.name(), startPrices, lead.peakPrice(), lead.peakVolume(),
                lead.extremeMs(), lastDetectionMs,
                isInterrupted() ? knownMs : EventMemory.NOT_INTERRUPTED, market.atStart(),
                lead.buyVolume(), lead.totalVolume(), lead.pastStartMs(),
                lead.highest(), lead.lowest(), afterOpposite,
                listing.exchange(), listing.ticker());
    }
}
