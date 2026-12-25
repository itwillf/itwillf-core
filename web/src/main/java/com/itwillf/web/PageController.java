package com.itwillf.web;

import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * The page at {@code /}: the live page when {@code itwillf.live} is true, else the placeholder.
 * Their file names redirect there, so that each address shows what {@code /} shows.
 */
@Controller
class PageController {

    private final Resource page;

    // A string, read as @LiveOnly reads it: a boolean would also take yes, on and 1, and show the
    // live page without the API it needs.
    PageController(@Value("${itwillf.live:false}") String live) {
        page = new ClassPathResource("true".equalsIgnoreCase(live) ? "static/live.html" : "static/index.html");
    }

    @GetMapping("/")
    ResponseEntity<Resource> page() {
        if (!page.exists()) { // built without the UI
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .body(page);
    }

    @GetMapping({"/index.html", "/live.html"})
    ResponseEntity<Void> fileNames() {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("/")).build();
    }
}
