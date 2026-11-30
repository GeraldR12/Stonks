package me.geraldr12.persistence;

import me.geraldr12.data.sources.yml.YmlDataSourceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DiscordJournalConfirmationTest {
    @TempDir Path root;

    @Test
    void unresolvedCompaniesIgnoreTradeWindowWhileTerminalRecordsAreExcludedAndScanIsReadOnly() throws Exception {
        persist(record(11, MarketTransactionStatus.PREPARED, 1), false);
        persist(record(12, MarketTransactionStatus.PREPARED, 300), false);
        persist(record(13, MarketTransactionStatus.PREPARED, 150), false);
        persist(record(21, MarketTransactionStatus.COMPLETED, 150), false);
        persist(record(22, MarketTransactionStatus.ABORTED, 150), false);
        persist(record(23, MarketTransactionStatus.COMPLETED, 150), true);
        persist(record(24, MarketTransactionStatus.ABORTED, 150), true);
        persist(record(25, MarketTransactionStatus.COMPENSATED, 150), false);
        Map<String, String> before = filesystemSnapshot();

        var journal = new MarketTransactionJournal(root.toFile());
        var summary = journal.monitoringSummary(100, 200, 100);
        var unconfirmed = journal.monitoringUnconfirmedCompanies(100);

        assertEquals(Set.of(11L, 12L, 13L), unconfirmed);
        assertEquals(new MarketTransactionJournal.MonitoringSummary(2, 0, 6, 60, 0), summary);
        assertThrows(UnsupportedOperationException.class, () -> unconfirmed.add(99L));
        assertThrows(UnsupportedOperationException.class, unconfirmed::clear);
        assertEquals(before, filesystemSnapshot(), "monitoring must not archive, repair or rewrite records");
    }

    @Test
    void completedTradeDoesNotHideAnUnresolvedRecordForTheSameCompany() {
        persist(record(11, MarketTransactionStatus.PREPARED, 1), false);
        persist(record(11, MarketTransactionStatus.COMPLETED, 150), true);
        var journal = new MarketTransactionJournal(root.toFile());
        var summary = journal.monitoringSummary(100, 200, 10);
        assertEquals(Set.of(11L), journal.monitoringUnconfirmedCompanies(10));
        assertEquals(1, summary.completedBuys());
    }

    @Test
    void pendingInspectionIsBoundedAndKeepsSummaryContractUnchanged() {
        persist(record(11, MarketTransactionStatus.PREPARED, 1), false);
        persist(record(12, MarketTransactionStatus.PREPARED, 1), false);
        var journal = new MarketTransactionJournal(root.toFile());
        assertThrows(IllegalStateException.class, () -> journal.monitoringUnconfirmedCompanies(1));
        assertThrows(IllegalArgumentException.class, () -> journal.monitoringUnconfirmedCompanies(0));
        assertEquals(new MarketTransactionJournal.MonitoringSummary(0, 0, 0, 0, 0),
                journal.monitoringSummary(100, 200, 10));
    }

    private MarketTransactionRecord record(long company, MarketTransactionStatus status, long timestamp) {
        MarketTransactionRecord record = new MarketTransactionRecord();
        record.setSchemaVersion(MarketTransactionRecord.LEGACY_SCHEMA_VERSION);
        record.setTransactionId(UUID.randomUUID().toString());
        record.setPlayerUuid(UUID.randomUUID().toString());
        record.setCompanyId(company);
        record.setOperation("BUY");
        record.setStatus(status);
        record.setTimestamp(timestamp);
        record.setQuantity(3);
        record.setValue(30);
        return record;
    }

    private void persist(MarketTransactionRecord record, boolean archived) {
        String path = "transactions/" + (archived ? "archive/" : "") + record.getTransactionId() + ".yml";
        assertTrue(new YmlDataSourceImpl<MarketTransactionRecord>(root.toFile()).save(path, record));
    }

    private Map<String, String> filesystemSnapshot() throws Exception {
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
