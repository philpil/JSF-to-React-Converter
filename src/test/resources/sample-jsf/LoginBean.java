package com.example.taskly;

import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Named;
import java.io.Serializable;
import java.time.LocalDate;

/** Sample login bean, used by login.xhtml. */
@Named
@RequestScoped
public class LoginBean implements Serializable {

    private String username;
    private String password;
    private String message;
    private LocalDate lastLoginDate;

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public LocalDate getLastLoginDate() { return lastLoginDate; }
    public void setLastLoginDate(LocalDate lastLoginDate) { this.lastLoginDate = lastLoginDate; }

    /** Button handler: wired from h:commandButton action="#{loginBean.login}". */
    public String login() {
        if ("admin".equals(username)) {
            return "dashboard?faces-redirect=true";
        }
        this.message = "Invalid login";
        return null;
    }
}
