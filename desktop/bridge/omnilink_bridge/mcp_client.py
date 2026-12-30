"""Plug-ins: connect any MCP server to the built-in agent.

The agent (`olk ask`) can use tools from MCP servers the person adds, next to
the phone tools: files, mail, GitHub, a database, a home server, anything with
an MCP server. Config is the common `mcpServers` format used by Claude
Desktop and others, so existing entries can be pasted in:

    ~/.config/omnilink-bridge/mcp.json
    {"mcpServers": {
        "files":  {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-filesystem", "/home/me/Documents"]},
        "remote": {"url": "https://example.com/mcp", "headers": {"Authorization": "Bearer ..."}}
    }}

Each server may add "trust": "ask" (default: tools that are not read-only
need a yes), "read-only" (only read-only tools are offered) or "all".

Standard library only. stdio and streamable HTTP transports.
"""

from __future__ import annotations

import json
import os
import subprocess
import threading
import urllib.request
from pathlib import Path

from .brains import CONFIG_DIR

MCP_CONFIG = CONFIG_DIR / "mcp.json"
PROTOCOL = "2025-06-18"
SEP = "__"  # tool names become <server>__<tool>


class PluginError(Exception):
    pass


def load() -> dict:
    if not MCP_CONFIG.exists():
        return {"mcpServers": {}}
    try:
        data = json.loads(MCP_CONFIG.read_text())
    except json.JSONDecodeError as e:
        raise PluginError(f"{MCP_CONFIG} is not valid JSON: {e}") from e
    data.setdefault("mcpServers", {})
    return data


def save(data: dict) -> None:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    os.chmod(CONFIG_DIR, 0o700)
    fd = os.open(MCP_CONFIG, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f, indent=2)


class _Stdio:
    def __init__(self, name: str, cfg: dict):
        env = {**os.environ, **{k: str(v) for k, v in (cfg.get("env") or {}).items()}}
        try:
            self.proc = subprocess.Popen(
                [cfg["command"], *cfg.get("args", [])], stdin=subprocess.PIPE,
                stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, env=env,
                cwd=cfg.get("cwd") or Path.home(), text=True, bufsize=1)
        except FileNotFoundError as e:
            raise PluginError(f"{name}: '{cfg['command']}' is not installed") from e
        self.name = name
        self.lock = threading.Lock()

    def request(self, msg: dict, timeout: float) -> dict | None:
        with self.lock:
            self.proc.stdin.write(json.dumps(msg) + "\n")
            self.proc.stdin.flush()
            if "id" not in msg:
                return None
            result: list = []

            def read():
                for line in self.proc.stdout:
                    try:
                        m = json.loads(line)
                    except json.JSONDecodeError:
                        continue
                    if m.get("id") == msg["id"] and ("result" in m or "error" in m):
                        result.append(m)
                        return

            t = threading.Thread(target=read, daemon=True)
            t.start()
            t.join(timeout)
            if not result:
                raise PluginError(f"{self.name}: no answer within {int(timeout)} s")
            return result[0]

    def close(self):
        try:
            self.proc.stdin.close()
            self.proc.terminate()
            self.proc.wait(timeout=3)
        except Exception:
            self.proc.kill()


class _Http:
    def __init__(self, name: str, cfg: dict):
        self.name, self.url = name, cfg["url"]
        self.headers = {"Content-Type": "application/json",
                        "Accept": "application/json, text/event-stream",
                        **(cfg.get("headers") or {})}
        self.session: str | None = None

    def request(self, msg: dict, timeout: float) -> dict | None:
        headers = dict(self.headers)
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        req = urllib.request.Request(self.url, data=json.dumps(msg).encode(), headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                self.session = r.headers.get("Mcp-Session-Id") or self.session
                body = r.read().decode()
                ctype = r.headers.get("Content-Type", "")
        except OSError as e:
            raise PluginError(f"{self.name}: {e}") from e
        if "id" not in msg:
            return None
        if "text/event-stream" in ctype:
            for line in body.splitlines():
                if line.startswith("data:"):
                    m = json.loads(line[5:].strip())
                    if m.get("id") == msg["id"]:
                        return m
            raise PluginError(f"{self.name}: no answer in the event stream")
        return json.loads(body)

    def close(self):
        pass


class Server:
    def __init__(self, name: str, cfg: dict):
        self.name, self.cfg = name, cfg
        self.trust = cfg.get("trust", "ask")
        self.conn = _Http(name, cfg) if cfg.get("url") else _Stdio(name, cfg)
        self._id = 0
        self.tools: list[dict] = []

    def _call(self, method: str, params: dict | None = None, timeout: float = 60):
        self._id += 1
        reply = self.conn.request({"jsonrpc": "2.0", "id": self._id, "method": method,
                                   "params": params or {}}, timeout)
        if reply.get("error"):
            raise PluginError(f"{self.name}: {reply['error'].get('message')}")
        return reply["result"]

    def start(self) -> "Server":
        self._call("initialize", {"protocolVersion": PROTOCOL, "capabilities": {},
                                  "clientInfo": {"name": "omnilink-bridge", "version": "0.2.0"}}, 30)
        self.conn.request({"jsonrpc": "2.0", "method": "notifications/initialized"}, 5)
        tools, cursor = [], None
        while True:
            res = self._call("tools/list", {"cursor": cursor} if cursor else {})
            tools += res.get("tools", [])
            cursor = res.get("nextCursor")
            if not cursor:
                break
        if self.trust == "read-only":
            tools = [t for t in tools if (t.get("annotations") or {}).get("readOnlyHint")]
        self.tools = tools
        return self

    def needs_yes(self, tool: dict) -> bool:
        if self.trust == "all":
            return False
        return not (tool.get("annotations") or {}).get("readOnlyHint", False)

    def call_tool(self, tool: str, args: dict) -> tuple[str, bool]:
        res = self._call("tools/call", {"name": tool, "arguments": args}, 300)
        parts = []
        for c in res.get("content", []):
            if c.get("type") == "text":
                parts.append(c["text"])
            elif c.get("type") == "resource":
                parts.append(json.dumps(c.get("resource"), default=str)[:4000])
            else:
                parts.append(f"[{c.get('type')} content]")
        if res.get("structuredContent") and not parts:
            parts.append(json.dumps(res["structuredContent"]))
        return "\n".join(parts) or "(no output)", bool(res.get("isError"))

    def close(self):
        self.conn.close()


class Plugins:
    """All configured servers, started for one agent run."""

    def __init__(self, only: list[str] | None = None, warn=print):
        self.servers: dict[str, Server] = {}
        self.index: dict[str, tuple[Server, dict]] = {}
        for name, cfg in load()["mcpServers"].items():
            if cfg.get("disabled") or (only is not None and name not in only):
                continue
            try:
                srv = Server(name, cfg).start()
            except (PluginError, KeyError, OSError) as e:
                warn(f"[plugin {name} skipped: {e}]")
                continue
            self.servers[name] = srv
            for t in srv.tools:
                self.index[f"{name}{SEP}{t['name']}"[:64]] = (srv, t)

    def tool_specs(self) -> list[dict]:
        return [{"name": full, "description": f"[{srv.name}] {t.get('description', '')}"[:1024],
                 "inputSchema": t.get("inputSchema") or {"type": "object", "properties": {}}}
                for full, (srv, t) in self.index.items()]

    def has(self, name: str) -> bool:
        return name in self.index

    def needs_yes(self, name: str) -> bool:
        srv, t = self.index[name]
        return srv.needs_yes(t)

    def call(self, name: str, args: dict) -> tuple[str, bool]:
        srv, t = self.index[name]
        return srv.call_tool(t["name"], args)

    def close(self):
        for s in self.servers.values():
            s.close()

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()
