#!/usr/bin/env python3
"""Scripted fake ACP stdio agent for testing draco_relay.py."""

from __future__ import annotations

import json
import os
import sys
import time


def main() -> None:
    init_count = 0
    pid = os.getpid()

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
            sys.stdout.write(
                json.dumps(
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
                + "\n"
            )
            sys.stdout.flush()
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
                sys.stdout.write(
                    json.dumps(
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
                    + "\n"
                )
                sys.stdout.flush()
                if delay > 0:
                    time.sleep(delay)
            resp = {"jsonrpc": "2.0", "id": req_id, "result": {"streamed": count}}
        elif method == "stats":
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"initCount": init_count, "pid": pid},
            }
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

        sys.stdout.write(json.dumps(resp) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
