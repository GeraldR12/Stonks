package me.geraldr12.monitoring;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.data.services.CompaniesService;
import me.geraldr12.data.services.CompanyFundsService;
import me.geraldr12.data.services.TreasuryService;
import me.geraldr12.persistence.MarketTransactionJournal;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.io.TempDir;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EconomyMonitorTest {
    private Stonks plugin;
    private BukkitScheduler scheduler;
    private TreasuryService treasury;
    private CompanyFundsService funds;
    private CompaniesService companies;
    private MarketTransactionJournal journal;
    private FileConfiguration config;
    private final List<Runnable> timers = new ArrayList<>();
    private final List<Runnable> async = new ArrayList<>();
    private final List<Runnable> callbacks = new ArrayList<>();
    private Logger logger;
    private BukkitTask timer;
    private final List<BukkitTask> readers = new ArrayList<>();
    private final MutableClock clock = new MutableClock();
    @TempDir Path temporary;

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T12:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    @BeforeEach
    void setup() throws Exception {
        plugin = mock(Stonks.class);
        Server server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        treasury = mock(TreasuryService.class);
        funds = mock(CompanyFundsService.class);
        companies = mock(CompaniesService.class);
        journal = mock(MarketTransactionJournal.class);
        config = mock(FileConfiguration.class);
        when(config.get(anyString(), any())).thenAnswer(call -> call.getArgument(1));
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer(call -> call.getArgument(1));
        logger = mock(Logger.class);
        timer = mock(BukkitTask.class);
        var serverField = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("server");
        serverField.setAccessible(true);
        serverField.set(plugin, server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getLogger()).thenReturn(logger);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getTreasuryService()).thenReturn(treasury);
        when(plugin.getCompanyFundsService()).thenReturn(funds);
        when(plugin.getCompaniesService()).thenReturn(companies);
        when(plugin.getTransactionJournal()).thenReturn(journal);
        when(treasury.monitoringSnapshot()).thenReturn(new TreasuryService.MonitoringSnapshot(
                "Server_Account", 500, 40, 100, 7, false));
        when(funds.monitoringSnapshot()).thenReturn(new CompanyFundsService.MonitoringSnapshot(
                true, false, false, Map.of(1L, 50.0), Set.of(), 50, 0, 50));
        when(companies.monitoringCompanies(anyInt())).thenReturn(List.of(CompanyDao.builder()
                .id(1).name("Example").currentSharePrice(10).totalShares(100).availableShares(80).build()));
        when(journal.monitoringSummary(anyLong(), anyLong(), anyInt())).thenReturn(
                new MarketTransactionJournal.MonitoringSummary(2, 1, 10, 100, 40));
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong())).thenAnswer(call -> {
            timers.add(call.getArgument(1));
            return timer;
        });
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            async.add(call.getArgument(1));
            BukkitTask task = mock(BukkitTask.class);
            readers.add(task);
            return task;
        });
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            callbacks.add(call.getArgument(1));
            return mock(BukkitTask.class);
        });
    }

    private void finishRefresh() {
        async.removeFirst().run();
        callbacks.removeFirst().run();
    }

    @Test
    void capturesVaultOnMainThreadReadsDiskAsynchronouslyAndUsesCache() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        verify(treasury).monitoringSnapshot();
        verifyNoInteractions(journal, companies);
        finishRefresh();
        String report = String.join("\n", monitor.report(1));
        assertTrue(report.contains("balance: 500.00"));
        assertTrue(report.contains("owed (not received): 7.00"));
        assertTrue(report.contains("insufficient liquidity: 1"));
        assertTrue(report.contains("BUY 2 / SELL 1"));
        assertTrue(report.contains("Administrative alerts: disabled"));
        assertTrue(report.contains("net flow / exhaustion: unavailable"));
        verify(logger, never()).warning(anyString());
        verify(logger, atLeastOnce()).info(contains("[Daily economy]"));
        clearInvocations(treasury, funds, companies, journal);
        monitor.report(1);
        monitor.report(Integer.MAX_VALUE);
        verifyNoInteractions(treasury, funds, companies, journal);
    }

    @Test
    void reloadDiscardsLateAsyncPublicationAndCancelsTimer() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        async.removeFirst().run();
        monitor.register();
        verify(timer, atLeastOnce()).cancel();
        callbacks.removeFirst().run();
        assertEquals(List.of("Economic report is initializing."), monitor.report(1));
        timers.getLast().run();
        finishRefresh();
        assertTrue(String.join("\n", monitor.report(1)).contains("balance: 500.00"));
    }

    @Test
    void noOverlappingScansAndFailureKeepsExplicitlyStaleCache() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        timers.getFirst().run();
        assertEquals(1, async.size());
        finishRefresh();
        when(journal.monitoringSummary(anyLong(), anyLong(), anyInt())).thenThrow(new IllegalStateException());
        timers.getFirst().run();
        finishRefresh();
        assertTrue(String.join("\n", monitor.report(1)).contains("Last successful cache retained"));
    }

    @Test
    void configuredAlertsAndDailyReportAreIndependent() {
        when(config.getBoolean("Stonks.EconomyMonitor.Alerts.Enabled", false)).thenReturn(true);
        when(config.getBoolean("Stonks.EconomyMonitor.DailyReportEnabled", true)).thenReturn(false);
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        finishRefresh();
        verify(logger).warning(contains("Treasury balance is below"));
        verify(logger, never()).info(anyString());
    }

    @Test
    void unavailableLedgersAreVisibleEvenWithAlertsDisabled() {
        when(treasury.monitoringSnapshot()).thenReturn(new TreasuryService.MonitoringSnapshot(
                "Server_Account", 500, 0, 0, 0, true));
        when(funds.monitoringSnapshot()).thenReturn(new CompanyFundsService.MonitoringSnapshot(
                true, true, true, Map.of(), Set.of(), 0, 0, 0));
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        finishRefresh();
        String report = String.join("\n", monitor.report(1));
        assertTrue(report.contains("Treasury ledger requires review"));
        assertTrue(report.contains("Company funds ledger unavailable"));
        assertTrue(report.contains("UNKNOWN"));
        assertFalse(report.contains("no depletion"));
        assertFalse(report.contains("Ledger lifetime inflows: 0.00"));
    }

    @Test
    void dailyReportIsNotRepeatedWithinTheSameUtcDay() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getFirst().run();
        finishRefresh();
        clearInvocations(logger);
        timers.getFirst().run();
        finishRefresh();
        verify(logger, never()).info(anyString());
    }

    private String sample(EconomyMonitor monitor, String at, double balance, double credited, double paid) {
        clock.now = Instant.parse(at);
        when(treasury.monitoringSnapshot()).thenReturn(new TreasuryService.MonitoringSnapshot(
                "Server_Account", balance, credited, paid, 7, false));
        timers.getLast().run();
        finishRefresh();
        return String.join("\n", monitor.report(1));
    }

    @Test
    void partialDayUsesElapsedTimeAndRestartDoesNotInventHistory() throws Exception {
        Path ledger = temporary.resolve("ledger.yml");
        Files.writeString(ledger, "credited: 40\npaid: 100\nowed: 7\n");
        TreasuryService.Gateway gateway = mock(TreasuryService.Gateway.class);
        when(gateway.account()).thenReturn("Server_Account");
        when(gateway.balance("Server_Account")).thenReturn(500.0, 490.0);
        TreasuryService fake = new TreasuryService(gateway, ledger);
        when(plugin.getTreasuryService()).thenReturn(fake);
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getLast().run();
        finishRefresh();
        assertTrue(String.join("\n", monitor.report(1)).contains("net flow / exhaustion: unavailable"));
        clock.now = Instant.parse("2026-01-01T13:00:00Z");
        Files.writeString(ledger, "credited: 50\npaid: 120\nowed: 7\n");
        byte[] before = Files.readAllBytes(ledger);
        when(plugin.getTreasuryService()).thenReturn(new TreasuryService(gateway, ledger));
        timers.getLast().run();
        finishRefresh();
        String report = String.join("\n", monitor.report(1));
        assertTrue(report.contains("Observed 0.042 days | inflows: 10.00 | outflows: 20.00 | net/day: -240.00"));
        assertTrue(report.contains("Projected exhaustion: 2.04 days"));
        assertTrue(report.contains("UTC day sampled inflows/outflows/net: 10.00 / 20.00 / -10.00"));
        assertTrue(report.contains("UTC day observed window: 2026-01-01T12:00:00Z to 2026-01-01T13:00:00Z (partial day)"));
        assertTrue(report.contains("History before 2026-01-01T12:00:00Z is unavailable"));
        assertArrayEquals(before, Files.readAllBytes(ledger));
        verify(gateway, never()).deposit(anyString(), anyDouble());
        verify(gateway, never()).withdraw(anyString(), anyDouble());
        System.out.println("M007 EXAMPLE: partial-day fake-ledger report\n" + report);
        monitor.close();
        EconomyMonitor restarted = new EconomyMonitor(plugin, clock);
        restarted.register();
        timers.getLast().run();
        finishRefresh();
        String afterRestart = String.join("\n", restarted.report(1));
        assertTrue(afterRestart.contains("net flow / exhaustion: unavailable"));
        assertFalse(afterRestart.contains("net/day: 0.00"));
        assertTrue(afterRestart.contains("unavailable (fewer than two samples)"));
        System.out.println("M007 EXAMPLE: restart report\n" + afterRestart);
    }

    @Test
    void utcRolloverLogsOnceAndDoesNotAttributeCrossMidnightDeltaToNewDay() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        sample(monitor, "2026-01-01T23:50:00Z", 500, 40, 100);
        clearInvocations(logger);
        String midnight = sample(monitor, "2026-01-02T00:10:00Z", 490, 50, 120);
        verify(logger, times(1)).info(contains("Stonks economic report | UTC snapshot 2026-01-02T00:10:00Z"));
        assertTrue(midnight.contains("UTC day sampled inflows/outflows/net: unavailable (fewer than two samples)"));
        clearInvocations(logger);
        String later = sample(monitor, "2026-01-02T01:10:00Z", 480, 55, 135);
        assertTrue(later.contains("UTC day sampled inflows/outflows/net: 5.00 / 15.00 / -10.00"));
        assertTrue(later.contains("UTC day observed window: 2026-01-02T00:10:00Z to 2026-01-02T01:10:00Z (partial day)"));
        verify(logger, never()).info(anyString());
        System.out.println("M007 EXAMPLE: UTC rollover report\n" + later);
    }

    @Test
    void missingAccountIsUnknownAndValidObservationsRecoverWithoutPoisonedHistory() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        when(treasury.monitoringSnapshot()).thenReturn(new TreasuryService.MonitoringSnapshot(
                "Server_Account", Double.NaN, 40, 100, 7, false));
        timers.getLast().run();
        finishRefresh();
        String missing = String.join("\n", monitor.report(1));
        assertTrue(missing.contains("balance: unavailable"));
        assertTrue(missing.contains("net flow / exhaustion: unavailable"));
        assertFalse(missing.contains("balance: 0.00"));
        verify(logger, never()).warning(anyString());
        sample(monitor, "2026-01-01T13:00:00Z", 490, 50, 120);
        String recovered = sample(monitor, "2026-01-01T14:00:00Z", 480, 55, 135);
        assertTrue(recovered.contains("net/day: -240.00"));
        assertTrue(recovered.contains("Projected exhaustion: 2.00 days"));
        System.out.println("M007 EXAMPLE: missing-account report\n" + missing);
    }

    @Test
    void reloadPreservesValidWindowButCloseCancelsReaderAndDiscardsCallback() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        sample(monitor, "2026-01-01T12:00:00Z", 500, 40, 100);
        monitor.register();
        String report = sample(monitor, "2026-01-01T13:00:00Z", 490, 50, 120);
        assertTrue(report.contains("net/day: -240.00"));
        timers.getLast().run();
        async.removeFirst().run();
        monitor.close();
        verify(readers.getLast()).cancel();
        verify(timer, atLeastOnce()).cancel();
        callbacks.removeFirst().run();
        assertEquals(report, String.join("\n", monitor.report(1)));
    }

    @Test
    void workerUsesCapturedSourcesAndFundsAcrossConcurrentReload() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var handoff = new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            handoff.add(call.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(journal.monitoringSummary(anyLong(), anyLong(), anyInt())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
            return new MarketTransactionJournal.MonitoringSummary(2, 1, 10, 100, 40);
        });
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getLast().run();
        Runnable scan = async.removeFirst();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var worker = executor.submit(scan);
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            // Only the server thread changes lifecycle and plugin service references.
            var replacement = mock(CompaniesService.class);
            when(plugin.getCompaniesService()).thenReturn(replacement);
            monitor.register();
            release.countDown();
            worker.get(5, java.util.concurrent.TimeUnit.SECONDS);
            Runnable callback = handoff.poll(5, java.util.concurrent.TimeUnit.SECONDS);
            assertNotNull(callback);
            callback.run();
            assertEquals(List.of("Economic report is initializing."), monitor.report(1));
            verifyNoInteractions(replacement);
            verify(companies).monitoringCompanies(10000);
            verify(funds).monitoringSnapshot();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void fundsAreDetachedAtCaptureNotReadAfterWorkerCompletes() {
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        timers.getLast().run();
        when(funds.monitoringSnapshot()).thenReturn(new CompanyFundsService.MonitoringSnapshot(
                true, false, false, Map.of(1L, 999.0), Set.of(), 999, 0, 999));
        finishRefresh();
        String report = String.join("\n", monitor.report(1));
        assertTrue(report.contains("cash 50.00"));
        assertFalse(report.contains("cash 999.00"));
        verify(funds, times(1)).monitoringSnapshot();
    }

    @Test
    void invalidConfigurationDisablesOnlyMonitor() {
        when(config.get("Stonks.EconomyMonitor.RefreshMinutes", 10)).thenReturn(0);
        EconomyMonitor monitor = new EconomyMonitor(plugin, clock);
        monitor.register();
        verifyNoInteractions(scheduler, treasury, funds, journal, companies);
        assertTrue(monitor.report(1).getFirst().contains("disabled"));
    }
}
