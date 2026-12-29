package me.geraldr12.commands;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.data.services.CompanyReclaimService;
import me.geraldr12.utils.FormattingUtils;
import me.geraldr12.utils.MarketTransactionLocks;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.text.MessageFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * {@code /invest company reclaim <name> [confirm]}: shows what taking over a bankrupt company costs, and with
 * {@code confirm} pays its debt to the server and takes it over.
 */
public class ReclaimCommand implements MainCommand.SubCommand {

    private final Stonks plugin;

    public ReclaimCommand(Stonks plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(Player player, String[] args) {
        if (args.length < 1) {
            tell(player, "Usage: /invest company reclaim <name> [confirm]");
            return true;
        }
        CompanyReclaimService reclaim = new CompanyReclaimService(plugin);
        if (!reclaim.enabled()) {
            tell(player, message("reclaimDisabled"));
            return true;
        }
        String name = args[0];
        CompanyDao company = reclaim.findBankrupt(name);
        if (company == null) {
            tell(player, plugin.getCompaniesService().companyNameExists(name)
                    ? MessageFormat.format(message("reclaimNotBankrupt"), name)
                    : plugin.getMessages().getInvalidCompany());
            return true;
        }
        double debt = reclaim.debt(company);
        if (!Double.isFinite(debt)) {
            tell(player, message("reclaimInvalidDebt"));
            return true;
        }
        if (args.length < 2 || !args[1].equalsIgnoreCase("confirm")) {
            tell(player, MessageFormat.format(message("reclaimInfo"), company.getName(),
                    FormattingUtils.formatDouble(debt), company.getTotalShares(),
                    FormattingUtils.formatDouble(CompanyReclaimService.revivalPrice(company))));
            return true;
        }
        if (!MarketTransactionLocks.isFinanciallyReady(plugin, plugin.getTransactionJournal(),
                player.getUniqueId(), company.getId())) {
            tell(player, "Transactions are temporarily unavailable or require reconciliation; try again later.");
            return true;
        }

        CompanyReclaimService.Result result = reclaim.reclaim(player.getUniqueId(), name);
        switch (result.status()) {
            case SUCCESS -> {
                tell(player, MessageFormat.format(message("reclaimSuccess"), result.company().getName(),
                        FormattingUtils.formatDouble(result.debt()), result.company().getTotalShares()));
                afterReclaim(player, result);
            }
            case NEEDS_REVIEW -> {
                tell(player, message("fundsNeedsReview"));
                // The company may already trade again even though some share change needs staff.
                if (result.company() != null && result.company().isTrading()) afterReclaim(player, result);
            }
            case INSUFFICIENT_PLAYER_BALANCE -> tell(player, MessageFormat.format(
                    plugin.getMessages().getInsufficientMoney(), result.debt()));
            case BLOCKED_PENDING_REVIEW -> tell(player, message("fundsPendingReview"));
            case NOT_BANKRUPT -> tell(player, MessageFormat.format(message("reclaimNotBankrupt"), name));
            case NOT_FOUND -> tell(player, plugin.getMessages().getInvalidCompany());
            case DISABLED -> tell(player, message("reclaimDisabled"));
            case INVALID_DEBT -> tell(player, message("reclaimInvalidDebt"));
            case FAILED_REFUNDED -> tell(player, message("reclaimFailedRefunded"));
        }
        return true;
    }

    private void afterReclaim(Player player, CompanyReclaimService.Result result) {
        CompanyDao revived = result.company();
        notifyOldHolders(result, player.getUniqueId());
        if (plugin.getSignsService() != null) {
            plugin.getSignsService().updateBukkitSignsByCompany(revived.getId());
        }
        plugin.getLogger().info(player.getName() + " reclaimed bankrupt company " + revived.getId()
                + " (" + revived.getName() + ") for " + result.debt() + ".");
    }

    private void notifyOldHolders(CompanyReclaimService.Result result, UUID newOwner) {
        if (plugin.getServer() == null) return;
        String text = MessageFormat.format(message("reclaimHolderNotice"), result.company().getName());
        for (UUID holder : result.removedHolders()) {
            if (holder.equals(newOwner)) continue;
            Player online = plugin.getServer().getPlayer(holder);
            if (online != null) tell(online, text);
        }
    }

    /** The notice {@code create} shows when the name belongs to a bankrupt company; null when it does not. */
    public static String bankruptNameNotice(Stonks plugin, String name) {
        CompanyReclaimService reclaim = new CompanyReclaimService(plugin);
        if (!reclaim.enabled()) return null;
        CompanyDao company = reclaim.findBankrupt(name);
        if (company == null) return null;
        double debt = reclaim.debt(company);
        if (!Double.isFinite(debt)) return null;
        String text = plugin.getMessages().getMessageByKey("reclaimBankruptExists");
        return text == null ? null : MessageFormat.format(text, company.getName(), FormattingUtils.formatDouble(debt));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, String[] args) {
        if (args.length == 1) {
            String typed = args[0].toLowerCase(Locale.ROOT);
            return plugin.getCompaniesService().getAllCompanies().stream()
                    .filter(CompanyDao::isBankrupt).map(CompanyDao::getName)
                    .filter(n -> n != null && n.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
        }
        if (args.length == 2) return List.of("confirm");
        return List.of();
    }

    private String message(String key) {
        return plugin.getMessages().getMessageByKey(key);
    }

    private void tell(Player player, String text) {
        player.sendMessage(plugin.getMessages().getPluginPrefix() + text);
    }
}
