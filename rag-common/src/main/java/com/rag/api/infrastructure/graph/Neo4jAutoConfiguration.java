package com.rag.api.infrastructure.graph;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Neo4j 知识图谱存储自动配置（rag-api 与 rag-worker 共享）。
 */
@AutoConfiguration
@EnableConfigurationProperties(Neo4jProperties.class)
public class Neo4jAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean(GraphStore.class)
    public GraphStore graphStore(Neo4jProperties properties) {
        return new Neo4jGraphStore(properties);
    }
}
