package me.geraldr12.data.services;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.data.entities.CompanyEntity;
import me.geraldr12.data.repositories.implementations.CompaniesRepository;
import me.geraldr12.utils.SizedStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconomyMonitoringSnapshotsTest {
    @TempDir
    Path temporary;

    @Test
    void treasurySnapshotReadsExactTotalsWithoutSettlingOwedGold() throws Exception {
        Path ledger = fixture("treasury.yml", """
                # Fake ledger: formatting must survive monitoring verbatim.
                credited: 125.5
                paid: 100.0
                owed: 25.5
                pendingCredit: 0
                pendingPayout: 0
                """);
        byte[] before = Files.readAllBytes(ledger);
        TreasuryService.Gateway gateway = gateway();
        when(gateway.balance("fake-treasury")).thenReturn(400.0);
        TreasuryService service = new TreasuryService(gateway, ledger);

        TreasuryService.MonitoringSnapshot snapshot = service.monitoringSnapshot();

        assertEquals("fake-treasury", snapshot.account());
        assertEquals(400.0, snapshot.balance());
        assertEquals(125.5, snapshot.credited());
        assertEquals(100.0, snapshot.paid());
        assertEquals(25.5, snapshot.owed());
        assertFalse(snapshot.needsReview());
        assertEquals(snapshot, service.monitoringSnapshot());
        assertArrayEquals(before, Files.readAllBytes(ledger));
        verifyReadOnly(gateway);
    }

    @Test
    void unavailableTreasuryBalanceIsNanNotZero() throws Exception {
        Path ledger = fixture("unavailable.yml", "credited: 8\npaid: 3\nowed: 5\n");
        byte[] before = Files.readAllBytes(ledger);
        TreasuryService.Gateway gateway = gateway();
        when(gateway.balance("fake-treasury")).thenThrow(new IllegalStateException("fake provider offline"));

        TreasuryService.MonitoringSnapshot snapshot = new TreasuryService(gateway, ledger).monitoringSnapshot();

        assertTrue(Double.isNaN(snapshot.balance()));
        assertEquals(8.0, snapshot.credited());
        assertEquals(3.0, snapshot.paid());
        assertEquals(5.0, snapshot.owed());
        assertArrayEquals(before, Files.readAllBytes(ledger));
        verifyReadOnly(gateway);
    }

    @Test
    void missingEconomyAccountNeverBecomesAZeroBalanceOrCreatesAnAccount() {
        Stonks plugin = mock(Stonks.class);
        var economy = mock(net.milkbowl.vault.economy.Economy.class);
        when(plugin.getEconomy()).thenReturn(economy);
        var gateway = new me.geraldr12.economy.VaultTreasuryGateway(plugin);
        assertTrue(Double.isNaN(gateway.balance("Server_Account")));
        verify(economy).hasAccount("Server_Account");
        verifyNoMoreInteractions(economy);
    }

    @Test
    void unconfiguredTreasuryDoesNotQueryTheEconomy() throws Exception {
        Path ledger = fixture("unconfigured.yml", "credited: 8\npaid: 3\nowed: 5\n");
        TreasuryService.Gateway gateway = mock(TreasuryService.Gateway.class);
        when(gateway.account()).thenReturn("");
        var snapshot = new TreasuryService(gateway, ledger).monitoringSnapshot();
        assertTrue(Double.isNaN(snapshot.balance()));
        verify(gateway, never()).balance(anyString());
        verifyReadOnly(gateway);
    }

    @Test
    void pendingTreasuryOperationIsReportedWithoutRecoveryWrites() throws Exception {
        Path ledger = fixture("pending-treasury.yml", "credited: 8\npaid: 3\nowed: 5\npendingPayout: 2\n");
        byte[] before = Files.readAllBytes(ledger);
        TreasuryService.Gateway gateway = gateway();

        assertTrue(new TreasuryService(gateway, ledger).monitoringSnapshot().needsReview());

        assertArrayEquals(before, Files.readAllBytes(ledger));
        verifyReadOnly(gateway);
    }

    @Test
    void corruptLedgersAreFlaggedAndNeverRepairedByMonitoring() throws Exception {
        Path treasuryLedger = fixture("corrupt-treasury.yml", "broken: [\n");
        Path fundsLedger = fixture("corrupt-funds.yml", "broken: [\n");
        byte[] treasuryBefore = Files.readAllBytes(treasuryLedger);
        byte[] fundsBefore = Files.readAllBytes(fundsLedger);
        TreasuryService.Gateway gateway = gateway();

        assertTrue(new TreasuryService(gateway, treasuryLedger).monitoringSnapshot().needsReview());
        CompanyFundsService.MonitoringSnapshot funds =
                new CompanyFundsService(() -> true, fundsLedger).monitoringSnapshot();

        assertTrue(funds.enabled());
        assertTrue(funds.storageUnavailable());
        assertTrue(funds.needsReview());
        assertArrayEquals(treasuryBefore, Files.readAllBytes(treasuryLedger));
        assertArrayEquals(fundsBefore, Files.readAllBytes(fundsLedger));
        verifyReadOnly(gateway);
    }

    @Test
    void fundsSnapshotIsImmutableDetachedAndIncludesReservedGold() throws Exception {
        Path ledger = fixture("funds.yml", """
                # Fake funds, including an unresolved payout.
                balances:
                  '7': 60.0
                  '8': 30.0
                pending:
                  - id: fake-payout
                    companyId: 7
                    kind: sale
                    amount: 10.0
                    player: fake-player
                    createdAt: 1
                credits: []
                paidIn: 125.0
                paidOut: 25.0
                """);
        byte[] before = Files.readAllBytes(ledger);
        CompanyFundsService service = new CompanyFundsService(() -> true, ledger);

        CompanyFundsService.MonitoringSnapshot snapshot = service.monitoringSnapshot();

        assertTrue(snapshot.enabled());
        assertFalse(snapshot.storageUnavailable());
        assertTrue(snapshot.needsReview());
        assertEquals(Map.of(7L, 60.0, 8L, 30.0), snapshot.balances());
        assertEquals(Set.of(7L), snapshot.pendingCompanies());
        assertEquals(125.0, snapshot.paidIn());
        assertEquals(25.0, snapshot.paidOut());
        assertEquals(100.0, snapshot.totalHeld());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.balances().put(9L, 1.0));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.pendingCompanies().add(9L));
        assertEquals(snapshot, service.monitoringSnapshot());
        assertArrayEquals(before, Files.readAllBytes(ledger));

        // Legitimate test setup mutations, not monitoring operations.
        assertTrue(service.credit(7L, 5.0, "fake-credit"));
        assertTrue(service.credit(9L, 20.0, "fake-new-company"));
        assertTrue(service.reserve(9L, 2.0, "fake-new-payout", "sale", "fake-player"));
        byte[] afterSetup = Files.readAllBytes(ledger);
        CompanyFundsService.MonitoringSnapshot later = service.monitoringSnapshot();

        assertEquals(Map.of(7L, 60.0, 8L, 30.0), snapshot.balances());
        assertEquals(Set.of(7L), snapshot.pendingCompanies());
        assertEquals(125.0, snapshot.paidIn());
        assertEquals(100.0, snapshot.totalHeld());
        assertEquals(Map.of(7L, 65.0, 8L, 30.0, 9L, 18.0), later.balances());
        assertEquals(Set.of(7L, 9L), later.pendingCompanies());
        assertEquals(150.0, later.paidIn());
        assertEquals(125.0, later.totalHeld());
        assertArrayEquals(afterSetup, Files.readAllBytes(ledger));
    }

    @Test
    void disabledFundsSnapshotStillReportsPersistedHoldingsWithoutWriting() throws Exception {
        Path ledger = fixture("disabled-funds.yml", "balances: {'7': 12.0}\npaidIn: 12.0\npaidOut: 0\n");
        byte[] before = Files.readAllBytes(ledger);

        CompanyFundsService.MonitoringSnapshot snapshot =
                new CompanyFundsService(() -> false, ledger).monitoringSnapshot();

        assertFalse(snapshot.enabled());
        assertFalse(snapshot.storageUnavailable());
        assertFalse(snapshot.needsReview());
        assertEquals(Map.of(7L, 12.0), snapshot.balances());
        assertEquals(12.0, snapshot.totalHeld());
        assertTrue(snapshot.pendingCompanies().isEmpty());
        assertArrayEquals(before, Files.readAllBytes(ledger));
    }

    @Test
    void oversizedInventoryIsRejectedBeforeAnyEntityRead() {
        CompaniesRepository repository = mock(CompaniesRepository.class);
        when(repository.monitoringIds(1)).thenReturn(List.of(7L, 8L));
        CompaniesService service = new CompaniesService(mock(Stonks.class), repository);

        assertThrows(IllegalStateException.class, () -> service.monitoringCompanies(1));

        verify(repository).monitoringIds(1);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void unreadableCompanyRejectsTheWholeInventoryRatherThanSkippingIt() {
        CompaniesRepository repository = mock(CompaniesRepository.class);
        when(repository.monitoringIds(1)).thenReturn(List.of(7L));
        when(repository.getById(7L)).thenReturn(Optional.empty());
        CompaniesService service = new CompaniesService(mock(Stonks.class), repository);

        assertThrows(IllegalStateException.class, () -> service.monitoringCompanies(1));

        verify(repository).monitoringIds(1);
        verify(repository).getById(7L);
        verifyNoMoreInteractions(repository);
    }

    @Test
    void monitoringCompaniesReturnsDetachedDaosAtTheExactInventoryLimit() {
        CompaniesRepository repository = mock(CompaniesRepository.class);
        CompanyEntity entity = CompanyDao.builder().id(7).name("fake-company").totalShares(100)
                .availableShares(80).currentSharePrice(10.0).historic(new SizedStack<>(10)).build().toEntity();
        when(repository.monitoringIds(1)).thenReturn(List.of(7L));
        when(repository.getById(7L)).thenReturn(Optional.of(entity));
        CompaniesService service = new CompaniesService(mock(Stonks.class), repository);

        List<CompanyDao> first = service.monitoringCompanies(1);
        List<CompanyDao> second = service.monitoringCompanies(1);
        assertNotSame(first.get(0), second.get(0));
        CompanyEntity replacement = CompanyDao.builder().id(7).name("updated-fake-company")
                .totalShares(100).availableShares(80).currentSharePrice(10.0)
                .historic(new SizedStack<>(10)).build().toEntity();
        when(repository.getById(7L)).thenReturn(Optional.of(replacement));
        List<CompanyDao> later = service.monitoringCompanies(1);

        assertEquals("fake-company", first.get(0).getName());
        assertEquals("fake-company", second.get(0).getName());
        assertEquals("updated-fake-company", later.get(0).getName());
        assertThrows(UnsupportedOperationException.class, first::clear);
        verify(repository, times(3)).monitoringIds(1);
        verify(repository, times(3)).getById(7L);
        verifyNoMoreInteractions(repository);
    }

    private Path fixture(String name, String yaml) throws Exception {
        return Files.writeString(temporary.resolve(name), yaml);
    }

    private TreasuryService.Gateway gateway() {
        TreasuryService.Gateway gateway = mock(TreasuryService.Gateway.class);
        when(gateway.account()).thenReturn("fake-treasury");
        return gateway;
    }

    private void verifyReadOnly(TreasuryService.Gateway gateway) {
        verify(gateway, never()).deposit(anyString(), anyDouble());
        verify(gateway, never()).withdraw(anyString(), anyDouble());
    }
}
