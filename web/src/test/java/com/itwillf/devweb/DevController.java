package com.itwillf.devweb;

import com.itwillf.core.status.ScannerStatus;
import com.itwillf.store.EventJson;
import com.itwillf.web.testing.FakeScanner;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Has the scanner's stand-in publish whatever it is sent. */
@RestController
class DevController {

    private final FakeScanner scanner;

    DevController(FakeScanner scanner) {
        this.scanner = scanner;
    }

    @PostMapping(path = "/test/events", consumes = MediaType.APPLICATION_JSON_VALUE)
    void event(@RequestBody String json) {
        scanner.publish(EventJson.readEvent(json));
    }

    @PostMapping(path = "/test/status", consumes = MediaType.APPLICATION_JSON_VALUE)
    void status(@RequestBody String json) {
        scanner.heartbeat(EventJson.mapper().readValue(json, ScannerStatus.class));
    }
}
