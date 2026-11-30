package com.agentflow.mcp.service;

import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpEndpointValidator;
import com.agentflow.infra.mcp.McpSecretResolver;
import com.agentflow.mcp.dto.CreateMcpServerRequest;
import com.agentflow.mcp.dto.McpServerView;
import com.agentflow.mcp.dto.McpToolCountsView;
import com.agentflow.mcp.dto.UpdateMcpServerRequest;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolCountsRow;
import com.agentflow.mcp.repository.McpServerMapper;
import com.agentflow.user.security.AuthenticatedUser;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import java.net.URI;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** ADMIN-only management of controlled MCP server registrations. */
@Service
public class McpServerService {

    static final String TRANSPORT_STREAMABLE_HTTP = "STREAMABLE_HTTP";
    static final String STATUS_ACTIVE = "ACTIVE";
    static final String STATUS_DISABLED = "DISABLED";

    private static final Pattern SERVER_CODE_PATTERN =
            Pattern.compile("^[a-z][a-z0-9_-]{1,63}$");
    private static final Pattern HEADER_NAME_PATTERN =
            Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]{1,64}$");
    private static final Set<String> AUTH_TYPES =
            Set.of("NONE", "BEARER_TOKEN", "API_KEY_HEADER");
    private static final Set<String> FORBIDDEN_HEADERS = Set.of(
            "host",
            "content-length",
            "transfer-encoding",
            "connection",
            "authorization",
            "content-type",
            "accept",
            "mcp-session-id",
            "mcp-protocol-version"
    );

    private static final int DEFAULT_TIMEOUT_MS = 5000;
    private static final int MIN_TIMEOUT_MS = 500;
    private static final int MAX_TIMEOUT_MS = 30000;
    private static final int DEFAULT_MAX_TOOLS = 32;
    private static final int MIN_MAX_TOOLS = 1;
    private static final int MAX_MAX_TOOLS = 100;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_DESCRIPTION_LENGTH = 2000;

    private final McpServerMapper mcpServerMapper;
    private final McpSecretResolver secretResolver;
    private final McpEndpointValidator endpointValidator;
    private final McpViewMapper viewMapper;
    private final Clock clock;

    public McpServerService(
            McpServerMapper mcpServerMapper,
            McpSecretResolver secretResolver,
            McpEndpointValidator endpointValidator,
            McpViewMapper viewMapper,
            Clock clock
    ) {
        this.mcpServerMapper = Objects.requireNonNull(mcpServerMapper, "mcpServerMapper must not be null");
        this.secretResolver = Objects.requireNonNull(secretResolver, "secretResolver must not be null");
        this.endpointValidator = Objects.requireNonNull(endpointValidator, "endpointValidator must not be null");
        this.viewMapper = Objects.requireNonNull(viewMapper, "viewMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public McpServerView register(AuthenticatedUser currentUser, CreateMcpServerRequest request) {
        McpAdminGuard.requireAdmin(currentUser);
        if (request == null) {
            throw new BusinessException(ErrorCode.COMMON_REQUEST_BODY_INVALID);
        }

        String serverCode = validateServerCode(request.serverCode());
        String name = validateName(request.name());
        String description = validateDescription(request.description());
        String transportType = requireStreamableHttp(request.transportType());
        int timeoutMs = validateTimeoutMs(request.timeoutMs());
        int maxTools = validateMaxTools(request.maxTools());
        AuthConfig auth = validateAuth(
                request.authType(),
                request.authHeaderName(),
                request.secretRef()
        );
        URI normalizedEndpoint = endpointValidator.validate(request.endpointUrl());

        if (mcpServerMapper.selectVisibleByServerCode(serverCode) != null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_CODE_ALREADY_EXISTS);
        }

        OffsetDateTime now = now();
        McpServer server = new McpServer();
        server.setId(IdWorker.getId());
        server.setServerCode(serverCode);
        server.setName(name);
        server.setDescription(description);
        server.setTransportType(transportType);
        server.setEndpointUrl(normalizedEndpoint.toString());
        server.setAuthType(auth.authType());
        server.setAuthHeaderName(auth.authHeaderName());
        server.setSecretRef(auth.secretRef());
        server.setTimeoutMs(timeoutMs);
        server.setMaxTools(maxTools);
        server.setStatus(STATUS_ACTIVE);
        server.setCreatedBy(currentUser.id());
        server.setCreatedAt(now);
        server.setUpdatedAt(now);

        try {
            mcpServerMapper.insertServer(server);
        } catch (DuplicateKeyException exception) {
            throw new BusinessException(ErrorCode.MCP_SERVER_CODE_ALREADY_EXISTS);
        }

        return viewMapper.toServerView(server, McpToolCountsView.empty());
    }

    @Transactional(readOnly = true)
    public PageResult<McpServerView> list(
            AuthenticatedUser currentUser,
            PageRequest pageRequest,
            String status,
            String keyword
    ) {
        McpAdminGuard.requireAdmin(currentUser);
        Objects.requireNonNull(pageRequest, "pageRequest must not be null");
        String normalizedStatus = normalizeStatusFilter(status);
        String normalizedKeyword = normalizeKeyword(keyword);

        long total = mcpServerMapper.countVisible(normalizedStatus, normalizedKeyword);
        List<McpServer> servers = mcpServerMapper.selectPageVisible(
                normalizedStatus,
                normalizedKeyword,
                pageRequest.getPageSize(),
                pageRequest.offset()
        );
        Map<Long, McpToolCountsRow> counts = loadCounts(servers);
        List<McpServerView> items = servers.stream()
                .map(server -> viewMapper.toServerView(server, toCountsView(counts.get(server.getId()))))
                .toList();
        return PageResult.of(items, pageRequest.getPage(), pageRequest.getPageSize(), total);
    }

    @Transactional(readOnly = true)
    public McpServerView getById(AuthenticatedUser currentUser, Long serverId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(serverId, "serverId");
        McpServer server = mcpServerMapper.selectVisibleById(serverId);
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        return viewMapper.toServerView(server, loadCountsFor(serverId));
    }

    @Transactional
    public McpServerView update(
            AuthenticatedUser currentUser,
            Long serverId,
            UpdateMcpServerRequest request
    ) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(serverId, "serverId");
        if (request == null) {
            throw new BusinessException(ErrorCode.COMMON_REQUEST_BODY_INVALID);
        }
        McpServer existing = mcpServerMapper.selectVisibleByIdForUpdate(serverId);
        if (existing == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        if (request.serverCode() != null
                && !request.serverCode().trim().equals(existing.getServerCode())) {
            throw new BusinessException(ErrorCode.MCP_SERVER_CODE_IMMUTABLE);
        }
        if (request.transportType() != null) {
            requireStreamableHttp(request.transportType());
        }

        String name = request.name() == null ? existing.getName() : validateName(request.name());
        String description = request.description() == null
                ? existing.getDescription()
                : validateDescription(request.description());
        String endpointUrl = request.endpointUrl() == null
                ? existing.getEndpointUrl()
                : endpointValidator.validate(request.endpointUrl()).toString();
        int timeoutMs = request.timeoutMs() == null
                ? (existing.getTimeoutMs() == null ? DEFAULT_TIMEOUT_MS : existing.getTimeoutMs())
                : validateTimeoutMs(request.timeoutMs());
        int maxTools = request.maxTools() == null
                ? (existing.getMaxTools() == null ? DEFAULT_MAX_TOOLS : existing.getMaxTools())
                : validateMaxTools(request.maxTools());
        AuthConfig auth = resolveUpdateAuth(existing, request);

        existing.setName(name);
        existing.setDescription(description);
        existing.setEndpointUrl(endpointUrl);
        existing.setAuthType(auth.authType());
        existing.setAuthHeaderName(auth.authHeaderName());
        existing.setSecretRef(auth.secretRef());
        existing.setTimeoutMs(timeoutMs);
        existing.setMaxTools(maxTools);
        existing.setUpdatedAt(now());
        mcpServerMapper.updateConfig(existing);

        return viewMapper.toServerView(existing, loadCountsFor(serverId));
    }

    @Transactional
    public McpServerView enable(AuthenticatedUser currentUser, Long serverId) {
        return changeStatus(currentUser, serverId, STATUS_ACTIVE);
    }

    @Transactional
    public McpServerView disable(AuthenticatedUser currentUser, Long serverId) {
        return changeStatus(currentUser, serverId, STATUS_DISABLED);
    }

    private McpServerView changeStatus(
            AuthenticatedUser currentUser,
            Long serverId,
            String status
    ) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(serverId, "serverId");
        McpServer server = mcpServerMapper.selectVisibleByIdForUpdate(serverId);
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        OffsetDateTime now = now();
        mcpServerMapper.updateStatus(serverId, status, now);
        server.setStatus(status);
        server.setUpdatedAt(now);
        return viewMapper.toServerView(server, loadCountsFor(serverId));
    }

    private AuthConfig resolveUpdateAuth(McpServer existing, UpdateMcpServerRequest request) {
        if (request.authType() != null) {
            return validateAuth(request.authType(), request.authHeaderName(), request.secretRef());
        }
        if (request.authHeaderName() != null || request.secretRef() != null) {
            String headerName = request.authHeaderName() == null
                    ? existing.getAuthHeaderName()
                    : request.authHeaderName();
            String secretRef = request.secretRef() == null
                    ? existing.getSecretRef()
                    : request.secretRef();
            return validateAuth(existing.getAuthType(), headerName, secretRef);
        }
        return validateAuth(
                existing.getAuthType(),
                existing.getAuthHeaderName(),
                existing.getSecretRef()
        );
    }

    private Map<Long, McpToolCountsRow> loadCounts(List<McpServer> servers) {
        if (servers == null || servers.isEmpty()) {
            return Map.of();
        }
        List<Long> serverIds = servers.stream().map(McpServer::getId).toList();
        Map<Long, McpToolCountsRow> counts = new HashMap<>();
        for (McpToolCountsRow row : mcpServerMapper.selectToolCountsByServerIds(serverIds)) {
            counts.put(row.getMcpServerId(), row);
        }
        return counts;
    }

    private McpToolCountsView loadCountsFor(Long serverId) {
        List<McpToolCountsRow> rows = mcpServerMapper.selectToolCountsByServerIds(List.of(serverId));
        return toCountsView(rows.isEmpty() ? null : rows.get(0));
    }

    private static McpToolCountsView toCountsView(McpToolCountsRow row) {
        if (row == null) {
            return McpToolCountsView.empty();
        }
        return new McpToolCountsView(
                row.getTotal(),
                row.getActive(),
                row.getDisabled(),
                row.getDrifted(),
                row.getMissing()
        );
    }

    private static String validateServerCode(String raw) {
        String serverCode = raw == null ? null : raw.trim();
        if (serverCode == null
                || !SERVER_CODE_PATTERN.matcher(serverCode).matches()
                || serverCode.contains("__")) {
            throw param("serverCode must match ^[a-z][a-z0-9_-]{1,63}$ without double underscores");
        }
        return serverCode;
    }

    private static String validateName(String raw) {
        String name = raw == null ? null : raw.trim();
        if (name == null || name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
            throw param("name must be non-blank and at most " + MAX_NAME_LENGTH + " characters");
        }
        return name;
    }

    private static String validateDescription(String raw) {
        String description = raw == null ? "" : raw;
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw param("description must be at most " + MAX_DESCRIPTION_LENGTH + " characters");
        }
        return description;
    }

    private static String requireStreamableHttp(String raw) {
        if (raw == null || raw.isBlank()) {
            throw param("transportType is required");
        }
        String transportType = raw.trim().toUpperCase(Locale.ROOT);
        if (!TRANSPORT_STREAMABLE_HTTP.equals(transportType)) {
            throw param("transportType must be " + TRANSPORT_STREAMABLE_HTTP);
        }
        return TRANSPORT_STREAMABLE_HTTP;
    }

    private static int validateTimeoutMs(Integer raw) {
        int timeoutMs = raw == null ? DEFAULT_TIMEOUT_MS : raw;
        if (timeoutMs < MIN_TIMEOUT_MS || timeoutMs > MAX_TIMEOUT_MS) {
            throw param("timeoutMs must be between " + MIN_TIMEOUT_MS + " and " + MAX_TIMEOUT_MS);
        }
        return timeoutMs;
    }

    private static int validateMaxTools(Integer raw) {
        int maxTools = raw == null ? DEFAULT_MAX_TOOLS : raw;
        if (maxTools < MIN_MAX_TOOLS || maxTools > MAX_MAX_TOOLS) {
            throw param("maxTools must be between " + MIN_MAX_TOOLS + " and " + MAX_MAX_TOOLS);
        }
        return maxTools;
    }

    private AuthConfig validateAuth(String authTypeRaw, String headerNameRaw, String secretRefRaw) {
        String authType = authTypeRaw == null || authTypeRaw.isBlank()
                ? "NONE"
                : authTypeRaw.trim().toUpperCase(Locale.ROOT);
        if (!AUTH_TYPES.contains(authType)) {
            throw param("authType must be one of NONE, BEARER_TOKEN, API_KEY_HEADER");
        }
        String headerName = headerNameRaw == null || headerNameRaw.isBlank()
                ? null
                : headerNameRaw.trim();
        String secretRef = secretRefRaw == null || secretRefRaw.isBlank()
                ? null
                : secretRefRaw.trim();

        switch (authType) {
            case "NONE" -> {
                if (headerName != null || secretRef != null) {
                    throw param("authHeaderName and secretRef must be empty when authType is NONE");
                }
            }
            case "BEARER_TOKEN" -> {
                if (headerName != null) {
                    throw param("authHeaderName must be empty when authType is BEARER_TOKEN");
                }
                if (secretRef == null) {
                    throw param("secretRef is required when authType is BEARER_TOKEN");
                }
                secretResolver.requireConfigured(secretRef);
            }
            case "API_KEY_HEADER" -> {
                if (headerName == null || !HEADER_NAME_PATTERN.matcher(headerName).matches()) {
                    throw param("authHeaderName is not a valid header name");
                }
                if (FORBIDDEN_HEADERS.contains(headerName.toLowerCase(Locale.ROOT))) {
                    throw param("authHeaderName is not allowed");
                }
                if (secretRef == null) {
                    throw param("secretRef is required when authType is API_KEY_HEADER");
                }
                secretResolver.requireConfigured(secretRef);
            }
            default -> throw param("authType is invalid");
        }
        return new AuthConfig(authType, headerName, secretRef);
    }

    private static String normalizeStatusFilter(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUS_ACTIVE.equals(normalized) && !STATUS_DISABLED.equals(normalized)) {
            throw param("status must be ACTIVE or DISABLED");
        }
        return normalized;
    }

    private static String normalizeKeyword(String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return null;
        }
        return keyword.trim();
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    private static BusinessException param(String message) {
        return new BusinessException(ErrorCode.COMMON_PARAM_INVALID, message);
    }

    private record AuthConfig(String authType, String authHeaderName, String secretRef) {
    }
}
