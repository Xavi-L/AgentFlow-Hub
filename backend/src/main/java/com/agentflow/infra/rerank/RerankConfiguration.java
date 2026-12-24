package com.agentflow.infra.rerank;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(RerankProperties.class)
public class RerankConfiguration {

    @Bean
    @ConditionalOnMissingBean(RerankGateway.class)
    public RerankGateway rerankGateway(RerankProperties properties, ObjectMapper objectMapper) {
        return new HttpRerankGateway(properties, objectMapper);
    }
}
