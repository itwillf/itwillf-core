package com.itwillf.core.event;

import com.itwillf.core.detect.Prices;
import com.itwillf.core.market.Instrument;

/**
 * Follows the pair that leads an event, second by second as its own connection delivers them, and
 * tells from it whether the event builds, peaks or fades.
 */
final class LeadPrice {

    private static final long SECOND_MS = 1_000;
    /** How far back prices are known. */
    private static final long HISTORY_MS = 6 * 60 * SECOND_MS;
    /** Without a new extreme for this long, an event does not build any more. */
    private static final long BUILDING_MS = 60 * SECOND_MS;
    /** An event fades once less than this part of its price move is left. */
    private static final double KEPT_MOVE = 0.75;
    /** The same for the volume of an event without a price move. */
    private static final double KEPT_VOLUME = 0.5;
    /** Prices are not exact in binary. */
    private static final double TINY = 1e-9;
    private static final long NEVER = EventMemory.NOT_PAST_START;

    private final long startMs;
    /** After a restart, null until the pair is watched. */
    private Instrument pair;
    /** Its name in the event's memory. */
    private String name;
    private Direction direction;
    private int windowSeconds;
    /** Never {@code OVER}: the event may go on. */
    private Phase phase = Phase.BUILDING;

    private double startPrice;
    /** At the last second that is known. */
    private double price;
    private long readMs;
    /** The furthest in the event's direction. Not used by an event with volume only. */
    private double peakPrice;
    /** For an event with volume only, which may take either direction later. Then null. */
    private Extreme highest;
    private Extreme lowest;
    private double peakVolume;
    private long extremeMs;
    /** Since when the price is on the other side of the start. */
    private long pastStartMs = NEVER;
    private double buyVolume;
    private double totalVolume;

    LeadPrice(Instrument pair, long startMs, double startPrice, Direction direction, int windowSeconds) {
        this.startMs = startMs;
        this.pair = pair;
        name = Coins.keyOf(pair);
        this.startPrice = startPrice;
        this.direction = direction;
        this.windowSeconds = windowSeconds;
        readFromStart();
    }

    /**
     * Goes on after a restart.
     *
     * @param units of the coin that the event's prices are for
     */
    LeadPrice(Event event, EventMemory memory, double units) {
        startMs = event.startedAt().toEpochMilli();
        name = memory.leadSymbol();
        direction = event.direction();
        windowSeconds = event.windowSeconds();
        startPrice = memory.startPrices().get(name);
        price = event.price() != null
                ? event.price() / units : startPrice * (1 + event.priceChangePct() / 100);
        readMs = event.updatedAt().toEpochMilli();
        peakPrice = memory.peakPrice();
        peakVolume = memory.peakVolume();
        extremeMs = memory.lastExtremeMs();
        pastStartMs = memory.pastStartMs();
        highest = memory.highest();
        lowest = memory.lowest();
        phase = event.phase();
        if (phase == Phase.OVER) {
            // It may have faded since its end, which nobody recorded.
            phase = Phase.FADING;
            if (direction == Direction.NONE) {
                highest = mostlyLost(highest);
                lowest = mostlyLost(lowest);
            }
        }
        buyVolume = memory.buyVolume();
        totalVolume = memory.totalVolume();
    }

    private void readFromStart() {
        price = startPrice;
        readMs = startMs - SECOND_MS;
        buyVolume = 0;
        totalVolume = 0;
        phase = Phase.BUILDING;
        peakPrice = startPrice;
        peakVolume = 0;
        extremeMs = startMs;
        pastStartMs = NEVER;
        if (direction == Direction.NONE) {
            highest = new Extreme(startPrice, startMs, false);
            lowest = highest;
        }
    }

    /** Reads the seconds that have become known. False if there are none. */
    boolean read(String coin, long nowMs, Prices prices) {
        if (pair == null) {
            pair = prices.pairsOf(coin).stream()
                    .filter(candidate -> Coins.keyOf(candidate).equals(name))
                    .findFirst().orElse(null);
        }
        // A pair that has come to stand for another coin has its price in another currency.
        if (pair == null || !prices.pairsOf(coin).contains(pair)) {
            return false;
        }
        long before = readMs;
        long first = Math.max(readMs + SECOND_MS, nowMs - HISTORY_MS);
        for (long ms = first; ms <= nowMs; ms += SECOND_MS) {
            double known = prices.priceAt(pair, ms);
            if (known > 0) {
                readMs = ms;
                price = known;
                observe(ms, known, prices);
                addVolume(ms, prices);
            }
        }
        return readMs > before;
    }

    private void observe(long ms, double known, Prices prices) {
        if (direction == Direction.NONE) {
            highest = further(highest, known, ms, Direction.UP);
            lowest = further(lowest, known, ms, Direction.DOWN);
            double volume = prices.volume(pair, ms - windowSeconds * SECOND_MS, ms);
            if (volume > peakVolume) {
                peakVolume = volume;
                newExtreme(ms);
            } else if (volume < KEPT_VOLUME * peakVolume) {
                phase = Phase.FADING;
            }
            return;
        }
        double gain = gain(known, direction);
        if (gain > gain(peakPrice, direction)) {
            peakPrice = known;
            newExtreme(ms);
        } else if (isMostlyLost(peakPrice, known, direction)) {
            phase = Phase.FADING;
        }
        if (gain >= 0) {
            pastStartMs = NEVER;
        } else if (pastStartMs == NEVER) {
            pastStartMs = ms;
        }
    }

    private Extreme further(Extreme extreme, double known, long ms, Direction side) {
        if (gain(known, side) > gain(extreme.price(), side)) {
            return new Extreme(known, ms, false);
        }
        return !extreme.isMostlyLost() && isMostlyLost(extreme.price(), known, side)
                ? mostlyLost(extreme) : extreme;
    }

    private static Extreme mostlyLost(Extreme extreme) {
        return new Extreme(extreme.price(), extreme.atMs(), true);
    }

    private boolean isMostlyLost(double peak, double known, Direction side) {
        return gain(known, side) < KEPT_MOVE * gain(peak, side) - TINY;
    }

    private void newExtreme(long ms) {
        extremeMs = ms;
        phase = Phase.BUILDING;
    }

    private void addVolume(long ms, Prices prices) {
        double total = ms > startMs ? prices.volume(pair, ms - SECOND_MS, ms) : Double.NaN;
        if (total > 0) {
            totalVolume += total;
            buyVolume += prices.buyVolume(pair, ms - SECOND_MS, ms);
        }
    }

    /** A fading event stays so until a new extreme. */
    void judge(long nowMs) {
        if (phase != Phase.FADING) {
            phase = nowMs - extremeMs < BUILDING_MS ? Phase.BUILDING : Phase.PEAKING;
        }
    }

    /** Another pair leads from now on, as if it had from the start as far as that is known. */
    void passTo(Instrument newPair, double newStartPrice, String coin, long nowMs, Prices prices) {
        double ratio = newStartPrice / startPrice;
        pair = newPair;
        name = Coins.keyOf(newPair);
        startPrice = newStartPrice;
        if (Double.isNaN(prices.priceAt(newPair, startMs))) {
            price *= ratio;
            peakPrice *= ratio;
            if (direction == Direction.NONE) {
                highest = highest.times(ratio);
                lowest = lowest.times(ratio);
            }
            // The last second again, now of this pair.
            readMs -= SECOND_MS;
        } else {
            readFromStart();
        }
        read(coin, nowMs, prices);
    }

    /** An event with volume only goes by price from now on. */
    void turn(Direction newDirection) {
        Extreme furthest = newDirection == Direction.UP ? highest : lowest;
        direction = newDirection;
        peakPrice = furthest.price();
        extremeMs = furthest.atMs();
        phase = furthest.isMostlyLost() ? Phase.FADING : Phase.BUILDING;
        pastStartMs = NEVER;
        highest = null;
        lowest = null;
    }

    /**
     * Volumes of windows of different lengths cannot be compared.
     *
     * @param frozen whether the price is unknown; then the peak is measured once it is known again
     */
    void window(int seconds, boolean frozen, Prices prices) {
        if (seconds == windowSeconds) {
            return;
        }
        windowSeconds = seconds;
        if (direction == Direction.NONE && frozen) {
            peakVolume = 0;
        } else if (direction == Direction.NONE) {
            double volume = pair == null
                    ? Double.NaN : prices.volume(pair, readMs - seconds * SECOND_MS, readMs);
            peakVolume = volume > 0 ? volume : 0;
            newExtreme(readMs);
        }
    }

    /** From the start, as a fraction, to this side. */
    private double gain(double of, Direction side) {
        double change = of / startPrice - 1;
        return side == Direction.DOWN ? -change : change;
    }

    /** Whether the price is on this side of the start. */
    boolean isTowards(Direction side) {
        return side == Direction.UP ? price > startPrice : price < startPrice;
    }

    /** Whether the price is at least this fraction from the start, in the event's direction. */
    boolean isMoveOf(double move) {
        return isMoveOf(move, startPrice, price);
    }

    /** The same for another pair of the coin, with its own prices. */
    boolean isMoveOf(double move, double from, double to) {
        double change = to / from - 1;
        return direction != Direction.NONE
                && (direction == Direction.UP ? change : -change) >= move - TINY;
    }

    /** Whether the price is beyond the start, the other way, by at least this fraction. */
    boolean isPastStartBy(double move) {
        return pastStartMs != NEVER && -gain(price, direction) >= move - TINY;
    }

    long pastStartMs() {
        return pastStartMs;
    }

    String name() {
        return name;
    }

    /** Null after a restart, until it is watched. */
    Instrument pair() {
        return pair;
    }

    /** The last second at which its price was known. */
    long readMs() {
        return readMs;
    }

    Direction direction() {
        return direction;
    }

    int windowSeconds() {
        return windowSeconds;
    }

    Phase phase() {
        return phase;
    }

    double startPrice() {
        return startPrice;
    }

    double price() {
        return price;
    }

    double changePct() {
        return 100 * (price / startPrice - 1);
    }

    /** Without a direction, the furthest from the start. */
    double peakPrice() {
        if (direction != Direction.NONE) {
            return peakPrice;
        }
        return gain(highest.price(), Direction.UP) >= gain(lowest.price(), Direction.DOWN)
                ? highest.price() : lowest.price();
    }

    double peakChangePct() {
        return 100 * (peakPrice() / startPrice - 1);
    }

    Extreme highest() {
        return highest;
    }

    Extreme lowest() {
        return lowest;
    }

    double peakVolume() {
        return peakVolume;
    }

    long extremeMs() {
        return extremeMs;
    }

    double buyVolume() {
        return buyVolume;
    }

    double totalVolume() {
        return totalVolume;
    }

    /** Since the start; null without any volume. */
    Double buySharePct() {
        return totalVolume > 0 ? Double.valueOf(100 * buyVolume / totalVolume) : null;
    }
}
