package com.itwillf.store.testing;

import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Market;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.Venue;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Made-up events for tests: up 18% on 12x volume, on Binance and Bybit, at revision 0. */
public final class EventSamples {

    private EventSamples() {
    }

    /** An OVER sample ended quietly at {@code updatedAt}. */
    public static Event pump(UUID id, String coin, Level level, Phase phase,
                             Instant startedAt, Instant updatedAt) {
        boolean over = phase == Phase.OVER;
        return sample(id, coin, level, phase, startedAt, updatedAt,
                over ? updatedAt : null, over ? EndReason.QUIET : null);
    }

    /** The same event with the venues of this exchange only. */
    public static Event only(String exchange, Event e) {
        return new Event(e.id(), e.revision(), e.coin(), e.level(), e.phase(), e.direction(), e.headline(),
                e.startedAt(), e.detectedAt(), e.alertedAt(), e.updatedAt(), e.endedAt(), e.endReason(),
                e.startPrice(), e.price(), e.priceChangePct(), e.peakPriceChangePct(), e.volumeMultiple(),
                e.windowSeconds(), e.buySharePct(), e.strength(),
                e.venues().stream().filter(venue -> venue.exchange().equals(exchange)).toList(),
                e.market(), e.chartUrl(), e.listedAt(), e.dataInterrupted());
    }

    /** An event closed because it was merged into another one. */
    public static Event merged(UUID id, String coin, Instant startedAt, Instant endedAt) {
        return sample(id, coin, Level.MOVE, Phase.OVER, startedAt, endedAt, endedAt, EndReason.MERGED);
    }

    private static Event sample(UUID id, String coin, Level level, Phase phase,
                                Instant startedAt, Instant updatedAt,
                                Instant endedAt, EndReason endReason) {
        var venues = List.of(
                new Venue("binance", coin + "USDT", 18.0, 12.0,
                        "https://www.binance.com/en/trade/" + coin + "_USDT"),
                new Venue("bybit", coin + "USDT", 18.0, 12.0,
                        "https://www.bybit.com/trade/spot/" + coin + "/USDT"));
        return new Event(
                id, 0, coin, level, phase, Direction.UP,
                "\uD83D\uDD3A Unusual buying on " + coin,
                startedAt, startedAt, level == Level.ALERT ? updatedAt : null,
                updatedAt, endedAt, endReason, 0.5, 0.59,
                18.0, 18.0, 12.0,
                300, 70.0, 5.0,
                venues, new Market(0.1, 0.3, 0.2),
                "https://www.binance.com/en/trade/" + coin + "_USDT",
                null, false);
    }
}
