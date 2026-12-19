"""A small Debug Adapter Protocol (DAP) client.

DAP is the protocol VS Code, JetBrains Gateway, nvim-dap and others use to talk
to debuggers. Codewalk talks DAP so that one engine can drive any language that
has a debug adapter (debugpy for Python today; js-debug, java-debug, delve next).

Messages are JSON bodies framed with a ``Content-Length`` header, exactly like
the Language Server Protocol.
"""

from __future__ import annotations

import json
import queue
import subprocess
import threading
from typing import Any


class DAPError(RuntimeError):
    """A request failed, or the adapter went away."""


class DAPClient:
    """Speaks DAP to an adapter process over its stdin/stdout."""

    def __init__(self, command: list[str], cwd: str | None = None, env: dict[str, str] | None = None):
        self.proc = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=cwd,
            env=env,
        )
        self._seq = 0
        self._seq_lock = threading.Lock()
        self._pending: dict[int, queue.Queue] = {}
        self._pending_lock = threading.Lock()
        self.events: queue.Queue[dict[str, Any]] = queue.Queue()
        self._closed = False
        self._reader = threading.Thread(target=self._read_loop, name="dap-reader", daemon=True)
        self._reader.start()

    # -- wire format -------------------------------------------------------

    def _write(self, message: dict[str, Any]) -> None:
        body = json.dumps(message).encode("utf-8")
        header = f"Content-Length: {len(body)}\r\n\r\n".encode("ascii")
        assert self.proc.stdin is not None
        try:
            self.proc.stdin.write(header + body)
            self.proc.stdin.flush()
        except (BrokenPipeError, OSError) as exc:
            raise DAPError("debug adapter is not running") from exc

    def _read_message(self) -> dict[str, Any] | None:
        stream = self.proc.stdout
        assert stream is not None
        length = None
        while True:
            line = stream.readline()
            if not line:
                return None
            line = line.strip()
            if not line:
                break
            name, _, value = line.decode("ascii").partition(":")
            if name.lower() == "content-length":
                length = int(value.strip())
        if length is None:
            return None
        body = stream.read(length)
        return json.loads(body.decode("utf-8"))

    def _read_loop(self) -> None:
        while True:
            try:
                msg = self._read_message()
            except (ValueError, OSError):
                msg = None
            if msg is None:
                break
            kind = msg.get("type")
            if kind == "response":
                with self._pending_lock:
                    waiter = self._pending.pop(msg.get("request_seq"), None)
                if waiter is not None:
                    waiter.put(msg)
            elif kind == "event":
                self.events.put(msg)
            # Reverse requests (runInTerminal, startDebugging) are not used:
            # Codewalk always launches with console=internalConsole.
        self._closed = True
        self.events.put({"type": "event", "event": "_adapter_closed", "body": {}})
        with self._pending_lock:
            for waiter in self._pending.values():
                waiter.put({"success": False, "message": "debug adapter closed"})
            self._pending.clear()

    # -- requests ----------------------------------------------------------

    def send(self, command: str, arguments: dict[str, Any] | None = None) -> queue.Queue:
        """Send a request without waiting. Returns a queue the response lands in."""
        with self._seq_lock:
            self._seq += 1
            seq = self._seq
        waiter: queue.Queue = queue.Queue(maxsize=1)
        with self._pending_lock:
            self._pending[seq] = waiter
        msg: dict[str, Any] = {"seq": seq, "type": "request", "command": command}
        if arguments is not None:
            msg["arguments"] = arguments
        self._write(msg)
        return waiter

    def request(self, command: str, arguments: dict[str, Any] | None = None, timeout: float = 30.0) -> dict[str, Any]:
        """Send a request and return its ``body``. Raises DAPError on failure."""
        return self.wait(self.send(command, arguments), command, timeout)

    @staticmethod
    def wait(waiter: queue.Queue, command: str, timeout: float = 30.0) -> dict[str, Any]:
        try:
            resp = waiter.get(timeout=timeout)
        except queue.Empty as exc:
            raise DAPError(f"timed out waiting for '{command}'") from exc
        if not resp.get("success", False):
            raise DAPError(f"'{command}' failed: {resp.get('message') or resp.get('body')}")
        return resp.get("body") or {}

    def wait_event(self, names: set[str], timeout: float = 30.0, on_other=None) -> dict[str, Any]:
        """Wait for one of the named events. Other events go to ``on_other``."""
        while True:
            try:
                evt = self.events.get(timeout=timeout)
            except queue.Empty as exc:
                raise DAPError(f"timed out waiting for {sorted(names)}") from exc
            if evt.get("event") in names:
                return evt
            if evt.get("event") == "_adapter_closed":
                return evt
            if on_other is not None:
                on_other(evt)

    def close(self) -> None:
        if self.proc.poll() is None:
            try:
                self.request("disconnect", {"terminateDebuggee": True}, timeout=3)
            except DAPError:
                pass
            try:
                self.proc.terminate()
                self.proc.wait(timeout=3)
            except Exception:  # noqa: BLE001 - best effort cleanup
                self.proc.kill()
