# kotlin-tutorial

[![Status](https://status.michaellamb.dev/api/badge/15/status)](https://status.michaellamb.dev)
[![Uptime (24h)](https://status.michaellamb.dev/api/badge/15/uptime/24)](https://status.michaellamb.dev)
[![Ping](https://status.michaellamb.dev/api/badge/15/ping)](https://status.michaellamb.dev)

Ktor service whose endpoints are written to teach Kotlin language features — one route per feature, plus a set of Ktor plugins each demonstrating one piece of the framework. `/notes` is a CRUD module persisted to SQLite via Exposed.

An interactive homepage at `/` lists every route with live "Run ▶" buttons, `/swagger` exposes a fully testable Swagger UI, and `/widgets/*` serves server-rendered HTML fragments for the blog dashboard.

Deployed to `node5` of the homelab Pi cluster, reachable at `https://kotlin-tutorial.michaellamb.dev`.

## Endpoints

### Homepage & API docs

| Endpoint | What |
|---|---|
| `GET /` | interactive HTML directory of every route with live "Run ▶" buttons (kotlinx.html DSL). Leads with Notes + Widgets; the language tour follows below. Each card carries a **Docs ↗** link into Swagger |
| `GET /swagger` | Swagger UI; the OpenAPI spec is inferred from the routing tree at compile time by Ktor's `openApi` plugin, then post-processed in `plugins/OpenApi.kt` (which also supplies the `operationId`, tag and summary Ktor leaves empty). Deep linking is on, so `…/swagger?docExpansion=none#/Tour/get_tour_variables` opens that one operation |
| `GET /metrics` | Prometheus scrape target (Micrometer). LAN only: 404 under a public hostname |
| `GET /ready` | Readiness: 200 when both SQLite databases answer, 503 naming the one that does not |
| `GET /archive`, `GET /archive/{name}` | Type-safe routing from `@Resource` classes — filters decoded into a constructor, not read from `call.parameters` |
| `GET /htmx` | The smallest htmx page: click a control, swap in a fragment, no hand-written JavaScript |
| `GET /htmx/chapter/{name}` | One tour chapter as an HTML fragment of runnable cards — swapped in by `/htmx`, and by the home page as each chapter scrolls into view |
| `GET /stream/now` | The /now digest over Server-Sent Events, fed by a cold `Flow`. Events: `version`, `digest` (JSON), and `updates` / `films` / `games` / `commits` (HTML sections for `/signage`); all of them on connect, then only what changed. A comment line every 15 s keeps proxies from closing a quiet stream |
| `GET /ws/now` | The WebSocket sibling of `/stream/now` |
| `GET /signage` | Full-page, TV-sized view of the `/widgets/now.json` digest (poster/box art, QR codes for note links, commit marquee). Stays current over `/stream/now` (htmx sse extension): a published note appears at once, and the page reloads itself once after a deploy. Without JavaScript it reloads every 5 min; an hourly reload is the backstop. Cast via homelab-bot's `/signage` command |
| `POST /demo-auth/token`, `GET /demo-auth/decode`, `GET /demo-auth/whoami` | Mint, decode and present a demo JWT. These routes protect nothing — the real admin, on admin.michaellamb.dev, is gated by Cloudflare Access |

### Language tour (`/tour/*`)

| Endpoint | Kotlin idea |
|---|---|
| **Beginner tour** | |
| `GET /tour/variables` | `val` vs `var`, type inference, string templates. Query: `?name=Kodee` |
| `GET /tour/basic-types` | `Int`/`Long`/`Double`/`Boolean`/`Char`/`String`, explicit conversion |
| `GET /tour/collection-types` | `List` / `Set` / `Map`, read-only vs `mutable*` |
| `GET /tour/control-flow` | `if`/`when` as expressions, ranges, `for`, `while`. Query: `?n=7` |
| `GET /tour/functions` | default parameters, named arguments, single-expression bodies, early returns. Query: `?name=Han%20Solo` |
| `GET /tour/data-class` | `data class`, `copy()`, `componentN()`, destructuring |
| `POST /tour/null-safety` | `?.`, `?:`, `let`, smart casts. Body `{"nickname": String?}` |
| **Intermediate tour** | |
| `GET /tour/extensions` | extension functions. Query: `?text=Hello&n=17` |
| `GET /tour/scope-functions` | `let` / `run` / `with` / `apply` / `also` side-by-side |
| `GET /tour/lambdas-with-receiver` | function literals with receiver (`Menu.() -> Unit`) — the builder-DSL shape |
| `GET /tour/interfaces` | interface default methods + polymorphic dispatch |
| `GET /tour/delegation` | interface delegation with `by` |
| `GET /tour/objects` | `object` singletons, `data object`, `companion object`, object expressions |
| `GET /tour/open-classes` | `open` / `abstract` / `override` / `super` |
| `POST /tour/sealed-when` | `sealed interface` + exhaustive `when`. Body `{"type":"Circle","radius":3}` (or `Square`/`Triangle`) |
| `GET /tour/enums` | `enum class` with per-constant state and overrides, `entries`. Query: `?planet=jupiter` |
| `GET /tour/value-classes` | `@JvmInline value class` — distinct types, no wrapper allocation |
| `GET /tour/properties` | backing fields, extension properties, `by lazy`, `Delegates.observable` |
| `GET /tour/smart-casts` | `is` / `!is`, `as?`, `filterNotNull`, Elvis early returns. Query: `?value=luke` |
| `GET /tour/opt-in` | `@RequiresOptIn` / `@OptIn`, `kotlin.time` `Duration`. Query: `?text=kotlin` |
| **Beyond the tour** | |
| `GET /tour/collections` | `groupBy` / `sumOf` / `partition` / `runningFold` |
| `GET /tour/higher-order-functions` | functions as values, `::` refs, composition. Query: `?x=10` |
| `GET /tour/comparators` | `Comparable` vs `Comparator`, `compareBy`/`thenBy`, null placement, sort stability |
| `GET /tour/sequences` | lazy vs eager evaluation, short-circuit, `generateSequence` |
| `GET /tour/coroutines` | `suspend` + `coroutineScope { async { ... } }` parallel-vs-sequential timing |
| `GET /tour/flow` | cold streams — operators, backpressure, hot vs cold |
| `GET /tour/result` | `runCatching` / `Result` / `fold` / `getOrElse`. Query: `?n=16` |
| `GET /tour/generics` | bounded type params `<T : Comparable<T>>`, `out` variance, `reified` |
| `GET /tour/operators` | `operator fun` — `plus`, `times`, `get`/`set`, `invoke`, `contains`, `compareTo`, `==` vs `===` |
| `GET /tour/property-delegates` | writing your own `by` delegate: `getValue`/`setValue` and `KProperty` |
| `GET /tour/type-alias` | `typealias` is a name, not a type — the contrast with value classes |
| `GET /tour/recursion` | `tailrec` as a checked claim, nested vs `inner` classes |
| `GET /tour/contracts` | how `isNullOrBlank()` smart-casts — telling the compiler what a function proved |
| `GET /tour/context-parameters` | context parameters (no compiler flag needed on Kotlin 2.4) — implicit, named dependencies for a call tree |
| `GET /tour/reflection` | `KClass`, `memberProperties`, callable references |
| `GET /tour/java-interop` | platform types (`String!`), `@JvmStatic`/`@JvmOverloads` |

The beginner and intermediate sections track the chapters of the official
[Kotlin tour](https://kotlinlang.org/docs/kotlin-tour-welcome.html); the rest are extras this service adds on top.

### Home page fragments (`/ui/*`)

The home page is complete without JavaScript: the notes list and health badge are in the HTML, and the notes forms are ordinary forms. htmx (2.0.11, vendored at `/assets/js/`, no CDN) upgrades them to swap a fragment in place. These routes return HTML and are not in the OpenAPI spec.

| Method | Path | htmx request | Plain request |
|---|---|---|---|
| GET | `/ui/health` | the header badge, polled every 30 s | same fragment |
| GET | `/ui/notes[?edit=<id>]` | the notes panel | 302 to `/` (or `/?edit=<id>`) |
| POST | `/ui/notes` | the panel; 422 + panel with the error if the title is blank | 302 to `/#notes`; 422 + whole page |
| POST | `/ui/notes/{id}` | same, for an update | same |
| POST | `/ui/notes/{id}/delete` | the panel | 302 to `/#notes` |

Widget cards fetch their `/widgets/*` fragment when scrolled into view; without JavaScript each shows a link to the widget.

Tour cards load one chapter at a time (`GET /htmx/chapter/{name}`); until then, and without JavaScript, each chapter is a list of links to its routes. A card's **Run ▶** puts the live response into the card as text (`hx-swap="textContent"`), prefixed with the status code (`// HTTP 200`). The Kotlin snippets are highlighted on the server. The page has no inline script; the only hand-written JavaScript served is `static/js/tour-run.js`, a ~15-line htmx extension that sends a POST card's textarea as the raw JSON body and shows an error response inside the card.

### CRUD (`/notes`)

Persisted to SQLite-on-disk via Exposed, so data survives restarts and redeploys. DB path: `NOTES_DB_PATH` (the container sets `/app/data/notes.db` on a mounted volume), default `build/notes.db`.

| Method | Path | |
|---|---|---|
| GET | `/notes` | list |
| GET | `/notes/{id}` | fetch one |
| POST | `/notes` | create — body `{"title":"...","body":"..."}` |
| PUT | `/notes/{id}` | partial update — body `{"title":"...","body":null}` |
| DELETE | `/notes/{id}` | delete |

### Widgets (`/widgets/*`)

Server-rendered HTML fragments consumed by the blog's `/now.html`, `/cluster.html` and `/about.html`, plus one JSON digest. Each demonstrates one Kotlin feature. Upstream data is cached in memory for 60s, per upstream, and shared by the widgets, the digest, `/signage` and the live streams.

| Endpoint | Renders | Kotlin idea |
|---|---|---|
| `GET /widgets/letterboxd` | last 4 films from Letterboxd RSS | kotlinx.html, XML parsing, regex |
| `GET /widgets/steam` | last 5 recently-played games, with cover art linking to the Steam store | data-class Jackson DTOs |
| `GET /widgets/cluster` | Uptime Kuma service status | structured concurrency (parallel `async`) |
| `GET /widgets/github` | commits in last 24h, grouped by repo | `java.time` windows, `groupBy` |
| `GET /widgets/recently-updated` | curated feed from the now-store Worker | object as HTTP service client |
| `GET /widgets/projects` | curated Projects list for the blog's `/about` page, with optional status badges | data from this service's own SQLite store (suspended Exposed transaction) |
| `GET /widgets/now.json` | JSON digest of every /now section (Recently updated, Letterboxd, Steam, GitHub); consumed by homelab-bot's `/now` command | structured concurrency (`coroutineScope { async }`), per-section fallback to empty |

Unconfigured widgets answer with a "not configured" fragment, so the rest of the app keeps working.

When an upstream is slow or failing, a widget serves its last good copy for up to an hour, then a short "unavailable right now" fragment (HTTP 200, cached for 15s instead of 60s). Every outbound call has a time budget (2–4s), a GET is retried once on a 5xx or connection error, and a POST or DELETE is never retried. A failure is remembered for 15s so requests during an outage are answered at once. See `widgets/Upstream.kt` and `widgets/WidgetCache.kt`.

### Admin (`admin.michaellamb.dev`)

Publish/delete entries for the "Recently updated" feed (`/notes`) and curate the Projects list (`/projects`), with a hub at `/` linking every admin tool. Served only on the admin host (`ADMIN_HOST`). Gated at the edge by **Cloudflare Access** (email one-time-PIN) and in-app by verifying Access's `Cf-Access-Jwt-Assertion` token; open locally for dev. Notes writes are proxied to the now-store Worker with the Access service token; Projects writes go straight to the local SQLite store (`projects.db`). Locally: `ADMIN_HOST=admin.localhost ./gradlew run`, then open `http://admin.localhost:8080/`.

| Method | Path (admin host) | |
|---|---|---|
| GET | `/notes` | form listing current entries; `?notice=published\|deleted` shows a fixed confirmation |
| POST | `/notes/entries` | publish — form fields `body`, `url?`, `expiry` (`today`/`day`/`week`) |
| POST | `/notes/entries/{id}/delete` | delete an entry |
| GET | `/projects` | form listing every project (archived included); `?edit=<id>` shows that row as a form in place |
| POST | `/projects` | create a project |
| POST | `/projects/{id}/update` | edit a project |
| POST | `/projects/{id}/delete` | delete a project |
| POST | `/projects/{id}/move` | reorder — form field `dir` (`up`/`down`) |

Both pages are plain forms that htmx updates in place. htmx posts to the **same URLs** as the forms, and each handler answers by who asked:

| | htmx (`HX-Request`) | plain form (no JavaScript) |
|---|---|---|
| publish a note | the form + list; cleared form and "Published." | 302 to `/notes?notice=published` |
| delete a note | the list only (a half-written note stays) | 302 to `/notes?notice=deleted` |
| add a project | the form + list; cleared form | 302 to `/projects` |
| edit / cancel / save / ▲▼ / delete a project | the list only | the page, or 302 to `/projects` |
| anything refused | **422** + the same part, typed values kept, each problem named | **422** + the whole page, same |

A second click while a write is in flight is dropped and the button is disabled, so one click is one write. If a request gets no usable answer (an expired Access sign-in looks like this to a background request), the page shows a message and leaves what was typed in place.

To run the admin locally without touching the real store: set `ADMIN_HOST=admin.localhost:8080` and point `NOW_STORE_URL` at a stand-in; leave `HOMELAB_BOT_NOTE_HOOK_URL` unset so nothing posts to Discord.

The old `kotlin-tutorial.michaellamb.dev/admin` and `/admin/projects` answer **301** to `/notes` and `/projects` on the admin host (query string kept); every other `/admin` request is a 404.

### Health

`GET /health` → `{"status":"ok","uptimeSeconds":N,"version":"..."}`

## Environment

All optional — widgets and admin degrade gracefully when unset.

| Variable | Used by | Default |
|---|---|---|
| `LETTERBOXD_USERNAME` | letterboxd widget | `michaellamb` |
| `STEAM_API_KEY`, `STEAM_ID` | steam widget | — (widget shows "not configured") |
| `UPTIME_KUMA_BASE_URL` | cluster widget | `https://status.michaellamb.dev` |
| `UPTIME_KUMA_STATUS_SLUG` | cluster widget | — (widget shows "not configured") |
| `GITHUB_USERNAME` | github widget | `michaellambgelo` |
| `GITHUB_TOKEN` | github widget | — (optional; raises API rate limit) |
| `NOW_STORE_URL` | recently-updated widget, admin | `https://now-store.michaellamb.dev` |
| `CF_ACCESS_CLIENT_ID`, `CF_ACCESS_CLIENT_SECRET` | recently-updated widget, admin | — (Cloudflare Access service token) |
| `HOMELAB_BOT_NOTE_HOOK_URL`, `NOTE_HOOK_SECRET` | admin — push new notes to homelab-bot (#general embed) | — (push is a no-op when unset) |
| `ADMIN_HOST` | admin portal hostname (port ignored) | — (portal layout off) |
| `CF_ACCESS_TEAM_DOMAIN`, `CF_ACCESS_AUD` | in-app Access token check on every admin route | — (check off) |
| `HOMELAB_BOT_STATUS_URL` | hub status dots (homelab-bot `/apps.json`) | — ("status unknown") |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | tracing — base URL of an OTLP/HTTP collector (`http://172.17.0.1:4318` reaches the node's Alloy from inside the container) | — (tracing off, nothing exported) |
| `NOTES_DB_PATH` | `/notes` SQLite file | `build/notes.db` (container: `/app/data/notes.db`) |
| `PROJECTS_DB_PATH` | Projects SQLite file (widget + admin) | `build/projects.db` (container: `/app/data/projects.db`) |

## Local development

```bash
./gradlew run            # start at localhost:8080
./gradlew test           # run all tests
./gradlew installDist    # produce build/install/kotlin-tutorial/
```
