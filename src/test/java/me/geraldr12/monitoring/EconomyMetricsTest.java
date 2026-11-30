package me.geraldr12.monitoring;

import me.geraldr12.data.services.TreasuryService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconomyMetricsTest {
    @TempDir Path directory;

    private EconomyMetrics.Point point(long day, double balance, double credited, double paid) {
        return new EconomyMetrics.Point(Instant.parse("2026-01-01T00:00:00Z").plusSeconds(day * 86400),
                "Server_Account", balance, credited, paid);
    }

    @Test
    void calculatesNetFlowAndRunwayFromCumulativeFakeLedger() throws Exception {
        Path ledger = directory.resolve("ledger.yml");
        Files.writeString(ledger, "credited: 140.2\npaid: 260.2\nowed: 7\n");
        byte[] before = Files.readAllBytes(ledger);
        TreasuryService.Gateway gateway = mock(TreasuryService.Gateway.class);
        when(gateway.account()).thenReturn("Server_Account");
        TreasuryService treasury = new TreasuryService(gateway, ledger);
        var result = EconomyMetrics.flow(List.of(point(0, 500, 100.1, 100.1),
                point(2, 380, treasury.credited(), treasury.paid())), 60);
        assertEquals(40.1, result.incoming(), 0.000001);
        assertEquals(160.1, result.outgoing(), 0.000001);
        assertEquals(-60, result.netPerDay(), 0.000001);
        assertEquals(380.0 / 60, result.daysRemaining(), 0.000001);
        assertArrayEquals(before, Files.readAllBytes(ledger));
        verify(gateway, never()).deposit(anyString(), anyDouble());
        verify(gateway, never()).withdraw(anyString(), anyDouble());
    }

    @Test
    void noDeclineHasNoProjectedExhaustion() {
        var result = EconomyMetrics.flow(List.of(point(0, 500, 0, 0), point(1, 600, 120, 20)), 60);
        assertTrue(result.available());
        assertEquals(100, result.netPerDay());
        assertEquals(Double.POSITIVE_INFINITY, result.daysRemaining());
    }

    @Test
    void flatRateHasNoDepletionAndPartialWindowIsNotAWholeDay() {
        var first = point(0, 500, 100, 100);
        var partial = new EconomyMetrics.Point(first.at().plusSeconds(3600), "Server_Account", 500, 110, 110);
        var flat = EconomyMetrics.flow(List.of(first, partial), 3600);
        assertTrue(flat.available());
        assertEquals(10, flat.incoming());
        assertEquals(10, flat.outgoing());
        assertEquals(0, flat.netPerDay());
        assertEquals(1.0 / 24, flat.observedDays(), 0.000001);
        assertEquals(Double.POSITIVE_INFINITY, flat.daysRemaining());
        var missing = EconomyMetrics.flow(List.of(), 3600);
        assertFalse(missing.available());
        assertTrue(Double.isNaN(missing.netPerDay()));
        assertTrue(Double.isNaN(missing.daysRemaining()));
    }

    @Test
    void zeroBalanceWithOutflowIsAlreadyExhausted() {
        assertEquals(0, EconomyMetrics.flow(List.of(point(0, 100, 0, 0), point(1, 0, 0, 100)), 60)
                .daysRemaining());
    }

    @Test
    void shortMissingOrResetObservationIsUnavailable() {
        assertFalse(EconomyMetrics.flow(List.of(point(0, 100, 0, 0)), 60).available());
        var first = point(0, 100, 20, 20);
        var soon = new EconomyMetrics.Point(first.at().plusSeconds(30), "Server_Account", 90, 20, 30);
        assertFalse(EconomyMetrics.flow(List.of(first, soon), 60).available());
        assertFalse(EconomyMetrics.flow(List.of(first, point(1, 100, 10, 30)), 60).available());
        var changed = new EconomyMetrics.Point(point(1, 100, 30, 30).at(), "Other", 100, 30, 30);
        assertFalse(EconomyMetrics.flow(List.of(first, changed), 60).available());
        assertFalse(EconomyMetrics.flow(List.of(first, point(1, Double.NaN, 30, 30)), 60).available());
    }

    @Test
    void intermediateResetCannotBeHiddenByLaterTotals() {
        assertFalse(EconomyMetrics.flow(List.of(point(0, 100, 20, 20), point(1, 100, 0, 0),
                point(2, 100, 40, 40)), 60).available());
    }

    @Test
    void liquidityUsesOutstandingSharesNotUnissuedInventory() {
        var company = EconomyMetrics.liquidity(1, "Example", 300, 10, 100, 80, false);
        assertEquals(200, company.redemptionExposure());
        assertFalse(company.insufficient());
        assertTrue(EconomyMetrics.liquidity(2, "Low", 100, 10, 100, 80, false).insufficient());
        assertTrue(EconomyMetrics.liquidity(3, "Pending", 300, 10, 100, 80, true).insufficient());
        assertTrue(EconomyMetrics.liquidity(4, "Unlimited", 300, 10, 100, -1, false).unknown());
    }
}
