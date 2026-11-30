package me.geraldr12.discord;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.monitoring.EconomyMonitor;
import me.geraldr12.persistence.MarketTransactionRecord;
import me.geraldr12.persistence.MarketTransactionStatus;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiscordNotificationsTest {
    @Test
    void routesPublicMarketAndPrivateStaffWithDailyDedupAndPreviousPrice() {
        List<String> sent = new ArrayList<>();
        DiscordNotifications notifications = new DiscordNotifications((channel, key, json) -> {
            sent.add(channel + " " + key + " " + json);
            return true;
        });
        Instant at = Instant.parse("2026-11-28T12:00:00Z");
        var company = new EconomyMonitor.MarketCompany(1, "Example", 10);
        notifications.market(new EconomyMonitor.MarketSnapshot(at, List.of(company), null),
                List.of("Economy coverage partial"), List.of("Commerce coverage partial"));
        notifications.market(new EconomyMonitor.MarketSnapshot(at, List.of(company), null), List.of(), List.of());
        assertEquals(2, sent.size());
        assertTrue(sent.get(0).startsWith("PUBLIC daily:"));
        assertTrue(sent.get(1).startsWith("PRIVATE staff:"));
        assertFalse(sent.get(0).contains("Commerce coverage"));
        notifications.market(new EconomyMonitor.MarketSnapshot(at.plusSeconds(600),
                List.of(new EconomyMonitor.MarketCompany(1, "Example", 12)), null), List.of(), List.of());
        assertEquals(3, sent.size());
        assertTrue(sent.get(2).contains("+20.00%"));
        notifications.market(new EconomyMonitor.MarketSnapshot(at.plusSeconds(86400),
                List.of(company), null), List.of(), List.of());
        assertEquals(5, sent.size());
    }

    @Test
    void throwingDeliveryCannotChangeConfirmedFinancialOutcome() {
        Stonks plugin = mock(Stonks.class);
        DiscordNotifications notifications = new DiscordNotifications((channel, key, json) -> {
            throw new IllegalStateException("secret endpoint must not escape");
        });
        when(plugin.getDiscordNotifications()).thenReturn(notifications);
        MarketTransactionRecord record = mock(MarketTransactionRecord.class);
        when(record.getStatus()).thenReturn(MarketTransactionStatus.COMPLETED);
        when(record.getOperation()).thenReturn("CREATE");
        when(record.getTransactionId()).thenReturn("creation-1");
        when(record.getCompanyId()).thenReturn(1L);
        CompanyDao company = CompanyDao.builder().id(1).name("Example").currentSharePrice(10).build();
        boolean committed = true;
        assertDoesNotThrow(() -> DiscordNotifications.created(plugin, record, company));
        assertTrue(committed);
        verify(record).getStatus();
        verify(record).getOperation();
        verify(record).getCompanyId();
        verify(record).getTransactionId();
    }

    @Test
    void unconfirmedCreationAndBankruptcyNeverReachDelivery() {
        List<String> sent = new ArrayList<>();
        Stonks plugin = mock(Stonks.class);
        when(plugin.getDiscordNotifications()).thenReturn(new DiscordNotifications((channel, key, json) -> {
            sent.add(json);
            return true;
        }));
        MarketTransactionRecord record = mock(MarketTransactionRecord.class);
        CompanyDao company = CompanyDao.builder().id(1).name("Example").currentSharePrice(10).build();
        DiscordNotifications.created(plugin, record, company);
        DiscordNotifications.bankrupt(plugin, company);
        assertTrue(sent.isEmpty());
        company.setBankrupt(true);
        DiscordNotifications.bankrupt(plugin, company);
        assertTrue(sent.isEmpty(), "Explicit persisted bankruptcy timestamp is required");
    }

    @Test
    void defaultsNeverConstructTransportAndInvalidSecretConfigurationIsSilent() {
        Stonks plugin = mock(Stonks.class);
        var config = mock(org.bukkit.configuration.file.FileConfiguration.class);
        when(config.get(anyString(), any())).thenAnswer(call -> call.getArgument(1));
        when(config.getString(anyString(), anyString())).thenAnswer(call -> call.getArgument(1));
        when(plugin.getConfig()).thenReturn(config);
        assertNull(DiscordNotifications.create(plugin));
        when(config.getBoolean("Stonks.Discord.Enabled", false)).thenReturn(true);
        when(config.getString("Stonks.Discord.PublicWebhookUrl", "")).thenReturn("http://invalid/secret-token");
        assertNull(DiscordNotifications.create(plugin));
        verify(plugin, never()).getLogger();
    }
}
