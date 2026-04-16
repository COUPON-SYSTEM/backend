package com.company.demo.giftcoupon.outbox.relay;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;

import javax.sql.DataSource;

@Configuration
@Profile("test")
public class QueryCounterConfig {

    @Bean
    public QueryCounter queryCounter() {
        return new QueryCounter();
    }

    @Bean
    @Primary
    public DataSource dataSource(DataSourceProperties properties, QueryCounter queryCounter) {
        DataSource original = properties.initializeDataSourceBuilder().build();
        return queryCounter.wrap(original);
    }
}
