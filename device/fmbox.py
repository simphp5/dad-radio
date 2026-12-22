#!/usr/bin/env python3
"""FM Box: Tamil talking radio for a blind listener.

Plays Akashvani FM, Tamil TV channels (live audio) and YouTube, out to a Bluetooth speaker.
- Big buttons on the box: PREV / NEXT (FM stations), YOUTUBE and TV (tap = play / next,
  hold and speak Tamil = search), VOL-, VOL+, POWER.
- Every action is spoken back in Tamil, so no screen is needed.
- Optional IR remote with the same buttons.
- The son controls and checks the box from the phone app (MQTT), from anywhere.

Run:  python3 fmbox.py               (normal)
      python3 fmbox.py --learn-ir    (print IR remote button codes)
      python3 fmbox.py --say "text"  (test the Tamil voice)
"""

import json
import os
import socket
import subprocess
import sys
import threading
import time
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import media
import tamil
from netman import NetManager, SetupServer
from remote_ble import RemoteLink
from speech import REC_PATH, Speech

CONFIG_PATH = os.environ.get("FMBOX_CONFIG", "/etc/fmbox/config.json")
DATA_DIR = os.environ.get("FMBOX_DATA", "/var/lib/fmbox")
STATE_PATH = os.path.join(DATA_DIR, "state.json")
CATALOG_CACHE = os.path.join(DATA_DIR, "stations_all.json")
MPV_SOCK = "/tmp/fmbox-mpv.sock"

DEFAULT_STATE = {
    "states": ["TAMIL NADU", "PUDUCHERRY"],
    "custom_stations": [],
    "tv": tamil.DEFAULT_TV,
    "mode": "fm",
    "index": {"fm": 0, "tv": 0, "yt": 0},
    "yt_results": [],
    "yt_query": "",
    "volume": 70,
    "muted": False,
    "power": True,
    "speaker_mac": "",
}

DEFAULT_BUTTONS = {"prev": 6, "next": 13, "youtube": 5, "tv": 21, "vol_down": 19, "vol_up": 26, "power": 20}


def log(*a):
    print(time.strftime("%H:%M:%S"), *a, flush=True)


def load_json(path, default):
    try:
        with open(path) as f:
            return json.load(f)
    except Exception:
        return default


def save_json(path, data):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w") as f:
        json.dump(data, f, indent=1, ensure_ascii=False)
    os.replace(tmp, path)


def norm_state(s):
    return s.upper().replace(" ", "").replace("&", "AND")


def filter_stations(catalog, states, custom):
    wanted = {norm_state(s) for s in states}
    out = [{"name": s["name"], "url": s["stream_url"], "state": s["state"]}
           for s in catalog if norm_state(s.get("state", "")) in wanted]
    order = [norm_state(x) for x in states]
    out.sort(key=lambda s: order.index(norm_state(s["state"])))   # keep list order within a state
    out += [{"name": c["name"], "url": c["stream_url"], "state": "CUSTOM"} for c in custom]
    return out


# ---------------------------------------------------------------- mpv player
class Player:
    def __init__(self, cfg):
        self.cfg = cfg
        self.proc = None
        self.device = None
        self.resume_hint = None      # what to go back to after a message, if mpv is on a beep

    def start(self, speaker_mac):
        dev = self.cfg.get("audio_device") or (
            f"alsa/bluealsa:DEV={speaker_mac},PROFILE=a2dp" if speaker_mac else "auto")
        if self.proc and self.proc.poll() is None and dev == self.device:
            return
        self.stop_process()
        self.device = dev
        cmd = ["mpv", "--idle=yes", "--no-video", "--no-terminal",
               f"--input-ipc-server={MPV_SOCK}", f"--audio-device={dev}",
               "--hls-bitrate=min",                 # FM: lowest bitrate = less mobile data
               "--ytdl-format=bestaudio/worst",     # YouTube/TV: audio only, or smallest video for live TV
               "--cache=yes", "--demuxer-max-bytes=4MiB", "--network-timeout=20"]
        log("starting mpv:", dev)
        self.proc = subprocess.Popen(cmd)
        for _ in range(50):
            if os.path.exists(MPV_SOCK):
                break
            time.sleep(0.1)
        time.sleep(0.3)

    def stop_process(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
        self.proc = None
        if os.path.exists(MPV_SOCK):
            os.remove(MPV_SOCK)

    def cmd(self, *args):
        """Send one command to mpv, return its 'data' (or None)."""
        req = {"command": list(args), "request_id": 1}
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(2)
                s.connect(MPV_SOCK)
                s.sendall((json.dumps(req) + "\n").encode())
                buf = b""
                while True:
                    chunk = s.recv(4096)
                    if not chunk:
                        return None
                    buf += chunk
                    while b"\n" in buf:
                        line, buf = buf.split(b"\n", 1)
                        msg = json.loads(line)
                        if msg.get("request_id") == 1:
                            return msg.get("data")
        except Exception as e:
            log("mpv cmd failed", args, e)
            return None

    def play(self, url, announce_file=None):
        if announce_file:
            self.cmd("loadfile", announce_file, "replace")
            self.cmd("loadfile", url, "append-play")
        else:
            self.cmd("loadfile", url, "replace")

    def say_then_resume(self, announce_file, resume=True):
        """Speak a message, then go back to what was playing."""
        if not announce_file:
            return
        path = self.cmd("get_property", "path")
        if not path or "tts-cache" in path or path.startswith("/tmp/"):
            path = self.resume_hint
        self.cmd("loadfile", announce_file, "replace")
        if resume and path:
            self.cmd("loadfile", path, "append-play")

    def is_idle(self):
        return self.cmd("get_property", "idle-active") is True

    def current_path(self):
        return self.cmd("get_property", "path") or ""


# ---------------------------------------------------------------- bluetooth
def bt(*args, timeout=20):
    try:
        r = subprocess.run(["bluetoothctl", *args], capture_output=True, text=True, timeout=timeout)
        return r.stdout
    except Exception as e:
        return str(e)


def bt_connected(mac):
    return "Connected: yes" in bt("info", mac, timeout=5)


def bt_scan(seconds=12):
    bt("--timeout", str(seconds), "scan", "on", timeout=seconds + 5)
    found = []
    for line in bt("devices").splitlines():
        parts = line.split(" ", 2)
        if len(parts) == 3 and parts[0] == "Device":
            found.append({"mac": parts[1], "name": parts[2]})
    return found


def bt_pair(mac):
    bt("pair", mac, timeout=30)
    bt("trust", mac)
    bt("connect", mac, timeout=20)
    return bt_connected(mac)


# ---------------------------------------------------------------- main app
class FmBox:
    def __init__(self):
        self.cfg = load_json(CONFIG_PATH, {})
        st = load_json(STATE_PATH, {})
        self.state = {**DEFAULT_STATE, **st}
        self.state["index"] = {**DEFAULT_STATE["index"], **st.get("index", {})} if isinstance(st.get("index"), dict) else dict(DEFAULT_STATE["index"])
        self.lock = threading.RLock()
        self.player = Player(self.cfg)
        self.speech = Speech(self.cfg)
        self.stations = []
        self.mqtt = None
        self.busy = False            # True while a voice command is being handled
        self.dev_id = self.cfg.get("device_id", "fmbox1")
        self.topic = f"fmbox/{self.dev_id}"
        self.net = NetManager(self.cfg, self.on_net_event)
        self.history = []            # last things played, for the son's app
        self.refresh_stations()

    # ----- lists
    def items(self, mode=None):
        mode = mode or self.state["mode"]
        if mode == "fm":
            return self.stations
        if mode == "tv":
            return self.state["tv"]
        return self.state["yt_results"]

    def current(self):
        lst = self.items()
        if not lst:
            return None
        i = self.state["index"][self.state["mode"]] % len(lst)
        return lst[i]

    def spoken_name(self, item):
        if self.state["mode"] == "fm":
            return tamil.station_tamil_name(item["name"])
        if self.state["mode"] == "tv":
            return item["name"]
        return item["title"]

    # ----- stations
    def fetch_catalog(self):
        url = self.cfg.get("catalog_url",
                           "https://raw.githubusercontent.com/codito/akashvani/master/stations.json")
        try:
            with urllib.request.urlopen(url, timeout=20) as r:
                data = json.loads(r.read())
            if isinstance(data, list) and data:
                save_json(CATALOG_CACHE, data)
                return data
        except Exception as e:
            log("catalog download failed, using cache:", e)
        return load_json(CATALOG_CACHE, [])

    def refresh_stations(self):
        catalog = self.fetch_catalog()
        with self.lock:
            self.stations = filter_stations(catalog, self.state["states"], self.state["custom_stations"])
        log(f"{len(self.stations)} FM stations for {self.state['states']}")
        self.publish_lists()

    # ----- speaking
    def say(self, text, resume=True):
        log("say:", text)
        self.player.say_then_resume(self.speech.tts(text), resume)

    def save(self):
        save_json(STATE_PATH, self.state)

    # ----- playing
    def tune(self, announce=True, prefix=""):
        item = self.current()
        if not item or not self.state["power"]:
            if not item:
                self.say(tamil.SAY["not_found"], resume=False)
            return
        url = item.get("url", "")
        if self.state["mode"] == "tv" and not url:
            url = media.find_live(item["name"]) or ""
            if not url:
                self.say(item["name"] + ". " + tamil.SAY["not_found"], resume=False)
                return
        log("playing", item.get("name") or item.get("title"), url)
        announce_file = self.speech.tts((prefix + ". " if prefix else "") + self.spoken_name(item)) if announce else None
        self.player.play(url, announce_file)
        self.apply_volume()
        self.history = ([{"t": int(time.time()), "mode": self.state["mode"],
                          "name": item.get("name") or item.get("title")}] + self.history)[:20]
        self.publish_status()

    def apply_volume(self):
        self.player.cmd("set_property", "volume", self.state["volume"])
        self.player.cmd("set_property", "mute", self.state["muted"])

    def step(self, delta):
        lst = self.items()
        if not lst:
            return self.say(tamil.SAY["not_found"], resume=False)
        m = self.state["mode"]
        self.state["index"][m] = (self.state["index"][m] + delta) % len(lst)
        self.tune()

    def set_mode(self, mode, index=None, prefix=""):
        self.state["mode"] = mode
        if index is not None:
            self.state["index"][mode] = index
        self.state["power"] = True
        self.tune(prefix=prefix)

    def youtube(self, query):
        self.say(tamil.SAY["searching"] + ". " + query, resume=False)
        results = media.youtube_search(query)
        if not results:
            return self.say(tamil.SAY["not_found"], resume=False)
        self.state["yt_results"] = results
        self.state["yt_query"] = query
        self.publish_lists()
        self.set_mode("yt", 0)

    # ----- one entry point for buttons, remote, voice and app
    def handle(self, action, arg=None):
        with self.lock:
            s = self.state
            if action == "power":
                s["power"] = not s["power"] if arg is None else bool(arg)
                if s["power"]:
                    self.tune()
                else:
                    self.player.cmd("stop")
                    self.say(tamil.SAY["off"], resume=False)
            elif action in ("next", "prev"):            # FM buttons
                if not s["power"] or s["mode"] != "fm":
                    self.set_mode("fm", prefix=tamil.SAY["fm"])   # back to the last FM station
                else:
                    self.step(1 if action == "next" else -1)
            elif action in ("skip", "back"):            # next / previous in whatever is playing
                self.step(1 if action == "skip" else -1)
            elif action == "youtube_tap":
                if s["mode"] == "yt" and s["power"]:
                    self.step(1)
                elif s["yt_results"]:
                    self.set_mode("yt", prefix=tamil.SAY["yt"])
                else:
                    self.say(tamil.SAY["hold_to_speak"])
            elif action == "tv_tap":
                if s["mode"] == "tv" and s["power"]:
                    self.step(1)
                else:
                    self.set_mode("tv", prefix=tamil.SAY["tv"])
            elif action == "play":                       # from the app: play item number N in a mode
                mode = (arg or {}).get("mode", s["mode"])
                self.set_mode(mode, int((arg or {}).get("index", 0)))
            elif action == "vol_up":
                s["volume"] = min(100, s["volume"] + 5); s["muted"] = False; self.apply_volume()
                if s["volume"] == 100:
                    self.say(tamil.SAY["vol_max"])
            elif action == "vol_down":
                s["volume"] = max(5, s["volume"] - 5); self.apply_volume()
            elif action == "mute":
                s["muted"] = not s["muted"]; self.apply_volume()
            elif action == "time":
                self.say(tamil.time_text())
            elif action == "what":
                item = self.current()
                self.say(self.spoken_name(item) if item and s["power"] else tamil.SAY["off"])
            elif action == "set_states":
                s["states"] = list(arg.get("states", s["states"]))
                s["custom_stations"] = list(arg.get("custom_stations", s["custom_stations"]))
                s["index"]["fm"] = 0
                self.save()
                self.refresh_stations()
                if s["mode"] == "fm":
                    self.tune()
            elif action == "set_tv":
                s["tv"] = list(arg.get("channels", s["tv"]))
                self.publish_lists()
            elif action == "search":                    # son searches YouTube for Dad from the app
                threading.Thread(target=self.youtube, args=(arg,), daemon=True).start()
            elif action == "say":                       # son sends a spoken message
                self.say(tamil.SAY["message_from_son"] + ". " + str(arg))
            elif action == "play_url":                  # son sends a YouTube link
                s["yt_results"] = [{"title": arg.get("title") or "யூடியூப்", "url": arg["url"]}]
                self.publish_lists()
                self.set_mode("yt", 0)
            elif action == "bt_scan":
                threading.Thread(target=self._bt_scan, daemon=True).start()
            elif action == "bt_pair" and arg:
                threading.Thread(target=self._bt_pair, args=(arg,), daemon=True).start()
            elif action == "shutdown":
                self.player.cmd("stop")
                subprocess.run(["sudo", "shutdown", "-h", "now"])
            self.save()
            self.publish_status()

    # ----- voice
    def talk_pressed(self, external=False):
        """Voice starts. external=True: the audio comes from the handheld remote, not the box mic."""
        if self.busy:
            return
        path = self.player.current_path()
        if path and "tts-cache" not in path and not path.startswith("/tmp/"):
            self.player.resume_hint = path if self.state["power"] else None
        self.player.cmd("loadfile", beep_file(), "replace")   # stops the radio, so the mic hears only the voice
        time.sleep(0.2)
        if not external:
            self.speech.start_recording()

    def talk_released(self, context=None, secs=None):
        if secs is None:
            secs = self.speech.stop_recording()
        if secs < 0.7:                                     # a short tap: say what is playing, and the time
            with self.lock:
                item = self.current()
                text = (self.spoken_name(item) if item and self.state["power"] else tamil.SAY["off"])
                self.say(text + ". " + tamil.time_text())
            return
        if self.busy:
            return
        self.busy = True
        threading.Thread(target=self._voice_command, args=(context,), daemon=True).start()

    def _voice_command(self, context=None):
        try:
            if not self.net.active:
                return self.say(tamil.SAY["no_internet"])
            text = self.speech.recognize()
            self.pub("heard", {"text": text, "t": int(time.time())})
            if not text:
                return self.say(tamil.SAY["not_heard"])
            act = tamil.parse(text, self.stations, self.state["tv"])
            if context == "yt" and act[0] in ("fm", "tv"):
                act = ("yt", text)            # YouTube button: always search YouTube (unless a command)
            log("voice:", context, text, "->", act)
            kind, val = act
            if context == "tv" and kind == "tv" and val is None and text.strip().lower() not in tamil.TV_WORDS:
                kind = "yt"                   # e.g. "கலைஞர் செய்திகள்": a channel not in the list
            if context == "tv" and kind == "yt":   # TV button, unknown channel: look for it live on YouTube
                self.say(tamil.SAY["searching"] + ". " + text, resume=False)
                url = media.find_live(text)
                with self.lock:
                    if not url:
                        return self.say(tamil.SAY["not_found"])
                    self.state["yt_results"] = [{"title": text, "url": url}]
                    self.set_mode("yt", 0)
                    self.save()
                return
            with self.lock:
                if kind == "cmd":
                    self.handle({"off": "power", "next": "skip", "prev": "back"}.get(val, val),
                                False if val == "off" else None)
                    if val in ("vol_up", "vol_down", "mute") and self.state["power"] and self.player.resume_hint:
                        self.player.play(self.player.resume_hint)     # the beep stopped the radio; go back
                        self.apply_volume()
                elif kind == "fm":
                    self.set_mode("fm", val, prefix=tamil.SAY["fm"] if val is None else "")
                elif kind == "tv":
                    self.set_mode("tv", val, prefix=tamil.SAY["tv"] if val is None else "")
                elif kind == "yt":
                    if val:
                        self.youtube(val)
                    else:
                        self.set_mode("yt")
                self.save()
                self.publish_status()
        finally:
            self.busy = False

    # ----- network events
    def on_net_event(self, kind, value):
        log("network:", kind, value)
        if kind == "hotspot" and value:
            self.say(tamil.SAY["wifi_setup"], resume=False)
        elif kind == "switched" and value:
            with self.lock:
                self.tune(announce=False)
        self.publish_status()

    def handle_net(self, data):
        cmd = data.get("cmd")
        if cmd == "wifi_scan":
            self.pub("wifi", self.net.wifi_scan())
        elif cmd == "wifi_add":
            ok, msg = self.net.wifi_add(data.get("ssid", ""), data.get("password", ""))
            self.pub("wifi", {"added": data.get("ssid"), "ok": ok, "msg": msg})
        elif cmd == "wifi_forget":
            self.net.wifi_forget(data.get("ssid", ""))
            self.pub("wifi", self.net.wifi_scan())
        elif cmd == "net_prefer":
            self.net.set_prefer(data.get("value"))
        self.publish_status()

    def _bt_scan(self):
        self.pub("bt_devices", {"scanning": True, "devices": []})
        self.pub("bt_devices", {"scanning": False, "devices": bt_scan()})

    def _bt_pair(self, mac):
        ok = bt_pair(mac)
        if ok:
            with self.lock:
                self.state["speaker_mac"] = mac
                self.save()
                self.player.start(mac)
                self.tune(announce=False)
        self.pub("bt_devices", {"paired": mac, "ok": ok})

    # ----- mqtt
    def pub(self, sub, payload, retain=False):
        if self.mqtt:
            self.mqtt.publish(f"{self.topic}/{sub}", json.dumps(payload, ensure_ascii=False), qos=1, retain=retain)

    def publish_status(self):
        item = self.current()
        self.pub("status", {
            "online": True, "power": self.state["power"], "mode": self.state["mode"],
            "index": self.state["index"][self.state["mode"]],
            "station": (item.get("name") or item.get("title")) if item else None,
            "count": len(self.items()), "volume": self.state["volume"], "muted": self.state["muted"],
            "states": self.state["states"], "speaker": self.state["speaker_mac"],
            "net": self.net.status(), "history": self.history[:10],
        }, retain=True)

    def publish_lists(self):
        self.pub("stations", [s["name"] for s in self.stations], retain=True)
        self.pub("lists", {"fm": [s["name"] for s in self.stations],
                           "tv": self.state["tv"],
                           "yt": [r["title"] for r in self.state["yt_results"]],
                           "yt_query": self.state["yt_query"]}, retain=True)

    def start_mqtt(self):
        m = self.cfg.get("mqtt")
        if not m:
            log("no mqtt in config, app control disabled")
            return
        import paho.mqtt.client as mqtt
        try:
            c = mqtt.Client(mqtt.CallbackAPIVersion.VERSION2, client_id=self.dev_id)
        except AttributeError:          # paho-mqtt 1.x
            c = mqtt.Client(client_id=self.dev_id)
        if m.get("username"):
            c.username_pw_set(m["username"], m.get("password", ""))
        if m.get("tls", True):
            c.tls_set()
        c.will_set(f"{self.topic}/status", json.dumps({"online": False}), qos=1, retain=True)

        def on_connect(client, *_):
            log("mqtt connected")
            client.subscribe(f"{self.topic}/cmd", qos=1)
            self.publish_status()
            self.publish_lists()

        def on_message(client, userdata, msg):
            try:
                data = json.loads(msg.payload)
                log("app cmd:", data)
                cmd = data.get("cmd")
                if cmd in ("set_states", "set_tv", "play", "play_url"):
                    self.handle(cmd, data)
                elif cmd in ("wifi_scan", "wifi_add", "wifi_forget", "net_prefer"):
                    threading.Thread(target=self.handle_net, args=(data,), daemon=True).start()
                else:
                    self.handle(cmd, data.get("text", data.get("query", data.get("mac", data.get("value")))))
            except Exception as e:
                log("bad message", msg.payload, e)

        c.on_connect = on_connect
        c.on_message = on_message
        c.reconnect_delay_set(2, 60)
        c.connect_async(m["host"], int(m.get("port", 8883)), keepalive=60)
        c.loop_start()
        self.mqtt = c

    # ----- physical buttons (big arcade buttons wired to GPIO, other leg to GND)
    def start_buttons(self):
        try:
            from gpiozero import Button
        except ImportError:
            log("gpiozero missing, no buttons")
            return
        pins = {**DEFAULT_BUTTONS, **self.cfg.get("buttons", {})}
        self._buttons = []
        for name, pin in pins.items():
            b = Button(pin, pull_up=True, bounce_time=0.05)
            if name in ("youtube", "tv"):              # tap = play / next, hold = speak
                ctx = "yt" if name == "youtube" else "tv"
                b.hold_time = 0.4
                b.when_held = self.talk_pressed
                b.when_released = (lambda b=b, ctx=ctx, n=name:
                                   self.talk_released(ctx) if self.speech.rec else self.handle(n + "_tap"))
            elif name in ("vol_up", "vol_down"):
                b.hold_time, b.hold_repeat = 0.5, True
                b.when_pressed = b.when_held = (lambda n=name: self.handle(n))
            elif name == "power":                      # press: on/off, hold 5 s: shut down safely
                b.hold_time = 5
                b.when_pressed = lambda: self.handle("power")
                b.when_held = lambda: self.handle("shutdown")
            else:
                b.when_pressed = (lambda n=name: self.handle(n))
            self._buttons.append(b)
        log("buttons ready:", pins)

    # ----- IR remote (optional)
    def ir_loop(self):
        keymap = {k.lower(): v for k, v in self.cfg.get("ir_keys", {}).items()}
        if not keymap:
            return
        dev = find_ir_device()
        if not dev:
            log("no IR receiver found")
            return
        from evdev import ecodes
        last_code, last_t = None, 0.0
        for ev in dev.read_loop():
            if ev.type != ecodes.EV_MSC or ev.code != ecodes.MSC_SCAN:
                continue
            code = hex(ev.value)
            now = time.time()
            action = keymap.get(code)
            repeat = code == last_code and now - last_t < 0.35
            last_code, last_t = code, now
            if not action or (repeat and action not in ("vol_up", "vol_down")):
                continue
            self.handle(action)

    # ----- main loop / watchdog
    def net_loop(self):
        while True:
            try:
                self.net.check()
            except Exception as e:
                log("net check failed", e)
            time.sleep(30)

    def run(self):
        self.player.start(self.state["speaker_mac"])
        threading.Thread(target=self.net_loop, daemon=True).start()
        SetupServer(self.net, self.dev_id).start()
        self.start_mqtt()
        self.start_buttons()
        self.remote = RemoteLink(self, REC_PATH)
        self.remote.start()
        threading.Thread(target=self.ir_loop, daemon=True).start()
        self.say(tamil.SAY["hello"], resume=False)
        time.sleep(6)
        self.tune()
        last_catalog = time.time()
        while True:
            time.sleep(10)
            if self.busy:
                continue
            with self.lock:
                mac = self.state["speaker_mac"]
                if mac and not bt_connected(mac):
                    bt("connect", mac)
                    if bt_connected(mac):
                        self.player.start(mac)
                        self.tune(announce=False)
                if self.player.proc is None or self.player.proc.poll() is not None:
                    self.player.start(mac)
                    self.tune(announce=False)
                elif self.state["power"] and self.player.is_idle():
                    if self.state["mode"] == "yt":
                        if len(self.items()) > 1:
                            log("song ended, next")
                            self.step(1)
                    else:
                        log("stream stopped, reconnecting")
                        self.tune(announce=False)
            if time.time() - last_catalog > 24 * 3600:
                last_catalog = time.time()
                self.refresh_stations()


def beep_file():
    """A short 880 Hz beep (made once), played through mpv so it goes to the Bluetooth speaker."""
    path = "/tmp/fmbox-beep.wav"
    if not os.path.exists(path):
        import math, struct, wave
        with wave.open(path, "wb") as w:
            w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000)
            w.writeframes(b"".join(struct.pack("<h", int(12000 * math.sin(2 * math.pi * 880 * i / 16000)))
                                   for i in range(2400)))
    return path


def find_ir_device():
    try:
        import evdev
    except ImportError:
        return None
    for path in evdev.list_devices():
        d = evdev.InputDevice(path)
        if "gpio_ir" in d.name or "ir-recv" in d.name:
            return d
    return None


def learn_ir():
    dev = find_ir_device()
    if not dev:
        sys.exit("No IR receiver found. Check wiring and dtoverlay=gpio-ir,gpio_pin=17 then reboot.")
    from evdev import ecodes
    print("Press each remote button. Copy the codes into ir_keys in config.json. Ctrl+C to stop.")
    for ev in dev.read_loop():
        if ev.type == ecodes.EV_MSC and ev.code == ecodes.MSC_SCAN:
            print("code:", hex(ev.value))


if __name__ == "__main__":
    if "--learn-ir" in sys.argv:
        learn_ir()
    elif "--say" in sys.argv:
        p = Speech(load_json(CONFIG_PATH, {})).tts(sys.argv[sys.argv.index("--say") + 1])
        print(p)
        subprocess.run(["mpv", "--no-video", p])
    else:
        FmBox().run()
