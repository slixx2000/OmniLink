"""The built-in agent: any brain plus the phone tools.

`run(prompt)` gives the prompt to the chosen brain. An API brain (Claude or
an OpenAI-compatible model) runs a tool loop here with the same phone tools
`olk-mcp` offers, plus a read-only file finder. A command brain (Claude Code,
Codex, ...) is started with the prompt and uses its own tools.

Sending an SMS always needs a yes from the person through `confirm`. With no
one to ask (a task started from the phone), it is refused. A command brain
goes through `olk-mcp`, which asks in a desktop notification (`approve`).
"""

from __future__ import annotations

import fnmatch
import json
import os
import subprocess
from pathlib import Path
from typing import Callable

from . import brains
from .brains import BrainError
from .core import BridgeError
from .mcp import TOOLS as PHONE_TOOLS, run_tool as run_phone_tool
from .mcp_client import PluginError, Plugins

MAX_STEPS = 25
NEEDS_YES = {"phone_send_sms"}

SYSTEM = """You are a helpful assistant on the person's computer that can use their phone through OmniLink.
Use the phone tools to do what they ask: send files, links and WhatsApp drafts to the phone, look at or fetch
photos, wait for something they share from the phone, ring it, or send an SMS.
- Prefer drafts the person finishes on the phone (WhatsApp drafts, links) over sending for them.
- An SMS goes out from their number and cannot be recalled; the system asks them before it sends.
- Use find_files to locate a file on this computer before sending it.
- To get something from the phone, ask them to share it, then call phone_wait_for_share.
- Be brief. When done, say in one or two sentences what you did."""

FIND_FILES = {
    "name": "find_files",
    "description": "Find files on this computer by name pattern (e.g. '*invoice*.pdf'), newest first. "
                   "Read-only: returns paths only. Searches the home folder unless a folder is given.",
    "inputSchema": {
        "type": "object",
        "properties": {
            "pattern": {"type": "string", "description": "Glob on the file name, case-insensitive"},
            "folder": {"type": "string", "description": "Folder to search, inside the home folder"},
            "limit": {"type": "integer", "description": "Default 20"},
        },
        "required": ["pattern"],
    },
}

ALL_TOOLS = [*PHONE_TOOLS, FIND_FILES]

Confirm = Callable[[str], bool]
Say = Callable[[str], None]


def find_files(pattern: str, folder: str | None = None, limit: int = 20) -> list[dict]:
    home = Path.home().resolve()
    root = Path(folder).expanduser().resolve() if folder else home
    if home not in (root, *root.parents):
        raise BridgeError("find_files only searches inside the home folder")
    pat = pattern.lower()
    hits: list[Path] = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if not d.startswith(".")
                       and d not in ("node_modules", "__pycache__", "target", "venv")]
        for f in filenames:
            if fnmatch.fnmatch(f.lower(), pat):
                hits.append(Path(dirpath) / f)
        if len(hits) > 2000:
            break
    hits.sort(key=lambda p: p.stat().st_mtime if p.exists() else 0, reverse=True)
    return [{"path": str(p), "bytes": p.stat().st_size} for p in hits[:max(1, min(limit, 100))] if p.exists()]


def run_tool(name: str, args: dict, confirm: Confirm | None,
             plugins: Plugins | None = None) -> tuple[str, bool]:
    """Run one tool; returns (result text, is_error)."""
    try:
        if plugins and plugins.has(name):
            if plugins.needs_yes(name):
                question = f"Allow the plug-in tool {name}?\n  {json.dumps(args)[:600]}"
                if confirm is None:
                    return f"Refused: {name} can change things and no one is here to approve it. " \
                           "Mark the plug-in trusted, or run this from a terminal.", True
                if not confirm(question):
                    return "The person declined. Do not retry it.", True
            return plugins.call(name, args)
        if name in NEEDS_YES:
            question = f"Send an SMS to {args.get('number')}?\n  {args.get('text')}"
            if confirm is None:
                return "Refused: sending an SMS needs the person's approval and no one is here to ask. " \
                       "Tell them to send it themselves or run this from a terminal.", True
            if not confirm(question):
                return "The person declined. Do not send it.", True
        if name == "find_files":
            result = find_files(args["pattern"], args.get("folder"), int(args.get("limit", 20)))
        else:
            # NEEDS_YES was settled above, with the person who asked.
            result = run_phone_tool(name, args, sms_approved=name in NEEDS_YES)
        failed = isinstance(result, dict) and result.get("ok") is False
        return json.dumps(result, default=str), failed
    except (BridgeError, PluginError, KeyError, ValueError, TypeError) as e:
        return f"Error: {e}", True


# ------------------------------------------------------------ Anthropic ----

# Models that take output_config.effort and server-side refusal fallbacks.
_EFFORT_PREFIXES = ("claude-opus-5", "claude-sonnet-5", "claude-fable-5", "claude-haiku-5")
_FALLBACK_MODELS = {"claude-fable-5-2", "claude-fable-5-1", "claude-opus-5-6", "claude-opus-5-5",
                    "claude-opus-5", "claude-sonnet-5-6", "claude-sonnet-5-5"}


def _run_anthropic(b: dict, prompt: str, confirm: Confirm | None, say: Say,
                   all_tools: list[dict], plugins: Plugins | None) -> str:
    try:
        import anthropic
    except ImportError as e:
        raise BrainError("the Claude brain needs the anthropic package: pipx inject omnilink-bridge anthropic") from e

    kwargs = {}
    key = brains.resolve_key(b)
    if key:
        kwargs["api_key"] = key
    if b.get("base_url"):
        kwargs["base_url"] = b["base_url"]
    client = anthropic.Anthropic(**kwargs)  # no key: ANTHROPIC_API_KEY or an `ant auth login` profile

    model = b["model"]
    tools = [{"name": t["name"], "description": t["description"], "input_schema": t["inputSchema"]}
             for t in all_tools]
    request = {"model": model, "max_tokens": 16000, "system": SYSTEM, "tools": tools}
    if model.startswith(_EFFORT_PREFIXES):
        request["output_config"] = {"effort": "medium"}
    use_fallbacks = model in _FALLBACK_MODELS and not b.get("base_url")

    messages: list = [{"role": "user", "content": prompt}]
    for _ in range(MAX_STEPS):
        try:
            if use_fallbacks:
                response = client.beta.messages.create(
                    **request, messages=messages,
                    betas=["server-side-fallback-2026-07-01"], fallbacks="default")
            else:
                response = client.messages.create(**request, messages=messages)
        except anthropic.AuthenticationError as e:
            raise BrainError("Claude rejected the credentials: set ANTHROPIC_API_KEY, run `ant auth login`, "
                             "or store a key with `olk brain add`") from e
        except anthropic.NotFoundError as e:
            raise BrainError(f"model not found: {model}") from e
        except anthropic.RateLimitError as e:
            raise BrainError("rate limited by the API even after retries; try again shortly") from e
        except anthropic.APIStatusError as e:
            raise BrainError(f"Claude API error {e.status_code}: {e.message}") from e
        except anthropic.APIConnectionError as e:
            raise BrainError("could not reach the Claude API; check the network") from e

        for block in response.content:
            if block.type == "text" and block.text.strip():
                say(block.text)

        if response.stop_reason == "end_turn":
            return _last_text(response.content)
        if response.stop_reason == "pause_turn":
            messages.append({"role": "assistant", "content": response.content})
            continue
        if response.stop_reason == "refusal":
            why = getattr(response.stop_details, "explanation", None) if response.stop_details else None
            raise BrainError("the model declined this request" + (f": {why}" if why else ""))
        if response.stop_reason != "tool_use":
            raise BrainError(f"stopped early ({response.stop_reason})")

        messages.append({"role": "assistant", "content": response.content})
        results = []
        for block in response.content:
            if block.type == "tool_use":
                say(f"[{block.name}]")
                text, is_error = run_tool(block.name, dict(block.input or {}), confirm, plugins)
                results.append({"type": "tool_result", "tool_use_id": block.id,
                                "content": text, "is_error": is_error})
        messages.append({"role": "user", "content": results})
    raise BrainError(f"gave up after {MAX_STEPS} steps")


def _last_text(content) -> str:
    texts = [b.text for b in content if getattr(b, "type", None) == "text"]
    return texts[-1] if texts else ""


# ------------------------------------------------- OpenAI-compatible ----


def _run_openai(b: dict, prompt: str, confirm: Confirm | None, say: Say,
                all_tools: list[dict], plugins: Plugins | None) -> str:
    try:
        import openai
    except ImportError as e:
        raise BrainError("this brain needs the openai package: pipx inject omnilink-bridge openai") from e

    key = brains.resolve_key(b)
    if not key:
        if not b.get("no_key"):
            env = b.get("key_env")
            raise BrainError(f"no API key for {b['provider']}: store one with `olk brain add` "
                             + (f"or set ${env}" if env else "or pass --key-env"))
        key = "not-needed"  # local servers (Ollama, LM Studio) ignore it
    client = openai.OpenAI(api_key=key, base_url=b.get("base_url"))

    tools = [{"type": "function", "function": {"name": t["name"], "description": t["description"],
                                                "parameters": t["inputSchema"]}} for t in all_tools]
    messages: list = [{"role": "system", "content": SYSTEM}, {"role": "user", "content": prompt}]
    for _ in range(MAX_STEPS):
        try:
            resp = client.chat.completions.create(model=b["model"], messages=messages, tools=tools)
        except openai.AuthenticationError as e:
            raise BrainError(f"{b['provider']} rejected the API key") from e
        except openai.NotFoundError as e:
            raise BrainError(f"model not found at {b['provider']}: {b['model']}") from e
        except openai.APIStatusError as e:
            raise BrainError(f"{b['provider']} API error {e.status_code}: {e.message}") from e
        except openai.APIConnectionError as e:
            raise BrainError(f"could not reach {b.get('base_url') or 'the OpenAI API'}") from e

        msg = resp.choices[0].message
        if msg.content and msg.content.strip():
            say(msg.content)
        calls = msg.tool_calls or []
        if not calls:
            return msg.content or ""
        messages.append({
            "role": "assistant",
            "content": msg.content,
            "tool_calls": [{"id": c.id, "type": "function",
                            "function": {"name": c.function.name, "arguments": c.function.arguments}}
                           for c in calls],
        })
        for c in calls:
            say(f"[{c.function.name}]")
            try:
                args = json.loads(c.function.arguments or "{}")
                text, _ = run_tool(c.function.name, args, confirm, plugins)
            except json.JSONDecodeError:
                text = "Error: the tool arguments were not valid JSON; try again."
            messages.append({"role": "tool", "tool_call_id": c.id, "content": text})
    raise BrainError(f"gave up after {MAX_STEPS} steps")


# ------------------------------------------------------------ commands ----


def _run_command(b: dict, prompt: str) -> str:
    cmd = [prompt if part == "{prompt}" else part for part in b["command"]]
    try:
        proc = subprocess.run(cmd, cwd=Path.home())
    except FileNotFoundError as e:
        raise BrainError(f"'{cmd[0]}' is not installed or not on PATH") from e
    if proc.returncode != 0:
        raise BrainError(f"{cmd[0]} exited with code {proc.returncode}")
    return ""


def run(prompt: str, brain: str | None = None, confirm: Confirm | None = None,
        say: Say = print, use_plugins: bool | list[str] = True) -> str:
    _, b = brains.get(brain)
    if b["kind"] == "command":
        return _run_command(b, prompt)  # agent apps bring their own tools and MCP setup
    only = use_plugins if isinstance(use_plugins, list) else None
    plugins = Plugins(only=only, warn=say) if use_plugins else None
    try:
        tools = [*ALL_TOOLS, *(plugins.tool_specs() if plugins else [])]
        if plugins and plugins.servers:
            say(f"[plug-ins: {', '.join(plugins.servers)}]")
        runner = _run_anthropic if b["kind"] == "anthropic" else _run_openai
        return runner(b, prompt, confirm, say, tools, plugins)
    finally:
        if plugins:
            plugins.close()
