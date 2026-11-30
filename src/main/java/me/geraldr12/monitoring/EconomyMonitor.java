package me.geraldr12.monitoring;

import me.geraldr12.Stonks;
import me.geraldr12.data.services.CompanyFundsService;
import me.geraldr12.data.services.TreasuryService;
import me.geraldr12.persistence.MarketTransactionJournal;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Lifecycle, observations and cache are server-thread confined; workers receive captured inputs only. */
public class EconomyMonitor implements AutoCloseable {
    private static final String CONFIG = "Stonks.EconomyMonitor.";
    private static final int PAGE_SIZE = 10;
    private final Stonks plugin;
    private final Clock clock;
    private final List<EconomyMetrics.Point> observations = new ArrayList<>();
    private BukkitTask timer;
    private BukkitTask reader;
    private long generation;
    private boolean reading;
    private Report cached;
    private MarketSnapshot marketSnapshot;

    public record MarketCompany(long id, String name, double price) { }
    public record MarketSnapshot(Instant at, List<MarketCompany> companies,
                                 MarketTransactionJournal.MonitoringSummary trades) {
        public MarketSnapshot { companies = List.copyOf(companies); }
    }

    public MarketSnapshot marketSnapshot() { return marketSnapshot; }
    private String failure;
    private LocalDate lastDailyReport;
    private Settings settings;

    private record Settings(int refreshMinutes, int minimumMinutes, int maxRecords, boolean daily,
                            boolean alerts, double treasuryMinimum, double runwayDays, double coverageMinimum) { }
    private record Company(long id, String name, double price, int total, int available) { }
    private record Report(Instant at, List<String> header, List<String> companies, List<String> alerts) {
        Report {
            header = List.copyOf(header);
            companies = List.copyOf(companies);
            alerts = List.copyOf(alerts);
        }
    }

    public EconomyMonitor(Stonks plugin) {
        this(plugin, Clock.systemUTC());
    }

    EconomyMonitor(Stonks plugin, Clock clock) {
        this.plugin = plugin;
        this.clock = Objects.requireNonNull(clock);
    }

    public void register() {
        close();
        FileConfiguration config = plugin.getConfig();
        try {
            settings = new Settings(integer(config, "RefreshMinutes", 10, 1440),
                    integer(config, "MinimumObservationMinutes", 60, 10080),
                    integer(config, "JournalMaxRecords", 10000, 100000),
                    config.getBoolean(CONFIG + "DailyReportEnabled", true),
                    config.getBoolean(CONFIG + "Alerts.Enabled", false),
                    threshold(config, "Alerts.TreasuryMinimum", 1000, Double.MAX_VALUE),
                    threshold(config, "Alerts.RunwayDays", 7, Double.MAX_VALUE),
                    threshold(config, "Alerts.CompanyCoverageMinimum", 0.25, 1));
            failure = null;
            timer = plugin.getServer().getScheduler().runTaskTimer(plugin, this::refresh,
                    20L, settings.refreshMinutes() * 1200L);
        } catch (IllegalArgumentException e) {
            failure = "Economic monitoring disabled: " + e.getMessage();
            plugin.getLogger().warning(failure);
        }
    }

    private static int integer(FileConfiguration config, String key, int fallback, int maximum) {
        Object raw = config.get(CONFIG + key, fallback);
        if (!(raw instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() != number.intValue() || number.intValue() < 1 || number.intValue() > maximum) {
            throw new IllegalArgumentException(CONFIG + key + " must be an integer between 1 and " + maximum);
        }
        return number.intValue();
    }

    private static double threshold(FileConfiguration config, String key, double fallback, double maximum) {
        Object raw = config.get(CONFIG + key, fallback);
        if (!(raw instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() < 0 || number.doubleValue() > maximum) {
            throw new IllegalArgumentException(CONFIG + key + " is outside its supported range");
        }
        return number.doubleValue();
    }

    private void refresh() {
        if (reading) return;
        long current = generation;
        try {
            Instant at = clock.instant();
            TreasuryService.MonitoringSnapshot treasury = plugin.getTreasuryService().monitoringSnapshot();
            var funds = plugin.getCompanyFundsService().monitoringSnapshot();
            var journal = plugin.getTransactionJournal();
            var companySource = plugin.getCompaniesService();
            var scheduler = plugin.getServer().getScheduler();
            if (treasury.needsReview()) observations.clear();
            else observe(new EconomyMetrics.Point(at, treasury.account(), treasury.balance(), treasury.credited(), treasury.paid()));
            reading = true;
            Settings options = settings;
            reader = scheduler.runTaskAsynchronously(plugin, () -> {
                try {
                    var companies = companySource.monitoringCompanies(options.maxRecords());
                    var trades = journal.monitoringSummary(
                            at.minus(Duration.ofDays(1)).toEpochMilli(), at.toEpochMilli(), options.maxRecords());
                    var unconfirmed = journal.monitoringUnconfirmedCompanies(options.maxRecords());
                    if (companies.size() > options.maxRecords()) {
                        throw new IllegalStateException("Company scan exceeds the configured record limit");
                    }
                    List<Company> descriptors = companies.stream().map(c -> new Company(c.getId(),
                            c.getName(), c.getCurrentSharePrice(), c.getTotalShares(), c.getAvailableShares())).toList();
                    scheduler.runTask(plugin, () -> {
                        if (current != generation) return;
                        try {
                            publish(at, treasury, funds, trades, descriptors, unconfirmed, options);
                            failure = null;
                        } catch (RuntimeException e) {
                            failed(e);
                        } finally {
                            reading = false;
                        }
                    });
                } catch (RuntimeException e) {
                    scheduler.runTask(plugin, () -> {
                        if (current != generation) return;
                        reading = false;
                        failed(e);
                    });
                }
            });
        } catch (RuntimeException e) {
            reading = false;
            failed(e);
        }
    }

    private void failed(RuntimeException e) {
        failure = "Economic refresh unavailable (" + e.getClass().getSimpleName() + "). Last successful cache retained.";
        plugin.getLogger().warning(failure);
    }

    private void observe(EconomyMetrics.Point point) {
        if (point.account() == null || point.account().isBlank() || !Double.isFinite(point.balance())
                || point.balance() < 0 || !Double.isFinite(point.credited()) || point.credited() < 0
                || !Double.isFinite(point.paid()) || point.paid() < 0) {
            observations.clear();
            return;
        }
        if (!observations.isEmpty()) {
            var last = observations.getLast();
            if (!Objects.equals(last.account(), point.account()) || point.credited() < last.credited()
                    || point.paid() < last.paid() || !point.at().isAfter(last.at())) observations.clear();
        }
        observations.add(point);
        Instant cutoff = point.at().minus(Duration.ofDays(8));
        observations.removeIf(p -> p.at().isBefore(cutoff));
        while (observations.size() > 11521) observations.removeFirst();
    }

    private void publish(Instant at, TreasuryService.MonitoringSnapshot treasury,
                         CompanyFundsService.MonitoringSnapshot funds,
                         MarketTransactionJournal.MonitoringSummary trades, List<Company> descriptors,
                         java.util.Set<Long> unconfirmed, Settings options) {
        var flow = treasury.needsReview() ? EconomyMetrics.Flow.unavailable()
                : EconomyMetrics.flow(List.copyOf(observations), options.minimumMinutes() * 60L);
        List<String> header = new ArrayList<>();
        List<String> alerts = new ArrayList<>();
        List<String> companies = new ArrayList<>();
        header.add("Stonks economic report | UTC snapshot " + at);
        header.add("Treasury account: " + safe(treasury.account()) + " | balance: " + money(treasury.balance()));
        header.add(treasury.needsReview() ? "Treasury ledger requires review; counters and projections are unavailable."
                : "Ledger lifetime inflows: " + money(treasury.credited()) + " | outflows: " + money(treasury.paid())
                + " | owed (not received): " + money(treasury.owed()));
        header.add("Treasury ledger has no dated entries. History below is sampled, in memory, since startup (up to 8 days).");
        if (flow.available()) {
            header.add(String.format(Locale.ROOT, "Observed %.3f days | inflows: %s | outflows: %s | net/day: %s",
                    flow.observedDays(), money(flow.incoming()), money(flow.outgoing()), money(flow.netPerDay())));
            header.add("Projected exhaustion: " + (Double.isInfinite(flow.daysRemaining())
                    ? "no depletion at the observed rate" : money(flow.daysRemaining()) + " days"));
        } else {
            header.add("Daily net flow / exhaustion: unavailable; requires " + options.minimumMinutes()
                    + " minutes of valid observations in the current account.");
        }
        LocalDate today = at.atZone(ZoneOffset.UTC).toLocalDate();
        var dailyPoints = observations.stream().filter(p -> !p.at().isBefore(today.atStartOfDay().toInstant(ZoneOffset.UTC))).toList();
        var daily = treasury.needsReview() ? EconomyMetrics.Flow.unavailable() : EconomyMetrics.flow(dailyPoints, 0);
        header.add("UTC day sampled inflows/outflows/net: " + (daily.available()
                ? money(daily.incoming()) + " / " + money(daily.outgoing()) + " / "
                + money(daily.incoming() - daily.outgoing()) : "unavailable (fewer than two samples)"));
        if (!observations.isEmpty()) {
            header.add("History before " + observations.getFirst().at() + " is unavailable; observations are not reconstructed.");
        }
        if (daily.available()) {
            header.add("UTC day observed window: " + dailyPoints.getFirst().at() + " to "
                    + dailyPoints.getLast().at() + " (partial day)");
        }
        header.add("History (latest observed intervals; not individual transactions):");
        for (int i = Math.max(1, observations.size() - 5); !treasury.needsReview() && i < observations.size(); i++) {
            var interval = EconomyMetrics.flow(observations.subList(i - 1, i + 1), 0);
            header.add(observations.get(i).at() + " | in " + money(interval.incoming()) + " | out " + money(interval.outgoing()));
        }
        header.add("Completed share trades, trailing 24h (journal timestamps): BUY " + trades.completedBuys()
                + " / SELL " + trades.completedSells() + " | shares " + trades.shares());
        header.add("Trade gross BUY/SELL volume: " + money(trades.buyVolume()) + " / " + money(trades.sellVolume())
                + " | buy minus sell: " + money(trades.buyVolume() - trades.sellVolume()));
        header.add("Trade volume is not treasury cash flow. External Vault movements are not dated by the Stonks ledger.");
        header.add(funds.storageUnavailable() ? "Company funds ledger unavailable; balances and liquidity are unknown."
                : "Company funds " + (funds.enabled() ? "enabled" : "disabled; persisted balances only")
                + " | held (including reserved): " + money(funds.totalHeld())
                + " | lifetime in/out: " + money(funds.paidIn()) + " / " + money(funds.paidOut()));
        if (funds.needsReview()) header.add("Company funds require manual review; no automatic repair was attempted.");
        int insufficient = 0;
        int unknown = 0;
        for (Company company : descriptors) {
            var liquidity = EconomyMetrics.liquidity(company.id(), safe(company.name()), funds.storageUnavailable() ? Double.NaN : funds.balances().getOrDefault(company.id(), 0.0),
                    company.price(), company.total(), company.available(), funds.storageUnavailable() || funds.pendingCompanies().contains(company.id()));
            if (liquidity.insufficient()) insufficient++;
            if (liquidity.unknown()) unknown++;
            companies.add("#" + company.id() + " " + liquidity.name() + " | cash " + money(liquidity.cash())
                    + " | gross redemption exposure " + money(liquidity.redemptionExposure())
                    + " | " + (liquidity.unknown() ? "UNKNOWN" : liquidity.insufficient() ? "INSUFFICIENT" : "COVERED")
                    + (liquidity.pending() ? " | pending/review" : ""));
            if (options.alerts() && (liquidity.pending() || liquidity.unknown()
                    || liquidity.coverage() < options.coverageMinimum())) {
                alerts.add("Company #" + company.id() + " requires liquidity review.");
            }
        }
        header.add("Companies: " + descriptors.size() + " | insufficient liquidity: " + insufficient + " | unknown: " + unknown);
        header.add("Exposure = outstanding shares x current price, before fees; not a guaranteed payout or dividend forecast.");
        header.add("Administrative alerts: " + (options.alerts() ? "enabled (server log only)" : "disabled"));
        if (options.alerts()) {
            if (!Double.isFinite(treasury.balance()) || treasury.needsReview() || funds.needsReview()) {
                alerts.add("Financial data unavailable or pending operations require manual review; no repair was attempted.");
            }
            if (Double.isFinite(treasury.balance()) && treasury.balance() < options.treasuryMinimum()) {
                alerts.add("Treasury balance is below the configured minimum.");
            }
            if (flow.available() && flow.daysRemaining() <= options.runwayDays()) {
                alerts.add("Treasury projected exhaustion is within the configured runway threshold.");
            }
        }
        cached = new Report(at, header, companies, alerts);
        marketSnapshot = new MarketSnapshot(at, descriptors.stream()
                .filter(c -> !unconfirmed.contains(c.id()))
                .map(c -> new MarketCompany(c.id(), c.name(), c.price())).toList(), trades);
        me.geraldr12.discord.DiscordNotifications.refresh(plugin, marketSnapshot, report(1));
        for (String alert : alerts) plugin.getLogger().warning("[Economy alert] " + alert);
        if (options.daily() && !today.equals(lastDailyReport)) {
            for (String line : header) plugin.getLogger().info("[Daily economy] " + line);
            for (String line : companies) plugin.getLogger().info("[Daily economy] " + line);
            lastDailyReport = today;
        }
    }

    public List<String> report(int page) {
        if (cached == null) return List.of(failure == null ? "Economic report is initializing." : failure);
        int pages = Math.max(1, (cached.companies().size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page < 1 || page > pages) return List.of("Company page must be between 1 and " + pages + ".");
        List<String> lines = new ArrayList<>(cached.header());
        lines.add("Cache age: " + Math.max(0, Duration.between(cached.at(), clock.instant()).toSeconds()) + " seconds.");
        if (failure != null) lines.add(failure);
        lines.add("Company cash / liquidity (page " + page + "/" + pages + "):");
        int start = (page - 1) * PAGE_SIZE;
        lines.addAll(cached.companies().subList(start, Math.min(start + PAGE_SIZE, cached.companies().size())));
        lines.addAll(cached.alerts().stream().limit(10).toList());
        if (cached.alerts().size() > 10) lines.add("Additional alerts are available in the server log.");
        return List.copyOf(lines);
    }

    private static String money(double amount) {
        return Double.isFinite(amount) ? String.format(Locale.ROOT, "%.2f", amount) : "unavailable";
    }

    private static String safe(String text) {
        if (text == null || text.isBlank()) return "not configured";
        String clean = text.replaceAll("[\\p{Cntrl}§]", "?");
        return clean.substring(0, Math.min(80, clean.length()));
    }

    @Override
    public void close() {
        generation++;
        if (timer != null) timer.cancel();
        if (reader != null) reader.cancel();
        timer = null;
        reader = null;
        reading = false;
    }
}
