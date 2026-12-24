package io.github.reachymini;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

@Component
class ReachyDaemon {
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper mapper;
    private final URI api;

    ReachyDaemon(@Value("${reachy.base-url}") String baseUrl, ObjectMapper mapper) {
        this.mapper = mapper;
        this.api = URI.create(baseUrl.replaceAll("/+$", "") + "/api/");
    }

    JsonNode get(String path) throws IOException, InterruptedException {
        return request(path, HttpRequest.BodyPublishers.noBody(), "GET");
    }

    JsonNode post(String path, Object body) throws IOException, InterruptedException {
        return request(path, HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)), "POST");
    }

    private JsonNode request(String path, HttpRequest.BodyPublisher body, String method)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(api.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method(method, body).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("Daemon " + path + " returned HTTP " + response.statusCode()
                    + ": " + response.body());
        }
        return mapper.readTree(response.body());
    }

    JsonNode move(String path, Object body) throws IOException, InterruptedException {
        JsonNode task = post("move/" + path, body);
        String id = task.path("uuid").asText();
        if (id.isBlank()) {
            throw new IOException("Daemon did not return a move UUID");
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode running = get("move/running");
            if (!running.isArray()) {
                throw new IOException("Expected a list of running moves");
            }
            boolean active = false;
            for (JsonNode move : running) {
                if (id.equals(move.path("uuid").asText())) {
                    active = true;
                    break;
                }
            }
            if (!active) {
                return task;
            }
            Thread.sleep(100);
        }
        throw new IOException("Timed out waiting for move " + id);
    }

    JsonNode stopAll() throws IOException, InterruptedException {
        JsonNode running = get("move/running");
        for (JsonNode task : running) {
            post("move/stop", Map.of("uuid", task.get("uuid").asText()));
        }
        return running;
    }
}
