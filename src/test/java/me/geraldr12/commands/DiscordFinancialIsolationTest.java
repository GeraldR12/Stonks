package me.geraldr12.commands;

import com.sun.net.httpserver.HttpServer;
import me.geraldr12.discord.DiscordNotifications;
import me.geraldr12.persistence.MarketTransactionEffectState;
import me.geraldr12.persistence.MarketTransactionStatus;
import me.geraldr12.utils.MarketTransactionLocks;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiscordFinancialIsolationTest {
    @TempDir Path temp;

    @AfterEach
    void releaseFinancialAdmission() {
        try {
            assertEquals(0, MarketTransactionLocks.activeAdmissionCount());
        } finally {
            MarketTransactionLocks.revoke();
        }
    }

    @Test
    void notificationBoundaryExceptionCannotUndoCompletedCreation() {
        FinancialCommandFixture fixture = new FinancialCommandFixture(temp, true);
        when(fixture.plugin.getDiscordNotifications()).thenThrow(new IllegalStateException("notification boundary"));

        assertDoesNotThrow(fixture::command);

        verify(fixture.plugin).getDiscordNotifications();
        assertCompletedCreation(fixture);
    }

    @Test
    void failedCompletionMustNotAnnounceCreation() {
        FinancialCommandFixture fixture = new FinancialCommandFixture(temp, true);
        fixture.inject("complete");

        assertDoesNotThrow(fixture::command);

        verify(fixture.plugin, never()).getDiscordNotifications();
        assertEquals(MarketTransactionStatus.RECONCILIATION_REQUIRED, fixture.record().getStatus());
        fixture.verifyVault(1);
        verifyCreationMutations(fixture);
        verify(fixture.player, never()).sendMessage("Created Acme");
        verify(fixture.player).sendMessage("CRITICAL: company creation requires reconciliation.");
    }

    @Test
    void loopbackHttpFailureCannotUndoCompletedCreation() throws Exception {
        FinancialCommandFixture fixture = new FinancialCommandFixture(temp, true);
        CompletableFuture<String> failedRequest = new CompletableFuture<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/webhook", exchange -> {
            try (exchange) {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(500, -1);
                failedRequest.complete(body);
            } catch (Exception failure) {
                failedRequest.completeExceptionally(failure);
            }
        });
        server.start();
        try {
            // Avoid constructing Bukkit's legacy YAML representer against the runtime SnakeYAML API.
            YamlConfiguration config = mock(YamlConfiguration.class);
            when(config.get(anyString(), any())).thenAnswer(invocation -> invocation.getArgument(1));
            when(config.get("Stonks.Limits.MinSharePrice", 30)).thenReturn(-1);
            when(config.get("Stonks.Limits.MaxSharePrice", 50)).thenReturn(-1);
            when(config.getBoolean("Stonks.Discord.Enabled", false)).thenReturn(true);
            when(config.get("Stonks.Discord.MaxRetries", 3)).thenReturn(0);
            when(config.get("Stonks.Discord.TimeoutSeconds", 5)).thenReturn(2);
            when(config.getString("Stonks.Discord.PublicWebhookUrl", "")).thenReturn(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook");
            when(fixture.plugin.getConfig()).thenReturn(config);
            try (DiscordNotifications notifications = DiscordNotifications.create(fixture.plugin)) {
                assertNotNull(notifications);
                when(fixture.plugin.getDiscordNotifications()).thenReturn(notifications);

                assertDoesNotThrow(fixture::command);

                String request = failedRequest.get(5, TimeUnit.SECONDS);
                assertTrue(request.contains("Acme"), "Actual creation announcement must reach the loopback server");
                verify(fixture.plugin).getDiscordNotifications();
                assertCompletedCreation(fixture);
            }
        } finally {
            server.stop(0);
        }
    }

    private static void assertCompletedCreation(FinancialCommandFixture fixture) {
        var persisted = fixture.record();
        assertEquals(MarketTransactionStatus.COMPLETED, persisted.getStatus());
        assertFalse(persisted.getEffects().isEmpty());
        assertTrue(persisted.getEffects().stream()
                .allMatch(effect -> effect.getState() == MarketTransactionEffectState.CONFIRMED));
        fixture.verifyVault(1);
        verifyCreationMutations(fixture);
        verify(fixture.companies, never()).deleteCompany(anyLong());
        verify(fixture.players, never()).removeSharesFromPlayer(any(), anyLong(), anyInt());
        verify(fixture.player).sendMessage("Created Acme");
        assertFalse(MarketTransactionLocks.requiresPlayerReconciliation(fixture.playerId));
    }

    private static void verifyCreationMutations(FinancialCommandFixture fixture) {
        verify(fixture.companies).saveReservedCompany(fixture.company);
        verify(fixture.companies).removeSharesFromCompany(1, 10);
        verify(fixture.players).addSharesToPlayer(fixture.playerId, fixture.company, 10);
    }
}
