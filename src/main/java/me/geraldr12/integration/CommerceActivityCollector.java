package me.geraldr12.integration;

import me.geraldr12.data.services.ShopLinksService;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

public final class CommerceActivityCollector implements Listener {
    private static final Duration MAX_RETENTION = Duration.ofHours(1);
    private static final int MAX_OBSERVATIONS_PER_TOWN = 10_000;

    private final QuickShopAdapter quickShop;
    private final TownyAdapter towny;
    private final Map<UUID, Deque<CommerceObservation>> byTown = new HashMap<>();
    private final Deque<LinkedTrade> linkedTrades = new ArrayDeque<>();
    private ShopLinksService shopLinks;
    private final java.util.function.BooleanSupplier primaryThread;
    private final java.util.function.Function<Location, Object> townResolver;
    private final Registration registration;
    private final boolean optionalIntegration;
    private boolean registered;

    private record LinkedTrade(ShopLinksService.ShopLink link, Instant time) {}

    /** Receives each sale a linked selling shop made, with what its owner earned (after QuickShop's tax). */
    @FunctionalInterface
    public interface LinkedSaleSink {
        void onLinkedSale(ShopLinksService.ShopLink link, UUID shopOwner, double ownerIncome);
    }

    private LinkedSaleSink linkedSaleSink;
    private LinkedSaleSink linkedSaleObserver = (link, owner, income) -> {};

    public void observeLinkedSales(LinkedSaleSink observer) {
        linkedSaleObserver = observer == null ? (link, owner, income) -> {} : observer;
    }

    public void onLinkedSale(LinkedSaleSink sink) {
        linkedSaleSink = sink;
    }

    public void observeLinkedShops(ShopLinksService links) {
        shopLinks = links;
    }

    public long linkedTradeCount(long companyId) {
        if (shopLinks == null || !isRegistered()) return -1;
        Instant cutoff = Instant.now().minus(MAX_RETENTION);
        pruneLinkedTrades(cutoff);
        return linkedTrades.stream().filter(trade -> trade.link().companyId() == companyId)
                .filter(trade -> shopLinks.linkOf(trade.link().shopId()).filter(trade.link()::equals).isPresent()).count();
    }

    private void pruneLinkedTrades(Instant cutoff) {
        while (!linkedTrades.isEmpty() && linkedTrades.peekFirst().time().isBefore(cutoff)) linkedTrades.removeFirst();
    }
    @FunctionalInterface
    interface Registration {
        void register(Plugin plugin, CommerceActivityCollector collector)
                throws ReflectiveOperationException;
    }

    public CommerceActivityCollector(QuickShopAdapter quickShop, TownyAdapter towny) {
        this(quickShop, towny, Bukkit::isPrimaryThread,
                towny == null ? ignored -> null : towny::townAt,
                CommerceActivityCollector::registerWithBukkit, true);
    }

    CommerceActivityCollector(QuickShopAdapter quickShop, TownyAdapter towny,
                              java.util.function.BooleanSupplier primaryThread) {
        this(quickShop, towny, primaryThread,
                towny == null ? ignored -> null : towny::townAt);
    }

    CommerceActivityCollector(QuickShopAdapter quickShop, TownyAdapter towny,
                              java.util.function.BooleanSupplier primaryThread,
                              java.util.function.Function<Location, Object> townResolver) {
        this(quickShop, towny, primaryThread, townResolver,
                CommerceActivityCollector::registerWithBukkit, true);
    }

    CommerceActivityCollector(QuickShopAdapter quickShop, TownyAdapter towny,
                              java.util.function.BooleanSupplier primaryThread,
                              java.util.function.Function<Location, Object> townResolver,
                              Registration registration) {
        this(quickShop, towny, primaryThread, townResolver, registration, false);
    }

    private CommerceActivityCollector(QuickShopAdapter quickShop, TownyAdapter towny,
                                      java.util.function.BooleanSupplier primaryThread,
                                      java.util.function.Function<Location, Object> townResolver,
                                      Registration registration,
                                      boolean optionalIntegration) {
        this.quickShop = quickShop;
        this.towny = towny;
        this.primaryThread = primaryThread;
        this.townResolver = townResolver;
        this.registration = registration;
        this.optionalIntegration = optionalIntegration;
    }

    static final int MAX_OBSERVATIONS = MAX_OBSERVATIONS_PER_TOWN;

    public synchronized void register(Plugin plugin) {
        if (registered || (optionalIntegration
                && quickShop.status() != IntegrationStatus.AVAILABLE)) return;

        try {
            registration.register(plugin, this);
            registered = true;
        } catch (ReflectiveOperationException | LinkageError ignored) {
            registered = false;
            HandlerList.unregisterAll(this);
        } catch (RuntimeException exception) {
            registered = false;
            HandlerList.unregisterAll(this);
            throw exception;
        }
    }

    private static void registerWithBukkit(Plugin plugin,
                                           CommerceActivityCollector collector)
            throws ReflectiveOperationException {
        ClassLoader loader = collector.quickShop.classLoader();
        Class<? extends Event> eventType = Class.forName(
                "com.ghostchu.quickshop.api.event.economy.ShopSuccessPurchaseEvent",
                true,
                loader).asSubclass(Event.class);
        EventExecutor executor = collector.createExecutor(eventType);
        Bukkit.getPluginManager().registerEvent(
                eventType,
                collector,
                EventPriority.MONITOR,
                executor,
                plugin);
    }

    public synchronized void unregister() {
        HandlerList.unregisterAll(this);
        registered = false;
    }

    public synchronized boolean isRegistered() {
        return registered;
    }

    EventExecutor createExecutor(Class<? extends Event> expectedEventType) {
        return (listener, event) -> {
            if (event.getClass() != expectedEventType) return;
            observe(event);
        };
    }

    private void observe(Event event) {
        if (!primaryThread.getAsBoolean()) return;
        try {
            observeEvent(event);
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
    }

    void observeEvent(Object event) throws ReflectiveOperationException {
            Object shop = event.getClass().getMethod("getShop").invoke(event);
        Number amount = (Number) event.getClass().getMethod("getAmount").invoke(event);
        Instant now = Instant.now();
        if (shopLinks != null && amount != null && amount.longValue() > 0) observeLinkedTrade(event, shop, now);
            Location location = (Location) shop.getClass().getMethod("getLocation").invoke(shop);
            Object town = townResolver.apply(location);
            if (town == null) return;
            UUID townId = (UUID) town.getClass().getMethod("getUUID").invoke(town);
        observeResolved(townId, amount, now);
    }

    private void observeLinkedTrade(Object event, Object shop, Instant now) {
        try {
            Number id = (Number) shop.getClass().getMethod("getShopId").invoke(shop);
            java.util.Optional<ShopLinksService.ShopLink> link = shopLinks.linkOf(id.longValue());
            link.ifPresent(found -> {
                pruneLinkedTrades(now.minus(MAX_RETENTION));
                if (linkedTrades.size() >= MAX_OBSERVATIONS) linkedTrades.removeFirst();
                linkedTrades.addLast(new LinkedTrade(found, now));
            });
            if (link.isPresent()) reportLinkedSale(event, shop, link.get());
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
    }

    /** Only a selling shop earns its owner gold; a buying shop pays it out, so it reports nothing. */
    void reportLinkedSale(Object event, Object shop, ShopLinksService.ShopLink link)
            throws ReflectiveOperationException {
        java.util.Optional<QuickShopAdapter.ShopInfo> info = QuickShopAdapter.describe(shop);
        if (info.isEmpty() || !info.get().selling()) return;
        double balance = ((Number) event.getClass().getMethod("getBalance").invoke(event)).doubleValue();
        double tax = ((Number) event.getClass().getMethod("getTax").invoke(event)).doubleValue();
        double income = balance - Math.max(0, tax);
        if (!Double.isFinite(income) || income <= 0) return;
        try {
            linkedSaleObserver.onLinkedSale(link, info.get().owner(), income);
        } catch (Throwable ignored) {
            // Observation cannot prevent the financial sink.
        }
        if (linkedSaleSink != null) linkedSaleSink.onLinkedSale(link, info.get().owner(), income);
    }

    static CommerceObservation normalize(Number amount, Number balance, Instant observedAt) {
        if (amount == null || amount.doubleValue() < 0
                || !Double.isFinite(amount.doubleValue())
                || amount.longValue() != amount.doubleValue()) return null;
        boolean volumeAvailable = balance != null
                && Double.isFinite(balance.doubleValue())
                && balance.doubleValue() >= 0;
        return new CommerceObservation(observedAt, amount.longValue(),
                volumeAvailable ? balance.doubleValue() : 0.0,
                volumeAvailable);
    }

    void observeResolved(UUID townId, Number quantity, Instant observedAt) {
        CommerceObservation observation = normalize(quantity, null, observedAt);
        if (observation == null) return;
        Deque<CommerceObservation> observations = byTown.computeIfAbsent(
                townId, ignored -> new ArrayDeque<>());
        appendAndPrune(observations, observation, observedAt);
    }

    static void appendAndPrune(Deque<CommerceObservation> observations,
                               CommerceObservation observation, Instant now) {
        observations.addLast(observation);
        while (observations.size() > MAX_OBSERVATIONS_PER_TOWN) observations.removeFirst();
        Instant cutoff = now.minus(MAX_RETENTION);
        while (!observations.isEmpty()
                && observations.peekFirst().observedAt().isBefore(cutoff)) {
            observations.removeFirst();
        }
    }

    public CommerceSnapshot snapshot(UUID townId, Instant observedAt, Duration window) {
        if (!primaryThread.getAsBoolean()) {
            throw new IllegalStateException("Commerce snapshots must be captured on the main thread");
        }
        Deque<CommerceObservation> observations = byTown.get(townId);
        if (observations == null) return CommerceSnapshot.unavailable(observedAt, window);
        trim(observations, observedAt, window);
        return aggregate(observations, observedAt, window);
    }

    static void trim(Deque<CommerceObservation> observations, Instant observedAt, Duration window) {
        Instant cutoff = observedAt.minus(window);
        while (!observations.isEmpty() && observations.peekFirst().observedAt().isBefore(cutoff)) {
            observations.removeFirst();
        }
    }

    static CommerceSnapshot aggregate(Deque<CommerceObservation> observations,
                                      Instant observedAt, Duration window) {
        if (observations.isEmpty()) return CommerceSnapshot.unavailable(observedAt, window);
        long quantity = 0;
        double volume = 0.0;
        boolean volumeAvailable = true;
        try {
            for (CommerceObservation observation : observations) {
                quantity = Math.addExact(quantity, observation.quantity());
                volume += observation.volume();
                volumeAvailable &= observation.volumeAvailable();
            }
        } catch (ArithmeticException e) {
            return CommerceSnapshot.unavailable(observedAt, window);
        }
        if (!Double.isFinite(volume)) return CommerceSnapshot.unavailable(observedAt, window);
        return new CommerceSnapshot(
                new CommerceSnapshot.OptionalLongValue(true, observations.size()),
                new CommerceSnapshot.OptionalLongValue(true, quantity),
                volumeAvailable
                        ? new TownSnapshot.OptionalDoubleValue(true, volume)
                        : TownSnapshot.OptionalDoubleValue.unavailable(),
                CommerceSnapshot.OptionalLongValue.unavailable(),
                observedAt, window, IntegrationStatus.AVAILABLE);
    }
}
