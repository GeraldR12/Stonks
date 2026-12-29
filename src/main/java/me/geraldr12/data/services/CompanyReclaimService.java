package me.geraldr12.data.services;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.data.dao.QuoteDao;
import me.geraldr12.economy.EconomyMutationOutcome;
import me.geraldr12.economy.EconomyMutationResult;
import me.geraldr12.utils.MarketTransactionLocks;
import me.geraldr12.utils.SizedStack;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/**
 * Takes over a bankrupt company. The new owner pays its debt, which is what the company was worth when it went
 * bankrupt: {@code last price × total shares × Stonks.Bankruptcy.Reclaim.DebtRate}, at least {@code MinimumDebt}.
 * The debt goes to the treasury (server account). The company keeps its ID, name and history and trades again at
 * that last price, which becomes its new starting price; every share goes to the new owner, and the old
 * shareholders' positions are removed.
 */
public final class CompanyReclaimService {

    public enum Status {
        SUCCESS,
        DISABLED,
        NOT_FOUND,
        NOT_BANKRUPT,
        BLOCKED_PENDING_REVIEW,
        INSUFFICIENT_PLAYER_BALANCE,
        INVALID_DEBT,
        /** The payment was refunded because the company could not be saved. Nothing changed. */
        FAILED_REFUNDED,
        NEEDS_REVIEW
    }

    /** {@code removedHolders} are the old shareholders whose positions were removed. */
    public record Result(Status status, CompanyDao company, double debt, Set<UUID> removedHolders) {
        static Result of(Status status) {
            return new Result(status, null, 0, Set.of());
        }

        static Result of(Status status, CompanyDao company, double debt) {
            return new Result(status, company, debt, Set.of());
        }
    }

    private final Stonks plugin;
    private final CompanyFundsActions.Wallet wallet;
    private final Function<UUID, OfflinePlayer> players;

    public CompanyReclaimService(Stonks plugin) {
        this(plugin, CompanyFundsActions.vault(plugin), Bukkit::getOfflinePlayer);
    }

    CompanyReclaimService(Stonks plugin, CompanyFundsActions.Wallet wallet, Function<UUID, OfflinePlayer> players) {
        this.plugin = plugin;
        this.wallet = wallet;
        this.players = players;
    }

    public boolean enabled() {
        return plugin.getConfig() == null
                || plugin.getConfig().getBoolean("Stonks.Bankruptcy.Reclaim.Enabled", true);
    }

    /** The bankrupt company with this name (case ignored), or null. */
    public CompanyDao findBankrupt(String name) {
        if (name == null || plugin.getCompaniesService() == null) return null;
        String wanted = name.trim().toLowerCase(Locale.ROOT);
        return plugin.getCompaniesService().getAllCompanies().stream()
                .filter(company -> company.getName() != null && company.isBankrupt()
                        && company.getName().trim().toLowerCase(Locale.ROOT).equals(wanted))
                .findFirst().orElse(null);
    }

    /** The price the company trades again at: its last price before the crash, else its starting price. */
    public static double revivalPrice(CompanyDao company) {
        Double last = company.getBankruptcyPreviousPrice();
        if (last != null && Double.isFinite(last) && last > 0) return last;
        double initial = company.getInitialSharePrice();
        return Double.isFinite(initial) && initial > 0 ? initial : Double.NaN;
    }

    /** What the new owner pays, rounded down to what the economy can move; NaN when it cannot be worked out. */
    public double debt(CompanyDao company) {
        double price = revivalPrice(company);
        if (!Double.isFinite(price) || company.getTotalShares() <= 0) return Double.NaN;
        double debt = Math.max(price * company.getTotalShares() * debtRate(), minimumDebt());
        debt = CompanyFundsService.floor(debt, wallet.fractionalDigits());
        return Double.isFinite(debt) && debt > 0 ? debt : Double.NaN;
    }

    public Result reclaim(UUID newOwner, String name) {
        if (!enabled()) return Result.of(Status.DISABLED);
        if (newOwner == null) return Result.of(Status.NOT_FOUND);
        CompaniesService companies = plugin.getCompaniesService();
        PlayersService holdersService = plugin.getPlayersService();
        CompanyFundsService funds = plugin.getCompanyFundsService();
        synchronized (MarketTransactionLocks.companyAllocation()) {
            CompanyDao found = findBankrupt(name);
            if (found == null) {
                return Result.of(companies != null && companies.companyNameExists(name)
                        ? Status.NOT_BANKRUPT : Status.NOT_FOUND);
            }
            long companyId = found.getId();
            synchronized (MarketTransactionLocks.company(companyId)) {
                synchronized (MarketTransactionLocks.player(newOwner)) {
                    CompanyDao company = companies.getCompanyById(companyId);
                    if (company == null) return Result.of(Status.NOT_FOUND);
                    if (!company.isBankrupt()) return Result.of(Status.NOT_BANKRUPT);
                    if (funds != null && funds.enabled() && funds.hasPending(companyId)) {
                        return Result.of(Status.BLOCKED_PENDING_REVIEW, company, 0);
                    }
                    double debt = debt(company);
                    double price = revivalPrice(company);
                    if (!Double.isFinite(debt) || !Double.isFinite(price)) {
                        return Result.of(Status.INVALID_DEBT, company, 0);
                    }

                    EconomyMutationResult paid = call(() -> wallet.withdraw(players.apply(newOwner), debt), debt);
                    if (paid.outcome() == EconomyMutationOutcome.DEFINITE_REJECTED) {
                        return Result.of(Status.INSUFFICIENT_PLAYER_BALANCE, company, debt);
                    }
                    if (paid.outcome() != EconomyMutationOutcome.CONFIRMED) {
                        severe("Reclaim of company " + companyId + " by " + newOwner + ": the debt payment of " + debt
                                + " has an unconfirmed Vault outcome; nothing else was changed.");
                        return Result.of(Status.NEEDS_REVIEW, company, debt);
                    }

                    // Anything a resolved payout left in the bankrupt company's funds belongs to the server.
                    if (funds != null && funds.enabled() && funds.balance(companyId) > 0) {
                        CompanyFundsActions.closeToTreasury(plugin, funds, companyId, "RECLAIM");
                    }

                    long now = System.currentTimeMillis();
                    SizedStack<QuoteDao> history = company.getHistoric() == null ? new SizedStack<>(500)
                            : company.getHistoric().fromList(new ArrayList<>(company.getHistoric()));
                    history.push(new QuoteDao(0, price, now));
                    CompanyDao revived = CompanyDao.builder()
                            .id(company.getId())
                            .name(company.getName())
                            .description(company.getDescription())
                            .icon(company.getIcon())
                            .initialSharePrice(price)
                            .currentSharePrice(price)
                            .risk(company.getRisk())
                            .totalShares(company.getTotalShares())
                            .availableShares(0)
                            .historic(history)
                            .ownerUuid(newOwner.toString())
                            .bankrupt(false)
                            .build();
                    boolean saved;
                    try {
                        saved = companies.persistSchedulerSnapshot(revived);
                    } catch (RuntimeException e) {
                        saved = false;
                    }
                    if (!saved) {
                        EconomyMutationResult refund = call(() -> wallet.deposit(players.apply(newOwner), debt), debt);
                        if (refund.outcome() == EconomyMutationOutcome.CONFIRMED) {
                            return Result.of(Status.FAILED_REFUNDED, company, debt);
                        }
                        severe("Reclaim of company " + companyId + ": " + debt + " was taken from " + newOwner
                                + " but the company could not be saved and the refund was not confirmed.");
                        return Result.of(Status.NEEDS_REVIEW, company, debt);
                    }

                    // The old shareholders lose their positions; the new owner gets every share.
                    Map<UUID, Integer> holders = holdersService == null ? Map.of()
                            : holdersService.getShareholdersForCompany(companyId);
                    List<String> problems = new ArrayList<>();
                    for (Map.Entry<UUID, Integer> holder : holders.entrySet()) {
                        boolean removed;
                        try {
                            removed = holdersService.removeSharesFromPlayer(holder.getKey(), companyId, holder.getValue());
                        } catch (RuntimeException e) {
                            removed = false;
                        }
                        if (!removed) problems.add(holder.getValue() + " old shares of " + holder.getKey());
                    }
                    boolean granted;
                    try {
                        granted = holdersService != null
                                && holdersService.addSharesToPlayer(newOwner, revived, revived.getTotalShares());
                    } catch (RuntimeException e) {
                        granted = false;
                    }
                    if (!granted) problems.add(revived.getTotalShares() + " shares for the new owner " + newOwner);

                    TreasuryService.credit(plugin.getTreasuryService(), debt);
                    CompanyFundsActions.clearWithdrawCooldown(companyId);
                    PriceHistoryLog.record(plugin.getPriceHistoryLog(), companyId, revived.getName(), revived.getRisk(),
                            PriceHistoryLog.Source.RECLAIM, revived.getTotalShares(), 0, price, 0);
                    if (!problems.isEmpty()) {
                        severe("Company " + companyId + " was reclaimed by " + newOwner + " (debt " + debt
                                + " paid) but these share changes could not be saved: " + String.join("; ", problems));
                        return new Result(Status.NEEDS_REVIEW, revived, debt, holders.keySet());
                    }
                    return new Result(Status.SUCCESS, revived, debt, holders.keySet());
                }
            }
        }
    }

    private double debtRate() {
        double rate = plugin.getConfig() == null ? 1.0
                : plugin.getConfig().getDouble("Stonks.Bankruptcy.Reclaim.DebtRate", 1.0);
        return Double.isFinite(rate) && rate >= 0 ? rate : 1.0;
    }

    private double minimumDebt() {
        double minimum = plugin.getConfig() == null ? 0
                : plugin.getConfig().getDouble("Stonks.Bankruptcy.Reclaim.MinimumDebt", 0);
        return Double.isFinite(minimum) && minimum > 0 ? minimum : 0;
    }

    private EconomyMutationResult call(java.util.function.Supplier<EconomyMutationResult> mutation, double amount) {
        try {
            EconomyMutationResult result = mutation.get();
            return result != null ? result
                    : new EconomyMutationResult(EconomyMutationOutcome.AMBIGUOUS, amount, null, null, null, "no result");
        } catch (RuntimeException e) {
            return new EconomyMutationResult(EconomyMutationOutcome.AMBIGUOUS, amount, null, null, null,
                    e.getClass().getSimpleName());
        }
    }

    private void severe(String message) {
        if (plugin.getLogger() != null) plugin.getLogger().severe(message);
    }
}
