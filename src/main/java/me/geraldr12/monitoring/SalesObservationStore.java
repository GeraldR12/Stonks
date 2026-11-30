package me.geraldr12.monitoring;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Bounded local observation cache, NOT a financial ledger or source of balances.
 * No Java deserialization, network access, or Bukkit references. Call on a worker.
 * Loading preserves lastLoss: the owner must mark a restart/downtime coverage gap
 * at now when restoring the window, before using it for any completeness claim.
 * A single store instance serializes publications; equal-clock snapshots may refresh.
 * The cache directory must be plugin-owned (not writable by untrusted local users).
 */
public final class SalesObservationStore {
    private static final int MAGIC = 0x534F4253;
    private static final int VERSION = 2;
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final int MAX_ENTRIES = 200_000;
    private static final int MAX_BUCKETS = 2881;
    private static final int DIGEST_BYTES = 32;
    private static final int HEADER_BYTES = 12;
    private final Path path;
    private Instant publishedAt;
    private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();

    public long nextGeneration() {
        return generation.incrementAndGet();
    }

    public synchronized void save(SalesWindow.Snapshot snapshot, long expectedGeneration) {
        if (generation.get() == expectedGeneration) save(snapshot);
    }

    public SalesObservationStore(Path path) {
        this.path = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
        if (this.path.getFileName() == null) throw new IllegalArgumentException("Expected cache file");
    }

    public synchronized void save(SalesWindow.Snapshot snapshot) {
        Path temporary = null;
        long publication = generation.get();
        try {
            validate(snapshot);
            checkPath(false);
            if (publishedAt == null) {
                try {
                    Optional<SalesWindow.Snapshot> previous = read();
                    if (previous.isPresent()) publishedAt = previous.get().at();
                } catch (IllegalStateException corrupt) {
                    // An invalid observation cache can be atomically replaced, never used as financial evidence.
                    publishedAt = Instant.MIN;
                }
            }
            if (publishedAt != null && snapshot.at().isBefore(publishedAt)) return;
            byte[] payload = encode(snapshot);
            checkPath(true);
            temporary = Files.createTempFile(path.getParent(), ".sales-observations-", ".tmp");
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
                header.putInt(MAGIC).putInt(VERSION).putInt(payload.length).flip();
                write(channel, header);
                write(channel, ByteBuffer.wrap(payload));
                write(channel, ByteBuffer.wrap(digest(payload)));
                channel.force(true);
            }
            checkPath(false);
            // No non-atomic fallback: failure leaves the last published snapshot untouched.
            if (publication != generation.get()) return;
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            temporary = null;
            publishedAt = snapshot.at();
        } catch (IOException | RuntimeException failure) {
            throw failed("save", failure);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); }
                catch (IOException ignored) { /* Never remove the last good published cache. */ }
            }
        }
    }

    public synchronized Optional<SalesWindow.Snapshot> load(Instant now, int maxEntries, int retentionHours) {
        Objects.requireNonNull(now, "now");
        if (maxEntries < 1 || maxEntries > MAX_ENTRIES || retentionHours < 1 || retentionHours > 48)
            throw new IllegalArgumentException("maxEntries must be 1..200000 and retentionHours 1..48");
        try {
            checkPath(false);
            Optional<SalesWindow.Snapshot> stored = read();
            if (stored.isEmpty()) return Optional.empty();
            SalesWindow.Snapshot snapshot = stored.get();
            require(!snapshot.at().isAfter(now), "Future watermark");
            Instant cutoff = now.minusSeconds(retentionHours * 3600L);
            List<SalesWindow.Bucket> retained = new ArrayList<>();
            int entries = 0;
            for (SalesWindow.Bucket bucket : snapshot.buckets()) {
                // Exclude a straddling minute rather than claim exact retention of its trades.
                if (bucket.minute().isBefore(cutoff)) continue;
                retained.add(bucket);
                entries += entryCount(bucket);
            }
            require(entries <= maxEntries, "Retained snapshot exceeds configured capacity");
            Instant retainedSince = cutoff.equals(cutoff.truncatedTo(ChronoUnit.MINUTES))
                    ? cutoff : cutoff.truncatedTo(ChronoUnit.MINUTES).plusSeconds(60);
            Instant coverage = snapshot.coverageSince().isBefore(retainedSince)
                    ? retainedSince : snapshot.coverageSince();
            if (publishedAt == null || snapshot.at().isAfter(publishedAt)) publishedAt = snapshot.at();
            return Optional.of(new SalesWindow.Snapshot(now, coverage, snapshot.lastLoss(),
                    snapshot.dropped(), entries, maxEntries, retained));
        } catch (IOException | RuntimeException failure) {
            throw failed("load", failure);
        }
    }

    private Optional<SalesWindow.Snapshot> read() throws IOException {
        // Open with NOFOLLOW, check size on the actual opened handle before allocating/reading.
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = channel.size();
            require(size >= HEADER_BYTES + DIGEST_BYTES && size <= MAX_BYTES, "Invalid physical size");
            ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
            read(channel, header);
            header.flip();
            require(header.getInt() == MAGIC && header.getInt() == VERSION, "Invalid magic/version");
            int length = header.getInt();
            require(length >= 0 && length == size - HEADER_BYTES - DIGEST_BYTES, "Invalid payload size");
            byte[] payload = new byte[length];
            read(channel, ByteBuffer.wrap(payload));
            byte[] checksum = new byte[DIGEST_BYTES];
            read(channel, ByteBuffer.wrap(checksum));
            require(channel.size() == size && channel.read(ByteBuffer.allocate(1)) == -1, "Cache changed while reading");
            require(MessageDigest.isEqual(checksum, digest(payload)), "Checksum mismatch");
            SalesWindow.Snapshot snapshot = decode(payload);
            validate(snapshot);
            return Optional.of(snapshot);
        } catch (NoSuchFileException absent) {
            return Optional.empty();
        }
    }

    private byte[] encode(SalesWindow.Snapshot snapshot) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        // Bound output before ByteArrayOutputStream can grow past the physical file limit.
        try (DataOutputStream out = new DataOutputStream(new OutputStream() {
            private int size;
            @Override public void write(int value) throws IOException {
                reserve(1); bytes.write(value);
            }
            @Override public void write(byte[] values, int offset, int length) throws IOException {
                reserve(length); bytes.write(values, offset, length);
            }
            private void reserve(int length) throws IOException {
                if (length > MAX_BYTES - HEADER_BYTES - DIGEST_BYTES - size)
                    throw new IOException("Observation cache exceeds physical limit");
                size += length;
            }
        })) {
            instant(out, snapshot.at()); instant(out, snapshot.coverageSince());
            out.writeBoolean(snapshot.lastLoss().isPresent());
            if (snapshot.lastLoss().isPresent()) instant(out, snapshot.lastLoss().get());
            out.writeLong(snapshot.dropped()); out.writeInt(snapshot.entries()); out.writeInt(snapshot.maxEntries());
            out.writeInt(snapshot.buckets().size());
            for (SalesWindow.Bucket bucket : snapshot.buckets()) {
                instant(out, bucket.minute()); out.writeInt(bucket.amounts().size());
                for (var entry : bucket.amounts().entrySet()) {
                    uuid(out, entry.getKey().player()); out.writeUTF(entry.getKey().channel().name());
                    out.writeUTF(entry.getKey().material()); out.writeUTF(entry.getValue().toString());
                    BigDecimal quantity = bucket.quantities().get(entry.getKey());
                    out.writeUTF(quantity == null ? "" : quantity.toString());
                }
                out.writeInt(bucket.coincidences().size());
                for (var entry : bucket.coincidences().entrySet()) {
                    out.writeUTF(entry.getKey().toString()); out.writeInt(entry.getValue().size());
                    for (UUID player : entry.getValue()) uuid(out, player);
                }
            }
        }
        return bytes.toByteArray();
    }

    private SalesWindow.Snapshot decode(byte[] bytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            Instant at = instant(in), coverage = instant(in);
            int lossFlag = in.readUnsignedByte();
            require(lossFlag <= 1, "Invalid optional marker");
            Optional<Instant> loss = lossFlag == 1 ? Optional.of(instant(in)) : Optional.empty();
            long dropped = in.readLong();
            int declared = count(in, MAX_ENTRIES), capacity = count(in, MAX_ENTRIES);
            int bucketCount = count(in, MAX_BUCKETS);
            List<SalesWindow.Bucket> buckets = new ArrayList<>();
            int entries = 0;
            for (int b = 0; b < bucketCount; b++) {
                Instant minute = instant(in);
                int amountCount = count(in, MAX_ENTRIES - entries);
                entries += amountCount;
                Map<SalesWindow.Key, BigDecimal> amounts = new HashMap<>();
                Map<SalesWindow.Key, BigDecimal> quantities = new HashMap<>();
                for (int a = 0; a < amountCount; a++) {
                    SalesWindow.Key key = new SalesWindow.Key(uuid(in),
                            SalesWindow.Channel.valueOf(text(in, 16)), text(in, 16));
                    require(amounts.put(key, decimal(text(in, 1200))) == null, "Duplicate amount key");
                    String quantity = text(in, 1200);
                    if (!quantity.isEmpty()) quantities.put(key, decimal(quantity));
                }
                int groups = count(in, MAX_ENTRIES - entries);
                Map<BigDecimal, Set<UUID>> coincidences = new HashMap<>();
                for (int g = 0; g < groups; g++) {
                    BigDecimal value = decimal(text(in, 1200));
                    int players = count(in, MAX_ENTRIES - entries);
                    require(players > 0, "Empty coincidence group");
                    entries += players;
                    Set<UUID> members = new HashSet<>();
                    for (int p = 0; p < players; p++) require(members.add(uuid(in)), "Duplicate coincidence UUID");
                    require(coincidences.put(value, members) == null, "Duplicate coincidence value");
                }
                buckets.add(new SalesWindow.Bucket(minute, amounts, coincidences, quantities));
            }
            require(in.read() == -1, "Trailing payload data");
            return new SalesWindow.Snapshot(at, coverage, loss, dropped, declared, capacity, buckets);
        }
    }

    private static void validate(SalesWindow.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        Instant at = Objects.requireNonNull(snapshot.at(), "watermark");
        require(!Objects.requireNonNull(snapshot.coverageSince()).isAfter(at), "Future coverage");
        require(snapshot.lastLoss().map(loss -> !loss.isAfter(at)).orElse(true), "Invalid loss timestamp");
        require(snapshot.dropped() >= 0, "Negative dropped count");
        require(snapshot.maxEntries() > 0 && snapshot.maxEntries() <= MAX_ENTRIES, "Invalid capacity");
        require(snapshot.entries() >= 0 && snapshot.entries() <= snapshot.maxEntries(), "Invalid entry count");
        require(snapshot.buckets().size() <= MAX_BUCKETS, "Too many minute buckets");
        Instant cutoff = at.minusSeconds(48 * 3600L), previous = null;
        int entries = 0;
        for (SalesWindow.Bucket bucket : snapshot.buckets()) {
            Instant minute = Objects.requireNonNull(bucket.minute());
            require(minute.equals(minute.truncatedTo(ChronoUnit.MINUTES)), "Unaligned minute");
            require(!minute.isAfter(at) && minute.plusSeconds(60).isAfter(cutoff), "Bucket outside window");
            require(minute.plusSeconds(60).isAfter(snapshot.coverageSince()), "Bucket before coverage");
            require(previous == null || minute.isAfter(previous), "Unordered or duplicate minute");
            previous = minute;
            require(!bucket.amounts().isEmpty(), "Empty bucket");
            require(bucket.amounts().keySet().containsAll(bucket.quantities().keySet()), "Unbacked quantity");
            bucket.quantities().forEach((key, value) -> {
                validDecimal(value);
                require(!"UNKNOWN".equals(key.material()) && value.stripTrailingZeros().scale() <= 0,
                        "Invalid physical quantity");
            });
            Map<UUID, BigDecimal> sellerTotals = new HashMap<>();
            for (var entry : bucket.amounts().entrySet()) {
                SalesWindow.Key key = Objects.requireNonNull(entry.getKey());
                Objects.requireNonNull(key.player()); Objects.requireNonNull(key.channel());
                require(Set.of("CACTUS", "BAMBOO", "UNKNOWN").contains(key.material()), "Invalid material");
                validDecimal(entry.getValue());
                if (key.channel() == SalesWindow.Channel.SERVER_SELL)
                    sellerTotals.merge(key.player(), entry.getValue(), BigDecimal::add);
                require(++entries <= MAX_ENTRIES, "Too many entries");
            }
            for (var entry : bucket.coincidences().entrySet()) {
                validDecimal(entry.getKey());
                double value = entry.getKey().doubleValue();
                require(Double.isFinite(value) && value > 0
                        && BigDecimal.valueOf(value).equals(entry.getKey()), "Invalid exact trade value");
                require(!entry.getValue().isEmpty(), "Empty coincidence group");
                for (UUID player : entry.getValue()) {
                    require(sellerTotals.containsKey(player)
                            && sellerTotals.get(player).compareTo(entry.getKey()) >= 0, "Unbacked coincidence");
                    require(++entries <= MAX_ENTRIES, "Too many entries");
                }
            }
        }
        require(entries == snapshot.entries(), "Entry count mismatch");
    }

    private static int entryCount(SalesWindow.Bucket bucket) {
        int count = bucket.amounts().size();
        for (Set<UUID> players : bucket.coincidences().values()) count += players.size();
        return count;
    }

    /** Refuse symlinks in every existing component, including dangling links. */
    private void checkPath(boolean createParents) throws IOException {
        Path current = path.getRoot();
        for (Path component : path) {
            current = current.resolve(component);
            boolean file = current.equals(path);
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException absent) {
                if (!file && createParents) {
                    Files.createDirectory(current);
                    attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } else continue;
            }
            require(!attributes.isSymbolicLink() && (file ? attributes.isRegularFile() : attributes.isDirectory()),
                    "Cache path contains symlink or unexpected file type");
        }
    }

    private static String text(DataInputStream in, int limit) throws IOException {
        // Bound even string allocation before decoding modified UTF, rather than readUTF's 64 KiB.
        int length = in.readUnsignedShort();
        require(length <= limit, "Oversized text field");
        byte[] encoded = new byte[length + 2];
        encoded[0] = (byte) (length >>> 8); encoded[1] = (byte) length;
        in.readFully(encoded, 2, length);
        try (DataInputStream field = new DataInputStream(new ByteArrayInputStream(encoded))) {
            return field.readUTF();
        }
    }

    private static BigDecimal decimal(String value) {
        BigDecimal decimal = new BigDecimal(value);
        validDecimal(decimal);
        require(decimal.toString().equals(value), "Noncanonical decimal");
        return decimal;
    }

    private static void validDecimal(BigDecimal value) {
        Objects.requireNonNull(value);
        require(value.signum() > 0 && value.precision() <= 1024 && value.scale() >= -1024
                && value.scale() <= 1024 && value.toString().length() <= 1200, "Invalid monetary observation");
    }

    private static int count(DataInputStream in, int limit) throws IOException {
        int value = in.readInt();
        require(value >= 0 && value <= limit, "Invalid collection count");
        return value;
    }

    private static void instant(DataOutputStream out, Instant value) throws IOException {
        out.writeLong(value.getEpochSecond()); out.writeInt(value.getNano());
    }

    private static Instant instant(DataInputStream in) throws IOException {
        long seconds = in.readLong(); int nanos = in.readInt();
        require(nanos >= 0 && nanos < 1_000_000_000, "Invalid timestamp nanos");
        return Instant.ofEpochSecond(seconds, nanos);
    }

    private static void uuid(DataOutputStream out, UUID value) throws IOException {
        out.writeLong(value.getMostSignificantBits()); out.writeLong(value.getLeastSignificantBits());
    }

    private static UUID uuid(DataInputStream in) throws IOException { return new UUID(in.readLong(), in.readLong()); }

    private static byte[] digest(byte[] payload) {
        try { return MessageDigest.getInstance("SHA-256").digest(payload); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void read(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) if (channel.read(buffer) < 0) throw new IOException("Truncated cache");
    }

    private static void write(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private IllegalStateException failed(String operation, Exception cause) {
        return new IllegalStateException("Cannot " + operation + " observation cache " + path, cause);
    }
}
