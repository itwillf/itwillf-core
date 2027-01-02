package com.itwillf.adapters.common;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.Candles;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Every trade on every spot pair of an exchange. Reads the pair list and spreads it over the slots. */
public class StreamingAdapter implements ExchangeAdapter {

    private static final System.Logger LOG = System.getLogger(StreamingAdapter.class.getName());
    /** How long {@link #close} waits for the listener, before it interrupts it and after that. */
    private static final Duration LISTENER_GRACE = Duration.ofSeconds(1);
    private static final Duration THREADS_GRACE = Duration.ofSeconds(1);
    /** More than all of these together. */
    private static final Duration CLOSE_LIMIT = Duration.ofSeconds(5);

    private final Protocol protocol;
    private final StreamSettings settings;
    private final ScheduledThreadPoolExecutor timers;
    /** For everything that may block: the listener, and reading the pair list. */
    private final ExecutorService workers;
    private final HttpClient streams;
    private final MarketRest rest;
    private final Backoff firstList;
    /** Zero once {@link #close} has done its work. */
    private final CountDownLatch finished = new CountDownLatch(1);

    // Only used while the pair list is read, which happens once at a time.
    private final PairSlots distribution;
    private final List<Set<Instrument>> pairs = new ArrayList<>();
    private boolean listed;

    // Guarded by this.
    private final List<StreamSlot> slots = new ArrayList<>();
    private MarketListener listener;
    private boolean closed;

    /** Closes {@code rest} when it is closed. */
    protected StreamingAdapter(Protocol protocol, MarketRest rest, StreamSettings settings) {
        this.protocol = requireNonNull(protocol, "protocol");
        this.rest = requireNonNull(rest, "rest");
        this.settings = requireNonNull(settings, "settings");
        // After close() there is nothing left to do, so what comes then is dropped without a word.
        timers = new ScheduledThreadPoolExecutor(1, daemons(protocol.exchange() + "-timer"),
                new ThreadPoolExecutor.DiscardPolicy());
        timers.setRemoveOnCancelPolicy(true);
        workers = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemons(protocol.exchange()), new ThreadPoolExecutor.DiscardPolicy());
        streams = HttpClient.newBuilder().executor(workers).build();
        distribution = new PairSlots(settings.pairsPerConnection());
        firstList = new Backoff(settings.backoffMin(), settings.backoffMax());
    }

    private static ThreadFactory daemons(String name) {
        AtomicInteger count = new AtomicInteger();
        return task -> {
            Thread thread = new Thread(task, name + "-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    /** "Binance" */
    static String nameInLogs(Protocol protocol) {
        String exchange = protocol.exchange();
        return exchange.substring(0, 1).toUpperCase(Locale.ROOT) + exchange.substring(1);
    }

    @Override
    public String exchange() {
        return protocol.exchange();
    }

    @Override
    public synchronized void start(MarketListener listener) {
        requireNonNull(listener, "listener");
        if (this.listener != null || closed) {
            throw new IllegalStateException("already started or closed");
        }
        this.listener = listener;
        workers.execute(this::refresh);
    }

    @Override
    public Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException {
        return rest.candles(pair, fromMs, toMs);
    }

    @Override
    public OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException {
        return rest.firstTradedMs(pair);
    }

    private void refresh() {
        Duration pause = settings.refresh();
        Duration least = Duration.ZERO;
        try {
            List<Instrument> instruments = rest.instruments();
            if (instruments.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "The {0} pair list is empty; keeping the present pairs",
                        nameInLogs(protocol));
            } else {
                watch(instruments);
                listed = true;
            }
        } catch (InterruptedException e) {
            return; // Closed.
        } catch (Throwable e) {
            // Errors too, or the pair list would never be read again.
            if (isClosed()) {
                return;
            }
            LOG.log(System.Logger.Level.WARNING, "Could not read the " + nameInLogs(protocol)
                    + " pair list; keeping the present pairs", e);
            if (e instanceof RateLimitedException limited) {
                least = limited.retryAfter();
            }
        }
        if (!listed) {
            pause = shorter(pause, firstList.next()); // Nothing is watched yet, so hurry.
        }
        // The conversion does not overflow, however long the exchange says to stay away.
        timers.schedule(() -> workers.execute(this::refresh),
                TimeUnit.NANOSECONDS.convert(longer(pause, least)), TimeUnit.NANOSECONDS);
    }

    private void watch(List<Instrument> instruments) {
        for (PairSlots.Change change : distribution.update(instruments)) {
            while (pairs.size() <= change.connection()) {
                pairs.add(new LinkedHashSet<>());
            }
            pairs.get(change.connection()).removeAll(change.removed());
            pairs.get(change.connection()).addAll(change.added());
        }
        synchronized (this) {
            if (closed) {
                return;
            }
            while (slots.size() < pairs.size()) {
                slots.add(new StreamSlot(slots.size(), protocol, settings, listener, streams,
                        new Turns(timers, workers)));
            }
            for (int i = 0; i < slots.size(); i++) {
                slots.get(i).watch(pairs.get(i));
            }
        }
    }

    /** How many timers have not gone off yet. For tests. */
    public int waitingTimers() {
        return timers.getQueue().size();
    }

    private synchronized boolean isClosed() {
        return closed;
    }

    private static Duration longer(Duration one, Duration other) {
        return one.compareTo(other) >= 0 ? one : other;
    }

    private static Duration shorter(Duration one, Duration other) {
        return one.compareTo(other) <= 0 ? one : other;
    }

    /**
     * Returns within a few seconds, and nothing is delivered after that. A listener that still
     * blocks after a second is interrupted. An interrupt of the caller does not cut the waiting
     * short, or trades could follow after the return.
     */
    @Override
    public void close() {
        List<StreamSlot> open;
        boolean first;
        synchronized (this) {
            first = !closed;
            closed = true;
            open = List.copyOf(slots);
        }
        if (first) {
            try {
                close(open);
            } finally {
                finished.countDown();
            }
        } else if (open.stream().noneMatch(StreamSlot::isCalling)) {
            // The listener itself must not wait here, because the first call waits for it.
            await(CLOSE_LIMIT, nanos -> finished.await(nanos, TimeUnit.NANOSECONDS));
        }
    }

    private void close(List<StreamSlot> open) {
        open.forEach(StreamSlot::close);
        timers.shutdownNow();
        if (!await(LISTENER_GRACE, nanos -> ended(open, nanos))) {
            workers.shutdownNow();
            if (!await(LISTENER_GRACE, nanos -> ended(open, nanos))) {
                LOG.log(System.Logger.Level.WARNING, "The listener does not return, even when interrupted");
            }
        }
        rest.close();
        streams.shutdownNow();
        await(THREADS_GRACE, nanos -> streams.awaitTermination(Duration.ofNanos(nanos)));
        workers.shutdownNow();
        await(THREADS_GRACE, nanos -> workers.awaitTermination(nanos, TimeUnit.NANOSECONDS));
    }

    /** Whether every slot has made its last call to the listener. */
    private static boolean ended(List<StreamSlot> slots, long nanos) throws InterruptedException {
        long deadline = System.nanoTime() + nanos;
        boolean ended = true;
        for (StreamSlot slot : slots) {
            ended &= slot.awaitEnd(Math.max(0, deadline - System.nanoTime()));
        }
        return ended;
    }

    private interface Wait {
        /** Returns false if the time ran out. */
        boolean await(long nanos) throws InterruptedException;
    }

    /** Waits on after an interrupt, for the rest of the time, and then restores the flag. */
    private static boolean await(Duration atMost, Wait wait) {
        long deadline = System.nanoTime() + atMost.toNanos();
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    return wait.await(Math.max(0, deadline - System.nanoTime()));
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
