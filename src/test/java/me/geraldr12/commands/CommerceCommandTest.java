package me.geraldr12.commands;

import me.geraldr12.Stonks;
import me.geraldr12.monitoring.CommerceMonitor;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommerceCommandTest {
    @Test
    void permissionIsCheckedBeforeAccessingCommerceMonitor() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);
        new EconomyCommand(plugin).execute(sender, new String[]{"abuse"});
        verifyNoInteractions(plugin);
        verify(sender).sendMessage(contains("permission"));
    }

    @Test
    void abusePageUsesCommerceReportWithoutStartingFinancialReads() {
        Stonks plugin = mock(Stonks.class);
        CommerceMonitor monitor = new CommerceMonitor(plugin);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        when(plugin.getCommerceMonitor()).thenReturn(monitor);
        assertTrue(new EconomyCommand(plugin).execute(sender, new String[]{"abuse", "2"}));
        verify(sender).sendMessage("Commerce observation is inactive.");
        verify(plugin).getCommerceMonitor();
        verifyNoMoreInteractions(plugin);
    }

    @Test
    void malformedAbusePagesNeverAccessPlugin() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        EconomyCommand command = new EconomyCommand(plugin);
        for (String page : List.of("0", "-1", "2147483648", "a", "")) {
            command.execute(sender, new String[]{"abuse", page});
        }
        command.execute(sender, new String[]{"abuse", "1", "extra"});
        verifyNoInteractions(plugin);
    }
}
