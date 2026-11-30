package me.geraldr12.monitoring;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static me.geraldr12.monitoring.SalesWindow.Channel.*;
import static org.junit.jupiter.api.Assertions.*;

class SalesWindowTest {
    private static final Instant T = Instant.parse("2026-01-01T00:00:00Z");
    private static final UUID A = new UUID(0, 1), B = new UUID(0, 2), C = new UUID(0, 3);

    private SalesWindow.Analysis analyze(SalesWindow w, Instant at) {
        return SalesWindow.analyze(w.snapshot(at), 2, 150000, 3, 2);
    }

    private void money(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual));
    }

    @Test void exactMoneyChannelsMaterialsAndRanking() {
        var w = new SalesWindow(100);
        w.observe(T, A, SERVER_SELL, "CACTUS", .1);
        w.observe(T, A, SERVER_SELL, "CACTUS", .2);
        w.observe(T, B, SERVER_SELL, "BAMBOO", .7);
        w.observe(T, C, SERVER_SELL, "STONE", 1);
        w.observe(T, A, SERVER_BUY, "CACTUS", 80);
        w.observe(T, B, QUICKSHOP, "BAMBOO", 90);
        var a = analyze(w, T);
        money("2", a.rolling24h().sell());
        money("80", a.rolling24h().buy());
        money("90", a.rolling24h().quickShop());
        money("0.3", a.rolling24h().materials().get("CACTUS"));
        money("0.7", a.rolling24h().materials().get("BAMBOO"));
        money("1", a.rolling24h().materials().get("UNKNOWN"));
        assertEquals(C, a.topSellers().getFirst().player());
        assertEquals(50, a.largestSharePercent());
        assertEquals(85, a.topSharePercent());
        assertFalse(a.lines().isEmpty());
        assertTrue(a.alerts().stream().anyMatch(s -> s.contains("concentration")));
    }

    @Test void quickShopRetainsOwnerBreakdownAndConcentrationThresholdIsConfigurable() {
        var w = new SalesWindow(100);
        w.observe(T, A, QUICKSHOP, "UNKNOWN", 20);
        w.observe(T, B, QUICKSHOP, "UNKNOWN", 30);
        w.observe(T, A, SERVER_SELL, "CACTUS", 40);
        w.observe(T, B, SERVER_SELL, "BAMBOO", 60);
        var a = SalesWindow.analyze(w.snapshot(T), 2, 150000, 3, 2, 70);
        money("20", a.rolling24h().shopOwners().get(A));
        money("30", a.rolling24h().shopOwners().get(B));
        assertTrue(a.alerts().isEmpty());
        assertTrue(a.lines().stream().anyMatch(line -> line.contains("QuickShop owner UUID=" + B)));
        assertFalse(SalesWindow.analyze(w.snapshot(T), 2, 150000, 3, 2, 55).alerts().isEmpty());
        assertTrue(a.lines().stream().anyMatch(line -> line.contains("UTC-day SELL concentration")));
        assertTrue(a.lines().stream().anyMatch(line -> line.contains("UUID=" + B) && line.contains("products={BAMBOO=60.0}")));
        assertThrows(UnsupportedOperationException.class, () -> a.rolling24h().shopOwners().clear());
    }

    @Test void utcMidnightIsNotRollingDayAndReferenceIsNotConfirmedLimit() {
        var w = new SalesWindow(100);
        w.observe(T.plusSeconds(86340), A, SERVER_SELL, "CACTUS", 150000);
        w.observe(T.plusSeconds(86400), B, SERVER_SELL, "BAMBOO", 150001);
        var a = analyze(w, T.plusSeconds(86400));
        money("300001", a.rolling24h().sell());
        money("150001", a.utcDay().sell());
        assertEquals(1, a.observedAtReference());
        assertTrue(a.lines().stream().anyMatch(s -> s.contains("observed >= reference; not confirmed SellLimit hits")));
        assertTrue(a.lines().stream().anyMatch(s -> s.contains("refused unknown")));
        assertTrue(a.utcDayComplete());
    }

    @Test void expiresWithoutTrafficAndNeverAttributesBoundaryMinuteToWrongWindow() {
        var w = new SalesWindow(100);
        w.observe(T, A, SERVER_SELL, "CACTUS", 1);
        assertFalse(analyze(w, T.plusSeconds(86400)).baselineAvailable());
        // A boundary minute is retained conservatively until its end, not individual trades.
        money("0", analyze(w, T.plusSeconds(86460)).rolling24h().sell());
        assertTrue(w.snapshot(T.plusSeconds(172860)).buckets().isEmpty());
        var other = new SalesWindow(100);
        other.observe(T.plusSeconds(30), A, SERVER_SELL, "CACTUS", 7);
        money("0", analyze(other, T.plusSeconds(86420)).rolling24h().sell());
        assertFalse(analyze(other, T.plusSeconds(86420)).rollingComplete());
    }

    @Test void baselineRequiresCoverageAndSpikeUsesPreviousWindow() {
        var w = new SalesWindow(100);
        w.snapshot(T);
        w.observe(T.plusSeconds(60), A, SERVER_SELL, "CACTUS", 10);
        assertFalse(analyze(w, T.plusSeconds(172740)).baselineAvailable());
        w.observe(T.plusSeconds(86460), A, SERVER_SELL, "CACTUS", 30);
        var a = analyze(w, T.plusSeconds(172800));
        assertTrue(a.baselineAvailable());
        money("10", a.baseline24h().orElseThrow().sell());
        assertTrue(a.alerts().stream().anyMatch(s -> s.contains("spike")));
        assertTrue(a.history().size() <= 48);
    }

    @Test void capacityIsGlobalAndLossDisablesBaselineUntilExpired() {
        var w = new SalesWindow(3);
        w.snapshot(T);
        for (int i = 0; i < 100; i++)
            w.observe(T, new UUID(0, i), SERVER_SELL, "arbitrary-" + i, i + 1);
        var s = w.snapshot(T);
        assertTrue(s.entries() <= 3);
        assertTrue(s.dropped() > 0);
        assertFalse(analyze(w, T.plusSeconds(172800)).baselineAvailable());
        assertTrue(analyze(w, T).lines().stream().anyMatch(l -> l.contains("coverage")));
        assertTrue(analyze(w, T.plusSeconds(172860)).baselineAvailable());
        assertThrows(IllegalArgumentException.class, () -> new SalesWindow(0));
    }

    @Test void invalidInputsAndOldEventsDoNotContaminate() {
        var w = new SalesWindow(100);
        w.observe(null, A, SERVER_SELL, "CACTUS", 1);
        w.observe(T, null, SERVER_SELL, "CACTUS", 1);
        w.observe(T, A, null, "CACTUS", 1);
        w.observe(T, A, SERVER_SELL, null, 1);
        for (double amount : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0, -1})
            w.observe(T, A, SERVER_SELL, "CACTUS", amount);
        w.snapshot(T.plusSeconds(200000));
        w.observe(T, A, SERVER_SELL, "CACTUS", 10);
        money("0", analyze(w, T.plusSeconds(200000)).rolling24h().sell());
        assertEquals(0, w.snapshot(T.plusSeconds(200000)).entries());
    }

    @Test void snapshotsAndAnalysisAreDeeplyImmutableAndDetached() {
        var w = new SalesWindow(100);
        w.observe(T, A, SERVER_SELL, "CACTUS", 2);
        var s = w.snapshot(T);
        var a = SalesWindow.analyze(s, 2, 1, 2, 2);
        assertThrows(UnsupportedOperationException.class, () -> s.buckets().clear());
        assertThrows(UnsupportedOperationException.class, () -> s.buckets().getFirst().amounts().clear());
        assertThrows(UnsupportedOperationException.class, () -> s.buckets().getFirst().coincidences().clear());
        assertThrows(UnsupportedOperationException.class, () -> s.buckets().getFirst().coincidences().values().iterator().next().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.lines().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.rolling24h().sellers().clear());
        w.observe(T, A, SERVER_SELL, "CACTUS", 3);
        money("2", SalesWindow.analyze(s, 2, 1, 2, 2).rolling24h().sell());
    }

    @Test void coincidenceRequiresDifferentPlayersSameMinuteAndExactValueSellOnly() {
        var w = new SalesWindow(100);
        for (int i = 0; i < 10; i++) w.observe(T, A, SERVER_SELL, "CACTUS", 5);
        w.observe(T, B, SERVER_BUY, "CACTUS", 5);
        w.observe(T, C, QUICKSHOP, "CACTUS", 5);
        assertTrue(analyze(w, T).coincidences().isEmpty());
        w.observe(T, B, SERVER_SELL, "BAMBOO", 5);
        w.observe(T.plusSeconds(60), C, SERVER_SELL, "CACTUS", 5);
        assertTrue(analyze(w, T.plusSeconds(60)).coincidences().isEmpty());
        w.observe(T, C, SERVER_SELL, "UNKNOWN", 5);
        var a = analyze(w, T.plusSeconds(60));
        assertEquals(1, a.coincidences().size());
        assertTrue(a.alerts().stream().anyMatch(s -> s.contains("indicio/para revisao")));
    }

    @Test void partialDayIsReportedWithoutExtrapolationAndLossInvalidatesBaseline() {
        var w = new SalesWindow(4);
        w.snapshot(T.plusSeconds(43200));
        w.observe(T.plusSeconds(43200), A, SERVER_SELL, "CACTUS", 10);
        var partial = analyze(w, T.plusSeconds(45000));
        assertFalse(partial.utcDayComplete());
        assertFalse(partial.rollingComplete());
        money("10", partial.utcDay().sell());
        assertFalse(partial.baselineAvailable());
        // Same aggregate, distinct heuristic values: values cannot escape the global cap.
        for (int i = 1; i <= 100; i++)
            w.observe(T.plusSeconds(45000), A, SERVER_SELL, "CACTUS", i);
        assertTrue(w.snapshot(T.plusSeconds(45000)).entries() <= 4);
        assertFalse(analyze(w, T.plusSeconds(216000)).baselineAvailable());
        assertTrue(analyze(w, T.plusSeconds(217860)).baselineAvailable());
    }

    @Test void expirationPreservesDecimalAmountsAndLargeFiniteSums() {
        var w = new SalesWindow(100);
        w.snapshot(T);
        w.observe(T.plusSeconds(60), A, SERVER_SELL, "CACTUS", .1);
        w.observe(T.plusSeconds(120), A, SERVER_SELL, "CACTUS", .2);
        money("0.2", analyze(w, T.plusSeconds(86520)).rolling24h().sell());
        var huge = new SalesWindow(100);
        huge.observe(T, A, SERVER_SELL, "CACTUS", Double.MAX_VALUE);
        huge.observe(T, A, SERVER_SELL, "CACTUS", Double.MAX_VALUE);
        assertEquals(0, BigDecimal.valueOf(Double.MAX_VALUE).multiply(BigDecimal.valueOf(2))
                .compareTo(analyze(huge, T).rolling24h().sell()));
    }

    @Test void staleSnapshotUsesWatermarkAndAnalysisCollectionsRemainImmutable() {
        var w = new SalesWindow(100);
        w.snapshot(T);
        w.observe(T.plusSeconds(3600), A, SERVER_SELL, "CACTUS", 5);
        assertEquals(T.plusSeconds(3600), w.snapshot(T).at());
        var a = analyze(w, T.plusSeconds(3600));
        assertThrows(UnsupportedOperationException.class, () -> a.alerts().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.topSellers().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.history().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.coincidences().clear());
        assertThrows(UnsupportedOperationException.class, () -> a.rolling24h().materials().clear());
        money("5", a.rolling24h().sell());
    }

    @Test void restoresRetainedObservationsWithExplicitGapAndQuantities() {
        var before = new SalesWindow(100, 2);
        before.observe(T, A, SERVER_SELL, "CACTUS", 10, 64);
        var restored = new SalesWindow(100, 2);
        restored.snapshot(T.plusSeconds(60));
        restored.observe(T.plusSeconds(60), A, SERVER_SELL, "CACTUS", 5, 32);
        restored.restore(before.snapshot(T), T.plusSeconds(60));
        var a = analyze(restored, T.plusSeconds(60));
        money("15", a.rolling24h().sell());
        assertFalse(a.rollingComplete());
        assertTrue(a.lines().stream().anyMatch(line -> line.contains("physical quantity=96")));
        assertTrue(restored.snapshot(T.plusSeconds(7320)).buckets().isEmpty());
        restored.observe(T.plusSeconds(7260), A, SERVER_SELL, "CACTUS", 10);
        assertTrue(analyze(restored, T.plusSeconds(7260)).lines().stream()
                .anyMatch(line -> line.contains("physical quantity=unknown")));
    }

    @Test void unavailableSourceNeverAcquiresCompleteEmptyBaseline() {
        var w = new SalesWindow(100);
        w.snapshot(T);
        w.sourceUnavailable(T.plusSeconds(172800));
        var a = analyze(w, T.plusSeconds(172800));
        assertFalse(a.rollingComplete());
        assertFalse(a.baselineAvailable());
        assertFalse(a.utcDayComplete());
    }

    @Test void observeSnapshotAndAsyncAnalyzeCanRunConcurrently() throws Exception {
        var w = new SalesWindow(100);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var writer = pool.submit(() -> {
                for (int i = 0; i < 1000; i++) w.observe(T, A, SERVER_SELL, "CACTUS", .1);
            });
            var reader = pool.submit(() -> {
                for (int i = 0; i < 500; i++) analyze(w, T);
            });
            var reader2 = pool.submit(() -> {
                for (int i = 0; i < 500; i++) SalesWindow.analyze(w.snapshot(T), 1, 1, 2, 2);
            });
            writer.get(20, TimeUnit.SECONDS);
            reader.get(20, TimeUnit.SECONDS);
            reader2.get(20, TimeUnit.SECONDS);
            money("100", analyze(w, T).rolling24h().sell());
        } finally { pool.shutdownNow(); }
    }
}
