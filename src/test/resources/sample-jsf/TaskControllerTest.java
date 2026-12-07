package com.example.taskly;

import org.junit.jupiter.api.Test;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Linked JUnit 5 test for TaskController, with a Mockito-style mock of
 * TaskService. The converter notes the mock in the generated Vitest test
 * as a TODO: JSF2REACT (mocks are not auto-converted - the generated test
 * stubs fetch() instead; see CONVERSION-REPORT.md).
 */
public class TaskControllerTest {

    @Mock
    private TaskService taskService;

    @InjectMocks
    private TaskController controller;

    @Test
    public void testDeleteTaskCallsService() {
        Task task = new Task();
        task.setId(2L);
        task.setTitle("Old task");
        controller.deleteTask(task);
        assertEquals(0, controller.getTasks().size());
    }

    @Test
    public void testLoadTasksLoadsFromService() {
        controller.loadTasks();
        assertTrue(controller.getTasks().isEmpty());
    }
}
