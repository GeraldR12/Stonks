package me.geraldr12.integration;

import me.geraldr12.data.services.ShopLinksService;
import org.bukkit.Location;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CommerceSaleObservationTest {
    final UUID owner = UUID.randomUUID();
    final ShopLinksService.ShopLink link = new ShopLinksService.ShopLink(12, 7, owner.toString(), 0);
    final List<String> calls = new ArrayList<>();

    CommerceActivityCollector collector(boolean main, boolean linked) {
        var collector = new CommerceActivityCollector(null, null, () -> main, location -> null);
        var links = mock(ShopLinksService.class);
        when(links.linkOf(12)).thenReturn(linked ? Optional.of(link) : Optional.empty());
        collector.observeLinkedShops(links);
        return collector;
    }

    CommerceActivityCollector.LinkedSaleSink sink(String label) {
        return (actual, uuid, income) -> {
            assertEquals(link, actual);
            assertEquals(owner, uuid);
            assertEquals(90, income);
            calls.add(label);
        };
    }

    @Test void observerRunsBeforeUnchangedFinancialSink() throws Exception {
        var collector = collector(true, true);
        collector.observeLinkedSales(sink("observation"));
        collector.onLinkedSale(sink("finance"));
        collector.createExecutor(Sale.class).execute(collector, new Sale(new Shop(owner, true), 2, 100, 10));
        assertEquals(List.of("observation", "finance"), calls);
    }

    @Test void observerFailureCannotPreventOrRepeatFinancialSink() throws Exception {
        var collector = collector(true, true);
        collector.observeLinkedSales((link, uuid, income) -> { throw new IllegalStateException("observer"); });
        collector.onLinkedSale(sink("finance"));
        assertDoesNotThrow(() -> collector.createExecutor(Sale.class)
                .execute(collector, new Sale(new Shop(owner, true), 2, 100, 10)));
        assertEquals(List.of("finance"), calls);
    }

    @Test void observerErrorCannotPreventFinancialSink() throws Exception {
        var collector = collector(true, true);
        collector.observeLinkedSales((link, uuid, income) -> { throw new AssertionError("observer"); });
        collector.onLinkedSale(sink("finance"));
        assertDoesNotThrow(() -> collector.createExecutor(Sale.class)
                .execute(collector, new Sale(new Shop(owner, true), 2, 100, 10)));
        assertEquals(List.of("finance"), calls);
    }

    @Test void observerWorksWithoutFinancialSink() throws Exception {
        var collector = collector(true, true);
        collector.observeLinkedSales(sink("observation"));
        collector.createExecutor(Sale.class).execute(collector, new Sale(new Shop(owner, true), 2, 100, 10));
        assertEquals(List.of("observation"), calls);
    }

    @Test void invalidBuyingUnlinkedAndOffThreadSalesDoNotPublishOrMoveMoney() throws Exception {
        for (boolean main : List.of(false, true)) {
            for (boolean linked : List.of(false, true)) {
                var collector = collector(main, linked);
                collector.observeLinkedSales(sink("observation"));
                collector.onLinkedSale(sink("finance"));
                var executor = collector.createExecutor(Sale.class);
                executor.execute(collector, new Sale(new Shop(owner, false), 2, 100, 10));
                executor.execute(collector, new Sale(new Shop(owner, true), 2, 10, 10));
                executor.execute(collector, new Sale(new Shop(owner, true), 2, Double.NaN, 10));
                executor.execute(collector, new Sale(new Shop(owner, true), 0, 100, 10));
                if (!main || !linked) executor.execute(collector, new Sale(new Shop(owner, true), 2, 100, 10));
            }
        }
        assertTrue(calls.isEmpty());
    }

    @Test void defaultAndNullObserverPreserveFinancialSink() throws Exception {
        var collector = collector(true, true);
        collector.onLinkedSale(sink("finance"));
        var executor = collector.createExecutor(Sale.class);
        executor.execute(collector, new Sale(new Shop(owner, true), 2, 100, 10));
        collector.observeLinkedSales(null);
        executor.execute(collector, new Sale(new Shop(owner, true), 2, 100, 10));
        assertEquals(List.of("finance", "finance"), calls);
    }

    public record Owner(UUID uuid) {
        public Optional<UUID> getUniqueIdOptional() { return Optional.of(uuid); }
    }

    public record Shop(UUID owner, boolean selling) {
        public long getShopId() { return 12; }
        public Owner getOwner() { return new Owner(owner); }
        public boolean isSelling() { return selling; }
        public Location getLocation() { return null; }
    }

    public static class Sale extends Event {
        private static final HandlerList HANDLERS = new HandlerList();
        final Shop shop;
        final int amount;
        final double balance, tax;
        Sale(Shop shop, int amount, double balance, double tax) {
            this.shop = shop; this.amount = amount; this.balance = balance; this.tax = tax;
        }
        public Shop getShop() { return shop; }
        public int getAmount() { return amount; }
        public double getBalance() { return balance; }
        public double getTax() { return tax; }
        @Override public HandlerList getHandlers() { return HANDLERS; }
        public static HandlerList getHandlerList() { return HANDLERS; }
    }
}
