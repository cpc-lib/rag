package com.rag.api.infrastructure.graph;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Neo4j 连接配置（api 与 worker 共享 rag.neo4j.* 命名空间）。
 */
@Data
@ConfigurationProperties(prefix = "rag.neo4j")
public class Neo4jProperties {

    private boolean enabled = true;
    private String uri = "bolt://127.0.0.1:7687";
    private String username = "neo4j";
    private String password = "";
    private String database = "neo4j";
    private int connectionTimeoutSeconds = 5;
    private int queryTimeoutSeconds = 5;
    private int maxConnectionPoolSize = 32;
}
