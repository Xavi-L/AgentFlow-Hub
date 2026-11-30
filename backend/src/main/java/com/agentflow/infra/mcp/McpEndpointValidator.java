package com.agentflow.infra.mcp;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Deny-by-default SSRF guard for MCP endpoints. The allowlist is mandatory, every resolved address
 * is inspected (including IPv4-mapped, IPv4-compatible, and NAT64 forms), and loopback is only
 * usable when the deployment explicitly opts in. Error messages never echo the raw URL, query, or
 * credentials.
 */
public class McpEndpointValidator {

    private static final int MAX_URL_LENGTH = 512;

    private final McpProperties properties;
    private final DnsResolver dnsResolver;

    public McpEndpointValidator(McpProperties properties, DnsResolver dnsResolver) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.dnsResolver = Objects.requireNonNull(dnsResolver, "dnsResolver must not be null");
    }

    public URI validate(String endpointUrl) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            throw notAllowed("endpoint URL is required");
        }
        String candidate = endpointUrl.trim();
        if (candidate.length() > MAX_URL_LENGTH) {
            throw notAllowed("endpoint URL exceeds the maximum length");
        }

        URI uri;
        try {
            uri = new URI(candidate);
        } catch (URISyntaxException exception) {
            throw notAllowed("endpoint URL is not a valid URI");
        }

        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw notAllowed("endpoint URL scheme must be http or https");
        }
        if (uri.getRawUserInfo() != null) {
            throw notAllowed("endpoint URL must not contain user info");
        }
        if (uri.getRawQuery() != null) {
            throw notAllowed("endpoint URL must not contain a query");
        }
        if (uri.getRawFragment() != null) {
            throw notAllowed("endpoint URL must not contain a fragment");
        }

        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw notAllowed("endpoint URL must contain a host");
        }
        String host = stripBrackets(rawHost);
        if (host.isEmpty()) {
            throw notAllowed("endpoint URL must contain a host");
        }

        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw notAllowed("endpoint URL port is invalid");
        }

        String path = uri.getPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        if (containsControlCharacter(path)) {
            throw notAllowed("endpoint URL path contains control characters");
        }

        List<String> allowedHosts = properties.getAllowedHosts();
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            throw notAllowed("MCP endpoint allowlist is not configured");
        }
        int effectivePort = port != -1 ? port : defaultPort(scheme);
        if (!isHostAllowed(host, effectivePort, allowedHosts)) {
            throw notAllowed("MCP endpoint host is not allowed");
        }

        InetAddress[] addresses;
        try {
            addresses = dnsResolver.resolveAll(host);
        } catch (UnknownHostException exception) {
            throw notAllowed("MCP endpoint host cannot be resolved");
        }
        if (addresses == null || addresses.length == 0) {
            throw notAllowed("MCP endpoint host cannot be resolved");
        }

        boolean allLoopback = true;
        for (InetAddress address : addresses) {
            if (address == null) {
                throw notAllowed("MCP endpoint resolved to an invalid address");
            }
            AddressClassification classification = classify(address);
            if (classification.loopback()) {
                if (!properties.isAllowLoopbackForLocal()) {
                    throw notAllowed("MCP endpoint resolved to a loopback address");
                }
            } else {
                allLoopback = false;
                if (classification.unsafeReason() != null) {
                    throw notAllowed(
                            "MCP endpoint resolved to a disallowed address: "
                                    + classification.unsafeReason()
                    );
                }
            }
        }

        if ("http".equalsIgnoreCase(scheme) && properties.isRequireHttps()) {
            boolean loopbackException = properties.isAllowLoopbackForLocal() && allLoopback;
            if (!loopbackException) {
                throw notAllowed("MCP endpoint must use https");
            }
        }

        return normalizeUri(scheme, host, port, path);
    }

    private static AddressClassification classify(InetAddress address) {
        if (address.isAnyLocalAddress()) {
            return AddressClassification.ofUnsafe("unspecified");
        }
        if (address.isMulticastAddress()) {
            return AddressClassification.ofUnsafe("multicast");
        }
        if (address.isLoopbackAddress()) {
            return AddressClassification.ofLoopback();
        }
        if (address.isLinkLocalAddress()) {
            return AddressClassification.ofUnsafe("link-local");
        }
        if (address.isSiteLocalAddress()) {
            return AddressClassification.ofUnsafe("private");
        }

        byte[] raw = address.getAddress();
        byte[] ipv4 = raw != null && raw.length == 4 ? raw : extractIpv4(raw);
        if (ipv4 != null) {
            if ((ipv4[0] & 0xff) == 127) {
                return AddressClassification.ofLoopback();
            }
            String unsafeReason = ipv4UnsafeReason(ipv4);
            return unsafeReason == null
                    ? AddressClassification.ofSafe()
                    : AddressClassification.ofUnsafe(unsafeReason);
        }

        if (isUniqueLocalIpv6(raw)) {
            return AddressClassification.ofUnsafe("unique-local");
        }
        return AddressClassification.ofSafe();
    }

    private static byte[] extractIpv4(byte[] raw) {
        if (raw == null || raw.length != 16) {
            return null;
        }
        // IPv4-mapped: ::ffff:a.b.c.d
        if (isZero(raw, 0, 10) && (raw[10] & 0xff) == 0xff && (raw[11] & 0xff) == 0xff) {
            return lastFour(raw);
        }
        // IPv4-compatible: ::a.b.c.d
        if (isZero(raw, 0, 12)) {
            return lastFour(raw);
        }
        // NAT64 well-known prefix: 64:ff9b::/96
        if ((raw[0] & 0xff) == 0x00
                && (raw[1] & 0xff) == 0x64
                && (raw[2] & 0xff) == 0xff
                && (raw[3] & 0xff) == 0x9b
                && isZero(raw, 4, 12)) {
            return lastFour(raw);
        }
        return null;
    }

    private static String ipv4UnsafeReason(byte[] ipv4) {
        int b0 = ipv4[0] & 0xff;
        int b1 = ipv4[1] & 0xff;
        int b2 = ipv4[2] & 0xff;
        if (b0 == 0) {
            return "unspecified";
        }
        if (b0 == 169 && b1 == 254) {
            return "link-local";
        }
        if (b0 == 10) {
            return "private";
        }
        if (b0 == 172 && b1 >= 16 && b1 <= 31) {
            return "private";
        }
        if (b0 == 192 && b1 == 168) {
            return "private";
        }
        if (b0 == 100 && b1 >= 64 && b1 <= 127) {
            return "carrier-grade-nat";
        }
        if (b0 >= 224 && b0 <= 239) {
            return "multicast";
        }
        if (b0 >= 240) {
            return "reserved";
        }
        if (b0 == 192 && b1 == 0 && b2 == 2) {
            return "reserved";
        }
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return "reserved";
        }
        if (b0 == 198 && b1 == 51 && b2 == 100) {
            return "reserved";
        }
        if (b0 == 203 && b1 == 0 && b2 == 113) {
            return "reserved";
        }
        return null;
    }

    private static boolean isUniqueLocalIpv6(byte[] raw) {
        return raw != null && raw.length == 16 && (raw[0] & 0xfe) == 0xfc;
    }

    private static boolean isZero(byte[] raw, int fromInclusive, int toExclusive) {
        for (int index = fromInclusive; index < toExclusive; index++) {
            if (raw[index] != 0) {
                return false;
            }
        }
        return true;
    }

    private static byte[] lastFour(byte[] raw) {
        return new byte[] {raw[12], raw[13], raw[14], raw[15]};
    }

    private static boolean isHostAllowed(String host, int effectivePort, List<String> allowedHosts) {
        String target = normalizeHost(host);
        for (String entry : allowedHosts) {
            HostPort hostPort = parseHostPort(entry);
            if (hostPort == null || !hostPort.host().equals(target)) {
                continue;
            }
            if (hostPort.port() == null || hostPort.port() == effectivePort) {
                return true;
            }
        }
        return false;
    }

    private static HostPort parseHostPort(String entry) {
        if (entry == null) {
            return null;
        }
        String value = entry.trim();
        if (value.isEmpty()) {
            return null;
        }

        String hostPart;
        Integer port = null;
        if (value.startsWith("[")) {
            int closing = value.indexOf(']');
            if (closing < 0) {
                return null;
            }
            hostPart = value.substring(1, closing);
            String remainder = value.substring(closing + 1);
            if (!remainder.isEmpty()) {
                if (!remainder.startsWith(":")) {
                    return null;
                }
                port = parsePort(remainder.substring(1));
                if (port == null) {
                    return null;
                }
            }
        } else {
            int firstColon = value.indexOf(':');
            int lastColon = value.lastIndexOf(':');
            if (firstColon >= 0 && firstColon == lastColon) {
                hostPart = value.substring(0, firstColon);
                port = parsePort(value.substring(firstColon + 1));
                if (port == null) {
                    return null;
                }
            } else {
                hostPart = value;
            }
        }

        String normalizedHost = normalizeHost(hostPart);
        if (normalizedHost.isEmpty()) {
            return null;
        }
        return new HostPort(normalizedHost, port);
    }

    private static Integer parsePort(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            int port = Integer.parseInt(value);
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String stripBrackets(String host) {
        if (host == null) {
            return "";
        }
        String value = host.trim();
        if (value.startsWith("[") && value.endsWith("]")) {
            value = value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String normalizeHost(String host) {
        return stripBrackets(host).toLowerCase(Locale.ROOT);
    }

    private static int defaultPort(String scheme) {
        return "https".equalsIgnoreCase(scheme) ? 443 : 80;
    }

    private static boolean containsControlCharacter(String value) {
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 0x20 || character == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static URI normalizeUri(String scheme, String host, int port, String path) {
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        String authority = normalizedHost.contains(":") ? "[" + normalizedHost + "]" : normalizedHost;
        StringBuilder normalized = new StringBuilder()
                .append(scheme.toLowerCase(Locale.ROOT))
                .append("://")
                .append(authority);
        if (port != -1) {
            normalized.append(':').append(port);
        }
        normalized.append(path);
        try {
            return new URI(normalized.toString());
        } catch (URISyntaxException exception) {
            throw notAllowed("endpoint URL cannot be normalized");
        }
    }

    private static BusinessException notAllowed(String reason) {
        return new BusinessException(ErrorCode.MCP_ENDPOINT_NOT_ALLOWED, reason);
    }

    private record HostPort(String host, Integer port) {
    }

    private record AddressClassification(boolean loopback, String unsafeReason) {
        static AddressClassification ofLoopback() {
            return new AddressClassification(true, null);
        }

        static AddressClassification ofSafe() {
            return new AddressClassification(false, null);
        }

        static AddressClassification ofUnsafe(String reason) {
            return new AddressClassification(false, reason);
        }
    }
}
