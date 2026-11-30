package me.geraldr12.discord;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static me.geraldr12.discord.WebhookDispatcher.Channel.PRIVATE;
import static me.geraldr12.discord.WebhookDispatcher.Channel.PUBLIC;
import static org.junit.jupiter.api.Assertions.*;

class WebhookDispatcherTest {
    private final List<WebhookDispatcher> dispatchers = new ArrayList<>();
    private HttpServer server;
    private ExecutorService serverExecutor;

    @AfterEach
    void cleanup() {
        dispatchers.forEach(WebhookDispatcher::close);
        if (server != null) server.stop(0);
        if (serverExecutor != null) serverExecutor.shutdownNow();
    }

    private URI serve(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverExecutor = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "webhook-test-server");
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(serverExecutor);
        server.createContext("/hook", handler);
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/hook");
    }

    private WebhookDispatcher dispatcher(URI uri, int capacity, Duration timeout,
                                         int retries, Duration base, Duration cap,
                                         Duration ttl, int identities) {
        WebhookDispatcher dispatcher = new WebhookDispatcher(Map.of(PUBLIC, uri, PRIVATE, uri),
                capacity, timeout, retries, base, cap, ttl, identities);
        dispatchers.add(dispatcher);
        return dispatcher;
    }

    private WebhookDispatcher dispatcher(URI uri) {
        return dispatcher(uri, 8, Duration.ofSeconds(2), 2, Duration.ofMillis(40),
                Duration.ofMillis(180), Duration.ofSeconds(5), 16);
    }

    private static void reply(HttpExchange exchange, int status) throws IOException {
        exchange.getRequestBody().readAllBytes();
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "condition did not become true");
    }

    @Test
    void postsJsonAndSerializesBothChannels() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        List<String> bodies = new CopyOnWriteArrayList<>();
        List<String> methods = new CopyOnWriteArrayList<>();
        List<String> types = new CopyOnWriteArrayList<>();
        URI uri = serve(exchange -> {
            maximum.accumulateAndGet(active.incrementAndGet(), Math::max);
            methods.add(exchange.getRequestMethod());
            types.add(exchange.getRequestHeaders().getFirst("Content-Type"));
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            try { Thread.sleep(40); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            active.decrementAndGet();
            reply(exchange, 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        assertTrue(dispatcher.offer(PUBLIC, "first", "{\"content\":\"hello\"}"));
        assertTrue(dispatcher.offer(PRIVATE, "second", "{}"));
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(List.of("{\"content\":\"hello\"}", "{}"), bodies);
        assertEquals(List.of("POST", "POST"), methods);
        assertTrue(types.stream().allMatch(type -> type.startsWith("application/json")));
        assertEquals(1, maximum.get());
    }

    @Test
    void retries429WithDelayAndCapsRetryAfter() throws Exception {
        List<Long> requests = new CopyOnWriteArrayList<>();
        URI uri = serve(exchange -> {
            requests.add(System.nanoTime());
            exchange.getResponseHeaders().set("Retry-After", "3600");
            reply(exchange, requests.size() == 1 ? 429 : 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        assertTrue(dispatcher.offer(PUBLIC, "rate-limited", "{}"));
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(2, requests.size());
        long delay = TimeUnit.NANOSECONDS.toMillis(requests.get(1) - requests.get(0));
        assertTrue(delay >= 150, "retry must respect capped delay");
        assertTrue(delay < 2500, "untrusted Retry-After must be capped");
    }

    @Test
    void numericFractionalRetryAfterIsRespected() throws Exception {
        List<Long> requests = new CopyOnWriteArrayList<>();
        URI uri = serve(exchange -> {
            requests.add(System.nanoTime());
            exchange.getResponseHeaders().set("Retry-After", "0.12");
            reply(exchange, requests.size() == 1 ? 429 : 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        dispatcher.offer(PUBLIC, "fractional", "{}");
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(2, requests.size());
        assertTrue(TimeUnit.NANOSECONDS.toMillis(requests.get(1) - requests.get(0)) >= 100);
    }

    @Test
    void invalidRetryAfterFallsBackToCappedExponentialBackoff() throws Exception {
        List<Long> requests = new CopyOnWriteArrayList<>();
        URI uri = serve(exchange -> {
            requests.add(System.nanoTime());
            exchange.getResponseHeaders().set("Retry-After", "not-a-date");
            reply(exchange, 429);
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 1, Duration.ofSeconds(1), 3,
                Duration.ofMillis(60), Duration.ofMillis(180), Duration.ZERO, 1);
        dispatcher.offer(PUBLIC, "exponential", "{}");
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(4, requests.size());
        for (int i = 1; i < requests.size(); i++) {
            long elapsed = TimeUnit.NANOSECONDS.toMillis(requests.get(i) - requests.get(i - 1));
            assertTrue(elapsed >= new long[] {0, 50, 100, 150}[i], "retry occurred too early");
            assertTrue(elapsed < 2500, "retry was not bounded");
        }
    }

    @Test
    void dateRetryAfterAndRetryBudgetAreBounded() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        URI uri = serve(exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().set("Retry-After", ZonedDateTime.now(java.time.ZoneOffset.UTC)
                    .plusHours(1).format(DateTimeFormatter.RFC_1123_DATE_TIME));
            reply(exchange, 429);
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        dispatcher.offer(PUBLIC, "limited", "{}");
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(3, requests.get());
    }

    @Test
    void retriesServerFailureButDropsPermanentClientFailure() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        URI uri = serve(exchange -> reply(exchange, requests.incrementAndGet() < 3 ? 503 : 400));
        WebhookDispatcher dispatcher = dispatcher(uri);
        dispatcher.offer(PUBLIC, "failure", "{}");
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(3, requests.get());
        Thread.sleep(250);
        assertEquals(3, requests.get());
    }

    @Test
    void timeoutDropsAndFreesActiveSlot() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            arrived.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            try { reply(exchange, 204); } catch (IOException ignored) { exchange.close(); }
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 1, Duration.ofMillis(250), 0,
                Duration.ofMillis(20), Duration.ofMillis(50), Duration.ofSeconds(1), 2);
        try {
            assertTrue(dispatcher.offer(PUBLIC, "timeout", "{}"));
            assertTrue(arrived.await(2, TimeUnit.SECONDS));
            await(() -> dispatcher.queuedCount() == 0);
            assertTrue(dispatcher.offer(PUBLIC, "next", "{}"));
        } finally { release.countDown(); }
    }

    @Test
    void timeoutAlsoBoundsStalledResponseBody() throws Exception {
        CountDownLatch headersSent = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(200, 100);
            exchange.getResponseBody().write(1);
            exchange.getResponseBody().flush();
            headersSent.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            exchange.close();
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 1, Duration.ofMillis(200), 0,
                Duration.ZERO, Duration.ZERO, Duration.ZERO, 1);
        try {
            assertTrue(dispatcher.offer(PUBLIC, "stalled-body", "{}"));
            assertTrue(headersSent.await(2, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> await(() -> dispatcher.queuedCount() == 0));
        } finally { release.countDown(); }
    }

    @Test
    void redirectsAreNotFollowed() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        URI uri = serve(exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().set("Location", "/hook");
            reply(exchange, 307);
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        dispatcher.offer(PUBLIC, "redirect", "{}");
        await(() -> dispatcher.queuedCount() == 0);
        assertEquals(1, requests.get());
    }

    @Test
    void activeSlotCountsTowardCapacityAndPendingDedupNeverExpires() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            arrived.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            reply(exchange, 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 2, Duration.ofSeconds(3), 0,
                Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(30), 2);
        try {
            assertTrue(dispatcher.offer(PUBLIC, "same", "{}"));
            assertTrue(arrived.await(2, TimeUnit.SECONDS));
            Thread.sleep(60);
            assertFalse(dispatcher.offer(PUBLIC, "same", "{}"));
            assertTrue(dispatcher.offer(PRIVATE, "same", "{}"));
            assertEquals(2, dispatcher.queuedCount());
            assertFalse(dispatcher.offer(PUBLIC, "overflow", "{}"));
            assertEquals(2, dispatcher.queuedCount());
        } finally { release.countDown(); }
        await(() -> dispatcher.queuedCount() == 0);
    }

    @Test
    void completedDedupExpiresAndCapacityCanEvictOnlyCompletedIdentities() throws Exception {
        URI uri = serve(exchange -> reply(exchange, 204));
        WebhookDispatcher dispatcher = dispatcher(uri, 2, Duration.ofSeconds(2), 0,
                Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofMillis(300), 1);
        assertTrue(dispatcher.offer(PUBLIC, "a", "{}"));
        await(() -> dispatcher.queuedCount() == 0);
        assertFalse(dispatcher.offer(PUBLIC, "a", "{}"));
        Thread.sleep(350);
        assertTrue(dispatcher.offer(PUBLIC, "a", "{}"));
        await(() -> dispatcher.queuedCount() == 0);
        assertTrue(dispatcher.offer(PUBLIC, "b", "{}"));
        await(() -> dispatcher.queuedCount() == 0);
        assertTrue(dispatcher.offer(PUBLIC, "a", "{}"));
    }

    @Test
    void dedupCapacityRejectsNewWithoutEvictingPending() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            arrived.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            reply(exchange, 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 4, Duration.ofSeconds(3), 0,
                Duration.ofMillis(10), Duration.ofMillis(50), Duration.ZERO, 1);
        try {
            assertTrue(dispatcher.offer(PUBLIC, "a", "{}"));
            assertTrue(arrived.await(2, TimeUnit.SECONDS));
            assertFalse(dispatcher.offer(PUBLIC, "b", "{}"));
            assertFalse(dispatcher.offer(PUBLIC, "a", "{}"));
            assertEquals(1, dispatcher.queuedCount());
        } finally { release.countDown(); }
    }

    @Test
    void closeIsNonblockingCancelsInflightAndQueuedAndRejectsOffers() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        URI uri = serve(exchange -> {
            requests.incrementAndGet();
            arrived.countDown();
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            try { reply(exchange, 204); } catch (IOException ignored) { exchange.close(); }
        });
        WebhookDispatcher dispatcher = dispatcher(uri);
        try {
            dispatcher.offer(PUBLIC, "active", "{}");
            assertTrue(arrived.await(2, TimeUnit.SECONDS));
            dispatcher.offer(PRIVATE, "pending", "{}");
            assertTimeout(Duration.ofMillis(300), dispatcher::close);
            assertEquals(0, dispatcher.queuedCount());
            assertFalse(assertDoesNotThrow(() -> dispatcher.offer(PUBLIC, "closed", "{}")));
            assertDoesNotThrow(dispatcher::close);
        } finally { release.countDown(); }
        Thread.sleep(250);
        assertEquals(1, requests.get());
    }

    @Test
    void closeCancelsScheduledRetry() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch arrived = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            requests.incrementAndGet();
            arrived.countDown();
            exchange.getResponseHeaders().set("Retry-After", "60");
            reply(exchange, 429);
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 2, Duration.ofSeconds(1), 3,
                Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(1), 2);
        dispatcher.offer(PUBLIC, "retry", "{}");
        assertTrue(arrived.await(2, TimeUnit.SECONDS));
        Thread.sleep(100);
        dispatcher.close();
        Thread.sleep(250);
        assertEquals(1, requests.get());
        assertEquals(0, dispatcher.queuedCount());
    }

    @Test
    void offersDoNotBlockOrThrowForInvalidInputsOrNetworkFailure() throws Exception {
        URI uri = serve(exchange -> reply(exchange, 204));
        server.stop(0);
        server = null;
        WebhookDispatcher dispatcher = dispatcher(uri, 1, Duration.ofMillis(150), 1,
                Duration.ofMillis(20), Duration.ofMillis(40), Duration.ofSeconds(1), 2);
        assertFalse(assertDoesNotThrow(() -> dispatcher.offer(null, "a", "{}")));
        assertFalse(assertDoesNotThrow(() -> dispatcher.offer(PUBLIC, null, "{}")));
        assertFalse(assertDoesNotThrow(() -> dispatcher.offer(PUBLIC, "a", null)));
        assertTrue(assertTimeout(Duration.ofMillis(300), () -> dispatcher.offer(PUBLIC, "network", "{}")));
        await(() -> dispatcher.queuedCount() == 0);
        WebhookDispatcher disabled = new WebhookDispatcher(Map.of(), 1, Duration.ofSeconds(1), 0,
                Duration.ZERO, Duration.ZERO, Duration.ZERO, 1);
        dispatchers.add(disabled);
        assertFalse(disabled.offer(PUBLIC, "disabled", "{}"));
    }

    @Test
    void validatesEndpointsWithoutLeakingSecretsOrResolvingHttpHostnames() {
        for (String invalid : List.of("http://localhost/hook", "http://127.0.0.2/hook",
                "http://example.com/hook", "ftp://example.com/hook", "https://user:secret@example.com/hook",
                "https://example.com/hook#secret", "/relative", "https://example.com:99999/hook")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> dispatcher(URI.create(invalid)));
            assertFalse(error.toString().contains("secret"));
            assertFalse(error.toString().contains(invalid));
        }
        assertDoesNotThrow(() -> dispatcher(URI.create("https://example.com/token")));
        assertDoesNotThrow(() -> dispatcher(URI.create("http://[::1]:12345/hook")));
    }

    @Test
    void concurrentOffersRespectCapacity() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        URI uri = serve(exchange -> {
            try { release.await(3, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            reply(exchange, 204);
        });
        WebhookDispatcher dispatcher = dispatcher(uri, 3, Duration.ofSeconds(3), 0,
                Duration.ZERO, Duration.ZERO, Duration.ZERO, 3);
        AtomicInteger accepted = new AtomicInteger();
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                String key = "key-" + i;
                results.add(callers.submit(() -> {
                    if (dispatcher.offer(PUBLIC, key, "{}")) accepted.incrementAndGet();
                }));
            }
            for (var result : results) result.get(2, TimeUnit.SECONDS);
            assertEquals(3, accepted.get());
            assertEquals(3, dispatcher.queuedCount());
        } finally {
            callers.shutdownNow();
            release.countDown();
        }
    }
}
