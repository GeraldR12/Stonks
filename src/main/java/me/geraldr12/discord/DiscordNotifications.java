package me.geraldr12.discord;

import me.geraldr12.Stonks;
import me.geraldr12.data.dao.CompanyDao;
import me.geraldr12.monitoring.EconomyMonitor;
import me.geraldr12.persistence.MarketTransactionRecord;
import me.geraldr12.persistence.MarketTransactionStatus;
import org.bukkit.configuration.file.FileConfiguration;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Server-thread presentation boundary. Delivery is optional and cannot fail a market operation. */
public final class DiscordNotifications implements AutoCloseable {
    private static final String CONFIG = "Stonks.Discord.";
    @FunctionalInterface
    interface Delivery { boolean offer(WebhookDispatcher.Channel channel, String key, String json); }
    private final Delivery delivery;
    private final AutoCloseable transport;
    private Map<Long, Double> previous = Map.of();
    private Instant lastSnapshot;
    private LocalDate lastDaily;
    private LocalDate lastStaff;

    DiscordNotifications(Delivery delivery) { this(delivery, () -> {}); }
    private DiscordNotifications(Delivery delivery, AutoCloseable transport) {
        this.delivery = delivery;
        this.transport = transport;
    }

    public static DiscordNotifications create(Stonks plugin) {
        try {
            FileConfiguration config = plugin.getConfig();
            if (!config.getBoolean(CONFIG + "Enabled", false)) return null;
            Map<WebhookDispatcher.Channel, URI> endpoints = new EnumMap<>(WebhookDispatcher.Channel.class);
            endpoint(config, "PublicWebhookUrl", WebhookDispatcher.Channel.PUBLIC, endpoints);
            endpoint(config, "PrivateWebhookUrl", WebhookDispatcher.Channel.PRIVATE, endpoints);
            if (endpoints.isEmpty()) return null;
            WebhookDispatcher dispatcher = new WebhookDispatcher(endpoints,
                    integer(config, "QueueCapacity", 64, 1, 1024),
                    Duration.ofSeconds(integer(config, "TimeoutSeconds", 5, 1, 30)),
                    integer(config, "MaxRetries", 3, 0, 5),
                    Duration.ofSeconds(integer(config, "RetryBaseSeconds", 2, 1, 60)),
                    Duration.ofSeconds(integer(config, "RetryMaxSeconds", 60, 1, 600)),
                    Duration.ofHours(48), 4096);
            return new DiscordNotifications(dispatcher::offer, dispatcher);
        } catch (RuntimeException ignored) {
            // URI parser and transport errors can contain credentials. Do not expose them.
            return null;
        }
    }

    private static int integer(FileConfiguration config, String key, int fallback, int min, int max) {
        Object value = config.get(CONFIG + key, fallback);
        if (!(value instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() != n.intValue() || n.intValue() < min || n.intValue() > max)
            throw new IllegalArgumentException("Invalid Discord setting");
        return n.intValue();
    }

    private static void endpoint(FileConfiguration config, String key, WebhookDispatcher.Channel channel,
                                 Map<WebhookDispatcher.Channel, URI> endpoints) {
        String value = config.getString(CONFIG + key, "");
        if (value != null && !value.isBlank()) endpoints.put(channel, URI.create(value.strip()));
    }

    public static void refresh(Stonks plugin, EconomyMonitor.MarketSnapshot snapshot, List<String> economy) {
        try {
            DiscordNotifications notifications = plugin.getDiscordNotifications();
            if (notifications == null) return;
            var commerce = plugin.getCommerceMonitor();
            notifications.market(snapshot, economy, commerce == null ? List.of() : commerce.report(1));
        } catch (RuntimeException ignored) { }
    }

    void market(EconomyMonitor.MarketSnapshot snapshot, List<String> economy, List<String> commerce) {
        try {
            if (snapshot == null || (lastSnapshot != null && !snapshot.at().isAfter(lastSnapshot))) return;
            LocalDate day = snapshot.at().atZone(ZoneOffset.UTC).toLocalDate();
            boolean daily = !day.equals(lastDaily);
            var quotes = snapshot.companies().stream().map(c -> {
                Double reference = previous.get(c.id());
                Double change = reference != null && Double.isFinite(reference) && reference > 0
                        && Double.isFinite(c.price()) ? (c.price() - reference) / reference * 100 : null;
                return new DiscordEmbeds.Quote(c.id(), c.name(), c.price(), change);
            }).toList();
            if (delivery.offer(WebhookDispatcher.Channel.PUBLIC, (daily ? "daily:" + day : "market:" + snapshot.at()),
                    DiscordEmbeds.market(snapshot.at(), quotes, snapshot.trades(), daily)) && daily) lastDaily = day;
            if (!day.equals(lastStaff) && delivery.offer(WebhookDispatcher.Channel.PRIVATE, "staff:" + day,
                    DiscordEmbeds.staff(snapshot.at(), economy, commerce))) lastStaff = day;
            Map<Long, Double> prices = new HashMap<>();
            snapshot.companies().forEach(c -> prices.put(c.id(), c.price()));
            previous = Map.copyOf(prices);
            lastSnapshot = snapshot.at();
        } catch (RuntimeException ignored) { }
    }

    public static void created(Stonks plugin, MarketTransactionRecord record, CompanyDao company) {
        try {
            if (record == null || record.getStatus() != MarketTransactionStatus.COMPLETED
                    || !"CREATE".equals(record.getOperation()) || company == null
                    || !Long.valueOf(company.getId()).equals(record.getCompanyId())) return;
            DiscordNotifications notifications = plugin.getDiscordNotifications();
            if (notifications != null) notifications.delivery.offer(WebhookDispatcher.Channel.PUBLIC,
                    "created:" + record.getTransactionId(),
                    DiscordEmbeds.created(Instant.now(), company.getId(), company.getName(), company.getCurrentSharePrice()));
        } catch (RuntimeException ignored) { }
    }

    /** Called only after persistSchedulerSnapshot succeeds, not from the cancellable creation event. */
    public static void bankrupt(Stonks plugin, CompanyDao company) {
        try {
            if (company == null || !company.isBankrupt() || company.getBankruptcyTime() == null) return;
            DiscordNotifications notifications = plugin.getDiscordNotifications();
            if (notifications != null) notifications.delivery.offer(WebhookDispatcher.Channel.PUBLIC,
                    "bankrupt:" + company.getId() + ":" + company.getBankruptcyTime(),
                    DiscordEmbeds.bankrupt(Instant.ofEpochMilli(company.getBankruptcyTime()), company.getId(), company.getName()));
        } catch (RuntimeException ignored) { }
    }

    @Override
    public void close() {
        try { transport.close(); }
        catch (Exception ignored) { }
        previous = Map.of();
    }
}
