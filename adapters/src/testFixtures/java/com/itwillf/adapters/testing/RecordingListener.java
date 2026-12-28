package com.itwillf.adapters.testing;

import static org.junit.jupiter.api.Assertions.fail;

import com.itwillf.core.market.ConnectionState;
import com.itwillf.core.market.Gap;
import com.itwillf.core.market.Instrument;
import com.itwillf.core.market.MarketListener;
import com.itwillf.core.market.Trade;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Remembers every call, in order, and lets a test wait for one. */
public class RecordingListener implements MarketListener {

    private static final Duration PATIENCE = Duration.ofSeconds(20);

    public sealed interface Call {
        int connection();
    }

    public record Covered(int connection, Set<Instrument> pairs, long fromMs) implements Call {}

    public record Dropped(int connection, Set<String> symbols) implements Call {}

    public record Traded(int connection, Trade trade, long receivedMs) implements Call {}

    public record Alive(int connection, long receivedMs) implements Call {}

    public record Gapped(int connection, Gap gap) implements Call {}

    public record Connected(int connection, boolean up) implements Call {}

    private final List<Call> calls = new ArrayList<>();

    @Override
    public void onCovered(int connection, Set<Instrument> pairs, long fromMs) {
        add(new Covered(connection, pairs, fromMs));
    }

    @Override
    public void onDropped(int connection, Set<String> symbols) {
        add(new Dropped(connection, symbols));
    }

    @Override
    public void onTrade(int connection, Trade trade, long receivedMs) {
        add(new Traded(connection, trade, receivedMs));
    }

    @Override
    public void onAlive(int connection, long receivedMs) {
        add(new Alive(connection, receivedMs));
    }

    @Override
    public void onGap(int connection, Gap gap) {
        add(new Gapped(connection, gap));
    }

    @Override
    public void onConnection(ConnectionState state) {
        add(new Connected(state.connection(), state.up()));
    }

    private synchronized void add(Call call) {
        calls.add(call);
        notifyAll();
    }

    /** Every call so far, without {@link Alive}. */
    public synchronized List<Call> calls() {
        return calls.stream().filter(call -> !(call instanceof Alive)).toList();
    }

    /** The calls of one kind so far. */
    public synchronized <T extends Call> List<T> calls(Class<T> kind) {
        return calls.stream().filter(kind::isInstance).map(kind::cast).toList();
    }

    /** The ids of the trades of one pair so far. */
    public List<Long> ids(String symbol) {
        return calls(Traded.class).stream().map(Traded::trade)
                .filter(trade -> trade.symbol().equals(symbol)).map(Trade::id).toList();
    }

    /** Waits for the trade with this id. */
    public void awaitTrade(String symbol, long id) {
        await("trade " + id + " of " + symbol, () -> ids(symbol).contains(id));
    }

    public void awaitCovered(String symbol, int times) {
        await(symbol + " covered " + times + " times", () -> calls(Covered.class).stream()
                .filter(covered -> covered.pairs().stream().anyMatch(pair -> pair.symbol().equals(symbol)))
                .count() >= times);
    }

    /** Waits until the condition holds, and fails with every call so far if it never does. */
    public synchronized void await(String what, BooleanSupplier condition) {
        long deadline = System.nanoTime() + PATIENCE.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - deadline > 0) {
                fail("no " + what + " in " + PATIENCE + " after " + calls());
            }
            try {
                wait(20);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
