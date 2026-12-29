package com.itwillf.web.live;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("itwillf")
record LiveProperties(
        String databaseUrl,
        @DefaultValue({"https://itwillf.com", "https://www.itwillf.com", "https://itwillf-web.fly.dev"})
        List<String> allowedOrigins) {
}
