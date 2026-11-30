# Service addresses and buffered call budgets

```kotlin
val directory = ServiceAddressDirectory(dnsServiceAddresses("orders.internal"), freshness = 15.seconds)
val client = HttpClient.create { hostResolver = directory.resolverFor("orders.internal") }
val calls = ReliableHttpCalls(client, totalMillis = 2_000, attemptMillis = 700, maxInFlight = 16, maxAttempts = 2)
val response = calls.request(HttpClientRequest(HttpClientMethod.Get, "https://orders.internal/orders/1"))
```

Use a deployment-configured origin and attach the same outbound address policy that the client would use without discovery. The resolver is scoped to one host and does not replace the HTTP authority or the TLS peer name. Explicit empty answers replace old addresses. Failed refreshes are coalesced for a bounded interval; stale use defaults to off and never extends the original snapshot. The platform DNS resolver does not expose record TTLs, so freshness is local policy.

The current directory only controls new connection attempts. It does not retire existing pooled connections, implement subscriptions, or register instances. The caller owns the original client and closes it through the application lifecycle.

The call wrapper fails fast if the logical operation limit is reached. It includes all attempts and backoff in the outer budget and respects a shorter request deadline. Automatic retries are opt-in and limited to bodyless GET, HEAD and OPTIONS on attempt timeout or HTTP 502/503/504, with jitter. Transport errors such as certificate rejection are not retried. Streams use the existing client directly; they are never replayed by this wrapper.
