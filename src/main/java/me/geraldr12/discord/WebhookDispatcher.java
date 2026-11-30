package me.geraldr12.discord;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Best-effort, in-memory delivery. A successful offer means admission, not delivery.
 * Queue capacity includes the active/retrying entry. Deduplication is channel-local;
 * pending identities never expire or get evicted, even while waiting for a retry.
 * Completed identities expire after the TTL and may be evicted earlier for capacity.
 * Neither payloads, endpoint URIs nor transport exceptions are logged or exposed.
 */
public final class WebhookDispatcher implements AutoCloseable {
    public enum Channel { PUBLIC, PRIVATE }

    private final Object lock = new Object();
    private final EnumMap<Channel, URI> endpoints = new EnumMap<>(Channel.class);
    private final ArrayDeque<Entry> queue = new ArrayDeque<>();
    private final LinkedHashMap<Identity, Seen> identities = new LinkedHashMap<>();
    private final int capacity;
    private final int dedupCapacity;
    private final int maxRetries;
    private final Duration timeout;
    private final long baseBackoffNanos;
    private final long maxBackoffNanos;
    private final long dedupTtlNanos;
    private final ScheduledThreadPoolExecutor worker;
    private final HttpClient client;
    private boolean closed;
    private boolean running;
    private ScheduledFuture<?> scheduled;
    private CompletableFuture<HttpResponse<Void>> inflight;

    public WebhookDispatcher(Map<Channel, URI> endpoints, int capacity, Duration timeout,
                             int maxRetries, Duration baseBackoff, Duration maxBackoff,
                             Duration dedupTtl, int dedupCapacity) {
        if (endpoints == null || capacity < 1 || dedupCapacity < 1 || maxRetries < 0
                || timeout == null || timeout.isNegative() || timeout.isZero()
                || baseBackoff == null || baseBackoff.isNegative()
                || maxBackoff == null || maxBackoff.isNegative()
                || dedupTtl == null || dedupTtl.isNegative()) {
            throw new IllegalArgumentException("Invalid dispatcher configuration");
        }
        for (Map.Entry<Channel, URI> endpoint : endpoints.entrySet()) {
            if (endpoint.getKey() == null || !validEndpoint(endpoint.getValue())) {
                throw new IllegalArgumentException("Invalid webhook endpoint");
            }
            this.endpoints.put(endpoint.getKey(), endpoint.getValue());
        }
        this.capacity = capacity;
        this.dedupCapacity = dedupCapacity;
        this.timeout = timeout;
        this.maxRetries = maxRetries;
        this.baseBackoffNanos = nanos(baseBackoff);
        this.maxBackoffNanos = nanos(maxBackoff);
        this.dedupTtlNanos = nanos(dedupTtl);
        this.client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                // Avoid ambient proxies; local HTTP exceptions must remain local.
                .proxy(new java.net.ProxySelector() {
                    @Override
                    public java.util.List<java.net.Proxy> select(URI uri) {
                        return java.util.List.of(java.net.Proxy.NO_PROXY);
                    }

                    @Override
                    public void connectFailed(URI uri, java.net.SocketAddress address,
                                              java.io.IOException failure) {
                        // Deliberately no logging of endpoints or transport failures.
                    }
                })
                .build();
        this.worker = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "stonks-webhook-dispatcher");
            thread.setDaemon(true);
            return thread;
        });
        worker.setRemoveOnCancelPolicy(true);
        worker.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        worker.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    private static boolean validEndpoint(URI uri) {
        if (uri == null || uri.isOpaque() || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || uri.getPort() > 65535 || uri.getPort() == 0) return false;
        if ("https".equalsIgnoreCase(uri.getScheme())) return true;
        if (!"http".equalsIgnoreCase(uri.getScheme())) return false;
        String host = uri.getHost();
        return "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
    }

    private static long nanos(Duration duration) {
        try { return duration.toNanos(); }
        catch (ArithmeticException ignored) { return Long.MAX_VALUE; }
    }

    /** Nonblocking admission only; malformed, disabled, duplicate or full offers return false. */
    public boolean offer(Channel channel, String eventKey, String json) {
        try {
            if (channel == null || eventKey == null || eventKey.isBlank() || json == null) return false;
            synchronized (lock) {
                if (closed || !endpoints.containsKey(channel) || queue.size() >= capacity) return false;
                expireCompleted(System.nanoTime());
                Identity identity = new Identity(channel, eventKey);
                if (identities.containsKey(identity)) return false;
                if (identities.size() >= dedupCapacity && !evictCompleted()) return false;
                Seen seen = new Seen();
                identities.put(identity, seen);
                queue.addLast(new Entry(identity, json, seen));
                if (!running) {
                    running = true;
                    if (!schedule(0)) return false;
                }
                return true;
            }
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void expireCompleted(long now) {
        identities.values().removeIf(seen -> !seen.pending && now - seen.completedAt >= dedupTtlNanos);
    }

    private boolean evictCompleted() {
        Iterator<Seen> iterator = identities.values().iterator();
        while (iterator.hasNext()) {
            if (!iterator.next().pending) {
                iterator.remove();
                return true;
            }
        }
        return false;
    }

    // Called under lock. Only one dispatch/retry task, or one active request with
    // its watchdog, can exist. Canceled tasks are removed immediately.
    private boolean schedule(long delayNanos) {
        try {
            scheduled = worker.schedule(this::send, delayNanos, TimeUnit.NANOSECONDS);
            return true;
        } catch (RuntimeException ignored) {
            // Rejection must not escape an offer or retain pending identities forever.
            queue.clear();
            identities.clear();
            running = false;
            scheduled = null;
            return false;
        }
    }

    private void send() {
        Entry entry;
        synchronized (lock) {
            scheduled = null;
            if (closed) return;
            entry = queue.peekFirst();
            if (entry == null) {
                running = false;
                return;
            }
        }
        // Request construction and all HTTP initiation happen on the daemon worker,
        // outside the admission lock. Callers never perform HTTP work.
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoints.get(entry.identity.channel))
                    .timeout(timeout)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(entry.json))
                    .build();
            CompletableFuture<HttpResponse<Void>> future = client.sendAsync(request,
                    HttpResponse.BodyHandlers.discarding());
            synchronized (lock) {
                if (closed) {
                    future.cancel(true);
                    return;
                }
                inflight = future;
                // HttpRequest.timeout may stop applying after response headers.
                // Bound the entire body-discarding operation, without a shared
                // global timeout scheduler or accumulating delayed futures.
                try {
                    scheduled = worker.schedule(() -> future.cancel(true), nanos(timeout), TimeUnit.NANOSECONDS);
                } catch (RuntimeException ignored) {
                    future.cancel(true);
                }
            }
            future.whenComplete((response, failure) -> complete(entry, response, failure));
        } catch (RuntimeException ignored) {
            complete(entry, null, null);
        }
    }

    private void complete(Entry entry, HttpResponse<Void> response, Throwable failure) {
        synchronized (lock) {
            if (closed || queue.peekFirst() != entry) return;
            inflight = null;
            if (scheduled != null) scheduled.cancel(false);
            scheduled = null;
            int status = response == null ? 0 : response.statusCode();
            boolean retryable = failure != null || response == null || status == 429 || status >= 500;
            if (retryable && entry.retries < maxRetries) {
                long delay = exponentialBackoff(entry.retries);
                if (status == 429) delay = Math.max(delay, retryAfter(response));
                entry.retries++;
                schedule(Math.min(delay, maxBackoffNanos));
                return;
            }
            queue.removeFirst();
            entry.seen.pending = false;
            entry.seen.completedAt = System.nanoTime();
            if (queue.isEmpty()) running = false;
            else schedule(0);
        }
    }

    private long exponentialBackoff(int retries) {
        long delay = Math.min(baseBackoffNanos, maxBackoffNanos);
        for (int i = 0; i < retries && delay < maxBackoffNanos; i++) {
            if (delay == 0) return 0;
            delay = delay > maxBackoffNanos / 2 ? maxBackoffNanos : delay * 2;
        }
        return delay;
    }

    private long retryAfter(HttpResponse<Void> response) {
        String value = response.headers().firstValue("Retry-After").orElse("").trim();
        // Body is deliberately discarded; Discord JSON retry_after is optional.
        if (value.length() > 128 || value.isEmpty()) return 0;
        try {
            double seconds = Double.parseDouble(value);
            if (Double.isFinite(seconds) && seconds >= 0) {
                return (long) Math.min(seconds * 1_000_000_000d, maxBackoffNanos);
            }
        } catch (NumberFormatException ignored) {
            // An HTTP date is the other standard representation.
        }
        try {
            Instant date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(Instant.now(), date);
            return delay.isNegative() ? 0 : Math.min(nanos(delay), maxBackoffNanos);
        } catch (RuntimeException ignored) {
            return 0;
        }
    }

    int queuedCount() {
        synchronized (lock) { return queue.size(); }
    }

    /** Cancels local work immediately; requests already received cannot be recalled. */
    @Override
    public void close() {
        CompletableFuture<?> active;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            if (scheduled != null) scheduled.cancel(false);
            scheduled = null;
            active = inflight;
            inflight = null;
            queue.clear();
            identities.clear();
            running = false;
        }
        // HttpClient.close() waits; shutdownNow() explicitly does not.
        try {
            if (active != null) active.cancel(true);
        } finally {
            try { worker.shutdownNow(); }
            finally { client.shutdownNow(); }
        }
    }

    private static final class Identity {
        private final Channel channel;
        private final String key;

        private Identity(Channel channel, String key) {
            this.channel = channel;
            this.key = key;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Identity identity && channel == identity.channel && key.equals(identity.key);
        }

        @Override
        public int hashCode() { return 31 * channel.hashCode() + key.hashCode(); }
        // Intentionally inherit Object.toString(): never expose arbitrary event keys.
    }

    private static final class Seen {
        private boolean pending = true;
        private long completedAt;
    }

    private static final class Entry {
        private final Identity identity;
        private final String json;
        private final Seen seen;
        private int retries;

        private Entry(Identity identity, String json, Seen seen) {
            this.identity = identity;
            this.json = json;
            this.seen = seen;
        }
    }
}
