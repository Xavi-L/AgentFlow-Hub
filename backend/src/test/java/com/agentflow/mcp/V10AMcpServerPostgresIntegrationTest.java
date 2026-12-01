package com.agentflow.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.user.model.AppUser;
import com.agentflow.user.security.JwtService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real disposable PostgreSQL 18 plus a real loopback {@code demo-mcp-server} subprocess.
 *
 * <p>This suite proves the V1.0-A data constraints, ADMIN-only HTTP boundary, SSRF/allowlist
 * behavior, secret-ref zero-leakage, real Streamable HTTP synchronization (JSON and SSE), schema
 * drift governance and failure classification. It does not execute MCP {@code tools/call}; Agent
 * binding and MCP execution remain V1.0-B work.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V10AMcpServerPostgresIntegrationTest {

    static final long ADMIN_ID = 8101L;
    static final long USER_ID = 8102L;
    static final long AGENT_ID = 8103L;
    static final long ORDER_TOOL = 270000000000000001L;

    static final String SECRET = "v10a-top-secret-demo-token";
    static final String SECRET_REF = "agentflow.mcp.secrets.demo-token";
    static final String PAYMENT_TOOL = "payment_channel_status_query";
    static final String MERCHANT_TOOL = "merchant_risk_policy_query";

    static final HttpClient DEMO_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    static final ObjectMapper FAULT_JSON = new ObjectMapper();

    static volatile Process demoProcess;
    static volatile int demoPort;

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;

    String adminToken;
    String userToken;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        registry.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        registry.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        registry.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        registry.add("agentflow.mcp.require-https", () -> "true");
        registry.add("agentflow.mcp.allow-loopback-for-local", () -> "true");
        registry.add("agentflow.mcp.allowed-hosts", () -> "127.0.0.1:" + demoPort);
        registry.add("agentflow.mcp.secrets.demo-token", () -> SECRET);
        registry.add("agentflow.mcp.max-response-bytes", () -> "262144");
        registry.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        registry.add("logging.level.com.agentflow", () -> "WARN");
    }

    @BeforeAll
    static void startDemoServer() throws Exception {
        Path repoRoot = resolveRepoRoot();
        Path script = repoRoot.resolve("demo-mcp-server/server.py");
        assertThat(Files.isRegularFile(script))
                .as("demo-mcp-server/server.py must exist")
                .isTrue();
        demoPort = freePort();
        ProcessBuilder builder = new ProcessBuilder(
                "python3",
                script.toString(),
                "--host", "127.0.0.1",
                "--port", String.valueOf(demoPort),
                "--bearer-token", SECRET,
                "--enable-fault-controls"
        );
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        demoProcess = builder.start();
        waitForHealth();
    }

    @AfterAll
    static void stopDemoServer() {
        Process process = demoProcess;
        demoProcess = null;
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        demoPost("/_test/reset", Map.of());
        jdbc.execute("TRUNCATE agent_app, knowledge_base CASCADE");
        jdbc.update("DELETE FROM tool_definition WHERE type = 'MCP'");
        jdbc.update("DELETE FROM mcp_server");
        jdbc.update("DELETE FROM app_user");
        jdbc.update("""
                INSERT INTO app_user(id, username, email, password_hash, display_name, role)
                VALUES (?, 'v10a-admin', 'v10a-admin@example.test', 'hash', 'V10A Admin', 'ADMIN'),
                       (?, 'v10a-user', 'v10a-user@example.test', 'hash', 'V10A User', 'USER')
                """, ADMIN_ID, USER_ID);
        jdbc.update("""
                INSERT INTO agent_app(id, user_id, name, system_prompt, model_provider, model_name)
                VALUES (?, ?, 'V10A Agent', 'You are a controlled test agent.', 'openai-compatible', 'controlled-model')
                """, AGENT_ID, USER_ID);
        adminToken = token(ADMIN_ID);
        userToken = token(USER_ID);
    }

    @Test
    void a02DatabaseConstraintsAndV1ToV24Compatibility() {
        List<Map<String, Object>> builtins = jdbc.queryForList("""
                SELECT tool_code, status, mcp_server_id
                FROM tool_definition
                WHERE tool_code IN ('order_query', 'payment_log_query', 'report_generate')
                ORDER BY tool_code
                """);
        assertThat(builtins).hasSize(3);
        assertThat(builtins).allSatisfy(row -> {
            assertThat(row.get("status")).isEqualTo("ACTIVE");
            assertThat(row.get("mcp_server_id")).isNull();
        });

        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8201, 'bad__code', 'Bad', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, NULL, 5000, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8202, 'v10a-stdio', 'Stdio', '', 'STDIO', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, NULL, 5000, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8203, 'v10a-bearer-null', 'Bearer', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'BEARER_TOKEN', NULL, NULL, 5000, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8204, 'v10a-none-secret', 'None', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, 'not-null', 5000, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8205, 'v10a-timeout', 'Timeout', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, NULL, 100, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8206, 'v10a-maxtools', 'MaxTools', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, NULL, 5000, 101, 'ACTIVE', 8101)
                """);

        jdbc.update("""
                INSERT INTO mcp_server(id, server_code, name, description, transport_type, endpoint_url,
                    auth_type, auth_header_name, secret_ref, timeout_ms, max_tools, status, created_by)
                VALUES (8210, 'v10a_constraint', 'Constraint', '', 'STREAMABLE_HTTP', 'http://127.0.0.1:1/mcp',
                    'NONE', NULL, NULL, 5000, 32, 'ACTIVE', 8101)
                """);
        assertRejected("""
                INSERT INTO tool_definition(id, mcp_server_id, tool_code, name, description, type,
                    input_schema, output_schema, config, timeout_ms, permission_level, status)
                VALUES (8301, NULL, 'mcp__v10a_constraint__null', 'Null Tool', 'Read-only tool', 'MCP',
                    '{}'::jsonb, '{}'::jsonb, '{"remoteToolName":"null_tool"}'::jsonb, 5000, 'MEDIUM', 'DISABLED')
                """);
        jdbc.update("""
                INSERT INTO tool_definition(id, mcp_server_id, tool_code, name, description, type,
                    input_schema, output_schema, config, timeout_ms, permission_level, status)
                VALUES (8302, 8210, 'mcp__v10a_constraint__dup_a', 'Dup A', 'Read-only tool', 'MCP',
                    '{}'::jsonb, '{}'::jsonb, '{"remoteToolName":"dup_tool"}'::jsonb, 5000, 'MEDIUM', 'DISABLED')
                """);
        assertRejected("""
                INSERT INTO tool_definition(id, mcp_server_id, tool_code, name, description, type,
                    input_schema, output_schema, config, timeout_ms, permission_level, status)
                VALUES (8303, 8210, 'mcp__v10a_constraint__dup_b', 'Dup B', 'Read-only tool', 'MCP',
                    '{}'::jsonb, '{}'::jsonb, '{"remoteToolName":"dup_tool"}'::jsonb, 5000, 'MEDIUM', 'DISABLED')
                """);
    }

    @Test
    void a04AdminRbacAndServerLifecycle() {
        error(getAnon("/api/v1/mcp-servers"), 401, "AUTH_UNAUTHENTICATED");

        error(get(userToken, "/api/v1/mcp-servers"), 403, "AUTH_ACCESS_DENIED");
        error(post(userToken, "/api/v1/mcp-servers",
                serverBody("v10a-user", endpoint(), "NONE", null)), 403, "AUTH_ACCESS_DENIED");
        error(get(userToken, "/api/v1/mcp-servers/8100"), 403, "AUTH_ACCESS_DENIED");
        error(put(userToken, "/api/v1/mcp-servers/8100", Map.of("name", "x")), 403, "AUTH_ACCESS_DENIED");
        for (String action : List.of("enable", "disable", "sync")) {
            error(post(userToken, "/api/v1/mcp-servers/8100/" + action, Map.of()), 403, "AUTH_ACCESS_DENIED");
        }
        error(get(userToken, "/api/v1/mcp-servers/8100/tools"), 403, "AUTH_ACCESS_DENIED");
        for (String action : List.of("enable", "disable", "accept-drift")) {
            error(post(userToken, "/api/v1/tools/" + ORDER_TOOL + "/" + action, Map.of()), 403, "AUTH_ACCESS_DENIED");
        }

        JsonNode registered = register("v10a-alpha", endpoint(), "NONE", null);
        long serverId = Long.parseLong(registered.path("id").asText());
        assertThat(registered.path("serverCode").asText()).isEqualTo("v10a-alpha");
        assertThat(registered.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(registered.path("hasSecretRef").asBoolean()).isFalse();

        error(post(adminToken, "/api/v1/mcp-servers",
                serverBody("v10a-alpha", endpoint(), "NONE", null)), 409, "MCP_SERVER_CODE_ALREADY_EXISTS");

        JsonNode activePage = data(get(adminToken,
                "/api/v1/mcp-servers?page=1&pageSize=10&status=ACTIVE&keyword=alpha"), 200);
        assertThat(activePage.path("total").asInt()).isEqualTo(1);
        assertThat(activePage.path("items")).hasSize(1);
        assertThat(activePage.path("items").get(0).path("serverCode").asText()).isEqualTo("v10a-alpha");

        JsonNode disabledPage = data(get(adminToken, "/api/v1/mcp-servers?status=DISABLED"), 200);
        assertThat(disabledPage.path("total").asInt()).isZero();

        JsonNode detail = data(get(adminToken, "/api/v1/mcp-servers/" + serverId), 200);
        assertThat(detail.path("id").asText()).isEqualTo(String.valueOf(serverId));

        error(put(adminToken, "/api/v1/mcp-servers/" + serverId,
                Map.of("serverCode", "v10a-renamed")), 400, "MCP_SERVER_CODE_IMMUTABLE");

        JsonNode updated = data(put(adminToken, "/api/v1/mcp-servers/" + serverId, Map.of(
                "name", "Alpha Renamed",
                "description", "updated",
                "timeoutMs", 6000
        )), 200);
        assertThat(updated.path("name").asText()).isEqualTo("Alpha Renamed");
        assertThat(updated.path("timeoutMs").asInt()).isEqualTo(6000);
        assertThat(updated.path("serverCode").asText()).isEqualTo("v10a-alpha");

        JsonNode disabled = data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/disable", Map.of()), 200);
        assertThat(disabled.path("status").asText()).isEqualTo("DISABLED");
        assertThat(data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/disable", Map.of()), 200)
                .path("status").asText()).isEqualTo("DISABLED");

        JsonNode disabledFiltered = data(get(adminToken,
                "/api/v1/mcp-servers?status=DISABLED&keyword=alpha"), 200);
        assertThat(disabledFiltered.path("total").asInt()).isEqualTo(1);

        JsonNode enabled = data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/enable", Map.of()), 200);
        assertThat(enabled.path("status").asText()).isEqualTo("ACTIVE");
        assertThat(data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/enable", Map.of()), 200)
                .path("status").asText()).isEqualTo("ACTIVE");

        JsonNode tools = data(get(userToken, "/api/v1/tools"), 200);
        assertThat(tools.isArray()).isTrue();
        for (JsonNode tool : tools) {
            assertThat(tool.path("type").asText()).isEqualTo("BUILTIN");
        }
        assertThat(tools.findValuesAsText("toolCode"))
                .contains("order_query", "payment_log_query", "report_generate");
    }

    @Test
    void a05SsrfAllowlistAndRedirectGuard() throws Exception {
        Map<String, Object> stdioBody = serverBody("v10a-stdio", endpoint(), "NONE", null);
        stdioBody.put("transportType", "STDIO");
        error(post(adminToken, "/api/v1/mcp-servers", stdioBody), 400, "COMMON_PARAM_INVALID");

        int nonAllowedPort = demoPort >= 65535 ? demoPort - 1 : demoPort + 1;
        Map<String, String> invalidEndpoints = new LinkedHashMap<>();
        invalidEndpoints.put("v10a-file", "file:///etc/passwd");
        invalidEndpoints.put("v10a-userinfo", "http://u:p@127.0.0.1:" + demoPort + "/mcp");
        invalidEndpoints.put("v10a-query", "http://127.0.0.1:" + demoPort + "/mcp?token=1");
        invalidEndpoints.put("v10a-fragment", "http://127.0.0.1:" + demoPort + "/mcp#frag");
        invalidEndpoints.put("v10a-private10", "http://10.0.0.1/mcp");
        invalidEndpoints.put("v10a-private192", "http://192.168.1.1/mcp");
        invalidEndpoints.put("v10a-private172", "http://172.16.0.1/mcp");
        invalidEndpoints.put("v10a-metadata", "http://169.254.169.254/latest/meta-data");
        invalidEndpoints.put("v10a-port", "http://127.0.0.1:" + nonAllowedPort + "/mcp");
        invalidEndpoints.put("v10a-public", "https://example.com/mcp");
        invalidEndpoints.forEach((code, url) ->
                error(post(adminToken, "/api/v1/mcp-servers",
                        serverBody(code, url, "NONE", null)), 400, "MCP_ENDPOINT_NOT_ALLOWED"));

        JsonNode server = register("v10a-redirect", endpoint(), "BEARER_TOKEN", SECRET_REF);
        long serverId = Long.parseLong(server.path("id").asText());
        demoPost("/_test/faults", Map.of("redirectTo", "http://169.254.169.254/latest/meta-data"));
        error(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()),
                400, "MCP_ENDPOINT_NOT_ALLOWED");
        assertThat(jdbc.queryForObject(
                "SELECT last_sync_status FROM mcp_server WHERE id = ?", String.class, serverId))
                .isEqualTo("FAILED");
    }

    @Test
    void a06SecretRefNamespaceAndZeroLeakage() {
        error(post(adminToken, "/api/v1/mcp-servers",
                serverBody("v10a-jwt-secret", endpoint(), "BEARER_TOKEN", "JWT_SECRET_BASE64")),
                400, "MCP_SECRET_REF_INVALID");
        error(post(adminToken, "/api/v1/mcp-servers",
                serverBody("v10a-missing-secret", endpoint(), "BEARER_TOKEN",
                        "agentflow.mcp.secrets.not-configured")),
                400, "MCP_SECRET_NOT_CONFIGURED");

        ResponseEntity<JsonNode> registerResponse = post(adminToken, "/api/v1/mcp-servers",
                serverBody("v10a-secure", endpoint(), "BEARER_TOKEN", SECRET_REF));
        JsonNode registered = data(registerResponse, 201);
        long serverId = Long.parseLong(registered.path("id").asText());
        assertThat(registered.path("hasSecretRef").asBoolean()).isTrue();

        ResponseEntity<JsonNode> listResponse = get(adminToken, "/api/v1/mcp-servers");
        data(listResponse, 200);
        ResponseEntity<JsonNode> detailResponse = get(adminToken, "/api/v1/mcp-servers/" + serverId);
        data(detailResponse, 200);
        ResponseEntity<JsonNode> syncResponse = post(adminToken,
                "/api/v1/mcp-servers/" + serverId + "/sync", Map.of());
        JsonNode synced = data(syncResponse, 200);
        assertThat(synced.path("syncStatus").asText()).isEqualTo("SUCCESS");
        ResponseEntity<JsonNode> toolsResponse = get(adminToken,
                "/api/v1/mcp-servers/" + serverId + "/tools");
        data(toolsResponse, 200);

        for (ResponseEntity<JsonNode> response : List.of(
                registerResponse, listResponse, detailResponse, syncResponse, toolsResponse)) {
            assertThat(response.getBody().toString()).doesNotContain(SECRET);
        }
        List<String> serverRows = jdbc.queryForList(
                "SELECT row_to_json(t)::text FROM mcp_server t", String.class);
        List<String> toolRows = jdbc.queryForList(
                "SELECT row_to_json(t)::text FROM tool_definition t WHERE type = 'MCP'", String.class);
        assertThat(serverRows).allSatisfy(row -> assertThat(row).doesNotContain(SECRET));
        assertThat(toolRows).allSatisfy(row -> assertThat(row).doesNotContain(SECRET));
    }

    @Test
    void a07RealStreamableHttpSyncJsonAndSseAndV10ABoundary() throws Exception {
        long serverId = Long.parseLong(
                register("v10a-demo", endpoint(), "BEARER_TOKEN", SECRET_REF).path("id").asText());

        JsonNode firstSync = sync(serverId);
        assertThat(firstSync.path("syncStatus").asText()).isEqualTo("SUCCESS");
        assertThat(firstSync.path("discoveredCount").asInt()).isEqualTo(2);
        assertThat(firstSync.path("createdCount").asInt()).isEqualTo(2);

        long paymentId = toolId(serverId, PAYMENT_TOOL);
        long merchantId = toolId(serverId, MERCHANT_TOOL);
        for (long toolId : List.of(paymentId, merchantId)) {
            Map<String, Object> row = jdbc.queryForMap("""
                    SELECT tool_code, status, retry_count, config::text AS config
                    FROM tool_definition WHERE id = ?
                    """, toolId);
            assertThat(row.get("status")).isEqualTo("DISABLED");
            assertThat(((Number) row.get("retry_count")).intValue()).isZero();
            JsonNode config = json.readTree((String) row.get("config"));
            assertThat(config.path("readonly").asBoolean()).isTrue();
            assertThat(config.path("schemaDrifted").asBoolean()).isFalse();
        }
        assertThat(jdbc.queryForObject(
                "SELECT tool_code FROM tool_definition WHERE id = ?", String.class, paymentId))
                .isEqualTo("mcp__v10a-demo__payment_channel_status_query");
        assertThat(jdbc.queryForObject(
                "SELECT tool_code FROM tool_definition WHERE id = ?", String.class, merchantId))
                .isEqualTo("mcp__v10a-demo__merchant_risk_policy_query");

        demoPost("/_test/faults", Map.of("sseResponse", true));
        JsonNode sseSync = sync(serverId);
        assertThat(sseSync.path("syncStatus").asText()).isEqualTo("SUCCESS");
        assertThat(sseSync.path("unchangedCount").asInt()).isEqualTo(2);

        // Before enabling, both MCP tools stay DISABLED so only BUILTIN tools are visible and no
        // MCP tool can be bound to the Agent.
        JsonNode disabledTools = data(get(userToken, "/api/v1/tools"), 200);
        assertThat(disabledTools.isArray()).isTrue();
        for (JsonNode tool : disabledTools) {
            assertThat(tool.path("type").asText()).isEqualTo("BUILTIN");
            assertThat(tool.path("toolCode").asText()).doesNotStartWith("mcp__");
        }
        error(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(paymentId)))), 409, "AGENT_BINDING_INVALID");

        // Enabling paymentId lifts only that read-only MCP tool into the public projection and
        // makes it bindable; merchantId remains DISABLED.
        JsonNode enabled = data(post(adminToken, "/api/v1/tools/" + paymentId + "/enable", Map.of()), 200);
        assertThat(enabled.path("status").asText()).isEqualTo("ACTIVE");

        JsonNode tools = data(get(userToken, "/api/v1/tools"), 200);
        assertThat(tools.isArray()).isTrue();
        JsonNode payment = null;
        for (JsonNode tool : tools) {
            if (String.valueOf(paymentId).equals(tool.path("id").asText())) {
                payment = tool;
            }
            assertThat(tool.path("toolCode").asText())
                    .isNotEqualTo("mcp__v10a-demo__merchant_risk_policy_query");
        }
        assertThat(payment).isNotNull();
        assertThat(payment.path("type").asText()).isEqualTo("MCP");
        assertThat(payment.path("mcpServerCode").asText()).isEqualTo("v10a-demo");
        assertThat(payment.path("readonly").asBoolean()).isTrue();
        assertThat(payment.path("config").isMissingNode()).isTrue();
        assertThat(payment.toString()).doesNotContain(SECRET, endpoint());

        error(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(merchantId)))), 409, "AGENT_BINDING_INVALID");
        assertThat(data(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(paymentId)))), 200).path("toolIds").isArray()).isTrue();
    }

    @Test
    void a08SchemaGovernanceDriftMissingAndAcceptDrift() throws Exception {
        long serverId = Long.parseLong(
                register("v10a-governance", endpoint(), "BEARER_TOKEN", SECRET_REF).path("id").asText());
        assertThat(sync(serverId).path("syncStatus").asText()).isEqualTo("SUCCESS");
        long paymentId = toolId(serverId, PAYMENT_TOOL);
        long merchantId = toolId(serverId, MERCHANT_TOOL);

        demoPost("/_test/faults", Map.of("includeUnsupportedTool", true));
        JsonNode unsupported = sync(serverId);
        assertThat(unsupported.path("syncStatus").asText()).isEqualTo("PARTIAL");
        assertThat(unsupported.path("skippedCount").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM tool_definition WHERE mcp_server_id = ? AND type = 'MCP'",
                Integer.class, serverId)).isEqualTo(2);

        demoPost("/_test/reset", Map.of());
        assertThat(data(post(adminToken, "/api/v1/tools/" + paymentId + "/enable", Map.of()), 200)
                .path("status").asText()).isEqualTo("ACTIVE");

        assertThat(data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/disable", Map.of()), 200)
                .path("status").asText()).isEqualTo("DISABLED");
        error(post(adminToken, "/api/v1/tools/" + merchantId + "/enable", Map.of()),
                409, "MCP_SERVER_DISABLED");
        assertThat(data(post(adminToken, "/api/v1/tools/" + paymentId + "/disable", Map.of()), 200)
                .path("status").asText()).isEqualTo("DISABLED");
        assertThat(data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/enable", Map.of()), 200)
                .path("status").asText()).isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM tool_definition WHERE id = ?", String.class, paymentId))
                .isEqualTo("DISABLED");

        assertThat(data(post(adminToken, "/api/v1/tools/" + paymentId + "/enable", Map.of()), 200)
                .path("status").asText()).isEqualTo("ACTIVE");
        String originalSchema = jdbc.queryForObject(
                "SELECT input_schema::text FROM tool_definition WHERE id = ?", String.class, paymentId);
        String originalVersion = jdbc.queryForObject(
                "SELECT config ->> 'implementationVersion' FROM tool_definition WHERE id = ?",
                String.class, paymentId);

        demoPost("/_test/faults", Map.of("schemaDrift", true));
        JsonNode drifted = sync(serverId);
        assertThat(drifted.path("syncStatus").asText()).isEqualTo("PARTIAL");
        assertThat(drifted.path("driftedCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM tool_definition WHERE id = ?", String.class, paymentId))
                .isEqualTo("DISABLED");
        assertThat(jdbc.queryForObject(
                "SELECT input_schema::text FROM tool_definition WHERE id = ?", String.class, paymentId))
                .isEqualTo(originalSchema);
        JsonNode driftedConfig = json.readTree(jdbc.queryForObject(
                "SELECT config::text FROM tool_definition WHERE id = ?", String.class, paymentId));
        assertThat(driftedConfig.path("schemaDrifted").asBoolean()).isTrue();
        assertThat(driftedConfig.path("pendingRemoteSchema").path("properties").has("region")).isTrue();
        error(post(adminToken, "/api/v1/tools/" + paymentId + "/enable", Map.of()),
                409, "MCP_TOOL_SCHEMA_DRIFT");

        JsonNode accepted = data(post(adminToken,
                "/api/v1/tools/" + paymentId + "/accept-drift", Map.of()), 200);
        assertThat(accepted.path("status").asText()).isEqualTo("DISABLED");
        assertThat(accepted.path("schemaDrifted").asBoolean()).isFalse();
        assertThat(accepted.path("inputSchema").path("properties").has("region")).isTrue();
        assertThat(accepted.path("implementationVersion").asText()).isNotEqualTo(originalVersion);
        assertThat(data(post(adminToken, "/api/v1/tools/" + paymentId + "/enable", Map.of()), 200)
                .path("status").asText()).isEqualTo("ACTIVE");

        // Keep schemaDrift enabled so the accepted remote schema stays stable while only the
        // merchant tool disappears; otherwise the next sync would re-detect payment drift.
        demoPost("/_test/faults", Map.of("omitTools", List.of(MERCHANT_TOOL)));
        JsonNode missing = sync(serverId);
        assertThat(missing.path("syncStatus").asText()).isEqualTo("PARTIAL");
        assertThat(missing.path("missingCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM tool_definition WHERE id = ?", Integer.class, merchantId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status FROM tool_definition WHERE id = ?", String.class, merchantId))
                .isEqualTo("DISABLED");
        assertThat(jdbc.queryForObject(
                "SELECT config ->> 'remoteMissing' FROM tool_definition WHERE id = ?",
                String.class, merchantId)).isEqualTo("true");
        error(post(adminToken, "/api/v1/tools/" + merchantId + "/enable", Map.of()),
                409, "MCP_TOOL_NOT_ENABLEABLE");

        error(post(adminToken, "/api/v1/tools/" + ORDER_TOOL + "/enable", Map.of()),
                409, "MCP_TOOL_NOT_MCP");
        error(post(adminToken, "/api/v1/tools/" + ORDER_TOOL + "/disable", Map.of()),
                409, "MCP_TOOL_NOT_MCP");
    }

    @Test
    void a09OversizedProtocolErrorAndTimeout() throws Exception {
        long serverId = Long.parseLong(
                register("v10a-limits", endpoint(), "BEARER_TOKEN", SECRET_REF).path("id").asText());

        demoPost("/_test/faults", Map.of("oversizedBytes", 300000));
        error(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()),
                502, "MCP_RESULT_TOO_LARGE");
        assertThat(jdbc.queryForObject(
                "SELECT last_sync_status FROM mcp_server WHERE id = ?", String.class, serverId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM tool_definition WHERE mcp_server_id = ? AND type = 'MCP'",
                Integer.class, serverId)).isZero();

        demoPost("/_test/reset", Map.of());
        demoPost("/_test/faults", Map.of("invalidJsonRpc", true));
        error(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()),
                502, "MCP_PROTOCOL_ERROR");
        assertThat(jdbc.queryForObject(
                "SELECT last_sync_status FROM mcp_server WHERE id = ?", String.class, serverId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM tool_definition WHERE mcp_server_id = ? AND type = 'MCP'",
                Integer.class, serverId)).isZero();

        demoPost("/_test/reset", Map.of());
        JsonNode updated = data(put(adminToken, "/api/v1/mcp-servers/" + serverId,
                Map.of("timeoutMs", 500)), 200);
        assertThat(updated.path("timeoutMs").asInt()).isEqualTo(500);
        demoPost("/_test/faults", Map.of("delayMs", 1500));
        error(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()),
                502, "MCP_SERVER_UNREACHABLE");
        JsonNode detail = data(get(adminToken, "/api/v1/mcp-servers/" + serverId), 200);
        assertThat(detail.path("lastSyncStatus").asText()).isEqualTo("FAILED");
        assertThat(detail.path("lastSyncError").asText()).doesNotContain(SECRET);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM tool_definition WHERE mcp_server_id = ? AND type = 'MCP'",
                Integer.class, serverId)).isZero();
    }

    static Path resolveRepoRoot() {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("demo-mcp-server/server.py"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException(
                "Cannot locate repository root containing demo-mcp-server/server.py from "
                        + System.getProperty("user.dir"));
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    static void waitForHealth() throws Exception {
        URI health = URI.create("http://127.0.0.1:" + demoPort + "/health");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Exception lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpRequest request = HttpRequest.newBuilder(health)
                        .timeout(Duration.ofMillis(500))
                        .GET()
                        .build();
                HttpResponse<Void> response = DEMO_HTTP.send(
                        request, HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (Exception exception) {
                lastFailure = exception;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException(
                "demo-mcp-server did not become healthy on port " + demoPort, lastFailure);
    }

    static void demoPost(String path, Object body) throws Exception {
        String payload = body == null ? "{}" : FAULT_JSON.writeValueAsString(body);
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + demoPort + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        HttpResponse<Void> response = DEMO_HTTP.send(
                request, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode())
                .as("demo fault control " + path)
                .isEqualTo(200);
    }

    void assertRejected(String sql) {
        assertThatThrownBy(() -> jdbc.update(sql))
                .isInstanceOf(DataAccessException.class);
    }

    String token(long userId) {
        AppUser user = new AppUser();
        user.setId(userId);
        return jwt.issueAccessToken(user).value();
    }

    String endpoint() {
        return "http://127.0.0.1:" + demoPort + "/mcp";
    }

    Map<String, Object> serverBody(String code, String url, String authType, String secretRef) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverCode", code);
        body.put("name", "Server " + code);
        body.put("description", "V1.0-A fixture " + code);
        body.put("transportType", "STREAMABLE_HTTP");
        body.put("endpointUrl", url);
        body.put("authType", authType);
        if (secretRef != null) {
            body.put("secretRef", secretRef);
        }
        body.put("timeoutMs", 5000);
        body.put("maxTools", 32);
        return body;
    }

    JsonNode register(String code, String url, String authType, String secretRef) {
        return data(post(adminToken, "/api/v1/mcp-servers",
                serverBody(code, url, authType, secretRef)), 201);
    }

    JsonNode sync(long serverId) {
        return data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()), 200);
    }

    long toolId(long serverId, String remoteToolName) {
        return jdbc.queryForObject("""
                SELECT id FROM tool_definition
                WHERE mcp_server_id = ?
                  AND type = 'MCP'
                  AND deleted_at IS NULL
                  AND config ->> 'remoteToolName' = ?
                """, Long.class, serverId, remoteToolName);
    }

    ResponseEntity<JsonNode> get(String token, String path) {
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(token)), JsonNode.class);
    }

    ResponseEntity<JsonNode> getAnon(String path) {
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(jsonHeaders()), JsonNode.class);
    }

    ResponseEntity<JsonNode> post(String token, String path, Object body) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers(token)), JsonNode.class);
    }

    ResponseEntity<JsonNode> put(String token, String path, Object body) {
        return http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers(token)), JsonNode.class);
    }

    HttpHeaders headers(String token) {
        HttpHeaders headers = jsonHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        return headers;
    }

    HttpHeaders jsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    JsonNode data(ResponseEntity<JsonNode> response, int... status) {
        assertThat(response.getStatusCode().value())
                .as(String.valueOf(response.getBody()))
                .isIn(Arrays.stream(status).boxed().toList());
        return response.getBody().path("data");
    }

    void error(ResponseEntity<JsonNode> response, int status, String code) {
        assertThat(response.getStatusCode().value())
                .as(String.valueOf(response.getBody()))
                .isEqualTo(status);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }
}
