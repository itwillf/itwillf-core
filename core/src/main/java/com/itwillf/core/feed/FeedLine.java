package com.itwillf.core.feed;

import java.util.stream.Collectors;

/**
 * What the scanner sends to a web machine: one line of JSON for each change, and one every few seconds
 * if nothing changes. A web machine that is older than the scanner must be able to read it.
 */
public final class FeedLine {

    private FeedLine() {
    }

    /**
     * @param completeAfter after which revision no change is missing. Of use only with a reset.
     * @param scannerJson the last heartbeat's status, or null
     */
    public static String write(Changes changes, long completeAfter, String scannerJson) {
        return changes.events().stream()
                .map(FeedLine::write)
                .collect(Collectors.joining(",",
                        "{\"revision\":" + changes.revision() + ",\"reset\":" + changes.reset()
                                + ",\"completeAfter\":" + completeAfter
                                + ",\"scanner\":" + scannerJson + ",\"events\":[",
                        "]}\n"));
    }

    private static String write(PageEvent event) {
        return "{\"id\":\"" + event.id() + "\",\"revision\":" + event.revision()
                + ",\"startedAt\":\"" + event.startedAt() + "\",\"onPage\":" + event.onPage()
                + ",\"body\":" + event.json() + "}";
    }
}
