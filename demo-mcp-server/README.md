# AgentFlow Hub Demo MCP Server

A tiny, dependency-free MCP **Streamable HTTP** server used by the V1.0-A
slice for local development and controlled acceptance. It exposes two
read-only tools and a set of test-only fault switches. It is **not** a
production server and is not part of the backend build.

- Python 3 standard library only (no `pip install` required).
- Default bind: `127.0.0.1:18081`, MCP endpoint: `POST /mcp`, health: `GET /health`.
- Protocol version: `2025-03-26`.

## Start

```sh
python3 demo-mcp-server/server.py
```

Optional flags / environment variables:

| Flag | Env | Default |
| --- | --- | --- |
| `--host` | `DEMO_MCP_HOST` | `127.0.0.1` |
| `--port` | `DEMO_MCP_PORT` | `18081` |
| `--bearer-token` | `DEMO_MCP_BEARER_TOKEN` | unset |
| `--api-key-header` | `DEMO_MCP_API_KEY_HEADER` | unset |
| `--api-key` | `DEMO_MCP_API_KEY` | unset |
| `--enable-fault-controls` | `DEMO_MCP_ENABLE_FAULT_CONTROLS=true` | off |

When a bearer token and/or API key header is configured, `POST /mcp` requires
the matching credential (`Authorization: Bearer <token>` and/or the configured
header). Missing or wrong credentials return `401`.

## Tools

1. `payment_channel_status_query`
   - Input: `channelCode` (`ALIPAY` / `WECHAT_PAY` / `CARD_GW`), optional
     `windowMinutes` (1–1440).
   - Output: channel health (`HEALTHY` / `DEGRADED` / `OUTAGE`), timeout rate,
     active incident summary and estimated recovery.
2. `merchant_risk_policy_query`
   - Input: `orderNo` or `merchantCode`.
   - Output: read-only risk level, policy hits and review recommendation.

Both tools declare `annotations.readOnlyHint = true`.

## curl / Streamable HTTP examples

Initialize:

```sh
curl -sS http://127.0.0.1:18081/mcp \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl","version":"1.0.0"}}}'
```

List tools:

```sh
curl -sS http://127.0.0.1:18081/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
```

Call a tool:

```sh
curl -sS http://127.0.0.1:18081/mcp \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"payment_channel_status_query","arguments":{"channelCode":"ALIPAY","windowMinutes":30}}}'
```

With bearer auth:

```sh
curl -sS http://127.0.0.1:18081/mcp \
  -H 'Authorization: Bearer demo-token' \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":4,"method":"tools/list"}'
```

If the request asks for `Accept: text/event-stream` (without
`application/json`), the response is delivered as a single SSE message
(`event: message` + `data: <json>`).

## Test-only fault controls

Fault controls are **disabled by default**. Enable them only for tests:

```sh
python3 demo-mcp-server/server.py --enable-fault-controls
# or
DEMO_MCP_ENABLE_FAULT_CONTROLS=true python3 demo-mcp-server/server.py
```

When disabled, `/_test/faults` and `/_test/reset` return `404`.

When enabled, `POST /_test/faults` merges a JSON object into the current fault
state, and `POST /_test/reset` clears it:

```sh
curl -sS http://127.0.0.1:18081/_test/faults \
  -H 'Content-Type: application/json' \
  -d '{"schemaDrift": true}'

curl -sS -X POST http://127.0.0.1:18081/_test/reset \
  -H 'Content-Type: application/json' -d '{}'
```

Supported switches:

| Fault | Effect |
| --- | --- |
| `schemaDrift` | Mutates the payment tool description and schema. |
| `includeUnsupportedTool` | Appends one unsupported-schema tool and one write tool. |
| `omitTools` | Returns an empty `tools/list` result. |
| `isErrorTool` | `tools/call` returns an MCP result with `isError: true`. |
| `invalidJsonRpc` | Returns a non-JSON-RPC payload with HTTP 200. |
| `oversizedBytes` | Pads the response body beyond the given byte count. |
| `delayMs` | Delays the response in bounded sleep steps. |
| `redirectTo` | Returns HTTP 302 with the given `Location`. |
| `sseResponse` | Forces an SSE response. |

## Tests

```sh
python3 -m unittest discover -s demo-mcp-server -p 'test_*.py' -v
```

The suite starts the server on an ephemeral port in a daemon thread via
`create_server(...)`, so it never depends on the default port being free.
