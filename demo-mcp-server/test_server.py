#!/usr/bin/env python3
"""Unit tests for the AgentFlow Hub demo MCP server."""

import contextlib
import http.client
import json
import threading
import time
import unittest

from server import PROTOCOL_VERSION, SERVICE_NAME, create_server


@contextlib.contextmanager
def running_server(**kwargs):
    server = create_server("127.0.0.1", 0, **kwargs)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_address[1]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def http_request(port, method, path, body=None, headers=None):
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
    data = None
    if body is not None:
        if isinstance(body, (bytes, bytearray)):
            data = bytes(body)
        else:
            data = json.dumps(body).encode("utf-8")
    connection.request(method, path, body=data, headers=headers or {})
    response = connection.getresponse()
    raw = response.read()
    status = response.status
    response_headers = {key.lower(): value for key, value in response.getheaders()}
    connection.close()
    return status, response_headers, raw


def rpc(port, method, params=None, rpc_id=1, headers=None):
    payload = {"jsonrpc": "2.0", "id": rpc_id, "method": method}
    if params is not None:
        payload["params"] = params
    request_headers = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
    }
    if headers:
        request_headers.update(headers)
    status, response_headers, raw = http_request(
        port, "POST", "/mcp", payload, request_headers
    )
    body = json.loads(raw.decode("utf-8")) if raw else None
    return status, response_headers, body


class DemoHealthAndProtocolTests(unittest.TestCase):
    def test_health(self):
        with running_server() as port:
            status, headers, raw = http_request(port, "GET", "/health")
            self.assertEqual(status, 200)
            self.assertTrue(headers["content-type"].startswith("application/json"))
            body = json.loads(raw)
            self.assertEqual(body["status"], "ok")
            self.assertEqual(body["service"], SERVICE_NAME)

    def test_initialize_returns_protocol_and_session_headers(self):
        with running_server() as port:
            status, headers, body = rpc(
                port,
                "initialize",
                {
                    "protocolVersion": PROTOCOL_VERSION,
                    "capabilities": {},
                    "clientInfo": {"name": "unittest", "version": "1.0.0"},
                },
            )
            self.assertEqual(status, 200)
            result = body["result"]
            self.assertEqual(result["protocolVersion"], PROTOCOL_VERSION)
            self.assertEqual(result["capabilities"], {"tools": {"listChanged": False}})
            self.assertEqual(result["serverInfo"]["name"], SERVICE_NAME)
            self.assertIn("mcp-session-id", headers)
            self.assertTrue(headers["mcp-session-id"])
            self.assertEqual(headers["mcp-protocol-version"], PROTOCOL_VERSION)

    def test_notifications_initialized_returns_202(self):
        with running_server() as port:
            status, headers, raw = http_request(
                port,
                "POST",
                "/mcp",
                {"jsonrpc": "2.0", "method": "notifications/initialized"},
                {"Content-Type": "application/json"},
            )
            self.assertEqual(status, 202)
            self.assertEqual(raw, b"")

    def test_tools_list_returns_the_two_read_only_tools(self):
        with running_server() as port:
            status, headers, body = rpc(port, "tools/list")
            self.assertEqual(status, 200)
            tools = {tool["name"]: tool for tool in body["result"]["tools"]}
            self.assertEqual(
                set(tools),
                {"payment_channel_status_query", "merchant_risk_policy_query"},
            )

            payment = tools["payment_channel_status_query"]
            self.assertTrue(payment["annotations"]["readOnlyHint"])
            self.assertFalse(payment["annotations"]["destructiveHint"])
            self.assertTrue(payment["annotations"]["idempotentHint"])
            self.assertFalse(payment["annotations"]["openWorldHint"])
            schema = payment["inputSchema"]
            self.assertEqual(schema["type"], "object")
            self.assertEqual(
                schema["properties"]["channelCode"]["enum"],
                ["ALIPAY", "WECHAT_PAY", "CARD_GW"],
            )
            self.assertEqual(schema["properties"]["channelCode"]["minLength"], 1)
            self.assertEqual(schema["properties"]["channelCode"]["maxLength"], 32)
            self.assertEqual(schema["properties"]["windowMinutes"]["type"], "integer")
            self.assertEqual(schema["properties"]["windowMinutes"]["minimum"], 1)
            self.assertEqual(schema["properties"]["windowMinutes"]["maximum"], 1440)
            self.assertEqual(schema["required"], ["channelCode"])
            self.assertFalse(schema["additionalProperties"])

            risk = tools["merchant_risk_policy_query"]
            self.assertTrue(risk["annotations"]["readOnlyHint"])
            risk_schema = risk["inputSchema"]
            self.assertIn("orderNo", risk_schema["properties"])
            self.assertIn("merchantCode", risk_schema["properties"])
            self.assertEqual(
                risk_schema["anyOf"],
                [{"required": ["orderNo"]}, {"required": ["merchantCode"]}],
            )
            self.assertFalse(risk_schema["additionalProperties"])

    def test_tools_call_payment_channel_status(self):
        expected = {
            "ALIPAY": "DEGRADED",
            "WECHAT_PAY": "HEALTHY",
            "CARD_GW": "OUTAGE",
        }
        with running_server() as port:
            for channel, status_value in expected.items():
                status, headers, body = rpc(
                    port,
                    "tools/call",
                    {
                        "name": "payment_channel_status_query",
                        "arguments": {"channelCode": channel, "windowMinutes": 30},
                    },
                )
                self.assertEqual(status, 200)
                result = body["result"]
                self.assertFalse(result["isError"])
                self.assertEqual(result["structuredContent"]["status"], status_value)
                self.assertEqual(result["structuredContent"]["channelCode"], channel)
                self.assertEqual(result["content"][0]["type"], "text")
                self.assertEqual(
                    json.loads(result["content"][0]["text"]),
                    result["structuredContent"],
                )

    def test_tools_call_merchant_risk_policy(self):
        with running_server() as port:
            status, headers, body = rpc(
                port,
                "tools/call",
                {
                    "name": "merchant_risk_policy_query",
                    "arguments": {"orderNo": "order_1024"},
                },
            )
            self.assertEqual(status, 200)
            self.assertEqual(body["result"]["structuredContent"]["riskLevel"], "LOW")

            status, headers, body = rpc(
                port,
                "tools/call",
                {
                    "name": "merchant_risk_policy_query",
                    "arguments": {"orderNo": "order_risk_hold"},
                },
            )
            self.assertEqual(status, 200)
            self.assertEqual(body["result"]["structuredContent"]["riskLevel"], "HIGH")

            status, headers, body = rpc(
                port,
                "tools/call",
                {
                    "name": "merchant_risk_policy_query",
                    "arguments": {"merchantCode": "M_HIGH_RISK"},
                },
            )
            self.assertEqual(body["result"]["structuredContent"]["riskLevel"], "HIGH")


class DemoAuthTests(unittest.TestCase):
    def test_bearer_token_auth(self):
        with running_server(bearer_token="secret-token") as port:
            status, headers, body = rpc(port, "initialize", {})
            self.assertEqual(status, 401)

            status, headers, body = rpc(
                port, "initialize", {}, headers={"Authorization": "Bearer wrong"}
            )
            self.assertEqual(status, 401)

            status, headers, body = rpc(
                port,
                "initialize",
                {},
                headers={"Authorization": "Bearer secret-token"},
            )
            self.assertEqual(status, 200)
            self.assertIn("result", body)

    def test_api_key_header_auth(self):
        with running_server(
            api_key_header="X-Demo-Api-Key", api_key="key-123"
        ) as port:
            status, headers, body = rpc(port, "initialize", {})
            self.assertEqual(status, 401)

            status, headers, body = rpc(
                port, "initialize", {}, headers={"X-Demo-Api-Key": "wrong"}
            )
            self.assertEqual(status, 401)

            status, headers, body = rpc(
                port, "initialize", {}, headers={"X-Demo-Api-Key": "key-123"}
            )
            self.assertEqual(status, 200)
            self.assertIn("result", body)


class DemoFaultControlsDisabledTests(unittest.TestCase):
    def test_fault_endpoints_return_404_by_default(self):
        with running_server() as port:
            for path in ("/_test/faults", "/_test/reset"):
                status, headers, raw = http_request(
                    port,
                    "POST",
                    path,
                    {"schemaDrift": True},
                    {"Content-Type": "application/json"},
                )
                self.assertEqual(status, 404)


class DemoFaultModeTests(unittest.TestCase):
    def setUp(self):
        self._server = create_server(
            "127.0.0.1", 0, enable_fault_controls=True
        )
        self._thread = threading.Thread(
            target=self._server.serve_forever, daemon=True
        )
        self._thread.start()
        self.port = self._server.server_address[1]
        self.addCleanup(self._shutdown)

    def _shutdown(self):
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=5)

    def _set_faults(self, **faults):
        status, headers, body = http_request(
            self.port,
            "POST",
            "/_test/faults",
            faults,
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        return body

    def test_sse_response_fault(self):
        self._set_faults(sseResponse=True)
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        self.assertTrue(headers["content-type"].startswith("text/event-stream"))
        text = raw.decode("utf-8")
        prefix = "event: message\ndata: "
        self.assertTrue(text.startswith(prefix))
        payload = json.loads(text[len(prefix):].strip())
        self.assertEqual(
            payload["result"]["tools"][0]["name"], "payment_channel_status_query"
        )

    def test_accept_event_stream_triggers_sse_without_fault(self):
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
            {"Content-Type": "application/json", "Accept": "text/event-stream"},
        )
        self.assertEqual(status, 200)
        self.assertTrue(headers["content-type"].startswith("text/event-stream"))
        self.assertTrue(raw.startswith(b"event: message\ndata: "))

    def test_schema_drift(self):
        self._set_faults(schemaDrift=True)
        status, headers, body = rpc(self.port, "tools/list")
        self.assertEqual(status, 200)
        payment = [
            tool
            for tool in body["result"]["tools"]
            if tool["name"] == "payment_channel_status_query"
        ][0]
        self.assertIn("fault control", payment["description"])
        self.assertEqual(
            payment["inputSchema"]["properties"]["windowMinutes"]["maximum"], 720
        )
        self.assertIn("region", payment["inputSchema"]["properties"])

    def test_include_unsupported_tools(self):
        self._set_faults(includeUnsupportedTool=True)
        status, headers, body = rpc(self.port, "tools/list")
        self.assertEqual(status, 200)
        tools = {tool["name"]: tool for tool in body["result"]["tools"]}
        self.assertIn("unsupported_schema_tool", tools)
        self.assertIn("dangerous_write_tool", tools)
        unsupported = tools["unsupported_schema_tool"]
        self.assertEqual(
            unsupported["inputSchema"]["properties"]["amount"]["type"], "number"
        )
        self.assertIn("$ref", unsupported["inputSchema"]["properties"]["payload"])
        dangerous = tools["dangerous_write_tool"]
        self.assertFalse(dangerous["annotations"]["readOnlyHint"])
        self.assertTrue(dangerous["annotations"]["destructiveHint"])

    def test_omit_tools(self):
        self._set_faults(omitTools=True)
        status, headers, body = rpc(self.port, "tools/list")
        self.assertEqual(status, 200)
        self.assertEqual(body["result"]["tools"], [])

    def test_omit_tools_by_name_list(self):
        self._set_faults(omitTools=["merchant_risk_policy_query"])
        status, headers, body = rpc(self.port, "tools/list")
        self.assertEqual(status, 200)
        names = {tool["name"] for tool in body["result"]["tools"]}
        self.assertEqual(names, {"payment_channel_status_query"})

    def test_is_error_tool(self):
        self._set_faults(isErrorTool=True)
        status, headers, body = rpc(
            self.port,
            "tools/call",
            {
                "name": "payment_channel_status_query",
                "arguments": {"channelCode": "ALIPAY"},
            },
        )
        self.assertEqual(status, 200)
        self.assertTrue(body["result"]["isError"])

    def test_is_error_tool_by_name_list(self):
        self._set_faults(isErrorTool=["merchant_risk_policy_query"])
        status, headers, body = rpc(
            self.port,
            "tools/call",
            {
                "name": "payment_channel_status_query",
                "arguments": {"channelCode": "ALIPAY"},
            },
        )
        self.assertEqual(status, 200)
        self.assertFalse(body["result"]["isError"])

        status, headers, body = rpc(
            self.port,
            "tools/call",
            {
                "name": "merchant_risk_policy_query",
                "arguments": {"orderNo": "order_1024"},
            },
        )
        self.assertEqual(status, 200)
        self.assertTrue(body["result"]["isError"])
        self.assertEqual(
            body["result"]["structuredContent"]["tool"],
            "merchant_risk_policy_query",
        )

    def test_large_content_bytes_fault_and_reset(self):
        self._set_faults(largeContentBytes=70000)
        status, headers, body = rpc(
            self.port,
            "tools/call",
            {
                "name": "payment_channel_status_query",
                "arguments": {"channelCode": "ALIPAY"},
            },
        )
        self.assertEqual(status, 200)
        result = body["result"]
        self.assertFalse(result["isError"])
        self.assertEqual(len(result["structuredContent"]["diagnosticDump"]), 70000)
        self.assertEqual(
            json.loads(result["content"][0]["text"]),
            result["structuredContent"],
        )

        status, headers, raw = http_request(
            self.port,
            "POST",
            "/_test/reset",
            {},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(raw)["faults"]["largeContentBytes"], 0)
        status, headers, body = rpc(
            self.port,
            "tools/call",
            {
                "name": "payment_channel_status_query",
                "arguments": {"channelCode": "ALIPAY"},
            },
        )
        self.assertNotIn("diagnosticDump", body["result"]["structuredContent"])

    def test_invalid_json_rpc(self):
        self._set_faults(invalidJsonRpc=True)
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        body = json.loads(raw)
        self.assertNotIn("jsonrpc", body)

    def test_oversized_bytes(self):
        self._set_faults(oversizedBytes=4096)
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        self.assertGreater(len(raw), 4096)
        self.assertIn("result", json.loads(raw))

    def test_delay_ms(self):
        self._set_faults(delayMs=150)
        start = time.monotonic()
        status, headers, body = rpc(self.port, "tools/list")
        elapsed = time.monotonic() - start
        self.assertEqual(status, 200)
        self.assertGreaterEqual(elapsed, 0.14)

    def test_redirect_to(self):
        self._set_faults(redirectTo="http://example.invalid/redirect")
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/mcp",
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list"},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 302)
        self.assertEqual(headers["location"], "http://example.invalid/redirect")

    def test_reset(self):
        self._set_faults(omitTools=True, sseResponse=True)
        status, headers, raw = http_request(
            self.port,
            "POST",
            "/_test/reset",
            {},
            {"Content-Type": "application/json"},
        )
        self.assertEqual(status, 200)
        reset_body = json.loads(raw)
        self.assertFalse(reset_body["faults"]["omitTools"])
        self.assertFalse(reset_body["faults"]["sseResponse"])
        status, headers, body = rpc(self.port, "tools/list")
        self.assertEqual(len(body["result"]["tools"]), 2)


if __name__ == "__main__":
    unittest.main()
