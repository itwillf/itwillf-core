package com.itwillf.adapters.common;

import com.itwillf.core.market.SecondBars;
import com.itwillf.core.market.Trade;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * One WebSocket and its subscriptions. Fails when it closes, stays silent, or leaves a request
 * without an answer, and is then of no more use. It does not rely on being told of the end: if a
 * connection breaks off during a pause in reading, the JDK loses that event. So it sends a ping
 * when nothing has come for a while, and fails if nothing follows. If the exchange wants pings from
 * busy connections too, it sends those as well. Every method except the callbacks of
 * {@link WebSocket.Listener} is called in a turn, and the owner is called in one.
 */
final class StreamSocket implements WebSocket.Listener {

    /**
     * The longest pause in reading once we have caught up. Waiting for a message costs many times
     * more CPU than handling it, so messages are left to collect for a while. What the JDK has read
     * ahead is still unread when a pause starts, and waits for all of it and for the messages
     * before it. So a trade is typically read 100 to 200 ms after it arrived, sometimes later.
     */
    private static final Duration MAX_PAUSE = Duration.ofMillis(100);
    /**
     * About how many messages may collect in a pause. 100 trades are 23 KB, which always fits the
     * receive buffer. If it filled up, the exchange would have to wait and we would fall behind.
     */
    private static final int COLLECTED = 100;
    /** A longer text counts as several messages: it may hold a thousand trades. */
    private static final int MESSAGE_CHARS = 230;
    /** A message that took longer than this to come was not there yet when it was asked for. */
    private static final long NOTICEABLE_NANOS = 20_000;
    /**
     * Where {@link #emptiness} means that we have caught up. The JDK hands over a long backlog
     * in pieces of 16 KB, about 70 trades, and there is a wait before each piece. So one wait does
     * not count, but two do that are up to four messages apart. A piece of a longer message makes
     * up for the wait before it by its size.
     */
    private static final int EMPTY = 8;
    private static final int WAITED = 6;

    /** What the socket tells its owner. Nothing after {@link #discard}. */
    interface Owner {
        void opened(StreamSocket socket);

        /** A subscription to these symbols, all sent in one message, was accepted or refused. */
        void answered(StreamSocket socket, List<String> symbols, boolean accepted);

        /**
         * Trades of a pair whose subscription was accepted, oldest first and at least one.
         * {@code receivedMs}, here and below, is when the message was read, which can be a few
         * hundred ms after it arrived.
         */
        void traded(StreamSocket socket, Subscription subscription, List<Trade> trades, long receivedMs);

        /** Any other message, pings included. */
        void alive(StreamSocket socket, long receivedMs);

        void unreadable(StreamSocket socket, String text, IOException why);

        /**
         * Trades of these pairs may have been in an unreadable message, and no id will show it. From
         * now on their subscriptions are complete again. {@code beforeMs} is when the message before
         * was read.
         */
        void missed(StreamSocket socket, List<String> symbols, long beforeMs);

        /** The exchange is about to close this connection. */
        void leaving(StreamSocket socket);

        /** The socket has discarded itself. */
        void failed(StreamSocket socket, String why);
    }

    static final class Subscription {
        final String symbol;
        private boolean accepted;
        private long acceptedMs;
        private long acceptedNanos;
        /** Time of the last trade that came before the answer, but never far ahead of our clock. */
        private long ignoredTradeMs = -1;

        private Subscription(String symbol) {
            this.symbol = symbol;
        }

        /** From this time on, every trade is passed on. */
        long completeFromMs() {
            return Math.max(acceptedMs, ignoredTradeMs + 1);
        }

        /** When the subscription was accepted, on the clock of {@link System#nanoTime}. */
        long acceptedNanos() {
            return acceptedNanos;
        }
    }

    /** A message to send. {@code symbols} is empty for a ping, and the id is then its token. */
    private record Request(long id, boolean subscribe, List<Subscription> of, List<String> symbols) {}

    private record Sent(Request request, long at) {}

    /** When a ping was asked for, by {@link System#nanoTime} and by {@link #clock}. */
    private record Ping(long nanos, long at) {}

    private final Owner owner;
    private final Turns turns;
    private final Protocol protocol;
    private final Duration silence;
    private final Duration quiet;
    private final Duration answer;
    /** Null: never. */
    private final Duration keepAlive;
    private final Duration messageInterval;

    private final Map<String, Subscription> subscriptions = new HashMap<>();
    private final Deque<Request> outbox = new ArrayDeque<>();
    /** Requests without an answer, oldest first. */
    private final Map<Long, Sent> unanswered = new LinkedHashMap<>();
    /** Pings without an answer, by token, oldest first. */
    private final NavigableMap<Long, Ping> unansweredPings = new TreeMap<>();
    /** When the latest ping that was answered was asked for. Null before the first answer. */
    private Long completeUntilNanos;
    private CompletableFuture<WebSocket> opening;
    private WebSocket webSocket;
    private boolean discarded;
    private boolean leaving;
    /** Whether a message is being sent, or was sent less than the message interval ago. */
    private boolean sending;
    private long lastRequestId;
    private long lastPingToken;
    /** The token of the last ping that has left the outbox. */
    private long lastPingSent;
    /** Null until it is open. */
    private Long openedNanos;
    /** Null until {@link #whenLasted} is called. */
    private Turns.Timer lasting;
    private long heardMs;

    /** The start of a message that is not complete. Only used by onText. */
    private final StringBuilder parts = new StringBuilder();

    // The time spent on messages, or waiting for a turn, does not count as silence: a message may
    // be there already, unread.
    private volatile boolean busy;
    private volatile long busySinceNanos;
    private long busyNanos;
    private long quietSince;
    /** The token of the ping sent because nothing came, or 0 if something has come since. */
    private long probe;
    /** When that ping was sent. Null while it waits in the outbox. */
    private Long probeSentAt;

    // Only used by the callbacks, which come one at a time.
    /** Messages since the last pause began, long ones counted by their size, and when that was. */
    private int messages;
    private long pausedAtNanos = System.nanoTime();
    private long arrivedNanos;
    private long askedNanos;
    /** How long the last message was worked on. */
    private long workNanos;
    /** Goes up with a message that had to be waited for, and down with one that was there. */
    private int emptiness;
    private boolean paused = true;

    StreamSocket(Owner owner, Turns turns, Protocol protocol, StreamSettings settings) {
        this.owner = owner;
        this.turns = turns;
        this.protocol = protocol;
        this.silence = settings.silence();
        this.quiet = settings.quiet();
        this.answer = settings.answer();
        this.keepAlive = settings.keepAlive();
        this.messageInterval = settings.messageInterval();
    }

    void open(HttpClient client, URI stream) {
        quietSince = clock();
        try {
            opening = client.newWebSocketBuilder().connectTimeout(silence)
                    .buildAsync(protocol.endpoint(stream), this);
        } catch (RuntimeException e) {
            opening = CompletableFuture.failedFuture(e);
        }
        failOnError(opening, "could not connect");
        turns.after(silence, this::checkSilence);
    }

    /** Sends one message. The symbols must be new to this socket, or have been refused by it. */
    void subscribe(List<String> symbols) {
        List<Subscription> of = new ArrayList<>(symbols.size());
        for (String symbol : symbols) {
            Subscription subscription = new Subscription(symbol);
            subscriptions.put(symbol, subscription);
            of.add(subscription);
        }
        enqueue(new Request(++lastRequestId, true, of, List.copyOf(symbols)));
    }

    /** Sends one message. After this, no trade of these symbols is passed on. */
    void unsubscribe(List<String> symbols) {
        List<String> held = new ArrayList<>(symbols);
        held.removeIf(symbol -> subscriptions.remove(symbol) == null);
        if (!held.isEmpty()) {
            enqueue(new Request(++lastRequestId, false, List.of(), held));
        }
    }

    /**
     * Asks for an answer that arrives after everything that is on its way now, however far this
     * socket runs behind. Returns a token for {@link #isOverdue}.
     */
    long ping() {
        long token = ++lastPingToken;
        unansweredPings.put(token, new Ping(System.nanoTime(), clock()));
        enqueue(new Request(token, false, List.of(), List.of()));
        return token;
    }

    /** Whether this ping has had no answer for as long as a socket may be silent. */
    boolean isOverdue(long token) {
        Ping ping = unansweredPings.get(token);
        return ping != null && clock() - ping.at >= silence.toNanos();
    }

    /**
     * Whether everything that the exchange sent before this time, on the clock of
     * {@link System#nanoTime}, is known to have arrived. The answer to a ping proves it. Other
     * messages do not, because they may have been on their way for long.
     */
    boolean isCompleteUntil(long nanos) {
        return completeUntilNanos != null && completeUntilNanos - nanos >= 0;
    }

    /** Whether a subscription was sent, or will be, and was not refused. */
    boolean hasSubscription(String symbol) {
        return subscriptions.containsKey(symbol);
    }

    /** Null if there is none that was accepted. */
    Subscription accepted(String symbol) {
        Subscription subscription = subscriptions.get(symbol);
        return subscription != null && subscription.accepted ? subscription : null;
    }

    /** Whether it is open and every request has been answered. */
    boolean isSettled() {
        return webSocket != null && unanswered.isEmpty()
                && outbox.stream().allMatch(request -> request.symbols.isEmpty());
    }

    boolean isOpen() {
        return webSocket != null && !discarded;
    }

    boolean isLeaving() {
        return leaving;
    }

    boolean lasted(Duration time) {
        return openedNanos != null && System.nanoTime() - openedNanos >= time.toNanos();
    }

    /** Runs the task after this time, unless the socket is discarded before. Call it once. */
    void whenLasted(Duration time, Runnable task) {
        lasting = turns.after(time, task);
    }

    /**
     * When the last message was read, in epoch milliseconds. It can have arrived a few hundred ms
     * before.
     */
    long heardMs() {
        return heardMs;
    }

    /** Closes the socket. The owner hears nothing more of it. */
    void discard() {
        discarded = true;
        subscriptions.clear();
        outbox.clear();
        unanswered.clear();
        if (lasting != null) {
            lasting.cancel();
        }
        if (webSocket != null) {
            webSocket.abort();
        } else if (opening != null) {
            opening.cancel(true);
        }
        // Whoever still refers to this socket must not keep the connection's buffers in memory.
        webSocket = null;
        opening = null;
    }

    private void fail(String why) {
        if (!discarded) {
            discard();
            owner.failed(this, why);
        }
    }

    private void failOnError(CompletableFuture<WebSocket> step, String what) {
        step.whenComplete((ws, error) -> {
            if (error != null) {
                turns.later(() -> fail(what + ": " + error));
            }
        });
    }

    private void enqueue(Request request) {
        outbox.add(request);
        send();
    }

    /** One message at a time, because the JDK allows no more, and with a pause after each. */
    private void send() {
        if (sending || discarded || webSocket == null || outbox.isEmpty()) {
            return;
        }
        sending = true;
        Request request = outbox.poll();
        CompletableFuture<WebSocket> sent;
        if (request.symbols.isEmpty()) {
            if (request.id == probe) {
                probeSentAt = clock();
            }
            lastPingSent = request.id;
            String text = protocol.ping(request.id);
            sent = text == null
                    ? webSocket.sendPing(ByteBuffer.allocate(Long.BYTES).putLong(request.id).flip())
                    : webSocket.sendText(text, true);
        } else {
            unanswered.put(request.id, new Sent(request, clock()));
            sent = webSocket.sendText(request.subscribe
                    ? protocol.subscribe(request.id, request.symbols)
                    : protocol.unsubscribe(request.id, request.symbols), true);
        }
        failOnError(sent, "could not send");
        sent.thenRun(() -> turns.later(() -> turns.after(messageInterval, () -> {
            sending = false;
            send();
        })));
    }

    /** Time in nanoseconds that stands still while a message is handled. */
    private long clock() {
        return (busy ? busySinceNanos : System.nanoTime()) - busyNanos;
    }

    private void checkSilence() {
        if (discarded) {
            return;
        }
        long now = clock();
        long quiet = now - quietSince;
        long waiting = unanswered.isEmpty() ? 0 : now - unanswered.values().iterator().next().at;
        long left = silence.toNanos() - Math.max(quiet, waiting);
        if (left > 0) {
            turns.after(Duration.ofNanos(left).plusMillis(1), this::checkSilence);
        } else if (webSocket == null) {
            fail("no connection in " + silence.toMillis() + " ms");
        } else {
            fail((quiet >= waiting ? "silent" : "a request was not answered") + " for "
                    + silence.toMillis() + " ms");
        }
    }

    /** Pings a connection on which nothing comes, and gives it up if nothing comes after that. */
    private void checkQuiet() {
        if (discarded) {
            return;
        }
        long now = clock();
        long left;
        if (probe == 0) {
            left = quiet.toNanos() - (now - quietSince);
            if (left <= 0) {
                probe = lastPingToken + 1; // First, because the ping may be sent at once.
                ping();
                left = answer.toNanos();
            }
        } else {
            // Counted from when it was sent, because it may have had to wait for its turn.
            left = answer.toNanos() - (probeSentAt == null ? 0 : now - probeSentAt);
            if (left <= 0) {
                fail("nothing came for " + answer.toMillis() + " ms after a ping");
                return;
            }
        }
        // Never later than this, because the answer may come at once and a new quiet time begin.
        left = Math.min(left, quiet.toNanos());
        turns.after(Duration.ofNanos(left).plusMillis(1), this::checkQuiet);
    }

    private void keepAlive() {
        if (!discarded) {
            ping();
            turns.after(keepAlive, this::keepAlive);
        }
    }

    @Override
    public void onOpen(WebSocket opened) {
        arrived();
        handle(opened, () -> {
            webSocket = opened;
            openedNanos = System.nanoTime();
            quietSince = clock();
            turns.after(quiet, this::checkQuiet);
            if (keepAlive != null) {
                turns.after(keepAlive, this::keepAlive);
            }
            owner.opened(this);
        });
        if (webSocket == null) {
            opened.abort(); // It was given up, most likely while it opened.
        }
    }

    @Override
    public CompletionStage<?> onText(WebSocket from, CharSequence data, boolean last) {
        arrived(Math.max(1, data.length() / MESSAGE_CHARS));
        if (!last) {
            parts.append(data);
            askForNext(from);
            return null;
        }
        String text = data.toString();
        if (!parts.isEmpty()) {
            text = parts.append(text).toString();
            parts.setLength(0);
        }
        StreamMessage message = null;
        IOException unreadable = null;
        try {
            message = protocol.parse(text);
        } catch (IOException e) {
            unreadable = e;
        }
        received(from, message, text, unreadable);
        return null;
    }

    @Override
    public CompletionStage<?> onBinary(WebSocket from, ByteBuffer data, boolean last) {
        arrived();
        received(from, new StreamMessage.Other(), null, null);
        return null;
    }

    /** The JDK has answered it already. */
    @Override
    public CompletionStage<?> onPing(WebSocket from, ByteBuffer data) {
        arrived();
        received(from, new StreamMessage.Other(), null, null);
        return null;
    }

    @Override
    public CompletionStage<?> onPong(WebSocket from, ByteBuffer data) {
        arrived();
        // One that answers no ping of ours is allowed, and proves nothing.
        long token = data.remaining() == Long.BYTES ? data.getLong() : StreamMessage.Pong.NO_TOKEN;
        received(from, token == StreamMessage.Pong.NO_TOKEN
                ? new StreamMessage.Other() : new StreamMessage.Pong(token), null, null);
        return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket from, int status, String reason) {
        turns.take(() -> fail("closed by " + StreamingAdapter.nameInLogs(protocol) + ", status " + status));
        return null;
    }

    @Override
    public void onError(WebSocket from, Throwable error) {
        turns.take(() -> fail("broken: " + error));
    }

    private void ponged(long token) {
        if (token == StreamMessage.Pong.NO_TOKEN && !unansweredPings.isEmpty()
                && unansweredPings.firstKey() <= lastPingSent) {
            // Pings are answered in order, so this is about the oldest.
            token = unansweredPings.firstKey();
        }
        Ping ping = unansweredPings.get(token);
        if (ping != null) {
            completeUntilNanos = ping.nanos;
            // The exchange may leave out the answers to earlier ones.
            unansweredPings.headMap(token, true).clear();
        }
    }

    private void received(WebSocket from, StreamMessage message, String text, IOException unreadable) {
        long receivedMs = System.currentTimeMillis();
        long receivedNanos = System.nanoTime();
        handle(from, () -> {
            long beforeMs = heardMs;
            heardMs = receivedMs;
            quietSince = clock();
            probe = 0;
            probeSentAt = null;
            if (unreadable != null) {
                owner.unreadable(this, text, unreadable);
                if (!protocol.consecutiveIds()) {
                    List<String> missed = startAgain(unreadable, receivedMs, receivedNanos);
                    if (!missed.isEmpty()) {
                        owner.missed(this, missed, beforeMs);
                    }
                }
            } else {
                read(message, receivedMs, receivedNanos);
            }
        });
    }

    /**
     * Makes the accepted subscriptions that the message may have been about count as accepted now.
     * What came on them before is then no proof of anything. Returns their symbols.
     */
    private List<String> startAgain(IOException unreadable, long receivedMs, long receivedNanos) {
        String symbol = unreadable instanceof UnreadableMessageException known ? known.symbol() : null;
        List<String> symbols = new ArrayList<>();
        for (String each : symbol == null ? List.copyOf(subscriptions.keySet()) : List.of(symbol)) {
            if (accepted(each) != null) {
                Subscription again = new Subscription(each);
                again.accepted = true;
                again.acceptedMs = receivedMs + 1; // The lost trades may be as late as the message.
                again.acceptedNanos = receivedNanos;
                subscriptions.put(each, again);
                symbols.add(each);
            }
        }
        return symbols;
    }

    /** Takes a turn, unless the socket was discarded, and then asks for the next message. */
    private void handle(WebSocket from, Runnable task) {
        busySinceNanos = System.nanoTime();
        busy = true;
        turns.take(() -> {
            try {
                if (!discarded) {
                    task.run();
                }
            } finally {
                busyNanos += System.nanoTime() - busySinceNanos;
                busy = false;
            }
        });
        askForNext(from);
    }

    private void arrived() {
        arrived(1);
    }

    /** To be called first for every message, or part of one. {@code size} is how many it counts as. */
    private void arrived(int size) {
        arrivedNanos = System.nanoTime();
        messages += size;
        if (paused) {
            paused = false;
            emptiness = 0;
        } else if (arrivedNanos - askedNanos > Math.max(NOTICEABLE_NANOS, 2 * workNanos)) {
            // Compared with the work, because everything takes longer on a slow machine.
            emptiness = Math.max(0, emptiness + WAITED - (size - 1));
        } else {
            emptiness = Math.max(0, emptiness - size);
        }
    }

    /**
     * Reads on until we have caught up, and then pauses. The pause ends without a turn: while it
     * waited for one, it would look as if no message came. Not on the timer's thread, because the
     * JDK may hand over the next message in the thread that asks for it.
     */
    private void askForNext(WebSocket from) {
        askedNanos = System.nanoTime();
        workNanos = askedNanos - arrivedNanos;
        if (emptiness < EMPTY) {
            from.request(1);
            return;
        }
        long pause = Math.min(MAX_PAUSE.toNanos(), (askedNanos - pausedAtNanos) / messages * COLLECTED);
        paused = true;
        pausedAtNanos = askedNanos;
        messages = 0;
        turns.afterWithoutTurn(Duration.ofNanos(pause), () -> from.request(1));
    }

    private void read(StreamMessage message, long receivedMs, long receivedNanos) {
        if (message instanceof StreamMessage.Trades(List<Trade> trades) && !trades.isEmpty()) {
            Subscription subscription = subscriptions.get(trades.getFirst().symbol());
            if (subscription != null && subscription.accepted) {
                owner.traded(this, subscription, trades, receivedMs);
                return;
            }
            if (subscription != null) {
                // A time far ahead is not believable, and would put off the coverage until then.
                for (Trade trade : trades) {
                    subscription.ignoredTradeMs = Math.max(subscription.ignoredTradeMs,
                            Math.min(trade.timeMs(), receivedMs + SecondBars.MAX_AHEAD_MS));
                }
            }
        } else if (message instanceof StreamMessage.Reply reply) {
            answered(reply, receivedMs, receivedNanos);
        } else if (message instanceof StreamMessage.Pong(long token)) {
            ponged(token);
        } else if (message instanceof StreamMessage.Closing && !leaving) {
            leaving = true;
            owner.leaving(this);
        }
        if (!discarded) {
            owner.alive(this, receivedMs);
        }
    }

    private void answered(StreamMessage.Reply reply, long receivedMs, long receivedNanos) {
        long id = reply.id();
        if (id == StreamMessage.Reply.NO_ID && !unanswered.isEmpty()) {
            // Requests are answered in order, so this is about the oldest.
            id = unanswered.keySet().iterator().next();
        }
        Sent sent = unanswered.remove(id);
        if (sent == null) {
            return;
        }
        // An earlier request was refused, but the exchange kept this pair of it. With several pairs
        // nobody knows which one is meant.
        boolean ok = reply.ok() || reply.already() && sent.request.of.size() == 1;
        List<String> symbols = new ArrayList<>();
        for (Subscription subscription : sent.request.of) {
            // The pair may have been unsubscribed since.
            if (subscriptions.get(subscription.symbol) == subscription) {
                symbols.add(subscription.symbol);
                if (ok) {
                    subscription.accepted = true;
                    subscription.acceptedMs = receivedMs;
                    subscription.acceptedNanos = receivedNanos;
                } else {
                    subscriptions.remove(subscription.symbol);
                }
            }
        }
        owner.answered(this, symbols, ok);
    }
}
