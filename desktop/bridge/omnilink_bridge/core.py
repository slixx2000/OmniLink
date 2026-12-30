"""Core of omnilink-bridge: a thin client for the OmniLink desktop daemon.

Talks to omnilinkd over the session D-Bus (dev.omnilink.Daemon1) and adds the
pieces the daemon leaves to its callers: picking a device, waiting for a
transfer to finish, finding the file a phone sent, and text via the clipboard.

Used by the `olk` CLI and the `olk-mcp` agent server. Standard library plus
PyGObject (gi), which ships with GNOME/GTK desktops.
"""

from __future__ import annotations

import shutil
import subprocess
import time
import urllib.parse
from dataclasses import dataclass
from pathlib import Path

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

BUS_NAME = "dev.omnilink.Daemon"
OBJ_PATH = "/dev/omnilink/Daemon"
IFACE = "dev.omnilink.Daemon1"
CALL_TIMEOUT_MS = 45_000  # SendSms may take up to 40 s on the daemon side


class BridgeError(Exception):
    """A failure worth showing to a person as is."""


@dataclass
class Device:
    id: str
    name: str
    connected: bool

    def short(self) -> str:
        return self.id[:8]


# ---------------------------------------------------------------- D-Bus ----

_bus: Gio.DBusConnection | None = None


def bus() -> Gio.DBusConnection:
    global _bus
    if _bus is None:
        try:
            _bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        except GLib.Error as e:
            raise BridgeError(f"no session bus: {e.message}") from e
    return _bus


def _clean(err: GLib.Error) -> str:
    msg = err.message
    # "GDBus.Error:org.freedesktop.DBus.Error.InvalidArgs: not connected"
    if msg.startswith("GDBus.Error:") and ": " in msg:
        msg = msg.split(": ", 1)[1]
    if "ServiceUnknown" in err.message or "was not provided" in msg:
        return "the OmniLink daemon is not running (start omnilinkd)"
    return msg


def call(method: str, sig: str | None = None, *args, reply: str | None = None):
    params = GLib.Variant(f"({sig})", args) if sig else None
    rtype = GLib.VariantType(f"({reply})") if reply else None
    try:
        res = bus().call_sync(
            BUS_NAME, OBJ_PATH, IFACE, method, params, rtype,
            Gio.DBusCallFlags.NONE, CALL_TIMEOUT_MS, None,
        )
    except GLib.Error as e:
        raise BridgeError(_clean(e)) from e
    if res is None:
        return None
    out = res.unpack()
    return out[0] if len(out) == 1 else out


def prop(name: str):
    try:
        res = bus().call_sync(
            BUS_NAME, OBJ_PATH, "org.freedesktop.DBus.Properties", "Get",
            GLib.Variant("(ss)", (IFACE, name)), GLib.VariantType("(v)"),
            Gio.DBusCallFlags.NONE, 5000, None,
        )
    except GLib.Error as e:
        raise BridgeError(_clean(e)) from e
    return res.unpack()[0]


class SignalWaiter:
    """Subscribe before acting, then wait for a matching signal.

    Subscribing first avoids missing a signal that fires before the wait.
    """

    def __init__(self, names: list[str]):
        self.names = set(names)
        self.events: list[tuple[str, tuple]] = []
        self._subs = [
            bus().signal_subscribe(
                BUS_NAME, IFACE, n, OBJ_PATH, None,
                Gio.DBusSignalFlags.NONE, self._on, None,
            )
            for n in names
        ]

    def _on(self, _conn, _sender, _path, _iface, name, params, _data):
        self.events.append((name, params.unpack()))

    def wait(self, match, timeout: float) -> tuple[str, tuple] | None:
        """Pump the main context until `match(name, args)` is true."""
        ctx = GLib.MainContext.default()
        deadline = time.monotonic() + timeout
        seen = 0
        while True:
            while seen < len(self.events):
                ev = self.events[seen]
                seen += 1
                if match(*ev):
                    return ev
            if time.monotonic() >= deadline:
                return None
            ctx.iteration(False)
            time.sleep(0.02)

    def close(self):
        for s in self._subs:
            bus().signal_unsubscribe(s)
        self._subs = []

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()


# -------------------------------------------------------------- devices ----


def devices() -> list[Device]:
    return [Device(i, n, c) for (i, n, c) in call("Devices", reply="a(ssb)")]


def pick_device(want: str | None = None) -> Device:
    """The device named or id-prefixed by `want`, else the only connected one."""
    devs = devices()
    if not devs:
        raise BridgeError("no paired devices; pair a phone in the OmniLink app first")
    if want:
        w = want.lower()
        hits = [d for d in devs if d.id.lower().startswith(w) or d.name.lower() == w]
        if not hits:
            hits = [d for d in devs if w in d.name.lower()]
        if len(hits) != 1:
            names = ", ".join(f"{d.name} ({d.short()})" for d in devs)
            raise BridgeError(f"no single device matches '{want}'; paired: {names}")
        return hits[0]
    live = [d for d in devs if d.connected]
    if len(live) == 1:
        return live[0]
    if not live:
        raise BridgeError(
            "no phone is connected; open OmniLink on the phone and check it is on the same network"
        )
    names = ", ".join(f"{d.name} ({d.short()})" for d in live)
    raise BridgeError(f"several phones connected, choose one with --device: {names}")


def need_connected(d: Device) -> None:
    if not d.connected:
        raise BridgeError(f"{d.name} is paired but not connected right now")


def status(d: Device) -> dict:
    known, pct, charging = call("Battery", "s", d.id, reply="bub")
    st = {
        "id": d.id,
        "name": d.name,
        "connected": d.connected,
        "battery": {"percent": pct, "charging": charging} if known else None,
        "clipboard_sync": call("Clipboard", "s", d.id, reply="b"),
        "streaming": {
            "microphone": call("Microphone", "s", d.id, reply="b"),
            "camera": call("Camera", "s", d.id, reply="b"),
            "screen": call("Screen", "s", d.id, reply="b"),
        },
    }
    try:
        st["permissions"] = {
            "remote_input": call("RemoteInput", "s", d.id, reply="b"),
            "agent_tasks": call("AgentTasks", "s", d.id, reply="b"),
            "presence_lock": call("PresenceLock", "s", d.id, reply="b"),
        }
    except BridgeError:
        pass
    return st


def computer() -> dict:
    return {"name": prop("Name"), "id": prop("Id"), "pairing": prop("Pairing")}


# ------------------------------------------------------------ transfers ----


def _wait_transfer(w: SignalWaiter, transfer_id: str | None, dev: Device, timeout: float):
    def match(name, args):
        if name != "TransferEnded":
            return False
        tid, did = args[0], args[1]
        return tid == transfer_id if transfer_id else did == dev.id

    ev = w.wait(match, timeout)
    if ev is None:
        return {"done": False, "error": f"still running after {int(timeout)} s"}
    _, (tid, _did, ok, error) = ev
    return {"done": True, "ok": ok, "transfer": tid, "error": error or None}


def send_file(d: Device, path: str, wait: float = 300) -> dict:
    need_connected(d)
    p = Path(path).expanduser().resolve()
    if not p.is_file():
        raise BridgeError(f"not a readable file: {p}")
    with SignalWaiter(["TransferEnded"]) as w:
        tid = call("SendFile", "ss", d.id, str(p), reply="s")
        res = {"file": str(p), "bytes": p.stat().st_size, "transfer": tid}
        if wait > 0:
            res.update(_wait_transfer(w, tid, d, wait))
    return res


def send_screenshot(d: Device, wait: float = 120) -> dict:
    need_connected(d)
    with SignalWaiter(["TransferEnded"]) as w:
        tid = call("SendScreenshot", "s", d.id, reply="s")
        res = {"transfer": tid}
        if wait > 0:
            res.update(_wait_transfer(w, tid, d, wait))
    return res


def cancel(transfer_id: str) -> None:
    call("CancelTransfer", "s", transfer_id)


# ------------------------------------------------------------- outbound ----


def send_link(d: Device, url: str) -> None:
    need_connected(d)
    if not url.startswith(("http://", "https://")):
        raise BridgeError("only http(s) links can be sent")
    call("SendLink", "ss", d.id, url)


def whatsapp_link(text: str, number: str | None = None) -> str:
    """A wa.me link that opens WhatsApp with `text` typed in, not sent."""
    num = "".join(ch for ch in (number or "") if ch.isdigit())
    return f"https://wa.me/{num}?text={urllib.parse.quote(text)}"


def maps_link(query: str) -> str:
    return "https://www.google.com/maps/search/?api=1&query=" + urllib.parse.quote(query)


def send_sms(d: Device, number: str, text: str) -> None:
    need_connected(d)
    call("SendSms", "sss", d.id, number, text)


def ring(d: Device, stop: bool = False) -> None:
    need_connected(d)
    call("StopRinging" if stop else "Ring", "s", d.id)


def send_text(d: Device, text: str) -> dict:
    """Put text on this computer's clipboard; clipboard sync carries it over."""
    if not shutil.which("wl-copy"):
        raise BridgeError("wl-copy not found (install wl-clipboard)")
    subprocess.run(["wl-copy"], input=text.encode(), check=True)
    sync = call("Clipboard", "s", d.id, reply="b") if d.connected else False
    return {
        "copied": True,
        "clipboard_sync": sync,
        "note": None if sync else "clipboard sync is off or the phone is not connected; "
        "turn it on in the phone app, or use send_file for a reliable copy",
    }


# ------------------------------------------------------------- inbound ----


def download_dir() -> Path:
    return Path(_xdg("XDG_DOWNLOAD_DIR") or Path.home() / "Downloads")


def photo_dir() -> Path:
    return Path(_xdg("XDG_PICTURES_DIR") or Path.home() / "Pictures") / "OmniLink"


def _xdg(key: str) -> str | None:
    try:
        out = subprocess.run(["xdg-user-dir", key.removeprefix("XDG_").removesuffix("_DIR")],
                             capture_output=True, text=True, timeout=3).stdout.strip()
        if out and out != str(Path.home()):
            return out
    except (OSError, subprocess.TimeoutExpired):
        pass
    return None


def _newest(folder: Path, since: float) -> Path | None:
    if not folder.is_dir():
        return None
    files = [p for p in folder.iterdir() if p.is_file() and p.stat().st_mtime >= since - 1]
    return max(files, key=lambda p: p.stat().st_mtime) if files else None


def photos(d: Device, limit: int = 20, before: int = 0) -> list[dict]:
    need_connected(d)
    rows = call("Photos", "sxu", d.id, before, min(max(limit, 1), 60), reply="a(xsxts)")
    return [
        {
            "id": pid,
            "name": name,
            "taken": time.strftime("%Y-%m-%d %H:%M", time.localtime(ms / 1000)),
            "bytes": size,
            "thumbnail": thumb or None,
        }
        for (pid, name, ms, size, thumb) in rows
    ]


def fetch_photo(d: Device, photo_id: int, wait: float = 180) -> dict:
    need_connected(d)
    start = time.time()
    with SignalWaiter(["TransferEnded"]) as w:
        call("FetchPhoto", "sx", d.id, photo_id)
        res = _wait_transfer(w, None, d, wait)
    if res.get("ok"):
        res["path"] = str(_newest(photo_dir(), start) or "")
    return res


def wait_inbox(d: Device | None, timeout: float = 120) -> dict:
    """Wait for the next file or clipboard text the phone sends here."""
    start = time.time()
    with SignalWaiter(["FileReceived", "ClipboardReceived"]) as w:
        ev = w.wait(lambda n, a: d is None or a[0] == d.id, timeout)
    if ev is None:
        return {"received": None, "note": f"nothing arrived in {int(timeout)} s"}
    name, args = ev
    if name == "FileReceived":
        f = _newest(download_dir(), start) or _newest(photo_dir(), start)
        return {"received": "file", "from": args[0], "path": str(f) if f else None}
    text = subprocess.run(["wl-paste", "--no-newline"], capture_output=True,
                          text=True, timeout=5).stdout if shutil.which("wl-paste") else None
    return {"received": "clipboard", "from": args[0], "text": text}


def recent_files(minutes: int = 60, limit: int = 20) -> list[dict]:
    """Files in the download and photo folders changed in the last `minutes`.

    OmniLink does not tag files by sender, so this may include other downloads.
    """
    since = time.time() - minutes * 60
    out = []
    for folder in (download_dir(), photo_dir()):
        if folder.is_dir():
            for p in folder.iterdir():
                if p.is_file() and p.stat().st_mtime >= since:
                    out.append(p)
    out.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return [
        {"path": str(p), "bytes": p.stat().st_size,
         "modified": time.strftime("%Y-%m-%d %H:%M", time.localtime(p.stat().st_mtime))}
        for p in out[:limit]
    ]

