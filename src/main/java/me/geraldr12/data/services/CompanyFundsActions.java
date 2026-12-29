package me.geraldr12.data.services;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.economy.EconomyMutationOutcome;
import me.geraldr12.economy.EconomyMutationResult;
import me.geraldr12.economy.VaultEconomyMutationGateway;
import me.geraldr12.utils.MarketTransactionLocks;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;

/**
 * What players and staff do with a company's funds. Every movement takes gold from somewhere real (a player or the
 * treasury account) and puts it somewhere real; nothing here creates gold.
 */
public final class CompanyFundsActions {

    /** The economy side, so the rules can be tested without Vault. */
    public interface Wallet {
        int fractionalDigits();
        EconomyMutationResult withdraw(OfflinePlayer player, double amount);
        EconomyMutationResult deposit(OfflinePlayer player, double amount);
    }

    public enum Status {
        SUCCESS,
        DISABLED,
        NOT_OWNER,
        INVALID_AMOUNT,
        BLOCKED_PENDING_REVIEW,
        INSUFFICIENT_PLAYER_BALANCE,
        INSUFFICIENT_COMPANY_FUNDS,
        NO_SHAREHOLDERS,
        TOO_SMALL,
        REJECTED,
        NEEDS_REVIEW,
        WITHDRAW_DISABLED,
        COOLDOWN
    }

    /** Last successful withdrawal per company (in memory: a restart clears the cooldowns). */
    private static final Map<Long, Long> WITHDRAW_COOLDOWNS = new java.util.concurrent.ConcurrentHashMap<>();

    /** {@code amount} is what moved; {@code paidHolders} counts dividend recipients. */
    public record Result(Status status, double amount, int paidHolders, String operationId) {
        static Result of(Status status) {
            return new Result(status, 0, 0, null);
        }
    }

    private final Stonks plugin;
    private final CompanyFundsService funds;
    private final Wallet wallet;
    private final Function<UUID, OfflinePlayer> players;

    public CompanyFundsActions(Stonks plugin) {
        this(plugin, plugin.getCompanyFundsService(), vault(plugin), Bukkit::getOfflinePlayer);
    }

    CompanyFundsActions(Stonks plugin, CompanyFundsService funds, Wallet wallet,
                        Function<UUID, OfflinePlayer> players) {
        this.plugin = plugin;
        this.funds = funds;
        this.wallet = wallet;
        this.players = players;
    }

    static Wallet vault(Stonks plugin) {
        return new Wallet() {
            private VaultEconomyMutationGateway gateway() {
                return new VaultEconomyMutationGateway(plugin.getEconomy());
            }

            @Override
            public int fractionalDigits() {
                return plugin.getEconomy() == null ? 0 : plugin.getEconomy().fractionalDigits();
            }

            @Override
            public EconomyMutationResult withdraw(OfflinePlayer player, double amount) {
                return gateway().withdraw(player, amount);
            }

            @Override
            public EconomyMutationResult deposit(OfflinePlayer player, double amount) {
                return gateway().deposit(player, amount);
            }
        };
    }

    /** The owner puts their own gold into the company. */
    public Result deposit(UUID owner, long companyId, double requested) {
        if (funds == null || !funds.enabled()) return Result.of(Status.DISABLED);
        synchronized (MarketTransactionLocks.company(companyId)) {
            CompanyDao company = company(companyId);
            if (company == null || company.isBankrupt() || !isOwner(company, owner)) return Result.of(Status.NOT_OWNER);
            if (funds.hasPending(companyId)) return Result.of(Status.BLOCKED_PENDING_REVIEW);
            double amount = CompanyFundsService.floor(requested, wallet.fractionalDigits());
            if (!(amount > 0)) return Result.of(Status.INVALID_AMOUNT);
            String operationId = "DEPOSIT:" + UUID.randomUUID();
            EconomyMutationResult paid = call(() -> wallet.withdraw(players.apply(owner), amount), amount);
            if (paid.outcome() == EconomyMutationOutcome.DEFINITE_REJECTED) {
                return new Result(Status.INSUFFICIENT_PLAYER_BALANCE, amount, 0, operationId);
            }
            if (paid.outcome() != EconomyMutationOutcome.CONFIRMED) {
                severe("Deposit " + operationId + " of " + amount + " to company " + companyId
                        + " has an unconfirmed Vault outcome; nothing was credited.");
                return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
            }
            if (!funds.credit(companyId, amount, operationId)) {
                severe("Deposit " + operationId + ": " + amount + " gold left player " + owner
                        + " but could not be credited to company " + companyId + ".");
                return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
            }
            return new Result(Status.SUCCESS, amount, 0, operationId);
        }
    }

    /**
     * Pays {@code requested} out of the company's funds to every shareholder, per share. The share of each holder
     * is rounded down to what the economy can pay; the remainder stays in the company. A tax
     * ({@code Stonks.Taxes.Dividend}) goes to the treasury.
     */
    public Result dividend(UUID owner, long companyId, double requested) {
        if (funds == null || !funds.enabled()) return Result.of(Status.DISABLED);
        synchronized (MarketTransactionLocks.company(companyId)) {
            CompanyDao company = company(companyId);
            if (company == null || company.isBankrupt() || !isOwner(company, owner)) return Result.of(Status.NOT_OWNER);
            if (funds.hasPending(companyId)) return Result.of(Status.BLOCKED_PENDING_REVIEW);
            int digits = wallet.fractionalDigits();
            double amount = CompanyFundsService.floor(requested, digits);
            if (!(amount > 0)) return Result.of(Status.INVALID_AMOUNT);
            if (amount > funds.balance(companyId)) {
                return new Result(Status.INSUFFICIENT_COMPANY_FUNDS, funds.balance(companyId), 0, null);
            }
            Map<UUID, Integer> holders = new TreeMap<>(plugin.getPlayersService().getShareholdersForCompany(companyId));
            long issued = holders.values().stream().mapToLong(Integer::longValue).sum();
            if (issued <= 0) return Result.of(Status.NO_SHAREHOLDERS);
            double tax = CompanyFundsService.floor(amount * dividendTax(), digits);
            double distributable = CompanyFundsService.add(amount, -tax);
            List<Map.Entry<UUID, Double>> payouts = new ArrayList<>();
            for (Map.Entry<UUID, Integer> holder : holders.entrySet()) {
                double share = CompanyFundsService.floor(distributable * holder.getValue() / issued, digits);
                if (share > 0) payouts.add(Map.entry(holder.getKey(), share));
            }
            if (payouts.isEmpty()) return Result.of(Status.TOO_SMALL);
            String batch = "DIVIDEND:" + UUID.randomUUID();
            if (tax > 0 && !toTreasury(companyId, tax, batch + ":tax")) {
                return new Result(Status.NEEDS_REVIEW, 0, 0, batch);
            }
            double paid = tax;
            int count = 0;
            for (Map.Entry<UUID, Double> payout : payouts) {
                String operationId = batch + ":" + payout.getKey();
                if (!funds.reserve(companyId, payout.getValue(), operationId, "DIVIDEND", payout.getKey().toString())) {
                    return new Result(Status.NEEDS_REVIEW, paid, count, batch);
                }
                EconomyMutationResult result = call(() -> wallet.deposit(players.apply(payout.getKey()),
                        payout.getValue()), payout.getValue());
                if (result.outcome() == EconomyMutationOutcome.CONFIRMED) {
                    funds.settle(operationId);
                    paid = CompanyFundsService.add(paid, payout.getValue());
                    count++;
                } else if (result.outcome() == EconomyMutationOutcome.DEFINITE_REJECTED) {
                    funds.release(operationId);
                } else {
                    severe("Dividend payout " + operationId + " has an unconfirmed Vault outcome;"
                            + " the company is paused and the rest of this dividend was not paid.");
                    return new Result(Status.NEEDS_REVIEW, paid, count, batch);
                }
            }
            return new Result(Status.SUCCESS, paid, count, batch);
        }
    }

    /**
     * A linked QuickShop shop sold items: part of what its owner received becomes the company's funds.
     * The shop owner is charged; if Vault refuses, nothing is credited.
     */
    public Result shopShare(UUID shopOwner, long companyId, double saleValue, String operationId) {
        if (funds == null || !funds.enabled() || shopOwner == null) return Result.of(Status.DISABLED);
        double rate = shopRevenueShare();
        double amount = CompanyFundsService.floor(saleValue * rate, wallet.fractionalDigits());
        if (!(amount > 0)) return Result.of(Status.TOO_SMALL);
        synchronized (MarketTransactionLocks.company(companyId)) {
            CompanyDao company = company(companyId);
            if (company == null || company.isBankrupt()) return Result.of(Status.NOT_OWNER);
            if (funds.hasPending(companyId)) return Result.of(Status.BLOCKED_PENDING_REVIEW);
            if (funds.hasCredited(operationId)) return new Result(Status.SUCCESS, 0, 0, operationId);
            EconomyMutationResult taken = call(() -> wallet.withdraw(players.apply(shopOwner), amount), amount);
            if (taken.outcome() == EconomyMutationOutcome.DEFINITE_REJECTED) {
                return new Result(Status.REJECTED, amount, 0, operationId);
            }
            if (taken.outcome() != EconomyMutationOutcome.CONFIRMED) {
                severe("Shop share " + operationId + " for company " + companyId
                        + " has an unconfirmed Vault outcome; nothing was credited.");
                return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
            }
            if (!funds.credit(companyId, amount, operationId)) {
                severe("Shop share " + operationId + ": " + amount + " gold left " + shopOwner
                        + " but could not be credited to company " + companyId + ".");
                return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
            }
            return new Result(Status.SUCCESS, amount, 0, operationId);
        }
    }

    /** Staff moves gold from the treasury account into a company (for example to back old shares). */
    public Result grantFromTreasury(long companyId, double requested) {
        if (funds == null || !funds.enabled()) return Result.of(Status.DISABLED);
        TreasuryService treasury = plugin.getTreasuryService();
        if (treasury == null || !treasury.enabled()) return Result.of(Status.DISABLED);
        synchronized (MarketTransactionLocks.company(companyId)) {
            CompanyDao company = company(companyId);
            if (company == null || company.isBankrupt()) return Result.of(Status.NOT_OWNER);
            if (funds.hasPending(companyId)) return Result.of(Status.BLOCKED_PENDING_REVIEW);
            double amount = treasury.toEconomy(requested);
            if (!(amount > 0)) return Result.of(Status.INVALID_AMOUNT);
            if (!treasury.grant(amount)) return new Result(Status.INSUFFICIENT_PLAYER_BALANCE, amount, 0, null);
            String operationId = "GRANT:" + UUID.randomUUID();
            if (!funds.credit(companyId, amount, operationId)) {
                severe("Grant " + operationId + ": " + amount + " gold left the treasury but could not be credited"
                        + " to company " + companyId + ".");
                return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
            }
            return new Result(Status.SUCCESS, amount, 0, operationId);
        }
    }

    /**
     * The owner takes gold out of the company. Only the surplus can leave: the company always keeps
     * {@code shares held by other players × current price × Stonks.CompanyFunds.Withdraw.ReserveRatio}, so
     * every other shareholder can still be paid when they sell. A tax ({@code Withdraw.Tax}) goes to the treasury.
     * {@code amount} in the result is what left the company (payout plus tax); when refused for exceeding the
     * surplus it is the most that can be withdrawn.
     */
    public Result withdraw(UUID owner, long companyId, double requested) {
        if (funds == null || !funds.enabled()) return Result.of(Status.DISABLED);
        if (!withdrawEnabled()) return Result.of(Status.WITHDRAW_DISABLED);
        synchronized (MarketTransactionLocks.company(companyId)) {
            CompanyDao company = company(companyId);
            if (company == null || company.isBankrupt() || !isOwner(company, owner)) return Result.of(Status.NOT_OWNER);
            if (funds.hasPending(companyId)) return Result.of(Status.BLOCKED_PENDING_REVIEW);
            long waitMinutes = cooldownRemainingMinutes(companyId);
            if (waitMinutes > 0) return new Result(Status.COOLDOWN, waitMinutes, 0, null);
            int digits = wallet.fractionalDigits();
            double amount = CompanyFundsService.floor(requested, digits);
            if (!(amount > 0)) return Result.of(Status.INVALID_AMOUNT);
            double available = withdrawable(company, digits);
            if (amount > available) return new Result(Status.INSUFFICIENT_COMPANY_FUNDS, available, 0, null);
            double tax = CompanyFundsService.floor(amount * withdrawTax(), digits);
            double payout = CompanyFundsService.add(amount, -tax);
            if (!(payout > 0)) return Result.of(Status.TOO_SMALL);
            String operationId = "WITHDRAW:" + UUID.randomUUID();
            if (tax > 0 && !toTreasury(companyId, tax, operationId + ":tax")) {
                return new Result(Status.NEEDS_REVIEW, 0, 0, operationId);
            }
            if (!funds.reserve(companyId, payout, operationId, "WITHDRAW", owner.toString())) {
                return new Result(Status.NEEDS_REVIEW, tax, 0, operationId);
            }
            EconomyMutationResult paid = call(() -> wallet.deposit(players.apply(owner), payout), payout);
            if (paid.outcome() == EconomyMutationOutcome.CONFIRMED) {
                funds.settle(operationId);
                WITHDRAW_COOLDOWNS.put(companyId, System.currentTimeMillis());
                return new Result(Status.SUCCESS, amount, 0, operationId);
            }
            if (paid.outcome() == EconomyMutationOutcome.DEFINITE_REJECTED) {
                funds.release(operationId);
                return new Result(Status.REJECTED, payout, 0, operationId);
            }
            severe("Withdrawal " + operationId + " of " + payout + " from company " + companyId
                    + " has an unconfirmed Vault outcome; the company is paused until staff resolves it.");
            return new Result(Status.NEEDS_REVIEW, amount, 0, operationId);
        }
    }

    /** What the owner could withdraw right now (before tax), rounded down to what the economy can pay. */
    public double withdrawable(long companyId) {
        CompanyDao company = company(companyId);
        if (funds == null || company == null || company.isBankrupt()) return 0;
        return withdrawable(company, wallet.fractionalDigits());
    }

    /** Gold the company must keep to pay back every share held by players other than the owner. */
    public double withdrawReserve(CompanyDao company) {
        long others = 0;
        Map<UUID, Integer> holders = plugin.getPlayersService() == null ? Map.of()
                : plugin.getPlayersService().getShareholdersForCompany(company.getId());
        for (Map.Entry<UUID, Integer> holder : holders.entrySet()) {
            if (!isOwner(company, holder.getKey())) others += holder.getValue();
        }
        double price = Double.isFinite(company.getCurrentSharePrice()) ? company.getCurrentSharePrice() : 0;
        return others * price * reserveRatio();
    }

    private double withdrawable(CompanyDao company, int digits) {
        double surplus = funds.balance(company.getId()) - withdrawReserve(company);
        return surplus > 0 ? CompanyFundsService.floor(surplus, digits) : 0;
    }

    private long cooldownRemainingMinutes(long companyId) {
        long cooldown = withdrawCooldownMinutes() * 60_000L;
        Long last = WITHDRAW_COOLDOWNS.get(companyId);
        if (cooldown <= 0 || last == null) return 0;
        long left = last + cooldown - System.currentTimeMillis();
        return left > 0 ? (left + 59_999L) / 60_000L : 0;
    }

    /** Forgets every withdrawal cooldown (tests, and a company that changed hands). */
    static void resetWithdrawCooldowns() {
        WITHDRAW_COOLDOWNS.clear();
    }

    public static void clearWithdrawCooldown(long companyId) {
        WITHDRAW_COOLDOWNS.remove(companyId);
    }

    /**
     * Closes a bankrupt company's funds. With {@code Stonks.StockCrash.FundsToOwner} (default) the whole balance is
     * paid to the owner; a company without an owner, or a payout the economy definitely refuses, goes to the
     * treasury instead. An ambiguous payout stays pending for staff review. Returns what left the company.
     */
    public static double closeOnBankruptcy(Stonks plugin, CompanyFundsService funds, long companyId,
                                           String ownerUuid, String reason) {
        if (funds == null || !funds.enabled()) return 0;
        UUID owner = parseUuid(ownerUuid);
        boolean toOwner = plugin.getConfig() == null
                || plugin.getConfig().getBoolean("Stonks.StockCrash.FundsToOwner", true);
        if (!toOwner || owner == null) return closeToTreasury(plugin, funds, companyId, reason);
        return new CompanyFundsActions(plugin, funds, vault(plugin), Bukkit::getOfflinePlayer)
                .payOwnerOnClose(companyId, owner, reason);
    }

    double payOwnerOnClose(long companyId, UUID owner, String reason) {
        synchronized (MarketTransactionLocks.company(companyId)) {
            double balance = funds.balance(companyId);
            if (!(balance > 0)) {
                funds.remove(companyId);
                return 0;
            }
            String operationId = reason + ":OWNER:" + companyId + ":" + UUID.randomUUID();
            if (!funds.reserve(companyId, balance, operationId, "OWNER", owner.toString())) {
                severe("Company " + companyId + " funds could not be reserved for the owner payout.");
                return 0;
            }
            double payout = CompanyFundsService.floor(balance, wallet.fractionalDigits());
            // Less than one payable unit: nothing to send the owner, it all goes to the treasury.
            EconomyMutationOutcome outcome = payout > 0
                    ? call(() -> wallet.deposit(players.apply(owner), payout), payout).outcome()
                    : EconomyMutationOutcome.DEFINITE_REJECTED;
            if (outcome == EconomyMutationOutcome.AMBIGUOUS) {
                severe("Bankruptcy payout " + operationId + " of " + payout + " to owner " + owner
                        + " has an unconfirmed Vault outcome; resolve it with /invest admin funds resolve.");
                return 0;
            }
            boolean confirmed = outcome == EconomyMutationOutcome.CONFIRMED;
            // Sub-unit remainders (and a refused payout) stay in the economy through the treasury.
            double toTreasury = confirmed ? CompanyFundsService.add(balance, -payout) : balance;
            if (!confirmed && payout > 0) {
                plugin.getLogger().warning("The economy refused the bankruptcy payout of company " + companyId
                        + " to its owner; " + balance + " went to the treasury instead.");
            }
            TreasuryService.credit(plugin.getTreasuryService(), toTreasury);
            if (!funds.settle(operationId)) {
                severe("Company " + companyId + " bankruptcy payout " + operationId + " could not be settled.");
            }
            funds.remove(companyId);
            return confirmed ? payout : 0;
        }
    }

    private static UUID parseUuid(String value) {
        try {
            return value == null || value.isBlank() ? null : UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Closes a company's funds (bankruptcy, staff removal, or what an owner's payout left): the whole balance goes
     * to the treasury, so investors lose their money but the gold stays in the economy.
     */
    public static double closeToTreasury(Stonks plugin, CompanyFundsService funds, long companyId, String reason) {
        if (funds == null || !funds.enabled()) return 0;
        String operationId = reason + ":" + companyId + ":" + UUID.randomUUID();
        double amount = funds.drain(companyId, operationId, "TREASURY");
        if (amount > 0) {
            TreasuryService.credit(plugin.getTreasuryService(), amount);
            if (!funds.settle(operationId)) {
                plugin.getLogger().severe("Company " + companyId + " funds moved to the treasury but operation "
                        + operationId + " could not be settled.");
            }
        }
        funds.remove(companyId);
        return amount;
    }

    private boolean toTreasury(long companyId, double amount, String operationId) {
        if (!funds.reserve(companyId, amount, operationId, "TREASURY", null)) return false;
        TreasuryService.credit(plugin.getTreasuryService(), amount);
        return funds.settle(operationId);
    }

    private double dividendTax() {
        double rate = plugin.getConfig() == null ? 0 : plugin.getConfig().getDouble("Stonks.Taxes.Dividend", 0.0);
        return Double.isFinite(rate) && rate >= 0 && rate < 1 ? rate : 0;
    }

    private boolean withdrawEnabled() {
        return plugin.getConfig() == null
                || plugin.getConfig().getBoolean("Stonks.CompanyFunds.Withdraw.Enabled", true);
    }

    private double reserveRatio() {
        double ratio = plugin.getConfig() == null ? 1.0
                : plugin.getConfig().getDouble("Stonks.CompanyFunds.Withdraw.ReserveRatio", 1.0);
        return Double.isFinite(ratio) && ratio >= 0 ? ratio : 1.0;
    }

    private double withdrawTax() {
        double rate = plugin.getConfig() == null ? 0
                : plugin.getConfig().getDouble("Stonks.CompanyFunds.Withdraw.Tax", 0.05);
        return Double.isFinite(rate) && rate >= 0 && rate < 1 ? rate : 0;
    }

    private long withdrawCooldownMinutes() {
        long minutes = plugin.getConfig() == null ? 0
                : plugin.getConfig().getLong("Stonks.CompanyFunds.Withdraw.CooldownMinutes", 60);
        return Math.max(0, minutes);
    }

    private double shopRevenueShare() {
        double rate = plugin.getConfig() == null ? 0
                : plugin.getConfig().getDouble("Stonks.CompanyFunds.ShopRevenueShare", 0.05);
        return Double.isFinite(rate) && rate >= 0 && rate <= 1 ? rate : 0;
    }

    private CompanyDao company(long companyId) {
        return plugin.getCompaniesService() == null ? null : plugin.getCompaniesService().getCompanyById(companyId);
    }

    private static boolean isOwner(CompanyDao company, UUID player) {
        return player != null && player.toString().equals(company.getOwnerUuid());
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
