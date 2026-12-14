#!/usr/bin/env python3
"""Scripted fake ACP stdio agent for testing draco_relay.py."""

from __future__ import annotations

import json
import os
import sys
import threading
import time

_out_lock = threading.Lock()


def _write(obj: dict) -> None:
    with _out_lock:
        sys.stdout.write(json.dumps(obj) + "\n")
        sys.stdout.flush()


def main() -> None:
    init_count = 0
    pid = os.getpid()
    responses: list[dict] = []
    perm_seq = [0]

    while True:
        line = sys.stdin.readline()
        if not line:
            break
        line = line.strip()
        if not line:
            continue
        msg = json.loads(line)
        method = msg.get("method")
        req_id = msg.get("id")

        if method is None:
            # A response to one of our requests (e.g. session/request_permission).
            responses.append(msg)
            continue

        if method == "initialize":
            params = msg.get("params") or {}
            delay = float(params.get("delay", 0))
            if delay > 0:
                time.sleep(delay)
            if params.get("fail"):
                resp = {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "error": {"code": -32000, "message": "init failed"},
                }
            else:
                init_count += 1
                resp = {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "protocolVersion": 1,
                        "agentInfo": {"name": "Fake ACP", "version": "0.1.0"},
                        "initCount": init_count,
                        "pid": pid,
                    },
                }
        elif method == "session/new":
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"sessionId": "s1"},
            }
        elif method == "session/prompt":
            delay = float((msg.get("params") or {}).get("delay", 0))
            if delay > 0:
                time.sleep(delay)
            _write(
                {
                    "jsonrpc": "2.0",
                    "method": "session/update",
                    "params": {
                        "sessionId": "s1",
                        "update": {
                            "sessionUpdate": "agent_message_chunk",
                            "content": {"type": "text", "text": "ok"},
                        },
                    },
                }
            )
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"stopReason": "end_turn"},
            }
        elif method == "stream":
            params = msg.get("params") or {}
            count = int(params.get("count", 100))
            delay = float(params.get("delay", 0.002))
            for i in range(count):
                _write(
                    {
                        "jsonrpc": "2.0",
                        "method": "session/update",
                        "params": {
                            "sessionId": "s1",
                            "seq": i,
                            "update": {
                                "sessionUpdate": "agent_message_chunk",
                                "content": {"type": "text", "text": f"chunk-{i}"},
                            },
                        },
                    }
                )
                if delay > 0:
                    time.sleep(delay)
            resp = {"jsonrpc": "2.0", "id": req_id, "result": {"streamed": count}}
        elif method == "stats":
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"initCount": init_count, "pid": pid, "responses": responses},
            }
        elif method == "ask_permission":
            # Sends session/request_permission to the client after an optional delay.
            delay = float((msg.get("params") or {}).get("delay", 0))
            perm_seq[0] += 1
            perm_id = f"perm-{perm_seq[0]}"
            request = {
                "jsonrpc": "2.0",
                "id": perm_id,
                "method": "session/request_permission",
                "params": {"sessionId": "s1", "toolCall": {"toolCallId": "t1"}, "options": []},
            }
            threading.Timer(delay, _write, args=(request,)).start()
            resp = {"jsonrpc": "2.0", "id": req_id, "result": {"permId": perm_id}}
        elif method == "spam_stderr":
            count = int((msg.get("params") or {}).get("bytes", 1000))
            line = "x" * 99 + "\n"
            for _ in range(count // 100):
                sys.stderr.write(line)
            sys.stderr.flush()
            resp = {"jsonrpc": "2.0", "id": req_id, "result": {"spammed": count}}
        elif method == "die":
            sys.exit(0)
        elif req_id is None:
            continue
        else:
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "error": {"code": -32601, "message": f"Method not found: {method}"},
            }

        _write(resp)


if __name__ == "__main__":
    main()
