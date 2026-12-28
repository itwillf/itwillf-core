package com.itwillf.scanner;

import com.itwillf.scanner.replay.Replay;
import com.itwillf.store.Migrations;
import java.util.Arrays;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;

/** Collectors, detection, events and Telegram delivery (intent/intent.md, 7.6). */
@SpringBootApplication
public class ScannerApplication {

    /**
     * With {@code migrate} as the first argument, updates the database schema and exits. With {@code
     * replay}, reports what the detection finds in the stored history and exits.
     */
    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("migrate")) {
            System.exit(migrate(System.getenv("DATABASE_URL")));
        }
        if (args.length > 0 && args[0].equals("replay")) {
            System.exit(Replay.run(System.getenv("DATABASE_URL"), Arrays.copyOfRange(args, 1, args.length)));
        }
        SpringApplication.run(ScannerApplication.class, args);
    }

    /** Returns the exit code. A failure stops the deploy. */
    private static int migrate(String url) {
        if (url == null || url.isBlank()) {
            System.out.println("No DATABASE_URL, so there is nothing to migrate");
            return 0;
        }
        // Without Spring everything is logged, and Flyway's lines name the database.
        LoggingSystem.get(ScannerApplication.class.getClassLoader())
                .setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, LogLevel.OFF);
        try {
            Migrations.run(url);
        } catch (Throwable e) {
            System.err.println("The migration failed: " + describe(e));
            return 1;
        }
        System.out.println("The database is up to date");
        return 0;
    }

    private static String describe(Throwable e) {
        StringBuilder text = new StringBuilder(e.toString());
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            text.append("\n  caused by ").append(cause);
        }
        return text.toString();
    }
}
