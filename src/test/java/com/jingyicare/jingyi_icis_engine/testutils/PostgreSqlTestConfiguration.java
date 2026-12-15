package com.jingyicare.jingyi_icis_engine.testutils;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.PostgreSQLContainer;

@TestConfiguration(proxyBeanMethods = false)
public class PostgreSqlTestConfiguration {
    // 默认使用 PostgreSQL 17。兼容性回归可通过 -Djingyi.test.postgresql.version=14 切换。
    @Bean
    @ServiceConnection
    public PostgreSQLContainer<?> postgresContainer(
        @Value("${jingyi.test.postgresql.database-name:jingyi_icis_test}") String databaseName,
        @Value("${jingyi.test.postgresql.version:17}") int version
    ) {
        return new PostgreSQLContainer<>("postgres:" + version)
            .withDatabaseName(databaseName);
    }
}
