package com.example.taskly;

import jakarta.enterprise.context.ViewScoped;
import jakarta.faces.event.ActionEvent;
import jakarta.inject.Named;
import java.io.Serializable;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Sample JSF managed bean. The converter turns its fields into React
 * useState, its enum fields into TypeScript unions, and its action
 * methods into onClick handlers that call the generated API stubs.
 */
@Named
@ViewScoped
public class DashboardBean implements Serializable {

    private String title;
    private String description;
    private TaskStatus status = TaskStatus.TODO;
    private Priority priority = Priority.MEDIUM;
    private LocalDate dueDate;
    private boolean completed;
    private boolean showDialog;
    private String message;
    private List<String> items = new ArrayList<>();

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public TaskStatus getStatus() { return status; }
    public void setStatus(TaskStatus status) { this.status = status; }

    public Priority getPriority() { return priority; }
    public void setPriority(Priority priority) { this.priority = priority; }

    public LocalDate getDueDate() { return dueDate; }
    public void setDueDate(LocalDate dueDate) { this.dueDate = dueDate; }

    public boolean isCompleted() { return completed; }
    public void setCompleted(boolean completed) { this.completed = completed; }

    public boolean isShowDialog() { return showDialog; }
    public void setShowDialog(boolean showDialog) { this.showDialog = showDialog; }

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public List<String> getItems() { return items; }
    public void setItems(List<String> items) { this.items = items; }

    /** Button handler: wired from h:commandButton action="#{dashboardBean.save}". */
    public String save() {
        // persist the task, then navigate
        return "dashboard?faces-redirect=true";
    }

    /** Button handler: wired from actionListener="#{dashboardBean.onSave}". */
    public void onSave(ActionEvent event) {
        this.message = "Saved at " + LocalDate.now();
    }

    public void showDetails() {
        this.showDialog = true;
    }
}
