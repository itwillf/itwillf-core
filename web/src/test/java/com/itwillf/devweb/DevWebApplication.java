package com.itwillf.devweb;

import com.itwillf.store.testing.TestDatabase;
import com.itwillf.web.WebApplication;
import java.util.stream.Stream;
import org.springframework.boot.SpringApplication;

/**
 * The live page on port 8080 with a throwaway database and endpoints for test events:
 * {@code ./gradlew :web:bootTestRun}, with {@code --args='--demo=true'} for made-up events.
 * Needs Docker. It lives in the tests, so that none of it ships.
 */
public class DevWebApplication {

    public static void main(String[] args) {
        String[] settings = {
                "--itwillf.live=true",
                "--itwillf.database-url=" + TestDatabase.freshUrl(),
                // The page as served here, and under `npm run dev`.
                "--itwillf.allowed-origins=http://localhost:8080,http://localhost:5173"
        };
        SpringApplication.from(WebApplication::main)
                .with(DevController.class, DemoFeed.class)
                .run(Stream.of(args, settings).flatMap(Stream::of).toArray(String[]::new));
    }
}
