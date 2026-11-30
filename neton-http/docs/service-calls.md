# Service addresses and buffered call budgets

```kotlin
val directory = ServiceAddressDirectory(dnsServiceAddresses("orders.internal"), freshness = 15.seconds)
val client = HttpClient.create { hostResolver = directory.resolverFor("orders.internal") }
val calls = ReliableHttpCalls(client, totalMillis = 2_000, attemptMillis = 700, maxInFlight = 16, maxAttempts = 2)
val response = calls.request(HttpClientRequest(HttpClientMethod.Get, "https://orders.internal/orders/1"))
```

Use a deployment-configured origin and attach the same outbound address policy that the client would use without discovery. The resolver is scoped to one host and does not replace the HTTP authority or the TLS peer name. Explicit empty answers replace old addresses. Failed refreshes are coalesced for a bounded interval; stale use defaults to off and never extends the original snapshot. The platform DNS resolver does not expose record TTLs, so freshness is local policy.

`resolverFor` only controls new connection attempts. To enforce removal on existing pools, use
`DiscoveredHttpClient(origin, directory, provider, addressPolicy)` with a deployment-configured
origin. Requests round-robin across the current addresses. Each address has its own client
pool; when a newer snapshot is observed, removed addresses stop receiving new leases. Old
requests and response streams can complete until the drain deadline, after which the pool
closes. Pool slots include both current and retiring clients. Wire the discovered client
into the application's shutdown lifecycle. Snapshot adoption is on demand; a lifecycle-owned
poller can call `refresh()` explicitly without sending a request.

Consul service registration is a separate opt-in lifecycle resource:
`ctx.lifecycle.register("orders", registration)`. Keep the agent client alive until after this
resource stops. Each process gets a separate instance ID. A TTL check is published critical
and renewed only after the listener is serving. During shutdown the worker stops renewing
before deregistration. If withdrawal cannot be acknowledged, the local status reports it;
the Consul TTL remains the fallback. Use a service-scoped credential, and use HTTPS except
for a trusted local agent.

The call wrapper fails fast if the logical operation limit is reached. It includes all attempts and backoff in the outer budget and respects a shorter request deadline. Automatic retries are opt-in and limited to bodyless GET, HEAD and OPTIONS on attempt timeout or HTTP 502/503/504, with jitter. Transport errors such as certificate rejection are not retried. Streams use the existing client directly; they are never replayed by this wrapper.

## Correlate a trusted HTTP hop

`httpTraceContext { immediatePeer -> ... }` installs request-scoped correlation. By default it
starts a new trace rather than trusting ingress headers. Match the transport peer against
deployment policy; never base this decision on `X-Forwarded-For`. A `traceparent` is never an
authentication or idempotency credential.

For an explicitly trusted, deployment-configured destination, use
`client.requestWithTraceToTrustedPeer(request)` with a client that cannot forward the headers to
another origin. The call creates an attempt span under the current server span, and the receiving
service can read its resulting parent via `currentHttpTrace()`. This propagates only the W3C
version `00` header; remote sampling flags, `tracestate`, and `baggage` are not forwarded. It is
not a span exporter and does not automatically instrument arbitrary clients or retry loops.
