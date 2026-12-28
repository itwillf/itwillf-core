package com.itwillf.web.live;

import com.itwillf.store.ChangeListener;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The live page's connection to the store, a pool of 2 and the feed's LISTEN connection, and the
 * rate limit on its endpoints. The web app only reads; it never runs migrations.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LiveProperties.class)
class LiveConfiguration {

    @Bean
    HikariDataSource dataSource(LiveProperties properties) {
        if (properties.databaseUrl() == null || properties.databaseUrl().isBlank()) {
            throw new IllegalStateException("DATABASE_URL is not set, and the web app needs a database");
        }
        return Database.open(properties.databaseUrl(), 2);
    }

    @Bean
    EventFeed eventFeed(HikariDataSource dataSource, LiveProperties properties) {
        return new EventFeed(new EventStore(dataSource), () -> new ChangeListener(properties.databaseUrl()));
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter() {
        var registration = new FilterRegistrationBean<>(new RateLimitFilter(Clock.systemUTC()));
        registration.addUrlPatterns("/api/*", "/ws");
        return registration;
    }
}
