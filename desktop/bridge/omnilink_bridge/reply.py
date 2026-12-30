"""omnilink-reply-agent: answers prompts sent from the phone (OmniLink 4.14).

The OmniLink daemon runs this, after its user chose Run, with no window:

    omnilink-reply-agent --list-agents          the brains, default first
    omnilink-reply-agent [--agent NAME] -- PROMPT

Everything it prints goes back to the phone as the answer. There is no one
at a terminal, so tools that need a yes (SMS, plug-in tools that change
things) are refused; the agent opens drafts on the phone instead.
"""

from __future__ import annotations

import sys

from . import brains
from .brains import BrainError
from .core import BridgeError
from .mcp_client import PluginError

PHONE_NOTE = (
    "\n\n(This request came from the person's phone through OmniLink, and your text is shown there. "
    "To give them a file, find it and send it to the phone; for messages, open a WhatsApp draft or a "
    "link they can send themselves. Keep the answer short.)"
)


def list_agents() -> None:
    data = brains.load()
    names = list(data["brains"])
    default = data.get("default")
    if default in names:
        names.remove(default)
        names.insert(0, default)
    print("\n".join(names))


def main(argv: list[str] | None = None) -> None:
    args = list(sys.argv[1:] if argv is None else argv)
    if args == ["--list-agents"]:
        return list_agents()
    agent = None
    if args[:1] == ["--agent"] and len(args) >= 2:
        agent, args = args[1], args[2:]
    if args[:1] == ["--"]:
        args = args[1:]
    prompt = " ".join(args).strip()
    if not prompt:
        print("usage: omnilink-reply-agent [--agent NAME] -- PROMPT", file=sys.stderr)
        sys.exit(2)
    from . import agent as runner
    try:
        brains.get(agent)  # a clear error for an unknown brain
        runner.run(prompt + PHONE_NOTE, agent, confirm=None, say=lambda t: print(t, flush=True))
    except (BrainError, BridgeError, PluginError) as e:
        print(f"Could not answer: {e}", flush=True)
        sys.exit(1)


if __name__ == "__main__":
    main()
