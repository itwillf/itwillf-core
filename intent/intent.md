# Crypto Market Anomaly Scanner — Design

Date: 2026-12-20, updated 2026-12-21 Status: draft for approval

## 1. Intent and why

Occasional crypto traders often only find out about an unusual move (a coin suddenly running, a volume spike) the next day, from the news. The product watches crypto markets continuously and tells people **while a move is happening**, so they can decide whether to act.

It is a **scanner, not a signals service**. It detects and describes unusual behaviour. It never predicts direction or tells anyone to buy or sell. "Here is something unusual happening right now, and here is how far along it is" is the promise. This framing matters for user trust and for legal risk: wording that implies guaranteed outcomes is to be avoided everywhere, including in alert text.

## 2. Who it's for

**Primary user:** the occasional trader. They don't watch charts all day, don't run their own screener, and buy through a centralized exchange account. They need the alert to come to them (push), to be rare enough not to mute, and to carry enough context to decide in about a minute.

**Later, not v1:** people who build their own trading bots (an API or webhook feed of the same events).

## 3. Goals

- Watch **all spot trading pairs** on the chosen centralized exchanges, not a hand-picked list.
- Detect **volume spikes and price spikes, both up and down,** relative to each pair's own normal behaviour and to the market as a whole. Sharp drops are as important as rises and use the same bar, with clearly distinct wording (e.g. "🔻 Unusual selling on XYZ").
- **Market-wide moves:** Bitcoin and Ethereum are alertable in their own right. When the whole market moves, the alert is about BTC and/or ETH, because the rest follows them. Other coins moving in line with the market produce no alert. Only coins moving unusually *relative to the market* do.
- **Fast moves:** detect volume spikes and price moves that build over a few minutes or less, down to sub-minute windows (for example 10 s, 30 s, 1 min and 5 min). Detection works on the live trade stream, not only on closed one-minute candles.
- **v1 exchanges:** start with **Binance and Bybit**. OKX and an early-listing exchange (Gate or MEXC) are the first planned additions, and each is added as a new collector without changes elsewhere.
- Turn detections into **one event per coin** (not per pair or exchange), with context: magnitude vs normal, which exchanges, market context, how far along the move is.
- **Broadcast** the same alerts to everyone through two channels:
  - a **public Telegram channel**, and
  - a **public web page** that anyone can open without an account to see the latest detections, updated live over WebSocket as new events arrive and as existing ones develop.
- Update an alert as its event develops (edit or reply) rather than posting repeats.
- Keep alert volume low and meaningful: an initial budget of roughly **5–15 alerts a day**, with the bar rising automatically in volatile markets.

## 4. Non-goals (v1)

- Futures/derivatives data (open interest, liquidations, funding). Planned for later (see 7.2).
- On-chain / DEX tokens and new-launch detection. Possible later. v1 is centralized exchanges only.
- Personal filters, user accounts, or settings. Everyone gets the same alerts.
- Mobile app. Planned as a later delivery channel.
- Accounts, logins or personalization on the web page. It is a public read-only view.
- Payments or paid tiers. The product is free for now.
- Price prediction, trade recommendations, or automated trading.

## 5. Anti-goals (failure even if it technically works)

- **A noisy channel.** If occasional traders get dozens of alerts a day, or most alerts are trivial, they mute it, and the product has failed.
- **Late alerts presented as early.** An alert for a move that is already over, presented as if it were starting, misleads the user. The "how far along" status must be honest.
- **Signal-service language.** Anything that reads as "buy this" or implies a guaranteed outcome.
- **Market-wide moves spamming per-coin alerts.** When the whole market drops 8%, the result must not be 200 coin alerts.

## 6. Constraints

- **Stack:** Java + Spring Boot, chosen so the code stays approachable for contributors to read and review.
- **New codebase.** Built from scratch; no legacy code is reused.
- **Small maintainer team, free product:** low hosting cost and simple operations matter more than scale-out.
- **Scale:** on the order of 1,000–3,000 spot pairs across Binance and Bybit in v1, growing toward 5,000 as exchanges are added.
- **Hosting:** Fly.io, in a European region such as Frankfurt (`fra`). Binance and Bybit refuse connections from US IP addresses, so a US region must not be used.
- **Hands-off delivery:** the project is built and extended by an automated pipeline (GitHub Actions). A merged change must deploy to production with no manual step, so each app ships as a container image deployed with `flyctl`.
- **No visible downtime:** the public web page must stay up while new scanner logic is deployed or a new exchange is connected. See 7.6.

## 7. Approach

### 7.1 Approaches considered

|  | Approach | Trade-offs |
| --- | --- | --- |
| **A (chosen)** | One Spring Boot application split into clear modules that talk through in-process queues, with PostgreSQL for history | Simple to run, debug, review and host cheaply. Handles thousands of pairs. Module boundaries match the planned extension points. Scales up rather than out, which is acceptable at this size. The web-facing part is deployed as a separate app from the same codebase so scanner deploys never take the page down (see 7.6). |
| B | Separate services connected by a message stream (Kafka or similar) | Independent scaling and failure isolation, but much more infrastructure and cost than a free one-person product justifies. A can be split along the same seams later if needed. |
| C | A paid combined market-data feed instead of direct exchange connections | Little exchange code to maintain, but a monthly cost for a free product, often more latency, and dependency on a vendor's coverage. |

**Chosen: A.**

### 7.2 Structure: modules and extension points

The **coin** is the central unit throughout, not the trading pair, exchange, or market type. This is what lets futures, new channels and filters be added without rework.

1. **Collectors** (per exchange, per market type). Connect to exchange live feeds (WebSocket preferred over polling, for speed), and normalize trades and prices into one common internal format. Spot collectors only in v1. *Extension point:* futures collectors are added alongside, emitting the same normalized format plus futures-specific fields.
2. **Detection.** Maintains each pair's rolling "normal" (volume and price behaviour) in memory, over several window lengths from seconds to minutes, and runs detectors over it as trades arrive. Each detector emits a detection: "something is unusual on this coin, on this pair/exchange, here's what and by how much." v1 detectors: volume spike, price spike. *Extension point:* futures detectors (open-interest surge, liquidation wave, unusual funding) are added next to these.
3. **Events.** Groups all detections for the same coin within a time window into one event. Tracks the event's lifecycle (building / peaking / fading / over), whether it is happening on one exchange or many, and market context (is the whole market moving?). Applies the global noise rules: the alert budget, market-wide suppression, and update-instead-of-repeat.
4. **Routing.** Decides who receives an event. In v1 it always returns "everyone." *Extension point:* personal filters, paid tiers.
5. **Delivery.** Channel-specific renderers turn a channel-neutral alert record into that channel's format. v1 has two:
   - **Telegram:** a channel posted to by a bot, including editing or replying to update an event.
   - **Web:** a separate, small **web app** (see 7.6) serves the public page as static files, a REST endpoint returning the latest events (for the first page load), and a WebSocket endpoint that pushes new events and event updates to every open page. Page, API and WebSocket share one origin, so no cross-origin setup is needed.

   *Extension point:* mobile app push, then others.

Alerts are always built from events, never directly from raw detections.

### 7.3 Alert record (channel-neutral)

- Coin, and a one-line headline (e.g. "Unusual buying on XYZ")
- What is unusual and by how much, compared with normal for this coin (e.g. volume 12× usual, price +18% in 15 min)
- Where: which exchanges and pairs, and whether it's one exchange or broad
- How far along: building / peaking / fading, and time since it started
- Market context (e.g. "market flat, BTC +0.3%")
- Links: chart, and the coin's page on each exchange involved
- Detection time, and update history

Example Telegram rendering:

```
🔺 XYZ — unusual buying
Volume 12× normal · Price +18% in 15 min
Binance, Bybit, OKX · market flat (BTC +0.3%)
Still building · started 15 min ago
[Chart] [Binance] [Bybit]
```

### 7.4 Data and storage

- Rolling statistics for live detection live in memory.
- PostgreSQL stores one-minute price/volume history per pair and all detections and events. It is used to:
- warm up each pair's "normal" quickly after a restart, and
- replay past periods to tune thresholds toward the alert budget.

### 7.5 Exchange connectivity

Build on an existing Java exchange library where it is reliable (e.g. XChange and its streaming modules), and write direct WebSocket connections where it isn't.

### 7.6 Deployment without downtime

The product is split into two Fly.io apps built from the same codebase:

- **scanner** (collectors, detection, events, Telegram delivery). Stateful and changes often: new detectors, new exchanges, tuning.
- **web** (static page, REST API, WebSocket). Stateless and changes rarely.

The scanner stores every new or updated event in PostgreSQL and then sends it to the web app over Fly's private network. The web app keeps the latest events in memory, without a database, and pushes them to open pages. Either can be deployed while the other keeps running: the web app goes on showing what it has, and asks for what it missed (changed 2026-12-29; the two first met in the database).

**Web app: always up.** It runs on at least two machines with Fly's rolling deploy strategy and an HTTP health check, so one machine always serves traffic while the other is replaced. The static page itself can additionally be cached by a CDN.

**Scanner: handover, not restart.** Only one scanner may publish at a time, otherwise alerts would be duplicated. A deploy uses a blue-green handover:

1. The new scanner starts next to the old one, connects to the exchanges and warms its baselines from the stored one-minute history.
2. When it is warm and healthy, it waits for a PostgreSQL advisory lock that marks the active publisher.
3. The old scanner is told to stop, releases the lock, and the new one takes over within seconds.

While warming up, the new scanner detects but does not publish. A failed warm-up or health check leaves the old scanner in charge, so a bad deploy never stops alerts. Adding an exchange is a scanner deploy like any other.

**The page survives anyway.** If the WebSocket drops for any reason, the page keeps showing what it has, shows a small "reconnecting" note, reconnects with backoff, and asks the REST API for events since the last one it saw, so nothing is missed.

### 7.7 Web stack

**Web app (server side)**
- Java 21 + Spring Boot, in the same repository and build as the scanner, sharing the event model.
- Spring MVC for the REST API: latest events, and events since a given event id (used for catch-up after a reconnect).
- Spring's plain WebSocket support with simple JSON messages. No STOMP: the page only listens, so topics and acknowledgements are not needed.
- Java's own HTTP client to receive new and updated events from the scanner.

**Page (browser side)**
- TypeScript + React, built with Vite. Chosen because most contributors already know React, and it keeps later feature requests (filters, charts, coin pages) easy.
- The browser's built-in WebSocket with a small reconnect-and-catch-up helper. No extra realtime library.
- Must load fast and work well on phones.
- The Vite build output is packaged into the web app's container image, so page, API and WebSocket deploy together and share one origin.

**Testing**
- JUnit and Testcontainers (real PostgreSQL) for the server.
- Playwright for an end-to-end browser test that checks a new event appears on the page live, and that the page recovers after a WebSocket drop.
- The pipeline runs all tests before any deploy.

## 8. Decisions

- Product is anomaly detection, not direction prediction.
- Target user: occasional traders who miss moves.
- Scope is all trading pairs on the chosen exchanges, not only meme coins.
- Centralized exchanges only for v1. Exchanges are to be chosen for relevance, not limited to Binance/KuCoin.
- Spot only for v1, structured so futures detection can be added later.
- Drops are as important as rises.
- Market-wide moves are reported as BTC/ETH alerts only. Coins that simply follow the market are not alerted.
- v1 exchanges: Binance, Bybit, OKX, and one early-listing exchange (Gate or MEXC). Superseded on 2026-12-21, see below.
- Alerts are independent of delivery channel. Telegram first, then a mobile app.
- Broadcast: the same alerts for everyone.
- Free for now.
- Java + Spring Boot, starting from scratch.
- Approach A.
- (2026-12-21) Two delivery channels in v1: a public Telegram channel and a public web page with live WebSocket updates.
- (2026-12-21) Detection targets moves within minutes or less, including sub-minute windows.
- (2026-12-21) v1 starts with Binance and Bybit spot. OKX, Gate/MEXC and futures come later, possibly as feature requests.
- (2026-12-21) Hosting: Fly.io in a European region, as two apps from one codebase: a **scanner** app (collectors, detection, events, Telegram) and a **web** app (page, API, WebSocket). The page must never go down when scanner logic changes or an exchange is added.
- (2026-12-21) Web stack: Spring Boot (MVC + plain WebSocket + Postgres LISTEN/NOTIFY) on the server, TypeScript + React + Vite for the page. See 7.7.
- (2026-12-29) The scanner sends events to the web app directly, instead of both using the database. Replaces LISTEN/NOTIFY above.
- (2026-12-22) The web page shows more than Telegram: every unusual move over a quality bar, with the strongest (about 5–15 a day) marked as alerts and also sent to Telegram. This replaces "the same alerts" on both channels.
- (2026-12-22) The scanner reads every trade on every pair. The build-level design is in [spec.md](spec.md), which wins where the two differ.
- (2026-12-22) No pairs are excluded, new listings are covered from their first trades, Telegram updates are replies to the previous message, and launch is public with no private trial. These replace the matching defaults in section 9.

## 9. Proposed defaults (open to change)

- Detection is relative to each pair's own baseline and to the market, not fixed percentage thresholds.
- One event per coin, combining pairs and exchanges.
- Telegram delivery is a channel posted to by a bot, not per-user bot chats.
- An initial alert budget of about 5–15 a day, with thresholds tuned toward it.
- Events are updated in place (edit or reply) rather than reposted.
- WebSocket feeds over polling.
- PostgreSQL for history and replay, hosted on Fly.io in the same region as the app.
- **The alert budget is a tuning target, not a hard cap.** Thresholds are tuned offline toward 5–15 a day. Live, if many events compete, the strongest go first. A truly exceptional event is never dropped for budget reasons. Updates to an existing event don't count against the budget.
- **Pair scope:** all quote currencies (USDT, USDC, BTC, ETH, fiat), with prices converted to USD so quote-currency moves don't create false spikes. Excluded in v1: stablecoin-vs-stablecoin pairs (depegs are out of scope), and leveraged tokens (e.g. XYZUP/XYZDOWN).
- **Speed target:** an event reaches the web page within about 5 seconds, and Telegram within about 15 seconds, of a move becoming detectable.
- **Pre-launch:** before going public, a few weeks of one-minute history are pulled from exchange APIs to warm up baselines and tune thresholds by replay, then the scanner runs on a private Telegram channel as a trial until alert volume and quality look right.

## 10. Left to the builder

- The exact statistical methods for "normal" and for spike detection (window lengths, measures such as z-scores or percentile ranks, minimum-liquidity floors for tiny pairs), provided they meet the goals and the alert budget.
- Lifecycle rules for building / peaking / fading.
- The grouping window for combining detections into events.
- Internal queueing, threading and module layout within the Spring Boot app.
- Fly.io machine size, the Postgres plan and deployment details, provided they stay cheap and simple.
- The web page's look and layout, within the stack in 7.7.
- Handling of reconnects, exchange outages and data gaps, provided gaps never produce false alerts.