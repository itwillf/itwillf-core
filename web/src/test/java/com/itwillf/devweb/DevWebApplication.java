package com.itwillf.devweb;

import com.itwillf.web.WebApplication;
import com.itwillf.web.testing.FakeScanner;
import java.util.stream.Stream;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;

/**
 * The live page on port 8080 with a stand-in for the scanner and endpoints for test events:
 * {@code ./gradlew :web:bootTestRun}, with {@code --args='--demo=true'} for made-up events.
 * It lives in the tests, so that none of it ships.
 */
public class DevWebApplication {

    private static final FakeScanner SCANNER = new FakeScanner();

    static class Scanner {
        @Bean
        FakeScanner scanner() {
            return SCANNER;
        }
    }

    public static void main(String[] args) {
        String[] settings = {
                "--itwillf.scanner-url=" + SCANNER.url(),
                // The page as served here, and under `npm run dev`.
                "--itwillf.allowed-origins=http://localhost:8080,http://localhost:5173"
        };
        SpringApplication.from(WebApplication::main)
                .with(DevController.class, DemoFeed.class, Scanner.class)
                .run(Stream.of(args, settings).flatMap(Stream::of).toArray(String[]::new));
    }
}
