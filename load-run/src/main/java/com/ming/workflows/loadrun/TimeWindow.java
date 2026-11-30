package com.ming.workflows.loadrun;

import com.ming.workflows.common.StepFailure;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/** A run's time window in UTC, with the same padding rule as {@code collect.sh}. */
public record TimeWindow(Instant start, Instant end) {

    private static final long MINUTE_SECONDS = 60;

    /** Start down and end up to whole minutes, at least 60 s long. */
    public TimeWindow padded() {
        long from = Math.floorDiv(start.getEpochSecond(), MINUTE_SECONDS) * MINUTE_SECONDS;
        long to = -Math.floorDiv(-end.getEpochSecond(), MINUTE_SECONDS) * MINUTE_SECONDS;
        if (to - from < MINUTE_SECONDS) {
            to = from + MINUTE_SECONDS;
        }
        return new TimeWindow(Instant.ofEpochSecond(from), Instant.ofEpochSecond(to));
    }

    public long seconds() {
        return end.getEpochSecond() - start.getEpochSecond();
    }

    /** Parses {@code 2026-11-23T22:50:00Z}. */
    public static Instant parseUtc(String text) {
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException exception) {
            throw new StepFailure("'" + text + "' is not a UTC time like 2026-11-23T22:50:00Z", exception);
        }
    }

    /** UTC, seconds precision, a Z suffix: {@code 2026-11-23T22:50:00Z}. */
    public static String format(Instant instant) {
        return instant.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
