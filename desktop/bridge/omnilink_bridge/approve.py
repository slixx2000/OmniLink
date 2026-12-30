"""A yes from the person at this computer, asked in a desktop notification.

The gate for `olk-mcp`: whatever the client's own permission settings are, and
whatever the model claims was approved, an SMS leaves only after someone here
pressed Send on a notification showing the number and the whole text.
Everything else counts as no: Reject, dismissing it, no answer in time, no
notification server.
"""

from __future__ import annotations

import signal
import subprocess
from html import escape

from .core import BridgeError

TIMEOUT = 60.0  # seconds, like the daemon's own Run/Reject question


def sms(phone: str, number: str, text: str, timeout: float | None = None) -> bool:
    """Whether the person chose to send `text` to `number` from `phone`."""
    if not number.isprintable():  # a line break could fake another number
        raise BridgeError("the number has characters that are not allowed")
    return _ask(f"Send an SMS from {phone}?", f"To: {number}\n\n{text}", "Send",
                TIMEOUT if timeout is None else timeout)


def _ask(summary: str, body: str, yes: str, timeout: float) -> bool:
    cmd = ["notify-send", "--app-name=OmniLink", "--icon=omnilink", "--urgency=critical",
           f"--action=yes={yes}", "--action=no=Reject", "--wait", "--", summary, escape(body, quote=False)]
    try:
        asking = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, text=True)
    except OSError as e:
        raise BridgeError("cannot ask for approval on this computer: notify-send is missing") from e
    try:
        out, _ = asking.communicate(timeout=timeout)
        return asking.returncode == 0 and out.strip() == "yes"
    except subprocess.TimeoutExpired:
        return False
    finally:
        if asking.poll() is None:
            asking.send_signal(signal.SIGINT)  # notify-send withdraws the notification
            try:
                asking.wait(2)
            except subprocess.TimeoutExpired:
                asking.kill()
                asking.wait()
        asking.stdout.close()
