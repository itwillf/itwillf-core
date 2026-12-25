package com.itwillf.store;

import java.util.UUID;

/**
 * An event as the database holds it. The JSON is not parsed, so fields and values written by a
 * newer scanner pass through.
 */
public record StoredEvent(UUID id, long revision, String json) {
}
