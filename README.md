# ItWillF

A live crypto market anomaly scanner. It watches spot markets on Binance and Bybit and
reports unusual volume and price moves while they happen, on a public web page and a
Telegram channel. It detects and describes; it never tells anyone to buy or sell.

The intent is in [intent/intent.md](intent/intent.md) and the design in [intent/spec.md](intent/spec.md).

## Layout

One repository, one Gradle build, two deployable apps.

| Path | What it is |
| --- | --- |
| `intent/` | The product intent and the design spec. |
| `core/` | Plain Java: event model, detectors, exchange adapter interfaces. No Spring. |
| `store/` | PostgreSQL storage for events and price history. Plain Java, no Spring. |
| `adapters/` | Exchange collectors, one subpackage per exchange (`binance`, `bybit`). |
| `scanner/` | Spring Boot app: streams, detection, events, Telegram. Fly app `itwillf-scanner`. |
| `web/` | Spring Boot app: REST API, WebSocket, serves the built page. Fly app `itwillf-web`. |
| `ui/` | The page: React + TypeScript + Vite. Built into `web`'s static resources. |
| `deploy/` | Dockerfiles and Fly.io configs for both apps. |

Dependencies point one way: `scanner` → `adapters` → `core`, `scanner` → `store` → `core`,
and `web` → `core`. The scanner sends events to the web app; only the scanner has a database.
A new exchange only touches `adapters` and redeploys `scanner`.

## Build and run

Needs JDK 21, Node 22 and a running Docker daemon (the tests start PostgreSQL in it).

```sh
./gradlew build                 # all modules, all tests, UI bundled into the web jar
./gradlew :web:bootTestRun      # page and API on http://localhost:8080, without a scanner
./gradlew :scanner:bootRun      # scanner, health on http://localhost:8081/actuator/health
```

For UI work, run `npm run dev` in `ui/` next to `:web:bootTestRun`. Vite forwards `/api` and
`/ws` to port 8080. Add `-PskipUi` to a Gradle build to leave the UI out. `npm run build` makes one
file of the page, with its script and style inside.

To see the page with made-up events:

```sh
./gradlew :web:bootTestRun --args='--demo=true'
```

Without `--demo=true` it starts empty; `POST /test/events` and `POST /test/status` take one
event or scanner status as JSON. None of this is part of the shipped app.

The web app itself, `:web:bootRun`, shows what a scanner sends it from `http://localhost:8081`, or
from the address in `SCANNER_URL`. Until it has heard one, the page says that it waits.

### Collecting

With a `DATABASE_URL` (`postgresql://user:password@host:port/database`) the scanner reads every
trade on every spot pair of Binance and Bybit. It keeps 10-second bars for 3 days and one-minute bars for
30 days, and records any time in which it may have missed trades as unknown. Once a minute it
logs a line of figures for each exchange, and one for all of it. Without a `DATABASE_URL` it starts,
stays healthy and collects nothing.

`ITWILLF_EXCHANGES` says which exchanges to watch, `binance,bybit` if it is not set. With
`ITWILLF_EXCHANGES=binance` Bybit is off, and open events on Bybit alone end. If one exchange cannot be reached,
the scanner starts with the other after a minute, and takes the missing one in when it answers.

It compares each pair with its own past day and with the market, and publishes what is unusual as
events. A coin that moves on both exchanges is one event. Whether a ticker is the same coin on both is
decided by its prices, or by `core/src/main/resources/coins.yml`. After a start the scanner first
reads the past day from the database, and asks the exchanges for what is missing. That takes a few
minutes with an empty database, and seconds after a restart. The numbers that decide what is unusual
are in `scanner/src/main/resources/application.yml` under
`itwillf.detection`; one of them can be replaced with, for example, `--itwillf.detection.page-bar=7`.

Events and their history, a line for each change of phase and at least one a minute while something
changes, are never deleted.

The scanner does not create the tables itself. Do that first, and again after a change to the
schema:

```sh
export DATABASE_URL=postgresql://user:password@localhost:5432/itwillf
./gradlew :scanner:bootRun --args='migrate'
./gradlew :scanner:bootRun
```

`migrate` brings the database up to date and exits. Binance and Bybit refuse connections from US
addresses, and Bybit from some other countries too, so collecting does not work from there.

### Replaying history

`replay` runs the detection over the stored price history, with the numbers in `application.yml` or
others, and prints what it would have found: events and alerts for each day, and every alert.

```sh
java -Xmx300m -XX:+UseSerialGC -jar scanner/build/libs/scanner-0.0.1-SNAPSHOT.jar \
  replay --days=3 --out=events.csv --itwillf.detection.page-bar=7
```

It reads `DATABASE_URL` and writes nothing to the database. It plays both exchanges;
`--exchanges=binance` plays one. `--bars=60` reads the one-minute bars, which are kept for longer,
instead of the 10-second ones. `--out` writes a line for each event. `--joins=joins.csv` writes which
coins were joined and which were not, and `--links=joins.csv` starts with what such a file says was
joined. Windows shorter than a bar are left out, and a move is found up to a bar later than live. The day
before the period tells what is normal. Only 3 days of 10-second bars are kept, so with `--days=3`
less is found in windows under a minute at first. The hour that is running is not part of it.

In production it runs beside the live scanner on the same small machine:

```sh
fly ssh console -a itwillf-scanner -C "nice -n 19 java -Xmx300m -XX:+UseSerialGC -jar /app/app.jar replay --days=1"
```

Always give it `-Xmx`, or Java takes what the scanner needs. With both exchanges, 1,900 pairs, a day
fits in 260 MB of heap, and with `-Xmx300m` it takes about 400 MB in all. It uses one database
connection. A day takes about two minutes on a free core, and longer beside the scanner.

To choose the numbers, there is a finer replay of the public archives: Binance's candles of one second
and Bybit's single trades. It needs no database. It takes both exchanges too, unless `--exchanges=`
names one, and has the same `--joins` and `--links`. The first day only tells what is normal:

```sh
./gradlew :scanner:archiveDownload --args='--to=2026-12-27 --days=15 --dir=/tmp/archive'
./gradlew :scanner:archiveReplay --args='--dir=/tmp/archive --from=2026-12-13 --to=2026-12-27 --out=/tmp/events.csv'
```

A downloaded day is 50 to 100 MB for Binance and 17 to 40 MB for Bybit, and is not fetched again. One
that an exchange is still publishing is not saved, and the command says so and fails; run it again
later. Replays use one core and up to 1 GB each, so several can run at once, each with its own period
or numbers.

### Load test

`loadSource` stands in for the exchanges and sends made-up trades to a scanner:

```sh
./gradlew :scanner:loadSource --args='--pairs=3000 --rate=5000 --burst=5000 --minutes=15 --bybit-pairs=500 --bybit-rate=1000 --bybit-burst=10000'
```

Binance is on port 9000. Bybit is on 9001, and only there with `--bybit-pairs`. Point the scanner at
them, with a database of its own, or it reads the real exchanges:

```sh
export ITWILLF_BINANCE_RESTURL=http://localhost:9000 ITWILLF_BINANCE_STREAMURL=ws://localhost:9000
export ITWILLF_BYBIT_RESTURL=http://localhost:9001 ITWILLF_BYBIT_STREAMURL=ws://localhost:9001
```

Without `--bybit-pairs`, also set `ITWILLF_EXCHANGES=binance`. The results are in
[docs/load-tests](docs/load-tests/2026-12-step-2.md).

### Browser tests

In `ui/`: `npm ci`, `npx playwright install chromium` once, then
`npm run e2e`. They start the same app themselves, so port 8080 must be free.

## Deploy

Every push to `main` runs all the checks, then deploys the scanner and after it the web app to Fly.
Before the scanner is replaced, Fly runs its `migrate` command. Any failure stops the rest: if a
check, the migration or the scanner's deploy fails, the web app is not touched. The `FLY_API_TOKEN`
repository secret must cover both apps.

The scanner needs a Fly Managed Postgres cluster. Attaching it sets the `DATABASE_URL` secret:

```sh
fly mpg attach <cluster> -a itwillf-scanner
```

Without it the scanner collects nothing. Attaching restarts the app without running `migrate`, so if
you attach later, run the last Deploy workflow run on GitHub again.

The web app needs no secret. It finds the scanner at `itwillf-scanner.internal`, a name that only the
apps of the same Fly organization can reach. Run two web machines (`fly scale count 2 -a itwillf-web`),
or every deploy interrupts the page.

After going back to a version from before Bybit, open events on Bybit alone stay on the page as they are
until the newer version runs again and ends them. To avoid that, first start the newer version once without
Bybit, which ends them, and go back when it has taken over:

```sh
fly secrets set ITWILLF_EXCHANGES=binance -a itwillf-scanner
```

Remove it with `fly secrets unset` when you return to the newer version, or Bybit stays off.

To deploy by hand, in this order:

```sh
flyctl deploy . -c deploy/fly.scanner.toml
flyctl deploy . -c deploy/fly.web.toml
```

## License

MIT, see [LICENSE](LICENSE).
