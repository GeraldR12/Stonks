package me.geraldr12.monitoring;

import me.geraldr12.Stonks;
import me.geraldr12.integration.ServerShopBridge;
import org.bukkit.Server;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CommerceMonitorTest {
    private Stonks plugin;
    private Server server;
    private BukkitScheduler scheduler;
    private FileConfiguration config;
    private Logger logger;
    private final List<Runnable> timers = new ArrayList<>();
    private final List<Runnable> workers = new ArrayList<>();
    private final List<Runnable> callbacks = new ArrayList<>();
    private CommerceMonitor monitor;

    @BeforeEach
    void setup() throws Exception {
        plugin = mock(Stonks.class);
        server = mock(Server.class);
        scheduler = mock(BukkitScheduler.class);
        config = mock(FileConfiguration.class);
        logger = mock(Logger.class);
        var field = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(plugin, server);
        when(server.isPrimaryThread()).thenReturn(true);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getLogger()).thenReturn(logger);
        when(config.get(anyString(), any())).thenAnswer(c -> c.getArgument(1));
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer(c -> c.getArgument(1));
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong())).thenAnswer(c -> {
            timers.add(c.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(c -> {
            workers.add(c.getArgument(1));
            return mock(BukkitTask.class);
        });
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(c -> {
            callbacks.add(c.getArgument(1));
            return mock(BukkitTask.class);
        });
        monitor = new CommerceMonitor(plugin, Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC));
    }

    private void finish() {
        workers.removeFirst().run();
        callbacks.removeFirst().run();
    }

    @Test
    void snapshotIsCapturedBeforeWorkerAndCommandsOnlyReadCache() {
        EconomyMonitor economy = mock(EconomyMonitor.class);
        when(plugin.getEconomyMonitor()).thenReturn(economy);
        when(economy.report(1)).thenReturn(List.of("M007 treasury balance: 500.00"));
        monitor.register();
        monitor.sources(true, true);
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 0.1, "CACTUS"));
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 0.2, "BAMBOO"));
        timers.getFirst().run();
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 100, "CACTUS"));
        timers.getFirst().run();
        assertEquals(1, workers.size());
        finish();
        String report = String.join("\n", monitor.report(1));
        assertTrue(report.contains("SERVER_SELL=0.3"), report);
        assertTrue(report.contains("Alerts: disabled"));
        assertTrue(report.contains("receipted /shop=true"));
        clearInvocations(plugin, economy);
        monitor.report(1);
        monitor.report(Integer.MAX_VALUE);
        verifyNoInteractions(plugin, economy);
        verify(logger, never()).warning(anyString());
        List<String> all = new ArrayList<>();
        for (int page = 1; page <= 20; page++) all.addAll(monitor.report(page));
        assertTrue(all.contains("M007 treasury balance: 500.00"));
    }

    @Test
    void disabledAndOffThreadObserversDoNotAddData() {
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 50, "CACTUS"));
        monitor.register();
        when(server.isPrimaryThread()).thenReturn(false);
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 70, "CACTUS"));
        monitor.observeLinkedSale(UUID.randomUUID(), 80);
        when(server.isPrimaryThread()).thenReturn(true);
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "OTHER", 100, "CACTUS"));
        timers.getFirst().run();
        finish();
        assertTrue(String.join("\n", monitor.report(1)).contains("SERVER_SELL=0"));
    }

    @Test
    void reloadAndCloseRejectLateWorkersAndRetainObservations() {
        monitor.register();
        monitor.observeLinkedSale(UUID.randomUUID(), 500);
        timers.getFirst().run();
        workers.removeFirst().run();
        monitor.register();
        callbacks.removeFirst().run();
        assertTrue(monitor.report(1).getFirst().contains("initializing"));
        timers.getLast().run();
        finish();
        assertTrue(String.join("\n", monitor.report(1)).contains("QUICKSHOP=500"));
        timers.getLast().run();
        monitor.close();
        finish();
        assertTrue(monitor.report(1).getFirst().contains("inactive"));
    }

    @Test
    void configuredAlertsAreLogOnlyWithConfigurableConcentrationAndCooldown() {
        when(config.getBoolean("Stonks.CommerceMonitor.Alerts.Enabled", false)).thenReturn(true);
        when(config.get("Stonks.CommerceMonitor.Alerts.ConcentrationPercent", 50.0)).thenReturn(90.0);
        monitor.register();
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 100, "CACTUS"));
        timers.getFirst().run();
        finish();
        verify(logger).warning(contains("[Commerce observation]"));
        timers.getFirst().run();
        finish();
        verify(logger, times(1)).warning(anyString());
        verify(plugin, never()).getTreasuryService();
        verify(plugin, never()).getCompanyFundsService();
        verify(plugin, never()).getEconomy();
    }

    @Test
    void checkpointRecoversAcrossNewMonitorAndReportsDowntimeAsPartial(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var folder = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("dataFolder");
        folder.setAccessible(true);
        folder.set(plugin, dir.toFile());
        monitor.register();
        monitor.observeTrade(new ServerShopBridge.ObservedTrade(UUID.randomUUID(), "SELL", 25, "CACTUS", 64));
        timers.getLast().run();
        finish(); // recovery schedules analysis
        finish(); // analysis writes checkpoint
        assertTrue(java.nio.file.Files.exists(dir.resolve("monitoring/sales-observations.bin")));
        monitor.close();
        CommerceMonitor next = new CommerceMonitor(plugin,
                Clock.fixed(Instant.parse("2026-11-28T12:01:00Z"), ZoneOffset.UTC));
        next.register();
        next.observeLinkedSale(UUID.randomUUID(), 5);
        timers.getLast().run();
        finish();
        finish();
        List<String> all = new ArrayList<>();
        for (int page = 1; page <= 20; page++) all.addAll(next.report(page));
        String report = String.join("\n", all);
        assertTrue(report.contains("SERVER_SELL=25.0"), report);
        assertTrue(report.contains("QUICKSHOP=5.0"), report);
        assertTrue(report.contains("physical quantity=64"), report);
        assertTrue(report.contains("rolling24h=false"), report);
        next.close();
    }

    @Test
    void reloadDuringPendingRecoveryCannotOverwriteHistoryAndShutdownSavesTail(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var folder = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("dataFolder");
        folder.setAccessible(true);
        folder.set(plugin, dir.toFile());
        var original = new SalesWindow(100);
        original.observe(Instant.parse("2026-11-28T11:59:00Z"), UUID.randomUUID(), SalesWindow.Channel.SERVER_SELL, "CACTUS", 70, 64);
        var store = new SalesObservationStore(dir.resolve("monitoring/sales-observations.bin"));
        store.save(original.snapshot(Instant.parse("2026-11-28T11:59:00Z")));
        monitor.register();
        timers.getLast().run();
        monitor.observeLinkedSale(UUID.randomUUID(), 10);
        monitor.close();
        monitor.register();
        finish(); // stale recovery discarded
        timers.getLast().run();
        finish(); // current recovery
        finish(); // analysis and save
        monitor.observeLinkedSale(UUID.randomUUID(), 15);
        monitor.shutdown();
        var saved = store.load(Instant.parse("2026-11-28T12:00:00Z"), 50000, 48).orElseThrow();
        var analysis = SalesWindow.analyze(saved, 10, 150000, 3, 2);
        assertEquals(70, analysis.rolling24h().sell().intValueExact());
        assertEquals(25, analysis.rolling24h().quickShop().intValueExact());
        assertFalse(analysis.rollingComplete());
    }

    @Test
    void shutdownDuringPendingRecoveryMergesTailBeforeFinalCheckpoint(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var folder = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("dataFolder");
        folder.setAccessible(true);
        folder.set(plugin, dir.toFile());
        var original = new SalesWindow(100);
        original.observe(Instant.parse("2026-11-28T11:59:00Z"), UUID.randomUUID(), SalesWindow.Channel.SERVER_SELL, "CACTUS", 70);
        var store = new SalesObservationStore(dir.resolve("monitoring/sales-observations.bin"));
        store.save(original.snapshot(Instant.parse("2026-11-28T11:59:00Z")));
        monitor.register();
        monitor.observeLinkedSale(UUID.randomUUID(), 15);
        timers.getLast().run();
        monitor.shutdown();
        var saved = store.load(Instant.parse("2026-11-28T12:00:00Z"), 50000, 48).orElseThrow();
        var analysis = SalesWindow.analyze(saved, 10, 150000, 3, 2);
        assertEquals(70, analysis.rolling24h().sell().intValueExact());
        assertEquals(15, analysis.rolling24h().quickShop().intValueExact());
    }

    @Test
    void invalidConfigurationDisablesOnlyMonitoring() {
        when(config.get("Stonks.CommerceMonitor.MaxEntries", 50000)).thenReturn(Double.NaN);
        monitor.register();
        assertTrue(timers.isEmpty());
        assertTrue(monitor.report(1).getFirst().contains("disabled"));
        monitor.observeLinkedSale(UUID.randomUUID(), 10);
        verify(logger).warning(contains("disabled"));
    }

    @Test
    void failedWorkerKeepsExplicitlyStaleReportAndCanRetry() {
        monitor.register();
        timers.getFirst().run();
        finish();
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class)))
                .thenThrow(new IllegalStateException("scheduler unavailable"));
        timers.getFirst().run();
        assertTrue(String.join("\n", monitor.report(1)).contains("Last successful cache retained"));
    }
}
