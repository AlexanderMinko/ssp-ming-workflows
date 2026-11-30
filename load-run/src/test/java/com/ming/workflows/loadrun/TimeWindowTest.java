package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class TimeWindowTest {

    @Test
    void padsToWholeMinutes() {
        TimeWindow padded = window("2026-11-23T22:50:17Z", "2026-11-23T22:53:02Z").padded();

        assertEquals("2026-11-23T22:50:00Z", TimeWindow.format(padded.start()));
        assertEquals("2026-11-23T22:54:00Z", TimeWindow.format(padded.end()));
        assertEquals(240, padded.seconds());
    }

    @Test
    void atLeastOneMinute() {
        TimeWindow padded = window("2026-11-23T22:50:00Z", "2026-11-23T22:50:00Z").padded();

        assertEquals(window("2026-11-23T22:50:00Z", "2026-11-23T22:51:00Z"), padded);
    }

    @Test
    void exactMinutesStay() {
        TimeWindow exact = window("2026-11-23T22:50:00Z", "2026-11-23T22:52:00Z");

        assertEquals(exact, exact.padded());
    }

    private static TimeWindow window(String start, String end) {
        return new TimeWindow(TimeWindow.parseUtc(start), TimeWindow.parseUtc(end));
    }
}
