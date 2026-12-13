#!/usr/bin/env python3
"""A fake Pocket AdBlock board for testing the app's login and web view.

Answers like the firmware: GET / without auth, /api/* behind HTTP Basic auth with
realm="sinkhole". Its page polls /api/status with fetch() and no credentials, exactly
like the real web UI, so it shows whether the app's web view logs in by itself.

Test-only credentials (never a real board's): admin / test-password-123

Like firmware 0.6, 5 different wrong passwords in a row make it answer 429 with
Retry-After (5 s, then doubling up to 600 s; FAKE_LOCK_SECONDS sets the first wait);
the same wrong password repeated does not count, and the right password keeps working
during the wait. It reports a crash as its last restart, keeps a restart history
(/api/restarts) and offers an update (0.8.1) to try the app's install and restart.
It is a Pro build with alerts set up on ntfy (/api/notify) to try the app's Phone alerts.
Like firmware 0.8 it has the Internet monitor (/api/internet) and one new device
(/api/newdevices). Its page has a file input, a saved log (a blob: download), the
backup link (an attachment) and a copy button, to try the app's web view with files.

    python tools/fake_board.py [port]          # default 8080
    adb reverse tcp:8080 tcp:8080              # phone over USB, then type 127.0.0.1:8080
"""
import base64
import json
import math
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs

USER, PASSWORD = "admin", "test-password-123"
EXPECTED = "Basic " + base64.b64encode(f"{USER}:{PASSWORD}".encode()).decode()

PAGE = """<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<title>Fake board</title>
<style>body{font:16px system-ui;background:#0b0f15;color:#e7edf5;padding:20px}
b{color:#34d399}.bad{color:#fb7185}</style>
<h2>Fake board</h2><p id=s>loading…</p><p id=n></p>
<script>
let n=0;
async function poll(){
  try{const r=await fetch('/api/status');const j=await r.json();n++;
    document.getElementById('s').innerHTML='<b>fetch OK</b>: '+j.hostname+' v'+j.version;
    document.getElementById('n').textContent='polls: '+n}
  catch(e){document.getElementById('s').innerHTML='<span class=bad>fetch failed: '+e+'</span>'}}
poll();setInterval(poll,2000);
</script>
<h3>Files</h3>
<p><input type=file id=f> <span id=fi></span></p>
<p><button id=log>Save log</button> <a href="/api/backup">Download a backup</a></p>
<p><button id=cp>Copy link</button> <span id=cs></span></p>
<script>
const $=id=>document.getElementById(id);
$('f').onchange=e=>{const x=e.target.files[0];$('fi').textContent=x?'picked '+x.name+' ('+x.size+' B)':'nothing picked'};
$('log').onclick=()=>{const a=document.createElement('a');a.href=URL.createObjectURL(new Blob(['fake board log\\n'],{type:'text/plain'}));
  a.download='pocket-adblock-log.txt';a.click();setTimeout(()=>URL.revokeObjectURL(a.href),1000)};
$('cp').onclick=async()=>{try{await navigator.clipboard.writeText('https://example.test/pocket-wake-link');$('cs').textContent='copied'}
  catch(e){$('cs').textContent='copy failed: '+e}};
</script>"""

STATUS = {"version": "0.8.0", "edition": "pro", "hostname": "fake-board", "uptime": 1,
          "defaultPassword": False, "wifi": {"ssid": "Test", "ip": "127.0.0.1", "rssi": -58},
          "dns": {"blocking": True, "resumeIn": 0, "blocked": 25, "allowed": 75},
          "blocklist": {"count": 140212},
          "update": {"running": False, "lastOk": True, "lastAgo": 3600, "message": "list updated"},
          "firmware": {"latest": "0.8.1", "available": True, "installing": False, "auto": False,
                       "message": "update available"},
          "time": int(time.time()), "lastRestart": "crash", "chipTempC10": 452}

# GET /api/restarts (firmware 0.6), newest first; the first item is the current boot.
RESTARTS = [{"at": int(time.time()) - 1, "ranFor": 1, "why": "crash", "unexpected": True, "version": "0.8.0",
             "detail": "task httpd: LoadProhibited at 0x42012345 (made up)"},
            {"at": int(time.time()) - 2 * 86400, "ranFor": 2 * 86400 - 1, "why": "firmware update",
             "unexpected": False, "version": "0.8.0"}]

# GET /api/internet and /api/newdevices (firmware 0.8). History arrays left empty.
STARTED = time.time()
INTERNET = {"known": True, "online": True, "latency": 18, "lastAgo": 3, "downFor": 0, "slotSeconds": 600,
            "avg": [], "max": [], "probes": [], "fails": [],
            "outages": [{"ago": 5400, "seconds": 75, "ongoing": False}]}
NEW_DEVICES = {"known": 12, "max": 256, "learning": False, "learnLeft": 0,
               "recent": [{"ip": "192.168.1.77", "mac": "aa:bb:cc:00:11:22", "ago": 720}]}
BACKUP = b"# Pocket AdBlock backup (fake board)\nsettings=ZmFrZQ==\n"

# Login limit state: the different wrong passwords seen, and when logins open again.
WRONG = set()
LOCKED_UNTIL = 0.0
LOCK_SECONDS = int(os.environ.get("FAKE_LOCK_SECONDS", "5"))
WRONG_LIMIT = 5


# GET /api/settings (only the MQTT part matters to the app). A made-up test broker.
SETTINGS = {"hostname": "fake-board", "mqttUri": "mqtts://broker.example.test:8883",
            "mqttUser": "board", "mqttPrefix": "sinkhole", "haDiscovery": True, "notifyAvailable": True}

# GET /api/notify (firmware 0.6 Pro). A made-up topic; nothing is ever sent anywhere.
NOTIFY = {"ntfyServer": "https://ntfy.sh", "ntfyTopic": "fake-board-test", "ntfyTokenSet": False,
          "tgTokenSet": False, "tgChat": "", "events": 31, "commands": False,
          "ntfy": {"configured": True, "ok": True, "ago": -1, "error": ""},
          "telegram": {"configured": False, "ok": False, "ago": -1, "error": ""},
          "lastCommand": "", "lastCommandAgo": -1, "dropped": 0}
NOTIFY_SENT_AT = 0.0


class Handler(BaseHTTPRequestHandler):
    def check_auth(self):
        """True when the request may go on; otherwise the 401/429 answer was sent."""
        global LOCKED_UNTIL, LOCK_SECONDS
        got = self.headers.get("Authorization")
        now = time.monotonic()
        if got == EXPECTED:  # the right password works even during a wait
            WRONG.clear()
            return True
        if got is not None and now < LOCKED_UNTIL:
            wait = max(1, math.ceil(LOCKED_UNTIL - now))
            print(f"429 {self.path} (wait {wait} s)")
            self.send(429, b'{"ok":false,"message":"too many wrong passwords: wait and try again"}', "application/json",
                      {"Retry-After": str(wait)})
            return False
        if got is not None:
            WRONG.add(got)
            if len(WRONG) >= WRONG_LIMIT:
                LOCKED_UNTIL, LOCK_SECONDS = now + LOCK_SECONDS, min(LOCK_SECONDS * 2, 600)
                WRONG.clear()
        print(f"401 {self.path} (auth {'missing' if got is None else 'wrong'})")
        self.send(401, b"authentication required", "text/plain",
                  {"WWW-Authenticate": 'Basic realm="sinkhole", charset="UTF-8"'})
        return False

    def do_GET(self):
        if self.path == "/":
            return self.send(200, PAGE.encode(), "text/html; charset=utf-8")
        if self.path.startswith("/api/"):
            if not self.check_auth():
                return
            print(f"200 {self.path}")
            if self.path == "/api/settings":
                return self.send(200, json.dumps(SETTINGS).encode(), "application/json")
            if self.path == "/api/notify":
                NOTIFY["ntfy"]["ago"] = int(time.monotonic() - NOTIFY_SENT_AT) if NOTIFY_SENT_AT else -1
                return self.send(200, json.dumps(NOTIFY).encode(), "application/json")
            if self.path == "/api/internet":
                return self.send(200, json.dumps(INTERNET).encode(), "application/json")
            if self.path == "/api/newdevices":
                body = dict(NEW_DEVICES, recent=[dict(d, ago=d["ago"] + int(time.time() - STARTED)) for d in NEW_DEVICES["recent"]])
                return self.send(200, json.dumps(body).encode(), "application/json")
            if self.path == "/api/backup":
                return self.send(200, BACKUP, "text/plain; charset=utf-8",
                                 {"Content-Disposition": 'attachment; filename="pocket-adblock-backup.txt"'})
            if self.path == "/api/restarts":
                RESTARTS[0]["ranFor"] = STATUS["uptime"]
                body = {"time": int(time.time()), "items": RESTARTS}
                return self.send(200, json.dumps(body).encode(), "application/json")
            STATUS["time"] = int(time.time())
            return self.send(200, json.dumps(STATUS).encode(), "application/json")
        self.send(404, b"not found", "text/plain")

    def do_POST(self):
        global NOTIFY_SENT_AT
        if self.path not in ("/api/blocking", "/api/firmware/check", "/api/firmware/install", "/api/reboot", "/api/notify"):
            return self.send(404, b"not found", "text/plain")
        if not self.check_auth():
            return
        if self.headers.get("X-Requested-With") != "sinkhole":
            return self.send(403, b'{"ok":false,"message":"missing X-Requested-With header"}', "application/json")
        form = parse_qs(self.rfile.read(int(self.headers.get("Content-Length", 0))).decode())
        fw = STATUS["firmware"]
        if self.path == "/api/notify":
            if form.get("action", [""])[0] != "test":
                return self.send(400, b'{"ok":false,"message":"unknown action"}', "application/json")
            NOTIFY_SENT_AT = time.monotonic()
            print("200 POST /api/notify test")
            return self.send(200, b'{"ok":true,"message":"test sent"}', "application/json")
        if self.path == "/api/firmware/check":
            print("200 POST /api/firmware/check")
            return self.send(200, b'{"ok":true,"message":"checking for updates"}', "application/json")
        if self.path == "/api/firmware/install":
            if not fw["available"]:
                return self.send(409, b'{"ok":false,"message":"no update available; check first"}', "application/json")
            fw["installing"] = True
            print("200 POST /api/firmware/install")
            return self.send(200, b'{"ok":true,"message":"installing; the device restarts when done"}', "application/json")
        if self.path == "/api/reboot":
            # A pretend restart: the update (if any) is now installed.
            why = "firmware update" if fw["installing"] else "restarted from the web UI"
            if fw["installing"]:
                STATUS["version"], fw["installing"], fw["available"] = fw["latest"], False, False
            STATUS["uptime"], STATUS["lastRestart"] = 1, why
            RESTARTS.insert(0, {"at": int(time.time()), "ranFor": 1, "why": why, "unexpected": False,
                                "version": STATUS["version"]})
            print("200 POST /api/reboot")
            return self.send(200, b'{"ok":true,"message":"rebooting"}', "application/json")
        # POST /api/blocking mode=on|off|pause&minutes=N, like web_server.cpp postBlocking().
        mode = form.get("mode", [""])[0]
        dns = STATUS["dns"]
        if mode == "pause":
            minutes = int(form.get("minutes", ["0"])[0] or 0)
            if not 1 <= minutes <= 1440:
                return self.send(400, b'{"ok":false,"message":"minutes: 1..1440"}', "application/json")
            dns["blocking"], dns["resumeIn"] = False, minutes * 60
        else:
            dns["blocking"], dns["resumeIn"] = mode == "on", 0
        print(f"200 POST /api/blocking {mode} {form.get('minutes', [''])[0]}")
        self.send(200, b'{"ok":true,"message":"ok"}', "application/json")

    def send(self, code, body, ctype, headers=None):
        self.send_response(code)
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8080
    print(f"fake board on http://127.0.0.1:{port}/ (user {USER})", flush=True)
    ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
