#!/usr/bin/env python3
"""
PocketMouse - use your phone as a mouse + keyboard for your computer.

Inspired by jmagine/Phouse (Android accelerometer mouse + Java server).
This version needs no app: the phone opens a web page served by this script.

  python pocketmouse.py            # then open the printed link on your phone

Only the Python standard library is required on Windows.
  - `pip install cryptography`  enables HTTPS (needed for motion sensors on phones)
  - `pip install qrcode`        prints a QR code in the terminal
  - `pip install pynput`        required on macOS / Linux for mouse control
"""
import argparse
import base64
import hashlib
import json
import mimetypes
import secrets
import socket
import ssl
import struct
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import os

HERE = Path(__file__).resolve().parent
# PyInstaller unpacks bundled files to a temp folder (sys._MEIPASS).
STATIC = Path(getattr(sys, "_MEIPASS", HERE)) / "static"
# Keep the token + certificate somewhere permanent, so the phone's saved link
# and accepted certificate keep working between runs.
STATE_DIR = Path(os.environ.get("APPDATA") or Path.home() / ".config") / "PocketMouse"

# A windowed .exe has no console: make print() harmless.
if sys.stdout is None:
    sys.stdout = sys.stderr = open(os.devnull, "w")
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


# --------------------------------------------------------------------------
# Input backends
# --------------------------------------------------------------------------
class Backend:
    """Sub-pixel accumulating wrapper around a platform input driver."""

    def __init__(self):
        self._ax = self._ay = 0.0
        self._sx = self._sy = 0.0
        self.lock = threading.Lock()

    def move(self, dx, dy):
        with self.lock:
            self._ax += dx
            self._ay += dy
            ix, iy = int(self._ax), int(self._ay)
            if ix or iy:
                self._ax -= ix
                self._ay -= iy
                self._move(ix, iy)

    def scroll(self, dy, dx):
        """dy/dx in wheel units (120 = one notch). Positive dy scrolls up."""
        with self.lock:
            self._sy += dy
            self._sx += dx
            iy, ix = int(self._sy), int(self._sx)
            if iy or ix:
                self._sy -= iy
                self._sx -= ix
                self._scroll(iy, ix)


class WindowsBackend(Backend):
    def __init__(self):
        super().__init__()
        import ctypes
        from ctypes import wintypes

        self.ct = ctypes
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            try:
                ctypes.windll.user32.SetProcessDPIAware()
            except Exception:
                pass
        self.u = ctypes.windll.user32
        ULONG_PTR = ctypes.c_size_t

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG),
                        ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                        ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
                        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
                        ("dwExtraInfo", ULONG_PTR)]

        class HARDWAREINPUT(ctypes.Structure):
            _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD),
                        ("wParamH", wintypes.WORD)]

        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

        class INPUT(ctypes.Structure):
            _fields_ = [("type", wintypes.DWORD), ("u", _U)]

        self.MOUSEINPUT, self.KEYBDINPUT, self.INPUT = MOUSEINPUT, KEYBDINPUT, INPUT
        self.POINT = wintypes.POINT

    # -- helpers
    def _send(self, *inputs):
        arr = (self.INPUT * len(inputs))(*inputs)
        self.u.SendInput(len(inputs), arr, self.ct.sizeof(self.INPUT))

    def _mouse(self, flags, data=0, dx=0, dy=0):
        i = self.INPUT(type=0)
        i.u.mi = self.MOUSEINPUT(dx, dy, data & 0xFFFFFFFF, flags, 0, 0)
        return i

    def _key(self, vk=0, scan=0, flags=0):
        i = self.INPUT(type=1)
        i.u.ki = self.KEYBDINPUT(vk, scan, flags, 0, 0)
        return i

    # -- mouse
    def _move(self, ix, iy):
        # Absolute positioning avoids Windows pointer acceleration, so the
        # phone's own curve is the only one applied; still a real input event.
        p = self.POINT()
        self.u.GetCursorPos(self.ct.byref(p))
        vx, vy = self.u.GetSystemMetrics(76), self.u.GetSystemMetrics(77)
        vw, vh = self.u.GetSystemMetrics(78), self.u.GetSystemMetrics(79)
        x = min(max(p.x + ix, vx), vx + vw - 1)
        y = min(max(p.y + iy, vy), vy + vh - 1)
        nx = round((x - vx) * 65535 / max(vw - 1, 1))
        ny = round((y - vy) * 65535 / max(vh - 1, 1))
        self._send(self._mouse(0x0001 | 0x8000 | 0x4000, 0, nx, ny))

    def center(self):
        w, h = self.u.GetSystemMetrics(0), self.u.GetSystemMetrics(1)
        self.u.SetCursorPos(w // 2, h // 2)

    _BTN = {"l": (0x0002, 0x0004), "r": (0x0008, 0x0010), "m": (0x0020, 0x0040)}

    def button(self, b, down):
        self._send(self._mouse(self._BTN[b][0 if down else 1]))

    def _scroll(self, iy, ix):
        if iy:
            self._send(self._mouse(0x0800, iy))
        if ix:
            self._send(self._mouse(0x1000, ix))

    # -- keyboard
    _VK = {"enter": 0x0D, "backspace": 0x08, "tab": 0x09, "esc": 0x1B,
           "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
           "delete": 0x2E, "home": 0x24, "end": 0x23, "win": 0x5B,
           "volup": 0xAF, "voldown": 0xAE, "mute": 0xAD, "play": 0xB3,
           "next": 0xB0, "prev": 0xB1, "space": 0x20}

    def key(self, name):
        vk = self._VK.get(name)
        if vk:
            ext = 0x1 if name in ("left", "up", "right", "down", "delete", "home", "end", "win") else 0
            self._send(self._key(vk, 0, ext), self._key(vk, 0, ext | 0x2))

    def text(self, s):
        data = s.encode("utf-16-le")
        units = struct.unpack("<%dH" % (len(data) // 2), data)
        seq = []
        for u in units:
            seq.append(self._key(0, u, 0x4))
            seq.append(self._key(0, u, 0x4 | 0x2))
        if seq:
            self._send(*seq)


class PynputBackend(Backend):
    def __init__(self):
        super().__init__()
        from pynput import keyboard, mouse

        self.m, self.k = mouse.Controller(), keyboard.Controller()
        self.Btn, self.Key = mouse.Button, keyboard.Key

    def _move(self, ix, iy):
        self.m.move(ix, iy)

    def center(self):
        pass

    def button(self, b, down):
        btn = {"l": self.Btn.left, "r": self.Btn.right, "m": self.Btn.middle}[b]
        (self.m.press if down else self.m.release)(btn)

    def _scroll(self, iy, ix):
        self.m.scroll(ix / 120, iy / 120)

    def key(self, name):
        K = self.Key
        table = {"enter": K.enter, "backspace": K.backspace, "tab": K.tab, "esc": K.esc,
                 "left": K.left, "up": K.up, "right": K.right, "down": K.down,
                 "delete": K.delete, "home": K.home, "end": K.end, "win": K.cmd,
                 "space": K.space, "volup": getattr(K, "media_volume_up", None),
                 "voldown": getattr(K, "media_volume_down", None),
                 "mute": getattr(K, "media_volume_mute", None),
                 "play": getattr(K, "media_play_pause", None),
                 "next": getattr(K, "media_next", None),
                 "prev": getattr(K, "media_previous", None)}
        k = table.get(name)
        if k is not None:
            self.k.tap(k)

    def text(self, s):
        self.k.type(s)


def make_backend():
    if sys.platform == "win32":
        return WindowsBackend()
    try:
        return PynputBackend()
    except ImportError:
        sys.exit("[pocketmouse] On this OS run:  pip install pynput")


# --------------------------------------------------------------------------
# Minimal WebSocket (RFC 6455) - text frames only, enough for this protocol
# --------------------------------------------------------------------------
def ws_read(rf):
    head = rf.read(2)
    if len(head) < 2:
        return None
    op = head[0] & 0x0F
    n = head[1] & 0x7F
    if n == 126:
        n = struct.unpack(">H", rf.read(2))[0]
    elif n == 127:
        n = struct.unpack(">Q", rf.read(8))[0]
    if n > 1 << 16:
        return None
    mask = rf.read(4) if head[1] & 0x80 else b"\0\0\0\0"
    data = rf.read(n)
    if len(data) < n:
        return None
    if head[1] & 0x80:
        data = bytes(b ^ mask[i & 3] for i, b in enumerate(data))
    return op, data


def ws_write(wf, payload, op=1):
    n = len(payload)
    if n < 126:
        hdr = struct.pack(">BB", 0x80 | op, n)
    elif n < 65536:
        hdr = struct.pack(">BBH", 0x80 | op, 126, n)
    else:
        hdr = struct.pack(">BBQ", 0x80 | op, 127, n)
    wf.write(hdr + payload)


# --------------------------------------------------------------------------
# HTTP + WS server
# --------------------------------------------------------------------------
class Handler(BaseHTTPRequestHandler):
    server_version = "PocketMouse/1"
    protocol_version = "HTTP/1.1"
    backend = None
    token = ""
    clients = 0
    clients_lock = threading.Lock()

    def log_message(self, *a):
        pass

    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/ws":
            return self.websocket(url)
        rel = "index.html" if url.path in ("/", "") else url.path.lstrip("/")
        path = (STATIC / rel).resolve()
        if STATIC not in path.parents or not path.is_file():
            self.send_error(404)
            return
        body = path.read_bytes()
        ctype = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        if path.suffix == ".webmanifest":
            ctype = "application/manifest+json"
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(body)

    def websocket(self, url):
        key = self.headers.get("Sec-WebSocket-Key")
        if not key or self.headers.get("Upgrade", "").lower() != "websocket":
            self.send_error(400)
            return
        given = parse_qs(url.query).get("k", [""])[0]
        if not secrets.compare_digest(given, self.token):
            self.send_error(403, "Bad token - open the link printed by the server")
            return
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()
        self.send_response(101)
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()
        self.close_connection = True
        try:
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

        who = self.client_address[0]
        with Handler.clients_lock:
            Handler.clients += 1
        print(f"[pocketmouse] phone connected: {who}")
        held = set()
        try:
            while True:
                frame = ws_read(self.rfile)
                if frame is None:
                    break
                op, data = frame
                if op == 8:  # close
                    break
                if op == 9:  # ping
                    ws_write(self.wfile, data, 10)
                    continue
                if op != 1:
                    continue
                for line in data.decode("utf-8", "replace").split("\n"):
                    reply = self.run_command(line, held)
                    if reply:
                        ws_write(self.wfile, reply.encode())
        except (ConnectionError, OSError, ssl.SSLError):
            pass
        finally:
            for b in held:  # never leave a button stuck down
                try:
                    self.backend.button(b, False)
                except Exception:
                    pass
            with Handler.clients_lock:
                Handler.clients -= 1
            print(f"[pocketmouse] phone disconnected: {who}")

    def run_command(self, line, held):
        if not line:
            return None
        cmd, _, arg = line.partition(" ")
        be = self.backend
        try:
            if cmd == "m":
                dx, dy = arg.split()
                be.move(float(dx), float(dy))
            elif cmd in ("d", "u") and arg in ("l", "r", "m"):
                down = cmd == "d"
                if down != (arg in held):
                    be.button(arg, down)
                    (held.add if down else held.discard)(arg)
            elif cmd == "c" and arg in ("l", "r", "m"):
                be.button(arg, True)
                be.button(arg, False)
            elif cmd == "s":
                dy, dx = arg.split()
                be.scroll(float(dy), float(dx))
            elif cmd == "t":
                be.text(arg[:500])
            elif cmd == "k":
                be.key(arg)
            elif cmd == "center":
                be.center()
            elif cmd == "p":
                return "p " + arg[:32]
            elif cmd == "hello":
                return "hello " + json.dumps({"host": socket.gethostname()})
        except (ValueError, KeyError):
            pass
        return None


class Server(ThreadingHTTPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):
        # Phones that have not accepted the certificate yet just drop the
        # connection; only report real bugs.
        if not isinstance(sys.exc_info()[1], (OSError, ssl.SSLError)):
            super().handle_error(request, client_address)


# --------------------------------------------------------------------------
# Setup helpers
# --------------------------------------------------------------------------
def lan_ip():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))  # no packet is sent
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def load_token(renew):
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    f = STATE_DIR / "token"
    if f.exists() and not renew:
        return f.read_text().strip()
    tok = secrets.token_urlsafe(9)
    f.write_text(tok)
    return tok


def make_cert(ip):
    """Self-signed cert for the LAN IP (phones only expose motion sensors over HTTPS)."""
    try:
        import datetime
        import ipaddress

        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import NameOID
    except ImportError:
        return None
    crt, key = STATE_DIR / f"cert-{ip}.pem", STATE_DIR / f"key-{ip}.pem"
    if crt.exists() and key.exists():
        return crt, key
    k = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "PocketMouse")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (x509.CertificateBuilder()
            .subject_name(name).issuer_name(name).public_key(k.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - datetime.timedelta(days=1))
            .not_valid_after(now + datetime.timedelta(days=825))
            .add_extension(x509.SubjectAlternativeName(
                [x509.IPAddress(ipaddress.ip_address(ip)), x509.DNSName("localhost")]), False)
            .sign(k, hashes.SHA256()))
    crt.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    key.write_bytes(k.private_bytes(serialization.Encoding.PEM,
                                    serialization.PrivateFormat.PKCS8,
                                    serialization.NoEncryption()))
    return crt, key


def print_qr(url):
    try:
        import qrcode
    except ImportError:
        print("   (pip install qrcode  to get a scannable QR code here)")
        return
    qr = qrcode.QRCode(border=1)
    qr.add_data(url)
    qr.print_ascii(invert=True)


BG, PANEL, TEXT, DIM, ACCENT, OK = "#0b0d12", "#141821", "#e8ecf3", "#8a93a6", "#5b8cff", "#3ddc97"


def run_gui(url, httpd, scheme, error=None):
    """Small window with a QR code - the whole setup for a non-technical user."""
    import tkinter as tk

    root = tk.Tk()
    root.title("PocketMouse")
    root.configure(bg=BG, padx=28, pady=22)
    root.resizable(False, False)
    try:
        ico = Path(getattr(sys, "_MEIPASS", HERE)) / "pocketmouse.ico"
        if ico.exists():
            root.iconbitmap(str(ico))
    except tk.TclError:
        pass
    font = "Segoe UI" if sys.platform == "win32" else "Helvetica"
    tk.Label(root, text="PocketMouse", font=(font, 22, "bold"), fg=TEXT, bg=BG).pack()

    if error:
        tk.Label(root, text=error, font=(font, 11), fg="#ff5d6c", bg=BG, wraplength=340, justify="center").pack(pady=16)
        tk.Button(root, text="Close", command=root.destroy).pack()
        root.mainloop()
        return

    tk.Label(root, text="Scan with your phone's camera.\nYour phone must be on the same Wi-Fi.",
             font=(font, 11), fg=DIM, bg=BG, justify="center").pack(pady=(2, 14))

    try:
        import qrcode
        qr = qrcode.QRCode(border=3, error_correction=qrcode.constants.ERROR_CORRECT_M)
        qr.add_data(url)
        qr.make(fit=True)
        m = qr.get_matrix()
        cell = max(4, 264 // len(m))
        size = cell * len(m)
        cv = tk.Canvas(root, width=size, height=size, bg="white", highlightthickness=0)
        for y, row in enumerate(m):
            for x, on in enumerate(row):
                if on:
                    cv.create_rectangle(x * cell, y * cell, (x + 1) * cell, (y + 1) * cell, fill="black", width=0)
        cv.pack()
    except ImportError:
        pass

    link = tk.Entry(root, font=(font, 10), fg=TEXT, bg=PANEL, relief="flat", justify="center",
                    readonlybackground=PANEL, width=44)
    link.insert(0, url)
    link.configure(state="readonly")
    link.pack(pady=(14, 6), ipady=6)

    def copy():
        root.clipboard_clear()
        root.clipboard_append(url)
        copy_btn.configure(text="Copied!")
        root.after(1500, lambda: copy_btn.configure(text="Copy link"))
    copy_btn = tk.Button(root, text="Copy link", command=copy, relief="flat", bg=ACCENT, fg="white",
                         activebackground=ACCENT, activeforeground="white", font=(font, 10, "bold"), padx=14, pady=4)
    copy_btn.pack()

    status = tk.Label(root, text="", font=(font, 11, "bold"), fg=DIM, bg=BG)
    status.pack(pady=(14, 4))
    tip = ("First time only: your phone warns about the connection.\n"
           "iPhone: Show Details \u2192 visit this website.  Android: Advanced \u2192 Proceed.")
    if scheme != "https":
        tip = "Running without HTTPS: Touchpad mode only."
    tk.Label(root, text=tip, font=(font, 9), fg=DIM, bg=BG, justify="center").pack()

    def poll():
        n = Handler.clients
        status.configure(text=("\u25cf Phone connected" if n == 1 else f"\u25cf {n} phones connected") if n
                         else "\u25cb Waiting for your phone\u2026", fg=OK if n else DIM)
        root.after(500, poll)
    poll()

    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    root.mainloop()
    httpd.shutdown()


def main():
    ap = argparse.ArgumentParser(description="Use your phone as a mouse.")
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--nogui", action="store_true", help="terminal only, no window")
    ap.add_argument("--http", action="store_true", help="plain HTTP (touchpad only; no motion sensors)")
    ap.add_argument("--new-token", action="store_true", help="invalidate old phone links")
    args = ap.parse_args()

    Handler.backend = make_backend()
    Handler.token = load_token(args.new_token)
    ip = lan_ip()

    gui = not args.nogui
    if gui:
        try:
            import tkinter  # noqa: F401
        except ImportError:
            gui = False

    try:
        httpd = Server(("0.0.0.0", args.port), Handler)
    except OSError:
        msg = (f"Port {args.port} is busy - PocketMouse is probably already running.\n"
               "Close the other PocketMouse window and try again.")
        if gui:
            return run_gui("", None, "", error=msg)
        sys.exit("[pocketmouse] " + msg)
    scheme = "http"
    if not args.http:
        pair = make_cert(ip)
        if pair:
            ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ctx.load_cert_chain(*map(str, pair))
            # Handshake lazily in the per-client thread so one stalled phone
            # can't block the accept loop.
            httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True,
                                           do_handshake_on_connect=False)
            scheme = "https"
        else:
            print("[pocketmouse] `pip install cryptography` to enable HTTPS - without it,")
            print("         Air/Tilt modes won't work (phones block motion sensors on HTTP).")

    url = f"{scheme}://{ip}:{args.port}/?k={Handler.token}"
    if gui:
        return run_gui(url, httpd, scheme)
    print()
    print("  POCKETMOUSE - phone mouse")
    print("  Open this on your phone (same Wi-Fi):")
    print(f"\n   {url}\n")
    print_qr(url)
    if scheme == "https":
        print("  First time: the phone warns about the certificate -> Advanced -> Proceed.")
    print("  If it won't load, allow Python through Windows Firewall (Private networks).")
    print("  Ctrl+C to stop.\n")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n[pocketmouse] bye")


if __name__ == "__main__":
    main()
