"""olk-mcp: OmniLink as tools for AI agents, over the Model Context Protocol.

Any MCP client (Claude Code, Claude Desktop, Cursor, others) can start this
over stdio and use the paired phone: send files and links, open WhatsApp
drafts, pull photos, receive what the phone shares, ring it, send an SMS.

Deliberately NOT exposed: pairing, unpairing, remote input, agent-task and
presence-lock settings. An agent can use a phone the person has paired, but
can never change what that phone trusts.

Standard library only (plus PyGObject through core). Newline-delimited
JSON-RPC 2.0 on stdin/stdout; logs go to stderr.
"""

from __future__ import annotations

import json
import sys
import traceback

from . import __version__
from . import approve
from . import core
from .core import BridgeError

PROTOCOL = "2025-06-18"

DEVICE = {
    "type": "string",
    "description": "Phone name or id prefix. Omit to use the only connected phone.",
}


def _tool(name, description, props=None, required=None, *, read_only=False,
          destructive=False, open_world=True):
    schema = {"type": "object", "properties": {"device": DEVICE, **(props or {})}}
    if required:
        schema["required"] = required
    return {
        "name": name,
        "description": description,
        "inputSchema": schema,
        "annotations": {
            "readOnlyHint": read_only,
            "destructiveHint": destructive,
            "openWorldHint": open_world,
        },
    }


TOOLS = [
    _tool("phone_devices", "List phones paired with this computer through OmniLink and whether each is connected now.",
          read_only=True, open_world=False),
    _tool("phone_status", "Battery, clipboard sync and live streams (mic, camera, screen) of a phone.",
          read_only=True, open_world=False),
    _tool("phone_send_file",
          "Send a file from this computer to the phone. The path must be absolute. Waits until the transfer ends "
          "and reports success. Use it to hand the person a document, image, or export on their phone.",
          {"path": {"type": "string", "description": "Absolute path of the file to send"},
           "wait_seconds": {"type": "number", "description": "How long to wait for the transfer (default 300)"}},
          ["path"]),
    _tool("phone_send_screenshot", "Send the newest screenshot taken on this computer to the phone."),
    _tool("phone_send_text",
          "Put text on this computer's clipboard so OmniLink clipboard sync carries it to the phone's clipboard. "
          "It replaces whatever this computer's clipboard held. Only works while clipboard sync is on; for "
          "anything important, write it to a file and use phone_send_file.",
          {"text": {"type": "string"}}, ["text"]),
    _tool("phone_open_link",
          "Offer an http(s) link on the phone, which opens it in the matching app when the person taps it. "
          "Deep links work: https://wa.me/..., YouTube, Maps, Play Store, any app's web link.",
          {"url": {"type": "string"}}, ["url"]),
    _tool("phone_whatsapp_draft",
          "Open WhatsApp on the phone with a message already typed in. Nothing is sent: the person reviews it "
          "and presses send. Give a number to open that chat, or none to choose a chat on the phone.",
          {"text": {"type": "string"},
           "number": {"type": "string", "description": "International format, digits only, e.g. 260971234567"}},
          ["text"]),
    _tool("phone_open_maps", "Open a place, address or directions search in maps on the phone.",
          {"query": {"type": "string"}}, ["query"]),
    _tool("phone_send_sms",
          "Send an SMS from the phone's own number. This sends a real message that cannot be recalled: only "
          "call it for a number and text the person asked for. They are shown both on this computer and must "
          "press Send within a minute; otherwise nothing is sent. If it is refused, do not retry.",
          {"number": {"type": "string"}, "text": {"type": "string"}}, ["number", "text"], destructive=True),
    _tool("phone_ring", "Ring the phone at full volume to find it, or stop the ringing.",
          {"stop": {"type": "boolean", "description": "true stops the ringing"}}),
    _tool("phone_list_photos",
          "List the phone's photos, newest first, with id, name, time taken and a local thumbnail path "
          "(an image file you can read).",
          {"limit": {"type": "integer", "description": "1-60, default 20"},
           "before": {"type": "integer", "description": "Photo id to page from (0 = newest)"}},
          read_only=True),
    _tool("phone_fetch_photo",
          "Copy a full-size photo from the phone to this computer (id from phone_list_photos). Returns the local path.",
          {"photo_id": {"type": "integer"}}, ["photo_id"]),
    _tool("phone_wait_for_share",
          "Wait for the person to share something from the phone to this computer (a file via the share sheet, "
          "or clipboard text) and return it: a file path or the text. Ask them to share first, then call this.",
          {"timeout_seconds": {"type": "number", "description": "Default 120, max 600"}},
          read_only=True),
    _tool("phone_recent_files",
          "Files that arrived recently in the download and photo folders, where OmniLink puts what the phone sends. "
          "May include other downloads.",
          {"minutes": {"type": "integer", "description": "Look-back window, default 60"}},
          read_only=True, open_world=False),
]


def _dev(a):
    return core.pick_device(a.get("device"))


def run_tool(name: str, a: dict, sms_approved: bool = False):
    """Run one tool. An SMS is asked about on the desktop, unless the caller
    already has the person's yes to this number and text (`sms_approved`)."""
    if name == "phone_devices":
        return [d.__dict__ for d in core.devices()]
    if name == "phone_status":
        return core.status(_dev(a))
    if name == "phone_send_file":
        return core.send_file(_dev(a), a["path"], wait=float(a.get("wait_seconds", 300)))
    if name == "phone_send_screenshot":
        return core.send_screenshot(_dev(a))
    if name == "phone_send_text":
        return core.send_text(_dev(a), a["text"])
    if name == "phone_open_link":
        core.send_link(_dev(a), a["url"])
        return {"offered": a["url"], "note": "the person taps it on the phone to open it"}
    if name == "phone_whatsapp_draft":
        url = core.whatsapp_link(a["text"], a.get("number"))
        core.send_link(_dev(a), url)
        return {"offered": url, "note": "WhatsApp opens with the text typed in; the person presses send"}
    if name == "phone_open_maps":
        url = core.maps_link(a["query"])
        core.send_link(_dev(a), url)
        return {"offered": url}
    if name == "phone_send_sms":
        dev, number, text = _dev(a), str(a["number"]), str(a["text"])
        core.need_connected(dev)
        if not sms_approved and not approve.sms(dev.name, number, text):
            raise BridgeError("Not sent: nobody at the computer approved this SMS. Do not retry it; "
                              "offer a draft the person can send instead.")
        core.send_sms(dev, number, text)
        return {"sent": True, "to": number}
    if name == "phone_ring":
        stop = bool(a.get("stop"))
        core.ring(_dev(a), stop=stop)
        return {"ringing": not stop}
    if name == "phone_list_photos":
        return core.photos(_dev(a), limit=int(a.get("limit", 20)), before=int(a.get("before", 0)))
    if name == "phone_fetch_photo":
        return core.fetch_photo(_dev(a), int(a["photo_id"]))
    if name == "phone_wait_for_share":
        dev = core.pick_device(a["device"]) if a.get("device") else None
        return core.wait_inbox(dev, timeout=min(float(a.get("timeout_seconds", 120)), 600))
    if name == "phone_recent_files":
        return core.recent_files(minutes=int(a.get("minutes", 60)))
    raise BridgeError(f"unknown tool {name}")


def handle(msg: dict) -> dict | None:
    method, mid = msg.get("method"), msg.get("id")
    if mid is None:  # notification
        return None

    def ok(result):
        return {"jsonrpc": "2.0", "id": mid, "result": result}

    if method == "initialize":
        client_ver = (msg.get("params") or {}).get("protocolVersion") or PROTOCOL
        return ok({
            "protocolVersion": client_ver,
            "capabilities": {"tools": {"listChanged": False}},
            "serverInfo": {"name": "omnilink", "version": __version__},
            "instructions": (
                "Tools for the person's own phone, paired through OmniLink. Prefer drafts the person "
                "finishes (WhatsApp drafts, links) over sending on their behalf. An SMS is sent only "
                "after they press Send on this computer. To get something from the phone, ask them to "
                "share it, then call phone_wait_for_share."
            ),
        })
    if method == "ping":
        return ok({})
    if method == "tools/list":
        return ok({"tools": TOOLS})
    if method == "tools/call":
        p = msg.get("params") or {}
        try:
            result = run_tool(p.get("name", ""), p.get("arguments") or {})
            failed = isinstance(result, dict) and result.get("ok") is False
            return ok({"content": [{"type": "text", "text": json.dumps(result, indent=2, default=str)}],
                       "isError": failed})
        except BridgeError as e:
            return ok({"content": [{"type": "text", "text": str(e)}], "isError": True})
        except (KeyError, ValueError, TypeError) as e:
            return ok({"content": [{"type": "text", "text": f"bad arguments: {e}"}], "isError": True})
    return {"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": f"method not found: {method}"}}


def main() -> None:
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except json.JSONDecodeError:
            continue
        try:
            reply = handle(msg)
        except Exception:  # never let one bad call kill the server
            traceback.print_exc(file=sys.stderr)
            reply = {"jsonrpc": "2.0", "id": msg.get("id"),
                     "error": {"code": -32603, "message": "internal error"}}
        if reply is not None:
            sys.stdout.write(json.dumps(reply) + "\n")
            sys.stdout.flush()


if __name__ == "__main__":
    main()
