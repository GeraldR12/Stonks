package me.geraldr12.discord;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import me.geraldr12.persistence.MarketTransactionJournal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** Pure presentation of supplied observations; no network, accounting, or state mutation. */
public final class DiscordEmbeds {
    public record Quote(long id, String name, double price, Double changePercent) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern URL = Pattern.compile(
            "(?iu)(?:[a-z][a-z0-9+.-]{0,31}://|www\\.|(?<![\\p{L}\\p{N}-])(?:[\\p{L}\\p{N}-]{1,63}\\.)+[\\p{L}]{2,63}(?:[/:?#]|\\b)|mailto:|discord:)\\S*");
    private static final String FOOTER = "Stonks | Read-only monitoring | Observations, not an audit";
    private static final int FIELD_LIMIT = 1024;

    private DiscordEmbeds() {}

    /** Caller supplies a completed BUY/SELL summary scanned over [at - 24h, at), by journal timestamps. */
    public static String market(Instant at, List<Quote> quotes,
                                MarketTransactionJournal.MonitoringSummary trades, boolean daily) {
        ObjectNode embed = base(at, daily ? "Daily market report" : "Market update", 0x2874A6,
                "Current share prices. Variation (%) is relative to the previous monitor snapshot, not necessarily 24h. "
                        + "Unavailable means no comparable reference. Rankings cover all supplied companies.");
        List<Quote> available = quotes == null ? List.of() : quotes.stream().filter(Objects::nonNull).toList();
        List<String> prices = new ArrayList<>();
        int shown = 0;
        int used = 0;
        // Reserve the largest possible omission notice before adding complete rows.
        int reserve = omission(available.size(), available.size()).length() + 1;
        for (Quote quote : available) {
            String row = quoteRow(quote);
            if (used + row.length() + 1 + reserve > FIELD_LIMIT) break;
            prices.add(row);
            used += row.length() + 1;
            shown++;
        }
        String priceText = prices.isEmpty() ? "No company prices available." : String.join("\n", prices);
        if (shown < available.size()) priceText += "\n" + omission(available.size() - shown, available.size());
        field(embed, "Current company prices | variation %", priceText);
        field(embed, "Largest positive gains", ranked(available, true));
        field(embed, "Largest negative declines", ranked(available, false));
        String summary = trades == null ? "Completed BUY/SELL journal summary unavailable; no zero activity inferred."
                : "Completed BUY: " + trades.completedBuys() + "; completed SELL: " + trades.completedSells()
                + "\nCombined BUY/SELL shares: " + trades.shares()
                + "\nBUY settlement value: " + number(trades.buyVolume())
                + "\nSELL settlement value: " + number(trades.sellVolume());
        field(embed, "Trailing 24h | completed journal trades", summary
                + "\nWindow: [report time minus 24h, report time), using journal timestamps."
                + "\nValues are settlement amounts, not gross trade notional and not treasury flow."
                + "\nRead-only scan; not a transactional snapshot of ongoing trades.");
        return payload(embed);
    }

    public static String created(Instant at, long id, String name, double price) {
        ObjectNode embed = base(at, "Company created", 0x238B57,
                "Company creation completed in the transaction journal. Treasury settlement and company funding are separate operations.");
        field(embed, "Company", company(id, name));
        field(embed, "Current price", number(price));
        return payload(embed);
    }

    public static String bankrupt(Instant at, long id, String name) {
        ObjectNode embed = base(at, "Company bankruptcy", 0xB03A2E,
                "Bankruptcy state was confirmed by persisted market data. This does not confirm completion of financial liquidation.");
        field(embed, "Company", company(id, name));
        return payload(embed);
    }

    /** For private routing only: supplied monitor summaries, never a new accounting calculation. */
    public static String staff(Instant at, List<String> economy, List<String> commerce) {
        ObjectNode embed = base(at, "Private staff monitoring summary", 0x7D3C98,
                "Private staff use only. These summaries are observational, not proof of financial correctness or wrongdoing. "
                        + "Coverage and timing caveats remain applicable; unavailable data is not zero activity. "
                        + "If rows are omitted, consult the local monitor for the full summary and caveats. No new accounting is inferred.");
        field(embed, "Economy observations", staffRows(economy));
        field(embed, "Commerce observations", staffRows(commerce));
        return payload(embed);
    }

    private static String ranked(List<Quote> quotes, boolean gains) {
        Comparator<Quote> order = Comparator.comparingDouble(q -> q.changePercent());
        if (gains) order = order.reversed();
        List<Quote> ranked = quotes.stream()
                .filter(q -> q.changePercent() != null && Double.isFinite(q.changePercent()))
                .filter(q -> gains ? q.changePercent() > 0 : q.changePercent() < 0)
                .sorted(order.thenComparingLong(Quote::id)).limit(5).toList();
        if (ranked.isEmpty()) return "None observed with an available reference.";
        return String.join("\n", ranked.stream().map(DiscordEmbeds::quoteRow).toList());
    }

    private static String quoteRow(Quote quote) {
        return company(quote.id(), quote.name()) + " | " + number(quote.price()) + " | "
                + (quote.changePercent() == null || !Double.isFinite(quote.changePercent())
                ? "variation unavailable" : signed(quote.changePercent()) + "%");
    }

    private static String company(long id, String name) {
        String safe = plain(name);
        if (safe.isBlank()) safe = "Unnamed company";
        return "ID " + id + " - " + clip(safe, 80);
    }

    private static String staffRows(List<String> rows) {
        if (rows == null || rows.isEmpty()) return "Summary unavailable; no zero activity inferred.";
        StringBuilder text = new StringBuilder();
        int shown = 0;
        int reserve = omission(rows.size(), rows.size()).length() + 1;
        for (String row : rows) {
            String safe = plain(row);
            if (safe.isBlank()) safe = "Observation unavailable.";
            // Do not cut off the end of an observation: it may contain a vital caveat.
            if (text.length() + safe.length() + 1 + reserve > FIELD_LIMIT) break;
            if (!text.isEmpty()) text.append('\n');
            text.append(safe);
            shown++;
        }
        if (shown < rows.size()) {
            if (!text.isEmpty()) text.append('\n');
            text.append(omission(rows.size() - shown, rows.size()));
        }
        return text.toString();
    }

    private static String omission(int omitted, int total) {
        return omitted + " omitted; " + total + " total. Consult local monitor for full details.";
    }

    /** Strip links before clipping so a webhook path/token can never survive a clipped URL. */
    private static String plain(String input) {
        if (input == null) return "";
        StringBuilder normalized = new StringBuilder();
        input.codePoints().filter(cp -> !Character.isISOControl(cp)
                && Character.getType(cp) != Character.FORMAT
                && Character.getType(cp) != Character.SURROGATE).forEach(normalized::appendCodePoint);
        String withoutUrls = URL.matcher(normalized).replaceAll(" ");
        StringBuilder safe = new StringBuilder();
        withoutUrls.codePoints().forEach(cp -> {
            // Untrusted text has no active mention, link, code, heading, or markdown syntax.
            if (Character.isLetterOrDigit(cp) || Character.isSpaceChar(cp)
                    || ".,;:!?%()+-=/'".indexOf(cp) >= 0) safe.appendCodePoint(cp);
            else safe.append(' ');
        });
        return safe.toString().replaceAll("\\s+", " ").strip();
    }

    private static String number(double value) {
        if (!Double.isFinite(value)) return "unavailable";
        return String.format(Locale.ROOT, Math.abs(value) >= 1.0e12 ? "%.2e" : "%.2f", value);
    }

    private static String signed(double value) {
        return (value >= 0 ? "+" : "") + number(value);
    }

    private static String clip(String value, int limit) {
        if (value.length() <= limit) return value;
        int end = limit - 3;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "...";
    }

    private static ObjectNode base(Instant at, String title, int color, String description) {
        if (at == null) throw new IllegalArgumentException("Report timestamp unavailable");
        ObjectNode embed = JSON.createObjectNode();
        embed.put("title", title);
        embed.put("description", description);
        embed.put("color", color);
        embed.put("timestamp", at.toString());
        embed.putObject("footer").put("text", FOOTER);
        embed.putArray("fields");
        return embed;
    }

    private static void field(ObjectNode embed, String name, String value) {
        // Fixed schemas have at most four fields. Each value is bounded independently;
        // even their combined maxima plus all fixed labels stay below the aggregate limit.
        ArrayNode fields = (ArrayNode) embed.get("fields");
        fields.addObject().put("name", name).put("value", clip(value, FIELD_LIMIT)).put("inline", false);
    }

    private static String payload(ObjectNode embed) {
        ObjectNode root = JSON.createObjectNode();
        root.putObject("allowed_mentions").putArray("parse");
        root.putArray("embeds").add(embed);
        try {
            return JSON.writeValueAsString(root);
        } catch (JsonProcessingException ignored) {
            // No untrusted input or serializer cause (which could contain secrets) is exposed.
            throw new IllegalStateException("Unable to format monitoring payload");
        }
    }
}
