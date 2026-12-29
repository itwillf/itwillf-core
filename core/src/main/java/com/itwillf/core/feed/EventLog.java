package com.itwillf.core.feed;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * The newest events and the latest changes, in memory. The scanner and each web machine have one, so
 * that whoever was away for a while can be told only what it missed. Safe from any thread.
 */
public final class EventLog {

    /** How many of the newest events are kept. More than the page shows, for when one is merged away. */
    public static final int NEWEST = 100;
    /** How many changed events are kept, whatever their age. */
    public static final int CHANGED = 500;
    /** Beyond the two, so that not every change has to look for what to drop. */
    private static final int SLACK = 100;

    private static final Comparator<PageEvent> NEWEST_START_FIRST = Comparator
            .comparing(PageEvent::startedAt).reversed()
            .thenComparing(event -> event.id().toString());
    private static final Comparator<PageEvent> BY_REVISION = Comparator.comparingLong(PageEvent::revision);

    private final Map<UUID, PageEvent> events = new HashMap<>();
    private boolean loaded;
    private long revision;
    /** Every event that changed after this revision is held. */
    private long completeAfter;

    /** Starts again with these events, which include all that changed after {@code completeAfter}. */
    public synchronized void load(long revision, long completeAfter, List<PageEvent> events) {
        this.events.clear();
        this.revision = revision;
        this.completeAfter = Math.min(completeAfter, revision);
        events.forEach(event -> this.events.put(event.id(), event));
        loaded = true;
        trim();
    }

    /** Takes in everything that changed between the last revision and this one. */
    public synchronized void add(long revision, List<PageEvent> changed) {
        if (!loaded || revision < this.revision) {
            throw new IllegalStateException("Revision " + revision + " does not follow " + this.revision);
        }
        this.revision = revision;
        changed.forEach(event -> events.put(event.id(), event));
        trim();
    }

    /** False until the first {@link #load}. */
    public synchronized boolean isLoaded() {
        return loaded;
    }

    public synchronized long revision() {
        return revision;
    }

    public synchronized long completeAfter() {
        return completeAfter;
    }

    /** The events shown on the page, newest start first. */
    public synchronized List<PageEvent> latest(int limit) {
        return newest().limit(limit).toList();
    }

    /** Everything held, lowest revision first. */
    public synchronized Changes all() {
        return new Changes(revision, true, events.values().stream().sorted(BY_REVISION).toList());
    }

    /**
     * What changed after {@code since}, lowest revision first, with events that were merged away. Null
     * if that is not known, or more than {@code limit}, or if {@code since} is yet to come.
     */
    public synchronized Changes since(long since, int limit) {
        if (since < completeAfter || since > revision) {
            return null;
        }
        List<PageEvent> changed = events.values().stream()
                .filter(event -> event.revision() > since).sorted(BY_REVISION).toList();
        return changed.size() > limit ? null : new Changes(revision, false, changed);
    }

    private Stream<PageEvent> newest() {
        return events.values().stream().filter(PageEvent::onPage).sorted(NEWEST_START_FIRST);
    }

    private void trim() {
        if (events.size() <= NEWEST + CHANGED + SLACK) {
            return;
        }
        Set<UUID> kept = new HashSet<>();
        newest().limit(NEWEST).forEach(event -> kept.add(event.id()));
        events.values().stream().sorted(BY_REVISION.reversed()).limit(CHANGED)
                .forEach(event -> kept.add(event.id()));
        events.values().removeIf(event -> {
            if (kept.contains(event.id())) {
                return false;
            }
            completeAfter = Math.max(completeAfter, event.revision());
            return true;
        });
    }
}
