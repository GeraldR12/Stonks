package me.geraldr12.monitoring;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

public final class EconomyMetrics {
    private EconomyMetrics() { }

    public record Point(Instant at, String account, double balance, double credited, double paid) { }

    public record Flow(boolean available, double incoming, double outgoing, double netPerDay,
                       double daysRemaining, double observedDays) {
        static Flow unavailable() {
            return new Flow(false, Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0);
        }
    }

    public record Liquidity(long id, String name, double cash, double redemptionExposure,
                            boolean pending, boolean unknown) {
        public boolean insufficient() {
            return !unknown && (pending || cash < redemptionExposure);
        }

        public double coverage() {
            return unknown ? Double.NaN : redemptionExposure == 0 ? 1 : cash / redemptionExposure;
        }
    }

    public static Flow flow(List<Point> points, long minimumSeconds) {
        if (points.size() < 2) return Flow.unavailable();
        Point first = points.getFirst();
        Point last = points.getLast();
        Point previous = null;
        for (Point point : points) {
            if (point.at() == null || point.account() == null || point.account().isBlank()
                    || !Double.isFinite(point.balance()) || point.balance() < 0
                    || !Double.isFinite(point.credited()) || point.credited() < 0
                    || !Double.isFinite(point.paid()) || point.paid() < 0
                    || !Objects.equals(first.account(), point.account())) return Flow.unavailable();
            if (previous != null && (!point.at().isAfter(previous.at())
                    || point.credited() < previous.credited() || point.paid() < previous.paid())) {
                return Flow.unavailable();
            }
            previous = point;
        }
        double seconds = Duration.between(first.at(), last.at()).toMillis() / 1000.0;
        if (seconds <= 0 || seconds < minimumSeconds) return Flow.unavailable();
        double days = seconds / 86400;
        double incoming = difference(last.credited(), first.credited());
        double outgoing = difference(last.paid(), first.paid());
        double daily = difference(incoming, outgoing) / days;
        double runway = daily < 0 ? last.balance() / -daily : Double.POSITIVE_INFINITY;
        if (!Double.isFinite(daily)) return Flow.unavailable();
        return new Flow(true, incoming, outgoing, daily, runway, days);
    }

    public static Liquidity liquidity(long id, String name, double cash, double price, int totalShares,
                                      int availableShares, boolean pending) {
        boolean unknown = !Double.isFinite(cash) || cash < 0 || !Double.isFinite(price) || price < 0
                || totalShares < 0 || availableShares < 0 || availableShares > totalShares;
        double exposure = unknown ? Double.NaN : price * ((long) totalShares - availableShares);
        return new Liquidity(id, name, cash, exposure, pending, unknown || !Double.isFinite(exposure));
    }

    private static double difference(double left, double right) {
        return BigDecimal.valueOf(left).subtract(BigDecimal.valueOf(right)).doubleValue();
    }
}
