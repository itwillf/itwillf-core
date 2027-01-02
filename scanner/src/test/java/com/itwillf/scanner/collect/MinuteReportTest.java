package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.core.detect.DetectionSettings.BusyPeriods;
import com.itwillf.core.detect.DetectionSettings.Window;
import com.itwillf.scanner.detect.CoinsFile;
import com.itwillf.scanner.detect.EventPublisher;
import com.itwillf.scanner.detect.LiveWatch;
import com.itwillf.scanner.detect.PageFeed;
import com.itwillf.scanner.detect.SharedStart;
import com.itwillf.scanner.detect.Takeover;
import com.itwillf.scanner.detect.WarmUp;
import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class MinuteReportTest {

    private static final Set<String> EXCHANGES = new TreeSet<>(Set.of("binance", "bybit"));
    private static final DetectionSettings SETTINGS = new DetectionSettings(
            List.of(new Window(60, 0.02, 0.008, 0.0035, 0.0035, 1)), 250_000, 25_000, 10, 5, 0.6, 1, 2, 6, 12,
            0.5, 0.25, new BusyPeriods(3, 60, 0.15, 2));

    @Test
    void hasALineForEachExchangeAndOneForAll() {
        Clock clock = Clock.systemUTC();
        try (var pool = Database.open("postgresql://me@localhost:1/db", 1);
             var writer = new HistoryWriter(new BarStore(pool), Duration.ofSeconds(1));
             var publisher = new EventPublisher(new Takeover(new EventStore(pool), EXCHANGES, clock),
                     new PageFeed(new EventStore(pool)))) {
            var watch = new LiveWatch(new MarketWatch(
                    new TreeMap<>(CoinsFile.read(EXCHANGES).byExchange()),
                    new CoinRules(Set.of(), Set.of()), SETTINGS, UUID::randomUUID, publisher::changed,
                    link -> { }, detection -> { }));
            var start = new SharedStart(EXCHANGES, Duration.ofSeconds(1), publisher::begin);
            var warmUps = new TreeMap<String, WarmUp>();
            EXCHANGES.forEach(exchange -> warmUps.put(exchange,
                    new WarmUp(exchange, new BarStore(pool), watch, start, clock)));
            var loop = new MarketLoop(EXCHANGES, 10, watch, writer::add, clock);
            var report = new MinuteReport(loop, writer, warmUps, watch, publisher);
            loop.feed("bybit").onAlive(0, 0);
            List<String> lines = report.lines();

            String counts = " pairs=0 trades=0 tradesPerSecondPeak=0 delayMs=-1 late=0 gaps=0 lost=0"
                    + " queueMax=0 ready=0";
            assertEquals(List.of("exchange=binance" + counts, "exchange=bybit" + counts), lines.subList(0, 2));
            assertEquals(3, lines.size());
            assertTrue(lines.get(2).matches("cpuMs=\\d+ heapMb=\\d+ blockBytes=0 blocksWaiting=0"
                    + " detections=0 eventsOpen=0 eventsWaiting=0 secondMsMax=0"), lines.get(2));
            report.close();
            loop.close();
        }
    }
}
