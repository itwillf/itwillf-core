package com.itwillf.scanner.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.itwillf.core.detect.Detection;
import com.itwillf.core.event.Direction;
import com.itwillf.core.event.EndReason;
import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventMemory;
import com.itwillf.core.event.Level;
import com.itwillf.core.event.Market;
import com.itwillf.core.event.Phase;
import com.itwillf.core.event.TrackedEvent;
import com.itwillf.core.event.Venue;
import com.itwillf.core.market.Instrument;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReplayReportTest {

    private static final Instant FROM = Instant.parse("2026-12-25T06:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-27T00:00:00Z");

    private final ReplayReport report = new ReplayReport();

    @Test
    void textOfTwoDays() {
        event(1, "SOL", Direction.UP, 60, "2026-12-25T10:00:05Z", "2026-12-25T10:00:35Z", 14.25);
        event(2, "XRP", Direction.NONE, 10, "2026-12-25T10:59:59Z", null, 7);
        event(3, "币安人生", Direction.NONE, 300, "2026-12-25T23:59:00Z", null, 6);
        event(4, "ADA", Direction.DOWN, 60, "2026-12-26T01:00:00Z", "2026-12-26T01:00:00Z", 123.4);

        assertEquals("""
                Events from 2026-12-25 06:00 to 2026-12-27 00:00 UTC

                2026-12-25 (partial: from 06:00)
                              all  price volume   10 s   60 s  300 s  busiest hour
                  events        3      1      2      1      1      1  2026-12-25 10:00 with 2
                  alerts        1      1      0      0      1      0  2026-12-25 10:00 with 1
                  10:00:35  SOL           +2.0%, at most    +3.0%    12.5x  strength  14.3  headline of SOL

                2026-12-26
                              all  price volume   10 s   60 s  300 s  busiest hour
                  events        1      1      0      0      1      0  2026-12-26 01:00 with 1
                  alerts        1      1      0      0      1      0  2026-12-26 01:00 with 1
                  01:00:00  ADA           +2.0%, at most    +3.0%    12.5x  strength 123.4  headline of ADA

                All days
                              all  price volume   10 s   60 s  300 s  busiest hour
                  events        4      2      2      1      2      1  2026-12-25 10:00 with 2
                  alerts        2      2      0      0      2      0  2026-12-25 10:00 with 1
                  median whole day: 1.0 events, 1.0 alerts
                """, report.text(FROM, TO));
    }

    @Test
    void aDayWithoutEvents() {
        assertEquals("""
                Events from 2026-12-26 00:00 to 2026-12-27 00:00 UTC

                2026-12-26
                              all  price volume  busiest hour
                  events        0      0      0
                  alerts        0      0      0

                All days
                              all  price volume  busiest hour
                  events        0      0      0
                  alerts        0      0      0
                  median whole day: 0.0 events, 0.0 alerts
                """, report.text(Instant.parse("2026-12-26T00:00:00Z"), TO));
    }

    @Test
    void noMedianWithoutAWholeDay() {
        event(1, "SOL", Direction.UP, 60, "2026-12-25T10:00:05Z", null, 7);

        String text = report.text(FROM, Instant.parse("2026-12-26T06:00:00Z"));

        assertTrue(text.contains("\n2026-12-25 (partial: from 06:00)\n"), text);
        assertTrue(text.contains("\n2026-12-26 (partial: until 06:00)\n"), text);
        assertFalse(text.contains("median"), text);
    }

    @Test
    void oneLineForEachEvent(@TempDir Path directory) throws Exception {
        event(1, "SO\"L,", Direction.UP, 60, "2026-12-25T10:00:05Z", "2026-12-25T10:00:35Z", 14.25);
        event(2, "XRP", Direction.NONE, 10, "2026-12-25T10:59:59Z", null, 7);
        Path file = directory.resolve("events.csv");

        report.write(file);

        assertEquals(List.of(
                "detected_at,alerted_at,started_at,ended_at,duration_s,end_reason,coin,pair,level,"
                        + "direction,window_s,change_at_detection_pct,change_at_alert_pct,peak_change_pct,"
                        + "last_change_pct,volume_multiple,buy_share_pct,strength,price_score,volume_score,"
                        + "market_change_pct,btc_change_pct,listed_at,venues,headline",
                "2026-12-25T10:00:05Z,2026-12-25T10:00:35Z,2026-12-25T09:59:05Z,2026-12-25T10:10:05Z,660,"
                        + "QUIET,\"SO\"\"L,\",\"SO\"\"L,USDT\",ALERT,UP,60,1.00,2.00,3.00,0.50,12.50,70.00,14.25,"
                        + "14.00,0.50,0.10,0.30,,\"SO\"\"L,USDT\",\"headline of SO\"\"L,\"",
                "2026-12-25T10:59:59Z,,2026-12-25T10:58:59Z,2026-12-25T11:09:59Z,660,QUIET,XRP,XRPUSDT,MOVE,"
                        + "NONE,10,1.00,,3.00,0.50,12.50,70.00,7.00,6.75,0.50,0.10,0.30,,XRPUSDT,headline of XRP"),
                Files.readAllLines(file));
    }

    /** Found at 1%, an alert at 2% if at all, 3% at most and over at 0.5%. */
    private void event(int id, String coin, Direction direction, int window, String detectedAt,
                       String alertedAt, double strength) {
        Instant detected = Instant.parse(detectedAt);
        Instant alerted = alertedAt == null ? null : Instant.parse(alertedAt);
        detected(coin, window, detected.toEpochMilli() - 1_000, 5);
        detected(coin, window, detected.toEpochMilli(), strength);
        changed(id, coin, direction, window, detected, null, null, 1, 1, strength);
        if (alerted != null) {
            changed(id, coin, direction, window, detected, alerted, null, 2, 2, strength);
        }
        changed(id, coin, direction, window, detected, alerted, detected.plusSeconds(600), 0.5, 3, strength);
    }

    private void detected(String coin, int window, long atMs, double strength) {
        report.detected(new Detection(new Instrument("binance", coin + "USDT", coin, "USDT"), coin, window,
                atMs - window * 1_000L, atMs, 1, 0.01, true, true, strength - 0.25, 0.5, strength, 12.5, 0.7,
                true, -1));
    }

    private void changed(int id, String coin, Direction direction, int window, Instant detected,
                         Instant alerted, Instant ended, double change, double peak, double strength) {
        var event = new Event(new UUID(0, id), 0, coin, alerted == null ? Level.MOVE : Level.ALERT,
                ended == null ? Phase.BUILDING : Phase.OVER, direction, "headline of " + coin,
                detected.minusSeconds(60), detected, alerted, detected, ended,
                ended == null ? null : EndReason.QUIET, 1.0, 1 + change / 100, change, peak, 12.5, window, 70.0, strength,
                List.of(new Venue("binance", coin + "USDT", change, 12.5, "https://example.com")),
                new Market(0.1, 0.3, 0.2), "https://example.com", null, false);
        report.changed(new TrackedEvent(event, new EventMemory(coin + "USDT", Map.of(), 1, 1, 0, 0,
                EventMemory.NOT_INTERRUPTED, Map.of(), 1, 1, EventMemory.NOT_PAST_START, null, null, false,
                        null, null)));
    }
}
