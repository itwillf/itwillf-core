# ItWillF v1: design spec

Date: 2026-12-22. Status: draft for approval. Built from [intent.md](intent.md).

`intent.md` says what the product is for. This document says what to build. Where the two differ, this one wins; the differences are listed in section 14. Items marked **(call)** were settled while writing this spec, not decided by the maintainer, and are open to change. Numbers marked **(tune)** are starting values in configuration that replay and live running will adjust.

## 1. Intent

Occasional crypto traders usually hear about an unusual move the next day. ItWillF watches every spot pair on Binance and Bybit and tells people while the move is happening, with enough context to judge it in about a minute. It describes what is unusual. It never predicts, and never says buy or sell.

## 2. Goals, non-goals, anti-goals

**Goals**

1. Watch every spot pair on Binance and Bybit, with no exclusions (section 5.2), from the live trade stream.
2. Detect volume spikes and price moves, up and down, over windows of 10 s, 30 s, 1 min and 5 min, relative to each pair's own normal and to the market.
3. Turn detections into one event per coin that is updated in place while it develops.
4. Show every event that passes a quality bar on a public live page. Mark the strongest as alerts and also post those to a public Telegram channel, about 5–15 a day.
5. Reach the page within 5 s, and Telegram within 15 s, of a move becoming detectable (defined in section 12).
6. Keep the page up through every deploy, and keep alerts running through scanner deploys.

**Non-goals (v1):** futures, DEX tokens, new-launch detection, accounts, personal filters, mobile app, payments, a public bot API, price prediction, trading.

**Anti-goals:** a noisy Telegram channel; a finished move presented as starting; wording that reads as advice; a market-wide move producing hundreds of coin alerts; a data gap or a deploy producing a false alert; a page that looks quiet when it is actually broken.

## 3. Constraints

- Java 21 and Spring Boot; TypeScript, React and Vite for the page; PostgreSQL.
- Two Fly.io apps in `fra`: `itwillf-scanner` and `itwillf-web`. No US region, because the exchanges refuse US addresses.
- Low cost and simple operation. One active scanner, scaled up rather than out.
- **Running cost: aim for $30 a month or less (call).** The maintainer ruled out $100 on 2026-12-22 and has not set a figure. Expected: about $28, from the Developer managed database ($4), two 512 MB web machines (about $9) and a shared 2-CPU, 2 GB scanner (about $15). These are [Fly's listed prices](https://docs.fly.io/about/pricing) on 2026-12-22 with about 15% added for Frankfurt, before outbound traffic and the temporary test environment.
- **The cost risk is scanner CPU.** A shared CPU may only use [6.25% of a core steadily](https://docs.fly.io/machines/cpu-performance). If the load test shows throttling, first make the code cheaper, then try more shared CPUs. A dedicated CPU costs about $38 instead of $15 and needs the maintainer's yes.
- 1,000–3,000 pairs in v1, with room for 5,000.
- A merged change reaches production with no manual step, after all tests pass.

## 4. Approaches

**Overall shape.** Decided in `intent.md` 7.1: one codebase with clear modules and PostgreSQL, rather than microservices on a message broker or a paid data feed.

**How the scanner watches the market.** Decided 2026-12-22:

| | Approach | Trade-offs |
| --- | --- | --- |
| **1 (chosen)** | Read every trade on every pair and fold it into one-second bars | Sees the start of every move, knows buying from selling, and gives exact short-window volume. Heaviest data flow. |
| 2 | Light price feed for all pairs, trades only for suspects | Less data, but misses the first seconds of a move. |
| 3 | Light price feed only | Cheapest. Cannot tell buying from selling, and its rolling 24-hour volume makes 10-second volume imprecise. |

**What the page shows.** Decided 2026-12-22: more than Telegram. The alternative, the same 5–15 alerts on both, would leave the page unchanged for hours at a time.

## 5. Architecture

```
Binance ─┐                         scanner app
Bybit  ──┴─ adapters → 1 s bars → detection → events ──┬─→ Telegram
                          │                            │
                          └── history ──→ PostgreSQL ←─┤
                                                       │ private network
                                              web app (2+ machines)
                                                 REST + WebSocket
                                                       │
                                                      page
```

### 5.1 Modules

| Module | Holds | Depends on |
| --- | --- | --- |
| `core` | Bars, baselines, detectors, event lifecycle, scoring, wording, the exchange adapter interface. Plain Java. | nothing |
| `adapters` | `binance`, `bybit` | `core` |
| `store` **(call: new module)** | Flyway migrations, JDBC repositories, publisher lock. No Spring. Used by the scanner only. | `core` |
| `scanner` | Spring Boot wiring, Telegram, replay and backfill commands | `adapters`, `store`, `core` |
| `web` | REST, WebSocket, the built page. No database. | `core` |
| `ui` | The page | the JSON contract in section 8 |

`core` takes its clock as an input and does no I/O, so live detection, replay and tests run the same code.

Routing is one interface, `Router.recipients(event)`, returning "everyone" in v1. It is the place where personal filters would go later.

### 5.2 Which pairs, and which coin

**Every spot pair the exchange lists as trading is watched. Nothing is excluded** (decided 2026-12-22). That includes stablecoins, fiat currencies, leveraged tokens, wrapped and staked coins, and tokenized stocks.

Some of these copy or belong with something else, so they are compared with the right thing instead of the whole crypto market **(call)**:

- **Trackers.** Wrapped, staked and leveraged tokens are compared with the coin they track, times their leverage. When BTC moves, WBTC and a 3× BTC token moving as expected produce no extra events; WBTC breaking away from BTC does.
- **Tokenized stocks** are compared with the median of the tokenized stocks on the same exchange. Bybit has too few liquid ones for a median (fewer than 5), so its stocks are compared with Binance's; without those they are not evaluated. Which tokens are stocks is listed in `coins.yml` for each exchange. Bybit also marks them with `symbolType` values such as `xstocks` and `mstocks`, and the log names a marked one that the file lacks.
- **Each exchange has a market of its own** apart from that, so an outage of one cannot distort the median of the other.
- Everything else is compared with the crypto market, as in section 7.2.

The tracker list lives in a versioned file, `core/src/main/resources/coins.yml`. A token missing from it is still watched, as an ordinary coin. Do not guess trackers from an `UP` or `DOWN` ending, which would catch real coins such as JUP. Pair lists are refreshed every minute so new listings are picked up quickly, without a restart. Symbols are untrusted text and may contain non-ASCII characters; encode them in URLs and escape them in output.

**Coin identity (call).** The same ticker can be a different coin on another exchange. A coin starts as `exchange + base ticker`. Two of them are joined automatically when their USD prices stay within 5% of each other for at least 10 minutes with trades on both sides. The decision is stored and is not undone by a later price gap. `coins.yml` can force a join, a split, or a rename such as a `1000X` multiplier, and overrides everything. Prices are compared once a minute, and 11 comparisons in a row must fit. Until they are joined, two entries appear as separate coins with the exchange named, for example "XYZ (Bybit)". A coin whose ticker only one exchange has, or that is joined, is just "XYZ". An event that is over keeps its name, unless it reopens. If both have an open event when they are joined, the older event continues and takes in the other, which closes with the reason "merged" and leaves the page.

**USD conversion.** Prices and volumes are converted with live rates from the same exchange's own pairs. USDT, USDC and other listed dollar stablecoins count as 1 USD when they are the quote currency. When they are the base, their own pair price is used, so a stablecoin losing its peg is detected. When a pair is itself the source of its quote currency's rate, such as USDT/TRY, its price is scored in the quote currency and the headline names the pair. If a rate is older than 60 seconds, pairs in that quote currency are not evaluated.

## 6. Collecting

### 6.1 Adapter contract

An adapter lists instruments, streams trades and fetches past candles. It emits:

- `Trade(exchange, symbol, price, quantity, takerSide, exchangeTime, tradeId)`
- `Gap(exchange, symbols, from, to)` whenever trades may have been missed
- `ConnectionState(exchange, connection, up or down)`

A new exchange is one new subpackage implementing this contract, plus its registration in `scanner`. It must pass the shared contract tests (section 12).

**Direct WebSocket clients rather than XChange (call).** Each adapter needs one stream and two REST calls, and must control reconnects and gap reporting exactly. A library may replace a client if it passes the same contract tests.

### 6.2 Exchange specifics

| | Binance | Bybit |
| --- | --- | --- |
| Stream | `<symbol>@aggTrade` | `publicTrade.{symbol}` |
| Taker side | `m = true` means the taker sold | `S` is the taker side |
| Limits to respect | 1,024 streams per connection, 5 incoming messages a second, 300 connection attempts per 5 minutes | 10 topics per subscribe request, 500 connections per 5 minutes; REST: 600 requests in 5 s, of which we use at most 300 and at most 1,200 a minute; after a 403, no request for 10 minutes |
| Keep-alive | answer server pings | send `ping` every 20 s |
| Trade ids | numbers | text; one that is not a number is replaced by the first 64 bits of its SHA-256 |
| Gap check | aggregate trade ids are consecutive per symbol | no consecutive id assumed; any disconnect is a gap, and so is a trade message that cannot be read |
| Rotation | the server disconnects at 24 hours, so open the replacement early and overlap | only on failure |

Bybit's block trades (`BT` is true) are left out: they are agreed away from the order book, so their price could look like a move that never was.

Use about 400 pairs per connection, so one lost connection affects few pairs **(call)**. Overlapping connections drop duplicates by trade id. Reconnect with backoff and jitter.

**Seen on the real Bybit** in a recording of one minute, 2 January 2027:

- trade ids are numbers of 19 digits. They rise within a pair, but two pairs can share one sequence;
- two connections for the same pairs got the same trades in the same order;
- answers and pongs repeat the `req_id`, and five pings at once were answered in order;
- a request with one bad topic is refused as a whole, and the others have to be asked for again;
- a request for a topic that the connection already has gets no answer, and does nothing for the other topics in it either. The scanner never sends one on purpose. If it happens, the connection fails for want of an answer and a new one is opened, with a gap for its pairs;
- candles can be asked for with an end in the future.

**Still not verified:** that a pong comes after the trades sent before it. If it can overtake them, trades lost while one connection replaces another could go unnoticed.

Sources, checked 2026-12-22: [Binance streams](https://github.com/binance/binance-spot-api-docs/blob/master/web-socket-streams.md), [Bybit connection](https://bybit-exchange.github.io/docs/v5/ws/connect), [Bybit trades](https://bybit-exchange.github.io/docs/v5/websocket/public/trade), [Bybit symbol types](https://bybit-exchange.github.io/docs/v5/enum). Checked 2026-12-30: [Bybit REST limits](https://bybit-exchange.github.io/docs/v5/rate-limit).

### 6.3 One-second bars

Trades are placed in bars by exchange time: open, high, low, close, buy volume, sell volume and trade count. Volumes are kept in the quote currency and converted to USD when they are used.

**Closing a bar.** Each connection tracks its feed delay, the typical gap between exchange time and arrival over the past 10 s. A bar closes 500 ms plus that delay after its second ends, or plus the highest delay of the last half second to second of trades if that is more. So a feed that lags, or stalls and catches up, is late but complete, rather than looking like a quiet market. If trades arriving after the close exceed 1% of a pair's volume in that bar, the bar becomes unknown (see below). If the delay passes 45 s, the whole connection is treated as a gap until it recovers. (It was 10 s and the typical delay alone until 2027-01-02. On 31 December 2026 connections to Binance ran up to 40 s behind for minutes at a time, and events were missed.)

A second with no trades on a healthy connection is a real zero. A second inside a gap is **unknown**, and never treated as zero. Windows that include unknown seconds are not evaluated, so after a reconnect the 10 s window returns first and the 5 min window last. If the internal queue overflows, that is recorded as a gap, not silently dropped.

## 7. Detection and events

`intent.md` leaves the statistics to the builder. This section fixes the behaviour and gives a starting method. The builder may change the method if replay shows a better result against section 12.

### 7.1 Normal

For each pair and window, keep the distribution of price change and of volume over the past 24 hours, using robust measures (median and median absolute deviation) and the mean for the "N× usual" figure. The most recent 15 minutes are left out so a move does not become its own normal. Compact histograms keep memory bounded.

**New listings are eligible at once**, on the page and on Telegram (decided 2026-12-22: no waiting period). With under 24 hours of trading there is little or no own normal, so **(call)**:

- The normal starts as that of typical coins and shifts steadily to the coin's own over its first 24 hours. The 15-minute exclusion shrinks to the length of the window being scored.
- A window counts only if it lies wholly after the pair's first trade. The opening price is a starting point, not a move.
- In the first hour only price can open an event, and "N× usual" is not shown, because there is no usual yet.
- The $250,000 minimum in section 7.2 applies to the volume traded since listing.
- The event says so: "New listing · trading for 12 min".

**A pair new to us is not a new listing.** On first start, or when an exchange is added, one-minute candles are backfilled before that exchange's pairs are evaluated. Normals for the 10 s and 30 s windows are estimated from the one-minute normal until 24 hours of 10-second history exist. Use the exchange's listing time, or its first candle, to tell the two cases apart.

### 7.2 Detectors

Each second, for every pair and window:

- **Price score** = (pair's change − market's change) ÷ the largest of: the pair's normal spread, the spread across all coins right now, and a fixed floor **(tune)**, which is lower for BTC and ETH.
- **Volume score** = the same calculation on the logarithm of volume compared with usual.

"Market's change" is the median across liquid coins, or the tracked coin or stock group from section 5.2. The two market terms do the noise control: when everything falls together, no single coin stands out, and in a volatile market the bar rises by itself.

**BTC and ETH** are scored against their own normal only, with no market subtraction. A market-wide move therefore shows up as BTC and/or ETH. A broad altcoin move without BTC or ETH produces no event in v1; this is an accepted limit.

A detection counts only if all of these hold **(tune)**:

- the pair traded at least $250,000 in the past 24 hours and $25,000 in the window;
- the window has at least 10 trades;
- for a price detection, the move is at least 1% (10 s), 1.5% (30 s), 2% (1 min) or 3% (5 min); for BTC and ETH, 0.4%, 0.6%, 0.8% and 1.5%;
- for a volume detection, volume is at least 5× usual;
- it is still true 2 seconds later, so a single stray print does not count.

### 7.3 Event strength and the two bars

All detections on a coin feed one event. Its strength is the larger of its price and volume scores, plus half the smaller, plus a bonus when a second exchange confirms the same direction. The bonus is a quarter of the weaker of the two strengths **(tune)**, so a strong move with a faint echo gains little. Both exchanges must have detected the price move at most 60 s apart, and only the detection of this second gains: an earlier one never counts again. Each window has its own scaling factor so that short windows, which get many more chances, do not dominate **(tune)**. Volume scores have a factor of their own **(tune)**, applied before the two are combined, because they are on another scale than price scores. Strength recorded on the event is the highest reached. An event that opens after a move the other way (section 7.4) takes over its starting price, and only the part of a price change beyond that price counts for its strength.

| Level | Condition | Where | Target volume |
| --- | --- | --- | --- |
| `move` | strength ≥ page bar | page | 50–150 a day **(call)** |
| `alert` | strength ≥ alert bar, or a move of 20% | page, marked, and Telegram | 5–15 a day |

- An event whose price is 20% or more from its start is an `alert`, however slowly it got there **(tune)** (decided 2027-01-02). This is measured in the coin's liquid dollar pair, if it has one: of both exchanges, the one with the most trade, even if another pair leads. If that pair has been silent for 15 s, the leading pair decides, if it is liquid too. It counts for the busy periods below, but is never held back by them.
- A `move` that strengthens is promoted to `alert`. An alert is never demoted.
- Promotion happens only while the event is building or peaking. A fading move never starts a Telegram alert.
- If a coin has a liquid dollar pair, a detection only on another pair of that coin can make a `move` but not an `alert`.
- **A move on one exchange alone** can make a `move` but not an `alert`, if the coin is liquid on the other exchange too and does not move there **(call)**. It moves there if there is a price detection in the same direction within 60 s, or if the price of its largest liquid pair there went the same way by at least the window's minimum move, in the same window. The second is for thin pairs, which follow with too little trade for a detection. The rule holds nothing back while the other exchange is not ready, or has not been heard for 15 s. Nor does it if the price there is unknown at either end of the window, as for up to 5 minutes after an outage: then nobody can tell whether it moved.
- **Busy periods:** after 3 alerts in the past 60 minutes, each further one raises the alert bar by 15%. An event at twice the normal alert bar always passes. An event held back can still be promoted while it is building **(tune)**.

### 7.4 Lifecycle

| Phase | Meaning |
| --- | --- |
| building | made a new extreme in the past 60 s |
| peaking | no new extreme for 60 s, and at least 75% of the price move is kept |
| fading | more than 25% of the price move is given back, or for a volume-only event, volume is below half its peak |
| over | no detection for 5 minutes, or replaced by an opposite move |

An event with a price move is judged on price alone, and one without is judged on volume. A pump collapsing on record volume is therefore fading, not building. A volume-only event that gains a price move switches to price.

A fading event returns to building if it makes a new extreme. If the same coin moves again in the same direction within 30 minutes of "over", the event reopens instead of starting a new one, and Telegram gets a reply rather than a new alert. Giving back a move, however sharply, is that event fading, not a new one. An opposite event opens only once the price passes back through the event's starting price **and** the move beyond that starting price meets the detection minimums by itself; the first event then closes. The same rule applies for 30 minutes after an event is over.

The start is the beginning of the window that first detected the move, and stays fixed. Price change is measured from the price at that start. If data is lost during an event, it is shown as "data interrupted" and its phase is frozen; after 5 minutes without data it closes with that reason.

**The lead.** The price and phase of an event are those of one pair, the lead. If its price is unknown for more than 5 s, the coin's largest liquid pair on another exchange takes the lead, provided its price is known. The change is still measured from the event's start, now with that pair's own price at that time, so it does not jump. The event is "data interrupted" only when there is no such pair either. The lead does not go back by itself when the first exchange returns.

### 7.5 Event record

`id`, `revision`, `coin`, `level`, `phase`, `direction` (up, down, none), `headline`, `startedAt`, `detectedAt`, `alertedAt`, `updatedAt`, `endedAt`, `endReason`, `startPrice` and `price` (of the leading pair, in dollars; missing in events stored before 2026-12-30), `priceChangePct`, `peakPriceChangePct`, `volumeMultiple`, `windowSeconds`, `buySharePct`, `strength`, `venues` (exchange, pair, price change, volume multiple, link), `market` (median change, BTC change, ETH change over the event), `chartUrl`, `listedAt` (for new listings), `dataInterrupted`.

Every change writes a new revision. Revisions are one global increasing number, assigned by the single active publisher. Small numeric changes are written at most every 2 seconds per event; phase and level changes are written at once.

### 7.6 Wording

| Situation | Headline |
| --- | --- |
| price up, buyers ≥ 55% of volume | 🔺 Unusual buying on XYZ |
| price up otherwise | 🔺 Sharp rise on XYZ |
| price down, sellers ≥ 55% | 🔻 Unusual selling on XYZ |
| price down otherwise | 🔻 Sharp drop on XYZ |
| volume only | 🔹 Unusual volume on XYZ |

All text comes from templates in one class. A test fails if a template contains advice or promises ("buy now", "sell now", "guaranteed", "will rise", "signal" and similar).

## 8. Web app and page

### 8.1 Server

- `GET /api/events?limit=50` returns the latest events, newest start first, and the current revision.
- `GET /api/events?sinceRevision=N` returns every event changed after N, in its latest state. A revision is used rather than an event id because updates to old events must be caught up too. If more than 200 events changed, the reply says `reset: true` and carries the latest list instead.
- `GET /api/status` returns per-exchange state, pair count and last scanner heartbeat.
- `/ws` sends JSON: `{"type":"hello","revision":N,"status":{…}}`, then `{"type":"event","event":{…}}` and `{"type":"status","status":{…}}`. The client sends nothing. The server pings every 25 s and drops clients that cannot keep up.

**The scanner sends the events; the web app has no database** (decided 2026-12-29). Each web machine opens `GET /feed?since=N` on the scanner, over Fly's private network, and the answer does not end: first what changed after revision N, then a line of JSON for each change, and at least one every 10 seconds with the last heartbeat. The web machine opens the connection, so the scanner need not know how many there are.

- The scanner sends an event only once it is stored, so the page never shows one that a restart would lose.
- A web machine holds the newest 100 events and the last 500 changes in memory, and answers the page from there. While the scanner is away it goes on doing so.
- When the connection ends, or is silent for 30 seconds, the machine connects again and asks for what it missed. A deploy of the scanner thus costs a pause, not an event.
- A web machine that starts while no scanner runs has nothing to show and says "Waiting for the scanner".

REST replies may be cached for 1 second. Requests are rate-limited per address. The WebSocket accepts only the site's own origin.

### 8.2 Page

The page keeps the existing ItWillF brand. The builder has freedom over the look, within this content:

```
ItWillF                              ● Live
Watching 2,914 pairs on Binance and Bybit

┌ ALERT ─────────────────────────────────┐
│ ▲ Unusual buying on XYZ       building │
│ +18% · volume 12× usual                │
│ Binance, Bybit · market flat (BTC +0.3%)│
│ started 4 min ago   Chart Binance Bybit│
└────────────────────────────────────────┘
  ▼ Sharp drop on ABC             fading
  −4.1% · volume 6× usual
  Bybit · started 11 min ago

Describes unusual activity. Not financial advice.   Telegram · GitHub
```

- Newest start first. Updates change a row in place and never reorder the list. Alerts stand out by more than colour.
- Colours of a trading screen (decided 2026-12-29): always a dark background, green for a rising price, red for a falling one, amber for alerts. Direction is also told by an arrow and a sign.
- The header shows one of: Live, Reconnecting, or "Scanner delayed, last update 3 min ago". The last appears when the heartbeat is over 30 seconds old, and an exchange that is down is named. An empty list says "Nothing unusual right now" only when the scanner is healthy.
- Loading order: open the WebSocket and hold its messages, fetch the list, then apply held messages. A higher revision always wins. On reconnect, use backoff and then `sinceRevision`.
- Works at 360 px width and with a keyboard, respects reduced motion, and becomes usable within 2.5 s on a mid-range phone over 4G.

The page is public from the first release that has real detections (section 12). Test events never appear on the public site.

## 9. Telegram

- One new message per alert. Later updates are posted as **replies**, each to the previous message about the same event, so the move reads as a thread (decided 2026-12-22). Messages are not edited.
- A reply is sent when the move has grown by half since the last message, when it starts fading, when it moves again after fading or ending, and when it is over. For example: "Over · peaked at +22%, lasted 19 min" **(call)**.
- Replies are sent without a notification sound, at most one a minute per event apart from the last, so followers are only pinged by new alerts **(call)**.
- Telegram asks bots to stay near [one message a second per chat](https://core.telegram.org/bots/faq). Keep one queue with new alerts ahead of replies, send only the newest waiting reply for an event, and obey `retry_after`.
- The send is recorded as `sending` before the call and `sent` with the message id after. If the result is unknown (a timeout or a crash), it is **not** retried: a rare missing message is better than a duplicate **(call)**. The page still shows the event. A later reply goes to the last message known to be sent; if the alert itself is unknown, no replies follow.
- An alert that could not be sent within 2 minutes of `alertedAt` is skipped, so nobody gets a late alert presented as new.
- The bot token and channel id are Fly secrets.

## 10. Data

| Table | Purpose | Kept |
| --- | --- | --- |
| `event` | latest state of each event, indexed by revision; its `memory` column holds what the scanner needs to go on with the event after a restart, and is never published | forever; `memory` is cleared an hour after the event ends, or at once if it ends because no scanner can go on with it |
| `event_revision` | phase and level changes, plus one sample a minute, for update history, tuning and designing trading strategies | forever |
| `telegram_message` | one row per message: event id and revision (unique together), state, message id | 1 year |
| `bar_chunk` | price and volume history | 10 s bars 3 days, 1 min bars 30 days |
| `coin_link` | coin identity decisions | forever |
| `scanner_status` | heartbeat, per-exchange state, pair count | latest only |
| `publisher` | current publisher number (section 11.1) | latest only |

**History is stored in 10-second bars as well as the one-minute bars in `intent.md`**, because one-minute data cannot show what a normal 10 or 30 seconds looks like. A `bar_chunk` row holds one exchange and one period (one minute of 10 s bars, or one hour of 1 min bars) as a compressed block for all pairs, including which pairs had gaps. That is a few thousand rows a day instead of millions. Up to about 500 MB a day if 5,000 trades a second lasted all day (load test, 2026-12); expected to be well below that.

Rows are unique by exchange, resolution and start, and inserting twice is harmless. The database is Fly Managed Postgres in `fra`, on the [Developer plan](https://docs.fly.io/postgres): 256 MB of memory, at most 5 GB of storage and 20 connections, with failover and a daily backup. This shapes the design:

- Bars are expected to take about 2–3 GB. A cleanup job deletes the oldest bars first if the database passes 3.5 GB, and never deletes events.
- Events and their history are kept forever, so that a trading strategy can be designed against them (decided 2026-12-30). At the 127 to 145 events a day of the replay with both exchanges, some of them with two venues, and half an hour each, that is an estimated 2–3 GB a year, nearly all of it history. If bars take what is expected, it starts to push out the oldest of them after 2 to 9 months, and would leave no room for any after 14 to 21 months. So it needs a smaller form or a larger plan within the first year.
- Connections are budgeted: at most 3 per scanner. The web app uses none.
- There is no point-in-time restore. Losing the database could lose up to a day of event history. Bars are backfilled again from the exchanges.
- The plan pauses only when nothing is connected, which never happens here.
- Moving to the Basic plan ($38) later changes only the connection settings.

Schema changes must work with both the previous and the new version of each app.

The Developer plan has no connection pooler. If a plan with one is used later, the publisher lock and migrations must use the direct address ([Fly docs](https://docs.fly.io/postgres/client-configuration.md)).

## 11. Running it

### 11.1 Scanner handover

1. The new scanner connects to the exchanges, then loads 24 hours of history, re-reading the last minutes until stored data meets its own live data.
2. Its health check passes when the database works, baselines are loaded, and every exchange that is healthy for the current publisher is healthy for it too. An exchange outage therefore does not block a deploy, but a broken adapter does.
3. Until it holds the PostgreSQL advisory lock it publishes nothing: no events, history, status or Telegram.
4. Fly stops the old scanner after the new one is healthy. The old one finishes its current write and releases the lock.
5. The new one takes the lock, increases the number in `publisher`, loads open events, writes the history it held back, and continues those events.

Every publishing transaction checks that `publisher` still holds its own number, so an old scanner that lost its lock cannot write. Telegram calls start only from a committed write. If the lock connection drops, the scanner stops publishing at once and competes for the lock again; Fly's proxy may close long-lived connections, so this is a normal case and must not restart detection.

If a scanner crashes, Fly restarts it and it warms up from history. Alerts pause for that time, the page says so, and the missing seconds are recorded as a gap.

`fly.scanner.toml` changes: `kill_timeout = "30s"` (the default is 5 s), a longer `wait_timeout`, and confirmation in a test deploy that blue-green waits for the top-level health check.

### 11.2 Web

At least two machines, rolling deploys, HTTP health check. Shutdown closes WebSockets cleanly and clients reconnect with random delay. Health does not depend on the scanner. If the scanner is away, the machine stays up and serves the page with the last list it holds in memory. Set `http_service.concurrency` explicitly, because Fly's default soft limit is 20 connections and every open page holds one.

### 11.3 Pipeline

`deploy.yml` runs all tests; then migrations; then the scanner; then the web app. Any failure stops the rest. Only one deploy runs at a time. From build step 5, each app deploys only when something it is built from changed.

### 11.4 Environments and accounts

Production is the only permanent environment. Load and handover tests run in a temporary copy (both apps and a small database) that a workflow creates and deletes, with a fake Telegram server, so they never touch production history **(call)**.

These must exist before build step 2, except Telegram, which is needed by step 5. The first three need the maintainer's accounts:

- the two Fly apps and a deploy token that covers both;
- the production database, with its address stored as a Fly secret;
- a Telegram bot and the public channel.

### 11.5 Watching the scanner

Structured logs, and metrics for trades per second, feed delay, late and lost trades, gaps, queue depth, detection time, events and alerts per day, Telegram failures and time to page. The page header is the public health signal. Automatic operator notifications are left out of v1.

## 12. Testing and acceptance

**Automated**

- Unit tests in `core` with a fake clock: bars, gaps, scores, both bars, every phase change, wording.
- Scenario tests from generated trades: single-coin pump; drop; volume without price; single stray print; pump that collapses on high volume (one event, fading); pump that falls through its start (two events); steadily delayed feed (no lost volume); whole market −8% (only BTC and/or ETH events); a disconnect and reconnect (no event); same ticker for two different coins (two events); a new listing that jumps minutes after opening (one event, marked as new); WBTC following BTC (no extra event) and breaking away from it (one event).
- Adapter contract tests against a local fake server using recorded messages, including disconnect, duplicates, missing ids and non-ASCII symbols. CI never calls a real exchange.
- `web` against a stand-in for the scanner that sends the same lines.
- `store` and `scanner` against real PostgreSQL with Testcontainers, including two scanners competing for the lock and a stale one trying to write.
- A fake Telegram server covering rate limits, timeouts and reply threads.
- Playwright: a new event appears live; an update changes its row; the page recovers missed updates after a dropped connection; the delayed state appears.

**Replay.** A scanner command runs stored history through `core` and reports events and alerts per day for given settings. Replay of 10 s bars tests all windows but checks the 10 s window only on 10-second steps, so it slightly undercounts compared with live. One-minute bars test only the 1 and 5 minute windows.

**Launch is public straight away, with no private trial** (decided 2026-12-22). The page goes live with build step 3 and Telegram with step 5. These run first, as part of the build:

1. Load test on the chosen machine size: 3,000 pairs at 5,000 trades a second for an hour, with a one-minute burst of 20,000, and no lost trades, no CPU throttling, and at most half the CPU burst balance used. These rates are assumptions; replace them with twice the measured peak once real traffic is known. Then fix the machine size, within the cost target in section 3.
2. Choose the first settings by replaying Binance's public archive of one-second candles, aiming for the targets in section 7.3. Done on 2026-12-28 with 15 days: one to learn what is normal, ten to choose the settings and four to check them; two rules were changed after that check ([result](../docs/tuning/2026-12-step-3.md)). Production backfills only the past 24 hours. Bybit candles carry no buy/sell split, so buyer share stays empty for backfilled data.

The first settings are informed guesses, especially for the 10 s and 30 s windows, so early alert volume may be off. Settings are tuned in public: review them after 3 days, after 14 days (replaying the 10-second history still kept), and whenever a week falls outside the target.

**v1 is accepted when**, over 7 days in a row of public running:

- the median day has 5–15 alerts;
- 95% of events reach a connected page within 5 s, and 95% of alerts reach Telegram within 15 s, counted from the exchange time of the trade that first met the detection conditions;
- no event was caused by a gap, reconnect or deploy, and no alert was sent twice;
- at least one scanner and one web deploy happened, with the page answering throughout and publishing paused for less than 10 s;
- the maintainer is happy with the quality of the alerts.

Separately, in the temporary environment, 2,000 simulated open pages per web machine receive updates within the target.

## 13. Build order

Each step works and can be merged on its own.

1. `store`, the event record, and the web app and page fed by test events, outside production only.
2. Binance adapter, bars and history.
3. Backfill, detection, events, replay. The page goes public here.
4. Bybit adapter and coin identity.
5. Telegram, publisher lock and handover, pipeline changes.
6. Load test on the finished system, tuning, acceptance.

Run a first load test of the bars alone at the end of step 2, so a machine that is too small or too expensive shows up early.

**Left to the builder:** internal threading and queues, block format and compression, class layout, the look of the page, machine size after the load test, and the statistical method within section 7.

## 14. Differences from intent.md

- The page shows more than Telegram (decided 2026-12-22). `intent.md` sent the same alerts to both.
- 10-second history is stored alongside one-minute history.
- Catch-up after a reconnect uses a revision number, not an event id.
- The publisher lock is backed by a publisher number, so a scanner that lost the lock cannot write.
- Direct WebSocket clients are the default instead of XChange.
- Nothing is excluded. `intent.md` left out stablecoin pairs and leveraged tokens.
- New listings are eligible immediately.
- Telegram updates are replies, never edits.
- There is no private trial before launch.
- The scanner sends events to the web app directly. `intent.md` had them meet in PostgreSQL, with `LISTEN`/`NOTIFY`.
