package me.geraldr12.monitoring;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Volatile observations, never a ledger or an enforcement mechanism. Call snapshot once when
 * enabling to establish coverage (otherwise coverage starts at the first valid observation).
 * Minute buckets retain 48h; no individual trades, Bukkit objects or unbounded material names.
 * Arbitrary-second lower boundaries exclude the entire straddling minute, never misattribute it;
 * affected coverage is explicitly partial. Late observations before startup/retention are ignored.
 */
public final class SalesWindow {
    public enum Channel { SERVER_SELL, SERVER_BUY, QUICKSHOP }

    public record Key(UUID player, Channel channel, String material) { }

    public record Bucket(Instant minute, Map<Key, BigDecimal> amounts,
                         Map<BigDecimal, Set<UUID>> coincidences, Map<Key, BigDecimal> quantities) {
        public Bucket(Instant minute, Map<Key, BigDecimal> amounts, Map<BigDecimal, Set<UUID>> coincidences) {
            this(minute, amounts, coincidences, Map.of());
        }
        public Bucket {
            amounts = Map.copyOf(amounts);
            quantities = Map.copyOf(quantities);
            Map<BigDecimal, Set<UUID>> copy = new HashMap<>();
            coincidences.forEach((value, players) -> copy.put(value, Set.copyOf(players)));
            coincidences = Map.copyOf(copy);
        }
    }

    /** entries counts both aggregate keys and distinct minute/value/player heuristic memberships. */
    public record Snapshot(Instant at, Instant coverageSince, Optional<Instant> lastLoss,
                           long dropped, int entries, int maxEntries, List<Bucket> buckets) {
        public Snapshot {
            lastLoss = Objects.requireNonNull(lastLoss);
            buckets = List.copyOf(buckets);
        }
    }

    /** All monetary amounts are exact decimal sums of BigDecimal.valueOf(validated double). */
    public record Totals(BigDecimal sell, BigDecimal buy, BigDecimal quickShop,
                         Map<UUID, BigDecimal> sellers, Map<String, BigDecimal> materials,
                         Map<UUID, BigDecimal> shopOwners) {
        public Totals {
            sellers = Map.copyOf(sellers);
            materials = Map.copyOf(materials);
            shopOwners = Map.copyOf(shopOwners);
        }
    }

    public record Seller(UUID player, BigDecimal gold, double sharePercent) { }
    public record Hour(Instant hour, BigDecimal sell) { }
    public record Coincidence(Instant minute, BigDecimal value, Set<UUID> players) {
        public Coincidence { players = Set.copyOf(players); }
    }

    /**
     * Concentration is a metric, not a configured verdict: runtime may filter its descriptive
     * alert separately using largestSharePercent/topSharePercent. Default alert threshold is 50%.
     * baseline24h is absent unless the entire previous+current 48h has coverage, without loss.
     * utcDayComplete means complete observation from UTC midnight through snapshot.at, not a
     * finished calendar day. No totals are extrapolated. topN <= 0 yields an empty ranking;
     * invalid reference/spike thresholds disable those computations; coincidence minimum < 2
     * disables that heuristic. Its signature is same minute + exact value across distinct SELL
     * UUIDs, across materials, with no pairwise comparisons or identity inference.
     */
    public record Analysis(Totals rolling24h, Totals utcDay, Optional<Totals> baseline24h,
                           boolean rollingComplete, boolean utcDayComplete,
                           List<Seller> topSellers, double largestSharePercent,
                           double topSharePercent, long observedAtReference,
                           List<Hour> history, List<Coincidence> coincidences,
                           List<String> lines, List<String> alerts) {
        public Analysis {
            topSellers = List.copyOf(topSellers);
            history = List.copyOf(history);
            coincidences = List.copyOf(coincidences);
            lines = List.copyOf(lines);
            alerts = List.copyOf(alerts);
        }
        public boolean baselineAvailable() { return baseline24h.isPresent(); }
    }

    private static final long DAY = 86400;
    private final int maxEntries;
    private final int retentionHours;
    private final TreeMap<Instant, MutableBucket> buckets = new TreeMap<>();
    private Instant watermark;
    private Instant coverageSince;
    private Instant lastLoss;
    private long dropped;
    private int entries;

    private static final class MutableBucket {
        private final Map<Key, BigDecimal> amounts = new HashMap<>();
        private final Map<Key, BigDecimal> quantities = new HashMap<>();
        private final Map<BigDecimal, Set<UUID>> coincidences = new HashMap<>();
        private int entries;
    }

    public SalesWindow(int maxEntries) {
        this(maxEntries, 48);
    }

    public SalesWindow(int maxEntries, int retentionHours) {
        if (maxEntries <= 0 || retentionHours < 1 || retentionHours > 48)
            throw new IllegalArgumentException("Invalid capacity or retention");
        this.maxEntries = maxEntries;
        this.retentionHours = retentionHours;
    }

    public synchronized void observe(Instant at, UUID player, Channel channel, String material, double gold) {
        observe(at, player, channel, material, gold, -1);
    }

    public synchronized void observe(Instant at, UUID player, Channel channel, String material, double gold, long quantity) {
        if (at == null || player == null || channel == null || material == null
                || !Double.isFinite(gold) || gold <= 0) return;
        advance(at);
        if (at.isBefore(coverageSince) || at.isBefore(watermark.minusSeconds(retentionHours * 3600L))) return;
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        MutableBucket bucket = buckets.get(minute);
        Key key = new Key(player, channel, material(material));
        if (bucket == null || !bucket.amounts.containsKey(key)) {
            if (entries >= maxEntries) { loss(at); return; }
            if (bucket == null) {
                bucket = new MutableBucket();
                buckets.put(minute, bucket);
            }
            bucket.amounts.put(key, BigDecimal.ZERO);
            bucket.entries++;
            entries++;
        }
        BigDecimal amount = BigDecimal.valueOf(gold);
        boolean existing = bucket.amounts.get(key).signum() > 0;
        bucket.amounts.merge(key, amount, BigDecimal::add);
        if (quantity > 0 && !"UNKNOWN".equals(key.material()) && (!existing || bucket.quantities.containsKey(key)))
            bucket.quantities.merge(key, BigDecimal.valueOf(quantity), BigDecimal::add);
        else bucket.quantities.remove(key);
        if (channel == Channel.SERVER_SELL) {
            Set<UUID> players = bucket.coincidences.get(amount);
            if (players == null || !players.contains(player)) {
                if (entries >= maxEntries) { loss(at); return; }
                if (players == null) {
                    players = new HashSet<>();
                    bucket.coincidences.put(amount, players);
                }
                players.add(player);
                bucket.entries++;
                entries++;
            }
        }
    }

    /** A stale snapshot request uses the monotonic watermark, never includes future data as past. */
    public synchronized Snapshot snapshot(Instant at) {
        Objects.requireNonNull(at, "at");
        advance(at);
        List<Bucket> copy = new ArrayList<>();
        buckets.forEach((minute, bucket) -> copy.add(new Bucket(minute, bucket.amounts, bucket.coincidences, bucket.quantities)));
        return new Snapshot(watermark, coverageSince, Optional.ofNullable(lastLoss),
                dropped, entries, maxEntries, copy);
    }

    public synchronized void restore(Snapshot stored, Instant now) {
        advance(now);
        if (coverageSince.isAfter(stored.coverageSince())) coverageSince = stored.coverageSince();
        dropped = dropped > Long.MAX_VALUE - stored.dropped() ? Long.MAX_VALUE : dropped + stored.dropped();
        for (Bucket source : stored.buckets()) {
            if (source.minute().isAfter(now) || source.minute().isBefore(now.minusSeconds(retentionHours * 3600L))) continue;
            MutableBucket target = buckets.computeIfAbsent(source.minute(), ignored -> new MutableBucket());
            for (var e : source.amounts().entrySet()) {
                boolean exists = target.amounts.containsKey(e.getKey());
                if (!exists && entries >= maxEntries) { loss(now); continue; }
                target.amounts.merge(e.getKey(), e.getValue(), BigDecimal::add);
                if (!exists) { target.entries++; entries++; }
                BigDecimal quantity = source.quantities().get(e.getKey());
                if (quantity != null && (!exists || target.quantities.containsKey(e.getKey())))
                    target.quantities.merge(e.getKey(), quantity, BigDecimal::add);
                else target.quantities.remove(e.getKey());
            }
            Set<UUID> sellers = new HashSet<>();
            target.amounts.keySet().stream().filter(k -> k.channel() == Channel.SERVER_SELL)
                    .forEach(k -> sellers.add(k.player()));
            source.coincidences().forEach((value, players) -> {
                for (UUID player : players) {
                    if (!sellers.contains(player)) continue;
                    Set<UUID> members = target.coincidences.get(value);
                    if (members != null && members.contains(player)) continue;
                    if (entries >= maxEntries) { loss(now); continue; }
                    target.coincidences.computeIfAbsent(value, ignored -> new HashSet<>()).add(player);
                    target.entries++; entries++;
                }
            });
            if (target.amounts.isEmpty()) buckets.remove(source.minute());
        }
        // A recovered checkpoint cannot prove activity between its capture and this activation.
        lastLoss = now;
        advance(now);
    }

    private void advance(Instant at) {
        if (watermark == null) { watermark = at; coverageSince = at; }
        if (at.isAfter(watermark)) watermark = at;
        Instant cutoff = watermark.minusSeconds(retentionHours * 3600L);
        if (coverageSince.isBefore(cutoff)) coverageSince = cutoff;
        while (!buckets.isEmpty() && !buckets.firstKey().plusSeconds(60).isAfter(cutoff)) {
            entries -= buckets.pollFirstEntry().getValue().entries;
        }
    }

    public synchronized void sourceUnavailable(Instant at) {
        advance(at);
        lastLoss = watermark;
    }

    private void loss(Instant at) {
        if (dropped < Long.MAX_VALUE) dropped++;
        if (lastLoss == null || at.isAfter(lastLoss)) lastLoss = at;
    }

    private static String material(String name) {
        // Do not retain arbitrary user/API material names, even if capacity is small.
        if ("CACTUS".equalsIgnoreCase(name)) return "CACTUS";
        if ("BAMBOO".equalsIgnoreCase(name)) return "BAMBOO";
        return "UNKNOWN";
    }

    /** Pure analysis of a detached snapshot: no monitor lock, Bukkit references, or side effects. */
    public static Analysis analyze(Snapshot snapshot, int topN, double referenceLimit,
                                   int coincidenceMinimumPlayers, double spikeMultiplier) {
        return analyze(snapshot, topN, referenceLimit, coincidenceMinimumPlayers, spikeMultiplier, 50);
    }

    public static Analysis analyze(Snapshot snapshot, int topN, double referenceLimit,
                                   int coincidenceMinimumPlayers, double spikeMultiplier, double concentrationPercent) {
        Objects.requireNonNull(snapshot, "snapshot");
        Instant at = snapshot.at();
        Instant rollingStart = at.minusSeconds(DAY);
        Instant baselineStart = at.minusSeconds(2 * DAY);
        Instant dayStart = at.atOffset(ZoneOffset.UTC).toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC);
        Accumulator rolling = new Accumulator(), daily = new Accumulator(), baseline = new Accumulator();
        List<Coincidence> coincidences = new ArrayList<>();
        Map<Instant, BigDecimal> hours = new TreeMap<>();
        Instant firstHour = at.truncatedTo(ChronoUnit.HOURS).minusSeconds(47 * 3600);
        for (int h = 0; h < 48; h++) hours.put(firstHour.plusSeconds(h * 3600L), BigDecimal.ZERO);
        boolean splitRolling = false, splitBaseline = false;
        for (Bucket bucket : snapshot.buckets()) {
            Instant minute = bucket.minute();
            boolean inRolling = !minute.isBefore(rollingStart) && !minute.isAfter(at);
            boolean inBaseline = !minute.isBefore(baselineStart)
                    && !minute.plusSeconds(60).isAfter(rollingStart);
            splitRolling |= straddles(minute, rollingStart);
            splitBaseline |= straddles(minute, baselineStart) || straddles(minute, rollingStart);
            for (var entry : bucket.amounts().entrySet()) {
                if (inRolling) rolling.add(entry.getKey(), entry.getValue());
                if (inBaseline) baseline.add(entry.getKey(), entry.getValue());
                if (!minute.isBefore(dayStart) && !minute.isAfter(at)) daily.add(entry.getKey(), entry.getValue());
                Instant hour = minute.truncatedTo(ChronoUnit.HOURS);
                if (entry.getKey().channel() == Channel.SERVER_SELL && hours.containsKey(hour))
                    hours.merge(hour, entry.getValue(), BigDecimal::add);
            }
            if (inRolling && coincidenceMinimumPlayers >= 2) {
                bucket.coincidences().forEach((value, players) -> {
                    if (players.size() >= coincidenceMinimumPlayers)
                        coincidences.add(new Coincidence(minute, value, players));
                });
            }
        }
        Totals totals = rolling.freeze(), day = daily.freeze();
        boolean rollingComplete = covered(snapshot, rollingStart) && !splitRolling;
        boolean dayComplete = covered(snapshot, dayStart);
        boolean baselineComplete = covered(snapshot, baselineStart) && !splitBaseline;
        Optional<Totals> previous = baselineComplete ? Optional.of(baseline.freeze()) : Optional.empty();
        List<Seller> ranked = totals.sellers().entrySet().stream()
                .sorted(Map.Entry.<UUID, BigDecimal>comparingByValue().reversed()
                        .thenComparing(e -> e.getKey().toString()))
                .limit(Math.max(0, topN))
                .map(e -> new Seller(e.getKey(), e.getValue(), percent(e.getValue(), totals.sell()))).toList();
        BigDecimal largest = totals.sellers().values().stream().max(Comparator.naturalOrder()).orElse(BigDecimal.ZERO);
        BigDecimal top = ranked.stream().map(Seller::gold).reduce(BigDecimal.ZERO, BigDecimal::add);
        double largestPercent = percent(largest, totals.sell()), topPercent = percent(top, totals.sell());
        long reference = Double.isFinite(referenceLimit) && referenceLimit > 0
                ? day.sellers().values().stream().filter(v -> v.compareTo(BigDecimal.valueOf(referenceLimit)) >= 0).count() : 0;
        coincidences.sort(Comparator.comparing(Coincidence::minute).thenComparing(Coincidence::value));
        List<Hour> history = hours.entrySet().stream().map(e -> new Hour(e.getKey(), e.getValue())).toList();
        List<String> lines = new ArrayList<>(), alerts = new ArrayList<>();
        lines.add("Observed /shop only; coverage rolling24h=" + rollingComplete + " UTC-day=" + dayComplete
                + " baseline24h=" + baselineComplete + " since=" + snapshot.coverageSince()
                + " entries=" + snapshot.entries() + "/" + snapshot.maxEntries() + " dropped=" + snapshot.dropped()
                + " lastLoss=" + snapshot.lastLoss() + "; minute-boundary truncation is partial, no extrapolation");
        lines.add("Rolling24h SERVER_SELL=" + totals.sell() + " SERVER_BUY=" + totals.buy()
                + " QUICKSHOP=" + totals.quickShop() + " (separate owner income; not treasury outflow)");
        lines.add("UTC-day observed SERVER_SELL=" + day.sell() + " SERVER_BUY=" + day.buy()
                + " QUICKSHOP=" + day.quickShop() + "; observed >= reference; not confirmed SellLimit hits="
                + reference + " reference=" + referenceLimit + "; refused unknown");
        lines.add("Rolling24h SELL products=" + totals.materials());
        lines.add("SELL concentration: largest=" + format(largestPercent) + "%; top-" + ranked.size()
                + "=" + format(topPercent) + "%; denominator observed SERVER_SELL=" + totals.sell());
        Map<UUID, BigDecimal> quantities = new HashMap<>();
        Set<UUID> unknownQuantities = new HashSet<>();
        Map<UUID, Map<String, BigDecimal>> productsBySeller = new HashMap<>();
        Set<UUID> rankedPlayers = ranked.stream().map(Seller::player).collect(java.util.stream.Collectors.toSet());
        for (Bucket bucket : snapshot.buckets()) {
            if (bucket.minute().isBefore(rollingStart) || bucket.minute().isAfter(at)) continue;
            bucket.amounts().forEach((key, value) -> {
                if (key.channel() == Channel.SERVER_SELL && rankedPlayers.contains(key.player())) {
                    productsBySeller.computeIfAbsent(key.player(), ignored -> new TreeMap<>())
                            .merge(key.material(), value, BigDecimal::add);
                    BigDecimal quantity = bucket.quantities().get(key);
                    if (quantity == null) unknownQuantities.add(key.player());
                    else quantities.merge(key.player(), quantity, BigDecimal::add);
                }
            });
        }
        for (Seller seller : ranked) lines.add("SELL UUID=" + seller.player() + " gold=" + seller.gold()
                + " share=" + format(seller.sharePercent()) + "% products=" + productsBySeller.get(seller.player())
                + " physical quantity=" + (unknownQuantities.contains(seller.player()) ? "unknown" : quantities.get(seller.player())));
        var dailyRanked = day.sellers().entrySet().stream()
                .sorted(Map.Entry.<UUID, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(Math.max(0, topN)).toList();
        BigDecimal dayLargest = day.sellers().values().stream().max(Comparator.naturalOrder()).orElse(BigDecimal.ZERO);
        BigDecimal dayTop = dailyRanked.stream().map(Map.Entry::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
        lines.add("UTC-day SELL concentration: largest=" + format(percent(dayLargest, day.sell()))
                + "%; top-" + dailyRanked.size() + "=" + format(percent(dayTop, day.sell()))
                + "%; denominator observed SERVER_SELL=" + day.sell() + "; coverage=" + dayComplete);
        for (var seller : dailyRanked) lines.add("UTC-day SELL UUID=" + seller.getKey() + " gold=" + seller.getValue()
                + " share=" + format(percent(seller.getValue(), day.sell())) + "%");
        totals.shopOwners().entrySet().stream()
                .sorted(Map.Entry.<UUID, BigDecimal>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(Math.max(0, topN)).forEach(e -> lines.add("QuickShop owner UUID=" + e.getKey()
                        + " observed income=" + e.getValue() + " (after QuickShop tax, before company contribution)"));
        lines.add(previous.map(p -> "Previous24h SERVER_SELL=" + p.sell())
                .orElse("Previous24h baseline unavailable: requires 48h complete coverage"));
        for (Hour hour : history) lines.add("Observed UTC-hour " + hour.hour() + " SELL=" + hour.sell());
        if (Double.isFinite(concentrationPercent) && concentrationPercent > 0
                && largestPercent >= concentrationPercent && totals.sell().signum() > 0)
            alerts.add("SELL concentration observed: largest=" + format(largestPercent)
                    + "%; top-N=" + format(topPercent) + "%; /shop denominator only; coverage=" + rollingComplete);
        if (previous.isPresent() && Double.isFinite(spikeMultiplier) && spikeMultiplier > 1
                && previous.get().sell().signum() > 0
                && totals.sell().compareTo(previous.get().sell().multiply(BigDecimal.valueOf(spikeMultiplier))) >= 0)
            alerts.add("SELL spike observed: rolling24h=" + totals.sell() + " previous24h="
                    + previous.get().sell() + " multiplier=" + spikeMultiplier + "; descriptive, not proof");
        for (Coincidence coincidence : coincidences)
            alerts.add("indicio/para revisao: same UTC minute=" + coincidence.minute() + " exact SELL value="
                    + coincidence.value() + " distinct UUIDs=" + coincidence.players().size()
                    + "; temporal/value coincidence only, not identity evidence");
        lines.addAll(alerts);
        return new Analysis(totals, day, previous, rollingComplete, dayComplete, ranked,
                largestPercent, topPercent, reference, history, coincidences, lines, alerts);
    }

    private static boolean covered(Snapshot snapshot, Instant start) {
        return !snapshot.coverageSince().isAfter(start)
                && snapshot.lastLoss().map(loss -> loss.isBefore(start)).orElse(true);
    }

    private static boolean straddles(Instant minute, Instant cutoff) {
        return minute.isBefore(cutoff) && minute.plusSeconds(60).isAfter(cutoff);
    }

    private static double percent(BigDecimal part, BigDecimal total) {
        return total.signum() == 0 ? 0 : part.multiply(BigDecimal.valueOf(100))
                .divide(total, MathContext.DECIMAL64).doubleValue();
    }

    private static String format(double value) { return String.format(Locale.ROOT, "%.2f", value); }

    private static final class Accumulator {
        private BigDecimal sell = BigDecimal.ZERO, buy = BigDecimal.ZERO, quickShop = BigDecimal.ZERO;
        private final Map<UUID, BigDecimal> sellers = new HashMap<>();
        private final Map<UUID, BigDecimal> shopOwners = new HashMap<>();
        private final Map<String, BigDecimal> materials = new LinkedHashMap<>(Map.of(
                "CACTUS", BigDecimal.ZERO, "BAMBOO", BigDecimal.ZERO, "UNKNOWN", BigDecimal.ZERO));
        private void add(Key key, BigDecimal value) {
            switch (key.channel()) {
                case SERVER_SELL -> {
                    sell = sell.add(value);
                    sellers.merge(key.player(), value, BigDecimal::add);
                    materials.merge(key.material(), value, BigDecimal::add);
                }
                case SERVER_BUY -> buy = buy.add(value);
                case QUICKSHOP -> {
                    quickShop = quickShop.add(value);
                    shopOwners.merge(key.player(), value, BigDecimal::add);
                }
            }
        }
        private Totals freeze() { return new Totals(sell, buy, quickShop, sellers, materials, shopOwners); }
    }
}
