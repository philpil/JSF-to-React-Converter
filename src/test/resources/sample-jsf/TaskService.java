package com.example.taskly;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;

/**
 * REST-backed service layer.
 *
 * The backend is ALREADY a REST API and is NOT changed by the converter.
 * This class links to the real endpoints it uses, in three ways the
 * converter can read:
 *   1. JAX-RS annotations: @Path on the class, @GET/@POST/@PUT/@DELETE
 *      and @Path("/{id}") on the methods.
 *   2. URL string literals: BASE_URL = "http://localhost:8080/api/tasks",
 *      used as URI.create(BASE_URL) and URI.create(BASE_URL + "/" + id).
 *   3. HttpClient calls: HttpRequest.newBuilder().uri(...).GET() / .POST() / etc.
 *
 * The converter extracts those exact endpoints and generates
 * src/api/TaskService.ts with fetch() calls to them, using
 * VITE_API_BASE_URL as the base (see .env.example). Auth is carried
 * over where found: this class sends an Authorization header.
 */
@ApplicationScoped
@Path("/api/tasks")
@Produces(MediaType.APPLICATION_JSON)
public class TaskService {

    private static final String BASE_URL = "http://localhost:8080/api/tasks";
    private final HttpClient http = HttpClient.newHttpClient();
    private String authToken = "";

    private HttpRequest.Builder authed(String url) {
        // Auth header found in this service class - the generated React API
        // carries it over (see src/api/http.ts, authHeaders()).
        return HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + authToken)
                .header("Content-Type", "application/json");
    }

    /** GET /api/tasks */
    @GET
    public List<Task> findAll() throws Exception {
        HttpResponse<String> response = http.send(
                authed(BASE_URL).GET().build(), HttpResponse.BodyHandlers.ofString());
        return List.of();
    }

    /** GET /api/tasks/{id} */
    @GET
    @Path("/{id}")
    public Task findById(@PathParam("id") Long id) throws Exception {
        HttpResponse<String> response = http.send(
                authed(BASE_URL + "/" + id).GET().build(), HttpResponse.BodyHandlers.ofString());
        return null;
    }

    /** POST /api/tasks */
    @POST
    public Task save(Task task) throws Exception {
        HttpResponse<String> response = http.send(
                authed(BASE_URL).POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        return task;
    }

    /** PUT /api/tasks/{id} */
    @PUT
    @Path("/{id}")
    public Task update(@PathParam("id") Long id, Task task) throws Exception {
        HttpResponse<String> response = http.send(
                authed(BASE_URL + "/" + id).PUT(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        return task;
    }

    /** DELETE /api/tasks/{id} */
    @DELETE
    @Path("/{id}")
    public void delete(@PathParam("id") Long id) throws Exception {
        http.send(authed(BASE_URL + "/" + id).DELETE().build(), HttpResponse.BodyHandlers.ofString());
    }
}
