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
    private static final long NEVER = -1;

    private final String coin;
    private final long startMs;
    /** After a restart, null until the pair is watched. */
    private Instrument pair;
    private String symbol;
    private Direction direction;
    private int windowSeconds;
    /** Never {@code OVER}: the event may go on. */
    private Phase phase = Phase.BUILDING;

    private double startPrice;
    /** At the last second that is known. */
    private double price;
    private long readMs;
    /** The furthest in the event's direction; without one, the furthest from the start. */
    private double peakPrice;
    private double peakVolume;
    private long extremeMs;
    /** Since when the price is on the other side of the start. */
    private long pastStartMs = NEVER;
    private double buyVolume;
    private double totalVolume;

    LeadPrice(String coin, Instrument pair, long startMs, double startPrice, Direction direction,
              int windowSeconds) {
        this.coin = coin;
        this.startMs = startMs;
        this.pair = pair;
        this.symbol = pair.symbol();
        this.startPrice = startPrice;
        this.direction = direction;
        this.windowSeconds = windowSeconds;
        readFromStart();
    }

    /** Goes on after a restart. */
    LeadPrice(Event event, EventMemory memory) {
        coin = event.coin();
        startMs = event.startedAt().toEpochMilli();
        symbol = memory.leadSymbol();
        direction = event.direction();
        windowSeconds = event.windowSeconds();
        if (event.phase() != Phase.OVER) {
            phase = event.phase();
        }
        startPrice = memory.startPrices().get(symbol);
        price = startPrice * (1 + event.priceChangePct() / 100);
        readMs = event.updatedAt().toEpochMilli();
        peakPrice = memory.peakPrice();
        peakVolume = memory.peakVolume();
        extremeMs = memory.lastExtremeMs();
        pastStartMs = gain(price) < 0 ? readMs : NEVER;
        buyVolume = memory.buyVolume();
        totalVolume = memory.totalVolume();
    }

    private void readFromStart() {
        price = startPrice;
        readMs = startMs - SECOND_MS;
        buyVolume = 0;
        totalVolume = 0;
        forgetExtremes();
    }

    private void forgetExtremes() {
        phase = Phase.BUILDING;
        peakPrice = startPrice;
        peakVolume = 0;
        extremeMs = startMs;
        pastStartMs = NEVER;
    }

    /** Reads the seconds that have become known. False if there are none. */
    boolean read(long nowMs, Prices prices) {
        if (pair == null) {
            pair = prices.pairsOf(coin).stream()
                    .filter(candidate -> candidate.symbol().equals(symbol))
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
            if (Math.abs(known - startPrice) > Math.abs(peakPrice - startPrice)) {
                peakPrice = known;
            }
            double volume = prices.volume(pair, ms - windowSeconds * SECOND_MS, ms);
            if (volume > peakVolume) {
                peakVolume = volume;
                newExtreme(ms);
            } else if (volume < KEPT_VOLUME * peakVolume) {
                phase = Phase.FADING;
            }
            return;
        }
        double gain = gain(known);
        double peakGain = gain(peakPrice);
        if (gain > peakGain) {
            peakPrice = known;
            newExtreme(ms);
        } else if (gain < KEPT_MOVE * peakGain - TINY) {
            phase = Phase.FADING;
        }
        if (gain >= 0) {
            pastStartMs = NEVER;
        } else if (pastStartMs == NEVER) {
            pastStartMs = ms;
        }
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
    void passTo(Instrument newPair, double newStartPrice, long nowMs, Prices prices) {
        double peak = peakPrice / startPrice;
        double current = price / startPrice;
        pair = newPair;
        symbol = newPair.symbol();
        startPrice = newStartPrice;
        if (Double.isNaN(prices.priceAt(newPair, startMs))) {
            price = startPrice * current;
            peakPrice = startPrice * peak;
            // The last second again, now of this pair.
            readMs -= SECOND_MS;
        } else {
            readFromStart();
        }
        read(nowMs, prices);
    }

    /** An event with volume only goes by price from now on. */
    void turn(Direction newDirection, Prices prices) {
        direction = newDirection;
        forgetExtremes();
        for (long ms = Math.max(startMs, readMs - HISTORY_MS); ms <= readMs; ms += SECOND_MS) {
            double known = prices.priceAt(pair, ms);
            if (known > 0) {
                observe(ms, known, prices);
            }
        }
    }

    /** Volumes of windows of different lengths cannot be compared. */
    void window(int seconds, Prices prices) {
        if (seconds == windowSeconds) {
            return;
        }
        windowSeconds = seconds;
        if (direction == Direction.NONE) {
            double volume = pair == null
                    ? Double.NaN : prices.volume(pair, readMs - seconds * SECOND_MS, readMs);
            peakVolume = volume > 0 ? volume : 0;
            newExtreme(readMs);
        }
    }

    /** From the start, as a fraction, in the event's direction. */
    private double gain(double of) {
        double change = of / startPrice - 1;
        return direction == Direction.DOWN ? -change : direction == Direction.UP ? change : 0;
    }

    /** Whether the price is on this side of the start. */
    boolean isTowards(Direction side) {
        return side == Direction.UP ? price > startPrice : price < startPrice;
    }

    /** Whether the price is beyond the start, the other way, by at least this fraction. */
    boolean isPastStartBy(double move) {
        return pastStartMs != NEVER && -gain(price) >= move - TINY;
    }

    long pastStartMs() {
        return pastStartMs;
    }

    String symbol() {
        return symbol;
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

    double peakPrice() {
        return peakPrice;
    }

    double peakChangePct() {
        return 100 * (peakPrice / startPrice - 1);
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
