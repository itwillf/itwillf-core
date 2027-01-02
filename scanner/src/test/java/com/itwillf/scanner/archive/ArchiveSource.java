package com.itwillf.scanner.archive;

import com.itwillf.core.market.Instrument;
import com.itwillf.scanner.archive.ArchiveDay.PairDay;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** The public archive of one exchange. */
interface ArchiveSource {

    String exchange();

    /** Every symbol that the archive has ever had. */
    List<String> symbols() throws IOException, InterruptedException;

    /** Empty if nobody knows where its base ends. */
    Optional<Instrument> pair(String symbol);

    /** Empty if the pair was not there on this day. Called by several threads at once. */
    Optional<PairDay> fetch(LocalDate date, Instrument pair) throws IOException, InterruptedException;

    /** The longest known ending is the quote. Empty if there is none, or nothing before it. */
    static Optional<Instrument> split(String exchange, String symbol, Set<String> quotes) {
        // From the longest one that leaves a base.
        for (int split = 1; split < symbol.length(); split++) {
            if (quotes.contains(symbol.substring(split))) {
                return Optional.of(new Instrument(exchange, symbol,
                        symbol.substring(0, split), symbol.substring(split)));
            }
        }
        return Optional.empty();
    }
}
