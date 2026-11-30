package com.agentflow.infra.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

class McpEndpointValidatorTest {

    @Test
    void shouldRejectWhenTheAllowlistIsEmpty() {
        McpProperties properties = properties(true, false);
        McpEndpointValidator validator = new McpEndpointValidator(properties, failingDns());

        assertNotAllowed(() -> validator.validate("https://example.com/mcp"));
    }

    @Test
    void shouldRejectHostsOutsideTheAllowlist() {
        McpEndpointValidator validator = validator(
                properties(true, false, "allowed.example"),
                ipv4(93, 184, 216, 34)
        );

        assertNotAllowed(() -> validator.validate("https://evil.example/mcp"));
    }

    @Test
    void shouldRejectNonHttpSchemes() {
        McpEndpointValidator validator = validator(
                properties(true, false, "example.com"),
                ipv4(93, 184, 216, 34)
        );

        assertNotAllowed(() -> validator.validate("file:///etc/passwd"));
        assertNotAllowed(() -> validator.validate("ftp://example.com/mcp"));
    }

    @Test
    void shouldRejectUserInfoQueryAndFragment() {
        McpEndpointValidator validator = validator(
                properties(true, false, "example.com"),
                ipv4(93, 184, 216, 34)
        );

        assertNotAllowed(() -> validator.validate("https://user:pass@example.com/mcp"));
        assertNotAllowed(() -> validator.validate("https://example.com/mcp?token=abc"));
        assertNotAllowed(() -> validator.validate("https://example.com/mcp#fragment"));
    }

    @Test
    void shouldRejectPrivateLinkLocalCgnatAndUnspecifiedIpv4Addresses() {
        String[] addresses = {
                "10.0.0.1",
                "172.16.0.1",
                "192.168.1.1",
                "169.254.169.254",
                "100.64.0.1",
                "0.0.0.0",
                "224.0.0.1"
        };
        for (String address : addresses) {
            McpEndpointValidator validator = validator(
                    properties(true, false, "example.com"),
                    literal(address)
            );
            assertNotAllowed(() -> validator.validate("https://example.com/mcp"));
        }
    }

    @Test
    void shouldRejectIpv6UlaLinkLocalAndMappedAddresses() {
        List<InetAddress> addresses = List.of(
                literal("fc00::1"),
                literal("fe80::1"),
                mappedIpv6(169, 254, 169, 254),
                mappedIpv6(127, 0, 0, 1)
        );
        for (InetAddress address : addresses) {
            McpEndpointValidator validator = validator(
                    properties(true, false, "example.com"),
                    address
            );
            assertNotAllowed(() -> validator.validate("https://example.com/mcp"));
        }
    }

    @Test
    void shouldRejectLoopbackWhenTheLocalFlagIsDisabled() {
        McpEndpointValidator validator = validator(
                properties(true, false, "example.com"),
                ipv4(127, 0, 0, 1)
        );

        assertNotAllowed(() -> validator.validate("https://example.com/mcp"));
    }

    @Test
    void shouldRejectPlainHttpForPublicHostsWhenHttpsIsRequired() {
        McpEndpointValidator validator = validator(
                properties(true, false, "example.com"),
                ipv4(93, 184, 216, 34)
        );

        assertNotAllowed(() -> validator.validate("http://example.com/mcp"));
    }

    @Test
    void shouldAcceptAllowlistedPublicHttpsHost() {
        McpEndpointValidator validator = validator(
                properties(true, false, "example.com"),
                ipv4(93, 184, 216, 34)
        );

        URI normalized = validator.validate("https://example.com/mcp");

        assertThat(normalized.toString()).isEqualTo("https://example.com/mcp");
        assertThat(normalized.getScheme()).isEqualTo("https");
        assertThat(normalized.getHost()).isEqualTo("example.com");
        assertThat(normalized.getPath()).isEqualTo("/mcp");
    }

    @Test
    void shouldAcceptAllowlistedLoopbackHttpWhenExplicitlyEnabled() {
        McpEndpointValidator validator = validator(
                properties(true, true, "127.0.0.1:18081"),
                ipv4(127, 0, 0, 1)
        );

        URI normalized = validator.validate("http://127.0.0.1:18081/mcp");

        assertThat(normalized.toString()).isEqualTo("http://127.0.0.1:18081/mcp");
    }

    @Test
    void shouldNormalizeIpv6BracketNotationInTheAllowlist() {
        McpEndpointValidator validator = validator(
                properties(true, false, "[2606:4700:4700::1111]"),
                literal("2606:4700:4700::1111")
        );

        URI normalized = validator.validate("https://[2606:4700:4700::1111]/mcp");

        assertThat(normalized.toString()).isEqualTo("https://[2606:4700:4700::1111]/mcp");
    }

    private static McpEndpointValidator validator(McpProperties properties, InetAddress... addresses) {
        DnsResolver resolver = host -> addresses;
        return new McpEndpointValidator(properties, resolver);
    }

    private static McpProperties properties(
            boolean requireHttps,
            boolean allowLoopback,
            String... allowedHosts
    ) {
        McpProperties properties = new McpProperties();
        properties.setRequireHttps(requireHttps);
        properties.setAllowLoopbackForLocal(allowLoopback);
        properties.setAllowedHosts(List.of(allowedHosts));
        return properties;
    }

    private static DnsResolver failingDns() {
        return host -> {
            throw new UnknownHostException(host);
        };
    }

    private static InetAddress ipv4(int a, int b, int c, int d) {
        try {
            return InetAddress.getByAddress(new byte[] {(byte) a, (byte) b, (byte) c, (byte) d});
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static InetAddress mappedIpv6(int a, int b, int c, int d) {
        byte[] raw = new byte[16];
        raw[10] = (byte) 0xff;
        raw[11] = (byte) 0xff;
        raw[12] = (byte) a;
        raw[13] = (byte) b;
        raw[14] = (byte) c;
        raw[15] = (byte) d;
        try {
            return Inet6Address.getByAddress(null, raw, -1);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static InetAddress literal(String address) {
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void assertNotAllowed(ThrowingCallable callable) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode())
                                .isEqualTo(ErrorCode.MCP_ENDPOINT_NOT_ALLOWED)
                );
    }
}
