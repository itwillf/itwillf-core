package com.itwillf.adapters.common;

import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * What the rest of the code calls a connection: a fixed number, a changing set of pairs, and one
 * WebSocket after another to receive them on. Everything it does happens in a turn of its
 * {@link Turns}, and so do its calls to the listener.
 *
 * <p>Normally there is one socket, {@code active}, and its trades are delivered. To replace it
 * without a loss, {@code next} is opened beside it. Its trades are held back until it takes over,
 * because either socket can be ahead of the other, which would look like missing trades.
 */
final class StreamSlot implements StreamSocket.Owner {

    private static final System.Logger LOG = System.getLogger(StreamSlot.class.getName());
    private static final int MAX_HELD_TRADES = 200_000;
    private static final Duration MAX_ROTATION_SPREAD = Duration.ofMinutes(30);
    private static final Duration LOG_INTERVAL = Duration.ofMinutes(1);
    private static final double GOLDEN_RATIO = 0.618033988749895;

    private final int number;
    private final Protocol protocol;
    private final StreamSettings settings;
    private final MarketListener listener;
    private final HttpClient client;
    private final Turns turns;
    private final Backoff backoff;
    /** Null: never. */
    private final Duration rotateAfter;

    /** What the pair list says, never changed. The turn that follows acts on it. */
    private volatile Set<Instrument> wanted = Set.of();
    private final AtomicBoolean updating = new AtomicBoolean();

    private final Map<String, Pair> pairs = new LinkedHashMap<>();
    private StreamSocket active;
    private StreamSocket next;
    /** Trades that arrived on {@code next}, in order. */
    private List<Held> held = new ArrayList<>();
    /** Opens the next socket. Null if that is not planned. */
    private Turns.Timer reopening;
    /** Lets {@code next} take over. */
    private Turns.Timer takeover;
    /** Covers the pairs again that missed trades often. Null if there are none. */
    private Turns.Timer recovery;
    /** What the listener was told last. Null before that. */
    private Boolean up;

    private int suppressedLogs;
    private long lastLogNanos = System.nanoTime() - LOG_INTERVAL.toNanos();

    private static final class Pair {
        final Instrument instrument;
        /** The listener has heard of it. */
        boolean announced;
        /** The listener relies on receiving every trade. */
        boolean covered;
        /** A trade was passed on since then. If ids are consecutive, a jump now means a loss. */
        boolean counting;
        /** The last trade passed on. */
        long lastId = Long.MIN_VALUE;
        /** Its time, as the exchange gave it. Only good for recognising a repetition. */
        long lastIdMs = -1;
        /** Up to when trades were passed on. Never later than the clock here, whatever a trade says. */
        long lastTradeMs = -1;
        /** With how many pairs, at most, it shares a subscription message. */
        int batch;
        /** When an unreadable message may last have hidden a trade. Null if none has. */
        Long missedNanos;
        /** Null if ids are consecutive, because {@code lastId} is enough then. */
        final RecentIds recent;

        Pair(Instrument instrument, Protocol protocol) {
            this.instrument = instrument;
            this.batch = protocol.pairsPerRequest();
            this.recent = protocol.consecutiveIds() ? null : new RecentIds();
        }

        boolean isRepetition(Trade trade) {
            if (recent != null) {
                return recent.contains(trade.id());
            }
            return trade.id() <= lastId && (counting || trade.timeMs() <= lastIdMs);
        }
    }

    private record Held(StreamSocket.Subscription subscription, Trade trade, long receivedMs) {}

    StreamSlot(int number, Protocol protocol, StreamSettings settings, MarketListener listener,
            HttpClient client, Turns turns) {
        this.number = number;
        this.protocol = protocol;
        this.settings = settings;
        this.listener = listener;
        this.client = client;
        this.turns = turns;
        this.backoff = new Backoff(settings.backoffMin(), settings.backoffMax());
        this.rotateAfter = settings.rotateAfter() == null ? null
                : settings.rotateAfter().minus(rotationSpread(number, settings.rotateAfter()));
    }

    /** Up to 30 minutes, or 1/46 of a short interval, and different for each slot. */
    private static Duration rotationSpread(int number, Duration rotateAfter) {
        long most = Math.min(MAX_ROTATION_SPREAD.toNanos(), rotateAfter.toNanos() / 46);
        // Multiples of the golden ratio stay apart, however many there are.
        return Duration.ofNanos((long) (most * (number * GOLDEN_RATIO % 1.0)));
    }

    /**
     * The pairs to watch from now on. Call it after every refresh of the pair list, changed or not:
     * it also tries again what was refused. Returns at once.
     */
    void watch(Set<Instrument> instruments) {
        wanted = new LinkedHashSet<>(instruments);
        if (!updating.getAndSet(true)) {
            turns.later(this::update);
        }
    }

    /** Stops at once, except for a call to the listener that has begun; see {@link #awaitEnd}. */
    void close() {
        turns.close();
    }

    /** Whether the caller is the listener, called by this slot. */
    boolean isCalling() {
        return turns.isMine();
    }

    /** Whether the last call to the listener returned in time. */
    boolean awaitEnd(long nanos) throws InterruptedException {
        return turns.awaitEnd(nanos);
    }

    private void update() {
        updating.set(false);
        if (up == null) {
            report(false); // So that the listener knows of it while it connects.
        }
        Map<String, Instrument> listed = new LinkedHashMap<>();
        wanted.forEach(instrument -> listed.put(instrument.symbol(), instrument));
        List<String> gone = new ArrayList<>();
        Set<String> dropped = new HashSet<>();
        pairs.forEach((symbol, pair) -> {
            if (!pair.instrument.equals(listed.get(symbol))) {
                gone.add(symbol);
                if (pair.announced) {
                    dropped.add(symbol);
                }
            }
        });
        gone.forEach(pairs::remove);
        listed.forEach((symbol, instrument) -> pairs.computeIfAbsent(symbol,
                s -> new Pair(instrument, protocol)));
        if (!dropped.isEmpty()) {
            tell(() -> listener.onDropped(number, dropped));
        }
        for (StreamSocket socket : new StreamSocket[] {active, next}) {
            if (socket != null && socket.isOpen()) {
                int most = protocol.pairsPerRequest();
                for (int from = 0; from < gone.size(); from += most) {
                    socket.unsubscribe(gone.subList(from, Math.min(gone.size(), from + most)));
                }
                subscribe(socket);
            }
        }
        if (active == null && reopening == null) {
            open();
        }
    }

    /** Subscribes to every pair the socket does not have. */
    private void subscribe(StreamSocket socket) {
        // A pair that was refused must not take many others with it again.
        Map<Integer, List<String>> batches = new TreeMap<>();
        pairs.forEach((symbol, pair) -> {
            if (!socket.hasSubscription(symbol)) {
                List<String> batch = batches.computeIfAbsent(pair.batch, size -> new ArrayList<>());
                batch.add(symbol);
                if (batch.size() == pair.batch) {
                    socket.subscribe(batch);
                    batch.clear();
                }
            }
        });
        batches.values().forEach(batch -> {
            if (!batch.isEmpty()) {
                socket.subscribe(batch);
            }
        });
    }

    private void open() {
        reopening = null;
        StreamSocket socket = new StreamSocket(this, turns, protocol, settings);
        if (active == null) {
            active = socket;
        } else {
            next = socket;
        }
        socket.open(client, settings.stream());
    }

    private void openAfterBackoff() {
        reopening = turns.after(backoff.next(), this::open);
    }

    @Override
    public void opened(StreamSocket socket) {
        subscribe(socket);
        if (rotateAfter != null) {
            socket.whenLasted(rotateAfter, () -> {
                if (socket == active && next == null && reopening == null) {
                    LOG.log(System.Logger.Level.INFO, "Connection {0} is due for replacement", number);
                    open();
                }
            });
        }
        checkSettled(socket);
    }

    @Override
    public void leaving(StreamSocket socket) {
        LOG.log(System.Logger.Level.INFO, "{0} is about to close connection {1}",
                StreamingAdapter.nameInLogs(protocol), number);
        if (socket == active) {
            replaceLeaving();
        }
    }

    /** At once, or after a delay if this happens again and again. */
    private void replaceLeaving() {
        if (next == null && reopening == null) {
            if (active.lasted(settings.backoffMax())) {
                backoff.reset();
                open();
            } else {
                openAfterBackoff();
            }
        }
    }

    @Override
    public void answered(StreamSocket socket, List<String> symbols, boolean accepted) {
        if (accepted) {
            symbols.forEach(symbol -> pairs.get(symbol).batch = protocol.pairsPerRequest());
            if (socket == active) {
                cover(symbols);
            }
        } else {
            LOG.log(System.Logger.Level.WARNING, "{0} refused a request for {1} pairs on connection {2}: {3}",
                    StreamingAdapter.nameInLogs(protocol), symbols.size(), number,
                    printable(String.join(" ", symbols)));
            boolean covered = false;
            for (String symbol : symbols) {
                Pair pair = pairs.get(symbol);
                pair.batch = Math.max(1, symbols.size() / 10);
                covered |= pair.covered;
            }
            if (socket == next && covered && symbols.size() > 1) {
                // Taking over now would lose pairs that the present socket still delivers.
                socket.discard();
                failed(socket, "it did not get all pairs");
                return;
            }
        }
        checkSettled(socket);
    }

    /** Acts once nothing is left to ask for. */
    private void checkSettled(StreamSocket socket) {
        if (!socket.isSettled()) {
            return;
        }
        if (socket == active) {
            report(true);
        } else {
            // The answer proves that the active socket has delivered all that the next one missed.
            takeOverAfterOverlap(System.nanoTime(), active.ping());
        }
    }

    /** Waits for the answer to this ping too. Without one the active socket fails. */
    private void takeOverAfterOverlap(long settledNanos, long ping) {
        if (takeover != null) {
            takeover.cancel();
        }
        takeover = turns.after(settings.overlap(), () -> {
            if (next == null || !next.isSettled()) {
                return; // Comes back once it is settled again.
            }
            if (active.isCompleteUntil(settledNanos)) {
                takeOver();
            } else if (active.isOverdue(ping)) {
                StreamSocket old = active;
                old.discard();
                failed(old, "it did not answer a ping");
            } else {
                takeOverAfterOverlap(settledNanos, ping);
            }
        });
    }

    @Override
    public void traded(StreamSocket socket, StreamSocket.Subscription subscription, List<Trade> trades,
            long receivedMs) {
        if (socket == next) {
            trades.forEach(trade -> held.add(new Held(subscription, trade, receivedMs)));
            if (held.size() > MAX_HELD_TRADES) {
                LOG.log(System.Logger.Level.WARNING, "Connection {0} is replaced early: too many trades", number);
                takeOver();
            }
        } else {
            boolean delivered = false;
            for (Trade trade : trades) {
                delivered |= deliver(trade, receivedMs);
            }
            if (!delivered) {
                tell(() -> listener.onAlive(number, receivedMs));
            }
        }
    }

    /** Returns false if the trade was passed on before. */
    private boolean deliver(Trade trade, long receivedMs) {
        Pair pair = pairs.get(trade.symbol());
        if (pair.isRepetition(trade)) {
            return false;
        }
        if (pair.recent != null) {
            pair.recent.add(trade.id(), trade.timeMs(), receivedMs, next != null);
        } else if (pair.counting && trade.id() - 1 > pair.lastId) {
            // A time far ahead is not believable, and would leave the pair unknown until then.
            long tradeMs = Math.min(trade.timeMs(), receivedMs + SecondBars.MAX_AHEAD_MS);
            Gap gap = new Gap(protocol.exchange(), Set.of(trade.symbol()),
                    Math.min(pair.lastTradeMs, tradeMs), Math.max(pair.lastTradeMs, tradeMs));
            tell(() -> listener.onGap(number, gap));
        }
        pair.counting = true;
        pair.lastId = trade.id();
        pair.lastIdMs = trade.timeMs();
        pair.lastTradeMs = Math.max(pair.lastTradeMs, Math.min(trade.timeMs(), receivedMs));
        tell(() -> listener.onTrade(number, trade, receivedMs));
        return true;
    }

    @Override
    public void alive(StreamSocket socket, long receivedMs) {
        // The next socket cannot vouch for what the active one has yet to deliver.
        if (socket == active) {
            tell(() -> listener.onAlive(number, receivedMs));
        }
    }

    @Override
    public void unreadable(StreamSocket socket, String text, IOException why) {
        logSometimes("Unreadable message on connection " + number + ": "
                + printable(text.substring(0, Math.min(text.length(), 200))), why);
    }

    /**
     * A gap up to now. But a pair to which this happens again and again stays in one gap until its
     * messages have been readable for a while, or the listener would hear of each of them.
     */
    @Override
    public void missed(StreamSocket socket, List<String> symbols, long beforeMs) {
        if (socket != active) {
            return; // The new start of its subscriptions is all that a takeover needs.
        }
        lose(symbols.stream().map(pairs::get).toList(), beforeMs);
        List<String> again = new ArrayList<>();
        for (String symbol : symbols) {
            Pair pair = pairs.get(symbol);
            if (pair.missedNanos == null || readableForMs(pair) >= settings.backoffMax().toMillis()) {
                again.add(symbol);
            }
            pair.missedNanos = System.nanoTime();
        }
        cover(again);
        if (again.size() < symbols.size() && recovery == null) {
            recovery = turns.after(settings.backoffMax(), this::recover);
        }
    }

    private static long readableForMs(Pair pair) {
        return (System.nanoTime() - pair.missedNanos) / 1_000_000;
    }

    /** Covers the pairs whose messages have been readable for long enough, and waits for the others. */
    private void recover() {
        recovery = null;
        if (active == null) {
            return; // The next connection covers them.
        }
        List<String> again = new ArrayList<>();
        long longestMs = -1;
        for (Pair pair : pairs.values()) {
            String symbol = pair.instrument.symbol();
            if (!pair.covered && pair.missedNanos != null && active.accepted(symbol) != null) {
                long readableMs = readableForMs(pair);
                if (readableMs >= settings.backoffMax().toMillis()) {
                    again.add(symbol);
                } else {
                    longestMs = Math.max(longestMs, readableMs);
                }
            }
        }
        cover(again);
        if (longestMs >= 0) {
            recovery = turns.after(settings.backoffMax().minusMillis(longestMs), this::recover);
        }
    }

    @Override
    public void failed(StreamSocket socket, String why) {
        LOG.log(System.Logger.Level.WARNING, "Connection {0} lost its {1} socket: {2}", number,
                socket == active ? "active" : "next", printable(why));
        if (socket.lasted(settings.backoffMax())) {
            backoff.reset();
        }
        if (socket == next) {
            next = null;
            held = new ArrayList<>();
            openAfterBackoff();
        } else if (next != null) {
            takeOver();
        } else {
            active = null;
            report(false);
            lose(pairs.values(), socket.heardMs());
            if (reopening != null) {
                reopening.cancel();
            }
            openAfterBackoff();
        }
    }

    /**
     * Makes the next socket the active one. A pair stays covered if nothing of it can be lost:
     * either the trade ids show it, by their order or because both sockets had the same trade, or
     * the old socket has answered a ping from after the new one began to receive the pair.
     */
    private void takeOver() {
        StreamSocket old = active;
        old.discard();
        active = next;
        next = null;
        if (takeover != null) {
            takeover.cancel();
            takeover = null;
        }
        List<Held> replay = held;
        held = new ArrayList<>();
        // An unsubscribed pair, or one listed again since, has another subscription or none.
        replay.removeIf(one -> active.accepted(one.trade.symbol()) != one.subscription);
        Set<String> traded = new HashSet<>();
        for (Held one : replay) {
            // Without an order of the ids, only a trade that both had shows that none is between.
            Pair pair = pairs.get(one.trade.symbol());
            if (pair.recent == null || pair.recent.contains(one.trade.id())) {
                traded.add(one.trade.symbol());
            }
        }

        List<Pair> lost = new ArrayList<>();
        List<String> found = new ArrayList<>();
        pairs.forEach((symbol, pair) -> {
            StreamSocket.Subscription subscription = active.accepted(symbol);
            boolean unbroken = subscription != null && (pair.counting && traded.contains(symbol)
                    || old.isCompleteUntil(subscription.acceptedNanos()));
            if (pair.covered && !unbroken) {
                lost.add(pair);
            }
            if (subscription != null && !(pair.covered && unbroken)) {
                found.add(symbol);
            }
        });
        if (lost.stream().anyMatch(pair -> active.accepted(pair.instrument.symbol()) == null)) {
            report(false);
        }
        lose(lost, old.heardMs());
        cover(found);
        for (Held one : replay) {
            // Never earlier than what the listener has seen from the old socket.
            deliver(one.trade, Math.max(one.receivedMs, old.heardMs()));
        }
        checkSettled(active);
        if (active.isLeaving()) {
            replaceLeaving();
        }
    }

    private void lose(Collection<Pair> all, long lastMessageMs) {
        Set<String> symbols = new HashSet<>();
        for (Pair pair : all) {
            if (pair.covered) {
                pair.covered = false;
                pair.counting = false;
                symbols.add(pair.instrument.symbol());
            }
        }
        if (!symbols.isEmpty()) {
            Gap gap = new Gap(protocol.exchange(), symbols, lastMessageMs, Gap.OPEN);
            tell(() -> listener.onGap(number, gap));
        }
    }

    /** These pairs are subscribed on the active socket. */
    private void cover(List<String> symbols) {
        Map<Long, Set<Instrument>> byStart = new HashMap<>();
        for (String symbol : symbols) {
            Pair pair = pairs.get(symbol);
            pair.announced = true;
            pair.covered = true;
            // What the old socket delivered before a takeover may be later than the subscription.
            long fromMs = Math.max(active.accepted(symbol).completeFromMs(), pair.lastTradeMs + 1);
            byStart.computeIfAbsent(fromMs, start -> new HashSet<>()).add(pair.instrument);
        }
        byStart.forEach((fromMs, covered) -> tell(() -> listener.onCovered(number, covered, fromMs)));
    }

    private void report(boolean now) {
        if (up == null || up != now) {
            up = now;
            tell(() -> listener.onConnection(new ConnectionState(protocol.exchange(), number, now)));
        }
    }

    private void tell(Runnable call) {
        if (turns.isClosed()) {
            return;
        }
        try {
            call.run();
        } catch (Throwable e) {
            // Errors too: the connection is fine, and the state here must stay in step with it.
            logSometimes("The listener of connection " + number + " failed", e);
        }
    }

    /** At most once a minute, because every message may cause it. */
    private void logSometimes(String message, Throwable why) {
        long now = System.nanoTime();
        if (now - lastLogNanos < LOG_INTERVAL.toNanos()) {
            suppressedLogs++;
            return;
        }
        LOG.log(System.Logger.Level.WARNING, message + " (" + suppressedLogs + " more since the last report)", why);
        lastLogNanos = now;
        suppressedLogs = 0;
    }

    /** What an exchange sends is untrusted: no control characters or broken surrogates in the log. */
    private static String printable(String text) {
        return text.replaceAll("\\p{C}", "?");
    }
}
