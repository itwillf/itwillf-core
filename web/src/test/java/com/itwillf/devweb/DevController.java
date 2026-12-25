package com.itwillf.devweb;

import com.itwillf.core.event.Event;
import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.EventJson;
import com.itwillf.store.EventStore;
import com.itwillf.store.Publisher;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Stands in for the scanner: publishes whatever it is sent. */
@RestController
class DevController {

    private final Publisher publisher;

    DevController(Publisher publisher) {
        this.publisher = publisher;
    }

    /** The one publisher, shared with the demo feed: a second claim would make this one stale. */
    @Bean
    static Publisher publisher(HikariDataSource dataSource) {
        return new EventStore(dataSource).claim();
    }

    @PostMapping(path = "/test/events", consumes = MediaType.APPLICATION_JSON_VALUE)
    void event(@RequestBody String json) {
        publisher.publish(List.of(EventJson.readEvent(json)));
    }

    @PostMapping(path = "/test/status", consumes = MediaType.APPLICATION_JSON_VALUE)
    void status(@RequestBody String json) {
        publisher.heartbeat(EventJson.mapper().readValue(json, ScannerStatus.class));
    }
}
