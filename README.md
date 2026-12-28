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
| `store/` | PostgreSQL storage for events and price history, shared by the apps. Plain Java, no Spring. |
| `adapters/` | Exchange collectors, one subpackage per exchange (`binance`, `bybit`). |
| `scanner/` | Spring Boot app: streams, detection, events, Telegram. Fly app `itwillf-scanner`. |
| `web/` | Spring Boot app: REST API, WebSocket, serves the built page. Fly app `itwillf-web`. |
| `ui/` | The page: React + TypeScript + Vite. Built into `web`'s static resources. |
| `deploy/` | Dockerfiles and Fly.io configs for both apps. |

Dependencies point one way: `scanner` → `adapters` → `core`, `scanner` → `store` → `core`,
and `web` → `store` → `core`.
A new exchange only touches `adapters` and redeploys `scanner`.

## Build and run

Needs JDK 21, Node 22 and a running Docker daemon (the tests start PostgreSQL in it).

```sh
./gradlew build                 # all modules, all tests, UI bundled into the web jar
./gradlew :web:bootRun          # page and API on http://localhost:8080
./gradlew :scanner:bootRun      # scanner, health on http://localhost:8081/actuator/health
```

For UI work, run `npm run dev` in `ui/` next to `:web:bootRun`. Vite forwards `/api` and
`/ws` to port 8080. Add `-PskipUi` to a Gradle build to leave the UI out.

`bootRun` shows the placeholder page. The live page needs `ITWILLF_LIVE=true` and a
`DATABASE_URL`; the web app in production has neither yet. To see it with made-up events on a
throwaway database, on http://localhost:8080:

```sh
./gradlew :web:bootTestRun --args='--demo=true'
```

Without `--demo=true` it starts empty; `POST /test/events` and `POST /test/status` take one
event or scanner status as JSON. None of this is part of the shipped app.

### Collecting

With a `DATABASE_URL` (`postgresql://user:password@host:port/database`) the scanner reads every
trade on every Binance spot pair. It keeps 10-second bars for 3 days and one-minute bars for
30 days, and records any time in which it may have missed trades as unknown. Once a minute it
logs a line of figures about this. Without a `DATABASE_URL` it starts, stays healthy and collects
nothing.

It compares each pair with its own past day and with the market, and publishes what is unusual as
events. After a start it first reads the past day from the database, and asks Binance for what is
missing. That takes a few minutes with an empty database, and seconds after a restart. The numbers
that decide what is unusual are in `scanner/src/main/resources/application.yml` under
`itwillf.detection`; one of them can be replaced with, for example, `--itwillf.detection.page-bar=7`.

The scanner does not create the tables itself. Do that first, and again after a change to the
schema:

```sh
export DATABASE_URL=postgresql://user:password@localhost:5432/itwillf
./gradlew :scanner:bootRun --args='migrate'
./gradlew :scanner:bootRun
```

`migrate` brings the database up to date and exits. Binance refuses connections from US
addresses, so collecting does not work from there.

### Browser tests

In `ui/`: `npm ci`, `npx playwright install chromium` once, then
`npm run e2e`. They start the same app themselves, so port 8080 must be free.

## Deploy

Every push to `main` runs all the checks, then deploys both apps to Fly. If a check fails,
nothing is deployed. Before the scanner is replaced, Fly runs its `migrate` command, and a
failure stops the scanner's deploy. The `FLY_API_TOKEN` repository secret must cover both apps.

The scanner collects nothing in production until a Fly Managed Postgres cluster is attached to it.
This sets its `DATABASE_URL` secret:

```sh
fly mpg attach <cluster> -a itwillf-scanner
```

Do it before the deploy that needs the database, if you can. Attaching restarts the app without
running `migrate`, so if you attach later, run the last Deploy workflow run on GitHub again.

To deploy by hand:

```sh
flyctl deploy . -c deploy/fly.web.toml
flyctl deploy . -c deploy/fly.scanner.toml
```

## License

MIT, see [LICENSE](LICENSE).
