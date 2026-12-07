package com.example.taskly;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.io.Serializable;
import java.util.List;

/**
 * Controller layer. It injects TaskService - the converter must detect
 * that @Inject field, NOT turn the service into React state, and list
 * the TaskController -&gt; TaskService mapping in CONVERSION-REPORT.md.
 * Its action methods become React onClick handlers calling the API stubs.
 */
@Named
@RequestScoped
public class TaskController implements Serializable {

    @Inject
    private TaskService taskService;

    private List<Task> tasks;

    public List<Task> getTasks() {
        if (tasks == null) {
            tasks = taskService.findAll();
        }
        return tasks;
    }

    public void setTasks(List<Task> tasks) { this.tasks = tasks; }

    public TaskService getTaskService() { return taskService; }

    /** Button handler: wired from h:commandButton action="#{taskController.deleteTask(task)}". */
    public void deleteTask(Task task) {
        taskService.delete(task.getId());
        tasks = taskService.findAll();
    }

    public void loadTasks() {
        tasks = taskService.findAll();
    }

    public void saveTask(Task task) {
        taskService.save(task);
        tasks = taskService.findAll();
    }

    /** Button handler: delegates to TaskService.update() -> PUT /api/tasks/{id}. */
    public void updateTask(Task task) {
        taskService.update(task.getId(), task);
        tasks = taskService.findAll();
    }
}
