package com.itwillf.core.status;

import static java.util.Objects.requireNonNull;

import java.time.Instant;
import java.util.List;

/** What the scanner last reported about itself. */
public record ScannerStatus(Instant heartbeatAt, int pairCount, List<ExchangeStatus> exchanges) {

    public ScannerStatus {
        requireNonNull(heartbeatAt, "heartbeatAt");
        exchanges = List.copyOf(requireNonNull(exchanges, "exchanges"));
    }
}
