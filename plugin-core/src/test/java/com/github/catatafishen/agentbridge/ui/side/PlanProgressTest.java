package com.github.catatafishen.agentbridge.ui.side;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlanProgressTest {

    @Test
    void countsCheckedAndOpenTaskItems() {
        String plan = """
            # Plan
            - [x] Read the test
            * [X] Find the cause
              - [ ] Fix it
            - [ ] Run the tests
            """;
        assertEquals(new PlanProgress(2, 4), PlanProgress.of(plan));
    }

    @Test
    void ordinaryListItemsAndEmptyBoxesAreNotTasks() {
        assertEquals(new PlanProgress(0, 0), PlanProgress.of("- just a point\n- [ ]\n[x] no bullet\n"));
    }
}
