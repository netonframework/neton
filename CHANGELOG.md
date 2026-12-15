# Changelog

All notable changes to Neton are documented here.

## 1.2.0-beta.1 — Unreleased

- Use Kotlin 2.5.0 and KSP 2.3.14. Rebuild Native consumers with the aligned compiler.
- Include neton-net, neton-doc, neton-durable and neton-saga in the BOM alongside the existing modules.
- Generate OpenAPI 3.2.1 from Controller bindings and serializers with six optional API annotations. KDoc export is opt-in. The development UI serves local Scalar assets.
- Use the Command migration entry point for read-only planning, structured errors and database migration locks.

- Bind plain Kotlin service clients to shared endpoints. Generate typed configuration specs with atomic validation and stable event contracts with KSP.
- Register each Durable subscriber once using class-level `@EventHandler("target.id")`. Move the previous method ID to the class, split distinct IDs into separate classes and retain wire names and versions. Keep `@Handler` for Net dispatch.
- Publish with the business transaction, reuse the original fan-out plan on retries and bound active payloads independently of permanent submission slots. The default lifetime identity limit remains 4,096 per database. Opt-in V084 keeps exact event identities and reclaims slots for fully confirmed, expired groups. Use a fenced full-store handoff for this profile.
- Keep the Durable HTTP result codec alive across suspension and allow longer deadlines for the extended capacity and result-only CI scenarios.

This minor release adds route lifecycle extension points to the standard HTTP
dispatcher. Existing route definitions keep their constructor and ABI.

- Register suspendable around interceptors at startup. An interceptor wraps
  the route handler after admission, authentication, authorization and rate
  limiting, and can short-circuit without invoking the handler. The continuation
  is single-use.
- Register read-only completion observers for matched routes. Observers see
  the dispatcher outcome, including rejections, failures and cancellation,
  without access to raw request data or the response body. Completion is not
  confirmation that a response was delivered or that a business transaction committed.
- Use global, route-group or method-and-template selectors. Extensions run in
  deterministic order, without runtime scanning or controller annotations.
- Harden HTTP access and error records: omit raw query parameters, record route
  templates instead of concrete paths, and use the resolved client address
  rather than trusting a forwarding header directly. Custom log consumers that
  depended on raw paths or query parameters must account for this change.
- Propagate cancellation during optional authentication on anonymous routes.

### Toolchain and platform changes

- Build with Kotlin 2.5.0. Native consumers must use a compiler that can read
  Kotlin 2.5 KLIBs. The macOS target is now Apple Silicon only.
- The optional [Service + Actor example](examples/service-actor/README.md) uses
  a composite build with the independent Actor A2 project.

All Framework modules, the Neton KSP processor and the BOM use the same
version. Publication and artifact-consumer verification are pending.

## 1.1.2 - 2026-11-09

- Published to Maven Central from `5124777a476d6676be8b7767bea85dc8ee53b3c6`
  after [all release gates passed](https://github.com/netonframework/neton/actions/runs/42532494358).
  All 79 coordinates, 345 payloads and 345 production signatures were read back
  from Central and matched the verified publication; digests are recorded in
  `tools/ci/releases/1.1.2-publication.json`.
- A fresh-cache public application resolved only Central dependencies, completed
  two Release builds and passed two 60-second healthy start/SIGTERM cycles with
  exit code zero and its listening port released after each shutdown.

- Upgrade the shared cryptography dependency to OpenSSL 4.1.0 through wrapper
  `4.1.0-1`, which restores Windows Kotlin/Native CRT compatibility. HTTP,
  WebSocket and TLS use the aligned `0.3.1` releases on IO `0.4.1`.
- Preserve the Framework's public API and Kotlin/KSP toolchain. All Framework
  modules, KSP and the BOM retain one coordinated version.
- Include signed Android AARs in the dependency-chain publication helper and
  reject unsigned AAR payloads with a regression test.
- Remove the database source directory's duplicate registration and reject
  duplicate entries in published archives, including otherwise valid signed
  source JARs. Runtime source and public APIs are unchanged.
- Require fresh platform, ABI and artifact-consumer evidence before publication.
  The existing HTTP soak on the previous baseline does not certify this upgrade.

## 1.1.1 - 2026-11-09

- Published to Maven Central from `223c5d4e29672840dab7425a32d1450fa7db8d30`
  after [all release gates passed](https://github.com/netonframework/neton/actions/runs/42508252042).
  All 79 coordinates were checked locally; 345 payloads and 345 production
  signatures were downloaded from Central and matched the verified publication.
  The public application also passed two builds and two graceful shutdown cycles
  against the actual 1.1.1 staging artifacts.

Maintenance release: no runtime implementation or public API changes from 1.1.0.
All Framework modules, KSP and the BOM share this version. Published protocol
dependencies, Kotlin 2.4.20 and KSP 2.3.12 remain unchanged.

- Pin and verify the published dependency baseline, including Maven metadata
  identity, checksums and source release revisions.
- Require HTTP/WebSocket regression execution on macOS ARM64, Linux x64,
  Linux ARM64 and Windows x64. Cross-build ARM64 tests on a supported compiler
  host, then verify and execute their binaries on native ARM64.
- Fix Windows WSS test fixture paths and add cancellation/shutdown regression
  cases and strict same-process repeated-test validation.
- Add a resource-bounded Linux HTTP soak harness with idle resource recovery,
  RSS trend and graceful shutdown checks. At publication its 24-hour run was still in progress;
  this release does not claim completed long-duration or performance certification.

## 1.1.0 — 2026-11-07

- Published to Maven Central from `3b9f8fe9fd8f5cfcc4bca9a10be0196efb89c025`
  after all release gates passed. Production signatures cover 79 coordinates.

A minor release: additive public API only, no behavior change for existing
applications. Dependencies, Kotlin 2.4.20 and KSP 2.3.12 are unchanged from 1.0.0.

- Add `RequestContext.query` (raw query string, empty by default) so
  authenticators can read credentials passed as query parameters, such as
  Gemini's `?key=`. `path` still excludes the query string.
- Add `Authenticator.unauthenticatedResponse` and `RawResponseException`: an
  authenticator can answer a failed authentication with its protocol's own
  error body instead of the `AUTH_REQUIRED` envelope. The default (null) keeps
  the envelope. Both additions are source and binary compatible.

## 1.0.0 — 2026-10-29

- Published to Maven Central from `e7a78204854464326ca878414968a96f4bdb2575`
  after all 19 release gates passed. Production signatures cover 79 coordinates.
  See the bilingual release notes and post-publication evidence in neton-docs.

- Upgrade sqlx4k from 1.16.0 to 1.17.0 and kotlinx-serialization from
  1.11.0 to 1.12.0. Keep the Kotlin compiler at 2.4.20 and KSP at 2.3.12.
  The dependency upgrade requires fresh native, database and artifact gates;
  previous candidate results do not certify this release commit.
- Use the project's OpenSSL 4 wrapper across HTTP/TLS, Security and Storage,
  preserving password-hash and SecretBox storage compatibility.

- Rename WebSocket packages from `neton.ws` to `neton.websocket`, including
  generated KSP references. Recompile consumers and update imports before 1.0.
- Extract `neton-ai` and its sample to https://github.com/netonframework/neton-ai.
  AI now has independent versions, ABI and release gates; it is not in the
  framework BOM. Existing beta26 artifacts remain unchanged.

- Storage DSL now uses `SourceOverrides`: null inherits, while false, empty
  strings and default paths override file values. Explicitly typed DSL helpers
  must change their receiver from `SourceConfig` to `SourceOverrides`.
  `StorageConfig.sources` entries are complete replacements; use `source { }`
  for partial overrides. This pre-freeze API change requires recompilation.
- Reject malformed storage configuration and duplicate names before merging;
  only absent configuration may select the default local storage.
- Drain accepted jobs before cancelling at the shutdown deadline; reject new
  scheduling and manual triggers once shutdown starts.
- Add explicit `RedisClient.setTyped<T>` and use it in `remember<T>`; preserve
  the raw `set(Any)` wire format. Corrupt values are misses without payload logs.
- Seal event codecs with the event bus, preserve serializer registrations on
  conflicts, and return registration snapshots. Stateless custom codecs retain
  source compatibility through the default `DomainEventCodec.seal()` method.
- Redact storage, Redis, database and AI configuration string representations.

These changes are included in stable 1.0.0, not in the historical beta26 artifacts.

## 1.0.0-beta26

This is a preview release, not the 1.0.0 stable API freeze approval.

- Fix Windows console-stop handling; verify release migration and two graceful
  stop cycles on macOS ARM64, Linux x64 and Windows x64.
- Replace process-global `SecurityContext` identity with request-bound
  `SecurityContext(context)`. The old security-package name is a deprecated
  type alias; singleton calls must migrate to request context or `@CurrentUser`.
- Require explicit opt-in for internal SQLx support APIs, experimental AI APIs
  and WebSocket engine SPI. Generated database code supplies its own opt-in.
- Redact SMTP credentials from default string representations.
- Move hyper4k and Ktor adapters outside the core repository and release gates.
- Add compiled API/ABI, source compatibility, native KSP incremental, signed
  candidate artifacts and pinned public `neton-app` acceptance gates.

Implementation candidate: `23e0b543e86f67b4bb0a6ba6c8dea8ee0e7e7e69`;
[complete candidate CI](https://github.com/netonframework/neton/actions/runs/40665694771).
Publication was built from that clean revision with `-PnetonVersion=1.0.0-beta26`.
The release bookkeeping commit changes only this changelog and the default version.

## 1.0.0-beta15

### Added

- **Dynamic gzip response compression.** When a request sends `Accept-Encoding:
  gzip` and the response is a compressible type (JSON, text, `+json`/`+xml`) over
  256 bytes and not already encoded, the hyper4k adapter gzip-compresses the body
  and sets `Content-Encoding: gzip` + `Vary: Accept-Encoding`. A request without
  `Accept-Encoding` is served uncompressed, unchanged. Compression is off when
  `http.enableCompression = false`. Encoding is done by the engine (Rust flate2,
  miniz_oxide backend), exposed through a new `hyper4k_gzip` FFI; requires
  `com.netonstream:hyper4k:0.8.0`. Validated end-to-end on Linux for both the
  handler-returns-a-value and handler-writes-the-body paths: a 3.8 KB JSON body
  compresses ~8.7× and round-trips byte-exact; no `Content-Encoding` without
  `Accept-Encoding`; bodies under the threshold stay uncompressed. This is what
  the arena's `json-comp` profile exercises.

Uses `com.netonstream:hyper4k:0.8.0` (adds `hyper4k_gzip`).

## 1.0.0-beta14

### Changed

- **JSON response encoding: bulk-append strings that need no escaping.** The
  envelope encoder appended field names and string values character by character,
  re-checking `StringBuilder` capacity on every character even when nothing needed
  escaping — a hotspot in dispatcher sampling. It now scans once for the first
  character that needs an escape and, when there is none (the overwhelming common
  case for field names and ASCII payloads), appends the whole string in a single
  bulk copy; only strings that actually contain an escape take the per-character
  path. Output is byte-identical (covered by the existing byte-identity test
  against kotlinx.serialization, including every escape character and non-ASCII).
  Clean-box A/B, two binaries differing only in this path, pool off, 4 interleaved
  rounds: on a 3.8 KB JSON payload, per-request CPU 239→199 µs (−17%) and
  throughput 6.9k→8.2k rps (+18%), every "after" round below every "before" round.
  Trivial bodies gain ~1% (their strings are a small fraction); the win scales
  with string content, so the JSON profiles benefit most.

Same `com.netonstream:hyper4k:0.7.0`.

## 1.0.0-beta13

### Changed

- **Request hot path: two confirmed reductions.** Both were found by sampling the
  dispatcher on a dedicated box and confirmed with clean end-to-end A/B (per-
  request CPU, interleaved rounds), with the gain matching the hotspot's sampled
  share:
  - HTTP method resolution no longer runs `uppercase()` + enum `valueOf` per
    request (match upper-case verbatim, fall back for odd casing). ~1.2%.
  - Query parameters are read by scanning the raw string; the full parameter map
    is built lazily only when something iterates it, instead of eagerly per
    request for `ArgsView`. ~5.7%. Cumulative ~7.6% on the 2-core bench; the
    arena will show the 64-core figure.

### Fixed

- Static files: `Accept-Encoding` q-values are honoured (`gzip;q=0` is a refusal);
  HEAD selects the same pre-compressed variant as GET; the read comes from the
  realpath the escape check validated. Large files (>256 KiB) stream from disk in
  bounded chunks instead of loading whole. Arena listeners are awaited to their
  bind before READY.
- The Ktor adapter fails to start when TLS is configured instead of silently
  serving cleartext.
- TLS can be configured through `http { tls { } }` and application.conf
  `[http.tls]`, not only by constructing HttpServerConfig directly.

Same `com.netonstream:hyper4k:0.7.0`.

## 1.0.0-beta12

### Added

- **TLS termination and ALPN.** `HttpServerConfig` gained a `TlsSettings(certificatePath,
  privateKeyPath, alpnProtocols)`; a listener with it set terminates TLS in the engine (rustls,
  already linked). ALPN negotiates per connection, so one listener serves HTTP/2 to clients that
  speak it and HTTP/1.1 to the rest. Verified end to end on Linux: real handshake, ALPN settling
  on h2, HTTP/1.1-only when configured.

- **Static file serving.** `staticFiles(urlPrefix, directory)` mounts a directory and
  `HttpContext.sendFile(path)` sends one file, both through the framework's own file handling:
  GET/HEAD, content type, ETag with `If-None-Match` → 304, single-range `206`/`416` with
  `If-Range`, and pre-compressed `.br`/`.gz` selection off `Accept-Encoding`. Path traversal,
  encoded `..`, symlink escape and dot files are refused; the cache is bounded and re-stats every
  request so it follows the disk. See `neton-http/docs/static-files.md` for the consistency
  boundary. Backed by a catch-all `{path...}` route; a more specific route still wins.

  Requires `com.netonstream:hyper4k:0.7.0`.

## 1.0.0-beta11

### Changed

- **The request path no longer pays for observability nothing consumes.** Every request built
  two `kotlin.time.Clock.System.now()` instants and ran the access-log record, even with access
  logging off and no `AccessLogWriter` bound — which is the arena's configuration. A pure-dispatch
  microbenchmark (no socket, no engine) put this at ~15% of dispatch CPU, with the two `Instant`
  allocations feeding the collector that dominates that path. The timestamps and the record are
  now skipped unless access logging is enabled or a writer is bound.

  Provably equivalent: when neither is present, `recordDispatch` already returned at its first
  line, so the timestamps it consumed were never observed. The trace context is still set on
  every request, so a handler that logs still carries its id. Same `com.netonstream:hyper4k:0.6.1`.

## 1.0.0-beta10

### Changed

- **Restores the request-path throughput that beta8/beta9 had lost on the arena's 64-core
  Linux runs.** On the arena hardware, per-request CPU on the persistent-connection `baseline`
  profile had climbed from ~69 µs (beta7) to ~108 µs (beta9); a same-day control on that
  hardware put the beta10 candidate back at ~68 µs. The regression only appeared under
  many-core, long-lived-connection load — macOS and a 4-core Linux box could not reproduce it,
  so the fix was validated on the arena machine itself rather than claimed from local numbers.

  Three allocations were removed from the bridge every request takes, all engine-side
  (`com.netonstream:hyper4k:0.6.1`):

  - The response-header block was sized one byte too long (a newline counted per line rather
    than between lines), so a correctly-sized copy ran on every response. It is now sized
    exactly and the copy is gone.
  - A single header lookup on an un-materialised header map allocated a temporary ByteArray for
    the name on every call. ASCII names are now compared against the String directly.
  - The Rust side owned the request by moving `method`/`uri` out of the parsed head and
    borrowing from them, instead of allocating three owned Strings for Kotlin to copy again.

  No change to routing, security, the header-map or percent-decode behaviour from beta9.

## 1.0.0-beta9

### Added

- **The engine terminates TLS.** `hyper4k` gained a TLS listener with ALPN, built on the rustls
  it already carried for the outbound client, so nothing new is linked in. The handshake runs on
  the connection's own task rather than in the accept loop, where one slow peer would stall every
  connection queued behind it. A certificate it cannot read is reported rather than started
  around.

### Changed

- **The security pipeline no longer runs for applications that configure no security.**
  `routing { }` binds a `RouteGroupSecurityConfigs` whenever an application.conf exists, with or
  without any `[[groups]]` in it, and the dispatcher read that binding as "security is installed".
  Every request of every application therefore went through the security path, which reads the
  whole request-header map — the map beta8 had just made lazy. An empty group map now counts as
  not installed, and the early exit no longer materialises the attribute map to remove a key
  almost nothing sets.

- **Response headers are built once instead of through a text round trip.** They were assembled
  into a `StringBuilder`, encoded to UTF-8, and parsed back on the Rust side into a
  `Vec<(String, String)>` whose only use was handing `&str`s to hyper — which copies them again.
  Kotlin now writes bytes directly, and Rust builds the `HeaderMap` straight from the byte
  slices. Header names and values are ASCII in practice, so the byte path is exact; anything
  wider falls back to real UTF-8 encoding rather than being truncated.

  Requires `com.netonstream:hyper4k:0.6.0`.

## 1.0.0-beta8

### Changed

- **Fewer allocations on the request path.** Two of them showed up in a flame graph of the
  HTTP Arena baseline; both are on the path every request takes.

  - `percentDecode` allocated an `ArrayList<Byte>` — one box per byte — and, for every
    ordinary character, a one-character `String` and a `ByteArray` to append it. A query
    like `?a=3&b=4` went through it four times, and nothing in it needs decoding. It now
    scans for `%` or `+` first and returns the same string when there is neither, and
    decodes over bytes rather than boxes when there is.

  - The parsed request-header map was built for every request. Dispatch reads one header
    on the way in (`X-Request-Id`), and the full map is only needed by the access log, the
    security pipeline, and a handler that reads headers itself — none of which most
    requests reach. `BufferedHttpRequest` now takes the block unparsed, with a
    transport-supplied single-header lookup; the map is materialised on first real use.
    On hyper4k that lookup scans the raw bytes and parses nothing.

  Measured on the arena entry (macOS/arm64, `wrk -t4 -c128`, eight interleaved runs):
  about +10% on baseline, winning five to seven rounds out of eight. The machine cannot
  resolve smaller differences than that.

  Requires `com.netonstream:hyper4k:0.5.0`.

## 1.0.0-beta7

### Fixed

- **Responses could be dropped, or delivered to the wrong request.** The engine has a fast path
  that lets a handler finishing inside the callback hand its response straight back instead of
  waking a channel, and it was gated on a thread-local *flag*. Any delivery that happened to run
  on that thread while the flag was set took the slot, whoever it belonged to: a coroutine
  resuming there for another request either lost its response — the caller discarded the failure
  return — or had it collected as the answer to the request being served.

  It went unnoticed because until 1.0.0-beta6 a normal response never used that path; it
  committed through the streaming channel. Writing complete responses inline put every request
  on it. The symptom in the HTTP Arena run was 78 client reconnects and a p99 of 27 ms on the
  otherwise idle latency-10k profile, against 288 µs before.

  The flag now carries the responder it belongs to, so the fast path is only taken for that
  request and everything else goes through its own channel. A delivery that still cannot be
  handed over is counted in `droppedResponses` rather than discarded — any value above zero is
  a bug, and it is now visible as a number instead of as unexplained tail latency.

  Requires `com.netonstream:hyper4k:0.4.0`.

## 1.0.0-beta6

### Changed

- **A complete response is written on the thread that already has the request.**
  `response.text()` / `response.json()` used to commit through hyper4k's response channel,
  and every channel write crosses to the engine's blocking write pool — 32 threads, shared
  by the whole process. A two-byte `"ok"` paid a thread hop and was capped at that pool's
  width. Only `stream { }` needs the channel; a complete body now goes back as one buffered
  response and the engine writes it inline.

  Measured on the HTTP Arena entry (macOS/arm64, `wrk -t4 -c128`, interleaved runs, medians):
  **50.1k to 102.7k req/s**, and the fixed build ran past a ceiling the previous one could
  not reach at all.

  Two things follow from the same change:

  - Responses with a known length now carry `Content-Length` instead of being chunked.
  - The engine's two cheap-request optimisations start working. `CoroutineStart.UNDISPATCHED`
    and the timeout that is only armed once a handler suspends were both dead: the channel
    write suspended on every request, so nothing ever completed inline. That is why disabling
    the request timeout used to look like a large win on its own — it was paying for a timer
    that only existed because of this hop.

  A redirect is a complete response too, so it no longer opens the channel either.

### Fixed

- Nothing in the request contract changes. The buffered and live paths already had to agree,
  and the conformance suites for both engines pass unchanged; the new
  `aCompleteBodyNeverOpensTheChannel` test pins the contract this release depends on.

## 1.0.0-beta5

### Changed

- **Fewer allocations per request on the buffered dispatch path.** Measured on the HTTP Arena
  entry (macOS/arm64, `wrk -t4 -c128`, medians of interleaved runs): 42.3k to 44.0k req/s, about
  +4%. Nothing about the request contract changes.
  - `BufferedHttpRequestView` used `by lazy(PUBLICATION)` for seven properties. Each one
    allocates a `Lazy` wrapper per request and reads it atomically, on an object that lives for
    one request and is touched by one coroutine. They are plain memoised fields now; the worst
    case is repeating a cheap computation instead of paying an allocation every time.
  - The access log built its eight-entry field map — and boxed four numbers — before calling
    `info()`, where the level filter lives. Under `level = "WARN"` every request paid for a line
    that was then discarded.
  - The logger and the CORS config were looked up in `NetonContext` on every request; both are
    resolved once in `bind()`.
  - The exact-route index was keyed by `"GET /path"`, so every lookup allocated its own key. It
    is keyed per method now.
  - `pathParams` and `attributes` were built eagerly for every request, including the routes and
    requests that never touch them.
  - `requestTraceId()` read the clock a second time and allocated an `IntRange` per request to
    draw a random number.

- **`Logger` gained `isEnabled(level)`** with a default of `true`, so callers can skip building
  fields for a line that will be filtered. Existing implementations are unaffected.

- The hyper4k engine moves to `com.netonstream:hyper4k:0.3.0`, which allows a request timeout of
  `0` to disable the per-request timeout wrapper. That wrapper costs two coroutine objects and
  their `JobSupport` state transitions on every request — about 19% of throughput in the same
  measurement. The default is unchanged at 30s; disabling it is a deployment choice for services
  that already have a timeout in front of them.

## 1.0.0-beta4

### Added

- **An outbound HTTP client on hyper4k.** `HttpClient.create { }` is served by
  `neton-http-hyper4k`, so a single `com.netonstream:neton` dependency now covers both
  directions: the server runs on hyper4k and so does the client. Server and client share one
  engine, and nothing pulls Ktor into a minimal application any more.

- **A shared client conformance suite** (`neton.http.conformance.HttpClientConformanceSuite`)
  with a scripted origin, run against the hyper4k client and both Ktor clients — 13 cases each,
  covering status/header/body fidelity, non-success handling, connection refusal, timeouts,
  streaming, flow cancellation and proxying.

- **A client capability model.** An engine declares what it supports; a capability whose
  conformance case is not overridden fails rather than silently passing. The hyper4k client
  declares `STREAMING_BODY`, `CANCELLATION` and `PROXY`.

- **`HttpClientProvider`** for modules that must build one client per runtime configuration
  (an AI gateway with per-channel proxies, for example) without depending on an engine
  themselves.

### Changed

- The hyper4k engine moves to `com.netonstream:hyper4k:0.2.0`, which adds the outbound client
  and HTTP proxy support (ABI 4.1).
- S3 storage goes through the borrowed `HttpClient` instead of its own Ktor engine.
- `neton-http-ktor` leaves the BOM. Choosing the maintenance engine is now a deliberate,
  versioned decision.

### Fixed

- **A missing engine is a readable compile error instead of `Unresolved reference`.** Both
  `http { }` and `HttpClient.create { }` have fallback overloads in the contract layer that
  name the dependency to add.
- **The startup banner and the `modules.loaded` log reported `1.0.0-beta1`** in every release
  since. `Neton.VERSION` was a hand-written constant nobody bumped; it is generated from the
  Gradle project version now, so it cannot drift again.
- **`./gradlew build` failed on the shared `posixMain` metadata compilation.** The scripted
  conformance origin referenced `sa_family_t` and `timeval` directly, and both differ in width
  and layout between macOS and Linux. They move behind `expect`/`actual` like `disableSigpipe`.
  Target-specific test tasks never compile that source set, which is why it passed locally.
- `com.netonstream:neton`'s POM description on Maven Central is the real project description
  rather than a placeholder.

## 1.0.0-beta3

### Added

- **`com.netonstream:neton` now ships an HTTP engine.** The aggregate pulled in `neton-http`,
  which is the abstraction only, so a one-line dependency did not actually compile: `http { }`
  is an extension supplied by an engine module and no engine was on the classpath. It now
  depends on `neton-http-hyper4k`, the Rust engine, so

  ```kotlin
  implementation("com.netonstream:neton:1.0.0-beta3")
  ```

  is enough to start a server.

- **Windows (`mingwX64`) support for the hyper4k engine.** `neton-http-hyper4k` had dropped the
  Windows target; it is back, so all five targets of the aggregate — macOS arm64/x64, Linux
  x64/arm64 and Windows x64 — carry an engine.

### Fixed

- **The startup banner and the `modules.loaded` log reported `1.0.0-beta1` in every release
  since.** `Neton.VERSION` was a hand-written constant and nobody bumped it. It is now generated
  from the Gradle project version, so it cannot drift again. The fix lands after 1.0.0-beta3 was
  published, so beta3 binaries still print `1.0.0-beta1`.

### Changed

- The hyper4k engine is resolved from Maven Central (`com.netonstream:hyper4k:0.1.1`) rather
  than from a sibling checkout. Build `hyper4k` from source with `-Phyper4k.local=true`.

## 1.0.0-beta2

### Fixed

- **`@Controller` routes were never registered in applications built against the published
  artifacts.** The framework called a stub `neton.core.generated.GeneratedInitializer` inside
  `neton-core` and relied on the application's KSP-generated object of the same name
  shadowing it at link time. That happens to work for source (project) dependencies and
  does not work for klibs resolved from Maven: the call binds to the stub, the generated
  routes are dead code, and every controller endpoint answers 404 with no error anywhere.
  Every application in this repository uses project dependencies, which is why it went
  unnoticed until the first standalone application was built against 1.0.0-beta1.

  Registration is now explicit. KSP generates `GeneratedInitializer` as a
  `neton.core.module.ModuleInitializer` and the application passes it in:

  ```kotlin
  Neton.run(args) {
      routing { }
      modules(GeneratedInitializer)   // neton.core.generated.GeneratedInitializer
  }
  ```

  Applications that already use module manifests (`modules(*GeneratedApplicationModules.modules)`)
  are unaffected. Startup now logs `routing.no_routes` when `routing { }` is installed but
  nothing registered a route, which is the symptom of forgetting the line above.

### Changed

- The `neton.core.generated.GeneratedInitializer` stub was removed from `neton-core`; the
  name is now owned entirely by the application's generated code.

## 1.0.0-beta1

First public beta. The framework core (HTTP, routing, security, database, logging,
KSP codegen) is exercised by a real multi-module backend and its admin frontends,
so this release focuses on hardening the public surface rather than adding features.

### Fixed

- Publishing collapsed every Kotlin/Native target publication onto the root artifact id, so a
  full publish overwrote `neton-core` with whichever target was published last and the root
  Gradle module metadata lost its `available-at` links. Target publications keep their own
  artifact ids again.
- The MinGW C bridge (`posixenv`) can now be cross-compiled on macOS and Linux with `clang`
  and the msys2 sysroot that Kotlin/Native already downloads, so a single host can produce
  every target and the root publication. Windows still builds natively.
- **`@RateLimit` never limited anything.** The only enforcement point lived in
  `DefaultRequestEngine.processRequest`, which the HTTP adapter never calls — it
  dispatches the KSP-generated `RouteDefinition.handler` directly. The annotation,
  its KSP metadata, the interceptor and the Redis/local stores all existed while no
  request was ever checked. Enforcement now runs on the live dispatch path through
  the new `RateLimitGate` core interface, after authentication and before the handler.
  Anyone relying on `@RateLimit` for brute-force protection was unprotected before
  this release.
- **`@Cacheable` / `@CachePut` / `@CacheEvict` could not be used at all.** The
  annotations, the KSP weaving and the L1+L2 implementation shipped, but nothing ever
  bound a `CacheManager`: there was no `CacheComponent` and no `cache { }` DSL, so the
  generated code failed and pointed at a DSL that did not exist. `@CacheEvict` also
  generated `getCache<Any?>(...)`, which never compiled.
- **`redis.conf` values were silently discarded.** `keyPrefix` was omitted from the
  DSL/file merge entirely; `port` used a condition that ignored the file value; and
  `host` was compared with `ifBlank`, which never matches because the default host is
  not blank. Configuring any of the three only in `redis.conf` had no effect.
- **Cache and lock keys could collide across different requests.** The generated key
  expression reads `HandlerArgs`, which holds path and query values only. Body, header,
  cookie, form and injected parameters all resolved to `null`, so two requests differing
  only in those would share one key and `@Cacheable` could return one caller's response
  to another. Key templates also silently resolved unknown placeholders to an empty
  string, so the documented `{user.id}` form produced a constant key. Keys also used the
  Kotlin parameter name while binding uses the alias, so `@PathVariable("id") userId`
  made `{userId}` resolve to nothing and `{id}` — the name actually present at runtime —
  fail validation. All of these are now compile errors naming the offending parameter and
  the usable alternatives.
- **`@Cacheable` / `@Lock` on a non-route method compiled but never ran.** Weaving happens
  in the generated route handler, so these annotations were silently dropped both on Logic
  or service classes and on plain helper methods inside a `@Controller`. KSP now rejects
  both, pointing at `LockManager.withLock` / `CacheManager` for explicit use.
- **`redis { }` could not override `redis.conf`.** The merge inferred "the DSL set this"
  by comparing against the default value, so `redis { port = 6379 }` lost to a file
  setting 6380, and `debug` was combined with `or` — `debug = false` could not turn off
  a file's `debug = true`. Both layers now model "unset" as `null` (`RedisSettings`),
  giving a real DSL > file > default precedence. `password` is nullable in its own right,
  so it additionally tracks assignment and `redis { password = null }` clears a file value.
- Startup called `RequestEngine.setAuthenticationContext` on every boot into a method
  whose only implementation was an empty body.

### Changed

- `HmacSha256` moved from `neton.security.internal` to `neton.security.crypto` and is
  now public, alongside `Sha256`, `SecretBox` and `PasswordHasher`. `signForPassword`
  is folded into `sign`. Downstream code no longer has to import an internal package
  to sign a request.
- `CacheManager` gained type-agnostic `evict(name, key)` / `evictAll(name)`. L1 is
  sharded per value type while L2 is keyed by cache name, so evicting through one type
  would otherwise clear L2 and leave another type's L1 entry stale.
- `RequestEngine` is now a route registry: `processRequest` and
  `setAuthenticationContext` were removed from the interface. Request dispatch belongs
  to the HTTP adapter.
- `@Cacheable` / `@CachePut` on a `Unit`- or `Nothing`-returning function is a compile
  error rather than a warning, matching the cache spec.
- `redis { }` now takes a `RedisSettings` receiver (nullable fields) instead of
  `RedisConfig`. Existing `redis { host = "..."; port = ... }` blocks are unaffected;
  `RedisConfig` remains the resolved runtime type.

### Removed

- The unreachable dispatch chain in `neton-routing` (route matching, parameter
  binding, response serialization, error mapping). It carried a pattern validator that
  always returned true, a body binder that threw for any non-`String` type, hand-rolled
  JSON that did not escape keys, and demo strings in a fallback handler.
- `MockSecurityBuilder` (accepted authenticator registrations, then reported security
  as disabled — fail-open), `MockHttpAdapter` (reported a successful start without
  listening on a port) and `MockRedisConnection` (in-memory fake Redis). All three were
  public and unused. `MockRequestEngine` remains for lifecycle tests.
- The empty `neton-http-hyper4k/` directory, which was never part of the build.

### Added

- A single entry coordinate, `com.netonstream:neton`, that depends on `neton-core`,
  `neton-logging`, `neton-http` and `neton-routing` and exports `neton-bom` constraints. One
  versioned line gives a runnable service; every other module is then added without a
  version and resolves to the same release. `neton-bom` is also published on its own.
- `cache { }` DSL and `config/cache.conf` (`[caches.<name>]`) with fail-fast parsing:
  unknown codec, non-numeric `ttlMs`/`maxSize` and non-boolean flags are rejected
  rather than silently replaced by defaults. Installing `cache { }` without `redis { }`
  fails at startup instead of degrading to an L1-only cache that behaves differently
  per instance.
- `examples/cache-demo`, covering all three cache annotations.
- Concurrency-safe write primitives in `neton-database`, replacing hand-written SQL
  for cases where read-modify-write is incorrect rather than merely slow:
  - `UpdateScope.increment(prop, delta)` / `decrement(prop, delta)` render
    `col = col + ?` (delta bound as a parameter). Combined with `where { }` this is a
    CAS — a guard that does not hold yields an affected-row count of `0`. Covers
    counter bumps and balance deduction; guards that compare two columns are still
    out of reach (see Known gaps).
- Tests for previously untested areas. `neton-ksp` gets its first: 22 unit tests for key
  source resolution plus 15 that run `kotlinc` + KSP over fixtures and assert the
  diagnostics actually fail the build and that the generated handler hashes the binding
  name. Elsewhere: rate-limit enforcement (8), cache DSL and config parsing (10), the
  Redis three-layer config precedence (18, replacing an empty placeholder test file), and
  the atomic UPDATE primitives (8).

### Platform support

| Module | macosArm64 | macosX64 | linuxX64 | linuxArm64 | mingwX64 |
|---|---|---|---|---|---|
| neton-core, -logging, -http, -routing, -security, -redis, -cache, -validation, -storage, -jobs, -ai | ✅ | ✅ | ✅ | ✅ | ✅ |
| neton-database | ✅ | ❌ | ✅ | ✅ | ✅ |
| neton-ksp | JVM (compiler plugin) | | | | |

`neton-database` has no `macosX64` target because its driver, sqlx4k, publishes no
`macosX64` artifact. Intel Macs can use every other module; database work needs Apple
Silicon, Linux or Windows. As a consequence `./gradlew allTests` fails while resolving
`examples/backend-app` for `macosX64` — run `./gradlew macosArm64Test` on Apple Silicon.

### Known gaps

- There is no idempotent-insert API. `insertOrIgnore` was implemented and then withheld
  from this release: `ON CONFLICT DO NOTHING` expresses it exactly on PostgreSQL and
  SQLite, but MySQL has no equivalent that both avoids swallowing non-duplicate errors
  and reports its outcome unambiguously — `ON DUPLICATE KEY UPDATE` signals through
  affected rows, which `CLIENT_FOUND_ROWS` reports as `1` for a duplicate too. Shipping it
  on two of three dialects would freeze a partial method into the 1.0 ABI, so it waits for
  an integration test against a real MySQL server. Use raw SQL through `DbContext` for now.
- KSP diagnostics are covered by compile fixtures, but the wider generated surface
  (routing, entity tables, logic wiring) still has no generated-code assertions.
- `@Cacheable` / `@Lock` are woven only into `@Controller` route handlers. This is now
  rejected at compile time rather than ignored, but the annotations still cannot be used
  on a Logic or service class.
- Cache and lock keys can only be built from path and query parameters. Handlers whose
  identity depends on the request body must cache inside the Logic layer instead.
- `@Logic` skips constructor parameters that have default values. An optional dependency
  written as `redis: RedisClient? = null` is never injected, even when the binding
  exists.
- The database DSL cannot express aggregate projections, `SELECT … FOR UPDATE`, sequence
  reads, or `UPSERT` variants that update the conflicting row (`DO UPDATE SET`). Its
  predicates also compare a column against a bound value only, never against another
  column, so a guard such as `used_count < max_uses` still needs raw SQL through
  `DbContext`. Atomic increment and conflict-skipping insert are covered — see Added.
- The TOML parser does not support arrays, so list-valued config (for example CORS
  origins) must be set through the DSL.
