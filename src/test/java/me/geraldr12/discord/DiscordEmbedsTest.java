package me.geraldr12.discord;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import me.geraldr12.persistence.MarketTransactionJournal.MonitoringSummary;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DiscordEmbedsTest {
    private static final Instant AT = Instant.parse("2026-01-02T12:00:00Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    private JsonNode embed(String payload) throws Exception {
        JsonNode root = JSON.readTree(payload);
        assertTrue(root.path("allowed_mentions").path("parse").isArray());
        assertEquals(0, root.path("allowed_mentions").path("parse").size());
        assertEquals(1, root.path("embeds").size());
        JsonNode e = root.path("embeds").get(0);
        assertEquals(AT.toString(), e.path("timestamp").asText());
        assertTrue(e.path("color").isInt());
        assertFalse(e.path("footer").path("text").asText().isBlank());
        assertTrue(e.path("title").asText().length() <= 256);
        assertTrue(e.path("description").asText().length() <= 4096);
        assertTrue(e.path("fields").size() <= 25);
        int length = e.path("title").asText().length() + e.path("description").asText().length()
                + e.path("footer").path("text").asText().length();
        for (JsonNode f : e.path("fields")) {
            assertTrue(f.path("name").asText().length() <= 256);
            assertTrue(f.path("value").asText().length() <= 1024);
            assertFalse(f.path("value").asText().isBlank());
            length += f.path("name").asText().length() + f.path("value").asText().length();
        }
        assertTrue(length <= 6000, "Discord aggregate text limit");
        return e;
    }

    private String field(JsonNode embed, String name) {
        for (JsonNode f : embed.path("fields")) {
            if (f.path("name").asText().contains(name)) return f.path("value").asText();
        }
        fail("Missing field " + name);
        return "";
    }

    @Test void marketLabelsReferenceAndJournalSettlementPrecisely() throws Exception {
        JsonNode e = embed(DiscordEmbeds.market(AT, List.of(
                new DiscordEmbeds.Quote(1, "Alpha", 12.5, 25.0),
                new DiscordEmbeds.Quote(2, "Beta", 7, -30.0),
                new DiscordEmbeds.Quote(3, "New", 4, null)),
                new MonitoringSummary(2, 3, 17, 120.5, 99), true));
        assertTrue(e.path("title").asText().contains("Daily"));
        assertTrue(e.path("description").asText().contains("previous monitor snapshot"));
        String prices = field(e, "Current company prices");
        assertTrue(prices.contains("Alpha") && prices.contains("12.50") && prices.contains("+25.00%"));
        assertTrue(prices.contains("unavailable"));
        String trades = field(e, "Trailing 24h");
        for (String term : List.of("BUY: 2", "SELL: 3", "17", "120.50", "99.00", "settlement", "journal timestamps", "not treasury flow", "not gross"))
            assertTrue(trades.contains(term), term);
        assertFalse(DiscordEmbeds.market(AT, List.of(), null, false).contains("Daily"));
    }

    @Test void ranksOnlyPositiveGainsAndNegativeDeclinesInOrder() throws Exception {
        JsonNode e = embed(DiscordEmbeds.market(AT, List.of(
                new DiscordEmbeds.Quote(1, "SmallGain", 1, 1.0),
                new DiscordEmbeds.Quote(2, "BigGain", 1, 80.0),
                new DiscordEmbeds.Quote(3, "SmallLoss", 1, -1.0),
                new DiscordEmbeds.Quote(4, "BigLoss", 1, -70.0),
                new DiscordEmbeds.Quote(5, "Flat", 1, 0.0)), null, false));
        String gains = field(e, "Largest positive gains");
        String losses = field(e, "Largest negative declines");
        assertTrue(gains.indexOf("BigGain") < gains.indexOf("SmallGain"));
        assertTrue(losses.indexOf("BigLoss") < losses.indexOf("SmallLoss"));
        assertFalse(gains.contains("Loss") || gains.contains("Flat"));
        assertFalse(losses.contains("Gain") || losses.contains("Flat"));
    }

    @Test void stripsUrlsSecretsMentionsMarkdownAndControls() throws Exception {
        String name = "**[Bad](https://discord.com/api/webhooks/123/SECRET_TOKEN) <@123> @everyone\n\u0000‮ `code` www.evil.test/OTHER_SECRET";
        String payload = DiscordEmbeds.created(AT, 9, name, 2.5);
        JsonNode e = embed(payload);
        String value = field(e, "Company");
        for (String forbidden : List.of("https", "discord.com", "SECRET_TOKEN", "OTHER_SECRET", "evil.test", "@", "<", ">", "*", "`", "[", "]", "\u0000", "‮"))
            assertFalse(value.contains(forbidden), forbidden);
        assertTrue(field(e, "Current price").contains("2.50"));
        assertFalse(DiscordEmbeds.created(AT, 9, "prefixhttps://example.test/ADJACENT_SECRET", 1).contains("ADJACENT_SECRET"));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DiscordEmbeds.created(null, 9, name, 1));
        assertFalse(error.toString().contains("SECRET") || error.toString().contains("https"));
    }

    @Test void lifecycleUsesFallbackNamesAndDistinctTitles() throws Exception {
        JsonNode created = embed(DiscordEmbeds.created(AT, 4, " \n", 1));
        JsonNode bankrupt = embed(DiscordEmbeds.bankrupt(AT, 4, null));
        assertTrue(field(created, "Company").contains("Unnamed company"));
        assertTrue(field(bankrupt, "Company").contains("Unnamed company"));
        assertNotEquals(created.path("title"), bankrupt.path("title"));
    }

    @Test void capsLargeMarketAndTransparentlyReportsOmissions() throws Exception {
        List<DiscordEmbeds.Quote> quotes = new ArrayList<>();
        for (int i = 0; i < 2000; i++) quotes.add(new DiscordEmbeds.Quote(i, "Company".repeat(100), Double.MAX_VALUE, i % 2 == 0 ? Double.MAX_VALUE : -Double.MAX_VALUE));
        JsonNode e = embed(DiscordEmbeds.market(AT, quotes, new MonitoringSummary(0, 0, 0, 0, 0), true));
        assertTrue(field(e, "Current company prices").contains("omitted"));
        assertTrue(field(e, "Current company prices").contains("2000 total"));
    }

    @Test void staffPreservesCaveatsAndNeverClaimsProof() throws Exception {
        JsonNode e = embed(DiscordEmbeds.staff(AT,
                List.of("Treasury unavailable; observation coverage incomplete"),
                List.of("Receipt timing uncertain; not audited; https://example.test/SECRET")));
        assertTrue(e.path("title").asText().contains("Private"));
        assertTrue(e.path("description").asText().contains("observational"));
        assertTrue(e.path("description").asText().contains("not proof"));
        assertTrue(field(e, "Economy").contains("coverage incomplete"));
        assertTrue(field(e, "Commerce").contains("timing uncertain; not audited"));
        assertFalse(e.toString().contains("SECRET"));
        embed(DiscordEmbeds.staff(AT, List.of("Long ".repeat(10000)), List.of("row".repeat(10000))));
    }

    @Test void unavailableInputsNeverBecomeFabricatedZeroesOrNonfiniteNumbers() throws Exception {
        JsonNode e = embed(DiscordEmbeds.market(AT, List.of(new DiscordEmbeds.Quote(1, "Invalid", Double.NaN, Double.POSITIVE_INFINITY)), null, false));
        assertTrue(field(e, "Current company prices").contains("unavailable"));
        assertTrue(field(e, "Trailing 24h").contains("unavailable"));
        assertFalse(e.toString().contains("NaN") || e.toString().contains("Infinity"));
        embed(DiscordEmbeds.market(AT, null, null, false));
        embed(DiscordEmbeds.staff(AT, null, null));
    }
}
