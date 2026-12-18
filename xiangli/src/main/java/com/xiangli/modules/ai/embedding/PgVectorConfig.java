package com.xiangli.modules.ai.embedding;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Dedicated PostgreSQL pool for vector data, separate from the MySQL business database. */
@Configuration
@ConditionalOnProperty(prefix = "xiangli.ai.embedding", name = "vector-store", havingValue = "pgvector")
@ConditionalOnExpression("'${xiangli.ai.embedding.enabled:false}' == 'true' and '${xiangli.ai.embedding.api-key:}' != ''")
public class PgVectorConfig {
    @Bean(name = "aiVectorDataSource", destroyMethod = "close")
    public HikariDataSource aiVectorDataSource(EmbeddingProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(properties.getVectorJdbcUrl());
        dataSource.setUsername(properties.getVectorJdbcUsername());
        dataSource.setPassword(properties.getVectorJdbcPassword());
        dataSource.setMaximumPoolSize(5);
        dataSource.setMinimumIdle(1);
        dataSource.setConnectionTimeout(3000);
        dataSource.setPoolName("ai-vector-pool");
        return dataSource;
    }

    @Bean(name = "aiVectorJdbcTemplate")
    public JdbcTemplate aiVectorJdbcTemplate(
            @org.springframework.beans.factory.annotation.Qualifier("aiVectorDataSource")
            HikariDataSource aiVectorDataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(aiVectorDataSource);
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS vector");
        jdbc.execute("CREATE TABLE IF NOT EXISTS xiangli_ai_vector_state ("
                + "state_id SMALLINT PRIMARY KEY CHECK (state_id = 1), "
                + "last_update_time VARCHAR(32), shop_ids TEXT NOT NULL DEFAULT '[]')");
        return jdbc;
    }

    @Bean
    public VectorStore aiPgVectorStore(EmbeddingModel embeddingModel, EmbeddingProperties properties,
                                       @org.springframework.beans.factory.annotation.Qualifier("aiVectorJdbcTemplate")
                                       JdbcTemplate jdbc) {
        return PgVectorStore.builder(jdbc, embeddingModel)
                .dimensions(properties.getVectorDimensions())
                .vectorTableName("xiangli_ai_shop_vectors")
                .initializeSchema(true)
                .build();
    }
}
