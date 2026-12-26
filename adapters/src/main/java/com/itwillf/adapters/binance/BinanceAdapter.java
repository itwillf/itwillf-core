package com.itwillf.adapters.binance;

import static java.util.Objects.requireNonNull;

import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Every trade on every Binance spot pair. Reads the pair list and spreads it over the slots. */
public final class BinanceAdapter implements ExchangeAdapter {

    private static final System.Logger LOG = System.getLogger(BinanceAdapter.class.getName());
    /** How long {@link #close} waits for the listener, before it interrupts it and after that. */
    private static final Duration LISTENER_GRACE = Duration.ofSeconds(1);
    private static final Duration THREADS_GRACE = Duration.ofSeconds(1);

    private final BinanceSettings settings;
    private final ScheduledThreadPoolExecutor timers;
    /** For everything that may block: the listener, and reading the pair list. */
    private final ExecutorService workers;
    private final HttpClient streams;
    private final BinanceRest rest;
    private final Backoff firstList;

    // Only used while the pair list is read, which happens once at a time.
    private final PairSlots distribution;
    private final List<Set<Instrument>> pairs = new ArrayList<>();
    private boolean listed;

    // Guarded by this.
    private final List<BinanceSlot> slots = new ArrayList<>();
    private MarketListener listener;
    private boolean closed;

    public BinanceAdapter(BinanceSettings settings) {
        this.settings = requireNonNull(settings, "settings");
        // After close() there is nothing left to do, so what comes then is dropped without a word.
        timers = new ScheduledThreadPoolExecutor(1, daemons("binance-timer"),
                new ThreadPoolExecutor.DiscardPolicy());
        workers = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60, TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemons("binance"), new ThreadPoolExecutor.DiscardPolicy());
        streams = HttpClient.newBuilder().executor(workers).build();
        rest = new BinanceRest(settings.rest());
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

    @Override
    public String exchange() {
        return "binance";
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

    private void refresh() {
        Duration pause = settings.refresh();
        Duration least = Duration.ZERO;
        try {
            List<Instrument> instruments = rest.instruments();
            if (instruments.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "The Binance pair list is empty; keeping the present pairs");
            } else {
                watch(instruments);
                listed = true;
            }
        } catch (InterruptedException e) {
            return; // Closed.
        } catch (IOException | RuntimeException e) {
            if (isClosed()) {
                return;
            }
            LOG.log(System.Logger.Level.WARNING, "Could not read the Binance pair list; keeping the present pairs", e);
            if (e instanceof RateLimitedException limited) {
                least = limited.retryAfter();
            }
        }
        if (!listed) {
            pause = shorter(pause, firstList.next()); // Nothing is watched yet, so hurry.
        }
        // The conversion does not overflow, however long Binance says to stay away.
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
                slots.add(new BinanceSlot(slots.size(), settings, listener, streams,
                        new Turns(timers, workers)));
            }
            for (int i = 0; i < slots.size(); i++) {
                slots.get(i).watch(pairs.get(i));
            }
        }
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
     * blocks after a second is interrupted.
     */
    @Override
    public void close() {
        List<BinanceSlot> open;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            open = List.copyOf(slots);
        }
        open.forEach(BinanceSlot::close);
        timers.shutdownNow();
        // An interrupt must not cut the waiting short, or trades could follow after the return.
        boolean interrupted = Thread.interrupted();
        try {
            if (!ended(open)) {
                workers.shutdownNow();
                if (!ended(open)) {
                    LOG.log(System.Logger.Level.WARNING, "The listener does not return, even when interrupted");
                }
            }
            rest.close();
            streams.shutdownNow();
            streams.awaitTermination(THREADS_GRACE);
            workers.shutdownNow();
            workers.awaitTermination(THREADS_GRACE.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            rest.close();
            streams.shutdownNow();
            workers.shutdownNow();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Whether every slot has made its last call to the listener. */
    private static boolean ended(List<BinanceSlot> slots) throws InterruptedException {
        long deadline = System.nanoTime() + LISTENER_GRACE.toNanos();
        boolean ended = true;
        for (BinanceSlot slot : slots) {
            ended &= slot.awaitEnd(Math.max(0, deadline - System.nanoTime()));
        }
        return ended;
    }
}
