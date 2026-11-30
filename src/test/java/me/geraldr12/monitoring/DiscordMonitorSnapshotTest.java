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

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DiscordMonitorSnapshotTest {
    private static final Instant AT = Instant.parse("2026-01-01T12:00:00Z");
    private Stonks plugin;
    private TreasuryService treasury;
    private CompanyFundsService funds;
    private CompaniesService companies;
    private MarketTransactionJournal journal;
    private EconomyMonitor monitor;
    private CompanyDao confirmed;
    private final List<Runnable> timers = new ArrayList<>();
    private final List<Runnable> workers = new ArrayList<>();
    private final List<Runnable> callbacks = new ArrayList<>();
    private final List<BukkitTask> readers = new ArrayList<>();
    private BukkitTask timer;
    private MarketTransactionJournal.MonitoringSummary summary;

    @BeforeEach
    void setup() throws Exception {
        plugin = mock(Stonks.class);
        Server server = mock(Server.class);
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        var serverField = org.bukkit.plugin.java.JavaPlugin.class.getDeclaredField("server");
        serverField.setAccessible(true);
        serverField.set(plugin, server);
        when(server.getScheduler()).thenReturn(scheduler);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        FileConfiguration config = mock(FileConfiguration.class);
        when(config.get(anyString(), any())).thenAnswer(call -> call.getArgument(1));
        when(config.getBoolean(anyString(), anyBoolean())).thenAnswer(call -> call.getArgument(1));
        when(plugin.getConfig()).thenReturn(config);
        treasury = mock(TreasuryService.class);
        funds = mock(CompanyFundsService.class);
        companies = mock(CompaniesService.class);
        journal = mock(MarketTransactionJournal.class);
        when(plugin.getTreasuryService()).thenReturn(treasury);
        when(plugin.getCompanyFundsService()).thenReturn(funds);
        when(plugin.getCompaniesService()).thenReturn(companies);
        when(plugin.getTransactionJournal()).thenReturn(journal);
        // Exercise the real fail-isolated Discord refresh boundary without creating transport.
        when(plugin.getDiscordNotifications()).thenThrow(new IllegalStateException("offline test"));
        when(treasury.monitoringSnapshot()).thenReturn(new TreasuryService.MonitoringSnapshot(
                "Server_Account", 500, 40, 100, 7, false));
        when(funds.monitoringSnapshot()).thenReturn(new CompanyFundsService.MonitoringSnapshot(
                true, false, false, Map.of(1L, 50.0), Set.of(), 50, 0, 50));
        confirmed = CompanyDao.builder().id(1).name("Confirmed").currentSharePrice(10)
                .totalShares(100).availableShares(80).build();
        CompanyDao unresolved = CompanyDao.builder().id(2).name("Unresolved").currentSharePrice(20)
                .totalShares(100).availableShares(80).build();
        when(companies.monitoringCompanies(anyInt())).thenReturn(List.of(confirmed, unresolved));
        summary = new MarketTransactionJournal.MonitoringSummary(2, 1, 10, 100, 40);
        when(journal.monitoringSummary(anyLong(), anyLong(), anyInt())).thenReturn(summary);
        when(journal.monitoringUnconfirmedCompanies(anyInt())).thenReturn(Set.of(2L));
        timer = mock(BukkitTask.class);
        when(scheduler.runTaskTimer(eq(plugin), any(Runnable.class), anyLong(), anyLong())).thenAnswer(call -> {
            timers.add(call.getArgument(1));
            return timer;
        });
        when(scheduler.runTaskAsynchronously(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            workers.add(call.getArgument(1));
            BukkitTask task = mock(BukkitTask.class);
            readers.add(task);
            return task;
        });
        when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> {
            callbacks.add(call.getArgument(1));
            return mock(BukkitTask.class);
        });
        monitor = new EconomyMonitor(plugin, Clock.fixed(AT, ZoneOffset.UTC));
        monitor.register();
    }

    private void refresh() {
        timers.getLast().run();
        workers.removeFirst().run();
        callbacks.removeFirst().run();
    }

    @Test
    void publishesDetachedTypedReadOnlySnapshotAndFiltersUnconfirmedCompanies() {
        assertNull(monitor.marketSnapshot());
        timers.getLast().run();
        verifyNoInteractions(companies, journal);
        assertNull(monitor.marketSnapshot());
        workers.removeFirst().run();
        assertNull(monitor.marketSnapshot(), "publication belongs to the server callback");
        verify(plugin, never()).getDiscordNotifications();
        callbacks.removeFirst().run();

        EconomyMonitor.MarketSnapshot snapshot = monitor.marketSnapshot();
        assertNotNull(snapshot);
        assertEquals(AT, snapshot.at());
        assertEquals(List.of(new EconomyMonitor.MarketCompany(1, "Confirmed", 10)), snapshot.companies());
        assertSame(summary, snapshot.trades());
        assertTrue(monitor.report(1).stream().anyMatch(line -> line.contains("#2 Unresolved")),
                "unconfirmed companies remain visible in the administrative economic report");
        verify(plugin).getDiscordNotifications();
        verify(treasury).monitoringSnapshot();
        verify(funds).monitoringSnapshot();
        verify(companies).monitoringCompanies(10000);
        verify(journal).monitoringSummary(AT.minusSeconds(86400).toEpochMilli(), AT.toEpochMilli(), 10000);
        verify(journal).monitoringUnconfirmedCompanies(10000);
        verifyNoMoreInteractions(treasury, funds, companies, journal);

        confirmed.setCurrentSharePrice(999);
        assertEquals(new EconomyMonitor.MarketCompany(1, "Confirmed", 10), snapshot.companies().getFirst());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.companies().clear());
        clearInvocations(treasury, funds, companies, journal, plugin);
        assertSame(snapshot, monitor.marketSnapshot());
        monitor.report(1);
        verifyNoInteractions(treasury, funds, companies, journal);
        verify(plugin, never()).getDiscordNotifications();
    }

    @Test
    void marketSnapshotConstructorDefensivelyCopiesCompanyList() {
        var source = new ArrayList<>(List.of(new EconomyMonitor.MarketCompany(1, "Original", 10)));
        var snapshot = new EconomyMonitor.MarketSnapshot(AT, source, summary);
        source.clear();
        assertEquals(List.of(new EconomyMonitor.MarketCompany(1, "Original", 10)), snapshot.companies());
        assertThrows(UnsupportedOperationException.class,
                () -> snapshot.companies().add(new EconomyMonitor.MarketCompany(2, "Injected", 20)));
    }

    @Test
    void failedRefreshRetainsSnapshotAndDoesNotInvokeAnotherDiscordHook() {
        refresh();
        var before = monitor.marketSnapshot();
        clearInvocations(plugin);
        when(journal.monitoringSummary(anyLong(), anyLong(), anyInt()))
                .thenThrow(new IllegalStateException("scan unavailable"));
        refresh();
        assertSame(before, monitor.marketSnapshot());
        assertTrue(String.join("\n", monitor.report(1)).contains("Last successful cache retained"));
        verify(plugin, never()).getDiscordNotifications();
    }

    @Test
    void reloadFencesLatePublicationAndOnlyNewGenerationInvokesDiscord() {
        refresh();
        var before = monitor.marketSnapshot();
        clearInvocations(plugin);
        timers.getLast().run();
        workers.removeFirst().run();
        monitor.register();
        verify(timer, atLeastOnce()).cancel();
        verify(readers.getLast()).cancel();
        callbacks.removeFirst().run();
        assertSame(before, monitor.marketSnapshot());
        verify(plugin, never()).getDiscordNotifications();
        refresh();
        assertNotSame(before, monitor.marketSnapshot());
        verify(plugin).getDiscordNotifications();
    }

    @Test
    void closeFencesLateWorkerCallbackWithoutDiscordHook() {
        timers.getLast().run();
        workers.removeFirst().run();
        monitor.close();
        callbacks.removeFirst().run();
        assertNull(monitor.marketSnapshot());
        verify(plugin, never()).getDiscordNotifications();
        verify(readers.getLast()).cancel();
    }
}
