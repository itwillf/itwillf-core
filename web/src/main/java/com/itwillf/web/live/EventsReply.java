package com.itwillf.web.live;

import com.itwillf.store.StoredEvent;
import java.util.List;

/** Events as of {@code revision}. With {@code reset}, they replace what the caller has. */
record EventsReply(long revision, boolean reset, List<StoredEvent> events) {
}
