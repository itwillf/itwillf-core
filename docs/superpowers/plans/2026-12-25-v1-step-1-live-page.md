# v1 Step 1: Store and Live Page Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Events written to PostgreSQL appear, update and catch up on the ItWillF page in real time, driven by test events and switched off in production.

**Architecture:** `core` gets the event record. A new `store` module writes events under one global revision and announces them with `NOTIFY`. Each `web` machine follows the revision, keeps the latest list in memory, and serves it over REST and a WebSocket. The page is a second Vite entry, `live.html`, which the server shows at `/` only when `itwillf.live=true`.

**Tech Stack:** Java 21, Spring Boot 4.2.1 (Jackson 3, package `tools.jackson`), PostgreSQL 17, Flyway, HikariCP, PgJDBC, Testcontainers 2, TypeScript, React 19, Vite 8, Vitest 5, Playwright.

**Spec:** [intent/spec.md](../../../intent/spec.md), build step 1 of section 13. Mainly sections 5.1, 7.5, 8, 10 and 11.2.

## Where this sits in v1

The spec covers several subsystems, so each build step gets its own plan. A plan is written when the step before it is merged, because it depends on what that step measured. Steps 2 to 6 owe these items, which are easy to lose between plans:

| Step | Plan covers | Must also include |
| --- | --- | --- |
| **1 (this plan)** | `store`, event record, web app, page, test events | |
| 2 | Binance adapter, bars, history | `bar_chunk` table; cleanup job for every table in section 10; the pipeline running tests and then migrations before a deploy; first load test of bars alone; reject symbols containing NUL (PostgreSQL cannot store them and the whole batch rolls back); a higher `socketTimeout` for migrations longer than 10 s |
| 3 | Backfill, detection, events, replay | `Wording`; at most one small numeric update every 2 s per event; set `ITWILLF_LIVE=true` and remove the placeholder page; keep the previous build's assets available during a rolling deploy; a way to clear rows lost in a database restore from pages that slept through it |
| 4 | Bybit adapter, coin identity | `coin_link` table; events closed as `MERGED` |
| 5 | Telegram, publisher lock, handover, pipeline | `telegram_message` table; the advisory lock around `EventStore.claim()`; a test with two publishers writing at the same time |
| 6 | Load test, tuning, acceptance | 2,000 open pages per web machine; more than 256 clients that stop reading; a limit on open sockets per address; `closeAll` at 2,000 clients; a client that only answers pings stays connected |

Before step 2 the maintainer must provide the Fly apps, a deploy token for both, and the production database (section 11.4). Step 1 needs none of them.

## Global Constraints

- Java 21 and Spring Boot. `core` depends on nothing and does no I/O. `store` has no Spring.
- Dependencies point one way: `web` → `store` → `core`. `web` never depends on `scanner` or `adapters`.
- Library versions come from the Spring Boot BOM. Do not pin a version the BOM already pins.
- At most 3 database connections per web machine: a pool of 2, plus 1 for LISTEN.
- "Schema changes must work with both the previous and the new version of each app."
- "Test events never appear on the public site." Test event code lives only in test source sets.
- Every merge to `main` deploys `web` to production today, and production has no database. With `itwillf.live` unset, the app must start without a database and show today's placeholder.
- No wording that reads as advice. The page footer says: "Describes unusual activity. Not financial advice."
- Symbols and coin names are untrusted text and may be non-ASCII.
- Tests need a running Docker daemon. CI never calls a real exchange.

## Review Focus

1. **Two web versions running during a deploy, or a newer scanner.** An older web machine must pass on fields and enum values it does not know, not fail or drop them. (Tasks 1 and 3)
2. **Database restored from the daily backup, so revisions go backwards.** Open pages must reload the list, not ignore every new event as old. (Tasks 5 and 6)
3. **A phone wakes from sleep with a dead socket that never reported closing.** The page must notice within 30 s and reconnect. (Task 8)
4. **An old message arrives after a newer one, including for an event merged away.** The row must not go back in time or reappear. (Task 8)
5. **The visitor's clock is wrong by minutes.** "Started 4 min ago" and "Scanner delayed" must follow the server's clock. (Task 8)

## File Structure

```
core/src/main/java/com/itwillf/core/event/    Event, Venue, Market, Level, Phase, Direction, EndReason
core/src/main/java/com/itwillf/core/status/   ScannerStatus, ExchangeStatus
store/src/main/java/com/itwillf/store/
  Database          connection settings and pool
  Migrations        runs Flyway
  EventJson         the JSON format of events and status
  EventStore        reads, and claim() to start publishing
  Publisher         every write, checked against the publisher number
  StoredEvent       revision + raw JSON
  ChangeListener    LISTEN connection
  StoreException, StalePublisherException
store/src/main/resources/db/migration/V1__events.sql
store/src/testFixtures/java/com/itwillf/store/testing/   TestDatabase, EventSamples
web/src/main/java/com/itwillf/web/
  PageController    placeholder or live page at /
  live/LiveOnly, LiveProperties, LiveConfiguration, LiveMessages,
       EventFeed, EventsController, StatusController,
       LiveSocketHandler, LiveSocketConfiguration, ClientConnection, RateLimitFilter
web/src/test/java/com/itwillf/devweb/   DevWebApplication, DevController, DemoFeed
ui/live.html
ui/src/live/   types.ts, state.ts, connection.ts, format.ts, LivePage.tsx, EventRow.tsx, live.css, main.tsx
ui/e2e/live.spec.ts, ui/playwright.config.ts
```

---

### Task 1: Event record and its JSON

**Files:**
- Create: the `core/.../event/` and `core/.../status/` types above
- Create: `store/build.gradle.kts`, `store/src/main/java/com/itwillf/store/EventJson.java`
- Create: `store/src/testFixtures/java/com/itwillf/store/testing/EventSamples.java`
- Modify: `settings.gradle.kts` (add `store`)
- Delete: `core/.../Modules.java`, `ModulesTest.java`, `AdaptersModuleTest.java` (placeholders)
- Test: `core/src/test/java/com/itwillf/core/event/EventTest.java`, `store/src/test/java/com/itwillf/store/EventJsonTest.java`

**Interfaces:**
- Produces, in `com.itwillf.core.event`:

```java
public enum Level { MOVE, ALERT }
public enum Phase { BUILDING, PEAKING, FADING, OVER }
public enum Direction { UP, DOWN, NONE }
public enum EndReason { QUIET, OPPOSITE_MOVE, MERGED, DATA_LOST }

public record Venue(String exchange, String pair, double priceChangePct,
                    Double volumeMultiple, String url) {}
public record Market(Double medianChangePct, Double btcChangePct, Double ethChangePct) {}

public record Event(
    UUID id, long revision, String coin, Level level, Phase phase, Direction direction,
    String headline, Instant startedAt, Instant detectedAt, Instant alertedAt,
    Instant updatedAt, Instant endedAt, EndReason endReason,
    double priceChangePct, double peakPriceChangePct, Double volumeMultiple,
    int windowSeconds, Double buySharePct, double strength,
    List<Venue> venues, Market market, String chartUrl, Instant listedAt,
    boolean dataInterrupted) {
  public Event withRevision(long revision);
}
```

  Nullable: `alertedAt`, `endedAt`, `endReason`, `volumeMultiple`, `buySharePct`, `market` and its fields, `listedAt`. Everything else is required. Percentages are plain percent: 18.0 means +18%.
- Produces, in `com.itwillf.core.status`: `ScannerStatus(Instant heartbeatAt, int pairCount, List<ExchangeStatus> exchanges)` and `ExchangeStatus(String exchange, boolean up)`.
- Produces, in `store`: `EventJson.mapper(): JsonMapper`, `EventJson.write(Object): String`, `EventJson.readEvent(String): Event`.
- Produces, in fixtures: `EventSamples.pump(UUID id, String coin, Level level, Phase phase, Instant startedAt, Instant updatedAt): Event` (up, +18%, 12× volume, Binance and Bybit venues, BTC +0.3%, headline "🔺 Unusual buying on " + coin, revision 0) and `EventSamples.merged(UUID id, String coin, Instant startedAt, Instant endedAt): Event`.

- [ ] **Step 1: Create the `store` module.** Plugins `java-library` and `java-test-fixtures`. `api(project(":core"))`; `implementation` of `tools.jackson.core:jackson-databind`, `org.postgresql:postgresql`, `com.zaxxer:HikariCP`, `org.flywaydb:flyway-core`; `runtimeOnly` `org.flywaydb:flyway-database-postgresql`; `testFixturesImplementation` and `testImplementation` of `org.testcontainers:testcontainers-postgresql`. The root build does not add the BOM to test fixtures, so add `testFixturesImplementation(platform(SpringBootPlugin.BOM_COORDINATES))` here.

- [ ] **Step 2: Write the failing tests**

```java
// EventTest
@Test void rejectsNumbersThatAreNotFinite()    // priceChangePct = NaN, strength = +Infinity
    → assertThrows(IllegalArgumentException.class, ...)
@Test void rejectsAMissingRequiredField()      // coin = null
    → assertThrows(NullPointerException.class, ...)
@Test void copiesTheVenueList()                // changing the source list later has no effect

// EventJsonTest
@Test void writesLowercaseEnumsAndIsoTimes() {
    var json = EventJson.write(EventSamples.merged(ID, "XYZ", T0, T0.plusSeconds(60)));
    assertTrue(json.contains("\"endReason\":\"merged\""));
    assertTrue(json.contains("\"startedAt\":\"2026-12-25T10:00:00Z\""));
}
@Test void roundTrips()                        // readEvent(write(e)) equals e
@Test void readsARecordFromAnotherVersion() {  // extra field added, dataInterrupted removed
    var json = EventJson.write(sample).replace("\"dataInterrupted\":false", "\"addedLater\":1");
    assertFalse(EventJson.readEvent(json).dataInterrupted());
}
```

- [ ] **Step 3: Run them.** `./gradlew :core:test :store:test` Expected: compilation fails, types missing.

- [ ] **Step 4: Implement.** Validate in the record's compact constructor. The mapper enables `EnumFeature.WRITE_ENUMS_TO_LOWERCASE` and `MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS`, and disables `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES`. Jackson 3 enables that last one by default and it also rejects a missing `boolean`.

- [ ] **Step 5: Run them again.** Expected: PASS.

- [ ] **Step 6: Commit.** `git commit -m "Add event record and store module"`

---

### Task 2: Database, schema and test database

**Files:**
- Create: `store/.../Database.java`, `Migrations.java`, `db/migration/V1__events.sql`, `testing/TestDatabase.java`
- Test: `store/src/test/java/com/itwillf/store/DatabaseTest.java`, `MigrationsTest.java`

**Interfaces:**
- Produces: `Database.open(String url, int poolSize): HikariDataSource`; `Database.connect(String url): Connection` (outside the pool); `Migrations.run(DataSource): void`.
- Produces, in fixtures: `TestDatabase.freshUrl(): String` (a new migrated database on one shared `postgres:17-alpine` container, as a `postgresql://` URL), `TestDatabase.cutOff(String url)` (disallows connections and ends open ones) and `TestDatabase.restore(String url)`.

- [ ] **Step 1: Write the failing tests**

```java
// DatabaseTest. Fly gives postgresql:// URLs, JDBC needs jdbc:postgresql:// plus user and password.
@Test void readsAFlyUrl() {
    var s = Database.parse("postgresql://fly-user:p%40%2Fx@direct.abc.flympg.net/fly-db?sslmode=require");
    assertEquals("jdbc:postgresql://direct.abc.flympg.net/fly-db?sslmode=require", s.jdbcUrl());
    assertEquals("fly-user", s.user());
    assertEquals("p@/x", s.password());
}
@Test void acceptsThePostgresSchemeAndAPort()   // postgres://u:p@localhost:5433/db
@Test void errorDoesNotShowThePassword()        // parse("mysql://u:secret@h/db") message lacks "secret"
@Test void opensWhileTheDatabaseIsDown()        // open() returns; getConnection() throws within 5 s

// MigrationsTest
@Test void runningTwiceChangesNothing()
@Test void startsWithOnePublisherRow()          // number 0, revision 0
```

- [ ] **Step 2: Run them.** `./gradlew :store:test` Expected: compilation fails.

- [ ] **Step 3: Write the schema**

```sql
create table event (
  id          uuid primary key,
  revision    bigint not null unique,
  coin        text not null,
  level       text not null,
  phase       text not null,
  started_at  timestamptz not null,
  updated_at  timestamptz not null,
  on_page     boolean not null,          -- false once merged into another event
  body        jsonb not null
);
create index event_latest on event (started_at desc, id) where on_page;

create table event_revision (
  event_id    uuid not null references event (id) on delete cascade,
  revision    bigint not null,
  at          timestamptz not null,
  body        jsonb not null,
  primary key (event_id, revision)
);
create index event_revision_at on event_revision (at);

create table publisher (
  id          int primary key check (id = 1),
  number      bigint not null,
  revision    bigint not null
);
insert into publisher values (1, 0, 0);

create table scanner_status (
  id          int primary key check (id = 1),
  body        jsonb not null
);
```

- [ ] **Step 4: Implement.** `Database.parse(String): Settings(String jdbcUrl, String user, String password)` is package-private and percent-decodes user and password. Pool settings: `initializationFailTimeout = -1`, `connectionTimeout = 3 s`, `idleTimeout = 5 min`, `maxLifetime = 9 min`. [Fly's proxy](https://docs.fly.io/postgres/client-configuration) may close connections older than 10 minutes.

- [ ] **Step 5: Run them again.** Expected: PASS.

- [ ] **Step 6: Commit.** `git commit -m "Add event schema and database access"`

---

### Task 3: Publishing and reading events

**Files:**
- Create: `store/.../EventStore.java`, `Publisher.java`, `StoredEvent.java`, `StoreException.java`, `StalePublisherException.java`
- Test: `store/src/test/java/com/itwillf/store/EventStoreTest.java`

**Interfaces:**
- Consumes: `EventJson`, `Database`, `TestDatabase`, `EventSamples`.
- Produces:

```java
public record StoredEvent(UUID id, long revision, String json) {}

public final class EventStore {
  public EventStore(DataSource dataSource);
  public Publisher claim();                                       // number = number + 1
  public long currentRevision();
  public List<StoredEvent> latest(int limit);                     // on_page only, newest start first
  public List<StoredEvent> changedAfter(long revision, int limit);// includes merged, lowest revision first
  public Optional<String> statusJson();
}
public final class Publisher {
  public long number();
  public List<Event> publish(List<Event> events);  // one transaction; returns them with revisions
  public void heartbeat(ScannerStatus status);
}
```

  Both writes call `pg_notify('itwillf', '')` in the same transaction. `SQLException` is rethrown as `StoreException` (unchecked); `StalePublisherException` extends it.

- [ ] **Step 1: Write the failing tests**

```java
@Test void revisionsIncreaseAcrossEvents()          // publish(a, b), publish(a) → 1, 2, 3
@Test void bodyCarriesItsOwnRevision()              // readEvent(latest(1).get(0).json()).revision() == its revision()
@Test void anUpdateReplacesTheEvent()               // latest(50) has one row, in its latest state
@Test void latestIsNewestStartFirst()               // updating the older event does not reorder
@Test void mergedLeavesLatestButIsReportedAsChanged()
@Test void changedAfterReturnsOnlyTheLatestState()  // a updated 3 times → a appears once
@Test void aStalePublisherCannotWrite() {
    var old = store.claim(); store.claim();
    assertThrows(StalePublisherException.class, () -> old.publish(List.of(sample)));
    assertThrows(StalePublisherException.class, () -> old.heartbeat(status));
    assertEquals(0, store.currentRevision());
}
@Test void keepsHistoryForPhaseAndLevelChangesAndOncePerMinute()
    // updatedAt +0 s building, +10 s building, +20 s peaking, +30 s peaking, +85 s peaking
    // → event_revision rows at +0, +20 and +85
@Test void returnsStoredJsonUnchangedInMeaning()
    // body gets {"phase":"exploding","addedLater":1} by direct SQL → latest() returns both, no error
@Test void statusIsEmptyBeforeTheFirstHeartbeat()
```

- [ ] **Step 2: Run them.** `./gradlew :store:test --tests '*EventStoreTest'` Expected: compilation fails.

- [ ] **Step 3: Implement.** Every publishing transaction starts with

```sql
update publisher set revision = revision + :count where id = 1 and number = :number returning revision
```

  No row returned means `StalePublisherException`. The row lock is held until commit, so revisions become visible in order and a reader following the revision never skips one. `heartbeat` checks its number with `select 1 from publisher where number = ? for update`. Reads return `body::text` and never parse it; this is what keeps an older web machine working with a newer scanner.

- [ ] **Step 4: Run them again.** Expected: PASS.

- [ ] **Step 5: Commit.** `git commit -m "Publish and read events by revision"`

---

### Task 4: Change listener

**Files:**
- Create: `store/.../ChangeListener.java`
- Test: `store/src/test/java/com/itwillf/store/ChangeListenerTest.java`

**Interfaces:**
- Consumes: `Database.connect`, `Publisher`.
- Produces: `ChangeListener(String url)`, `boolean await(Duration timeout) throws SQLException`, `close()`. `await` opens the connection if there is none, and returns true when it was notified **or has just connected**, because changes may have been missed.

- [ ] **Step 1: Write the failing tests**

```java
@Test void firstAwaitReturnsTrue()
@Test void returnsTrueSoonAfterAPublish()          // await(5 s) returns true in under 1 s
@Test void returnsTrueSoonAfterAHeartbeat()
@Test void returnsFalseWhenNothingHappens()        // await(200 ms)
@Test void aStaleWriteNotifiesNobody()             // failed publish → await(300 ms) is false
@Test void recoversAfterTheDatabaseComesBack()     // cutOff → await throws; restore → await returns true
```

- [ ] **Step 2: Run them.** `./gradlew :store:test --tests '*ChangeListenerTest'` Expected: compilation fails.

- [ ] **Step 3: Implement** with `PGConnection.getNotifications(int millis)`. On an `SQLException`, close the connection and rethrow, so the next `await` reconnects. Replace a connection older than 9 minutes.

- [ ] **Step 4: Run them again.** Expected: PASS.

- [ ] **Step 5: Commit.** `git commit -m "Listen for event changes"`

---

### Task 5: Event feed and REST API

**Files:**
- Modify: `web/build.gradle.kts` (`implementation(project(":store"))`, `testImplementation(testFixtures(project(":store")))`), `web/src/main/resources/application.yml`, `deploy/fly.web.toml` (`[env] ITWILLF_LIVE = "false"`)
- Create: `LiveOnly`, `LiveProperties`, `LiveConfiguration`, `LiveMessages`, `EventFeed`, `EventsController`, `StatusController` in `com.itwillf.web.live`
- Test: `web/src/test/java/com/itwillf/web/live/EventFeedTest.java`, `RestApiTest.java`; keep `WebApplicationTest`

**Interfaces:**
- Consumes: everything `store` produces.
- Produces:

```java
@LiveOnly                                  // meta-annotation: @ConditionalOnProperty("itwillf.live")
@ConfigurationProperties("itwillf")
record LiveProperties(boolean live, String databaseUrl, List<String> allowedOrigins) {}

record EventsReply(long revision, boolean reset, List<StoredEvent> events) {}

final class EventFeed implements SmartLifecycle {
  interface Listener { void event(StoredEvent e); void status(String statusJson); void restarted(); }
  void addListener(Listener listener);
  boolean loaded();
  long revision();
  EventsReply latest(int limit);           // from memory
  EventsReply since(long revision);        // from the database, from memory if it is down
  String statusJson();                     // {"serverTime":"…","scanner":{…} or null}
}
```

  `LiveMessages` builds JSON around stored bodies without parsing them: `reply(EventsReply)`, `hello(long revision, String statusJson)`, `event(StoredEvent)`, `status(String statusJson)`. Shapes: `{"revision":N,"reset":false,"events":[…]}` and the `/ws` messages in spec section 8.1. The status wraps the scanner's own record in `scanner` and adds `serverTime`, so the page can correct for a wrong clock.

- [ ] **Step 1: Write the failing feed tests**

```java
@Test void firstLoadAnnouncesNothing()
@Test void announcesEachChangeOnceInRevisionOrder()
@Test void announcesMoreThan500ChangesInOneGo()
@Test void findsChangesWithoutANotification()        // row written by SQL with no NOTIFY → announced within 6 s
@Test void sendsStatusEveryTenSecondsEvenIfUnchanged()
@Test void sinceReturnsChangesIncludingMerged()
@Test void sinceResetsWhenMoreThan200Changed()       // 201 changes → reset, at most 50 events; 200 → no reset
@Test void sinceResetsWhenTheCallerIsAheadOfTheDatabase()
@Test void databaseDownServesMemory()
    // cutOff: latest(50) still full; since(revision()) → empty, reset=false; since(revision() - 1) → reset=true
@Test void databaseRestoredFromBackupRestartsTheFeed()
    // publisher.revision and event rows set back by SQL → restarted() called once, latest() is the old list,
    // and a new publish is announced
```

- [ ] **Step 2: Write the failing REST tests**

```java
@Test void returnsTheLatestEvents()                  // 200, Cache-Control: public, max-age=1
@Test void limitDefaultsTo50AndAllows1To50()         // limit=0, 51, abc → 400
@Test void rejectsANegativeRevision()                // 400
@Test void answers503UntilTheFirstLoad()             // started with the database cut off
@Test void statusShowsTheScannerRecord()
@Test void healthIsUpWithTheDatabaseDown()
// WebApplicationTest: with itwillf.live unset → context starts with no database, /api/events is 404
```

- [ ] **Step 3: Run them.** `./gradlew :web:test -PskipUi` Expected: compilation fails.

- [ ] **Step 4: Implement the feed.** One thread owns all feed state and repeats:

```
changed = listener.await(5 s)                // 1 s pause, then retry, on SQLException
current = store.currentRevision()
if first time or current < pushed:           // restored from backup
    latest = store.latest(50); pushed = current; restarted() unless first time
else:
    repeat rows = store.changedAfter(pushed, 500): announce each; pushed = last revision
    if there were rows: latest = store.latest(50)
status = store.statusJson(); announce if changed or 10 s since the last announcement
```

  Publish `latest`, `pushed` and `status` to readers as one immutable snapshot. `since(N)` compares N with the database's own revision, not the snapshot's, because the page may have come from a machine that was slightly ahead. When the database is down, `since(N)` answers from the snapshot: empty if N is at or past it, otherwise a reset.

- [ ] **Step 5: Implement the endpoints and configuration.** `itwillf.database-url: ${DATABASE_URL:}`, pool size 2. With `live` true and no URL, fail at startup with "itwillf.live needs DATABASE_URL". `allowed-origins` defaults to `https://itwillf.com`, `https://www.itwillf.com`, `https://itwillf-web.fly.dev`. The web app never runs migrations.

- [ ] **Step 6: Run them again.** Expected: PASS.

- [ ] **Step 7: Commit.** `git commit -m "Serve events and status over REST"`

---

### Task 6: WebSocket

**Files:**
- Create: `LiveSocketHandler`, `LiveSocketConfiguration`, `ClientConnection` in `com.itwillf.web.live`
- Modify: `deploy/fly.web.toml`
- Test: `web/src/test/java/com/itwillf/web/live/LiveSocketTest.java`, `ClientConnectionTest.java`

**Interfaces:**
- Consumes: `EventFeed.Listener`, `LiveMessages`, `LiveProperties.allowedOrigins`.
- Produces: `/ws` as in spec section 8.1. `ClientConnection(WebSocketSession session, int capacity)` with `boolean send(WebSocketMessage<?>)` and `close(CloseStatus)`.

- [ ] **Step 1: Write the failing tests**

```java
// LiveSocketTest, with StandardWebSocketClient against a random port
@Test void firstMessageIsHelloWithRevisionAndStatus()
@Test void aPublishedEventArrivesWithinTwoSeconds()
@Test void everyClientGetsEveryEventInOrder()        // 20 clients, 100 events
@Test void refusesAnotherOrigin()                    // Origin: https://evil.example → 403
@Test void ignoresWhatTheClientSends()               // text up to 1 KB: still connected; larger: closed
@Test void closesClientsWhenTheFeedRestarts()        // close code 1012
@Test void closesClientsOnShutdown()                 // close code 1001

// ClientConnectionTest, with a fake session whose sendMessage blocks
@Test void aSlowClientIsClosedAndDoesNotHoldUpOthers()  // message capacity+2 → closed with 1013
```

- [ ] **Step 2: Run them.** `./gradlew :web:test -PskipUi --tests '*Socket*' --tests '*ClientConnection*'` Expected: compilation fails.

- [ ] **Step 3: Implement.** Each connection has a bounded queue of 256 messages and one virtual thread that writes them, so the feed thread never blocks. Register the connection with the feed **before** queueing `hello`, so nothing falls between `hello` and the page's first request. Queue a ping every 25 s. Close with 1001 on `ContextClosedEvent`, which fires before the web server stops.

- [ ] **Step 4: Set Fly's limits** in `fly.web.toml`:

```toml
  [http_service.concurrency]
    type = "connections"
    soft_limit = 2000
    hard_limit = 2500
```

- [ ] **Step 5: Run them again.** Expected: PASS.

- [ ] **Step 6: Commit.** `git commit -m "Push events to open pages"`

---

### Task 7: Rate limit

**Files:**
- Create: `web/.../live/RateLimitFilter.java`
- Test: `web/src/test/java/com/itwillf/web/live/RateLimitFilterTest.java`

**Interfaces:**
- Produces: a `@LiveOnly` servlet filter for `/api/*` and `/ws`. Constructor `RateLimitFilter(Clock clock)`.

- [ ] **Step 1: Write the failing tests**

```java
@Test void allowsABurstOf40ThenAnswers429()          // 41st → 429, Retry-After: 1
@Test void refillsTenPerSecond()                     // after 1 s: 10 more pass, the 11th does not
@Test void countsAddressesSeparately()
@Test void usesFlyClientIpWhenPresent()              // same remote address, different header → separate
@Test void forgetsIdleAddresses()                    // idle 10 min → tracked() == 0
@Test void neverTracksMoreThan100_000Addresses()     // beyond that, the longest idle is dropped
```

- [ ] **Step 2: Run them.** `./gradlew :web:test -PskipUi --tests '*RateLimit*'` Expected: compilation fails.

- [ ] **Step 3: Implement** as a token bucket per address. The address is the `Fly-Client-IP` header, which Fly's proxy sets, or the remote address without it. The limits are generous because mobile networks put many people behind one address.

- [ ] **Step 4: Run them again.** Expected: PASS.

- [ ] **Step 5: Commit.** `git commit -m "Limit request rate per address"`

---

### Task 8: Page state and connection

**Files:**
- Create: `ui/src/live/types.ts`, `state.ts`, `connection.ts`
- Modify: `ui/package.json` (dev dependency `vitest`, script `"test": "vitest run"`), `ui/vite.config.ts` (import `defineConfig` from `vitest/config`; `test.include: ['src/**/*.test.{ts,tsx}']`), `web/build.gradle.kts` (task `testUi` running `npm test` after `npmCi`; `check` depends on it unless `skipUi`)
- Test: `ui/src/live/state.test.ts`, `connection.test.ts`

**Interfaces:**
- Consumes: the JSON from Tasks 5 and 6.
- Produces: `LiveEvent`, `Venue`, `Market`, `EventsReply`, `Status`, `ServerMessage` in `types.ts`, with the Java field names, and string-literal unions for enums (`'opposite_move'`). Then:

```ts
// state.ts, pure functions
export interface LiveState {
  events: ReadonlyMap<string, LiveEvent>
  revision: number
  status: Status | null
  clockOffsetMs: number            // server time minus browser time
}
export const emptyState: LiveState
export function applyEvent(s: LiveState, e: LiveEvent): LiveState
export function applyReply(s: LiveState, r: EventsReply): LiveState
export function applyStatus(s: LiveState, status: Status, browserNow: number): LiveState
export function visibleEvents(s: LiveState): LiveEvent[]     // at most 50

// connection.ts
export interface Deps {
  openSocket(): WebSocket
  fetchEvents(query: string): Promise<EventsReply>
  random(): number
}
export class LiveConnection {
  constructor(deps: Deps, onChange: (state: LiveState, connected: boolean) => void)
  start(): void
  stop(): void
}
```

- [ ] **Step 1: Write the failing state tests**

```ts
test('a higher revision replaces, a lower one is ignored')
test('visible events are newest start first and an update does not reorder them')
test('events with equal start times keep a stable order')
test('a merged event disappears and an older message does not bring it back')
test('a reset reply replaces everything, including a higher revision')
test('keeps the 50 newest events')
test('clock offset comes from serverTime')   // browser 5 min slow → clockOffsetMs === 300_000
```

- [ ] **Step 2: Write the failing connection tests** with Vitest fake timers and a fake socket

```ts
test('fetches only after hello, and applies held messages after the list')
test('is connected only once the list is applied')
test('reconnects with sinceRevision set to the last applied revision')
test('a failed fetch closes the socket and retries')
test('waits 0.5 to 1 times min(30 s, 1 s doubled per failure), and starts over after a success')
test('reconnects after 30 s without any message')
test('stop() ends timers and closes the socket')
test('messages from a replaced socket are ignored')
```

- [ ] **Step 3: Run them.** `cd ui && npm test` Expected: FAIL, modules missing.

- [ ] **Step 4: Implement.** Keep merged events in the map and filter them in `visibleEvents`; that is what stops an older message from bringing one back. The first request is `limit=50`, later ones `sinceRevision=N`. The server sends a status every 10 s, so 30 s of silence means the socket is dead.

- [ ] **Step 5: Run them again.** Expected: PASS. Also `npm run build`.

- [ ] **Step 6: Commit.** `git commit -m "Add page state and reconnecting live connection"`

---

### Task 9: The live page

**Files:**
- Create: `ui/live.html`, `ui/src/live/format.ts`, `LivePage.tsx`, `EventRow.tsx`, `live.css`, `main.tsx`; `web/.../PageController.java`
- Modify: `ui/vite.config.ts` (`build.rolldownOptions.input: ['index.html', 'live.html']`), `web/build.gradle.kts` (add `live.html` and `public/` to the `buildUi` inputs)
- Test: `ui/src/live/format.test.ts`, `EventRow.test.tsx`, `web/src/test/java/com/itwillf/web/PageControllerTest.java`

**Interfaces:**
- Consumes: `LiveConnection`, `visibleEvents`, `LiveState`.
- Produces:

```ts
export function percent(v: number): string                       // +18%  −4.1%  0%
export function multiple(v: number): string                      // 12×  5.5×
export function ago(iso: string, serverNow: number): string      // "45 s ago", "4 min ago", "2 h ago"
export function marketText(m: Market | null): string | null
export function headerText(connected: boolean, s: Status | null, serverNow: number): string
export function emptyText(connected: boolean, s: Status | null, serverNow: number): string
export function safeUrl(url: string): string | undefined
```

- [ ] **Step 1: Write the failing format tests**, one assertion per line:

```ts
percent(18.04) → '+18%'      percent(-4.12) → '−4.1%' (U+2212)      percent(0.04) → '0%'
multiple(12.4) → '12×'       multiple(5.5) → '5.5×'                multiple(6) → '6×'
ago(future time) → '0 s ago'
marketText({median 0.2, btc 0.3}) → 'market flat (BTC +0.3%)'       // flat: under 0.5% either way
marketText({median -8, btc -6.1}) → 'market −8% (BTC −6.1%)'
marketText({median 0.2, btc null}) → 'market flat'                  marketText(null) → null
headerText(false, …) → 'Reconnecting'
headerText(true, heartbeat 5 s old) → 'Live'
headerText(true, heartbeat 5 s old, Bybit down) → 'Live · Bybit is down'
headerText(true, heartbeat 180 s old) → 'Scanner delayed, last update 3 min ago'
headerText(true, heartbeat exactly 30 s old) → 'Live'
headerText(true, scanner null) → 'Scanner delayed'
emptyText(healthy, every exchange up) → 'Nothing unusual right now'
emptyText(any other case) → 'Waiting for the scanner'
safeUrl('https://x.test/a') → same                safeUrl('javascript:alert(1)') → undefined
```

- [ ] **Step 2: Write the failing row tests** with `renderToStaticMarkup` from `react-dom/server`

```ts
test('shows headline, change, volume, exchanges, market, start and links')
test('an alert carries the visible word ALERT')
test('a volume-only event shows no price change')           // direction 'none'
test('leaves out volume when it is null')
test('a new listing says "New listing · trading for 12 min"')
test('interrupted data shows "data interrupted" instead of the phase')
test('a coin named <img src=x> or 币安人生 is shown as plain text')
```

- [ ] **Step 3: Write the failing server tests**

```java
@Test void showsThePlaceholderByDefault()       // GET / contains "Coming soon"
@Test void showsTheLivePageWhenLive()           // itwillf.live=true: GET / contains "id=\"live\""
@Test void otherAddressesOfThePageRedirect()    // /index.html and /live.html → 302 to /
```

  These need the built page, so skip them with `assumeTrue` when `static/live.html` is not on the classpath (`-PskipUi`).

- [ ] **Step 4: Run them.** `cd ui && npm test` and `./gradlew :web:test --tests '*PageController*'` Expected: FAIL.

- [ ] **Step 5: Implement the page** to the sketch in spec section 8.2. `live.html` copies the icons and fonts from `index.html`, has `<div id="live">` as its root, and drops "Coming soon" from the description. Reuse the brand colours from `index.css`. Fixed points:
  - Header: "ItWillF", the header text, and "Watching 2,914 pairs on Binance and Bybit", built from the status.
  - The list is a `<ul>`. An alert has the word ALERT and a border as well as colour.
  - A visually hidden `role="status"` element announces only the headline of a new alert.
  - Times refresh every second from the browser clock plus `clockOffsetMs`. No animation under `prefers-reduced-motion`.
  - Footer: the disclaimer, and a GitHub link. The Telegram link comes with step 5 of the build order, when the channel exists.

- [ ] **Step 6: Implement `PageController`.** `GET /` returns `static/live.html` or `static/index.html` with `Cache-Control: no-cache`.

- [ ] **Step 7: Run them again.** Expected: PASS.

- [ ] **Step 8: Commit.** `git commit -m "Add the live page behind itwillf.live"`

---

### Task 10: Test events, browser tests and CI

**Files:**
- Create: `web/src/test/java/com/itwillf/devweb/DevWebApplication.java`, `DevController.java`, `DemoFeed.java`; `ui/playwright.config.ts`, `ui/e2e/live.spec.ts`
- Modify: `ui/package.json` (dev dependencies `@playwright/test`, `@types/node`; script `"e2e": "playwright test"`), `ui/tsconfig.json` (types `node`; include `e2e`, `playwright.config.ts`), `.github/workflows/ci.yml`, `README.md`

**Interfaces:**
- Consumes: `TestDatabase.freshUrl()`, `EventStore.claim()`, `Publisher`, `EventJson`.
- Produces: `./gradlew :web:bootTestRun`, which starts the live page on port 8080 with a throwaway database. `POST /test/events` takes one `Event` as JSON and `POST /test/status` one `ScannerStatus`. With `--args='--demo=true'`, `DemoFeed` plays events through every phase and level and sends heartbeats.

- [ ] **Step 1: Write the failing browser tests**

```ts
test('a new event appears without a reload')
test('an update changes its row in place')          // same position, new text, still one row
test('recovers updates missed while disconnected')
test('shows the delayed state')                     // heartbeat 3 min old → "Scanner delayed, last update 3 min ago"
test('works at 360 px and by keyboard')             // no horizontal scroll; Tab reaches the chart link
```

  For the missed update, use `page.routeWebSocket('/ws', …)`: close the open socket and refuse new ones, publish an update, check that the header says "Reconnecting", then allow connections and expect the new text. Give each test its own coin name and run with `workers: 1`, because the status is shared.

- [ ] **Step 2: Run them.** `cd ui && npm run e2e -- --trace off` Expected: FAIL, no server to start.

- [ ] **Step 3: Implement the dev app.** `DevWebApplication.main` calls `SpringApplication.from(WebApplication::main).with(DevController.class, DemoFeed.class).run(…)` with `itwillf.live=true`, the test database URL and origins `http://localhost:8080` and `http://localhost:5173` (`npm run dev`). It sits in `com.itwillf.devweb`, outside `WebApplication`'s component scan, so ordinary web tests do not load it. `playwright.config.ts` starts `../gradlew -p .. :web:bootTestRun` as its `webServer` with a 3-minute timeout.

- [ ] **Step 4: Run them again.** Expected: 5 passed.

- [ ] **Step 5: Prove that test code does not ship.** `./gradlew :web:bootJar && unzip -l web/build/libs/web-*.jar | grep -c devweb` Expected: `0`.

- [ ] **Step 6: Add to CI**, after `./gradlew build`: `npx playwright install --with-deps chromium` and `npm run e2e -- --trace off`, both in `ui/`.

- [ ] **Step 7: Update the README**: the `store` row, `web` → `store` → `core`, Docker as a requirement, and the demo command.

- [ ] **Step 8: Look at the page.** Run the demo feed. Compare the page with spec section 8.2 at 360 px and at desktop width, in light and dark.

- [ ] **Step 9: Run everything.** `./gradlew build` Expected: `BUILD SUCCESSFUL`. Then `docker build -f deploy/web.Dockerfile .` and start the image with no environment variables. Expected: the placeholder at `/`, and `/actuator/health` says `UP`.

- [ ] **Step 10: Commit.** `git commit -m "Add demo feed and browser tests"`

---

## Decisions made in this plan

The spec leaves these open. Change any of them before work starts:

- **Production keeps the "Coming soon" page** until step 3 sets `ITWILLF_LIVE=true`.
- **PostgreSQL 17**, the default for new Fly Managed Postgres clusters.
- **Rate limit:** 10 requests a second per address, with bursts of 40.
- **`limit` is capped at 50**, so the latest list is always served from memory.
- **The "usable within 2.5 s on 4G" target** is measured in step 3, when the page is public and real.
