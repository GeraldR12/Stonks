package me.geraldr12.monitoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SalesObservationStoreTest {
    @TempDir Path dir;
    private static final Instant NOW = Instant.parse("2026-11-28T12:00:00Z");
    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private SalesWindow.Snapshot sample(Instant at) {
        SalesWindow window = new SalesWindow(100);
        window.snapshot(at.minusSeconds(7200));
        window.observe(at.minusSeconds(3660), PLAYER, SalesWindow.Channel.SERVER_BUY, "BAMBOO", 2.5);
        window.observe(at.minusSeconds(60), PLAYER, SalesWindow.Channel.SERVER_SELL, "CACTUS", 4.25, 64);
        window.observe(at.minusSeconds(60), UUID.randomUUID(), SalesWindow.Channel.SERVER_SELL, "CACTUS", 4.25);
        window.observe(at.minusSeconds(60), PLAYER, SalesWindow.Channel.QUICKSHOP, "UNKNOWN", 0.1);
        return window.snapshot(at);
    }

    @Test void absentIsEmptyAndDoesNotCreateDirectory() {
        Path file = dir.resolve("missing/observations.bin");
        assertTrue(new SalesObservationStore(file).load(NOW, 100, 48).isEmpty());
        assertFalse(Files.exists(file.getParent()));
    }

    @Test void roundTripAcrossNewStorePreservesAmountsCoincidencesAndCoverage() {
        Path file = dir.resolve("nested/observations.bin");
        SalesWindow.Snapshot snapshot = sample(NOW);
        new SalesObservationStore(file).save(snapshot);
        assertEquals(snapshot, new SalesObservationStore(file).load(NOW, 100, 48).orElseThrow());
    }

    @Test void clipsWholeBucketsAndRecountsBeforeApplyingCapacity() {
        Path file = dir.resolve("observations.bin");
        new SalesObservationStore(file).save(sample(NOW));
        SalesWindow.Snapshot restored = new SalesObservationStore(file).load(NOW.plusSeconds(30), 5, 1).orElseThrow();
        assertEquals(NOW.plusSeconds(30), restored.at());
        assertEquals(1, restored.buckets().size());
        assertEquals(5, restored.entries());
        assertEquals(5, restored.maxEntries());
        assertFalse(restored.coverageSince().isBefore(NOW.minusSeconds(3570)));
        assertThrows(IllegalStateException.class, () -> new SalesObservationStore(file).load(NOW, 4, 1));
    }

    @Test void expiredDataIsAnEmptySnapshotNotAbsent() {
        Path file = dir.resolve("observations.bin");
        new SalesObservationStore(file).save(sample(NOW));
        SalesWindow.Snapshot restored = new SalesObservationStore(file).load(NOW.plusSeconds(49 * 3600), 1, 48).orElseThrow();
        assertTrue(restored.buckets().isEmpty());
        assertEquals(0, restored.entries());
    }

    @Test void oldPublicationCannotReplaceNewerSnapshotAndEqualClockCanRefresh() {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        SalesWindow.Snapshot newer = sample(NOW);
        store.save(newer);
        store.save(sample(NOW.minusSeconds(60)));
        assertEquals(newer, store.load(NOW, 100, 48).orElseThrow());
        SalesWindow window = new SalesWindow(100);
        SalesWindow.Snapshot equalClock = window.snapshot(NOW);
        store.save(equalClock);
        assertEquals(equalClock, store.load(NOW, 100, 48).orElseThrow());
    }

    @Test void rejectsInvalidArgumentsAndFutureWatermark() {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        assertThrows(IllegalArgumentException.class, () -> store.load(NOW, 0, 48));
        assertThrows(IllegalArgumentException.class, () -> store.load(NOW, 200001, 48));
        assertThrows(IllegalArgumentException.class, () -> store.load(NOW, 100, 0));
        assertThrows(IllegalArgumentException.class, () -> store.load(NOW, 100, 49));
        store.save(sample(NOW));
        assertThrows(IllegalStateException.class, () -> store.load(NOW.minusSeconds(1), 100, 48));
    }

    @Test void corruptionTruncationVersionAndOversizeAreErrors() throws Exception {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        store.save(sample(NOW));
        byte[] original = Files.readAllBytes(file);
        byte[] corrupt = original.clone();
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(file, corrupt);
        assertThrows(IllegalStateException.class, () -> store.load(NOW, 100, 48));
        Files.write(file, java.util.Arrays.copyOf(original, original.length - 1));
        assertThrows(IllegalStateException.class, () -> store.load(NOW, 100, 48));
        corrupt = original.clone();
        corrupt[7] = 99;
        Files.write(file, corrupt);
        assertThrows(IllegalStateException.class, () -> store.load(NOW, 100, 48));
        try (RandomAccessFile oversized = new RandomAccessFile(file.toFile(), "rw")) {
            oversized.setLength(32L * 1024 * 1024 + 1);
        }
        assertThrows(IllegalStateException.class, () -> store.load(NOW, 100, 48));
    }

    @Test void corruptionCanBeReplacedAndRevokedGenerationCannotPublish() throws Exception {
        Path file = dir.resolve("observations.bin");
        Files.writeString(file, "invalid observation cache");
        SalesObservationStore store = new SalesObservationStore(file);
        assertThrows(IllegalStateException.class, () -> store.load(NOW, 100, 48));
        long generation = store.nextGeneration();
        store.save(sample(NOW), generation);
        assertEquals(6, store.load(NOW, 100, 48).orElseThrow().entries());
        store.nextGeneration();
        store.save(new SalesWindow(100).snapshot(NOW.plusSeconds(60)), generation);
        assertEquals(NOW, store.load(NOW, 100, 48).orElseThrow().at());
    }

    @Test void invalidSavePreservesLastGoodFile() throws Exception {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        SalesWindow.Snapshot good = sample(NOW);
        store.save(good);
        byte[] previous = Files.readAllBytes(file);
        for (SalesWindow.Snapshot invalid : List.of(
                new SalesWindow.Snapshot(NOW, NOW.plusSeconds(1), Optional.empty(), 0, 0, 100, List.of()),
                new SalesWindow.Snapshot(NOW, NOW, Optional.of(NOW.plusSeconds(1)), 0, 0, 100, List.of()),
                new SalesWindow.Snapshot(NOW, NOW, Optional.empty(), -1, 0, 100, List.of()),
                new SalesWindow.Snapshot(NOW, NOW, Optional.empty(), 0, 12, 100, List.of()),
                invalidValue(BigDecimal.ZERO), invalidValue(new BigDecimal("-1")),
                invalidValue(new BigDecimal("1E+2000"))
        )) {
            assertThrows(IllegalStateException.class, () -> store.save(invalid));
            assertArrayEquals(previous, Files.readAllBytes(file));
        }
    }

    private SalesWindow.Snapshot invalidValue(BigDecimal value) {
        return new SalesWindow.Snapshot(NOW, NOW, Optional.empty(), 0, 1, 100,
                List.of(new SalesWindow.Bucket(NOW, Map.of(
                        new SalesWindow.Key(PLAYER, SalesWindow.Channel.SERVER_SELL, "CACTUS"), value), Map.of())));
    }

    @Test void correctlyChecksummedInvalidPayloadIsNotTrusted() throws Exception {
        Path file = dir.resolve("observations.bin");
        for (String channel : List.of("BOGUS", "SERVER_SELL")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(bytes)) {
                instant(out, NOW); instant(out, NOW); out.writeBoolean(false);
                out.writeLong(0); out.writeInt(1); out.writeInt(100); out.writeInt(1);
                instant(out, NOW); out.writeInt(1);
                out.writeLong(PLAYER.getMostSignificantBits()); out.writeLong(PLAYER.getLeastSignificantBits());
                out.writeUTF(channel); out.writeUTF("CACTUS"); out.writeUTF("-1"); out.writeInt(0);
            }
            byte[] payload = bytes.toByteArray();
            try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(file))) {
                out.writeInt(0x534F4253); out.writeInt(2); out.writeInt(payload.length);
                out.write(payload); out.write(MessageDigest.getInstance("SHA-256").digest(payload));
            }
            assertThrows(IllegalStateException.class, () -> new SalesObservationStore(file).load(NOW, 100, 48));
        }
    }

    private static void instant(DataOutputStream out, Instant instant) throws Exception {
        out.writeLong(instant.getEpochSecond()); out.writeInt(instant.getNano());
    }

    @Test void oversizedSavePreservesPreviousPublication() throws Exception {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        store.save(sample(NOW));
        byte[] previous = Files.readAllBytes(file);
        Map<SalesWindow.Key, BigDecimal> amounts = new java.util.HashMap<>();
        BigDecimal largeExactAggregate = new BigDecimal("9".repeat(1024));
        for (int i = 0; i < 34000; i++) {
            amounts.put(new SalesWindow.Key(new UUID(0, i), SalesWindow.Channel.SERVER_BUY, "CACTUS"),
                    largeExactAggregate);
        }
        SalesWindow.Snapshot tooLarge = new SalesWindow.Snapshot(NOW, NOW, Optional.empty(), 0,
                amounts.size(), 200000, List.of(new SalesWindow.Bucket(NOW, amounts, Map.of())));
        assertThrows(IllegalStateException.class, () -> store.save(tooLarge));
        assertArrayEquals(previous, Files.readAllBytes(file));
        try (var files = Files.list(dir)) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test void concurrentPublicationAndFreshStoreCannotRegressWatermark() throws Exception {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Callable<Void>> tasks = new java.util.ArrayList<>();
            for (int i = 0; i < 20; i++) {
                SalesWindow.Snapshot snapshot = sample(NOW.minusSeconds(i * 60L));
                tasks.add(() -> { store.save(snapshot); return null; });
            }
            for (var future : workers.invokeAll(tasks)) future.get();
        } finally {
            workers.shutdownNow();
        }
        assertEquals(NOW, store.load(NOW, 100, 48).orElseThrow().at());
        // Compare buckets too: load deliberately returns the requested current timestamp.
        SalesWindow.Snapshot current = store.load(NOW, 100, 48).orElseThrow();
        assertEquals(NOW.minusSeconds(60), current.buckets().getLast().minute());
        SalesObservationStore restarted = new SalesObservationStore(file);
        restarted.save(sample(NOW.minusSeconds(3600)));
        assertEquals(current, restarted.load(NOW, 100, 48).orElseThrow());
    }

    @Test void rejectsInvalidBucketMetadataAndCapacity() throws Exception {
        Path file = dir.resolve("observations.bin");
        SalesObservationStore store = new SalesObservationStore(file);
        for (Instant minute : List.of(NOW.plusSeconds(60), NOW.plusSeconds(1), NOW.minusSeconds(49 * 3600))) {
            SalesWindow.Bucket bucket = new SalesWindow.Bucket(minute,
                    Map.of(new SalesWindow.Key(PLAYER, SalesWindow.Channel.SERVER_BUY, "CACTUS"), BigDecimal.ONE), Map.of());
            assertThrows(IllegalStateException.class, () -> store.save(new SalesWindow.Snapshot(NOW,
                    NOW.minusSeconds(48 * 3600), Optional.empty(), 0, 1, 100, List.of(bucket))));
        }
        assertThrows(IllegalStateException.class, () -> store.save(new SalesWindow.Snapshot(NOW, NOW,
                Optional.empty(), 0, 0, 200001, List.of())));
        SalesWindow.Bucket invalidMaterial = new SalesWindow.Bucket(NOW,
                Map.of(new SalesWindow.Key(PLAYER, SalesWindow.Channel.SERVER_SELL, "UNTRUSTED"), BigDecimal.ONE), Map.of());
        assertThrows(IllegalStateException.class, () -> store.save(new SalesWindow.Snapshot(NOW, NOW,
                Optional.empty(), 0, 1, 100, List.of(invalidMaterial))));
        SalesWindow.Bucket unbackedCoincidence = new SalesWindow.Bucket(NOW,
                Map.of(new SalesWindow.Key(PLAYER, SalesWindow.Channel.SERVER_BUY, "CACTUS"), BigDecimal.ONE),
                Map.of(BigDecimal.valueOf(1.0), Set.of(PLAYER)));
        assertThrows(IllegalStateException.class, () -> store.save(new SalesWindow.Snapshot(NOW, NOW,
                Optional.empty(), 0, 2, 100, List.of(unbackedCoincidence))));
        assertFalse(Files.exists(file));
    }

    @Test void rejectsSymlinkFileAndSymlinkParent() throws Exception {
        Path real = dir.resolve("real");
        Files.createDirectory(real);
        Path link = dir.resolve("link");
        try { Files.createSymbolicLink(link, real); }
        catch (java.io.IOException | UnsupportedOperationException | SecurityException unavailable) {
            assumeTrue(false, "Symlink creation unavailable: " + unavailable.getClass().getSimpleName());
        }
        SalesObservationStore throughParent = new SalesObservationStore(link.resolve("observations.bin"));
        assertThrows(IllegalStateException.class, () -> throughParent.save(sample(NOW)));
        assertThrows(IllegalStateException.class, () -> throughParent.load(NOW, 100, 48));
        Path target = real.resolve("observations.bin");
        new SalesObservationStore(target).save(sample(NOW));
        Path fileLink = dir.resolve("file-link");
        Files.createSymbolicLink(fileLink, target);
        SalesObservationStore throughFile = new SalesObservationStore(fileLink);
        assertThrows(IllegalStateException.class, () -> throughFile.load(NOW, 100, 48));
        assertThrows(IllegalStateException.class, () -> throughFile.save(sample(NOW)));
    }
}
