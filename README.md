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
| `GET /metrics` | Prometheus scrape target (Micrometer) |
| `GET /archive`, `GET /archive/{name}` | Type-safe routing from `@Resource` classes — filters decoded into a constructor, not read from `call.parameters` |
| `GET /htmx` | The same interaction as the home page's Run buttons, with no hand-written JavaScript |
| `GET /htmx/chapter/{name}` | The HTML fragment `/htmx` swaps in |
| `GET /signage` | Full-page TV view of the /now digest, cast by homelab-bot |
| `GET /stream/now` | The /now digest over Server-Sent Events, fed by a cold `Flow` |
| `GET /ws/now` | The WebSocket sibling of `/stream/now` |
| `POST /demo-auth/token`, `GET /demo-auth/decode`, `GET /demo-auth/whoami` | Mint, decode and present a demo JWT. These routes protect nothing — the real `/admin` gate is Cloudflare Access |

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
| `GET /tour/context-parameters` | context parameters (on by default since Kotlin 2.4) — implicit, named dependencies for a call tree |
| `GET /tour/reflection` | `KClass`, `memberProperties`, callable references |
| `GET /tour/java-interop` | platform types (`String!`), `@JvmStatic`/`@JvmOverloads` |

The beginner and intermediate sections track the chapters of the official
[Kotlin tour](https://kotlinlang.org/docs/kotlin-tour-welcome.html); the rest are extras this service adds on top.

### CRUD (`/notes`)

Persisted to SQLite via Exposed (`NOTES_DB_PATH`, default `build/notes.db`); notes survive restarts.

| Method | Path | |
|---|---|---|
| GET | `/notes` | list |
| GET | `/notes/{id}` | fetch one |
| POST | `/notes` | create — body `{"title":"...","body":"..."}` |
| PUT | `/notes/{id}` | partial update — body `{"title":"...","body":null}` |
| DELETE | `/notes/{id}` | delete |

### Widgets (`/widgets/*`)

Server-rendered HTML fragments consumed by the blog's `/now.html` and `/cluster.html`. Each demonstrates one Kotlin feature; all sit behind a 60s in-memory TTL cache.

| Endpoint | Renders | Kotlin idea |
|---|---|---|
| `GET /widgets/letterboxd` | last 4 films from Letterboxd RSS | kotlinx.html, XML parsing, regex |
| `GET /widgets/steam` | last 5 recently-played games, with cover art linking to the Steam store | data-class Jackson DTOs |
| `GET /widgets/cluster` | Uptime Kuma service status | structured concurrency (parallel `async`) |
| `GET /widgets/github` | commits in last 24h, grouped by repo | `java.time` windows, `groupBy` |
| `GET /widgets/recently-updated` | curated feed from the now-store Worker | object as HTTP service client |
| `GET /widgets/projects` | curated Projects list for the blog's `/about`, from the local `projects.db` | suspended Exposed transactions |
| `GET /widgets/now.json` | JSON aggregation of every /now section (consumed by homelab-bot) | `coroutineScope { async }` fan-out |

Unconfigured widgets degrade to a non-fatal "not configured" / "unavailable" fragment, so the rest of the app keeps working.

### Admin (`/admin`)

Publish/delete entries for the "Recently updated" feed (and `/admin/projects` for the Projects list). Gated at the edge by **Cloudflare Access** (email one-time-PIN) and in-app by verifying Access's `Cf-Access-Jwt-Assertion` token; open locally for dev. Writes are proxied to the now-store Worker with the Access service token.

The same forms are also served on the admin host (`ADMIN_HOST`, i.e. `admin.michaellamb.dev`) as `/notes` and `/projects`, with a hub at `/` linking every admin tool. Locally: `ADMIN_HOST=admin.localhost ./gradlew run`, then open `http://admin.localhost:8080/`.

| Method | Path | |
|---|---|---|
| GET | `/admin` | form listing current entries |
| POST | `/admin/entries` | publish — form fields `body`, `url?`, `expiry` (`today`/`day`/`week`) |
| POST | `/admin/entries/{id}/delete` | delete an entry |
| GET | `/admin/projects` | Projects form; `?edit=<id>` pre-fills it |
| POST | `/admin/projects` | create a project |
| POST | `/admin/projects/{id}/update` | update a project |
| POST | `/admin/projects/{id}/delete` | delete a project |
| POST | `/admin/projects/{id}/move` | reorder (▲/▼) |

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

## Local development

```bash
./gradlew run            # start at localhost:8080
./gradlew test           # run all tests
./gradlew installDist    # produce build/install/kotlin-tutorial/
```
