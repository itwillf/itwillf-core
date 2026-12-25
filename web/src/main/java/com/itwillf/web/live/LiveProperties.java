package com.itwillf.web.live;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@LiveOnly
@ConfigurationProperties("itwillf")
record LiveProperties(
        boolean live,
        String databaseUrl,
        @DefaultValue({"https://itwillf.com", "https://www.itwillf.com", "https://itwillf-web.fly.dev"})
        List<String> allowedOrigins) {
}
