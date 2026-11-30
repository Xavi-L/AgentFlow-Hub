package com.agentflow.infra.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(McpProperties.class)
public class McpConfiguration {

    @Bean
    public DnsResolver dnsResolver() {
        return InetAddress::getAllByName;
    }

    @Bean
    public McpSecretResolver mcpSecretResolver(McpProperties properties) {
        return new McpSecretResolver(properties, System::getenv);
    }

    @Bean
    public McpEndpointValidator mcpEndpointValidator(
            McpProperties properties,
            DnsResolver dnsResolver
    ) {
        return new McpEndpointValidator(properties, dnsResolver);
    }

    @Bean
    public HttpClient mcpHttpClient(McpProperties properties) {
        return HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()))
                .build();
    }

    @Bean
    public StreamableHttpMcpClient streamableHttpMcpClient(
            McpProperties properties,
            McpEndpointValidator mcpEndpointValidator,
            McpSecretResolver mcpSecretResolver,
            ObjectMapper objectMapper,
            HttpClient mcpHttpClient
    ) {
        return new StreamableHttpMcpClient(
                properties,
                mcpEndpointValidator,
                mcpSecretResolver,
                objectMapper,
                mcpHttpClient
        );
    }
}
