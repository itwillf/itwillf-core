package com.itwillf.core.feed;

import java.time.Instant;
import java.util.UUID;

/**
 * An event on its way from the database to the page. The JSON is not parsed on the way, so fields
 * and values that a newer scanner writes pass through.
 *
 * @param onPage false once it is merged into another one
 */
public record PageEvent(UUID id, long revision, Instant startedAt, boolean onPage, String json) {
}
