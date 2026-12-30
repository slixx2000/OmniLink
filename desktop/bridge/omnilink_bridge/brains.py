"""Brains: the AI that drives the phone tools.

A brain is one of:
  - an API model: Anthropic (Claude) through the official `anthropic` SDK, or
    any OpenAI-compatible endpoint (OpenAI, Gemini, DeepSeek, OpenRouter,
    Groq, Mistral, Ollama, LM Studio, ...) through the `openai` SDK;
  - an agent app run as a command (Claude Code, Codex, Gemini CLI, opencode,
    or anything that takes a prompt), which brings its own tools and reaches
    the phone through `olk-mcp`.

Brains live in ~/.config/omnilink-bridge/brains.json (mode 600). A key is
either stored there or read from an environment variable at run time.
"""

from __future__ import annotations

import json
import os
import shutil
from pathlib import Path

CONFIG_DIR = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config")) / "omnilink-bridge"
CONFIG = CONFIG_DIR / "brains.json"

# OpenAI-compatible endpoints. No default models: model names change too
# often to guess, so the person names one.
OPENAI_COMPATIBLE = {
    "openai": {"base_url": None, "key_env": "OPENAI_API_KEY"},
    "gemini": {"base_url": "https://generativelanguage.googleapis.com/v1beta/openai/", "key_env": "GEMINI_API_KEY"},
    "deepseek": {"base_url": "https://api.deepseek.com", "key_env": "DEEPSEEK_API_KEY"},
    "openrouter": {"base_url": "https://openrouter.ai/api/v1", "key_env": "OPENROUTER_API_KEY"},
    "groq": {"base_url": "https://api.groq.com/openai/v1", "key_env": "GROQ_API_KEY"},
    "mistral": {"base_url": "https://api.mistral.ai/v1", "key_env": "MISTRAL_API_KEY"},
    "ollama": {"base_url": "http://localhost:11434/v1", "key_env": None, "no_key": True},
    "lmstudio": {"base_url": "http://localhost:1234/v1", "key_env": None, "no_key": True},
    "custom": {"base_url": None, "key_env": None},
}

# Agent apps that take a prompt on the command line. "{prompt}" is replaced
# with the prompt as one argument; no shell is involved.
AGENT_APPS = {
    "claude-code": ["claude", "-p", "{prompt}"],
    "codex": ["codex", "exec", "{prompt}"],
    "gemini-cli": ["gemini", "-p", "{prompt}"],
    "opencode": ["opencode", "run", "{prompt}"],
}

ANTHROPIC_DEFAULT_MODEL = "claude-opus-5-6"

PROVIDERS = ["anthropic", *OPENAI_COMPATIBLE, *AGENT_APPS, "command"]


class BrainError(Exception):
    pass


def load() -> dict:
    if not CONFIG.exists():
        return {"default": None, "brains": {}}
    try:
        data = json.loads(CONFIG.read_text())
    except json.JSONDecodeError as e:
        raise BrainError(f"{CONFIG} is not valid JSON: {e}") from e
    data.setdefault("brains", {})
    data.setdefault("default", None)
    return data


def save(data: dict) -> None:
    CONFIG_DIR.mkdir(parents=True, exist_ok=True)
    os.chmod(CONFIG_DIR, 0o700)
    tmp = CONFIG.with_suffix(".tmp")
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f, indent=2)
    os.replace(tmp, CONFIG)


def make(provider: str, model: str | None, base_url: str | None,
         key: str | None, key_env: str | None, command: list[str] | None) -> dict:
    """Build a brain entry, checking what each kind needs."""
    if provider not in PROVIDERS:
        raise BrainError(f"unknown provider '{provider}'; one of: {', '.join(PROVIDERS)}")
    if provider == "anthropic":
        return {"kind": "anthropic", "model": model or ANTHROPIC_DEFAULT_MODEL,
                "base_url": base_url, "key": key, "key_env": key_env}
    if provider in OPENAI_COMPATIBLE:
        preset = OPENAI_COMPATIBLE[provider]
        url = base_url or preset["base_url"]
        if provider == "custom" and not url:
            raise BrainError("a custom provider needs --base-url")
        if not model:
            raise BrainError(f"name a model for {provider} with --model (e.g. the id from the provider's model list)")
        return {"kind": "openai", "provider": provider, "model": model, "base_url": url,
                "key": key, "key_env": key_env or preset.get("key_env"),
                "no_key": preset.get("no_key", False)}
    cmd = command or AGENT_APPS.get(provider)
    if not cmd:
        raise BrainError("a command brain needs --command, e.g. --command 'mytool --ask {prompt}'")
    if "{prompt}" not in cmd:
        cmd = [*cmd, "{prompt}"]
    return {"kind": "command", "provider": provider, "command": cmd}


def resolve_key(brain: dict) -> str | None:
    if brain.get("key"):
        return brain["key"]
    env = brain.get("key_env")
    if env and os.environ.get(env):
        return os.environ[env]
    return None


def describe(name: str, b: dict, default: bool) -> dict:
    """A brain without its secret, for listing."""
    out = {"name": name, "default": default, "kind": b["kind"]}
    if b["kind"] == "command":
        out["command"] = " ".join(b["command"])
        out["installed"] = shutil.which(b["command"][0]) is not None
    else:
        out["provider"] = b.get("provider", "anthropic")
        out["model"] = b["model"]
        if b.get("base_url"):
            out["base_url"] = b["base_url"]
        if b.get("key"):
            out["auth"] = "stored key"
        elif b.get("key_env"):
            out["auth"] = f"${b['key_env']}" + ("" if os.environ.get(b["key_env"]) else " (not set)")
        elif b["kind"] == "anthropic":
            out["auth"] = "ANTHROPIC_API_KEY or `ant auth login`"
        else:
            out["auth"] = "none needed" if b.get("no_key") else "missing"
    return out


def get(name: str | None) -> tuple[str, dict]:
    data = load()
    name = name or data.get("default")
    if not name:
        raise BrainError("no brain set up yet; add one with `olk brain add`")
    b = data["brains"].get(name)
    if not b:
        raise BrainError(f"no brain named '{name}'; see `olk brain list`")
    return name, b
