package com.itwillf.web.live;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;

/** {@code /ws}, for the site's own pages only, fed by the event feed. */
@LiveOnly
@Configuration(proxyBeanMethods = false)
@EnableWebSocket
class LiveSocketConfiguration {

    @Bean
    LiveSocketHandler liveSocketHandler(EventFeed feed) {
        LiveSocketHandler handler = new LiveSocketHandler(feed);
        feed.addListener(handler);
        return handler;
    }

    @Bean
    WebSocketConfigurer liveSocket(LiveSocketHandler handler, LiveProperties properties) {
        return registry -> registry.addHandler(handler, "/ws")
                .setAllowedOrigins(properties.allowedOrigins().toArray(String[]::new));
    }
}
