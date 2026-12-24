package io.github.reachymini;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema.ImageContent;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Component
class ReachyCamera {
    private static final int MAX_JPEG_BYTES = 8 * 1024 * 1024;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper mapper;
    private final URI signaling;

    ReachyCamera(@Value("${reachy.base-url}") URI baseUrl,
                 @Value("${reachy.camera-port}") int port, ObjectMapper mapper) {
        this.mapper = mapper;
        this.signaling = URI.create("ws://" + baseUrl.getHost() + ":" + port);
    }

    ImageContent capture() throws IOException, InterruptedException {
        String peerId = findProducer();
        // The daemon owns the camera. Subscribe to its video pad and end the pipeline after one JPEG.
        Process pipeline = new ProcessBuilder("gst-launch-1.0", "-q", "webrtcsrc",
                "signaller::uri=" + signaling, "signaller::producer-peer-id=" + peerId,
                "stun-server=NULL", "!", "video/x-raw", "!", "videoconvert", "!",
                "jpegenc", "snapshot=true", "!", "fdsink", "fd=1")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            // Drain stdout while the encoder runs so large frames cannot fill the pipe.
            var frame = new FutureTask<>(() -> {
                try (var stream = pipeline.getInputStream()) {
                    return stream.readNBytes(MAX_JPEG_BYTES + 1);
                }
            });
            Thread.startVirtualThread(frame);
            byte[] jpeg = frame.get(15, TimeUnit.SECONDS);
            if (jpeg.length > MAX_JPEG_BYTES) {
                throw new IOException("Camera image exceeds 8 MiB");
            }
            if (!pipeline.waitFor(1, TimeUnit.SECONDS) || pipeline.exitValue() != 0
                    || jpeg.length < 4 || jpeg[0] != (byte) 0xff || jpeg[1] != (byte) 0xd8
                    || jpeg[jpeg.length - 2] != (byte) 0xff || jpeg[jpeg.length - 1] != (byte) 0xd9) {
                throw new IOException("GStreamer did not return a complete camera JPEG");
            }
            return new ImageContent(null, Base64.getEncoder().encodeToString(jpeg), "image/jpeg");
        } catch (TimeoutException e) {
            throw new IOException("Timed out waiting for a Reachy Mini video frame", e);
        } catch (ExecutionException e) {
            throw new IOException("Could not read the camera frame", e.getCause());
        } finally {
            pipeline.destroyForcibly();
        }
    }

    private String findProducer() throws IOException, InterruptedException {
        var listener = new ProducerList();
        WebSocket socket = null;
        try {
            socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3))
                    .buildAsync(signaling, listener).get();
            return listener.peerId.get(3, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("Could not find the Reachy Mini camera at " + signaling
                    + ". Check that daemon media is enabled and the signaling port is reachable.", e);
        } finally {
            if (socket != null) {
                socket.abort();
            }
        }
    }

    private class ProducerList implements WebSocket.Listener {
        private final CompletableFuture<String> peerId = new CompletableFuture<>();
        private final StringBuilder message = new StringBuilder();

        @Override
        public void onOpen(WebSocket socket) {
            socket.sendText("{\"type\":\"list\"}", true);
            socket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            message.append(data);
            if (last) {
                try {
                    JsonNode response = mapper.readTree(message.toString());
                    if ("list".equals(response.path("type").asText())) {
                        for (JsonNode producer : response.path("producers")) {
                            String id = producer.path("id").asText();
                            if ("reachymini".equals(producer.path("meta").path("name").asText())
                                    && !id.isBlank()) {
                                peerId.complete(id);
                                return null;
                            }
                        }
                        peerId.completeExceptionally(new IOException("No reachymini video producer"));
                    }
                } catch (IOException e) {
                    peerId.completeExceptionally(e);
                }
                message.setLength(0);
            }
            socket.request(1);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            peerId.completeExceptionally(error);
        }
    }
}
