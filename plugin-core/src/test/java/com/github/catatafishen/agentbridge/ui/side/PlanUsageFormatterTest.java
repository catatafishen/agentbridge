package com.github.catatafishen.agentbridge.ui.side;

import com.github.catatafishen.agentbridge.model.PlanUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlanUsageFormatterTest {

    private static final ZoneId ZONE = ZoneOffset.UTC;
    /** A Monday. */
    private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
        "five_hour, 5-hour",
        "seven_day, Weekly",
        "seven_day_opus, Weekly (Opus)",
        "seven_day_sonnet, Weekly (Sonnet)",
        "overage, Overage",
        "thirty_day_extra, Thirty day extra",
    })
    void aWindowIsLabelledByItsNameOrItsIdInWords(String id, String label) {
        assertEquals(label, PlanUsageFormatter.label(id));
    }

    @Test
    void anIdOfOnlyUnderscoresStaysAsItIs() {
        assertEquals("__", PlanUsageFormatter.label("__"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        later today              | 2026-12-21T15:00:00Z | 15:00
        tomorrow                 | 2026-12-22T09:30:00Z | Tue 09:30
        six days ahead           | 2026-12-27T08:00:00Z | Sun 08:00
        a week ahead             | 2026-12-28T08:00:00Z | Dec 28 08:00
        yesterday                | 2026-12-20T23:00:00Z | Sun 23:00
        """)
    void aResetIsNamedByTimeWeekdayOrDate(String when, String resetsAt, String text) {
        assertEquals(text, PlanUsageFormatter.reset(Instant.parse(resetsAt), NOW, ZONE));
    }

    @Test
    void aWindowShowsItsShareAndItsReset() {
        PlanUsage.Window window = window(0.374, "2026-12-21T15:00:00Z", "allowed");
        assertEquals("37% · resets 15:00", PlanUsageFormatter.value(window, NOW, ZONE));
    }

    @Test
    void aWindowPastItsResetShowsOnlyTheResetBecauseItsShareIsOutOfDate() {
        PlanUsage.Window window = window(0.95, "2026-12-21T09:00:00Z", "rejected");
        assertEquals("reset 09:00", PlanUsageFormatter.value(window, NOW, ZONE));
        assertFalse(PlanUsageFormatter.isAlert(window, NOW));
    }

    @Test
    void aRejectedWindowWithoutAShareSaysTheLimitIsReached() {
        PlanUsage.Window window = window(null, "2026-12-21T15:00:00Z", "rejected");
        assertEquals("limit reached · resets 15:00", PlanUsageFormatter.value(window, NOW, ZONE));
    }

    @Test
    void aWindowWithNoFiguresIsUnknown() {
        assertEquals("unknown", PlanUsageFormatter.value(new PlanUsage.Window("x", null, null, null), NOW, ZONE));
    }

    @Test
    void aWindowWithoutAResetShowsItsShareAlone() {
        assertEquals("100%", PlanUsageFormatter.value(new PlanUsage.Window("x", 1.0, null, null), NOW, ZONE));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
        under the threshold     | 0.89 | allowed  | false
        at the threshold        | 0.90 | allowed  | true
        the limit is reached    | 0.10 | rejected | true
        no share                |      | allowed  | false
        """)
    void aNearlyFullOrRejectedWindowIsAnAlert(String what, Double utilization, String status, boolean alert) {
        PlanUsage.Window window = window(utilization, "2026-12-21T15:00:00Z", status);
        assertEquals(alert, PlanUsageFormatter.isAlert(window, NOW));
    }

    @Test
    void extraUsageShowsOnlyWhileItIsPaid() {
        assertEquals("in use", PlanUsageFormatter.overage(usage(true, null), NOW));
        assertNull(PlanUsageFormatter.overage(usage(false, null), NOW));
    }

    @Test
    void extraUsageHidesOnceEveryWindowHasReset() {
        assertNull(PlanUsageFormatter.overage(usage(true, "2026-12-21T09:00:00Z"), NOW));
    }

    @Test
    void extraUsageStaysWhileAWindowHasNotReset() {
        PlanUsage usage = new PlanUsage(List.of(window(0.5, "2026-12-21T09:00:00Z", null),
            window(1.0, "2026-12-24T09:00:00Z", null)), "allowed", true, "allowed", NOW);
        assertEquals("in use", PlanUsageFormatter.overage(usage, NOW));
    }

    @Test
    void theWindowListIsACopy() {
        List<PlanUsage.Window> windows = new ArrayList<>(List.of(window(0.1, null, null)));
        PlanUsage usage = new PlanUsage(windows, null, false, null, NOW);
        windows.clear();
        assertEquals(1, usage.windows().size());
    }

    private static PlanUsage usage(boolean usingOverage, String resetsAt) {
        return new PlanUsage(List.of(window(0.5, resetsAt, null)), "allowed", usingOverage, "allowed", NOW);
    }

    private static PlanUsage.Window window(Double utilization, String resetsAt, String status) {
        return new PlanUsage.Window("five_hour", utilization, resetsAt == null ? null : Instant.parse(resetsAt), status);
    }
}
