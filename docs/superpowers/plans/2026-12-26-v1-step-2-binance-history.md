# v1 Step 2: Binance Feed and Price History Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The scanner reads every trade on every Binance spot pair, folds the trades into one-second bars, and keeps 3 days of 10-second bars and 30 days of one-minute bars in PostgreSQL, with every missing second marked as unknown.

**Architecture:** `core` defines the adapter contract and turns trades into bars, driven only by the timestamps it is given. `adapters` holds a direct Binance WebSocket client. `scanner` joins them with one queue and one thread that owns all bar state, and a second thread that writes one compressed block a minute through `store`.

**Tech Stack:** Java 21 (`java.net.http` for REST and WebSocket, `java.util.zip` for compression), Spring Boot 4.2.1, Jackson 3 streaming parser, PostgreSQL 17, Flyway, Testcontainers 2, Jetty 12.1 WebSocket server (tests only).

**Spec:** [intent/spec.md](../../../intent/spec.md), build step 2 of section 13. Mainly sections 5.1, 5.2, 6, 10 and 11.3.

## Where this sits in v1

Step 1 is merged. Its plan lists what each later step owes; this plan covers the step 2 row. It adds these debts to later steps:

| Step | Must also include |
| --- | --- |
| 3 | `candles()` on the adapter contract, for backfill; USD conversion, derived from the bars (see "Decisions"); the scanner heartbeat (`Publisher.heartbeat`); loading history at start-up; the web deploy waiting for the migrations, because from then on the web app reads the database |
| 4 | Bybit passes `ExchangeAdapterContract` (Task 6) |
| 5 | history writes check the publisher number; the health check covers the database and the exchange feed |
| 6 | the load test repeated on Fly, for an hour; metrics for a dashboard (step 2 only logs them) |

**Needed from the maintainer before this goes live, not before it is built:** a Fly Managed Postgres cluster on the Developer plan in `fra`, attached to `itwillf-scanner`, which sets the `DATABASE_URL` secret. The Fly organization must also allow a fourth machine for a moment, because both the migration and the blue-green scanner deploy start one. The [Free plan](https://docs.fly.io/about/free-plan) allows three, and three are in use.

## Global Constraints

- Java 21 and Spring Boot. `core` depends on nothing, does no I/O and never reads the clock: time comes in as an argument. `store` has no Spring.
- Dependencies point one way: `scanner` → `adapters` → `core`, and `scanner` → `store` → `core`. `adapters` and `store` do not know each other.
- Library versions come from the Spring Boot BOM. Do not pin a version the BOM already pins.
- "Every spot pair the exchange lists as trading is watched. Nothing is excluded."
- "A second inside a gap is **unknown**, and never treated as zero." No trade is lost without a gap being recorded.
- "Symbols are untrusted text and may contain non-ASCII characters; encode them in URLs."
- Binance limits: 1,024 streams per connection, 5 incoming messages a second (our pongs count), 300 connection attempts per 5 minutes, 6,000 request weight a minute. Use 400 pairs per connection.
- At most 3 database connections per scanner. This step uses a pool of 2.
- "Schema changes must work with both the previous and the new version of each app."
- Every merge to `main` deploys the scanner. With no `DATABASE_URL` it must start, stay healthy and collect nothing, as today.
- CI never calls a real exchange. Tests need a running Docker daemon.

## Review Focus

1. **A connection dies without closing.** The last seconds before anyone notices must become unknown, not "no trades". (Task 2)
2. **The database is down for half an hour, or a deploy interrupts a minute.** History has no hole once things recover, and collecting never stops. (Tasks 3, 4 and 7)
3. **Deleted rows do not shrink a PostgreSQL database.** A cleanup that deletes "until the database is small enough" would delete all history. (Task 4)
4. **Binance answers the pair list with an error, a rate limit or an empty list.** The scanner keeps the pairs it has and obeys `Retry-After`. (Tasks 5 and 6)
5. **One strange symbol in the pair list** (Chinese characters, a NUL, a broken surrogate). It must not stop the other pairs. (Tasks 1, 5 and 6)

## File Structure

```
core/src/main/java/com/itwillf/core/market/
  Instrument, Side, Trade, Gap, ConnectionState     what an adapter emits
  ExchangeAdapter, MarketListener                   the adapter contract
  Bar, ClosedSecond, BarSink                        bars and who receives them
  SecondBars        trades → one-second bars, for one exchange
  BarChunk          one period of bars for all pairs of an exchange
  BarRecorder       one-second bars → one BarChunk a minute
store/src/main/java/com/itwillf/store/
  BarChunkCodec     the compressed block format
  BarStore          writes and reads blocks
  Cleanup           retention for every table
store/src/main/resources/db/migration/V2__bars.sql
adapters/src/main/java/com/itwillf/adapters/binance/
  BinanceSettings   addresses and timings
  BinanceRest       pair list
  BinanceMessages   parses stream messages
  PairSlots         which pair goes on which connection
  BinanceSocket     one WebSocket
  BinanceSlot       one logical connection: reconnect, rotation, gaps
  BinanceAdapter    ties them together
adapters/src/testFixtures/java/com/itwillf/adapters/testing/
  FakeExchange, ExchangeAdapterContract, FakeBinance
scanner/src/main/java/com/itwillf/scanner/
  ScannerApplication (migrate command)
  collect/CollectorProperties, CollectorConfiguration, MarketLoop,
          HistoryWriter, Housekeeping, MinuteReport
scanner/src/test/java/com/itwillf/scanner/load/   LoadSource
```

---

### Task 1: Market types and the adapter contract

**Files:**
- Create: `Instrument`, `Side`, `Trade`, `Gap`, `ConnectionState`, `ExchangeAdapter`, `MarketListener`, `Bar` in `core/.../market/`
- Test: `core/src/test/java/com/itwillf/core/market/InstrumentTest.java`, `BarTest.java`

**Interfaces:**
- Produces. All times are epoch milliseconds, because these run thousands of times a second:

```java
public record Instrument(String exchange, String symbol, String base, String quote) {}
public enum Side { BUY, SELL }
public record Trade(String exchange, String symbol, double price, double quantity,
                    Side takerSide, long timeMs, long id) {}
/** Trades may be missing from fromMs up to toMs. */
public record Gap(String exchange, Set<String> symbols, long fromMs, long toMs) {
  public static final long OPEN = Long.MAX_VALUE;   // ends when the pairs are covered again
}
public record ConnectionState(String exchange, int connection, boolean up) {}

public interface ExchangeAdapter extends AutoCloseable {
  String exchange();                                // "binance"
  void start(MarketListener listener);              // returns at once, retries for ever
  @Override void close();
}

/** Calls for one connection come in order, from one thread at a time. */
public interface MarketListener {
  void onCovered(int connection, Set<Instrument> pairs, long fromMs);  // every trade from here on
  void onDropped(int connection, Set<String> symbols);                 // no longer watched
  void onTrade(int connection, Trade trade, long receivedMs);
  void onAlive(int connection, long receivedMs);    // any other message, pings included
  void onGap(int connection, Gap gap);
  void onConnection(ConnectionState state);
}

/** Prices and volumes in the quote currency. */
public record Bar(double open, double high, double low, double close,
                  double buyVolume, double sellVolume, int trades) {
  public static final Bar NONE;                     // known, and nothing traded; all zero
  public static Bar of(Trade trade);
  public Bar then(Bar later);                       // the two joined
}
```

- [ ] **Step 1: Write the failing tests**

```java
// InstrumentTest
@Test void acceptsNonAsciiSymbols()                 // "币安人生USDT"
@Test void rejectsTextPostgresCannotStore()         // "A\0B", "\ud800", "" → IllegalArgumentException

// BarTest
@Test void aBuyCountsAsBuyVolume()                  // price 2, quantity 3, BUY → buyVolume 6, sellVolume 0
@Test void joiningKeepsFirstOpenAndLastClose()      // highest high, lowest low, volumes and trades added
@Test void joiningWithNoneChangesNothing()          // on either side
```

- [ ] **Step 2: Run them.** `./gradlew :core:test` Expected: compilation fails.
- [ ] **Step 3: Implement.** `Instrument` checks all four fields in its compact constructor. A lone surrogate counts as invalid.
- [ ] **Step 4: Run them again.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add market types and exchange adapter contract"`

---

### Task 2: One-second bars

**Files:**
- Create: `SecondBars.java`, `ClosedSecond.java`, `BarSink.java`
- Test: `core/src/test/java/com/itwillf/core/market/SecondBarsTest.java`

**Interfaces:**
- Consumes: Task 1.
- Produces:

```java
/** A pair in neither map nor set had no trades, and that is certain. */
public record ClosedSecond(String exchange, int connection, long startMs,
    Set<Instrument> pairs, Map<Instrument, Bar> traded, Set<Instrument> unknown) {}

public interface BarSink {
  void closed(ClosedSecond second);                 // in order for each connection
  void unknown(Instrument pair, long startMs);      // a second already delivered was incomplete
}

/** One exchange. Not thread-safe. */
public final class SecondBars {
  public SecondBars(String exchange, BarSink sink);
  public void covered(int connection, Set<Instrument> pairs, long fromMs);
  public void dropped(int connection, Set<String> symbols);
  public void trade(int connection, Trade trade, long receivedMs);
  public void alive(int connection, long receivedMs);
  public void gap(int connection, Gap gap);
  public void advance(long nowMs);                  // call a few times a second
  public OptionalLong delayMs(int connection);      // feed delay
  public long lateTrades();                         // since start
}
```

**How a second closes.** This is the core of the step, so it is fixed here:

1. Second `S` of a connection closes when a trade or `alive` **received from that connection** has `receivedMs ≥ end of S + 500 + delay`. TCP keeps order, so such a message proves that everything before it arrived. A silent connection closes nothing until it speaks or a gap is reported.
2. Only while no pair on the connection is covered does `advance` close seconds, 500 ms after they end, with every pair unknown.
3. `delay` is the median of `receivedMs − timeMs` over the trades received in the past 10 s, not below 0. With no trades in that time the last value stays. Keep counts in 50 ms buckets rather than sorting.
4. While `delay` is over 10 s, all pairs of the connection are unknown in the seconds that close.
5. A pair is unknown in every second that a gap touches, and in every second not wholly after its `fromMs`.
6. A trade for a closed second is late. Once a pair's late volume in a second passes 1% of its total volume there, late trades included, call `unknown` once. Late trades never change a delivered bar.
7. A trade more than 10 s ahead of `receivedMs` is not counted, and its pair is unknown in the second that contains `receivedMs`.

- [ ] **Step 1: Write the failing tests** with a sink that records calls

```java
@Test void tradesBecomeABarOfTheirOwnSecond()       // by timeMs, not receivedMs
@Test void aQuietPairIsKnownToBeQuiet()             // in pairs, not in traded or unknown
@Test void aSecondStaysOpenForHalfASecondPlusDelay()
    // delay 200: alive at end + 699 closes nothing, at end + 700 closes it
@Test void aSteadyDelayLosesNothing()               // every trade 4 s late for 60 s → no unknown, all volume there
@Test void aSilentConnectionNeverClosesAsQuiet() {
    // last message at 10:00:05.200, advance(10:00:50), gap(from 10:00:05.200, OPEN), advance(10:00:50.500)
    // → before the gap: 10:00:05 and later not delivered
    // → after advance: 10:00:05 to 10:00:49 delivered with every pair unknown
}
@Test void aGapOnOnePairLeavesTheOthersKnown()
@Test void aGapOverDeliveredSecondsCorrectsThem()   // sink.unknown for each of them
@Test void coverageStartsWithTheNextFullSecond()    // fromMs 10:00:00.300 → 10:00:00 unknown, 10:00:01 known
@Test void smallLateVolumeIsIgnored()               // 0.9% late → no unknown
@Test void largeLateVolumeMakesTheBarUnknown()      // 1.1% late, in two trades → unknown, once
@Test void aDelayOverTenSecondsIsAGapUntilItRecovers()
@Test void aDroppedPairIsNoLongerDelivered()
@Test void connectionsCloseIndependently()
@Test void aTradeFromTheFarFutureIsRejected()
```

- [ ] **Step 2: Run them.** `./gradlew :core:test --tests '*SecondBarsTest'` Expected: compilation fails.
- [ ] **Step 3: Implement.** Share one immutable `pairs` set between seconds until it changes.
- [ ] **Step 4: Run them again.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Fold trades into one-second bars"`

---

### Task 3: Minute and hour blocks

**Files:**
- Create: `BarChunk.java`, `BarRecorder.java`
- Test: `core/src/test/java/com/itwillf/core/market/BarChunkTest.java`, `BarRecorderTest.java`

**Interfaces:**
- Consumes: `ClosedSecond`, `BarSink`, `Bar`, `Instrument`.
- Produces:

```java
/** Immutable. 6 bars of 10 s from the start of a minute, or 60 bars of 60 s from the start of an hour. */
public final class BarChunk {
  public BarChunk(String exchange, int barSeconds, long startMs, Map<Instrument, Bar[]> bars);
  public String exchange();  public int barSeconds();  public long startMs();
  public Set<Instrument> pairs();
  public Bar bar(Instrument pair, int index);       // null = unknown, Bar.NONE = no trades
  public BarChunk merge(BarChunk other);            // same exchange, barSeconds and start
  public static BarChunk hour(long hourStartMs, List<BarChunk> minutes);
}

/** One exchange. Not thread-safe. */
public final class BarRecorder implements BarSink {
  public BarRecorder(String exchange, Consumer<BarChunk> done);
  public void flush();                              // hands over unfinished minutes, on shutdown
}
```

  In `merge`, a known bar beats an unknown one. If both are known, the one with more trades wins. So the order of writes does not matter, and two scanners that overlap in a deploy fill each other's holes.

- [ ] **Step 1: Write the failing tests**

```java
// BarChunkTest
@Test void mergeFillsUnknownBarsFromEitherSide()
@Test void mergeGivesTheSameResultInAnyOrder()
@Test void mergeKeepsPairsFoundOnOneSideOnly()
@Test void anHourJoinsSixBarsIntoOneMinute()
@Test void aMinuteWithAnUnknownBarIsUnknown()
@Test void aMissingMinuteIsUnknownForEveryPair()

// BarRecorderTest
@Test void tenSecondsBecomeOneBar()
@Test void oneUnknownSecondMakesTheTenSecondBarUnknown()
@Test void aQuietMinuteIsStoredAsQuietNotUnknown()
@Test void waitsHalfAMinuteForCorrections()
    // minute 10:00 is handed over once every connection has closed 10:01:29;
    // unknown() before that is included, after that ignored
@Test void waitsForTheSlowestConnection()
@Test void aConnectionWhosePairsWereAllDroppedDoesNotHoldBackTheMinute()
@Test void aPairAddedMidMinuteIsUnknownBeforeThat()
@Test void flushHandsOverThePartWeHave()            // missing seconds unknown, not quiet
```

- [ ] **Step 2: Run them.** `./gradlew :core:test` Expected: compilation fails.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run them again.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Record bars in minute and hour blocks"`

---

### Task 4: Storing history and cleaning up

**Files:**
- Create: `V2__bars.sql`, `BarChunkCodec.java`, `BarStore.java`, `Cleanup.java` in `store`
- Modify: `Migrations.java`, `Database.java`
- Test: `BarChunkCodecTest.java`, `BarStoreTest.java`, `CleanupTest.java`, `MigrationsTest.java` in `store/src/test/java/com/itwillf/store/`

**Interfaces:**
- Consumes: `BarChunk`, `EventStore.inTransaction`, `TestDatabase`, `EventSamples`.
- Produces:

```java
final class BarChunkCodec {                         // package-private
  static byte[] encode(BarChunk chunk);
  static BarChunk decode(String exchange, int barSeconds, long startMs, byte[] body);
}
public final class BarStore {
  public BarStore(DataSource dataSource);
  public void put(BarChunk chunk);                  // merges with a stored block
  public List<BarChunk> read(String exchange, int barSeconds, Instant from, Instant to);  // by start, to excluded
  public void rollUp(String exchange, Instant now); // 10 s blocks → hour blocks
}
public final class Cleanup {
  public record Result(int events, int revisions, int bars) {}
  public Cleanup(DataSource dataSource);
  public Result run(Instant now);
}
// Migrations gains: public static void run(String url)
```

- [ ] **Step 1: Write the failing tests**

```java
// BarChunkCodecTest
@Test void roundTrips()                             // unknown, NONE and traded bars, a non-ASCII symbol,
                                                    // a symbol that is not base + quote
@Test void keepsSixDigitsOfSmallAndLargePrices()    // 0.00000123, 97123.45: relative error < 1e-6
@Test void rejectsAnUnknownFormatVersion()          // first byte changed → IllegalArgumentException

// BarStoreTest
@Test void readsBackWhatWasWritten()
@Test void writingTwiceIsHarmless()
@Test void aSecondWriteFillsHoles()                 // put(first half), put(second half) → both known
@Test void twoWritersAtOnceLoseNothing()            // same block from two threads, different halves
@Test void rollUpWritesFinishedHoursOnly()          // at 11:04 hour 10 is missing, at 11:05 it is there
@Test void rollUpCatchesUpAfterAnOutage()           // 2 days without a roll-up → every hour there
@Test void rollUpTakesInAMinuteThatArrivedLate()    // hour 10 rolled up at 11:05, minute 10:30 put at 11:50,
                                                    // rollUp at 12:05 → hour 10 has it

// CleanupTest
@Test void keepsWhatIsWithinItsTime()
    // deleted: event updated 366 days ago, event_revision 31 days, 10 s bars 73 h, 1 min bars 31 days
    // kept: 364 days, 29 days, 71 h, 29 days
@Test void deletesOnlyEnoughBarsWhenTooLarge()      // package-private limit of 1 MB, 3 MB of random blocks
    // → the oldest go, about 1 MB stays, and a second run deletes nothing
@Test void neverDeletesEventsForSpace()

// MigrationsTest
@Test void waitsForADatabaseThatIsWakingUp()        // cutOff, run(url) on a thread, restore after 3 s → succeeds
@Test void allowsASlowMigration()                   // the pool it opens has socketTimeout 600
```

- [ ] **Step 2: Run them.** `./gradlew :store:test` Expected: compilation fails.

- [ ] **Step 3: Write the schema**

```sql
create table bar_chunk (
  exchange    text not null,
  bar_seconds int not null check (bar_seconds in (10, 60)),
  start_at    timestamptz not null,
  body        bytea not null,              -- compressed, see BarChunkCodec
  primary key (exchange, bar_seconds, start_at)
);
alter table bar_chunk alter column body set storage external;
```

- [ ] **Step 4: Implement the codec.** One version byte, then a `Deflater` stream: the pairs (base, quote, and the symbol only where it is not base + quote), then column by column for all pairs: the state of each bar (unknown, none, traded), then for traded bars open, high, low, close, buy volume and sell volume as `float`, and trades as a variable-length integer. Columns of similar numbers compress better than rows.

- [ ] **Step 5: Implement `put`.** In one transaction: `insert … on conflict do nothing`. If no row was inserted, `select … for update`, merge, and update.

- [ ] **Step 6: Implement `rollUp`.** An hour is finished 5 minutes after it ends. Roll up the last 2 finished hours each time, plus every finished hour of the past 3 days that has 10 s blocks and no hour block. Write with `put`.

- [ ] **Step 7: Implement `Cleanup`.** For space, compare 3.5 GB with `sum(pg_column_size(body))` of `bar_chunk` plus `pg_total_relation_size` of the other tables, and delete the oldest bars by `start_at` until that sum fits. Do not compare with `pg_database_size`: it does not go down after a delete, only the free space inside the files is reused.

- [ ] **Step 8: Implement `Migrations.run(String url)`.** Its own pool of 2 with a `socketTimeout` of 600 s. While the database refuses connections, retry for up to 2 minutes: a paused Developer cluster [needs 15 to 25 seconds to wake](https://docs.fly.io/postgres/developer-plan). `run(DataSource)` stays.

- [ ] **Step 9: Run them again.** Expected: PASS.
- [ ] **Step 10: Commit.** `git commit -m "Store price history and clean up old rows"`

---

### Task 5: Binance pair list and messages

**Files:**
- Create: `BinanceSettings`, `BinanceRest`, `BinanceMessages`, `PairSlots` in `adapters/.../binance/`
- Modify: `adapters/build.gradle.kts` (`implementation("tools.jackson.core:jackson-core")`)
- Test: `BinanceRestTest`, `BinanceMessagesTest`, `PairSlotsTest`; `adapters/src/test/resources/binance/exchangeInfo.json`

**Interfaces:**
- Produces:

```java
public record BinanceSettings(URI rest, URI stream, int pairsPerConnection, Duration refresh,
    Duration rotateAfter, Duration overlap, Duration silence, Duration quiet, Duration answer,
    Duration backoffMin, Duration backoffMax, Duration messageInterval) {
  public static BinanceSettings defaults(URI rest, URI stream);
  // 400 pairs, 60 s, 23 h, 5 s, 45 s, 5 s, 10 s, 1 s, 60 s, 300 ms
}
final class BinanceRest {
  List<Instrument> instruments() throws IOException, InterruptedException;
}
final class RateLimitedException extends IOException { Duration retryAfter(); }

sealed interface BinanceMessage {
  record AggTrade(Trade trade) implements BinanceMessage {}
  record Reply(long id, boolean ok) implements BinanceMessage {}
  record ServerShutdown() implements BinanceMessage {}
  record Other() implements BinanceMessage {}
}
final class BinanceMessages { static BinanceMessage parse(String text) throws IOException; }

/** Which pairs belong to which connection. Existing pairs never move. */
final class PairSlots {
  record Change(int connection, Set<Instrument> added, Set<Instrument> removed) {}
  PairSlots(int pairsPerConnection);
  List<Change> update(Collection<Instrument> listed);
}
```

- [ ] **Step 1: Write the failing tests**

```java
// BinanceRestTest, against the JDK's com.sun.net.httpserver.HttpServer
@Test void asksForTradingPairsOnly()
    // GET /api/v3/exchangeInfo?symbolStatus=TRADING&showPermissionSets=false
@Test void readsPairs()                             // from exchangeInfo.json: ETHBTC, a non-ASCII pair,
                                                    // USDCUSDT and a leveraged token are all there
@Test void leavesOutPairsWithoutSpotTrading()       // isSpotTradingAllowed false, or status not TRADING
@Test void skipsAPairWithAnImpossibleName()         // symbol "A\u0000B" → the others are returned
@Test void reportsHowLongToWait()                   // 429 and 418 with Retry-After: 30 → 30 s; without it → 60 s

// BinanceMessagesTest
@Test void readsATrade() {
    // {"stream":"bnbbtc@aggTrade","data":{"e":"aggTrade","E":1672515782140,"s":"BNBBTC","a":12345,"p":"0.001",
    //  "q":"100","f":100,"l":105,"T":1672515782136,"m":true,"M":true}}
    // → Trade("binance", "BNBBTC", 0.001, 100, SELL, 1672515782136, 12345)
}
@Test void theBuyerTookWhenTheMakerSold()           // "m":false → BUY
@Test void readsReplies()                           // {"result":null,"id":3} → ok; {"code":2,"msg":"…","id":3}
                                                    // and {"error":{"code":2,"msg":"…"},"id":3} → not ok
@Test void readsServerShutdown()                    // with and without the "stream" wrapper
@Test void ignoresNewFieldsAndEventTypes()

// PairSlotsTest
@Test void spreadsPairsEvenly()                     // 1,000 pairs → 3 connections of 333 or 334, neighbours apart
@Test void aNewPairJoinsTheEmptiestConnection()
@Test void opensAConnectionWhenAllAreFull()
@Test void nothingChangedMeansNoChanges()
```

- [ ] **Step 2: Run them.** `./gradlew :adapters:test` Expected: compilation fails.
- [ ] **Step 3: Implement.** Use the streaming `JsonParser` for both; the pair list is several megabytes every minute, so read it from the response stream without building a tree. Neighbours in Binance's list are spread over connections so that each one carries some busy pairs.
- [ ] **Step 4: Run them again.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Read Binance pairs and trade messages"`

---

### Task 6: The Binance connection

**Files:**
- Create: `BinanceSocket`, `BinanceSlot`, `BinanceAdapter` in `adapters/.../binance/`
- Create: `FakeExchange`, `ExchangeAdapterContract`, `FakeBinance` in `adapters/src/testFixtures/java/com/itwillf/adapters/testing/`
- Modify: `adapters/build.gradle.kts` (`java-test-fixtures`; `testFixturesImplementation` of the BOM and `org.eclipse.jetty.websocket:jetty-websocket-jetty-server`; `testFixturesApi` of JUnit)
- Test: `BinanceContractTest.java`, `BinanceAdapterTest.java`

**Interfaces:**
- Consumes: Tasks 1 and 5.
- Produces: `BinanceAdapter(BinanceSettings settings) implements ExchangeAdapter`, `exchange()` = `"binance"`, and for tests:

```java
/** A local server that behaves like an exchange. Step 4 writes one for Bybit. */
public interface FakeExchange extends AutoCloseable {
  ExchangeAdapter adapter();                        // set to this server, with short timings
  void list(Instrument... pairs);
  void awaitSubscribed(String symbol);
  void trade(String symbol, double price, double quantity, Side takerSide, long id);
  void repeatLast(String symbol);
  void cutConnections();                            // no close frame
  void goSilent();                                  // sockets stay open, nothing more is sent
}
public abstract class ExchangeAdapterContract { protected abstract FakeExchange exchange(); }
```

**Reconnect and rotation.** `BinanceSlot` is what the rest of the code calls a connection; the WebSocket under it is replaced from time to time.

1. Connect to `/stream`, then send `SUBSCRIBE` with up to 100 streams a message, one message per 300 ms. That leaves room for pongs within 5 messages a second. `java.net.http.WebSocket` answers pings by itself.
2. A pair is covered from the moment its batch is acknowledged. A refused batch is logged and tried again at the next pair list refresh.
3. When the socket fails, or nothing arrives for 45 s (Binance pings every 20 s): report `Gap(all pairs, time of the last message, OPEN)` and `up = false` at once. Reconnect after 1 s, doubling to 60 s, each with ±50% jitter. The delay resets only after a connection has lasted 60 s. Because the JDK can lose the end of a connection that breaks off, an open socket on which nothing has come for 5 s is sent a ping, and counts as failed if nothing comes in the 10 s after it.
4. After 23 h (minus up to 30 min, different per slot), or on `serverShutdown`: open a second socket and subscribe it, while the first still delivers. **Hold back** the second socket's trades. 5 s after its last acknowledgement, close the first socket and replay the held trades, then deliver directly. Replay skips ids already seen. If the first socket dies early, switch as soon as the second is subscribed. Delivering from both at once would report false gaps, because either socket can be ahead of the other.
5. Per pair, an id not above the last one is a duplicate and is dropped. A jump of more than 1 is a `Gap` for that pair, from the last trade's time to this one's. After an open gap the first id starts a new count.

- [ ] **Step 1: Write the contract tests**, in `ExchangeAdapterContract`

```java
@Test void deliversTradesWithSideAndTime()
@Test void coversAPairBeforeItsFirstTrade()
@Test void handlesNonAsciiSymbols()                 // "币安人生USDT"
@Test void dropsDuplicates()
@Test void aLostConnectionIsAnOpenGapAndThenCoveredAgain()   // up false, gap, covered, up true
@Test void aSilentConnectionIsTreatedAsLost()
@Test void picksUpANewListingWithoutReconnecting()
@Test void stopsWatchingADelistedPair()
@Test void closeStopsEverything()                   // no calls after close() returns, no threads left
```

- [ ] **Step 2: Write the Binance tests**

```java
@Test void aMissingIdIsAGapForThatPairOnly()        // ids 5, 6, 9
@Test void aJumpAcrossAReconnectIsNotASecondGap()
@Test void rotationLosesAndRepeatsNothing()
    // rotateAfter 1 s, overlap 200 ms, a trade every 5 ms with the second socket 50 ms behind or ahead
    // → every id once, in order, no gap
@Test void serverShutdownStartsARotation()
@Test void rotationSurvivesTheOldSocketDyingFirst()
@Test void staysUnderTheMessageLimit()              // 1,024 pairs: the fake counts messages, pongs included, ≤ 5 in any second
@Test void backsOffWhileTheServerRefuses()          // attempts spread out; none in the first half of the shortest delay
@Test void keepsItsPairsWhenTheListFails()          // 500, then 429 with Retry-After, then an empty list
@Test void waitsAsLongAsTheRateLimitSays()
@Test void retriesWhenTheFirstPairListFails()
@Test void aRefusedBatchDoesNotStopTheOthers()
```

- [ ] **Step 3: Run them.** `./gradlew :adapters:test` Expected: compilation fails.
- [ ] **Step 4: Implement.** One daemon scheduler thread per adapter for timers. `sendText` may not overlap, so chain the futures. A message may arrive in several `onText` parts.
- [ ] **Step 5: Run them again, 5 times**, because they depend on time. `for i in 1 2 3 4 5; do ./gradlew :adapters:cleanTest :adapters:test || break; done` Expected: PASS each time.
- [ ] **Step 6: Commit.** `git commit -m "Stream every Binance trade"`

---

### Task 7: Collecting in the scanner

**Files:**
- Create: the `collect/` classes in `scanner`
- Modify: `ScannerApplication.java`, `scanner/src/main/resources/application.yml`, `scanner/build.gradle.kts` (`store`, and in tests both modules' fixtures), `deploy/fly.scanner.toml`, `README.md`
- Test: `MarketLoopTest`, `HistoryWriterTest`, `CollectorTest`, `MigrateCommandTest`, `ScannerApplicationTest` in `scanner/src/test/java/com/itwillf/scanner/`

**Interfaces:**
- Consumes: everything above.
- Produces:

```java
/** Settings: itwillf.database-url (DATABASE_URL), itwillf.binance.rest-url, itwillf.binance.stream-url. */
record CollectorProperties(String databaseUrl, Binance binance) {}

/** A bounded queue, and the one thread that owns SecondBars and BarRecorder. */
final class MarketLoop implements MarketListener, AutoCloseable {
  MarketLoop(String exchange, int queueSize, Consumer<BarChunk> done, Clock clock);
  void start();
  void close();                                     // handles what is queued, then flushes the recorder
}
/** Writes on its own thread and retries. Keeps up to 60 blocks, then drops the oldest. */
final class HistoryWriter implements AutoCloseable {
  HistoryWriter(BarStore store, Duration retryDelay);
  void add(BarChunk chunk);                         // never blocks
  void close();                                     // up to 3 s for what is left
}
```

- [ ] **Step 1: Write the failing tests**

```java
// MarketLoopTest
@Test void aFullQueueIsAGapNotASilentLoss() {
    // queueSize 10, the loop held up, 50 trades offered
    // → every pair of that connection is unknown from the first lost trade until trades fit again
}
@Test void coverageAndGapsAreNeverDropped()         // full queue: onGap waits and arrives
@Test void anErrorInOneMessageDoesNotStopTheLoop()

// HistoryWriterTest
@Test void catchesUpAfterADatabaseOutage()          // cutOff, 3 blocks, restore → all 3 stored
@Test void aLongOutageKeepsTheNewestHour()          // 61 blocks → the oldest is gone, and logged

// CollectorTest, FakeBinance and TestDatabase
@Test void tradesEndUpInTheDatabase()               // trades → close the app → BarStore.read has the bars
@Test void aRestartFillsTheRestOfTheMinute()        // two runs in one minute → one block with both parts

// MigrateCommandTest
@Test void migratesAndExitsWithoutStartingTheApp()  // empty database → bar_chunk exists, no web server
@Test void withoutADatabaseThereIsNothingToDo()     // exit code 0, says so
@Test void aFailedMigrationFailsTheDeploy()         // exit code not 0, message without the password

// ScannerApplicationTest
@Test void startsHealthyWithoutADatabase()          // no collector beans, /actuator/health is UP
@Test void isHealthyWhileBinanceIsDown()
```

- [ ] **Step 2: Run them.** `./gradlew :scanner:test` Expected: compilation fails.

- [ ] **Step 3: Implement the loop.** An `ArrayBlockingQueue` of 100,000. Trades and `onAlive` use `offer`, everything else `put`. After a failed `offer`, remember the time per connection; the loop turns it into a `Gap` for all its pairs, ending when an `offer` works again. Call `SecondBars.advance` every 200 ms.

- [ ] **Step 4: Implement the rest.** The collector beans exist only when `itwillf.database-url` is not blank; log one line that says which it is. Default addresses: `https://api.binance.com` and `wss://stream.binance.com:443`. `Housekeeping` runs `rollUp` every 10 minutes and `Cleanup` every hour, on one thread, and a failure is logged and tried again next time. Shut down in this order: adapter, loop, writer, pool. `MinuteReport` logs one line a minute with these fields: `pairs`, `trades`, `tradesPerSecondPeak`, `delayMs` (worst connection), `late`, `gaps`, `lost`, `queueMax`, `cpuMs` (process CPU time used in the minute), `heapMb`, `blockBytes`, `blocksWaiting`.

- [ ] **Step 5: Implement `migrate`.** `ScannerApplication.main` runs `Migrations.run(url)` and exits when the first argument is `migrate`, before Spring starts. In `deploy/fly.scanner.toml`:

```toml
[deploy]
  # Runs on a temporary machine before anything is replaced. If it fails, the deploy stops.
  release_command = "migrate"
  release_command_timeout = "10m"
  strategy = "bluegreen"
```

  Fly replaces the image's `CMD` and keeps its `ENTRYPOINT`, so `migrate` arrives as an argument. `deploy.yml` needs no change: checks run first, then this, then the scanner.

- [ ] **Step 6: Run them again.** Expected: PASS.

- [ ] **Step 7: Update the README**: what the scanner collects, `DATABASE_URL`, the `migrate` command, `scanner` → `store` in the dependency line, and that Binance refuses US addresses.

- [ ] **Step 8: Check the image.** `docker build -f deploy/scanner.Dockerfile -t itwillf-scanner .` Run it with no variables: healthy, collecting nothing. Run it with `migrate` and no variables: exit code 0.

- [ ] **Step 9: Commit.** `git commit -m "Collect Binance trades into price history"`

---

### Task 8: First load test and machine size

**Files:**
- Create: `scanner/src/test/java/com/itwillf/scanner/load/LoadSource.java`, `docs/load-tests/2026-12-step-2.md`
- Modify: `scanner/build.gradle.kts` (task `loadSource`), `deploy/scanner.Dockerfile`, `deploy/fly.scanner.toml`

**Interfaces:**
- Consumes: `FakeBinance`, the scanner image, the `MinuteReport` line.
- Produces: `./gradlew :scanner:loadSource --args='--pairs=3000 --rate=5000 --burst=20000 --minutes=15'`. It lists the pairs with full-size `exchangeInfo` entries (about 1.5 KB each) and sends trades spread unevenly, with 10% of the pairs getting 80% of them. In minute 10 it sends at the burst rate. At the end it prints the trades sent.

- [ ] **Step 1: Write `LoadSource`.** It runs in its own process, so its work is not counted as the scanner's.

- [ ] **Step 2: Run the scanner image as Fly would throttle it.** Two shared CPUs may steadily use 10 ms in every 80 ms:

```bash
docker network create load
docker run -d --name load-db --network load --memory 256m -e POSTGRES_PASSWORD=load postgres:17-alpine
docker run -d --name load-scanner --network load --memory 2g --cpu-period 80000 --cpu-quota 10000 \
  --add-host host.docker.internal:host-gateway \
  -e DATABASE_URL=postgresql://postgres:load@load-db/postgres \
  -e ITWILLF_BINANCE_RESTURL=http://host.docker.internal:9000 \
  -e ITWILLF_BINANCE_STREAMURL=ws://host.docker.internal:9000 itwillf-scanner
```

  Run `migrate` with the same variables first. This is stricter than Fly, which also allows bursts, but the processor is a different one, so the result is an estimate. Start-up alone may be slow under this limit; begin counting once all pairs are covered.

- [ ] **Step 3: Judge it.** It passes when, outside the burst minute:
  - `lost` and `gaps` are 0, and the trades counted equal the trades sent;
  - `cpuMs` is at most 7,500 a minute, which is all that two shared CPUs may use steadily. Above 4,500, write down that little is left for detection in step 3;
  - `blockBytes` means at most 250 MB a day of 10 s and 1 min blocks together.

  In the burst minute nothing may be lost either, in a second run with `--cpu-quota 160000` (two whole CPUs), because a burst is what Fly's saved-up CPU time is for.

- [ ] **Step 4: If it fails on CPU,** profile with Java Flight Recorder and make the code cheaper first, as spec section 3 says. A dedicated CPU needs the maintainer's yes.

- [ ] **Step 5: Set the machine.** `-XX:MaxRAMPercentage=60` in the Dockerfile. In `fly.scanner.toml`, `shared-cpu-2x` with 2 GB, the size the spec budgets at about $15 a month, or the present `shared-cpu-1x` with 1 GB if the test also passes with `--cpu-quota 5000 --memory 1g`.

- [ ] **Step 6: Write the results** in `docs/load-tests/2026-12-step-2.md`: settings, the minute lines, the verdict, and bytes per day.

- [ ] **Step 7: Run everything.** `./gradlew build` Expected: `BUILD SUCCESSFUL`. CI does not run the load test.

- [ ] **Step 8: Commit.** `git commit -m "Load test the bars and set the scanner's size"`

---

## After it is merged

1. The Deploy workflow runs the migration and then the scanner, which starts collecting. If the database is attached only after the merge, re-run the workflow's last run, because attaching restarts the app without migrating.
2. `flyctl logs -a itwillf-scanner` shows one report a minute. Expect all pairs covered, and no gaps or lost trades.
3. After a day, compare `cpuMs`, `trades` and `blockBytes` with the load test. Step 3 is planned from these real numbers.

## Decisions made in this plan

The spec leaves these open, or this plan differs from it. Change any of them before work starts:

- **Bars are stored in the quote currency, not in USD** (spec section 6.3 says USD). Every block holds all pairs, including those that give the USD rate, such as USDT/TRY. So step 3 can work out the USD value of any stored bar, with the same code for live data and replay, and a later fix to the conversion also fixes history.
- **A second closes only on proof that the connection is alive.** The spec closes it after 500 ms plus the delay. Without this rule, a connection that died silently would look like a quiet market for up to 45 s.
- **One-minute bars are built from the stored 10-second bars**, not in memory, so a restart in the middle of an hour loses nothing.
- **A pair whose trade ids jump gets a gap; the missing trades are not fetched.** This should be rare on one TCP connection. The minute report shows whether it is.
- **Two scanners may write history at once during a deploy.** Blocks are merged, so this is harmless. The publisher lock comes in step 5.
- **The first load test runs in Docker with Fly's CPU limit**, not on Fly. It costs nothing, and real traffic on the real machine follows right after the merge.
- **The web app still deploys independently of the scanner.** It does not use the database until step 3.
