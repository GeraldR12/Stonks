package me.geraldr12.monitoring;

import me.geraldr12.Stonks;
import me.geraldr12.integration.ServerShopBridge;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitTask;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Observations and lifecycle are main-thread confined; analysis uses detached snapshots only. */
public final class CommerceMonitor implements AutoCloseable {
    private static final String CONFIG = "Stonks.CommerceMonitor.";
    private static final int PAGE_SIZE = 12;
    private final Stonks plugin;
    private final Clock clock;
    private SalesWindow window;
    private Settings settings;
    private BukkitTask timer;
    private BukkitTask reader;
    private long generation;
    private boolean reading;
    private boolean serverShop;
    private boolean quickShop;
    private Report cached;
    private String failure = "Commerce observation is inactive.";
    private Instant lastAlert;
    private SalesObservationStore store;
    private SalesWindow.Snapshot stopped;
    private boolean recovered;
    private boolean stoppedRecovered;
    private long storageGeneration;
    private String storage = "Recovery pending; observations are not a financial ledger.";

    private record Settings(int refreshSeconds, int maxEntries, int retentionHours, int topN, double reference,
                            int coincidencePlayers, double spikeMultiplier, double concentration,
                            boolean alerts, int cooldownMinutes) { }
    private record Report(Instant at, List<String> lines) {
        Report { lines = List.copyOf(lines); }
    }

    public CommerceMonitor(Stonks plugin) {
        this(plugin, Clock.systemUTC());
    }

    CommerceMonitor(Stonks plugin, Clock clock) {
        this.plugin = plugin;
        this.clock = Objects.requireNonNull(clock);
    }

    public void sources(boolean receiptedServerShop, boolean linkedQuickShop) {
        serverShop = receiptedServerShop;
        quickShop = linkedQuickShop;
    }

    public void register() {
        SalesWindow.Snapshot previous = window == null ? stopped : window.snapshot(clock.instant());
        boolean previouslyRecovered = window == null ? stoppedRecovered : recovered;
        close();
        try {
            FileConfiguration config = plugin.getConfig();
            settings = new Settings(integer(config, "RefreshSeconds", 60, 10, 3600),
                    integer(config, "MaxEntries", 50000, 100, 200000),
                    integer(config, "RetentionHours", 48, 1, 48),
                    integer(config, "TopN", 10, 1, 50),
                    number(config, "DailyReferenceGold", 150000.0, 0.01, Double.MAX_VALUE),
                    integer(config, "CoincidenceMinimumPlayers", 3, 2, 100),
                    number(config, "SpikeMultiplier", 2.0, 1.01, 1000),
                    number(config, "Alerts.ConcentrationPercent", 50.0, 0.01, 100),
                    config.getBoolean(CONFIG + "Alerts.Enabled", false),
                    integer(config, "Alerts.CooldownMinutes", 30, 1, 1440));
            window = new SalesWindow(settings.maxEntries(), settings.retentionHours());
            window.snapshot(clock.instant());
            if (store == null && plugin.getDataFolder() != null)
                store = new SalesObservationStore(plugin.getDataFolder().toPath().resolve("monitoring/sales-observations.bin"));
            if (store != null) storageGeneration = store.nextGeneration();
            recovered = store == null || (previous != null && previouslyRecovered);
            if (previous != null) window.restore(previous, clock.instant());
            stopped = null;
            storage = store == null ? "Persistence unavailable; coverage is partial after restart."
                    : "Recovery pending; bounded observational checkpoint, not financial ledger.";
            failure = null;
            timer = plugin.getServer().getScheduler().runTaskTimer(plugin, this::refresh,
                    20L, settings.refreshSeconds() * 20L);
        } catch (RuntimeException e) {
            window = null;
            failure = "Commerce observation disabled: " + e.getClass().getSimpleName() + ". Check monitor configuration.";
            plugin.getLogger().warning(failure);
        }
    }

    private static int integer(FileConfiguration config, String key, int fallback, int minimum, int maximum) {
        double value = number(config, key, fallback, minimum, maximum);
        if (value != Math.rint(value)) throw new IllegalArgumentException(key + " must be an integer");
        return (int) value;
    }

    private static double number(FileConfiguration config, String key, Number fallback, double minimum, double maximum) {
        Object raw = config.get(CONFIG + key, fallback);
        if (!(raw instanceof Number n) || !Double.isFinite(n.doubleValue())
                || n.doubleValue() < minimum || n.doubleValue() > maximum) {
            throw new IllegalArgumentException(key + " is outside its supported range");
        }
        return n.doubleValue();
    }

    public void observeTrade(ServerShopBridge.ObservedTrade trade) {
        if (window == null || trade == null || !plugin.getServer().isPrimaryThread()) return;
        SalesWindow.Channel channel;
        if ("SELL".equals(trade.direction())) channel = SalesWindow.Channel.SERVER_SELL;
        else if ("BUY".equals(trade.direction())) channel = SalesWindow.Channel.SERVER_BUY;
        else return;
        window.observe(clock.instant(), trade.player(), channel, trade.material(), trade.gold(), trade.quantity());
    }

    public void observeLinkedSale(UUID owner, double income) {
        if (window == null || !plugin.getServer().isPrimaryThread()) return;
        window.observe(clock.instant(), owner, SalesWindow.Channel.QUICKSHOP, "UNKNOWN", income);
    }

    private void refresh() {
        if (reading || window == null) return;
        if (!recovered) {
            recover();
            return;
        }
        long current = generation;
        try {
            if (!serverShop) window.sourceUnavailable(clock.instant());
            SalesWindow.Snapshot input = window.snapshot(clock.instant());
            Settings options = settings;
            EconomyMonitor economy = plugin.getEconomyMonitor();
            List<String> economic = economy == null ? List.of("M007 economic report unavailable.") : economy.report(1);
            List<String> captured = economic == null ? List.of("M007 economic report unavailable.") : List.copyOf(economic);
            String persistence = storage;
            SalesObservationStore output = store;
            long publication = storageGeneration;
            String sources = "Sources: receipted /shop=" + serverShop + " linked QuickShop=" + quickShop
                    + "; absent sources mean unavailable coverage, not zero economic activity.";
            var scheduler = plugin.getServer().getScheduler();
            reading = true;
            reader = scheduler.runTaskAsynchronously(plugin, () -> {
                try {
                    var analysis = SalesWindow.analyze(input, options.topN(), options.reference(),
                            options.coincidencePlayers(), options.spikeMultiplier(), options.concentration());
                    String checkpoint = persistence;
                    if (output != null) {
                        try {
                            output.save(input, publication);
                            checkpoint = "Observational checkpoint saved at " + input.at()
                                    + "; retention=" + options.retentionHours() + "h; file capped at 32 MiB; restart gap stays partial.";
                        } catch (RuntimeException e) {
                            checkpoint = "Observation checkpoint unavailable; last good file retained. Restart coverage unknown.";
                        }
                    }
                    List<String> lines = new ArrayList<>();
                    lines.add("Stonks commerce observation | UTC snapshot " + input.at());
                    lines.add(sources);
                    lines.add(checkpoint);
                    lines.add("Minute buckets; partial windows are not full days. No enforcement. Private staff report only.");
                    lines.add("Alerts: " + (options.alerts() ? "enabled, log-only" : "disabled")
                            + "; alt heuristics are indicio/para revisao, never proof.");
                    lines.addAll(analysis.lines());
                    lines.add("Treasury / sustainability / company liquidity: M007 cached read-only report follows;"
                            + " /shop shares are not shares of all treasury outflows.");
                    lines.addAll(captured);
                    scheduler.runTask(plugin, () -> {
                        if (current != generation) return;
                        try {
                            cached = new Report(input.at(), lines);
                            failure = null;
                            logAlerts(input.at(), analysis.alerts(), options);
                        } finally {
                            reading = false;
                        }
                    });
                } catch (RuntimeException e) {
                    scheduler.runTask(plugin, () -> {
                        if (current != generation) return;
                        failed();
                    });
                }
            });
        } catch (RuntimeException e) {
            failed();
        }
    }

    private void recover() {
        long current = generation;
        Instant at = clock.instant();
        Settings options = settings;
        SalesObservationStore source = store;
        var scheduler = plugin.getServer().getScheduler();
        reading = true;
        try {
            reader = scheduler.runTaskAsynchronously(plugin, () -> {
                java.util.Optional<SalesWindow.Snapshot> loaded;
                String status;
                try {
                    loaded = source.load(at, options.maxEntries(), options.retentionHours());
                    status = loaded.isPresent() ? "Checkpoint recovered; downtime coverage is unknown."
                            : "No prior checkpoint; coverage starts with this activation.";
                } catch (RuntimeException e) {
                    loaded = java.util.Optional.empty();
                    status = "Observation checkpoint recovery unavailable; old file untouched; coverage partial.";
                }
                var input = loaded;
                String message = status;
                scheduler.runTask(plugin, () -> {
                    if (current != generation) return;
                    try {
                        input.ifPresent(snapshot -> window.restore(snapshot, clock.instant()));
                        storage = message;
                        recovered = true;
                    } finally {
                        reading = false;
                    }
                    refresh();
                });
            });
        } catch (RuntimeException e) {
            failed();
        }
    }

    private void failed() {
        reading = false;
        failure = "Commerce observation refresh unavailable. Last successful cache retained.";
    }

    private void logAlerts(Instant at, List<String> alerts, Settings options) {
        if (!options.alerts() || alerts.isEmpty() || (lastAlert != null
                && at.isBefore(lastAlert.plus(Duration.ofMinutes(options.cooldownMinutes()))))) return;
        lastAlert = at;
        for (String alert : alerts.stream().limit(10).toList()) {
            plugin.getLogger().warning("[Commerce observation] " + alert);
        }
        if (alerts.size() > 10) plugin.getLogger().warning("[Commerce observation] Additional indications in cached report.");
    }

    public List<String> report(int page) {
        if (cached == null) return List.of(failure == null ? "Commerce observation is initializing." : failure);
        int pages = Math.max(1, (cached.lines().size() + PAGE_SIZE - 1) / PAGE_SIZE);
        if (page < 1 || page > pages) return List.of("Commerce page must be between 1 and " + pages + ".");
        List<String> lines = new ArrayList<>();
        lines.add("Commerce observation page " + page + "/" + pages + " | snapshot " + cached.at()
                + " | cache age " + Math.max(0, Duration.between(cached.at(), clock.instant()).toSeconds()) + " seconds");
        if (failure != null) lines.add(failure);
        int start = (page - 1) * PAGE_SIZE;
        lines.addAll(cached.lines().subList(start, Math.min(start + PAGE_SIZE, cached.lines().size())));
        return List.copyOf(lines);
    }

    public void shutdown() {
        close();
        if (store == null || stopped == null) return;
        SalesWindow.Snapshot input = stopped;
        SalesObservationStore output = store;
        Settings options = settings;
        boolean needsRecovery = !stoppedRecovered;
        long publication = storageGeneration;
        var checkpoint = java.util.concurrent.CompletableFuture.runAsync(() -> {
            SalesWindow.Snapshot finalInput = input;
            if (needsRecovery) {
                var restored = new SalesWindow(options.maxEntries(), options.retentionHours());
                restored.snapshot(input.at());
                output.load(input.at(), options.maxEntries(), options.retentionHours())
                        .ifPresent(snapshot -> restored.restore(snapshot, input.at()));
                restored.restore(input, input.at());
                finalInput = restored.snapshot(input.at());
            }
            output.save(finalInput, publication);
        });
        try {
            checkpoint.get(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            output.nextGeneration();
            plugin.getLogger().warning("Final observation checkpoint interrupted; last successful checkpoint retained.");
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            output.nextGeneration();
            plugin.getLogger().warning("Final observation checkpoint unavailable; last successful checkpoint retained.");
        }
    }

    @Override
    public void close() {
        if (window != null) {
            stopped = window.snapshot(clock.instant());
            stoppedRecovered = recovered;
        }
        if (store != null) storageGeneration = store.nextGeneration();
        generation++;
        if (timer != null) timer.cancel();
        if (reader != null) reader.cancel();
        timer = null;
        reader = null;
        window = null;
        cached = null;
        reading = false;
        lastAlert = null;
        failure = "Commerce observation is inactive.";
    }
}
