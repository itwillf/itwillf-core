package com.itwillf.scanner.archive;

import com.itwillf.core.market.Bar;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.Side;
import com.itwillf.core.market.Trade;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.zip.GZIPInputStream;

/**
 * Reads the trades of a pair and day as Bybit's archive has them, and folds them as the scanner does.
 * The archive does not say which are block trades, so unlike the scanner this cannot leave them out.
 */
final class BybitDay {

    private static final String HEADER = "id,timestamp,price,volume,side,rpi";
    private static final long SECOND_MS = 1_000;

    private BybitDay() {
    }

    /** The trades are in order of time, which is in milliseconds. */
    static PairDay parse(Instrument pair, LocalDate date, byte[] gzip) throws IOException {
        long dayMs = date.toEpochDay() * ArchiveDay.SECONDS * SECOND_MS;
        var day = new PairDay();
        int second = -1;
        Bar bar = Bar.NONE;
        try (var csv = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ByteArrayInputStream(gzip)), StandardCharsets.ISO_8859_1))) {
            if (!HEADER.equals(csv.readLine())) {
                throw new IOException("other columns in the file of " + pair.symbol());
            }
            for (String line = csv.readLine(); line != null; line = csv.readLine()) {
                Trade trade = trade(pair, line);
                long offsetMs = trade.timeMs() - dayMs;
                if (offsetMs < 0 || offsetMs >= ArchiveDay.SECONDS * SECOND_MS) {
                    throw new IOException("not a trade of " + date + " in the file of " + pair.symbol());
                }
                int at = (int) (offsetMs / SECOND_MS);
                if (at != second) {
                    if (second >= 0) {
                        day.add(second, bar);
                    }
                    second = at;
                    bar = Bar.NONE;
                }
                bar = bar.then(Bar.of(trade));
            }
            if (second < 0) {
                throw new IOException("no trades in the file of " + pair.symbol());
            }
            day.add(second, bar);
        } catch (IllegalArgumentException e) {
            throw new IOException("a line of " + pair.symbol() + " that cannot be read", e);
        }
        return day;
    }

    private static Trade trade(Instrument pair, String line) {
        String[] fields = line.split(",", -1);
        if (fields.length != 6) {
            throw new IllegalArgumentException(fields.length + " fields");
        }
        Side side = switch (fields[4]) {
            case "buy" -> Side.BUY;
            case "sell" -> Side.SELL;
            default -> throw new IllegalArgumentException("neither bought nor sold");
        };
        return new Trade(pair.exchange(), pair.symbol(), Double.parseDouble(fields[2]),
                Double.parseDouble(fields[3]), side, Long.parseLong(fields[1]), Long.parseLong(fields[0]));
    }
}
