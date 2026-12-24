package io.github.reachymini;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
class RecordedMoves {
    private final ReachyDaemon daemon;
    private final ObjectMapper mapper;

    RecordedMoves(ReachyDaemon daemon, ObjectMapper mapper) {
        this.daemon = daemon;
        this.mapper = mapper;
    }

    private record Move(String library, String move_name) {}

    @McpTool(name = "list_recorded_moves", description = """
            List the Reachy Mini daemon's current recorded emotions and dances in one catalog.
            Use each entry's exact move_name with operate_robot's play_recorded_move operation.
            """, annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false))
    public CallToolResult listRecordedMoves(
            @McpToolParam(required = false, description = "Optional filter: emotions, dances or all (default)")
            String library) throws InterruptedException {
        try {
            List<Move> moves = catalog(library == null ? "all" : library);
            return new CallToolResult(mapper.writeValueAsString(moves), false);
        } catch (IOException e) {
            return new CallToolResult("Could not list recorded moves: " + e, true);
        }
    }

    JsonNode play(String library, String name) throws IOException, InterruptedException {
        List<Move> matches = catalog(library).stream()
                .filter(move -> move.move_name().equalsIgnoreCase(name)).toList();
        if (matches.isEmpty()) {
            throw new IllegalArgumentException("Unknown recorded move: " + name + ". Use list_recorded_moves.");
        }
        if (matches.size() > 1) {
            throw new IllegalArgumentException("Multiple recordings named " + name + ". Specify library.");
        }
        Move move = matches.getFirst();
        String segment = UriUtils.encodePathSegment(move.move_name(), StandardCharsets.UTF_8);
        JsonNode task = daemon.move("play/recorded-move-dataset/" + dataset(move.library()) + "/" + segment,
                Map.of());
        return mapper.valueToTree(Map.of("library", move.library(), "move_name", move.move_name(),
                "uuid", task.get("uuid")));
    }

    private List<Move> catalog(String library) throws IOException, InterruptedException {
        List<String> libraries = switch (library) {
            case "all" -> List.of("emotions", "dances");
            case "emotions", "dances" -> List.of(library);
            default -> throw new IllegalArgumentException("Expected library: all, emotions or dances");
        };
        List<Move> moves = new ArrayList<>();
        for (String source : libraries) {
            JsonNode names = daemon.get("move/recorded-move-datasets/list/" + dataset(source));
            if (!names.isArray()) {
                throw new IOException("Expected a list of recorded moves from " + source);
            }
            for (JsonNode entry : names) {
                String name = entry.asText();
                if (!entry.isTextual() || name.isBlank() || name.equals(".") || name.equals("..")
                        || name.contains("/") || name.contains("\\")) {
                    throw new IOException("Invalid recorded move name in " + source);
                }
                moves.add(new Move(source, name));
            }
        }
        moves.sort(Comparator.comparing(Move::move_name, String.CASE_INSENSITIVE_ORDER));
        return moves;
    }

    private String dataset(String library) {
        return "pollen-robotics/reachy-mini-" + library + "-library";
    }

}
