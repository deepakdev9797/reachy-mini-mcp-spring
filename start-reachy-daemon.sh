#!/bin/bash
# Run with sudo from the desktop session that owns the audio devices.
set -euo pipefail
umask 077

if [[ ${1:-} == --help ]]; then
    echo "Usage: sudo $0 [--serialport /dev/ttyACM0]"
    echo "Optional environment: REACHY_VENV, REACHY_AUDIO_USER"
    echo "Runs the USB daemon on 127.0.0.1:8000. Ctrl+C stops it."
    exit 0
fi
if (( EUID != 0 )); then
    echo "Run with sudo: sudo $0" >&2
    exit 1
fi

script_dir=$(dirname "$(realpath "$0")")
venv=${REACHY_VENV:-"$script_dir/../reachy-daemon/reachy_mini_env"}
if [[ ! -x $venv/bin/python ]]; then
    echo "Missing $venv/bin/python. Set REACHY_VENV to the Reachy Mini environment." >&2
    exit 1
fi
export VIRTUAL_ENV=$(realpath "$venv")
export PATH="$VIRTUAL_ENV/bin:/usr/local/bin:/usr/bin:/bin"
python="$VIRTUAL_ENV/bin/python"
export HOME=/root
cd /root
unset PYTHONHOME PYTHONPATH

# sudo drops the GStreamer path configured in the desktop shell.
for plugin_dir in /opt/gst-plugins-rs/lib/*-linux-gnu/gstreamer-1.0; do
    if [[ -f $plugin_dir/libgstrswebrtc.so ]]; then
        export GST_PLUGIN_PATH_1_0="$plugin_dir${GST_PLUGIN_PATH_1_0:+:$GST_PLUGIN_PATH_1_0}"
        echo "GStreamer WebRTC plugins: $plugin_dir"
        break
    fi
done

# Keep root's home and caches. Connect to the desktop user's PulseAudio
# socket (also provided by PipeWire) without changing device permissions.
audio_user=${REACHY_AUDIO_USER:-${SUDO_USER:-root}}
IFS=: read -r _ _ uid _ _ user_home _ < <(getent passwd "$audio_user") || {
    echo "Unknown audio user: $audio_user" >&2
    exit 1
}
runtime="/run/user/$uid"
if [[ -S $runtime/pulse/native ]]; then
    export PULSE_SERVER="unix:$runtime/pulse/native"
    if [[ -f $user_home/.config/pulse/cookie ]]; then
        export PULSE_COOKIE="$user_home/.config/pulse/cookie"
    fi
    echo "Audio session: $audio_user ($PULSE_SERVER)"
elif [[ ! -f /root/.asoundrc ]]; then
    echo "Warning: no PulseAudio socket for $audio_user. Check REACHY_AUDIO_USER." >&2
fi

"$python" -I - <<'PY'
import glob
import os
import socket
from reachy_mini.media.audio_utils import has_reachymini_asoundrc
from reachy_mini.media.device_detection import get_audio_device
from reachy_mini.media.webrtc_client_gstreamer import Gst

for label, patterns in {
    "Serial": ["/dev/ttyACM*", "/dev/ttyUSB*"],
    "Camera": ["/dev/video*"],
    "Audio": ["/dev/snd/pcm*"],
}.items():
    devices = [path for pattern in patterns for path in glob.glob(pattern)]
    accessible = [path for path in devices if os.access(path, os.R_OK | os.W_OK)]
    print(f"{label} devices: {', '.join(accessible) or 'none visible with read/write access'}")

for port in (8000, 8443):
    with socket.socket() as listener:
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            listener.bind(("127.0.0.1", port))
        except OSError as error:
            raise SystemExit(f"Port {port} unavailable: {error}")

Gst.init([])
audio = "alsa" if has_reachymini_asoundrc() else "pulse"
plugins = ("v4l2src", "webrtcsink", "webrtcsrc", "nicesrc", "opusenc", "playbin", "wavparse",
           audio + "src", audio + "sink")
missing = [name for name in plugins if not Gst.ElementFactory.find(name)]
if missing:
    raise SystemExit("Missing GStreamer elements: " + ", ".join(missing))
print(f"GStreamer elements available ({audio} audio).")
if audio == "pulse":
    for role, label in (("Source", "microphone"), ("Sink", "speaker")):
        device = get_audio_device(role)
        print(f"Reachy Mini {label}: {device or 'not detected, daemon will try the default device'}")
PY

# The daemon runs in the foreground. The bounded probe closes its own
# WebRTC connection after checking both streams and never saves samples.
timeout --kill-after=3s 65s "$python" -I -u - "$$" <<'PY' &
import json
import os
import sys
import time
from urllib.request import ProxyHandler, Request, build_opener

api = build_opener(ProxyHandler({}))

def request(path, payload=None):
    url = "http://127.0.0.1:8000/api/" + path
    data = json.dumps(payload).encode() if payload is not None else None
    with api.open(Request(url, data, {"Content-Type": "application/json"}), timeout=5) as response:
        return json.load(response)

def test_speaker():
    from pathlib import Path
    from reachy_mini.utils.constants import ASSETS_ROOT_PATH

    sound = Path(ASSETS_ROOT_PATH) / "count.wav"
    print("[TEST] Speaker: listen for a short sound from Reachy Mini.")
    try:
        if not sound.is_file():
            raise FileNotFoundError(sound)
        result = request("media/play_sound", {"file": str(sound)})
        if result.get("status") != "ok":
            raise ValueError(result)
        print("[OK] Daemon accepted speaker playback. Confirm you heard the sound.")
    except (OSError, ValueError) as error:
        print(f"[FAIL] Speaker playback request: {error}", file=sys.stderr)

def check():
    deadline = time.monotonic() + 40
    issue = "waiting for API"
    while time.monotonic() < deadline:
        os.kill(int(sys.argv[1]), 0)
        try:
            status = request("daemon/status")
            backend = status.get("backend_status") or {}
            state = status["state"]
            if state == "error" or backend.get("error"):
                raise SystemExit(f"Daemon error: {status.get('error') or backend.get('error')}")
            # SDK 1.7.1 leaves backend_status.ready false. The state route
            # checks the backend's actual readiness event before responding.
            if state == "running":
                request("state/full")
                if request("media/status")["available"]:
                    break
                issue = "media unavailable"
            else:
                issue = f"daemon state: {state}"
        except (OSError, ValueError) as error:
            issue = str(error)
        time.sleep(1)
    else:
        raise SystemExit(f"Startup check timed out: {issue}")

    print(f"[OK] API and robot backend running ({status['robot_name']})")
    print(f"[OK] Media available, camera: {status.get('camera_specs_name') or 'unknown'}")
    test_speaker()
    check_streams(status)

def check_streams(status):
    from reachy_mini.media.camera_constants import get_camera_specs_by_name
    from reachy_mini.media.webrtc_client_gstreamer import GstWebRTCClient
    from reachy_mini.media.webrtc_utils import find_producer_peer_id_by_name
    from websockets.exceptions import WebSocketException

    # The media server can report available before its producer registers.
    deadline = time.monotonic() + 10
    while True:
        try:
            peer = find_producer_peer_id_by_name("127.0.0.1", 8443, "reachymini")
            break
        except (KeyError, OSError, WebSocketException):
            if time.monotonic() >= deadline:
                raise
            time.sleep(0.5)
    print("[OK] WebRTC producer registered")
    media = GstWebRTCClient(peer_id=peer, signaling_host="127.0.0.1",
                            camera_specs=get_camera_specs_by_name(status.get("camera_specs_name", "")))
    try:
        media.open()
        video = audio = False
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline and not (video and audio):
            if not video:
                frame = media.read()
                if frame is not None and frame.size:
                    video = True
                    print(f"[OK] Video frame received ({frame.shape[1]}x{frame.shape[0]})")
            if not audio:
                samples = media.get_audio_sample()
                if samples is not None and samples.size:
                    audio = True
                    print("[OK] Microphone samples received")
        if not video:
            print("[FAIL] No video frames received", file=sys.stderr)
        if not audio:
            print("[FAIL] No microphone samples received", file=sys.stderr)
    finally:
        media.close()

try:
    check()
except ProcessLookupError:
    pass
except Exception as error:
    raise SystemExit(f"Startup check failed: {error}")
PY

# Use the interpreter directly so a relocated venv's stale shebang is harmless.
exec "$python" -I -u - --autostart --localhost-only \
    --fastapi-host 127.0.0.1 --fastapi-port 8000 "$@" <<'PY'
from pathlib import Path
from reachy_mini.daemon.app.main import main
from reachy_mini.media import media_server
from reachy_mini.media.camera_constants import ReachyMiniLiteCamSpecs
from reachy_mini.media.webrtc_client_gstreamer import Gst

detect_camera = media_server.get_video_device

def detect_usb_camera():
    camera, specs = detect_camera()
    if camera:
        return camera, specs

    # libcamera can hide the V4L2 provider from Gst.DeviceMonitor. Check
    # only Reachy Mini nodes and skip the USB camera's metadata interface.
    Gst.init([])
    required = Gst.Caps.from_string("image/jpeg,width=1920,height=1080,framerate=60/1")
    for node in sorted(Path("/sys/class/video4linux").glob("video*")):
        if not (node / "name").read_text().startswith("Reachy Mini Camera"):
            continue
        path = "/dev/" + node.name
        source = Gst.ElementFactory.make("v4l2src")
        source.set_property("device", path)
        try:
            if source.set_state(Gst.State.READY) == Gst.StateChangeReturn.FAILURE:
                continue
            caps = source.get_static_pad("src").query_caps(None)
            if caps.can_intersect(required):
                print(f"Reachy Mini camera: {path} (V4L2 fallback)")
                return path, ReachyMiniLiteCamSpecs()
        finally:
            source.set_state(Gst.State.NULL)
    return camera, specs

# Scope the fallback to this process, leaving the installed SDK untouched.
media_server.get_video_device = detect_usb_camera
main()
PY
