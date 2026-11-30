package me.geraldr12.integration;

import me.geraldr12.data.services.TreasuryService;
import me.geraldr12.integration.virtualshop.FakeVirtualProduct;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static me.geraldr12.integration.ServerShopReceiptBridgeTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ServerShopObservationTest {
    @TempDir Path temp;
    final UUID id = UUID.randomUUID();
    final List<Runnable> tasks = new ArrayList<>();
    final List<ServerShopBridge.ObservedTrade> observed = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    final Gateway gateway = new Gateway();
    double balance = 500;
    TreasuryService treasury;

    ServerShopBridge bridge(boolean receipts) {
        gateway.balance = 1000;
        treasury = new TreasuryService(gateway, temp.resolve("ledger.yml"));
        var bridge = new ServerShopBridge(treasury, warnings::add, p -> balance, tasks::add);
        bridge.useReceipts(receipts);
        bridge.observeTrades(observed::add);
        return bridge;
    }

    Event trade(ServerShopBridge bridge, String direction, List<Item> items, boolean preview,
                boolean successful, boolean arm) {
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        bridge.onValidated(new Event(new Prepared(direction, items, 10, player) {
            @Override public boolean isPreview() { return preview; }
        }));
        Event event = new Event(new Completed(direction, items, new Balance(10), successful, player));
        bridge.onCompleted(event);
        if (arm) bridge.onCompletedMonitor(event);
        return event;
    }

    void receipt(ServerShopBridge bridge, UUID receipt, boolean successful, String delta) {
        bridge.onReceipt(new TneReceiptSource.Receipt(receipt, id, successful,
                new java.math.BigDecimal(delta), "Vault", false));
    }

    void tick(double delta) {
        balance += delta;
        var pending = List.copyOf(tasks);
        tasks.clear();
        pending.forEach(Runnable::run);
    }

    List<Item> unknown() { return List.of(new Item(new FakeVirtualProduct())); }

    @Test void buyAndSellPublishOnlyAfterReceiptedSettlement() {
        var bridge = bridge(true);
        for (String direction : List.of("BUY", "SELL")) {
            int before = observed.size();
            trade(bridge, direction, unknown(), false, true, true);
            assertEquals(before, observed.size());
            receipt(bridge, UUID.randomUUID(), true, direction.equals("BUY") ? "-10" : "10");
            assertEquals(before, observed.size());
            tick(direction.equals("BUY") ? -10 : 10);
            assertEquals(new ServerShopBridge.ObservedTrade(id, direction, 10, "UNKNOWN"), observed.getLast());
        }
        assertEquals(List.of("+10.0", "-10.0"), gateway.moves);
        assertFalse(treasury.needsReview());
        assertTrue(warnings.isEmpty());
    }

    @Test void observerFailureDoesNotChangeFinancialSuccess() {
        var bridge = bridge(true);
        bridge.observeTrades(trade -> { throw new IllegalStateException("observer"); });
        trade(bridge, "BUY", unknown(), false, true, true);
        receipt(bridge, UUID.randomUUID(), true, "-10");
        assertDoesNotThrow(() -> tick(-10));
        assertEquals(List.of("+10.0"), gateway.moves);
        assertFalse(treasury.needsReview());
        assertTrue(warnings.isEmpty());
    }

    @Test void fallbackDoesNotPublish() {
        var bridge = bridge(false);
        trade(bridge, "BUY", unknown(), false, true, true);
        tick(-10);
        assertEquals(List.of("+10.0"), gateway.moves);
        assertTrue(observed.isEmpty());
    }

    @Test void previewFailedAndCancelledEventsDoNotPublish() {
        var bridge = bridge(true);
        trade(bridge, "BUY", unknown(), true, true, true);
        trade(bridge, "BUY", unknown(), false, false, true);
        var cancelled = trade(bridge, "SELL", unknown(), false, true, false);
        cancelled.setCancelled(true);
        bridge.onCompletedMonitor(cancelled);
        receipt(bridge, UUID.randomUUID(), true, "10");
        tick(0);
        assertTrue(observed.isEmpty());
        assertEquals(List.of("-10.0", "+10.0"), gateway.moves);
        assertFalse(treasury.needsReview());
    }

    @Test void failedReceiptDoesNotPublish() {
        var bridge = bridge(true);
        trade(bridge, "BUY", unknown(), false, true, true);
        receipt(bridge, UUID.randomUUID(), false, "0");
        tick(0);
        assertTrue(observed.isEmpty());
        assertTrue(gateway.moves.isEmpty());
        assertTrue(treasury.needsReview());
    }

    @Test void failedReceiptAlongsideSuccessfulPaymentDoesNotPublishOrChangeAccounting() {
        var bridge = bridge(true);
        trade(bridge, "BUY", unknown(), false, true, true);
        receipt(bridge, UUID.randomUUID(), true, "-10");
        receipt(bridge, UUID.randomUUID(), false, "0");
        tick(-10);
        assertTrue(observed.isEmpty());
        assertEquals(List.of("+10.0"), gateway.moves);
        assertFalse(treasury.needsReview());
    }

    @Test void defaultAndNullObserverAndObserverErrorPreserveFinancialSuccess() {
        gateway.balance = 1000;
        treasury = new TreasuryService(gateway, temp.resolve("ledger.yml"));
        var bridge = new ServerShopBridge(treasury, warning -> { throw new AssertionError(warning); },
                p -> balance, tasks::add);
        bridge.useReceipts(true);
        for (int i = 0; i < 3; i++) {
            if (i == 1) bridge.observeTrades(null);
            if (i == 2) bridge.observeTrades(trade -> { throw new AssertionError("observer"); });
            trade(bridge, "BUY", unknown(), false, true, true);
            receipt(bridge, UUID.randomUUID(), true, "-10");
            assertDoesNotThrow(() -> tick(-10));
        }
        assertEquals(List.of("+10.0", "+10.0", "+10.0"), gateway.moves);
        assertFalse(treasury.needsReview());
    }

    @Test void unarmedTradeAndMissingReceiptDoNotPublish() {
        var bridge = bridge(true);
        trade(bridge, "BUY", unknown(), false, true, false);
        receipt(bridge, UUID.randomUUID(), true, "-10");
        tick(-10);
        assertTrue(observed.isEmpty());
        assertTrue(gateway.moves.isEmpty());
        assertTrue(treasury.needsReview());
    }

    @Test void duplicateReceiptDoesNotPublishAgain() {
        var bridge = bridge(true);
        UUID receipt = UUID.randomUUID();
        for (int i = 0; i < 2; i++) {
            trade(bridge, "BUY", unknown(), false, true, true);
            receipt(bridge, receipt, true, "-10");
            tick(-10);
        }
        assertEquals(1, observed.size());
        assertEquals(List.of("+10.0"), gateway.moves);
        assertTrue(treasury.needsReview());
    }

    @Test void cancellationAfterArmingSuppressesObservationWithoutChangingAccounting() {
        var bridge = bridge(true);
        var event = trade(bridge, "BUY", unknown(), false, true, true);
        event.setCancelled(true);
        receipt(bridge, UUID.randomUUID(), true, "-10");
        tick(-10);
        assertTrue(observed.isEmpty());
        assertEquals(List.of("+10.0"), gateway.moves);
    }

    @Test void homogeneousMaterialIsCapturedBeforePaymentAndMixedOrBrokenIsUnknown() throws Exception {
        var bridge = bridge(true);
        try (URLClassLoader loader = contentApi()) {
            Class<?> content = loader.loadClass("su.nightexpress.excellentshop.product.content.ItemContent");
            Class<?> product = loader.loadClass("su.nightexpress.excellentshop.virtualshop.Product");
            ItemStack cactus = new ItemStack(Material.CACTUS);
            Object physical = content.getConstructor(ItemStack.class).newInstance(cactus);
            Object bamboo = content.getConstructor(ItemStack.class).newInstance(new ItemStack(Material.BAMBOO));
            Object a = product.getConstructor(Object.class).newInstance(physical);
            Object b = product.getConstructor(Object.class).newInstance(bamboo);
            Object broken = product.getConstructor(Object.class).newInstance((Object) null);
            List<List<Item>> cases = List.of(List.of(new Item(a), new Item(a)),
                    List.of(new Item(a), new Item(b)), List.of(new Item(broken)),
                    List.of(new Item(product.getConstructor(Object.class).newInstance(new Lookalike()))));
            for (int i = 0; i < cases.size(); i++) {
                cactus.setType(Material.CACTUS);
                var event = trade(bridge, "SELL", cases.get(i), false, true, true);
                assertFalse(event.isCancelled());
                cactus.setType(Material.STONE);
                receipt(bridge, UUID.randomUUID(), true, "10");
                tick(10);
                assertEquals(i == 0 ? "CACTUS" : "UNKNOWN", observed.getLast().material());
            }
            assertEquals(List.of("-10.0", "-10.0", "-10.0", "-10.0"), gateway.moves);
            assertFalse(treasury.needsReview());
            assertTrue(warnings.isEmpty());
        }
    }

    @Test void unknownQuantityAndLegacyConstructorRemainCompatible() {
        var legacy = new ServerShopBridge.ObservedTrade(id, "SELL", 10, "UNKNOWN");
        assertEquals(-1L, legacy.quantity());
        var bridge = bridge(true);
        trade(bridge, "SELL", unknown(), false, true, true);
        receipt(bridge, UUID.randomUUID(), true, "10.00");
        tick(10);
        assertEquals(-1L, observed.getLast().quantity());
        assertEquals(legacy, observed.getLast());
    }

    @Test void duplicateCallbacksForSettledEventDoNotPublishTwice() {
        var bridge = bridge(true);
        var event = trade(bridge, "SELL", unknown(), false, true, true);
        receipt(bridge, UUID.randomUUID(), true, "4.25");
        receipt(bridge, UUID.randomUUID(), true, "5.75");
        var callbacks = List.copyOf(tasks);
        tick(10);
        assertEquals(1, observed.size());
        assertEquals(new java.math.BigDecimal("10.00").abs().doubleValue(), observed.getLast().gold());
        callbacks.forEach(Runnable::run);
        bridge.onCompleted(event);
        bridge.onCompletedMonitor(event);
        tick(0);
        assertEquals(1, observed.size());
        assertEquals(List.of("-10.0"), gateway.moves);
    }

    @Test void repeatedMonitorBeforeReceiptDoesNotPublishUnconfirmedTrade() {
        var bridge = bridge(true);
        var event = trade(bridge, "BUY", unknown(), false, true, true);
        bridge.onCompletedMonitor(event);
        receipt(bridge, UUID.randomUUID(), true, "-10");
        tick(-10);
        // Existing financial guard treats even the same Wait as a second trade.
        // Preserve that accounting behavior: an unconfirmed settlement must not be observed.
        assertTrue(observed.isEmpty());
        assertTrue(gateway.moves.isEmpty());
        assertTrue(treasury.needsReview());
        assertTrue(warnings.stream().anyMatch(w -> w.contains("a second trade started")));
    }

    public record QuantityItem(Object product, int units) {}

    @SuppressWarnings({"rawtypes", "unchecked"})
    @Test void physicalQuantityUsesBundleSizeAndIsCapturedBeforePayment() throws Exception {
        var bridge = bridge(true);
        try (URLClassLoader loader = quantityApi()) {
            var content = loader.loadClass("su.nightexpress.excellentshop.product.content.ItemContent");
            var product = loader.loadClass("su.nightexpress.excellentshop.virtualshop.QuantityProduct");
            Object cactus = content.getConstructor(ItemStack.class).newInstance(new ItemStack(Material.CACTUS));
            Object bamboo = content.getConstructor(ItemStack.class).newInstance(new ItemStack(Material.BAMBOO));
            Object a = product.getConstructor(Object.class, int.class).newInstance(cactus, 16);
            Object b = product.getConstructor(Object.class, int.class).newInstance(bamboo, 16);
            List<List<QuantityItem>> cases = List.of(
                    List.of(new QuantityItem(a, 3), new QuantityItem(a, 2)),
                    List.of(new QuantityItem(a, 3), new QuantityItem(b, 2)),
                    List.of(new QuantityItem(a, 0)),
                    List.of(new QuantityItem(a, -1)),
                    List.of(new QuantityItem(a, Integer.MAX_VALUE)));
            for (int i = 0; i < cases.size(); i++) {
                product.getField("size").setInt(a, 16);
                trade(bridge, "SELL", (List) cases.get(i), false, true, true);
                product.getField("size").setInt(a, 1);
                receipt(bridge, UUID.randomUUID(), true, "10.00");
                tick(10);
                assertEquals(i == 0 ? 80L : -1L, observed.getLast().quantity());
                assertEquals(i == 1 ? "UNKNOWN" : "CACTUS", observed.getLast().material());
            }
            assertFalse(treasury.needsReview());
            assertTrue(warnings.isEmpty());
        }
    }

    @Test void materialWithoutReliableQuantityApiKeepsQuantityUnknown() throws Exception {
        var bridge = bridge(true);
        try (URLClassLoader loader = contentApi()) {
            var content = loader.loadClass("su.nightexpress.excellentshop.product.content.ItemContent");
            var product = loader.loadClass("su.nightexpress.excellentshop.virtualshop.Product");
            Object physical = content.getConstructor(ItemStack.class).newInstance(new ItemStack(Material.CACTUS, 16));
            Object a = product.getConstructor(Object.class).newInstance(physical);
            trade(bridge, "SELL", List.of(new Item(a)), false, true, true);
            receipt(bridge, UUID.randomUUID(), true, "10");
            tick(10);
            assertEquals("CACTUS", observed.getLast().material());
            assertEquals(-1L, observed.getLast().quantity());
            assertFalse(treasury.needsReview());
        }
    }

    URLClassLoader quantityApi() throws Exception {
        URLClassLoader loader = contentApi();
        Path source = temp.resolve("QuantityProduct.java");
        Files.writeString(source, """
                package su.nightexpress.excellentshop.virtualshop;
                public class QuantityProduct extends Product {
                    public int size;
                    public QuantityProduct(Object content, int size) { super(content); this.size = size; }
                    public int getUnitSize() { return size; }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", temp + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                "-d", temp.toString(), source.toString()));
        return loader;
    }

    public static class Lookalike {
        public ItemStack getItem() { return new ItemStack(Material.CACTUS); }
    }

    URLClassLoader contentApi() throws Exception {
        Path content = temp.resolve("ItemContent.java");
        Path product = temp.resolve("Product.java");
        Files.writeString(content, """
                package su.nightexpress.excellentshop.product.content;
                public class ItemContent {
                    private final org.bukkit.inventory.ItemStack item;
                    public ItemContent(org.bukkit.inventory.ItemStack item) { this.item = item; }
                    public org.bukkit.inventory.ItemStack getItem() { return item; }
                }
                """);
        Files.writeString(product, """
                package su.nightexpress.excellentshop.virtualshop;
                public class Product {
                    private final Object content;
                    public Product(Object content) { this.content = content; }
                    public Object getContent() {
                        if (content == null) throw new LinkageError("optional API failure");
                        return content;
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-classpath", System.getProperty("java.class.path"), "-d", temp.toString(),
                content.toString(), product.toString()));
        return new URLClassLoader(new java.net.URL[]{temp.toUri().toURL()}, getClass().getClassLoader());
    }
}
