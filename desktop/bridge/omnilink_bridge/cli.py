"""olk: control a paired phone through OmniLink from the terminal.

Every command takes --device (name or id prefix; defaults to the only
connected phone) and --json (machine-readable output for scripts and agents).
"""

from __future__ import annotations

import argparse
import getpass
import json
import shlex
import sys

from . import __version__
from . import brains, core, mcp_client
from .brains import BrainError
from .core import BridgeError


def _out(args, data, text: str | None = None) -> None:
    if args.json:
        print(json.dumps(data, indent=2, default=str))
    elif text is not None:
        print(text)
    elif isinstance(data, (dict, list)):
        print(json.dumps(data, indent=2, default=str))
    elif data is not None:
        print(data)


def _transfer_text(res: dict, what: str) -> str:
    if not res.get("done", True):
        return f"{what}: started, {res.get('error')} (transfer {res.get('transfer')})"
    if res.get("ok") is False:
        return f"{what}: FAILED - {res.get('error')}"
    return f"{what}: sent"


def cmd_devices(args):
    devs = core.devices()
    _out(args, [d.__dict__ for d in devs],
         "\n".join(f"{'*' if d.connected else ' '} {d.name:<20} {d.short()}  "
                   f"{'connected' if d.connected else 'offline'}" for d in devs)
         or "no paired devices")


def cmd_status(args):
    d = core.pick_device(args.device)
    st = core.status(d)
    st["computer"] = core.computer()
    if args.json:
        return _out(args, st)
    b = st["battery"]
    lines = [
        f"{d.name} ({d.short()}): {'connected' if d.connected else 'offline'}",
        f"  battery:   {str(b['percent']) + '%' + (' charging' if b['charging'] else '') if b else 'unknown'}",
        f"  clipboard: {'sync on' if st['clipboard_sync'] else 'sync off'}",
        "  streaming: " + (", ".join(k for k, v in st["streaming"].items() if v) or "nothing"),
        f"  computer:  {st['computer']['name']}",
    ]
    print("\n".join(lines))


def cmd_send(args):
    d = core.pick_device(args.device)
    results = [core.send_file(d, f, wait=0 if args.no_wait else args.timeout) for f in args.files]
    _out(args, results, "\n".join(_transfer_text(r, r["file"]) for r in results))
    if any(r.get("ok") is False for r in results):
        sys.exit(1)


def cmd_screenshot(args):
    d = core.pick_device(args.device)
    r = core.send_screenshot(d, wait=args.timeout)
    _out(args, r, _transfer_text(r, "newest screenshot"))


def cmd_text(args):
    d = core.pick_device(args.device)
    text = " ".join(args.text) if args.text else sys.stdin.read()
    r = core.send_text(d, text)
    _out(args, r, "copied; it reaches the phone through clipboard sync"
         if r["clipboard_sync"] else "copied here, but " + r["note"])


def cmd_link(args):
    d = core.pick_device(args.device)
    core.send_link(d, args.url)
    _out(args, {"sent": args.url}, f"link offered on {d.name}")


def cmd_whatsapp(args):
    d = core.pick_device(args.device)
    url = core.whatsapp_link(" ".join(args.text), args.to)
    core.send_link(d, url)
    _out(args, {"sent": url},
         f"WhatsApp draft offered on {d.name}; tap it, then press send there")


def cmd_maps(args):
    d = core.pick_device(args.device)
    url = core.maps_link(" ".join(args.query))
    core.send_link(d, url)
    _out(args, {"sent": url}, f"map offered on {d.name}")


def cmd_sms(args):
    d = core.pick_device(args.device)
    text = " ".join(args.text)
    if not args.yes:
        if not sys.stdin.isatty():
            raise BridgeError("refusing to send an SMS without --yes when not interactive")
        ans = input(f"Send SMS to {args.number} from {d.name}?\n  {text}\n[y/N] ")
        if ans.strip().lower() not in ("y", "yes"):
            return print("not sent")
    core.send_sms(d, args.number, text)
    _out(args, {"sent": True, "to": args.number}, f"SMS sent to {args.number}")


def cmd_ring(args):
    d = core.pick_device(args.device)
    core.ring(d, stop=args.stop)
    _out(args, {"ringing": not args.stop}, "stopped" if args.stop else f"{d.name} is ringing")


def cmd_photos(args):
    d = core.pick_device(args.device)
    rows = core.photos(d, limit=args.limit, before=args.before)
    _out(args, rows, "\n".join(f"{r['id']:>10}  {r['taken']}  {r['bytes'] // 1024:>6} KB  {r['name']}"
                              for r in rows) or "no photos")


def cmd_fetch(args):
    d = core.pick_device(args.device)
    r = core.fetch_photo(d, args.photo_id, wait=args.timeout)
    _out(args, r, f"saved to {r['path']}" if r.get("ok") else f"FAILED - {r.get('error')}")


def cmd_inbox(args):
    d = core.pick_device(args.device) if args.device else None
    r = core.wait_inbox(d, timeout=args.timeout)
    if args.json:
        return _out(args, r)
    if r["received"] == "file":
        print(f"file: {r['path']}")
    elif r["received"] == "clipboard":
        print(r["text"] or "")
    else:
        print(r["note"])
        sys.exit(2)


def cmd_recent(args):
    rows = core.recent_files(minutes=args.minutes, limit=args.limit)
    _out(args, rows, "\n".join(f"{r['modified']}  {r['path']}" for r in rows) or "nothing recent")


def cmd_cancel(args):
    core.cancel(args.transfer)
    _out(args, {"cancelled": args.transfer}, "cancelled")


def cmd_watch(args):
    names = ["DevicesChanged", "FileReceived", "ClipboardReceived", "LinkOpened",
             "TransferEnded", "BatteryChanged", "PairingRequested"]
    w = core.SignalWaiter(names)
    print("watching OmniLink events (Ctrl+C to stop)", file=sys.stderr)
    try:
        while True:
            ev = w.wait(lambda n, a: True, timeout=3600)
            if ev:
                name, a = ev
                w.events.clear()
                print(json.dumps({"event": name, "args": list(a)}) if args.json
                      else f"{name} {' '.join(map(str, a))}", flush=True)
    except KeyboardInterrupt:
        pass
    finally:
        w.close()


def cmd_brain_add(args):
    key = None
    if args.store_key:
        key = (getpass.getpass(f"API key for {args.name} (hidden): ") if sys.stdin.isatty()
               else sys.stdin.readline()).strip()
        if not key:
            raise BrainError("no key entered")
    command = shlex.split(args.command) if args.command else None
    entry = brains.make(args.provider, args.model, args.base_url, key, args.key_env, command)
    data = brains.load()
    data["brains"][args.name] = entry
    if not data.get("default") or args.default:
        data["default"] = args.name
    brains.save(data)
    d = brains.describe(args.name, entry, data["default"] == args.name)
    _out(args, d, f"added brain '{args.name}' ({d.get('provider', d['kind'])}"
         + (f", {d['model']}" if d.get("model") else "") + ")"
         + (" as the default" if d["default"] else ""))


def cmd_brain_list(args):
    data = brains.load()
    rows = [brains.describe(n, b, n == data.get("default")) for n, b in data["brains"].items()]
    if args.json:
        return _out(args, rows)
    if not rows:
        return print("no brains yet; add one with `olk brain add NAME --provider ...`")
    for r in rows:
        what = r.get("command") or f"{r['provider']} {r['model']}"
        extra = ("" if r.get("installed", True) else "  (not installed)") if r["kind"] == "command" \
            else f"  auth: {r['auth']}"
        print(f"{'*' if r['default'] else ' '} {r['name']:<14} {what}{extra}")


def cmd_brain_use(args):
    data = brains.load()
    if args.name not in data["brains"]:
        raise BrainError(f"no brain named '{args.name}'")
    data["default"] = args.name
    brains.save(data)
    _out(args, {"default": args.name}, f"default brain: {args.name}")


def cmd_brain_remove(args):
    data = brains.load()
    if data["brains"].pop(args.name, None) is None:
        raise BrainError(f"no brain named '{args.name}'")
    if data.get("default") == args.name:
        data["default"] = next(iter(data["brains"]), None)
    brains.save(data)
    _out(args, {"removed": args.name}, f"removed '{args.name}'")


def _confirm_tty(question: str) -> bool:
    try:
        with open("/dev/tty") as tty:
            print(question + "\n[y/N] ", end="", file=sys.stderr, flush=True)
            return tty.readline().strip().lower() in ("y", "yes")
    except OSError:
        return False


def cmd_ask(args):
    from . import agent
    prompt = " ".join(args.prompt) if args.prompt else sys.stdin.read()
    if not prompt.strip():
        raise BrainError("empty prompt")
    interactive = sys.stdin.isatty() or bool(args.prompt and sys.stderr.isatty())
    lines = []

    def say(text):
        lines.append(text)
        if not args.json:
            print(text, flush=True)

    result = agent.run(prompt, args.brain, confirm=_confirm_tty if interactive else None, say=say,
                       use_plugins=not args.no_plugins)
    if args.json:
        _out(args, {"reply": result, "transcript": lines})


def cmd_brain_test(args):
    from . import agent
    name, _ = brains.get(args.name)
    agent.run("Check which phone is connected and its battery, then reply in one short sentence.",
              name, confirm=None, say=lambda t: print(t, flush=True))


def cmd_plugin_add(args):
    if bool(args.url) == bool(args.command):
        raise mcp_client.PluginError("give either --url URL or a command after --")
    cfg: dict = {"url": args.url} if args.url else {"command": args.command[0], "args": args.command[1:]}
    for h in args.header or []:
        k, _, v = h.partition(":")
        cfg.setdefault("headers", {})[k.strip()] = v.strip()
    for e in args.env or []:
        k, _, v = e.partition("=")
        cfg.setdefault("env", {})[k] = v
    if args.trust != "ask":
        cfg["trust"] = args.trust
    data = mcp_client.load()
    data["mcpServers"][args.name] = cfg
    mcp_client.save(data)
    try:
        srv = mcp_client.Server(args.name, cfg).start()
        n = len(srv.tools)
        srv.close()
        _out(args, {"added": args.name, "tools": n}, f"added plug-in '{args.name}' with {n} tools")
    except (mcp_client.PluginError, OSError) as e:
        _out(args, {"added": args.name, "warning": str(e)},
             f"added plug-in '{args.name}', but it did not start: {e}")


def cmd_plugin_list(args):
    rows = []
    for name, cfg in mcp_client.load()["mcpServers"].items():
        row = {"name": name, "trust": cfg.get("trust", "ask"), "disabled": bool(cfg.get("disabled")),
               "target": cfg.get("url") or " ".join([cfg.get("command", "?"), *cfg.get("args", [])])}
        if args.check and not row["disabled"]:
            try:
                srv = mcp_client.Server(name, cfg).start()
                row["tools"] = [t["name"] for t in srv.tools]
                srv.close()
            except (mcp_client.PluginError, OSError) as e:
                row["error"] = str(e)
        rows.append(row)
    if args.json:
        return _out(args, rows)
    if not rows:
        return print("no plug-ins; add one with `olk plugin add NAME -- command args` or `--url URL`")
    for r in rows:
        state = "off" if r["disabled"] else r["trust"]
        tail = f"  {len(r['tools'])} tools" if "tools" in r else (f"  ERROR {r['error']}" if "error" in r else "")
        print(f"  {r['name']:<14} [{state}] {r['target']}{tail}")


def cmd_plugin_remove(args):
    data = mcp_client.load()
    if data["mcpServers"].pop(args.name, None) is None:
        raise mcp_client.PluginError(f"no plug-in named '{args.name}'")
    mcp_client.save(data)
    _out(args, {"removed": args.name}, f"removed '{args.name}'")


def cmd_plugin_import(args):
    src = json.loads(open(args.file).read())
    servers = src.get("mcpServers") or {}
    data = mcp_client.load()
    added = [n for n in servers if n not in data["mcpServers"] or args.replace]
    for n in added:
        data["mcpServers"][n] = servers[n]
    mcp_client.save(data)
    _out(args, {"imported": added}, f"imported {len(added)} plug-ins: {', '.join(added) or 'none'}")


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(prog="olk", description="Control a paired phone through OmniLink.")
    p.add_argument("--version", action="version", version=f"olk {__version__}")
    common = argparse.ArgumentParser(add_help=False)
    common.add_argument("-d", "--device", help="phone name or id prefix (default: the connected one)")
    common.add_argument("--json", action="store_true", help="machine-readable output")
    sub = p.add_subparsers(dest="cmd", required=True, metavar="command")

    def add(name, fn, help_):
        sp = sub.add_parser(name, parents=[common], help=help_, description=help_)
        sp.set_defaults(fn=fn)
        return sp

    add("devices", cmd_devices, "list paired phones")
    add("status", cmd_status, "battery, clipboard sync and streams of a phone")
    s = add("send", cmd_send, "send files to the phone")
    s.add_argument("files", nargs="+")
    s.add_argument("--no-wait", action="store_true", help="return once the transfer starts")
    s.add_argument("--timeout", type=float, default=300)
    s = add("screenshot", cmd_screenshot, "send the newest screenshot to the phone")
    s.add_argument("--timeout", type=float, default=120)
    s = add("text", cmd_text, "put text on the clipboard so it syncs to the phone (stdin if no args)")
    s.add_argument("text", nargs="*")
    s = add("link", cmd_link, "offer an http(s) link on the phone")
    s.add_argument("url")
    s = add("whatsapp", cmd_whatsapp, "open WhatsApp on the phone with a message typed in (not sent)")
    s.add_argument("text", nargs="+")
    s.add_argument("--to", help="number in international format, e.g. 260971234567")
    s = add("maps", cmd_maps, "open a place or address in maps on the phone")
    s.add_argument("query", nargs="+")
    s = add("sms", cmd_sms, "send an SMS from the phone (asks first unless --yes)")
    s.add_argument("number")
    s.add_argument("text", nargs="+")
    s.add_argument("-y", "--yes", action="store_true", help="do not ask for confirmation")
    s = add("ring", cmd_ring, "ring the phone at full volume (find my phone)")
    s.add_argument("--stop", action="store_true")
    s = add("photos", cmd_photos, "list the phone's photos, newest first")
    s.add_argument("-n", "--limit", type=int, default=20)
    s.add_argument("--before", type=int, default=0, help="photo id to page from")
    s = add("fetch", cmd_fetch, "copy a photo from the phone to this computer")
    s.add_argument("photo_id", type=int)
    s.add_argument("--timeout", type=float, default=180)
    s = add("inbox", cmd_inbox, "wait for the next file or clipboard text from the phone")
    s.add_argument("-t", "--timeout", type=float, default=120)
    s = add("recent", cmd_recent, "files received recently (download and photo folders)")
    s.add_argument("-m", "--minutes", type=int, default=60)
    s.add_argument("-n", "--limit", type=int, default=20)
    s = add("cancel", cmd_cancel, "cancel a transfer by id")
    s.add_argument("transfer")
    add("watch", cmd_watch, "stream OmniLink events")

    s = add("ask", cmd_ask, "ask an AI brain to do something with the phone")
    s.add_argument("prompt", nargs="*", help="what to do (stdin if empty)")
    s.add_argument("-b", "--brain", help="brain to use (default: the default brain)")
    s.add_argument("--no-plugins", action="store_true", help="use only the phone tools")

    bp = sub.add_parser("brain", help="set up the AI brains (Claude, GPT, Gemini, local, agent apps)")
    bsub = bp.add_subparsers(dest="brain_cmd", required=True, metavar="action")

    def badd(name, fn, help_):
        sp = bsub.add_parser(name, parents=[common], help=help_, description=help_)
        sp.set_defaults(fn=fn)
        return sp

    s = badd("add", cmd_brain_add, "add or replace a brain")
    s.add_argument("name", help="a name you choose, e.g. claude, gpt, local")
    s.add_argument("-p", "--provider", required=True, choices=brains.PROVIDERS)
    s.add_argument("-m", "--model", help="model id (required except for anthropic)")
    s.add_argument("--base-url", help="API endpoint for custom or self-hosted providers")
    s.add_argument("--store-key", action="store_true", help="type the API key at a hidden prompt and store it")
    s.add_argument("--key-env", help="read the API key from this environment variable instead")
    s.add_argument("--command", help="command for a command brain; {prompt} marks the prompt")
    s.add_argument("--default", action="store_true", help="make it the default brain")
    badd("list", cmd_brain_list, "list brains")
    s = badd("use", cmd_brain_use, "set the default brain")
    s.add_argument("name")
    s = badd("remove", cmd_brain_remove, "remove a brain and its stored key")
    s.add_argument("name")
    s = badd("test", cmd_brain_test, "run a harmless test task (phone status) with a brain")
    s.add_argument("name", nargs="?")

    pp = sub.add_parser("plugin", help="plug MCP servers into the agent (files, mail, GitHub, anything)")
    psub = pp.add_subparsers(dest="plugin_cmd", required=True, metavar="action")

    def padd(name, fn, help_):
        sp = psub.add_parser(name, parents=[common], help=help_, description=help_)
        sp.set_defaults(fn=fn)
        return sp

    s = padd("add", cmd_plugin_add, "add an MCP server: `olk plugin add NAME -- cmd args` or `--url URL`")
    s.add_argument("name")
    s.add_argument("command", nargs="*", help="after --: the server command and its arguments")
    s.add_argument("--url", help="streamable HTTP endpoint of a remote MCP server")
    s.add_argument("--header", action="append", help="HTTP header 'Name: value' (repeatable)")
    s.add_argument("--env", action="append", help="environment variable KEY=value for the server (repeatable)")
    s.add_argument("--trust", choices=["ask", "read-only", "all"], default="ask",
                   help="ask: approve tools that change things (default); read-only: offer only "
                        "read-only tools; all: never ask")
    s = padd("list", cmd_plugin_list, "list plug-ins")
    s.add_argument("--check", action="store_true", help="start each one and count its tools")
    s = padd("remove", cmd_plugin_remove, "remove a plug-in")
    s.add_argument("name")
    s = padd("import", cmd_plugin_import, "import mcpServers from another app's JSON config")
    s.add_argument("file")
    s.add_argument("--replace", action="store_true", help="overwrite plug-ins with the same name")
    return p


def main(argv: list[str] | None = None) -> None:
    args = build_parser().parse_args(argv)
    try:
        args.fn(args)
    except (BridgeError, BrainError, mcp_client.PluginError) as e:
        if getattr(args, "json", False):
            print(json.dumps({"error": str(e)}))
        else:
            print(f"olk: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()
