package me.geraldr12.persistence;

import me.geraldr12.data.sources.yml.YmlDataSourceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import static org.junit.jupiter.api.Assertions.*;

class MarketTransactionJournalMonitoringTest {
    @TempDir Path root;

    @Test void summarizesArchivesAndDeduplicatesTerminalPendingWithoutWriting() throws Exception {
        MarketTransactionRecord buy = fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30);
        persist(buy, true);
        persist(buy, false);
        persist(fixture("SELL", MarketTransactionStatus.COMPLETED, 199, 4, 60), true);
        persist(fixture("BUY", MarketTransactionStatus.ABORTED, 150, 20, 200), true);
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 200, 8, 80), true);
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 99, 8, 80), true);
        persist(fixture("CREATE", MarketTransactionStatus.COMPLETED, 150, 8, 80), true);
        persist(fixture("SELL", MarketTransactionStatus.PREPARED, 150, 8, 80), false);
        Map<String, String> before = snapshot();
        MarketTransactionJournal.MonitoringSummary summary = journal().monitoringSummary(100, 200, 8);
        assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 1, 7, 30, 60), summary);
        assertEquals(before, snapshot());
    }

    @Test void includesCompletedPendingEvenWithoutArchive() {
        persist(fixture("SELL", MarketTransactionStatus.COMPLETED, 100, 2, 12), false);
        assertEquals(new MarketTransactionJournal.MonitoringSummary(0, 1, 2, 0, 12),
                journal().monitoringSummary(100, 101, 1));
    }

    @Test void malformedRecordFailsEvenOutsideWindowWithoutWriting() throws Exception {
        MarketTransactionRecord invalid = fixture("BUY", MarketTransactionStatus.COMPLETED, 1, 2, 12);
        invalid.setPlayerUuid("invalid");
        persist(invalid, true);
        Map<String, String> before = snapshot();
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(100, 200, 10));
        assertEquals(before, snapshot());
    }

    @Test void unreadableYamlFails() throws Exception {
        Files.createDirectories(root.resolve("transactions/archive"));
        Files.writeString(root.resolve("transactions/archive/" + UUID.randomUUID() + ".yml"), "broken: [");
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(0, 200, 10));
    }

    @Test void conflictingDuplicateFails() {
        MarketTransactionRecord buy = fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30);
        persist(buy, true);
        buy.setValue(31);
        persist(buy, false);
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(0, 200, 10));
    }

    @Test void limitCountsPhysicalRecordsIncludingOutOfWindowDuplicates() throws Exception {
        MarketTransactionRecord buy = fixture("BUY", MarketTransactionStatus.COMPLETED, 1, 3, 30);
        persist(buy, true);
        persist(buy, false);
        Map<String, String> before = snapshot();
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(100, 200, 1));
        assertEquals(before, snapshot());
    }

    @Test void invalidArgumentsFail() {
        assertThrows(IllegalArgumentException.class, () -> journal().monitoringSummary(200, 100, 10));
        assertThrows(IllegalArgumentException.class, () -> journal().monitoringSummary(0, 100, 0));
    }

    @Test void absentDirectoriesFailWithoutBootstrapping() throws Exception {
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(0, 200, 10));
        assertEquals(Map.of("", "directory"), snapshot());
    }

    @Test void unsupportedEntryAndNonterminalArchiveFail() throws Exception {
        Files.createDirectories(root.resolve("transactions/archive"));
        Path unsupported = root.resolve("transactions/unexpected.txt");
        Files.writeString(unsupported, "not a transaction");
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(0, 200, 10));
        Files.delete(unsupported);
        persist(fixture("BUY", MarketTransactionStatus.PREPARED, 100, 3, 30), true);
        assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(0, 200, 10));
    }

    @Test void scanDoesNotAcquireJournalMutationLock() throws Exception {
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30), true);
        MarketTransactionJournal journal = journal();
        var field = MarketTransactionJournal.class.getDeclaredField("journalLock");
        field.setAccessible(true);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            synchronized (field.get(journal)) {
                var result = executor.submit(() -> journal.monitoringSummary(100, 200, 1));
                assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 0, 3, 30, 0),
                        result.get(5, java.util.concurrent.TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void publicationInProgressInAnotherInstanceFailsClosedThenStableScanSucceeds() throws Exception {
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30), false);
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch allowRemoval = new CountDownLatch(1);
        // Existing deletion-policy seam pauses the real writer after its direct archive write,
        // while publication is still in progress and before pending removal.
        MarketTransactionJournal writer = new MarketTransactionJournal(root.toFile(), ignored -> true, ignored -> {
            published.countDown();
            await(allowRemoval);
            return true;
        });
        MarketTransactionJournal monitor = new MarketTransactionJournal(root.resolve("transactions/..").toFile());
        var executor = Executors.newFixedThreadPool(2);
        try {
            var publication = executor.submit(writer::recoverTerminalPendingRecords);
            assertTrue(published.await(5, TimeUnit.SECONDS));
            try {
                executor.submit(() -> assertThrows(IllegalStateException.class,
                        () -> monitor.monitoringSummary(100, 200, 2))).get(5, TimeUnit.SECONDS);
            } finally {
                allowRemoval.countDown();
            }
            assertTrue(publication.get(5, TimeUnit.SECONDS));
            assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 0, 3, 30, 0),
                    monitor.monitoringSummary(100, 200, 2));
        } finally {
            allowRemoval.countDown();
            executor.shutdownNow();
        }
    }

    @Test void publicationBeginningDuringRecordLoadFailsClosedEvenIfItFinishesBeforeScanReturns() throws Exception {
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30), false);
        MarketTransactionJournal monitor = journal();
        MarketTransactionJournal writer = new MarketTransactionJournal(root.resolve("transactions/..").toFile());
        CountDownLatch loaded = new CountDownLatch(1);
        CountDownLatch allowScan = new CountDownLatch(1);
        // Inject only the monitor's datasource spy. The real load completes before pausing;
        // the real writer can publish and remove pending without holding up that load's lock.
        var source = spy(new YmlDataSourceImpl<MarketTransactionRecord>(root.toFile()));
        doAnswer(invocation -> {
            Object result = invocation.callRealMethod();
            loaded.countDown();
            await(allowScan);
            return result;
        }).when(source).load(anyString(), eq(MarketTransactionRecord.class));
        var field = MarketTransactionJournal.class.getDeclaredField("dataSource");
        field.setAccessible(true);
        field.set(monitor, source);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var scan = executor.submit(() -> assertThrows(IllegalStateException.class,
                    () -> monitor.monitoringSummary(100, 200, 2)));
            assertTrue(loaded.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(writer.recoverTerminalPendingRecords());
            } finally {
                allowScan.countDown();
            }
            scan.get(5, TimeUnit.SECONDS);
            assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 0, 3, 30, 0),
                    monitor.monitoringSummary(100, 200, 2));
        } finally {
            allowScan.countDown();
            executor.shutdownNow();
        }
    }

    @Test void completeDirectArchivePathAlsoFencesConcurrentMonitor() throws Exception {
        assertDirectPublicationFenced(true);
    }

    @Test void abortDirectArchivePathAlsoFencesConcurrentMonitor() throws Exception {
        assertDirectPublicationFenced(false);
    }

    private void assertDirectPublicationFenced(boolean complete) throws Exception {
        var record = fixture("BUY", complete ? MarketTransactionStatus.COMPLETED
                : MarketTransactionStatus.PREPARED, 100, 3, 30);
        persist(record, false);
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch allowRemoval = new CountDownLatch(1);
        var writer = new MarketTransactionJournal(root.toFile(), ignored -> true, ignored -> {
            published.countDown();
            await(allowRemoval);
            return true;
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var publication = executor.submit(() -> complete ? writer.complete(record)
                    : writer.abort(record, "fixture abort"));
            assertTrue(published.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> journal().monitoringSummary(100, 200, 2));
            allowRemoval.countDown();
            assertTrue(publication.get(5, TimeUnit.SECONDS));
            assertEquals(new MarketTransactionJournal.MonitoringSummary(complete ? 1 : 0, 0,
                    complete ? 3 : 0, complete ? 30 : 0, 0), journal().monitoringSummary(100, 200, 2));
        } finally {
            allowRemoval.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void failedRemovalClosesPublicationAndStableScanDeduplicates() {
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30), false);
        MarketTransactionJournal writer = new MarketTransactionJournal(root.toFile(), ignored -> true, ignored -> false);
        assertFalse(writer.recoverTerminalPendingRecords());
        assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 0, 3, 30, 0),
                journal().monitoringSummary(100, 200, 2));
    }

    @Test void exceptionalRemovalClosesPublicationAndStableScanDeduplicates() {
        persist(fixture("BUY", MarketTransactionStatus.COMPLETED, 100, 3, 30), false);
        MarketTransactionJournal writer = new MarketTransactionJournal(root.toFile(), ignored -> true, ignored -> {
            throw new IllegalStateException("Injected removal failure");
        });
        assertThrows(IllegalStateException.class, writer::recoverTerminalPendingRecords);
        assertEquals(new MarketTransactionJournal.MonitoringSummary(1, 0, 3, 30, 0),
                journal().monitoringSummary(100, 200, 2));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS), "Timed out waiting for test latch");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }

    private MarketTransactionJournal journal() { return new MarketTransactionJournal(root.toFile()); }

    private MarketTransactionRecord fixture(String operation, MarketTransactionStatus status,
                                             long timestamp, int quantity, double value) {
        MarketTransactionRecord record = new MarketTransactionRecord();
        record.setSchemaVersion(MarketTransactionRecord.LEGACY_SCHEMA_VERSION);
        record.setTransactionId(UUID.randomUUID().toString());
        record.setPlayerUuid(UUID.randomUUID().toString());
        record.setCompanyId(1L);
        record.setOperation(operation);
        record.setStatus(status);
        record.setTimestamp(timestamp);
        record.setQuantity(quantity);
        record.setValue(value);
        return record;
    }

    private void persist(MarketTransactionRecord record, boolean archived) {
        String path = "transactions/" + (archived ? "archive/" : "") + record.getTransactionId() + ".yml";
        assertTrue(new YmlDataSourceImpl<MarketTransactionRecord>(root.toFile()).save(path, record));
    }

    private Map<String, String> snapshot() throws Exception {
        Map<String, String> result = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.toList()) {
                result.put(root.relativize(path).toString(), Files.isDirectory(path) ? "directory"
                        : Files.getLastModifiedTime(path) + ":" + Files.readString(path));
            }
        }
        return result;
    }
}
