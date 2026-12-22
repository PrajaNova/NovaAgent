# Nova Dash

Live local dashboard for NovaAgent run traces, logcat, and phone memory/temperature.

Run: `python3 tools/nova-dash/server.py` (options: `--port 8765`, `--db ~/.nova-dash/dash.db`, `--serial <adb serial>`, `--no-adb`).
When a phone is attached over USB, the server sets up `adb reverse tcp:8765 tcp:8765`, streams debug-build turns live, tails NovaAgent logcat, and polls PSS/temperature. Click **Import from phone** to pull past turns from `traces.db`.

Quick manual test with `--no-adb`:
```bash
python3 tools/nova-dash/server.py --no-adb --port 8765
curl -X POST http://127.0.0.1:8765/ingest -H 'Content-Type: application/x-ndjson' --data-binary $'{"type":"turn_start","key":"1-1700000000000","t":0,"turn_id":1,"source":"brain","model":"qwen3_1_7b","input":"set a timer","started_at_ms":1700000000000}\n{"type":"span_start","key":"1-1700000000000","t":5,"seq":0,"kind":"llm","name":"llm#1","input":"router"}\n{"type":"tokens","key":"1-1700000000000","t":20,"seq":0,"text":"route: chat"}\n{"type":"span_end","key":"1-1700000000000","t":40,"seq":0,"kind":"llm","name":"llm#1","offset_ms":5,"duration_ms":35,"input":"router","output":"route: chat","is_error":false}\n{"type":"turn_end","key":"1-1700000000000","t":50,"status":"ok","error":null,"tainted":false,"output":"Done","duration_ms":50,"trace_id":1}'
```
