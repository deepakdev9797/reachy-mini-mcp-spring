# Reachy Mini MCP for Spring AI

A Java 21 MCP server for a Reachy Mini or its simulator. It uses Spring Boot 3.5 and Spring AI 1.1.8 to expose `operate_robot` and `list_recorded_moves` over stdio or Streamable HTTP. Inspired by [agentculture/reachy-mini-mcp](https://github.com/agentculture/reachy-mini-mcp).

## Run

Install JDK 21 and Maven 3.9+, then build the executable JAR.

```sh
mvn package
```

Start the [Reachy Mini daemon](https://github.com/pollen-robotics/reachy_mini) for your robot or simulator. Verify the connection with `curl http://localhost:8000/api/state/full`.

## Local Ollama chat

Start the Streamable HTTP server in one terminal.

```sh
java -jar target/reachy-mini-mcp.jar --spring.profiles.active=http
```

The server listens at `http://127.0.0.1:8080/mcp`. With Ollama running locally on port 11434 and [uv](https://docs.astral.sh/uv/) installed, start the chat in a second terminal.

```sh
uv run ollama-chat.py
```

The chat defaults to `gemma4:e4b`. Set `OLLAMA_MODEL` to another installed model with tool support. Try “Use get_robot_state to report the current motor mode.” Type `/exit` to quit.

## Stdio clients

Add this entry to your MCP client configuration. Replace the JAR path with the absolute path to your build. The client starts the server and communicates over stdin and stdout.

```json
{
  "mcpServers": {
    "reachy-mini": {
      "command": "java",
      "args": ["-jar", "/absolute/path/to/target/reachy-mini-mcp.jar"],
      "env": {
        "REACHY_BASE_URL": "http://localhost:8000"
      }
    }
  }
}
```

For a wireless robot, set `REACHY_BASE_URL` to the daemon address, for example `http://reachy-mini.local:8000`. The server appends `/api` to the URL.

## Recorded gestures, emotions and dances

Call the read-only `list_recorded_moves` tool with `{}` to see one catalog of recordings from the daemon. Pass `{"library":"emotions"}` or `{"library":"dances"}` to filter it. Each entry includes `move_name` and `library`.

In Ollama chat, try “List the available dances” and then “Play the recorded dance `simple_nod`.” All playback goes through `operate_robot`. Use the exact name from the catalog. The library is optional unless a name appears in both libraries.

For clients migrating from `perform_gesture` or `express_emotion`, use `play_recorded_move` with a recording you choose from the catalog. For example, the emotions library offers `welcoming1`, `yes1`, `no1`, `thoughtful1` and `success1`. If a name is missing, the server reports an error.

```json
{"tool_name": "play_recorded_move", "parameters": {"move_name": "simple_nod"}}
```

The daemon determines which files are available and whether it can play their audio. The current [emotion library](https://huggingface.co/datasets/pollen-robotics/reachy-mini-emotions-library) requires Reachy Mini 1.8.4 or later for its Ogg audio.

## Call operate_robot

Read the current pose, antenna positions, body yaw and motor mode.

```json
{"tool_name": "get_robot_state"}
```

Look left and return to neutral.

```json
{
  "commands": [
    {"tool_name": "look_at_direction", "parameters": {"direction": "left", "duration": 1}},
    {"tool_name": "reset_head"}
  ]
}
```

Commands run in order. For each movement, the server polls the daemon until the move UUID leaves the running list. The daemon can remove a failed or cancelled move from that list too. A request error stops the sequence.

Greet someone, show curiosity, then capture the camera view.

```json
{
  "commands": [
    {"tool_name": "play_recorded_move", "parameters": {"move_name": "welcoming1", "library": "emotions"}},
    {"tool_name": "play_recorded_move", "parameters": {"move_name": "curious1", "library": "emotions"}},
    {"tool_name": "get_camera_image"}
  ]
}
```

| Operation | Parameters |
| --- | --- |
| `get_robot_state`, `get_head_state`, `get_antennas_state` | None. State uses meters and radians. |
| `get_health_status`, `get_power_state`, `get_camera_state` | None. Returns daemon status, motor mode or camera specifications. |
| `get_camera_image` | None. Captures one JPEG frame as MCP image content. |
| `move_head` | Absolute `x`, `y`, `z` in millimeters (±20) or meters with `mm: false`. `roll`, `pitch` (±30°) and `yaw` (±45°) in degrees. |
| `move_antennas` | `left`, `right` in degrees (±90°). |
| `look_at_direction` | `direction` is `up`, `down`, `left`, `right` or `forward`. |
| `tilt_head` | `direction` is `left` (default) or `right`. `angle` defaults to 15° and `duration` to 2 seconds. |
| `play_recorded_move` | `move_name` from the catalog, optional `library` of `emotions` or `dances`. |
| `nod_head`, `shake_head` | `angle` in degrees (±30°, default 15°). |
| `reset_head`, `reset_antennas` | Return to neutral. |
| `turn_on_robot`, `turn_off_robot` | Run the daemon's wake-up or sleep motion. |
| `stop_all_movements` | Request cancellation of each currently running move. |

Direct movement commands accept `duration` in seconds (0.1–30, default 1 unless specified above). Recordings follow their original timing. Omitted pose and antenna coordinates default to zero. The server converts movement inputs to meters and radians for the [Reachy Mini REST API](https://huggingface.co/docs/reachy_mini/v1.6.3/API/rest-api).

## Camera capture

Start the daemon with media enabled. The machine running the MCP server needs GStreamer with `gst-launch-1.0`, the Rust WebRTC plugin and JPEG encoding. Check the required elements with `gst-inspect-1.0 webrtcsrc` and `gst-inspect-1.0 jpegenc`.

The server connects to the daemon's `reachymini` WebRTC producer on the host in `REACHY_BASE_URL`. The signaling port defaults to 8443. Set `REACHY_CAMERA_PORT` in the MCP client environment to change it. Each call captures a single frame in memory and returns an `image/jpeg` content block. Sequences containing images return one content block per command in order. Text-only sequences return a JSON array.

The original movement controls were adapted from [agentculture/reachy-mini-mcp](https://github.com/agentculture/reachy-mini-mcp) under the [MIT license](https://github.com/agentculture/reachy-mini-mcp/blob/main/LICENSE).
