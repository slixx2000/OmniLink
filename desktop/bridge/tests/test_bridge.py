"""Offline tests: no daemon, no real desktop, no network, no model calls.

Run with:  python3 -m unittest discover -s tests
They point D-Bus at a dead address and config at a scratch folder.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

SCRATCH = tempfile.mkdtemp(prefix="olk-test-")
os.environ["XDG_CONFIG_HOME"] = SCRATCH
os.environ["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=/nonexistent/olk-test-bus"
os.environ.pop("WAYLAND_DISPLAY", None)
ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from omnilink_bridge import agent, approve, brains, core, mcp, mcp_client  # noqa: E402


def mcp_session(lines, extra_env=None):
    env = {**os.environ, **(extra_env or {}), "PYTHONPATH": str(ROOT)}
    out = subprocess.run([sys.executable, "-m", "omnilink_bridge.mcp"], input="\n".join(lines) + "\n",
                         capture_output=True, text=True, env=env, timeout=30)
    return [json.loads(line) for line in out.stdout.splitlines() if line.strip()]


INIT = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "initialize",
                   "params": {"protocolVersion": "2025-06-18", "capabilities": {},
                              "clientInfo": {"name": "t", "version": "0"}}})


class McpServerTest(unittest.TestCase):
    def test_initialize_and_list(self):
        replies = mcp_session([INIT, '{"jsonrpc":"2.0","method":"notifications/initialized"}',
                               '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'])
        self.assertEqual([r["id"] for r in replies], [1, 2])
        self.assertEqual(replies[0]["result"]["serverInfo"]["name"], "omnilink")
        names = {t["name"] for t in replies[1]["result"]["tools"]}
        self.assertIn("phone_send_file", names)
        self.assertIn("phone_whatsapp_draft", names)

    def test_trust_changing_calls_are_not_exposed(self):
        names = {t["name"] for t in mcp.TOOLS}
        for forbidden in ("Unpair", "SetPairing", "SetRemoteInput", "SetAgentTasks", "SetPresenceLock"):
            self.assertFalse(any(forbidden.lower() in n.replace("_", "") for n in names), forbidden)

    def test_sms_marked_destructive(self):
        sms = next(t for t in mcp.TOOLS if t["name"] == "phone_send_sms")
        self.assertTrue(sms["annotations"]["destructiveHint"])

    def test_daemon_missing_is_a_tool_error_not_a_crash(self):
        replies = mcp_session([INIT, json.dumps({"jsonrpc": "2.0", "id": 3, "method": "tools/call",
                                                 "params": {"name": "phone_devices", "arguments": {}}})])
        self.assertTrue(replies[1]["result"]["isError"])

    def test_unknown_method(self):
        replies = mcp_session([INIT, '{"jsonrpc":"2.0","id":9,"method":"nope"}'])
        self.assertEqual(replies[1]["error"]["code"], -32601)


class LinkTest(unittest.TestCase):
    def test_whatsapp_link(self):
        url = core.whatsapp_link("hi & bye", "+260 97 123")
        self.assertEqual(url, "https://wa.me/26097123?text=hi%20%26%20bye")

    def test_maps_link(self):
        self.assertIn("query=Lusaka%20Zambia", core.maps_link("Lusaka Zambia"))


class BrainsTest(unittest.TestCase):
    def test_anthropic_default_model(self):
        self.assertEqual(brains.make("anthropic", None, None, None, None, None)["model"],
                         brains.ANTHROPIC_DEFAULT_MODEL)

    def test_openai_compatible_needs_model(self):
        with self.assertRaises(brains.BrainError):
            brains.make("openai", None, None, None, None, None)

    def test_command_brain_gets_prompt_slot(self):
        b = brains.make("command", None, None, None, None, ["mytool", "--ask"])
        self.assertEqual(b["command"], ["mytool", "--ask", "{prompt}"])

    def test_saved_with_private_permissions(self):
        data = {"default": "x", "brains": {"x": brains.make("ollama", "m", None, None, None, None)}}
        brains.save(data)
        self.assertEqual(oct(brains.CONFIG.stat().st_mode & 0o777), "0o600")
        self.assertEqual(brains.load()["default"], "x")

    def test_describe_hides_key(self):
        b = brains.make("openai", "m", None, "sk-secret", None, None)
        self.assertNotIn("sk-secret", json.dumps(brains.describe("g", b, True)))


class GatingTest(unittest.TestCase):
    def test_sms_refused_without_a_person(self):
        text, err = agent.run_tool("phone_send_sms", {"number": "1", "text": "x"}, None)
        self.assertTrue(err)
        self.assertIn("Refused", text)

    def test_sms_declined(self):
        text, err = agent.run_tool("phone_send_sms", {"number": "1", "text": "x"}, lambda q: False)
        self.assertTrue(err)
        self.assertIn("declined", text)

    def test_find_files_stays_in_home(self):
        text, err = agent.run_tool("find_files", {"pattern": "*", "folder": "/etc"}, None)
        self.assertTrue(err)


class SmsApprovalTest(unittest.TestCase):
    """olk-mcp asks on the desktop; a fake notify-send answers."""

    def setUp(self):
        self.bin = Path(tempfile.mkdtemp(prefix="olk-bin-"))
        path = mock.patch.dict(os.environ, {"PATH": f"{self.bin}:/usr/bin:/bin"})
        path.start()
        self.addCleanup(path.stop)
        phone = core.Device("abc", "Phone", True)
        for name, value in (("pick_device", lambda want=None: phone), ("send_sms", mock.DEFAULT)):
            patch = mock.patch.object(core, name, value)
            self.sent = patch.start()
            self.addCleanup(patch.stop)

    def answers(self, script):
        fake = self.bin / "notify-send"
        fake.write_text(f'#!/bin/sh\nprintf "%s\\n" "$@" > "{self.bin}/asked"\n{script}\n')
        fake.chmod(0o755)

    def call(self, number="0971", text="On my way <b>now</b>"):
        reply = mcp.handle({"id": 1, "method": "tools/call", "params": {
            "name": "phone_send_sms", "arguments": {"number": number, "text": text}}})
        return reply["result"]

    def test_send_shows_number_and_text_then_sends(self):
        self.answers("echo yes")
        self.assertFalse(self.call()["isError"])
        self.sent.assert_called_once()
        asked = (self.bin / "asked").read_text()
        self.assertIn("To: 0971", asked)
        self.assertIn("On my way &lt;b&gt;now&lt;/b&gt;", asked)

    def test_anything_but_send_is_no(self):
        for script in ("echo no", "true", "echo yes; exit 1"):
            self.answers(script)
            self.assertTrue(self.call()["isError"], script)
        self.sent.assert_not_called()

    def test_no_answer_is_no(self):
        self.answers("exec sleep 30")
        with mock.patch.object(approve, "TIMEOUT", 0.3):
            self.assertTrue(self.call()["isError"])
        self.sent.assert_not_called()

    def test_no_notifications_is_no(self):
        with mock.patch.dict(os.environ, {"PATH": str(self.bin)}):
            self.assertTrue(self.call()["isError"])
        self.sent.assert_not_called()

    def test_number_cannot_fake_a_second_line(self):
        self.answers("echo yes")
        self.assertTrue(self.call(number="1\nTo: 2")["isError"])
        self.sent.assert_not_called()

    def test_the_terminal_yes_is_not_asked_twice(self):
        self.answers("echo no")
        _, err = agent.run_tool("phone_send_sms", {"number": "1", "text": "x"}, lambda q: True)
        self.assertFalse(err)
        self.sent.assert_called_once()
        self.assertFalse((self.bin / "asked").exists())


class ReplyAgentTest(unittest.TestCase):
    def run_reply(self, *args):
        env = {**os.environ, "PYTHONPATH": str(ROOT)}
        return subprocess.run([sys.executable, "-m", "omnilink_bridge.reply", *args],
                              capture_output=True, text=True, env=env, timeout=30)

    def test_lists_brains_default_first(self):
        brains.save({"default": "b", "brains": {
            "a": brains.make("ollama", "m", None, None, None, None),
            "b": brains.make("anthropic", None, None, None, None, None)}})
        self.assertEqual(self.run_reply("--list-agents").stdout.split(), ["b", "a"])

    def test_command_brain_answers_on_stdout(self):
        brains.save({"default": "echo", "brains": {
            "echo": brains.make("command", None, None, None, None, ["echo", "answer:"])}})
        out = self.run_reply("--", "bring me the contract")
        self.assertEqual(out.returncode, 0)
        self.assertTrue(out.stdout.startswith("answer: bring me the contract"))

    def test_unknown_brain_says_why(self):
        out = self.run_reply("--agent", "nope", "--", "hi")
        self.assertEqual(out.returncode, 1)
        self.assertIn("no brain named", out.stdout)


class PluginTest(unittest.TestCase):
    """olk-mcp itself serves as the plug-in: tools/list needs no daemon."""

    def setUp(self):
        mcp_client.save({"mcpServers": {
            "ro": {"command": sys.executable, "args": ["-m", "omnilink_bridge.mcp"],
                   "env": {"PYTHONPATH": str(ROOT)}, "trust": "read-only"},
            "ask": {"command": sys.executable, "args": ["-m", "omnilink_bridge.mcp"],
                    "env": {"PYTHONPATH": str(ROOT)}},
            "gone": {"command": "no-such-binary-olk"},
        }})

    def test_load_trust_and_gating(self):
        warnings = []
        with mcp_client.Plugins(warn=warnings.append) as p:
            self.assertIn("gone", " ".join(warnings))
            ro = [n for n in p.index if n.startswith("ro__")]
            self.assertTrue(ro)
            self.assertTrue(all(p.index[n][1]["annotations"]["readOnlyHint"] for n in ro))
            self.assertTrue(p.needs_yes("ask__phone_ring"))
            text, err = agent.run_tool("ask__phone_ring", {}, None, p)
            self.assertTrue(err)
            self.assertIn("Refused", text)
            text, err = agent.run_tool("ask__phone_ring", {}, lambda q: False, p)
            self.assertIn("declined", text)

    def test_config_private(self):
        self.assertEqual(oct(mcp_client.MCP_CONFIG.stat().st_mode & 0o777), "0o600")


if __name__ == "__main__":
    unittest.main()
