package com.example.taskly;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Linked JUnit 5 test for DashboardBean's button handler.
 * The converter turns this into a Vitest test in src/pages/Dashboard.test.tsx.
 */
public class DashboardBeanTest {

    private final DashboardBean bean = new DashboardBean();

    @Test
    public void testSaveReturnsDashboardOutcome() {
        bean.setTitle("My task");
        assertEquals("dashboard?faces-redirect=true", bean.save());
    }

    @Test
    public void testShowDetailsOpensDialog() {
        bean.showDetails();
        assertTrue(bean.isShowDialog());
    }
}
