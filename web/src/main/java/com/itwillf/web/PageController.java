package com.itwillf.web;

import java.io.IOException;
import java.net.URI;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.util.DigestUtils;
import org.springframework.web.bind.annotation.GetMapping;

/** The live page at {@code /}. Its script and style are in it, so it is all a browser needs. */
@Controller
class PageController {

    /** Null when built without the UI. */
    private final byte[] page;
    private final String etag;

    PageController() throws IOException {
        var file = new ClassPathResource("static/index.html");
        page = file.exists() ? file.getContentAsByteArray() : null;
        // From the content, so that every machine with this version gives the same. Weak, because
        // the page is also sent compressed.
        etag = page == null ? null : "W/\"" + DigestUtils.md5DigestAsHex(page) + "\"";
    }

    /** The browser asks every time, and gets the page only if it has changed. */
    @GetMapping("/")
    ResponseEntity<byte[]> page() {
        if (page == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noCache())
                .eTag(etag)
                .contentType(MediaType.parseMediaType("text/html;charset=UTF-8"))
                .body(page);
    }

    @GetMapping("/index.html")
    ResponseEntity<Void> fileName() {
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create("/")).build();
    }
}
