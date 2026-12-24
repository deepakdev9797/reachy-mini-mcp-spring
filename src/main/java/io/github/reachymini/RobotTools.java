package io.github.reachymini;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Content;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
class RobotTools {
    private final ReachyDaemon daemon;
    private final ReachyCamera camera;

    RobotTools(ReachyDaemon daemon, ReachyCamera camera) {
        this.daemon = daemon;
        this.camera = camera;
    }

    record Command(@JsonProperty(value = "tool_name", required = true) String toolName,
                   @JsonProperty(required = false) Map<String, Object> parameters) {}

    @McpTool(name = "operate_robot", description = """
            Control a Reachy Mini robot or simulator. Supply tool_name with optional parameters,
            or commands for an ordered sequence. State operations: get_robot_state, get_head_state,
            get_antennas_state, get_health_status, get_power_state, get_camera_state.
            get_camera_image captures one JPEG frame.
            Movement: move_head (x, y, z in millimeters, roll, pitch, yaw in degrees),
            move_antennas (left, right in degrees), reset_head, reset_antennas,
            look_at_direction (direction: up, down, left, right, forward),
            tilt_head (direction: left or right, angle in degrees), nod_head and shake_head
            (angle in degrees). Movement duration is in seconds.
            perform_gesture (gesture: greeting, yes, no, thinking, celebration).
            express_emotion (emotion: happy, sad, curious, surprised, confused, neutral).
            Other operations: turn_on_robot, turn_off_robot, stop_all_movements.
            """)
    public CallToolResult operateRobot(
            @McpToolParam(required = false, description = "Single operation name") String tool_name,
            @McpToolParam(required = false, description = "Arguments for the operation") Map<String, Object> parameters,
            @McpToolParam(required = false, description = "Ordered objects with tool_name and optional parameters")
            List<Command> commands) throws InterruptedException {
        try {
            return operate(tool_name, parameters, commands);
        } catch (IOException e) {
            return new CallToolResult(e.getMessage() == null ? "Reachy Mini connection failed" : e.getMessage(), true);
        }
    }

    private CallToolResult operate(String toolName, Map<String, Object> parameters, List<Command> commands)
            throws IOException, InterruptedException {
        if (commands == null && toolName != null) {
            return new CallToolResult(List.of(execute(new Command(toolName, parameters))), false);
        }
        if (commands == null || commands.isEmpty() || toolName != null || parameters != null) {
            throw new IllegalArgumentException("Provide tool_name or a non-empty commands list");
        }
        List<Content> results = new ArrayList<>();
        for (Command command : commands) {
            results.add(execute(command));
        }
        // Keep the JSON array response for existing clients when every result is text.
        if (results.stream().allMatch(TextContent.class::isInstance)) {
            String json = String.join(",", results.stream().map(TextContent.class::cast)
                    .map(TextContent::text).toList());
            return new CallToolResult("[" + json + "]", false);
        }
        return new CallToolResult(results, false);
    }

    private Content execute(Command command) throws IOException, InterruptedException {
        if (command == null || command.toolName() == null) {
            throw new IllegalArgumentException("Each command needs a tool_name");
        }
        var args = command.parameters() == null ? Map.<String, Object>of() : command.parameters();
        String name = command.toolName();
        Set<String> allowed = switch (name) {
            case "move_head" -> Set.of("x", "y", "z", "roll", "pitch", "yaw", "duration", "mm");
            case "move_antennas" -> Set.of("left", "right", "duration");
            case "look_at_direction" -> Set.of("direction", "duration");
            case "tilt_head" -> Set.of("direction", "angle", "duration");
            case "perform_gesture" -> Set.of("gesture");
            case "express_emotion" -> Set.of("emotion");
            case "nod_head", "shake_head" -> Set.of("angle", "duration");
            case "reset_head", "reset_antennas" -> Set.of("duration");
            default -> Set.of();
        };
        if (!allowed.containsAll(args.keySet())) {
            throw new IllegalArgumentException("Supported parameters for " + name + ": " + allowed);
        }
        if (name.equals("get_camera_image")) {
            return camera.capture();
        }
        JsonNode result = switch (name) {
            case "perform_gesture" -> gesture(choice(args, "gesture"));
            case "express_emotion" -> emotion(choice(args, "emotion"));
            case "move_head", "move_antennas", "reset_head", "reset_antennas", "look_at_direction",
                 "tilt_head", "nod_head", "shake_head" -> move(name, args);
            case "get_robot_state" -> daemon.get("state/full");
            case "get_head_state" -> daemon.get("state/present_head_pose");
            case "get_antennas_state" -> daemon.get("state/present_antenna_joint_positions");
            case "get_health_status" -> daemon.get("daemon/status");
            case "get_power_state" -> daemon.get("motors/status");
            case "get_camera_state" -> daemon.get("camera/specs");
            case "turn_on_robot" -> daemon.move("play/wake_up", Map.of());
            case "turn_off_robot" -> daemon.move("play/goto_sleep", Map.of());
            case "stop_all_movements" -> daemon.stopAll();
            default -> throw new IllegalArgumentException("Unknown operation: " + name);
        };
        return new TextContent(result.toString());
    }

    private String choice(Map<String, Object> args, String key) {
        if (args.get(key) instanceof String value && !value.isBlank()) {
            return value.strip().toLowerCase(Locale.ROOT);
        }
        throw new IllegalArgumentException("Expected a " + key + " name");
    }

    private JsonNode gesture(String gesture) throws IOException, InterruptedException {
        return switch (gesture) {
            case "greeting" -> {
                head(Map.of("pitch", 10), 0.8);
                head(Map.of(), 0.8);
                antennas(30, 30, 0.5);
                yield antennas(0, 0, 2);
            }
            case "yes" -> {
                head(Map.of("pitch", 20), 0.8);
                yield head(Map.of(), 0.8);
            }
            case "no" -> {
                head(Map.of("yaw", -25), 0.7);
                head(Map.of("yaw", 25), 0.7);
                yield head(Map.of(), 0.7);
            }
            case "thinking" -> expression(Map.of("roll", 15, "pitch", 5), 20, -10, 1.5);
            case "celebration" -> {
                for (int i = 0; i < 2; i++) {
                    antennas(40, 40, 0.4);
                    antennas(-20, -20, 0.4);
                }
                yield antennas(0, 0, 2);
            }
            default -> throw new IllegalArgumentException("Unknown gesture: " + gesture);
        };
    }

    private JsonNode emotion(String emotion) throws IOException, InterruptedException {
        return switch (emotion) {
            case "happy" -> expression(Map.of("z", 5, "pitch", -5), 30, 30, 1.5);
            case "sad" -> expression(Map.of("z", -5, "pitch", 10), -20, -20, 2);
            case "curious" -> expression(Map.of("roll", 20), 15, -15, 1.5);
            case "surprised" -> expression(Map.of("z", 10, "pitch", -15), 45, 45, 0.8);
            case "confused" -> expression(Map.of("roll", 15), 25, -25, 1.5);
            case "neutral" -> expression(Map.of(), 0, 0, 2);
            default -> throw new IllegalArgumentException("Unknown emotion: " + emotion);
        };
    }

    private JsonNode expression(Map<String, Object> pose, double left, double right, double duration)
            throws IOException, InterruptedException {
        return daemon.move("goto", Map.of("head_pose", headPose(pose),
                "antennas", antennaAngles(left, right), "duration", duration));
    }

    private JsonNode antennas(double left, double right, double duration) throws IOException, InterruptedException {
        return daemon.move("goto", Map.of("antennas", antennaAngles(left, right), "duration", duration));
    }

    private List<Double> antennaAngles(double left, double right) {
        return List.of(Math.toRadians(left), Math.toRadians(right));
    }

    private JsonNode move(String name, Map<String, Object> args) throws IOException, InterruptedException {
        double duration = number(args, "duration", name.equals("tilt_head") ? 2 : 1, 30);
        if (duration < 0.1) {
            throw new IllegalArgumentException("Duration must be between 0.1 and 30 seconds");
        }
        return switch (name) {
            case "move_antennas", "reset_antennas" -> antennas(
                    number(args, "left", 0, 90), number(args, "right", 0, 90), duration);
            case "tilt_head" -> {
                double angle = number(args, "angle", 15, 30);
                String direction = args.containsKey("direction") ? choice(args, "direction") : "left";
                double roll = switch (direction) {
                    case "left" -> angle;
                    case "right" -> -angle;
                    default -> throw new IllegalArgumentException("Expected left or right");
                };
                yield head(Map.of("roll", roll), duration);
            }
            case "look_at_direction" -> {
                String direction = choice(args, "direction");
                Map<String, Object> pose = switch (direction) {
                    case "up" -> Map.of("pitch", -15);
                    case "down" -> Map.of("pitch", 15);
                    case "left" -> Map.of("yaw", 20);
                    case "right" -> Map.of("yaw", -20);
                    case "forward" -> Map.of();
                    default -> throw new IllegalArgumentException("Expected up, down, left, right or forward");
                };
                yield head(pose, duration);
            }
            case "nod_head", "shake_head" -> {
                String axis = name.equals("nod_head") ? "pitch" : "yaw";
                double angle = number(args, "angle", 15, 30);
                head(Map.of(axis, angle), duration / 3);
                head(Map.of(axis, -angle), duration / 3);
                yield head(Map.of(), duration / 3);
            }
            default -> head(args, duration);
        };
    }

    private JsonNode head(Map<String, Object> args, double duration) throws IOException, InterruptedException {
        return daemon.move("goto", Map.of("head_pose", headPose(args), "duration", duration));
    }

    private Map<String, Double> headPose(Map<String, Object> args) {
        if (!(args.getOrDefault("mm", true) instanceof Boolean mm)) {
            throw new IllegalArgumentException("mm must be a boolean");
        }
        double scale = mm ? 0.001 : 1;
        double limit = mm ? 20 : 0.02;
        return Map.of(
                "x", number(args, "x", 0, limit) * scale,
                "y", number(args, "y", 0, limit) * scale,
                "z", number(args, "z", 0, limit) * scale,
                "roll", Math.toRadians(number(args, "roll", 0, 30)),
                "pitch", Math.toRadians(number(args, "pitch", 0, 30)),
                "yaw", Math.toRadians(number(args, "yaw", 0, 45)));
    }

    private double number(Map<String, Object> args, String key, double fallback, double limit) {
        if (args.getOrDefault(key, fallback) instanceof Number value
                && Math.abs(value.doubleValue()) <= limit) {
            return value.doubleValue();
        }
        throw new IllegalArgumentException(key + " must be a number between -" + limit + " and " + limit);
    }
}
