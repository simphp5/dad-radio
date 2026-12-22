"""Network handling for FM Box: Wi-Fi + 4G dongle with automatic failover.

Uses NetworkManager (nmcli), which Raspberry Pi OS uses by default.
- Both links stay up. The preferred one gets the lower route metric, so traffic uses it.
- Every 30 s each link is tested with a real internet request. A dead link is pushed down.
- If nothing works for 3 minutes and there is no 4G dongle, the box opens a Wi-Fi hotspot
  "FMBox-Setup" so the phone app can send home Wi-Fi details (see SetupServer).
"""

import json
import os
import subprocess
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HOTSPOT_CON = "fmbox-setup"
WIFI_IFACE = "wlan0"
GOOD, BAD = 100, 900          # route metrics


def sh(*args, timeout=20):
    try:
        r = subprocess.run(list(args), capture_output=True, text=True, timeout=timeout)
        return r.returncode, r.stdout.strip()
    except Exception as e:
        return 1, str(e)


def nmcli(*args, timeout=30):
    return sh("nmcli", *args, timeout=timeout)


def interfaces():
    """Return {'wifi': 'wlan0' or None, '4g': 'usb0'/'eth1'/'wwan0' or None}."""
    _, out = nmcli("-t", "-f", "DEVICE,TYPE,STATE", "device")
    wifi, cell = None, None
    for line in out.splitlines():
        parts = line.split(":")
        if len(parts) < 3:
            continue
        dev, typ, state = parts[0], parts[1], parts[2]
        if not state.startswith("connected"):
            continue
        if typ == "wifi" and dev == WIFI_IFACE:
            wifi = dev
        elif typ in ("ethernet", "gsm") and dev != "lo" and (dev.startswith(("usb", "eth", "wwan", "enx"))):
            cell = dev
    return {"wifi": wifi, "4g": cell}


def has_internet(iface, url):
    code, out = sh("curl", "-s", "-o", "/dev/null", "-w", "%{http_code}",
                   "--interface", iface, "-m", "8", url, timeout=12)
    return code == 0 and out in ("204", "200")


def wifi_ssid():
    _, out = nmcli("-t", "-f", "ACTIVE,SSID", "device", "wifi")
    for line in out.splitlines():
        if line.startswith("yes:"):
            return line[4:]
    return None


class NetManager:
    def __init__(self, cfg, on_event=None):
        n = cfg.get("network", {})
        self.prefer = n.get("prefer", "4g")         # "4g" = smooth audio, "wifi" = save mobile data
        self.check_url = n.get("check_url", "http://connectivitycheck.gstatic.com/generate_204")
        self.hotspot_pass = n.get("hotspot_password", "fmbox1234")
        self.on_event = on_event or (lambda *_: None)
        self.active = None            # "wifi" / "4g" / None
        self.online = {"wifi": False, "4g": False}
        self.offline_since = None
        self.hotspot_since = None
        self.metrics = {}
        self.lock = threading.Lock()

    # ----- status for the app
    def status(self):
        return {"active": self.active, "prefer": self.prefer, "wifi_ok": self.online["wifi"],
                "4g_ok": self.online["4g"], "ssid": wifi_ssid(), "hotspot": self.hotspot_since is not None}

    # ----- main check, called every 30 s
    def check(self):
        with self.lock:
            if self.hotspot_since:
                if time.time() - self.hotspot_since > 600:      # give up after 10 min, retry home Wi-Fi
                    self.stop_hotspot()
                return
            ifs = interfaces()
            for kind in ("wifi", "4g"):
                self.online[kind] = bool(ifs[kind]) and has_internet(ifs[kind], self.check_url)
            order = [self.prefer, "wifi" if self.prefer == "4g" else "4g"]
            best = next((k for k in order if self.online[k]), None)
            for kind in ("wifi", "4g"):
                if ifs[kind]:
                    metric = GOOD if kind == best else BAD + (0 if self.online[kind] else 50)
                    if self.metrics.get(ifs[kind]) != metric:     # only touch it when it changes
                        nmcli("device", "modify", ifs[kind], "ipv4.route-metric", str(metric))
                        self.metrics[ifs[kind]] = metric
            if best != self.active:
                self.on_event("switched", best)
            self.active = best
            if best:
                self.offline_since = None
            else:
                self.offline_since = self.offline_since or time.time()
                if time.time() - self.offline_since > 180 and not ifs["4g"]:
                    self.start_hotspot()

    def set_prefer(self, value):
        if value in ("wifi", "4g"):
            self.prefer = value
            threading.Thread(target=self.check, daemon=True).start()

    # ----- Wi-Fi networks
    def wifi_scan(self):
        nmcli("device", "wifi", "rescan", timeout=15)
        _, out = nmcli("-t", "-f", "SSID,SIGNAL,SECURITY", "device", "wifi", "list")
        seen = {}
        for line in out.splitlines():
            parts = line.rsplit(":", 2)
            if len(parts) == 3 and parts[0]:
                ssid, sig = parts[0].replace("\\:", ":"), int(parts[1] or 0)
                if sig > seen.get(ssid, {"signal": -1})["signal"]:
                    seen[ssid] = {"ssid": ssid, "signal": sig, "secure": bool(parts[2])}
        saved = self.saved_wifi()
        nets = sorted(seen.values(), key=lambda x: -x["signal"])
        return {"networks": nets, "saved": saved}

    def saved_wifi(self):
        _, out = nmcli("-t", "-f", "NAME,TYPE", "connection", "show")
        return [l.rsplit(":", 1)[0] for l in out.splitlines()
                if l.endswith(":802-11-wireless") and not l.startswith(HOTSPOT_CON + ":")]

    def wifi_add(self, ssid, password):
        """Save a Wi-Fi network (works even when it is out of range) and try to join it."""
        with self.lock:
            if self.hotspot_since:
                self.stop_hotspot()
            nmcli("connection", "delete", ssid)
            args = ["connection", "add", "type", "wifi", "ifname", WIFI_IFACE, "con-name", ssid,
                    "ssid", ssid, "connection.autoconnect", "yes"]
            if password:
                args += ["wifi-sec.key-mgmt", "wpa-psk", "wifi-sec.psk", password]
            code, out = nmcli(*args)
            if code != 0:
                return False, out
            code, out = nmcli("connection", "up", ssid, timeout=45)
            return code == 0, out

    def wifi_forget(self, ssid):
        return nmcli("connection", "delete", ssid)[0] == 0

    # ----- setup hotspot (first-time Wi-Fi setup without 4G)
    def start_hotspot(self):
        code, _ = nmcli("device", "wifi", "hotspot", "ifname", WIFI_IFACE, "con-name", HOTSPOT_CON,
                        "ssid", "FMBox-Setup", "password", self.hotspot_pass, timeout=30)
        if code == 0:
            self.hotspot_since = time.time()
            self.on_event("hotspot", True)

    def stop_hotspot(self):
        nmcli("connection", "down", HOTSPOT_CON)
        nmcli("connection", "delete", HOTSPOT_CON)
        self.hotspot_since = None
        self.offline_since = time.time()
        self.on_event("hotspot", False)


class SetupServer:
    """Tiny HTTP API on port 8080 for Wi-Fi setup when MQTT is not reachable.

    GET  /info               -> {"device_id": ..., "net": {...}}
    GET  /wifi/scan?token=   -> scan results
    POST /wifi  {"token": device_id, "ssid": "...", "password": "..."}
    The token is the device_id, so only someone who knows it can change Wi-Fi.
    """

    def __init__(self, net, device_id, port=8080):
        self.net, self.token, self.port = net, device_id, port

    def start(self):
        net, token = self.net, self.token

        class H(BaseHTTPRequestHandler):
            def reply(self, code, obj):
                body = json.dumps(obj).encode()
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                if self.path == "/info":
                    self.reply(200, {"device": "fmbox", "net": net.status()})
                elif self.path.startswith("/wifi/scan") and f"token={token}" in self.path:
                    self.reply(200, net.wifi_scan())
                else:
                    self.reply(404, {"error": "not found"})

            def do_POST(self):
                try:
                    n = int(self.headers.get("Content-Length", 0))
                    data = json.loads(self.rfile.read(n) or b"{}")
                except Exception:
                    return self.reply(400, {"error": "bad json"})
                if self.path != "/wifi" or data.get("token") != token:
                    return self.reply(403, {"error": "wrong device id"})
                self.reply(200, {"ok": True, "msg": "joining " + data.get("ssid", "")})
                threading.Thread(target=net.wifi_add, args=(data.get("ssid", ""), data.get("password", "")),
                                 daemon=True).start()

            def log_message(self, *a):
                pass

        srv = ThreadingHTTPServer(("0.0.0.0", self.port), H)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
