package com.itwillf.web.live;

import java.time.Clock;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The live page's connection to the scanner, and the rate limit on its endpoints. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LiveProperties.class)
class LiveConfiguration {

    @Bean
    EventFeed eventFeed(LiveProperties properties) {
        return new EventFeed(new ScannerLink(properties.scannerUrl()));
    }

    @Bean
    FilterRegistrationBean<RateLimitFilter> rateLimitFilter() {
        var registration = new FilterRegistrationBean<>(new RateLimitFilter(Clock.systemUTC()));
        registration.addUrlPatterns("/api/*", "/ws");
        return registration;
    }
}
