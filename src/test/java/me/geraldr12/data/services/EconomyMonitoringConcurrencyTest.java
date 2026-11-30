package me.geraldr12.data.services;

import me.geraldr12.Stonks;
import me.geraldr12.data.entities.CompanyEntity;
import me.geraldr12.data.repositories.implementations.CompaniesRepository;
import me.geraldr12.data.sources.yml.YmlDataSourceImpl;
import me.geraldr12.data.sources.yml.implementations.CompaniesYml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EconomyMonitoringConcurrencyTest {
    @TempDir Path root;

    @Test
    void companyReaderWaitsForActualDatasourceWriterAndReceivesCompleteDetachedRecord() throws Exception {
        CompaniesYml writer = new CompaniesYml(root.toFile());
        CompaniesYml reader = new CompaniesYml(root.toFile());
        CompaniesRepository repository = new CompaniesRepository(root.toFile(), reader);
        CompaniesService service = new CompaniesService(mock(Stonks.class), repository);
        CompanyEntity original = company("before", 10, 80);
        assertTrue(writer.save("companies/7.yml", original));
        var earlier = service.monitoringCompanies(10);
        var serializing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        CompanyEntity replacement = new CompanyEntity() {
            @Override public String getName() {
                serializing.countDown();
                await(release);
                return "after";
            }
        };
        replacement.setId(7);
        replacement.setCurrentSharePrice(20);
        replacement.setTotalShares(100);
        replacement.setAvailableShares(60);
        replacement.setHistoric(List.of());
        var lockField = YmlDataSourceImpl.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        var lock = (ReentrantReadWriteLock) lockField.get(reader);
        var readerThread = new AtomicReference<Thread>();
        var executor = Executors.newFixedThreadPool(2);
        try {
            var write = executor.submit(() -> writer.save("companies/7.yml", replacement));
            assertTrue(serializing.await(5, TimeUnit.SECONDS));
            var read = executor.submit(() -> {
                readerThread.set(Thread.currentThread());
                return service.monitoringCompanies(10);
            });
            awaitCondition(() -> readerThread.get() != null && lock.hasQueuedThread(readerThread.get()));
            assertFalse(read.isDone());
            release.countDown();
            assertTrue(write.get(5, TimeUnit.SECONDS));
            var result = read.get(5, TimeUnit.SECONDS);
            assertEquals("after", result.getFirst().getName());
            assertEquals(20, result.getFirst().getCurrentSharePrice());
            assertEquals(60, result.getFirst().getAvailableShares());
            assertEquals("before", earlier.getFirst().getName());
            assertEquals(10, earlier.getFirst().getCurrentSharePrice());
            assertEquals(80, earlier.getFirst().getAvailableShares());
            assertThrows(UnsupportedOperationException.class, result::clear);
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void deletionBetweenInventoryAndLoadFailsRatherThanPublishingIncompleteCompanies() {
        CompaniesYml source = new CompaniesYml(root.toFile());
        assertTrue(source.save("companies/7.yml", company("before", 10, 80)));
        CompaniesRepository repository = spy(new CompaniesRepository(root.toFile(), source));
        doAnswer(call -> {
            var ids = call.callRealMethod();
            assertTrue(source.delete("companies/7.yml"));
            return ids;
        }).when(repository).monitoringIds(10);
        var service = new CompaniesService(mock(Stonks.class), repository);
        assertThrows(IllegalStateException.class, () -> service.monitoringCompanies(10));
    }

    @Test
    void fundsSnapshotExcludesConcurrentMutationUntilItsMonitorIsReleased() throws Exception {
        Path ledger = root.resolve("funds.yml");
        Files.writeString(ledger, "balances: {'7': 100}\npaidIn: 100\npaidOut: 0\n");
        CompanyFundsService service = new CompanyFundsService(() -> true, ledger);
        var earlier = service.monitoringSnapshot();
        var readerThread = new AtomicReference<Thread>();
        var executor = Executors.newSingleThreadExecutor();
        try {
            java.util.concurrent.Future<CompanyFundsService.MonitoringSnapshot> read;
            synchronized (service) {
                // Fixture-only mutation using the same monitor as the real reserve/save path.
                assertTrue(service.reserve(7, 30, "fixture-payout", "sale", "fixture"));
                read = executor.submit(() -> {
                    readerThread.set(Thread.currentThread());
                    return service.monitoringSnapshot();
                });
                awaitCondition(() -> readerThread.get() != null
                        && readerThread.get().getState() == Thread.State.BLOCKED);
                assertFalse(read.isDone());
            }
            byte[] beforeRead = Files.readAllBytes(ledger);
            var snapshot = read.get(5, TimeUnit.SECONDS);
            assertEquals(Map.of(7L, 70.0), snapshot.balances());
            assertEquals(Set.of(7L), snapshot.pendingCompanies());
            assertEquals(100, snapshot.totalHeld());
            assertEquals(Map.of(7L, 100.0), earlier.balances());
            assertTrue(earlier.pendingCompanies().isEmpty());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.balances().clear());
            assertThrows(UnsupportedOperationException.class, () -> snapshot.pendingCompanies().clear());
            assertArrayEquals(beforeRead, Files.readAllBytes(ledger));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private CompanyEntity company(String name, double price, int available) {
        CompanyEntity entity = new CompanyEntity();
        entity.setId(7);
        entity.setName(name);
        entity.setCurrentSharePrice(price);
        entity.setTotalShares(100);
        entity.setAvailableShares(available);
        entity.setHistoric(List.of());
        return entity;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("Latch timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void awaitCondition(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("Concurrent reader did not reach the expected lock");
            Thread.yield();
        }
    }
}
