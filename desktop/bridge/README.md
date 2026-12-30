# omnilink-bridge

A command line (`olk`), an agent with any AI you choose (`olk ask`), and an MCP
layer (`olk-mcp`) for [OmniLink](https://github.com/slixx2000/OmniLink). With
OmniLink pairing your phone and your Linux desktop, this lets you, your scripts
and your AI agents use the phone from the computer: send files and links, open
WhatsApp with a message typed in, pull photos, receive what the phone shares,
ring it, send an SMS.

Three ways in:

1. **`olk`** - you, in a terminal or a script.
2. **`olk ask "..."`** - an agent driven by the AI you sign in with: Claude,
   GPT, Gemini, DeepSeek, OpenRouter, Groq, Mistral, a local model (Ollama,
   LM Studio), or an agent app (Claude Code, Codex, Gemini CLI, opencode). Plug
   in any MCP servers and it uses them next to the phone.
3. **`olk-mcp`** - the phone as tools for agents you already run.

It talks to the OmniLink desktop daemon (`omnilinkd`) over D-Bus. It does not
replace OmniLink or change how pairing works.

## What you can do

| Command | MCP tool | What happens |
|---|---|---|
| `olk devices` | `phone_devices` | List paired phones and whether they are connected |
| `olk status` | `phone_status` | Battery, clipboard sync, live mic/camera/screen streams |
| `olk send FILE...` | `phone_send_file` | Send files to the phone; waits and reports success |
| `olk screenshot` | `phone_send_screenshot` | Send the newest screenshot to the phone |
| `olk text "..."` | `phone_send_text` | Put text on the clipboard so sync carries it to the phone |
| `olk link URL` | `phone_open_link` | Offer a link on the phone; deep links open the matching app |
| `olk whatsapp "..." [--to NUMBER]` | `phone_whatsapp_draft` | Open WhatsApp with the message typed in; you press send |
| `olk maps "..."` | `phone_open_maps` | Open a place or directions in maps |
| `olk sms NUMBER "..."` | `phone_send_sms` | Send an SMS from the phone (asks first; from an agent, on the desktop) |
| `olk ring [--stop]` | `phone_ring` | Ring the phone at full volume to find it |
| `olk photos` / `olk fetch ID` | `phone_list_photos` / `phone_fetch_photo` | Browse the phone's photos and copy one here |
| `olk inbox` | `phone_wait_for_share` | Wait for the next file or clipboard text the phone shares |
| `olk recent` | `phone_recent_files` | Files that arrived recently |
| `olk watch` | - | Stream OmniLink events (connects, transfers, shares) |

Every command takes `--device NAME` (defaults to the only connected phone) and
`--json` for scripts.

## Install

Needs Linux with OmniLink's desktop daemon running and a phone paired, Python
3.10+, and PyGObject (preinstalled on most GNOME, KDE and Omarchy desktops;
otherwise `python-gobject` / `python3-gi` from your distribution). Text to the
clipboard needs `wl-clipboard`.

```bash
pipx install --system-site-packages './desktop/bridge[all]'    # from an OmniLink checkout
```

`--system-site-packages` lets it use the system's PyGObject instead of building it.

Check it:

```bash
olk devices
olk status
```

## Pick your AI: brains

A brain is the AI that `olk ask` uses. Add as many as you like and pick one per task.

```bash
# Claude: sign in once with Anthropic's CLI, no key to paste
ant auth login        # or set ANTHROPIC_API_KEY; CLI: https://platform.claude.com/docs/en/cli-sdks-libraries/cli/quickstart
olk brain add claude --provider anthropic            # model defaults to claude-opus-5-6

# OpenAI, Gemini, DeepSeek, OpenRouter, Groq, Mistral: type the key at a hidden prompt...
olk brain add gpt --provider openai --model <model-id> --store-key
# ...or keep keys in your environment
olk brain add gemini --provider gemini --model <model-id> --key-env GEMINI_API_KEY

# Local models, no key
olk brain add local --provider ollama --model llama3.2

# Any other OpenAI-compatible endpoint
olk brain add work --provider custom --base-url https://llm.example.com/v1 --model <id> --store-key

# Agent apps you already use (they bring their own tools; give them olk-mcp, below)
olk brain add cc --provider claude-code
olk brain add codex --provider codex

olk brain list
olk brain use claude
olk brain test                                     # harmless check: reads the phone's status
olk ask "send me the latest invoice PDF"
olk ask -b local "open WhatsApp to 260971234567 saying I'm 10 minutes away"
```

API brains need their SDK: `pipx inject omnilink-bridge anthropic openai` (or
install with `omnilink-bridge[all]`). Brains are stored in
`~/.config/omnilink-bridge/brains.json`, readable only by you; a key given with
`--key-env` is never written to disk.

## Plug in anything: MCP servers

`olk ask` is also an MCP client. Every MCP server you add becomes tools the
agent can use together with the phone, so one request can flow across apps:
"find the signed contract in my Drive and send it to my phone", "summarise
today's unread mail and open a WhatsApp draft to my partner".

```bash
olk plugin add files -- npx -y @modelcontextprotocol/server-filesystem ~/Documents
olk plugin add github --env GITHUB_TOKEN=... -- npx -y @modelcontextprotocol/server-github
olk plugin add homeserver --url https://my-server.example/mcp --header "Authorization: Bearer ..."
olk plugin import ~/.config/Claude/claude_desktop_config.json   # reuse servers you already set up
olk plugin list --check
```

Each plug-in has a trust level:

- `ask` (default): tools the server marks read-only run freely; anything else
  needs your yes in the terminal, and is refused when no one is there to answer.
- `read-only`: only read-only tools are offered at all.
- `all`: never ask. Use only for servers you fully trust.

Config is the common `mcpServers` JSON, at `~/.config/omnilink-bridge/mcp.json`.

## Give your own AI agent the phone

`olk-mcp` is a Model Context Protocol server over stdio, so any MCP client can use it.

**Claude Code**

```bash
claude mcp add --scope user omnilink -- olk-mcp
```

**Claude Desktop, Cursor and other clients** (JSON config):

```json
{
  "mcpServers": {
    "omnilink": { "command": "olk-mcp" }
  }
}
```

Then ask things like "send the report to my phone", "open WhatsApp to Mary with
the meeting summary", "grab the last photo I took", or "I'm sharing a PDF from my
phone, summarise it".

## Answers on the phone (OmniLink 4.14)

Installing the bridge puts `omnilink-reply-agent` on your PATH. OmniLink sees it
and the phone's agent card gets "Answer on this phone", a choice of your brains,
and "speak instead". A request typed, spoken or shared on the phone runs here
once you choose Run, with the brain picked on the phone, and the answer comes
back to the phone. Ask it to bring you a file and it finds it here and sends it;
ask for a message and it opens a WhatsApp draft on the phone for you to send.
An API brain answering the phone never sends an SMS or runs plug-in tools that
need a yes. An agent app (Claude Code, Codex) uses `olk-mcp`, where an SMS waits
for Send on the computer and is refused when nobody presses it.

## Tasks started from the phone

OmniLink's phone app can start a task on the computer ("Allow agent tasks", off
by default, each one confirmed on the desktop). It opens the desktop's default
agent: on Omarchy that is set with `omarchy default agent <name>`. Give that
agent `olk-mcp` (above) and a prompt typed on the phone can use the phone,
the computer and every plug-in. An SMS through `olk-mcp` still needs someone at
the computer to press Send. What else that agent may do without asking is up to
its own settings.

## Safety model

- **The phone decides.** OmniLink's own settings on the phone still apply: if
  the phone has not allowed SMS or photo browsing for this computer, those calls fail.
- **Agents cannot change trust.** Pairing, unpairing, remote input, agent tasks
  and presence lock are not exposed to agents at all.
- **Drafts over sends.** WhatsApp and links only open on the phone; the person
  presses send. SMS is the one tool that sends on its own, so `olk-mcp` itself
  asks: a notification on the computer shows the number and the whole text, and
  only Send within a minute sends it. Reject, no answer or no notification
  server means no, whatever the client's permission settings are. `olk sms`
  asks in the terminal unless given `--yes`.
- **An agent with a shell is not contained by this.** One allowed to run any
  command here can call `olk sms --yes` or the daemon's D-Bus API directly, like
  any program you run. Keep shell commands on "ask" in such an agent.
- **Text through the clipboard** replaces the computer's clipboard. Use a file
  for anything that matters.
- In Claude Code, consider allowing the read-only tools (`phone_devices`,
  `phone_status`, `phone_list_photos`, `phone_recent_files`, `phone_wait_for_share`)
  and leaving the rest to ask each time.

## Limits

- Desktop to phone, everything works in the background. Phone to desktop,
  clipboard text only arrives while the OmniLink app is in the foreground
  (an Android restriction); sharing a file from the share sheet always works.
- OmniLink does not tag received files by sender, so `recent` and `inbox` find
  them by time in the download and photo folders.
- Linux only, like OmniLink's desktop daemon.
- Model names change often, so non-Anthropic brains need `--model`; use the id
  from your provider's model list.

## License

MIT, like the rest of OmniLink.
