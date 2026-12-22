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
| `adapters/` | Exchange collectors, one subpackage per exchange (`binance`, `bybit`). |
| `scanner/` | Spring Boot app: streams, detection, events, Telegram. Fly app `itwillf-scanner`. |
| `web/` | Spring Boot app: REST API, WebSocket, serves the built page. Fly app `itwillf-web`. |
| `ui/` | The page: React + TypeScript + Vite. Built into `web`'s static resources. |
| `deploy/` | Dockerfiles and Fly.io configs for both apps. |

Dependencies point one way: `scanner` → `adapters` → `core`, and `web` → `core`.
A new exchange only touches `adapters` and redeploys `scanner`.

## Build and run

Needs JDK 21 and Node 22.

```sh
./gradlew build                 # all modules, all tests, UI bundled into the web jar
./gradlew :web:bootRun          # page and API on http://localhost:8080
./gradlew :scanner:bootRun      # scanner, health on http://localhost:8081/actuator/health
```

For UI work, run `npm run dev` in `ui/` next to `:web:bootRun`. Vite forwards `/api` and
`/ws` to port 8080. Add `-PskipUi` to a Gradle build to leave the UI out.

## Deploy

```sh
flyctl deploy . -c deploy/fly.web.toml
flyctl deploy . -c deploy/fly.scanner.toml
```

## License

MIT, see [LICENSE](LICENSE).
