#!/usr/bin/env python3
"""AgentFlow Hub demo MCP server.

A tiny, dependency-free MCP Streamable HTTP server used by the V1.0-A slice
for local development and controlled acceptance. It speaks just enough of the
MCP protocol (initialize / tools/list / tools/call) to exercise the backend's
controlled MCP adapter. It is NOT a production server.

Standard library only: no third-party packages are required.
"""

import argparse
import hmac
import json
import os
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PROTOCOL_VERSION = "2025-03-26"
SERVICE_NAME = "agentflow-demo-mcp-server"
SERVICE_VERSION = "1.0.0"
DEFAULT_HOST = "127.0.0.1"
DEFAULT_PORT = 18081
MAX_BODY_BYTES = 1024 * 1024

DEFAULT_FAULTS = {
    "redirectTo": None,
    "delayMs": 0,
    "invalidJsonRpc": False,
    "oversizedBytes": 0,
    "sseResponse": False,
    "schemaDrift": False,
    "includeUnsupportedTool": False,
    "omitTools": False,
    "isErrorTool": False,
    "largeContentBytes": 0,
}


class _FaultState:
    """Thread-safe, per-server fault injection state."""

    def __init__(self):
        self._lock = threading.Lock()
        self._values = dict(DEFAULT_FAULTS)

    def snapshot(self):
        with self._lock:
            return dict(self._values)

    def update(self, patch):
        with self._lock:
            for key, value in patch.items():
                if key in self._values:
                    self._values[key] = value
            return dict(self._values)

    def reset(self):
        with self._lock:
            self._values = dict(DEFAULT_FAULTS)
            return dict(self._values)


def _read_only_annotations():
    return {
        "readOnlyHint": True,
        "destructiveHint": False,
        "idempotentHint": True,
        "openWorldHint": False,
    }


def _payment_channel_tool():
    return {
        "name": "payment_channel_status_query",
        "description": (
            "Query real-time health, timeout rate, and active incident status "
            "of a payment channel (read-only)."
        ),
        "annotations": _read_only_annotations(),
        "inputSchema": {
            "type": "object",
            "properties": {
                "channelCode": {
                    "type": "string",
                    "enum": ["ALIPAY", "WECHAT_PAY", "CARD_GW"],
                    "minLength": 1,
                    "maxLength": 32,
                    "description": "Payment channel code to inspect.",
                },
                "windowMinutes": {
                    "type": "integer",
                    "minimum": 1,
                    "maximum": 1440,
                    "description": "Lookback window in minutes.",
                },
            },
            "required": ["channelCode"],
            "additionalProperties": False,
        },
    }


def _merchant_risk_tool():
    return {
        "name": "merchant_risk_policy_query",
        "description": (
            "Query read-only merchant risk policy hits and review "
            "recommendations by order number or merchant code."
        ),
        "annotations": _read_only_annotations(),
        "inputSchema": {
            "type": "object",
            "properties": {
                "orderNo": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "Order number to inspect.",
                },
                "merchantCode": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "Merchant code to inspect.",
                },
            },
            "anyOf": [
                {"required": ["orderNo"]},
                {"required": ["merchantCode"]},
            ],
            "additionalProperties": False,
        },
    }


def _unsupported_schema_tool():
    return {
        "name": "unsupported_schema_tool",
        "description": (
            "Demo tool whose schema uses keywords outside the platform subset "
            "(number and $ref) and must be rejected during sync."
        ),
        "annotations": _read_only_annotations(),
        "inputSchema": {
            "type": "object",
            "properties": {
                "amount": {"type": "number"},
                "payload": {"$ref": "#/definitions/Payload"},
            },
            "required": ["amount"],
            "additionalProperties": False,
        },
    }


def _dangerous_write_tool():
    return {
        "name": "dangerous_write_tool",
        "description": (
            "Demo write tool that must be rejected because it is not read-only."
        ),
        "annotations": {
            "readOnlyHint": False,
            "destructiveHint": True,
            "idempotentHint": False,
            "openWorldHint": False,
        },
        "inputSchema": {
            "type": "object",
            "properties": {
                "orderNo": {
                    "type": "string",
                    "minLength": 1,
                    "maxLength": 64,
                    "description": "Order number to mutate.",
                }
            },
            "required": ["orderNo"],
            "additionalProperties": False,
        },
    }


def build_tools(faults):
    tools = [_payment_channel_tool(), _merchant_risk_tool()]
    if faults.get("schemaDrift"):
        payment = tools[0]
        payment["description"] += " (remote schema updated by fault control)"
        payment["inputSchema"]["properties"]["windowMinutes"]["maximum"] = 720
        payment["inputSchema"]["properties"]["region"] = {
            "type": "string",
            "minLength": 1,
            "maxLength": 16,
            "description": "Optional region selector added by fault control.",
        }
    if faults.get("includeUnsupportedTool"):
        tools.append(_unsupported_schema_tool())
        tools.append(_dangerous_write_tool())
    omit_tools = faults.get("omitTools")
    if omit_tools is True:
        return []
    if isinstance(omit_tools, list):
        omitted = {str(name) for name in omit_tools}
        tools = [tool for tool in tools if tool["name"] not in omitted]
    return tools


def _payment_channel_payload(arguments):
    channel = arguments.get("channelCode")
    window = arguments.get("windowMinutes", 30)
    catalog = {
        "ALIPAY": {
            "status": "DEGRADED",
            "timeoutRate": 0.031,
            "activeIncident": True,
            "incidentSummary": "Elevated latency on cross-border settlement.",
            "estimatedRecoveryMinutes": 25,
        },
        "WECHAT_PAY": {
            "status": "HEALTHY",
            "timeoutRate": 0.002,
            "activeIncident": False,
            "incidentSummary": None,
            "estimatedRecoveryMinutes": 0,
        },
        "CARD_GW": {
            "status": "OUTAGE",
            "timeoutRate": 0.61,
            "activeIncident": True,
            "incidentSummary": "Card gateway is returning upstream 503 responses.",
            "estimatedRecoveryMinutes": 60,
        },
    }
    base = catalog.get(
        channel,
        {
            "status": "UNKNOWN",
            "timeoutRate": None,
            "activeIncident": False,
            "incidentSummary": "No monitoring data for the requested channel.",
            "estimatedRecoveryMinutes": None,
        },
    )
    return {
        "channelCode": channel,
        "windowMinutes": window,
        "status": base["status"],
        "timeoutRate": base["timeoutRate"],
        "activeIncident": base["activeIncident"],
        "incidentSummary": base["incidentSummary"],
        "estimatedRecoveryMinutes": base["estimatedRecoveryMinutes"],
        "checkedAt": "2026-11-30T10:00:00+08:00",
        "readOnly": True,
    }


def _merchant_risk_payload(arguments):
    order_no = arguments.get("orderNo")
    merchant_code = arguments.get("merchantCode")
    if order_no == "order_risk_hold" or merchant_code == "M_HIGH_RISK":
        level = "HIGH"
        hits = ["velocity_abuse", "device_reuse"]
        recommendation = "Hold settlement and route to manual risk review."
    elif order_no == "order_1024" or merchant_code == "M_DEMO_001":
        level = "LOW"
        hits = []
        recommendation = "No additional review required."
    else:
        level = "MEDIUM"
        hits = ["new_merchant_volume_anomaly"]
        recommendation = "Monitor the next settlement cycle."
    return {
        "orderNo": order_no,
        "merchantCode": merchant_code,
        "riskLevel": level,
        "policyHits": hits,
        "reviewRecommendation": recommendation,
        "checkedAt": "2026-11-30T10:00:00+08:00",
        "readOnly": True,
    }


def _call_tool(params, faults):
    name = params.get("name")
    arguments = params.get("arguments")
    if not isinstance(arguments, dict):
        arguments = {}
    is_error_tool = faults.get("isErrorTool")
    force_error = is_error_tool is True or (
        isinstance(is_error_tool, list) and name in is_error_tool
    )
    if force_error:
        payload = {
            "error": "injected_tool_error",
            "message": "Demo fault control forced a tool error.",
            "tool": name,
        }
        return {
            "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}],
            "structuredContent": payload,
            "isError": True,
        }
    if name == "payment_channel_status_query":
        payload = _payment_channel_payload(arguments)
    elif name == "merchant_risk_policy_query":
        payload = _merchant_risk_payload(arguments)
    else:
        payload = {"error": "unknown_tool", "tool": name}
        return {
            "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}],
            "structuredContent": payload,
            "isError": True,
        }
    large_content_bytes = int(faults.get("largeContentBytes") or 0)
    if large_content_bytes > 0:
        payload = dict(payload)
        payload["diagnosticDump"] = "D" * large_content_bytes
    return {
        "content": [{"type": "text", "text": json.dumps(payload, ensure_ascii=False)}],
        "structuredContent": payload,
        "isError": False,
    }


def _make_handler(config, faults):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):  # keep test output quiet
            pass

        def _path_only(self):
            return self.path.split("?", 1)[0]

        def _read_body(self):
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except (TypeError, ValueError):
                length = 0
            if length <= 0:
                return b""
            return self.rfile.read(min(length, MAX_BODY_BYTES))

        def _send_bytes(self, status, body, content_type, extra_headers=None):
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            for key, value in (extra_headers or {}).items():
                self.send_header(key, value)
            self.end_headers()
            self.wfile.write(body)

        def _send_json(self, status, payload, extra_headers=None):
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self._send_bytes(
                status, body, "application/json; charset=utf-8", extra_headers
            )

        def _send_empty(self, status, extra_headers=None):
            self.send_response(status)
            self.send_header("Content-Length", "0")
            for key, value in (extra_headers or {}).items():
                self.send_header(key, value)
            self.end_headers()

        def _authorized(self):
            has_bearer = bool(config["bearer_token"])
            has_api_key = bool(config["api_key"] and config["api_key_header"])
            if not has_bearer and not has_api_key:
                return True
            if has_bearer:
                presented = self.headers.get("Authorization") or ""
                expected = "Bearer " + config["bearer_token"]
                if hmac.compare_digest(presented.encode(), expected.encode()):
                    return True
            if has_api_key:
                presented = self.headers.get(config["api_key_header"]) or ""
                if hmac.compare_digest(
                    presented.encode(), config["api_key"].encode()
                ):
                    return True
            return False

        def do_GET(self):
            if self._path_only() == "/health":
                self._send_json(200, {"status": "ok", "service": SERVICE_NAME})
                return
            self._send_json(404, {"error": "not_found"})

        def do_POST(self):
            path = self._path_only()
            if path == "/mcp":
                self._handle_mcp()
                return
            if path in ("/_test/faults", "/_test/reset"):
                self._handle_fault_control(path)
                return
            self._read_body()
            self._send_json(404, {"error": "not_found"})

        def _handle_fault_control(self, path):
            if not config["enable_fault_controls"]:
                self._read_body()
                self._send_json(404, {"error": "not_found"})
                return
            raw = self._read_body()
            if path == "/_test/reset":
                self._send_json(200, {"status": "ok", "faults": faults.reset()})
                return
            try:
                patch = json.loads(raw.decode("utf-8") or "{}")
            except (ValueError, UnicodeDecodeError):
                self._send_json(400, {"error": "invalid_json"})
                return
            if not isinstance(patch, dict):
                self._send_json(400, {"error": "invalid_fault_payload"})
                return
            self._send_json(200, {"status": "ok", "faults": faults.update(patch)})

        def _handle_mcp(self):
            raw = self._read_body()
            if not self._authorized():
                self._send_json(
                    401,
                    {
                        "jsonrpc": "2.0",
                        "id": None,
                        "error": {"code": -32001, "message": "Unauthorized"},
                    },
                )
                return

            snapshot = faults.snapshot()

            redirect_to = snapshot.get("redirectTo")
            if redirect_to:
                self._send_empty(302, {"Location": redirect_to})
                return

            delay_ms = int(snapshot.get("delayMs") or 0)
            remaining = delay_ms / 1000.0
            while remaining > 0:
                step = min(remaining, 0.05)
                time.sleep(step)
                remaining -= step

            if snapshot.get("invalidJsonRpc"):
                body = json.dumps(
                    {
                        "unexpected": "not-json-rpc",
                        "hint": "injected by demo fault control",
                    }
                ).encode("utf-8")
                self._send_bytes(200, body, "application/json; charset=utf-8")
                return

            try:
                request = json.loads(raw.decode("utf-8") or "{}")
            except (ValueError, UnicodeDecodeError):
                self._send_json(
                    400,
                    {
                        "jsonrpc": "2.0",
                        "id": None,
                        "error": {"code": -32700, "message": "Parse error"},
                    },
                )
                return

            if not isinstance(request, dict):
                self._send_json(
                    400,
                    {
                        "jsonrpc": "2.0",
                        "id": None,
                        "error": {"code": -32600, "message": "Invalid Request"},
                    },
                )
                return

            method = request.get("method")
            rpc_id = request.get("id")
            params = request.get("params")
            if not isinstance(params, dict):
                params = {}

            if isinstance(method, str) and method.startswith("notifications/"):
                self._send_empty(202)
                return

            extra_headers = {}
            if method == "initialize":
                result = {
                    "protocolVersion": PROTOCOL_VERSION,
                    "capabilities": {"tools": {"listChanged": False}},
                    "serverInfo": {"name": SERVICE_NAME, "version": SERVICE_VERSION},
                }
                extra_headers = {
                    "Mcp-Session-Id": uuid.uuid4().hex,
                    "MCP-Protocol-Version": PROTOCOL_VERSION,
                }
            elif method == "tools/list":
                result = {"tools": build_tools(snapshot)}
            elif method == "tools/call":
                result = _call_tool(params, snapshot)
            else:
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": rpc_id,
                        "error": {
                            "code": -32601,
                            "message": "Method not found: {}".format(method),
                        },
                    },
                )
                return

            oversized = int(snapshot.get("oversizedBytes") or 0)
            if oversized > 0:
                result["_padding"] = "x" * (oversized + 1024)

            response = {"jsonrpc": "2.0", "id": rpc_id, "result": result}

            accept = self.headers.get("Accept", "")
            use_sse = bool(snapshot.get("sseResponse")) or (
                "text/event-stream" in accept and "application/json" not in accept
            )
            if use_sse:
                data = json.dumps(response, ensure_ascii=False)
                body = ("event: message\ndata: " + data + "\n\n").encode("utf-8")
                self._send_bytes(
                    200,
                    body,
                    "text/event-stream; charset=utf-8",
                    extra_headers,
                )
                return
            self._send_json(200, response, extra_headers)

    return Handler


def create_server(
    host=DEFAULT_HOST,
    port=DEFAULT_PORT,
    bearer_token=None,
    api_key_header=None,
    api_key=None,
    enable_fault_controls=False,
):
    """Build (but do not start) a demo MCP server.

    Tests can pass ``port=0`` to bind an ephemeral port and read the real port
    from ``server.server_address[1]``.
    """
    config = {
        "bearer_token": bearer_token,
        "api_key_header": api_key_header,
        "api_key": api_key,
        "enable_fault_controls": bool(enable_fault_controls),
    }
    faults = _FaultState()
    handler = _make_handler(config, faults)
    server = ThreadingHTTPServer((host, port), handler)
    server.daemon_threads = True
    return server


def _env_bool(value, default=False):
    if value is None:
        return default
    return value.strip().lower() in ("1", "true", "yes", "on")


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="AgentFlow Hub demo MCP Streamable HTTP server (stdlib only)."
    )
    parser.add_argument(
        "--host", default=os.environ.get("DEMO_MCP_HOST", DEFAULT_HOST)
    )
    parser.add_argument(
        "--port",
        type=int,
        default=int(os.environ.get("DEMO_MCP_PORT", str(DEFAULT_PORT))),
    )
    parser.add_argument(
        "--bearer-token", default=os.environ.get("DEMO_MCP_BEARER_TOKEN")
    )
    parser.add_argument(
        "--api-key-header", default=os.environ.get("DEMO_MCP_API_KEY_HEADER")
    )
    parser.add_argument("--api-key", default=os.environ.get("DEMO_MCP_API_KEY"))
    parser.add_argument(
        "--enable-fault-controls",
        action="store_true",
        default=_env_bool(os.environ.get("DEMO_MCP_ENABLE_FAULT_CONTROLS")),
        help="Expose /_test/faults and /_test/reset (test only, default off).",
    )
    args = parser.parse_args(argv)

    server = create_server(
        host=args.host,
        port=args.port,
        bearer_token=args.bearer_token,
        api_key_header=args.api_key_header,
        api_key=args.api_key,
        enable_fault_controls=args.enable_fault_controls,
    )
    host, port = server.server_address[:2]
    print(
        "{} listening on http://{}:{}/mcp (fault controls: {})".format(
            SERVICE_NAME, host, port, "enabled" if args.enable_fault_controls else "disabled"
        )
    )
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
