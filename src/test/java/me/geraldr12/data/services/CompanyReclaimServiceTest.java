package me.geraldr12.data.services;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.data.dao.QuoteDao;
import me.geraldr12.economy.EconomyMutationOutcome;
import me.geraldr12.utils.SizedStack;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.FileConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Taking over a bankrupt company: the debt goes to the treasury, old holders lose their shares. */
class CompanyReclaimServiceTest {
    @TempDir Path temp;

    private Stonks plugin;
    private FileConfiguration config;
    private CompaniesService companies;
    private PlayersService players;
    private CompanyFundsService funds;
    private CompanyFundsActionsTest.FakeWallet wallet;
    private TreasuryServiceTest.FakeGateway treasuryGateway;
    private final UUID oldOwner = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    private final UUID investor = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    private final UUID newOwner = UUID.fromString("00000000-0000-0000-0000-00000000000c");
    private CompanyDao bankrupt;

    @BeforeEach
    void setUp() {
        plugin = mock(Stonks.class);
        config = mock(FileConfiguration.class);
        when(config.getBoolean(eq("Stonks.Bankruptcy.Reclaim.Enabled"), anyBoolean())).thenReturn(true);
        when(config.getDouble(eq("Stonks.Bankruptcy.Reclaim.DebtRate"), anyDouble())).thenReturn(1.0);
        when(config.getDouble(eq("Stonks.Bankruptcy.Reclaim.MinimumDebt"), anyDouble())).thenReturn(0.0);
        companies = mock(CompaniesService.class);
        players = mock(PlayersService.class);
        funds = new CompanyFundsService(() -> true, temp.resolve("funds/ledger.yml"));
        wallet = new CompanyFundsActionsTest.FakeWallet();
        treasuryGateway = new TreasuryServiceTest.FakeGateway();
        TreasuryService treasury = new TreasuryService(treasuryGateway, temp.resolve("treasury/ledger.yml"));

        SizedStack<QuoteDao> history = new SizedStack<>(500);
        history.push(new QuoteDao(0.01, 12.5, 1000));
        history.push(new QuoteDao(-1, 0, 2000));
        bankrupt = CompanyDao.builder().id(7).name("NAPC").description("d").risk(3)
                .initialSharePrice(40).currentSharePrice(0).totalShares(100).availableShares(20)
                .historic(history).ownerUuid(oldOwner.toString())
                .bankrupt(true).bankruptcyTime(2000L).bankruptcyPreviousPrice(12.5).build();
        when(companies.getAllCompanies()).thenReturn(List.of(bankrupt));
        when(companies.getCompanyById(7)).thenReturn(bankrupt);
        when(companies.companyNameExists(anyString())).thenAnswer(i -> "napc".equalsIgnoreCase(i.getArgument(0)));
        when(companies.persistSchedulerSnapshot(any())).thenReturn(true);
        when(players.getShareholdersForCompany(7)).thenReturn(Map.of(oldOwner, 50, investor, 30));
        when(players.removeSharesFromPlayer(any(), anyLong(), anyInt())).thenReturn(true);
        when(players.addSharesToPlayer(any(), any(), anyInt())).thenReturn(true);

        when(plugin.getConfig()).thenReturn(config);
        when(plugin.getCompaniesService()).thenReturn(companies);
        when(plugin.getPlayersService()).thenReturn(players);
        when(plugin.getCompanyFundsService()).thenReturn(funds);
        when(plugin.getTreasuryService()).thenReturn(treasury);
        when(plugin.getLogger()).thenReturn(Logger.getLogger("test"));
    }

    private CompanyReclaimService service() {
        return new CompanyReclaimService(plugin, wallet, id -> {
            OfflinePlayer player = mock(OfflinePlayer.class);
            when(player.getUniqueId()).thenReturn(id);
            return player;
        });
    }

    @Test
    void debtIsTheLastPriceTimesTheTotalShares() {
        assertEquals(1250.0, service().debt(bankrupt));
        when(config.getDouble(eq("Stonks.Bankruptcy.Reclaim.DebtRate"), anyDouble())).thenReturn(0.5);
        assertEquals(625.0, service().debt(bankrupt));
        when(config.getDouble(eq("Stonks.Bankruptcy.Reclaim.MinimumDebt"), anyDouble())).thenReturn(2000.0);
        assertEquals(2000.0, service().debt(bankrupt));
    }

    @Test
    void reclaimPaysTheDebtToTheTreasuryAndGivesEveryShareToTheNewOwner() {
        wallet.balances.put(newOwner, 2000.0);
        CompanyReclaimService.Result result = service().reclaim(newOwner, "napc");

        assertEquals(CompanyReclaimService.Status.SUCCESS, result.status());
        assertEquals(1250.0, result.debt());
        assertEquals(750.0, wallet.balances.get(newOwner));
        assertEquals(List.of(1250.0), treasuryGateway.deposits);
        assertEquals(Set.of(oldOwner, investor), result.removedHolders());
        verify(players).removeSharesFromPlayer(oldOwner, 7, 50);
        verify(players).removeSharesFromPlayer(investor, 7, 30);

        ArgumentCaptor<CompanyDao> saved = ArgumentCaptor.forClass(CompanyDao.class);
        verify(companies).persistSchedulerSnapshot(saved.capture());
        CompanyDao revived = saved.getValue();
        assertEquals(7, revived.getId());
        assertEquals("NAPC", revived.getName());
        assertTrue(revived.isTrading());
        assertEquals(12.5, revived.getCurrentSharePrice());
        assertEquals(12.5, revived.getInitialSharePrice());
        assertEquals(0, revived.getAvailableShares());
        assertEquals(newOwner.toString(), revived.getOwnerUuid());
        assertNull(revived.getBankruptcyTime());
        assertEquals(3, revived.getHistoric().size(), "history is kept");
        verify(players).addSharesToPlayer(newOwner, revived, 100);
    }

    @Test
    void reclaimWithoutEnoughMoneyChangesNothing() {
        wallet.balances.put(newOwner, 100.0);
        CompanyReclaimService.Result result = service().reclaim(newOwner, "NAPC");
        assertEquals(CompanyReclaimService.Status.INSUFFICIENT_PLAYER_BALANCE, result.status());
        assertEquals(100.0, wallet.balances.get(newOwner));
        verify(companies, never()).persistSchedulerSnapshot(any());
        verify(players, never()).removeSharesFromPlayer(any(), anyLong(), anyInt());
        assertTrue(treasuryGateway.deposits.isEmpty());
    }

    @Test
    void tradingCompanyCannotBeReclaimed() {
        CompanyDao trading = CompanyDao.builder().id(8).name("LIVE").currentSharePrice(10).totalShares(10)
                .historic(new SizedStack<>(500)).build();
        when(companies.getAllCompanies()).thenReturn(List.of(trading));
        when(companies.companyNameExists("LIVE")).thenReturn(true);
        assertEquals(CompanyReclaimService.Status.NOT_BANKRUPT, service().reclaim(newOwner, "LIVE").status());
        assertEquals(CompanyReclaimService.Status.NOT_FOUND, service().reclaim(newOwner, "NOPE").status());
        assertTrue(wallet.calls.isEmpty());
    }

    @Test
    void reclaimCanBeTurnedOff() {
        when(config.getBoolean(eq("Stonks.Bankruptcy.Reclaim.Enabled"), anyBoolean())).thenReturn(false);
        assertEquals(CompanyReclaimService.Status.DISABLED, service().reclaim(newOwner, "NAPC").status());
        assertTrue(wallet.calls.isEmpty());
    }

    @Test
    void failedSaveRefundsTheDebt() {
        wallet.balances.put(newOwner, 2000.0);
        when(companies.persistSchedulerSnapshot(any())).thenReturn(false);
        assertEquals(CompanyReclaimService.Status.FAILED_REFUNDED, service().reclaim(newOwner, "NAPC").status());
        assertEquals(2000.0, wallet.balances.get(newOwner));
        verify(players, never()).removeSharesFromPlayer(any(), anyLong(), anyInt());
        assertTrue(treasuryGateway.deposits.isEmpty());
    }

    @Test
    void ambiguousPaymentChangesNothingElse() {
        wallet.next = EconomyMutationOutcome.AMBIGUOUS;
        assertEquals(CompanyReclaimService.Status.NEEDS_REVIEW, service().reclaim(newOwner, "NAPC").status());
        verify(companies, never()).persistSchedulerSnapshot(any());
        assertTrue(treasuryGateway.deposits.isEmpty());
    }

    @Test
    void pendingPayoutBlocksTheReclaim() {
        funds.credit(7, 10.0, "seed");
        funds.reserve(7, 10.0, "stuck", "OWNER", oldOwner.toString());
        assertEquals(CompanyReclaimService.Status.BLOCKED_PENDING_REVIEW, service().reclaim(newOwner, "NAPC").status());
        assertTrue(wallet.calls.isEmpty());
    }

    @Test
    void legacyBankruptcyWithoutALastPriceUsesTheStartingPrice() {
        CompanyDao legacy = CompanyDao.builder().id(9).name("OLD").initialSharePrice(40).currentSharePrice(0)
                .totalShares(10).bankrupt(true).historic(new SizedStack<>(500)).build();
        assertEquals(40.0, CompanyReclaimService.revivalPrice(legacy));
        assertEquals(400.0, service().debt(legacy));
    }
}
