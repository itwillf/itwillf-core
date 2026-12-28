# v1 Step 3: Detection, Events and the Public Page Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The scanner finds unusual price and volume moves on every Binance spot pair, keeps one event per coin up to date while it develops, and the page at itwillf.com shows them live to anyone.

**Architecture:** All detection lives in `core` as one class, `MarketWatch`, driven only by closed seconds and history blocks. It runs on the scanner's existing market thread, in replay and in tests, unchanged. A new thread publishes what it reports through `store`. The settings are chosen before launch by replaying two weeks of Binance's public one-second archive through the same code.

**Tech Stack:** As before: Java 21, Spring Boot 4.2.1, Jackson 3, PostgreSQL 17, Flyway, Testcontainers 2, React 19, Vite 8, Vitest 5, Playwright. No new library.

**Spec:** [intent/spec.md](../../../intent/spec.md), build step 3 of section 13. Mainly sections 5.2, 7, 8.2, 10 and 12.

## Where this sits in v1

Steps 1 and 2 are merged and collecting: 1,389 pairs, about 70 trades a second, 1.1 s of CPU a minute. This plan covers the step 3 rows of both earlier plans. It leaves these debts:

| Step | Must also include |
| --- | --- |
| 4 | joining coins across exchanges (`coin_link`), merged events, the strength bonus for a second exchange, forced joins, splits and renames in `coins.yml` |
| 5 | the publisher lock, held on the connection that publishes, because this step uses all 3 of the scanner's connections; warm-up before the old scanner stops; each app deploying only when its own code changed; removing `Takeover` (Task 8) |
| 6 | review of the settings after 3 and 14 public days, with the `replay` command (Task 9) |

**Needed from the maintainer before this is merged, not before it is built:**

1. The production database attached to `itwillf-web` as well, which sets its `DATABASE_URL`. Without it the web app does not start. Fly does not roll back a rolling deploy that fails, so the only machine, and with it the page, could stay down. The deploy therefore checks for the secret first, and fails before it touches the web app.
2. A second web machine: `fly scale count 2 -a itwillf-web`. Only one was running on 2026-12-28, so every deploy would interrupt the public page. The organization's limit of 3 machines has to go up for it.

## Decisions

Section 7 of the spec leaves the statistics to the builder. These are the choices, with their reasons.

- **Settings come from Binance's public archive.** The spec asks for 30 days of one-minute candles, which say nothing about 10 s and 30 s windows. Binance publishes [one-second candles](https://github.com/binance/binance-public-data/) for every pair, with buyer volume, about 770 MB a day. The build replays 14 days of them. The archive is readable at `https://s3-ap-northeast-1.amazonaws.com/data.binance.vision`. The data is not committed.
- **Production backfills 24 hours, not 30 days.** Normals need 24 hours, and tuning no longer needs the rest. A full 24-hour backfill of 1,389 pairs takes about 2 minutes at half of Binance's limit. A deploy needs almost none, since the history is in the database.
- **Each pair is evaluated when its own connection closes a second**, against the market's latest known second. Waiting for all connections would let one slow connection delay every event.
- **An event survives a restart.** Every merge to `main` restarts the scanner, and without this it would leave "building" events on the public page for ever. What is needed to continue an event is stored beside it.
- **The page becomes one file.** Scripts and styles are built into the HTML, so a page can never ask a machine for a file that only the other version has. This is the "keep the previous build's assets" debt.
- **The `ITWILLF_LIVE` switch goes away** with the placeholder. The live page is the only page.
- **Binance lists more than 100 tokenized stocks** (AAPLB, NVDAB, TSLAB and so on) and leveraged funds on them (TQQQB, SQQQB). They are compared with each other, as the spec says for Bybit's.
- **Dollar stablecoins, fiat currencies and gold tokens are compared with nothing.** They do not follow the crypto market.

## Global Constraints

- Java 21 and Spring Boot. `core` depends on nothing, does no I/O and never reads the clock: time comes in as an argument. `store` has no Spring.
- Dependencies point one way: `scanner` → `adapters` → `core`, `scanner` → `store` → `core`, `web` → `store` → `core`.
- Library versions come from the Spring Boot BOM. Do not pin a version the BOM already pins.
- "Every spot pair the exchange lists as trading is watched. Nothing is excluded."
- "Windows that include unknown seconds are not evaluated." No event may be caused by a gap, a reconnect or a deploy.
- "Do not guess trackers from an `UP` or `DOWN` ending." The same goes for stocks and a `B` ending: ARB and SHIB are coins.
- Symbols and coin names are untrusted text and may be non-ASCII: encode them in URLs.
- No wording that reads as advice. The footer says: "Describes unusual activity. Not financial advice."
- "Test events never appear on the public site." Test event code lives only in test source sets.
- Every number marked **(tune)** is in `application.yml` under `itwillf.detection`, never in code.
- At most 3 database connections per scanner and 3 per web machine.
- "Schema changes must work with both the previous and the new version of each app."
- Detection may add at most 2 s of CPU a minute at 3,000 pairs. The shared machine allows 7.5 s in all.
- With no `DATABASE_URL` the scanner starts, stays healthy and collects nothing, as today.
- CI never calls a real exchange or the archive. Tests need a running Docker daemon.

## Review Focus

1. **The first trade after a gap is far from the last one before it.** The jump must not count as a move, even once the short windows are whole again. (Task 4)
2. **A thinly traded pair that has not moved for hours** has a normal spread of zero, so any price change scores infinitely high. (Task 3)
3. **The scanner restarts while a coin is pumping.** The same event goes on: no second event, no reset start price, no row stuck on "building". (Tasks 5, 7 and 8)
4. **The database is down during a move.** Detection goes on, and the page gets the final state once it is back. (Task 8)
5. **A visitor opens the page while the scanner is still warming up, or before any event exists.** It says it is waiting, not "nothing unusual". (Task 10)

## File Structure

```
core/src/main/resources/coins.yml              trackers, stocks, dollars, fiat, gold
core/src/main/java/com/itwillf/core/
  market/Candles                               past minutes of one pair
  detect/DetectionSettings                     every (tune) number
  detect/CoinTable                             what coins.yml says, and what a pair is compared with
  detect/UsdRates                              dollar value of each quote currency
  detect/PairHistory                           24 h of 10 s and 1 min bars of one pair
  detect/Normal                                what is usual for one pair and window
  detect/PairWindows                           the last 6 min of one pair, second by second
  detect/Market                                median change and spread over the liquid coins
  detect/Detector, Detection, Prices           pairs that move unusually this second
  event/EventBook, TrackedEvent, EventMemory   one event per coin, and its phases
  event/AlertBar                               the bar that rises in busy periods
  event/Wording, Links                         headlines and addresses
  MarketWatch                                  all of the above behind one interface
adapters/.../binance/BinanceRest, WeightBudget
store/.../EventStore, Publisher, V3__event_memory.sql
scanner/.../detect/   DetectionProperties, CoinsFile, WarmUp, EventPublisher, Heartbeat, Takeover
scanner/.../replay/   Replay, ReplayReport
scanner/src/test/.../archive/   ArchiveDownload, ArchiveReplay
ui/                   one page, one file
docs/tuning/2026-12-step-3.md
```

`core.detect` must not use `core.event`. `core.event` uses `Detection`, `Prices` and `DetectionSettings` only.

---

### Task 1: Past candles from Binance

**Files:**
- Create: `core/.../market/Candles.java`, `adapters/.../binance/WeightBudget.java`
- Modify: `ExchangeAdapter`, `BinanceRest`, `BinanceAdapter`, `BinanceSettings`, `FakeBinance`, `FakeExchange`, `ExchangeAdapterContract`
- Test: `WeightBudgetTest`, `BinanceRestTest`, the contract

**Interfaces:**
- Produces:

```java
/** Finished minutes of one pair, by start. A minute that is absent was not traded on the exchange. */
public record Candles(Instrument pair, SortedMap<Long, Bar> minutes) {}

// ExchangeAdapter
/** Blocks. At most 1,000 minutes from fromMs, which starts a minute; toMs is excluded. */
Candles candles(Instrument pair, long fromMs, long toMs) throws IOException, InterruptedException;
/** The start of the first minute the pair ever traded; empty if it never did. */
OptionalLong firstTradedMs(Instrument pair) throws IOException, InterruptedException;

// BinanceSettings gains: int weightPerMinute (default 3_000, half of Binance's limit)
final class WeightBudget {                       // shared by every request of BinanceRest
  WeightBudget(int perMinute, LongSupplier nanoTime);
  void take(int weight) throws InterruptedException;   // waits until the weight is free
  void blockedFor(Duration time);                      // after a 429 or 418
}
```

Binance: `GET /api/v3/klines?symbol=&interval=1m&startTime=&endTime=&limit=1000`, weight 2. Fields by position: 0 start, 1 open, 2 high, 3 low, 4 close, 7 quote volume, 8 trades, 10 taker buy quote volume. Seller volume is 7 minus 10, never below 0. A candle with 0 trades is `Bar.NONE`. `firstTradedMs` asks with `startTime=0&limit=1`. `exchangeInfo` weighs 20.

- [x] **Step 1: Write the failing tests**
  - `BinanceRestTest.readsCandles`: two candles, one without trades, give a `Bar(open, high, low, close, buy, sell, trades)` with exact values and a `Bar.NONE`.
  - `encodesTheSymbol`: a request for `币安人生USDT` arrives at the fake server with that symbol decoded.
  - `rejectsACandleThatMakesNoSense`: a negative price, a NaN or a start off the minute throws `IOException`.
  - `rateLimitStopsEveryRequest`: after a 429 with `Retry-After: 2`, neither a candle nor a pair list request reaches the server within 2 s.
  - `WeightBudgetTest`: with 10 a minute, five takes of 2 pass at once, the sixth waits until the first is a minute old, and `blockedFor` holds up all takes. Uses a fake clock.
  - Contract: `candlesMatchTheTradesOfTheMinute`; `closeBreaksOffACandleRequest`.
- [x] **Step 2: Run them.** `./gradlew :adapters:test --tests '*BinanceRestTest' --tests '*WeightBudgetTest'`. Expected: FAIL, does not compile.
- [x] **Step 3: Implement.** Parse with the streaming parser, like the pair list, and reuse its deadline for a stalled body.
- [x] **Step 4: Run `./gradlew :adapters:test`.** Expected: PASS.
- [x] **Step 5: Commit** `Fetch past candles from Binance within its request limit`

---

### Task 2: Which coin, compared with what, and its price in dollars

**Files:**
- Create: `core/src/main/resources/coins.yml`, `core/.../detect/CoinTable.java`, `UsdRates.java`
- Create: `scanner/.../detect/CoinsFile.java` (reads the YAML with the SnakeYAML that Spring Boot brings)
- Test: `CoinTableTest`, `UsdRatesTest`, `scanner/.../detect/CoinsFileTest`

**Interfaces:**
- Produces:

```java
public record CoinTable(Set<String> dollars, Set<String> standalone, Set<String> stocks,
                        Map<String, Tracker> trackers) {
  public record Tracker(String coin, double leverage) {}
  public sealed interface Reference {              // what a coin is compared with
    record CryptoMarket() implements Reference {}
    record Stocks() implements Reference {}
    record Coin(String coin, double leverage) implements Reference {}
    record Nothing() implements Reference {}       // dollars, standalone, BTC, ETH
  }
  public Reference referenceOf(String base);
}
public final class UsdRates {                      // of one exchange
  public UsdRates(Set<String> dollars);
  /** The pairs to take rates from; call when pairs or their volumes change. */
  public void choose(Map<Instrument, Double> volume24h);
  public void price(Instrument pair, double price, long timeMs);
  /** Dollars for one unit; NaN if unknown or older than 60 s. */
  public double rate(String quote, long nowMs);
  /** True if this pair, such as USDT/TRY, is where its own quote currency's rate comes from. */
  public boolean isInverseSource(Instrument pair);
}
static CoinTable CoinsFile.read();                 // from the class path
```

`coins.yml` has `dollars`, `fiat`, `gold`, `stocks` (lists) and `trackers` (`WBTC: {tracks: BTC}`, `SQQQB: {tracks: QQQB, leverage: -3}`). `standalone` is `fiat` plus `gold`. Fill it from the pairs in Binance's archive of 2026-12-26. Take the stocks from Binance's own bStocks announcements, name by name. Check every tracker against its coin in the archive: 5-minute changes must correlate, or the pair must be too quiet to tell; note which in a comment.

A rate comes from the pair with the most volume among `QUOTE/dollar`; if there is none, from `dollar/QUOTE` as 1 ÷ price. A dollar as quote is always 1. A dollar as base is priced by its own pair.

- [x] **Step 1: Write the failing tests**
  - `CoinTableTest`: WBTC → `Coin(BTC, 1)`; SQQQB → `Coin(QQQB, -3)`; AAPLB → `Stocks`; USDC, EUR, PAXG, BTC and ETH → `Nothing`; JUP, ARB, SHIB and an unknown name → `CryptoMarket`.
  - `UsdRatesTest`: XYZ/BTC uses BTC/USDT; TRY comes from 1 ÷ USDT/TRY, for which `isInverseSource` is true and for USDC/TRY false; a rate 61 s old is NaN; a quote with no source is NaN; USDC/USDT at 0.97 leaves USDC as a quote at 1.
  - `CoinsFileTest`: the real file loads; no name is in two lists; every tracker's coin exists and is not itself a tracker; a misspelled key fails with its name.
- [x] **Step 2: Run them.** `./gradlew :core:test :scanner:test --tests '*Coin*' --tests '*UsdRates*'`. Expected: FAIL.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run them again.** Expected: PASS.
- [x] **Step 5: Commit** `Say what each coin is compared with and what it costs in dollars`

---

### Task 3: What is normal

**Files:**
- Create: `core/.../detect/DetectionSettings.java`, `PairHistory.java`, `Normal.java`
- Test: `PairHistoryTest`, `NormalTest`

**Interfaces:**
- Consumes: `BarChunk`, `Bar`
- Produces:

```java
/** @param priceSpread  usual size of a change, as a fraction: 0.004 is 0.4%
 *  @param usualVolume  mean volume of a window, in the quote currency
 *  @param typicalLog   median of ln(volume ÷ usualVolume), floored at ln 0.1
 *  @param volumeSpread spread of the same */
public record Normal(double priceSpread, double usualVolume, double typicalLog, double volumeSpread) {
  /** Shifts from what is typical to the pair's own over its first 24 hours. The usual volume is
   *  always the pair's own, since volumes of different pairs cannot be compared. */
  static Normal blend(Normal typical, Normal own, double ageHours);
}
final class PairHistory {                          // 24 h 15 min; about 80 KB
  void add(BarChunk chunk);                        // 10 s or 60 s; any order; repeats change nothing
  void unknown(long secondMs);
  int knownMinutes(long fromMs, long toMs);
  double volume24h(long nowMs);                    // quote currency
  /** Null if fewer than 60 known windows. */
  Normal normal(int windowSeconds, long nowMs, long firstTradeMs);
}
```

`DetectionSettings` is a record holding, per window (10, 30, 60, 300): minimum move, minimum move for BTC and ETH, price floor, factor; and once: minimum 24-hour volume, window volume, trades and multiple, volume floor, page bar, alert bar, and the busy-period numbers. Starting values, all **(tune)**:

| Window | Move | BTC, ETH | Price floor | Factor |
| --- | --- | --- | --- | --- |
| 10 s | 1% | 0.4% | 0.15% | 0.8 |
| 30 s | 1.5% | 0.6% | 0.25% | 0.9 |
| 60 s | 2% | 0.8% | 0.35% | 1.0 |
| 300 s | 3% | 1.5% | 0.7% | 1.0 |

$250,000 in 24 hours, $25,000 and 10 trades in the window, 5× usual, volume floor 0.6, page bar 6, alert bar 12, 3 alerts in 60 minutes, then 15% each, and always passing at 2×.

**Method.** Samples are back-to-back windows, from 24 h 15 min to 15 min before now; for a pair younger than 24 hours the 15 minutes shrink to the window's length. A window with an unknown part is left out. A change is measured from the last trade before the window, unless something unknown lies between, then from the window's first trade.
- Price spread is the larger of `median(|change|) ÷ 0.6745` and `95th percentile(|change|) ÷ 1.96`. The second keeps a pair that mostly stands still, then hops between bid and ask, from having a spread of zero.
- Volume spread is `1.4826 × median absolute deviation` of ln(volume ÷ usual).
- For 10 s and 30 s with less than 20 of 24 hours in 10-second bars, the price spread is the one-minute spread × √(window ÷ 60), and the volume figures are the one-minute ones, with usual volume × window ÷ 60.

Keep one float for the last price and one for the volume of each 10 s and each minute, and recompute from those. A normal is refreshed every 5 minutes, and every minute under 24 hours of age, spread evenly over the seconds.

- [x] **Step 1: Write the failing tests**
  - `spreadOfARandomWalk`: 24 h of generated 10 s bars with a known standard deviation give that value within 5%, for each window.
  - `aThinPairHasASpread`: 94% of windows without a trade and hops of 1% in the rest give a spread of at least 0.5%.
  - `theLast15MinutesDoNotCount`: a tenfold volume in the last 14 minutes changes nothing; 14 minutes more changes `usualVolume`.
  - `chunksInAnyOrder`: shuffled and repeated chunks give an equal `Normal`.
  - `aGapIsLeftOut`: an unknown hour with a 10% jump across it changes the spread by less than 1%.
  - `shortWindowsFromMinutes`: with only 60 s blocks, the 10 s spread is the minute's × √(1/6).
  - `blend`: at 0 h equals typical, at 12 h is halfway for each number, from 24 h on equals own; `usualVolume` is the own one throughout.
- [x] **Step 2: Run them.** `./gradlew :core:test --tests '*detect*'`. Expected: FAIL.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run them again, and measure** `normal` for all four windows of 3,000 full pairs. Expected: PASS, and under 1.5 s in total on one core, so that every 5 minutes costs 0.3 s a minute. Write the figure in the report.
- [x] **Step 5: Commit** `Work out what is normal for each pair`

---

### Task 4: Detector

**Files:**
- Create: `core/.../detect/PairWindows.java`, `Market.java`, `Detector.java`, `Detection.java`
- Test: `PairWindowsTest`, `DetectorTest`, with a `Trading` helper that generates seconds of trading for many pairs from a fixed random seed

**Interfaces:**
- Consumes: Tasks 2 and 3
- Produces:

```java
/** @param startMs     start of the window that first met the conditions
 *  @param startPrice  dollars, at that start
 *  @param change      in dollars, as a fraction
 *  @param multiple    volume ÷ usual; NaN in a pair's first hour
 *  @param strength    after the window's factor */
public record Detection(Instrument pair, String coin, int windowSeconds, long startMs, long atMs,
    double startPrice, double change, boolean price, boolean volume,
    double priceScore, double volumeScore, double strength, double multiple,
    double buyShare, boolean dollarPair, long listedAtMs /* -1 if not new */) {}

public final class Detector {                      // one exchange; not thread-safe
  public Detector(DetectionSettings settings, CoinTable coins);
  public void history(BarChunk chunk);
  /** These pairs may be evaluated from now on. A new listing comes with its first minute. */
  public void ready(Map<Instrument, OptionalLong> listedAtMs);
  public List<Detection> closed(ClosedSecond second);  // confirmed ones, strongest first
  public void unknown(Instrument pair, long startMs);
  public Prices prices();
}
public interface Prices {                          // dollars; NaN if unknown or without a rate
  double price(Instrument pair);                   // at the end of its last closed second
  double priceAt(Instrument pair, long ms);        // up to 6 min back
  double buyVolume(Instrument pair, long fromMs, long toMs);          // up to 6 min back
  double volume(Instrument pair, long fromMs, long toMs);
  Set<Instrument> pairsOf(String coin);
  /** The largest dollar pair of each liquid coin, by coin; stocks and trackers included. */
  Map<String, Instrument> liquid();
  /** Those of them that make up the crypto median. */
  Set<String> cryptoMarket();
}
```

**Rules**, for each pair and window whenever its second closes:

1. Skip it if the pair is not ready, any second of the window is unknown, its quote has no rate, or the window begins before the pair's first trade.
2. The change is from the last trade before the window, unless a second between that trade and the window is unknown; then from the window's first trade. In a quote other than dollars, multiply by that currency's own change over the window.
3. Check the cheap minimums first: 24-hour volume (since listing for a new one), window volume, trades.
4. Price score = (change − reference) ÷ the largest of the pair's spread, the reference's spread and the floor. A score against the direction of the change is 0. The reference's change is the median of the liquid coins, the median of the liquid stocks, the tracked coin × leverage, or 0. A median of fewer than 5 is 0 with a spread of 0. For a tracker, the minimum move applies to the change and to the difference.
5. Volume score = (x − typical − market's median of the same) ÷ the largest of its spread, the market's spread and the floor, where x = ln(volume ÷ usual), floored at ln 0.1. BTC and ETH take no market term. Never below 0.
6. Strength = (the larger score + half the smaller) × the window's factor. Each pair gives at most one detection a second: its strongest window.
7. A detection counts when its conditions are still met 2 seconds later in the same direction and the pair traded in between. `startMs` stays that of the first second.
8. In a pair's first hour volume alone does not count and `multiple` is NaN. In its first 24 hours its normal is blended with the typical one: the median of each number over the liquid coins, worked out once a minute.

A liquid coin has $250,000 in 24 hours on its largest dollar pair, which speaks for it. Stocks, trackers and coins compared with nothing are not in the crypto median. A detection on an inverse source, such as USDT/TRY, is scored in the quote currency, and its `coin` is `USDT/TRY`.

- [x] **Step 1: Write the failing tests.** The market is 60 liquid coins with ordinary noise.
  - `quietMarketDetectsNothing`: an hour of noise gives no detection.
  - `pumpInEachWindow`: +4% in 10 s, 30 s, 60 s and 5 min on 10× volume is detected with that window, `startPrice` within 0.1%, and `atMs` at most 3 s after the conditions are first met.
  - `volumeWithoutPrice`: 8× volume at a flat price gives `volume` and not `price`.
  - `strayPrint`: one trade 10% off, whether or not anything trades after it, gives nothing.
  - `jumpAcrossAGap`: 3 unknown minutes, then trading 6% higher: nothing, in any window.
  - `wholeMarketFalls`: −8% in 5 min everywhere gives only BTC and ETH.
  - `trackers`: WBTC falling with BTC gives nothing; WBTC −4% while BTC is flat is detected.
  - `stocksOpenTogether`: all stocks +3% gives nothing; one of them +8% gives that one.
  - `newListing`: a pair listed 3 minutes ago that jumps 20% is detected with `listedAtMs` and a NaN multiple; its opening price alone gives nothing; volume alone gives nothing.
  - `belowEachMinimum`: one test per minimum, just under and just over.
  - `otherQuotes`: XYZ/BTC, flat in BTC while BTC gains 3%, moves 3% in dollars; without a BTC rate for 61 s it is not evaluated.
  - `lateCorrection`: a second marked unknown after closing takes its windows out again.
- [x] **Step 2: Run them.** Expected: FAIL.
- [x] **Step 3: Implement.** Keep the past 6 minutes per pair in arrays and running sums; do not allocate per pair and second.
- [x] **Step 4: Run them again, and measure** 60 s of `closed` for 3,000 pairs. Expected: PASS, and under 1.5 s of CPU.
- [x] **Step 5: Commit** `Detect unusual moves against a pair's own normal and the market`

---

### Task 5: Events

**Files:**
- Create: `core/.../event/EventBook.java`, `TrackedEvent.java`, `EventMemory.java`, `AlertBar.java`, `Wording.java`, `Links.java`
- Test: `EventBookTest`, `AlertBarTest`, `WordingTest`, `LinksTest`

**Interfaces:**
- Consumes: `Detection` and `Prices` from Task 4; tests feed their own `Prices`
- Produces:

```java
/** What is needed to go on with an event after a restart, beyond what the page shows. */
public record EventMemory(String leadSymbol, Map<String, Double> startPrices, double peakPrice,
    double peakVolume, long lastExtremeMs, long lastDetectionMs, long interruptedSinceMs,
    Map<String, Double> marketAtStart, double buyVolume, double totalVolume) {}
public record TrackedEvent(Event event, EventMemory memory) {}

public final class EventBook {                     // one exchange
  public EventBook(String exchange, DetectionSettings settings, Supplier<UUID> ids);
  /** Open events, and those that ended within the past hour, whose alerts count for the bar. */
  public void resume(List<TrackedEvent> recent);
  /** Everything that must be published after this second. */
  public List<TrackedEvent> second(long endMs, List<Detection> detections, Prices prices);
}
final class Wording { static String headline(Direction direction, Double buySharePct, String coin); }
final class Links { static String trade(Instrument pair); static String chart(Instrument pair); }
```

**Rules.** The numbers are from sections 7.3 and 7.4 of the spec.

1. A detection at or over the page bar opens an event if its coin has none. The event starts at `startMs` and keeps the dollar price, at that moment, of every pair of the coin.
2. One pair leads the event and gives its price: the strongest detecting one, a liquid dollar pair before any other. If a liquid dollar pair is detected later, the lead passes to it, from its own price at the start. The start does not move.
3. Strength, volume multiple and window are those of the strongest detection so far. The headline changes only with them.
4. The level becomes `ALERT` at the alert bar, only while building or peaking, and never on a pair that is not a dollar pair if the coin has a liquid one. `AlertBar.current(nowMs)` gives the bar in busy periods.
5. Building: a new extreme within 60 s. Peaking: none for 60 s and at least 75% kept. Fading: more than 25% given back, and it stays fading until a new extreme. An event with volume only is fading when its window's volume is below half its peak. One that gains a price move takes that direction and goes by price from then on.
6. Over: no detection on the coin for 5 minutes (`QUIET`).
7. Within 30 minutes of `QUIET`, a detection in the same direction, or of volume for a volume event, reopens it: `endedAt` and `endReason` are cleared, the start stays.
8. A detection the other way changes nothing until the price is past the start price and beyond it by that window's minimum move. Then the event closes with `OPPOSITE_MOVE`, and a new one opens from the old start price, at the moment the price crossed it. This holds for 30 minutes after an event is over as well.
9. While the lead pair is unknown or without a rate, `dataInterrupted` is true and the phase is frozen. After 5 minutes it closes with `DATA_LOST`. A resumed event counts as interrupted until its first known second.
10. A change of phase, level, headline, interruption or end is reported at once. Numbers are reported at most every 2 s per event, and only if they differ as the page shows them.
11. `market` is the median, BTC and ETH change since the start, over the coins that were liquid at the start.
12. `venues` are the pairs that were detected, the lead first, at most 5.

Headlines are the table in section 7.6, with "buyers ≥ 55%" measured since the start. Trade links are `https://www.binance.com/en/trade/{BASE}_{QUOTE}?type=spot`, charts `https://www.tradingview.com/chart/?symbol=BINANCE:{SYMBOL}`, both percent-encoded.

- [x] **Step 1: Write the failing tests**
  - `EventBookTest`: one test for each rule above, named after it, with exact times: 59 s and 60 s without an extreme, 74% and 76% kept, 4:59 and 5:00 quiet, 29 and 31 minutes for a reopening.
  - `collapseOnHighVolumeIsFading`: a pump falling back halfway on record volume stays one event, fading, not an alert if it was not one.
  - `fallThroughTheStart`: +10%, then to −4% of the start: two events, the second −4%, not −14%.
  - `resumedEventGoesOn`: `resume` of what `second` returned, into a new book, gives the same later events as an uninterrupted one.
  - `quietNumbersAreNotRepeated`: an unchanged price for a minute reports nothing.
  - `AlertBarTest`: the 4th alert within 60 minutes needs 1.15×, the 5th 1.15²; twice the bar always passes; after 61 minutes it is normal again.
  - `WordingTest`: every row of the table at 55% and 54.9%. No template contains "buy now", "sell now", "guaranteed", "will rise", "will fall", "signal", "opportunity", "target" or "profit".
  - `LinksTest`: `币安人生`/USDT gives valid ASCII URLs.
- [x] **Step 2: Run them.** Expected: FAIL.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run them again.** Expected: PASS.
- [x] **Step 5: Commit** `Turn detections into one event per coin`

---

### Task 6: MarketWatch and the spec's scenarios

**Files:**
- Create: `core/.../MarketWatch.java`
- Test: `core/src/test/java/com/itwillf/core/ScenarioTest.java`

**Interfaces:**
- Consumes: Tasks 3 to 5
- Produces:

```java
public final class MarketWatch implements BarSink {
  public MarketWatch(String exchange, DetectionSettings settings, CoinTable coins,
                     Supplier<UUID> ids, Consumer<TrackedEvent> changed);
  public void history(BarChunk chunk);
  public void ready(Map<Instrument, OptionalLong> listedAtMs);
  public void resume(List<TrackedEvent> recent);
  @Override public void closed(ClosedSecond second);
  @Override public void unknown(Instrument pair, long startMs);
  public State state();                            // openEvents, detections since the last call,
                                                   // lastSecondMs, share of ready pairs known
}
```

- [x] **Step 1: Write the failing scenario tests.** Trades go through the real `SecondBars` and `BarRecorder` into `MarketWatch`, with 24 h of history and 60 other coins. Assert the exact list of events, with level, last phase, direction and end reason, for every scenario in section 12 of the spec except the two-exchange one: a single-coin pump; a drop; volume without price; a stray print; a pump that collapses on high volume; a pump that falls through its start; a feed delayed by a steady 3 s; the whole market −8%; a disconnect and reconnect; a new listing that jumps; WBTC with and without BTC.
  - Add `twoConnections`: one connection runs 4 s behind the other, and a pump on each is found once.
  - Add `sameInputSameEvents`: two runs give equal events.
- [x] **Step 2: Run them.** `./gradlew :core:test --tests '*ScenarioTest'`. Expected: FAIL.
- [x] **Step 3: Implement `MarketWatch`.** It only connects the parts.
- [x] **Step 4: Run `./gradlew :core:test`.** Expected: PASS.
- [x] **Step 5: Commit** `Run the spec's scenarios from trades to events`

---

### Task 7: Storing what an event needs to go on

**Files:**
- Create: `store/src/main/resources/db/migration/V3__event_memory.sql`
- Modify: `EventStore`, `Publisher`, `EventJson`, `Cleanup` (clears the memory of events that ended more than an hour ago; it can be 10 KB)
- Test: `PublisherTest`, `EventStoreTest`, `CleanupTest`

**Interfaces:**
- Produces:

```sql
alter table event add column memory jsonb;   -- for the scanner only; null an hour after the end
```

```java
// Publisher; publish(List<Event>) stays for test events
public List<Event> publishTracked(List<TrackedEvent> events);
// EventStore
/** Events of this exchange that are not over, or ended after endedAfter, with their memory. */
public List<TrackedEvent> resumable(String exchange, Instant endedAfter);
```

- [x] **Step 1: Write the failing tests**
  - `memoryComesBack`: what `publishTracked` stored is returned equal by `resumable`, including non-ASCII symbols.
  - `memoryStaysPrivate`: `latest` and `changedAfter` return JSON without it.
  - `endedLongAgoIsNotResumed`; `anEventWithoutMemoryIsNotResumed`; `oneUnreadableMemoryIsSkipped`, and the others are returned.
  - `CleanupTest.forgetsOldMemory`: cleared 61 minutes after the end, kept at 59 and for open events; the revision does not change.
  - `thePreviousVersionCanStillWrite`: the insert as version 2 of the scanner makes it works on the new schema.
- [x] **Step 2: Run them.** `./gradlew :store:test`. Expected: FAIL.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run them again.** Expected: PASS.
- [x] **Step 5: Commit** `Store what an event needs to go on after a restart`

---

### Task 8: Detection in the scanner

**Files:**
- Create: `scanner/.../detect/DetectionProperties.java`, `WarmUp.java`, `EventPublisher.java`, `Heartbeat.java`, `Takeover.java`
- Modify: `MarketLoop`, `CollectorConfiguration`, `CollectorProperties`, `MinuteReport`, `application.yml`
- Test: `WarmUpTest`, `EventPublisherTest`, `HeartbeatTest`, `TakeoverTest`, and `DetectionTest`, which runs the whole scanner against `FakeBinance` and a real PostgreSQL

**Interfaces:**
- Consumes: everything above
- Produces: `MarketLoop(String exchange, int queueSize, BarSink watch, Consumer<BarChunk> done, Clock clock)`, and `MarketLoop.execute(Runnable)`, which runs work on the loop's thread, waits for room in the queue like a gap does, and is dropped after `close`.

**How it runs.** `MarketWatch` belongs to the loop's thread. Every finished minute block goes to `watch.history` and to the writer.

- `WarmUp`, on its own thread: read the past 24 h 15 min from `BarStore`, one hour at a time, 60 s blocks first and then 10 s blocks, and hand each to the loop. Then, for every covered pair with more than 60 of the past 1,440 minutes unknown, fetch its candles in two requests, 4 pairs at a time. Hand them over as hour blocks and store those. A pair whose first candle is later than the range asked for is new only if `firstTradedMs` agrees. When all pairs are done: `resume` with `resumable(exchange, now − 1 h)`, then `ready`. Pairs that appear later are done one by one in the same way. A failure is tried again after 5 s, doubling to 60 s; after three failures for one pair the others go ahead without it.
- `EventPublisher`: one thread and a connection pool of 1, beside the history's pool of 2. It holds the newest state of each changed event, so an outage costs memory only for events, not for changes. It publishes at most every 200 ms and retries every second. On close it publishes what is left, within 3 s.
- `Heartbeat`: every 10 s through the same thread, once warm-up is done. The exchange is up if a second closed within the past 15 s and at least half of the ready pairs are known.
- `Takeover`: `EventStore.claim()` when warm-up is done, not at start, so the old scanner goes on publishing meanwhile. A scanner that finds itself replaced stops publishing. If the stored heartbeat is then more than 2 minutes old, it claims again: the new scanner has failed. Step 5's lock replaces this.
- `MinuteReport` also prints `ready`, `detections`, `eventsOpen`, `eventsWaiting` and `secondMsMax`, the longest time one second took to evaluate.

- [x] **Step 1: Write the failing tests**
  - `WarmUpTest`: with full history no candle is requested; with none, two requests a pair; stored hour blocks are read back; a pair listed an hour ago is `ready` with its first minute; a pair that merely lacks history is not marked as new; one pair that always fails does not hold up the rest.
  - `EventPublisherTest`: 100 changes of one event while the database is stopped arrive as its last state when it returns; a phase change is stored within 500 ms; `close` publishes what waits.
  - `HeartbeatTest`: none before warm-up ends; `up` is false 15 s after the last second.
  - `TakeoverTest`: with two scanners the older one stops writing without an error a minute in the log; it takes over again when the newer one's heartbeat is 2 minutes old, and not before.
  - `DetectionTest`: a pump sent by `FakeBinance` appears in `event` within 5 s of the trade that first met the conditions; a scanner stopped and started during the pump goes on with the same event id; a dropped connection makes no event.
- [x] **Step 2: Run them.** `./gradlew :scanner:test`. Expected: FAIL.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run them again.** Expected: PASS.
- [x] **Step 5: Repeat step 2's load test** for 5 minutes with 3,000 pairs and 5,000 trades a second, as described in `docs/load-tests/2026-12-step-2.md`. Expected: no lost trades, and at most 2 s of CPU a minute more than the 3.9 s measured then. Add the result to that file.
- [x] **Step 6: Commit** `Detect and publish events in the scanner`

---

### Task 9: Replay, and choosing the settings

**Files:**
- Create: `scanner/.../replay/Replay.java`, `ReplayReport.java`; the `replay` command in `ScannerApplication`
- Create, in the test source set: `scanner/.../archive/ArchiveDownload.java`, `ArchiveReplay.java`, with Gradle tasks `archiveDownload` and `archiveReplay`
- Create: `docs/tuning/2026-12-step-3.md`
- Modify: `application.yml`, `intent/spec.md`
- Test: `ReplayTest`, `ReplayReportTest`, `ArchiveReplayTest` (with a tiny archive made in the test)

**Interfaces:**
- Produces:

```
java -jar app.jar replay --days=3 [--bars=10|60] [--itwillf.detection.page-bar=7 ...]
./gradlew :scanner:archiveDownload --args='--to=2026-12-27 --days=15 --dir=/tmp/archive'
./gradlew :scanner:archiveReplay --args='--dir=/tmp/archive --from=… --to=… [--itwillf.detection.…]'
```

- `replay` reads stored bars and only reads: it never publishes or claims. A 10 s bar is played as its last second, and the 2 s confirmation is off. With 60 s bars only the 1 and 5 minute windows run.
- `archiveDownload` fetches the `1s` file of each pair and day, checks its `.CHECKSUM`, and keeps only seconds that traded, in a compact file per day. Times in the archive are microseconds. A symbol's quote is the longest known ending; a symbol without one is listed in the output and left out.
- The first day only builds normals. A pair whose first candle falls inside the period is a new listing.
- The report gives, per day: events, alerts, both by window and by price or volume, the busiest hour, and one line per alert with time, coin, headline, change, multiple and strength.

- [x] **Step 1: Write the failing tests.** `ReplayTest`: a pump stored as 10 s bars gives the event `ScenarioTest` gives, within 10 s, and the event tables stay empty. `ArchiveReplayTest`: a small archive with one pump gives one event, a wrong checksum fails, a truncated download is fetched again. `ReplayReportTest`: exact text for two days.
- [x] **Step 2: Run them.** Expected: FAIL. **Step 3: Implement. Step 4: Run them again.** Expected: PASS.
- [x] **Step 5: Commit** `Replay history and Binance's archive`
- [x] **Step 6: Choose the settings.** Download 15 days up to the day before. Tune on days 2 to 11 only. Targets for the median day: **50–150 events and 5–15 alerts**, no single window giving more than 60% of the events. Change the bars and window factors first, then the floors, and the minimums last.
- [x] **Step 7: Check them on days 12 to 15,** which were not used. If the median misses a target there, say so in the document; do not tune on these days.
- [x] **Step 8: Look at every alert of the last 4 days and 30 random events** against the raw seconds. Classify each as a real move, noise, or wrongly told (phase, direction, start or headline). Fix what is a bug, with a scenario test, and repeat from step 6.
- [x] **Step 9: Write `docs/tuning/2026-12-step-3.md`:** the period, the settings, events and alerts per day in both periods, the classification, and what looks doubtful. Put the values in `application.yml`. In `intent/spec.md`, replace the 30 days of one-minute candles in section 12 with what was done, and update the numbers in 7.2.
- [x] **Step 10: Commit** `Choose the first settings from two weeks of Binance history`

---

### Task 10: The page goes public

**Files:**
- Delete: `placeholder/`, `ui/src/App.tsx`, `ui/src/main.tsx`, the old `ui/index.html`, `LiveOnly`
- Rename: `ui/live.html` → `ui/index.html`
- Modify: `ui/vite.config.ts`, `ui/src/live/connection.ts`, `ui/src/live/main.tsx`, `ui/src/index.css`, `PageController`, `LiveProperties`, `LiveConfiguration`, `web/.../application.yml`, `web/build.gradle.kts`, `deploy/fly.web.toml`, `.github/workflows/deploy.yml`, `README.md`
- Test: `PageControllerTest`, `connection.test.ts`, `format.test.ts`, `ui/e2e/live.spec.ts`

- [x] **Step 1: Write the failing tests**
  - `PageControllerTest`: `/` is the live page with `Cache-Control: no-cache` and an `ETag`; the same `ETag` sent back gives 304; the page loads no script or style from its own site; with `Accept-Encoding: gzip` it arrives compressed. Without `DATABASE_URL` the app does not start, and says why without printing a URL.
  - `connection.test.ts`: `aLongSleepReloadsTheList`: after more than 5 minutes without a synced connection the page asks for `limit=50` and replaces its rows, so one lost in a database restore disappears. After 4 minutes it asks for `sinceRevision`.
  - `format.test.ts`: without a scanner record, or with an exchange down, the empty list says "Waiting for the scanner".
  - `live.spec.ts`, `usableOn4G`: with 1.6 Mbit/s, 150 ms and a CPU slowed 4×, the first row shows within 2.5 s of opening the page. `fontsDoNotHoldUpThePage`: with the font hosts blocked, the row still shows.
- [x] **Step 2: Run them.** `./gradlew :web:test`, `cd ui && npm test && npm run e2e -- --trace off`. Expected: FAIL.
- [x] **Step 3: Implement.** A small plugin in `vite.config.ts` puts the built script and style into the HTML and fails the build if a file is left over; a `</script` inside the code must be escaped. Turn on `server.compression` for HTML and JSON. Load the font stylesheet without blocking.
- [x] **Step 4: Change the deploy.** `web` needs `scanner`, whose release command runs the migrations, so a failed migration keeps the old page. Remove `ITWILLF_LIVE` from `fly.web.toml`.
- [x] **Step 5: Run everything.** `./gradlew build` and the browser tests. Expected: PASS. Look at the page at 360 px and at 1,280 px, with alerts, a new listing and an empty list.
- [x] **Step 6: Commit** `Show the live page to everyone`

---

### What changed while building

Where this differs from the tasks above, this holds.

**Detection**

- Stocks in `coins.yml` were checked against two public lists and the archive, not against each announcement.
- A tracker whose own coin is not liquid is compared with the median of that coin's group, times the leverage. SOXLB follows SOXXB, which barely trades.
- A pair without a normal of its own uses the typical spreads and its own mean volume since listing.
- A coin counts in a median only if its price is at most 1 s old. With 5 s, a crash of the whole market gave false detections.
- A pair on a slower connection is compared with the market at its own second, not at the latest one.
- A group with 5 or more liquid coins, of which fewer than 5 have a fresh price, is not evaluated. Only a group that is really small counts as 0.
- The minimum move must also hold from one traded second earlier, so that what follows a stray print does not count.
- On an inverse source such as USDT/TRY, prices and amounts are in the quote currency. Minimum volumes stay in dollars.
- Volume scores have a factor of their own **(tune)**. With one scale, volume alone needed 37× the usual to reach the page.
- BTC and ETH have a price floor of their own **(tune)**, 0.4 times that of the others. Without it a fall of 2.5% in a minute was no alert.

**Events**

- The lifecycle's numbers (60 s, 75%, 5 minutes, 30 minutes) are constants, because the spec does not mark them **(tune)**.
- An event that opens after a move the other way counts only the part beyond the old start. Some real reversals get no alert because of this.
- After a restart, quiet time counts from the first second. So an event may stay open up to 5 minutes longer.
- An event that resumes after its end is fading until it makes a new extreme.
- If its price crosses the start after its last report, the time of that crossing is counted from the restart.

**Scanner and deploy**

- On takeover, open events that cannot go on are closed with `DATA_LOST`. This includes all open events if the last heartbeat is more than 5 minutes old, or if there is none. Events that are over may still reopen within their 30 minutes.
- Detection starts once 90% of the covered pairs have their past. Below that it goes on trying.
- The load test with 3,000 pairs of 3,000 different liquid coins is 0.4 s a minute over the limit. This was accepted, because Binance has about 250 liquid coins.
- The deploy checks that `itwillf-web` has a `DATABASE_URL` before it touches the web app.

**Left for the review after 3 public days**

- The way back from a small spike can be told as a drop: 40 of 1,386 events with a price move.
- Reversals like that of PNUT, which miss their alert.

---

### After the merge

- [ ] The deploy is green, and `/` answers throughout it if a second web machine runs.
- [ ] The scanner's log shows `ready` equal to `pairs` within 5 minutes, `lost=0`, and `cpuMs` under 3,000.
- [ ] The header says "Live" with the pair count. An event from the page matches Binance's own chart.
- [ ] After 24 hours: events and alerts per day beside the targets, and any event caused by a gap or a deploy.
