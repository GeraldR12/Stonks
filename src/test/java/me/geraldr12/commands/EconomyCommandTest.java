package me.geraldr12.commands;

import me.geraldr12.Stonks;
import me.geraldr12.monitoring.EconomyMonitor;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconomyCommandTest {
    private MainCommand mainCommand(Stonks plugin) {
        PluginManager manager = mock(PluginManager.class);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class,
                withSettings().mockMaker(org.mockito.MockMakers.INLINE))) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            return new MainCommand(plugin);
        }
    }

    @Test
    void permissionDenialDoesNotAccessMonitor() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);

        assertTrue(new EconomyCommand(plugin).execute(sender, new String[0]));

        verify(sender).sendMessage("You do not have permission to view the Stonks economy report.");
        verifyNoInteractions(plugin);
    }

    @Test
    void consoleRouteDoesNotRequireUsePermissionAndRendersCachedReport() {
        Stonks plugin = mock(Stonks.class);
        EconomyMonitor monitor = mock(EconomyMonitor.class);
        CommandSender console = mock(CommandSender.class);
        when(console.hasPermission("stonks.admin.econ")).thenReturn(true);
        when(plugin.getEconomyMonitor()).thenReturn(monitor);
        when(monitor.report(1)).thenReturn(List.of("Cached economy report", "Treasury: UNAVAILABLE"));

        assertTrue(mainCommand(plugin).onCommand(console, null, "stonks", new String[]{"econ"}));

        verify(console, never()).hasPermission("stonks.use");
        verify(console).sendMessage("Cached economy report");
        verify(console).sendMessage("Treasury: UNAVAILABLE");
        verify(monitor).report(1);
        verifyNoMoreInteractions(monitor);
    }

    @Test
    void invalidPagesAreRejectedBeforeAccessingMonitor() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        EconomyCommand command = new EconomyCommand(plugin);

        for (String page : List.of("0", "-1", "+1", "1.0", "abc", "2147483648", " 1", "", "١")) {
            assertTrue(command.execute(sender, new String[]{page}));
        }
        assertTrue(command.execute(sender, new String[]{"1", "2"}));

        verifyNoInteractions(plugin);
        verify(sender, atLeastOnce()).sendMessage("Usage: /invest econ [page] (page must be a positive integer).");
    }

    @Test
    void explicitPageIsPassedToCachedReportWithoutOtherMonitorCalls() {
        Stonks plugin = mock(Stonks.class);
        EconomyMonitor monitor = mock(EconomyMonitor.class);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        when(plugin.getEconomyMonitor()).thenReturn(monitor);
        when(monitor.report(2)).thenReturn(List.of("Cached page two"));

        assertTrue(new EconomyCommand(plugin).execute(sender, new String[]{"2"}));

        verify(sender).sendMessage("Cached page two");
        verify(monitor).report(2);
        verifyNoMoreInteractions(monitor);
    }

    @Test
    void missingMonitorOrSnapshotReportsInitializing() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        EconomyCommand command = new EconomyCommand(plugin);

        assertTrue(command.execute(sender, new String[0]));
        EconomyMonitor monitor = mock(EconomyMonitor.class);
        when(plugin.getEconomyMonitor()).thenReturn(monitor);
        when(monitor.report(1)).thenReturn(null);
        assertTrue(command.execute(sender, new String[0]));

        verify(sender, times(2)).sendMessage("The Stonks economy monitor is initializing. Please try again shortly.");
    }

    @Test
    void unexpectedMonitorFailureIsNotSwallowedAsInvalidInput() {
        Stonks plugin = mock(Stonks.class);
        EconomyMonitor monitor = mock(EconomyMonitor.class);
        CommandSender sender = mock(CommandSender.class);
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        when(plugin.getEconomyMonitor()).thenReturn(monitor);
        when(monitor.report(1)).thenThrow(new IllegalStateException("monitor failure"));

        assertThrows(IllegalStateException.class,
                () -> new EconomyCommand(plugin).execute(sender, new String[0]));
    }

    @Test
    void tabCompletionOnlyOffersEconomyRouteToPermittedSenders() {
        Stonks plugin = mock(Stonks.class);
        CommandSender sender = mock(CommandSender.class);
        MainCommand command = mainCommand(plugin);

        assertFalse(command.onTabComplete(sender, null, "invest", new String[]{"e"}).contains("econ"));
        when(sender.hasPermission("stonks.admin.econ")).thenReturn(true);
        assertTrue(command.onTabComplete(sender, null, "invest", new String[]{"e"}).contains("econ"));
        assertEquals(List.of(), command.onTabComplete(sender, null, "invest", new String[]{"econ", ""}));
    }
}
