package me.geraldr12.commands;

import me.geraldr12.Stonks;
import me.geraldr12.monitoring.EconomyMonitor;
import org.bukkit.command.CommandSender;

import java.util.List;

/** Renders only the monitor's cached report; never initiates financial operations. */
public final class EconomyCommand {
    private final Stonks plugin;

    public EconomyCommand(Stonks plugin) {
        this.plugin = plugin;
    }

    public boolean execute(CommandSender sender, String[] args) {
        if (!sender.hasPermission("stonks.admin.econ")) {
            sender.sendMessage("You do not have permission to view the Stonks economy report.");
            return true;
        }
        if (args.length > 0 && "abuse".equalsIgnoreCase(args[0])) {
            return abuse(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
        }
        int page = 1;
        if (args.length > 1 || (args.length == 1 && !args[0].matches("[0-9]+"))) {
            return invalidPage(sender);
        }
        if (args.length == 1) {
            try {
                page = Integer.parseInt(args[0]);
            } catch (NumberFormatException exception) {
                return invalidPage(sender);
            }
            if (page <= 0) {
                return invalidPage(sender);
            }
        }
        EconomyMonitor monitor = plugin.getEconomyMonitor();
        List<String> lines = monitor == null ? null : monitor.report(page);
        if (lines == null) {
            sender.sendMessage("The Stonks economy monitor is initializing. Please try again shortly.");
            return true;
        }
        for (String line : lines) {
            sender.sendMessage(line);
        }
        return true;
    }

    private boolean abuse(CommandSender sender, String[] args) {
        int page = 1;
        try {
            if (args.length > 1 || (args.length == 1 && !args[0].matches("[0-9]+"))) {
                throw new NumberFormatException();
            }
            if (args.length == 1) page = Integer.parseInt(args[0]);
            if (page < 1) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            sender.sendMessage("Usage: /stonks econ abuse [page] (page must be a positive integer).");
            return true;
        }
        var monitor = plugin.getCommerceMonitor();
        List<String> lines = monitor == null ? List.of("Commerce observation is initializing.") : monitor.report(page);
        for (String line : lines) sender.sendMessage(line);
        return true;
    }

    private boolean invalidPage(CommandSender sender) {
        sender.sendMessage("Usage: /invest econ [page] (page must be a positive integer).");
        return true;
    }
}
