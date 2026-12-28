package com.itwillf.scanner.collect;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.store.BarStore;
import com.itwillf.store.Database;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class MinuteReportTest {

    @Test
    void hasEveryFieldOnOneLine() {
        try (var pool = Database.open("postgresql://me@localhost:1/db", 1);
             var writer = new HistoryWriter(new BarStore(pool), Duration.ofSeconds(1));
             var loop = new MarketLoop("binance", 10, writer::add, Clock.systemUTC());
             var report = new MinuteReport(loop, writer)) {
            loop.onAlive(0, 0);
            String line = report.line();

            assertTrue(line.matches("pairs=0 trades=0 tradesPerSecondPeak=0 delayMs=-1 late=0 gaps=0 lost=0"
                    + " queueMax=0 cpuMs=\\d+ heapMb=\\d+ blockBytes=0 blocksWaiting=0"), line);
        }
    }
}
