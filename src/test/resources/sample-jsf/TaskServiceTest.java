package com.example.taskly;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Linked JUnit 5 test for TaskService.
 * The converter turns these into Vitest tests in src/api/TaskService.test.ts.
 */
public class TaskServiceTest {

    private final TaskService service = new TaskService();

    @Test
    public void testFindAllReturnsEmptyInitially() {
        assertEquals(0, service.findAll().size());
    }

    @Test
    public void testSaveAddsTask() {
        Task task = new Task();
        task.setTitle("Write report");
        Task saved = service.save(task);
        assertNotNull(saved);
        assertEquals(1, service.findAll().size());
    }

    @Test
    public void testDeleteRemovesTask() {
        Task task = new Task();
        task.setId(1L);
        service.save(task);
        service.delete(1L);
        assertTrue(service.findAll().isEmpty());
    }
}
