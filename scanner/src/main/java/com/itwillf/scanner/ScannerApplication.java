package com.itwillf.scanner;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Collectors, detection, events and Telegram delivery (intent/intent.md, 7.6). */
@SpringBootApplication
public class ScannerApplication {

    public static void main(String[] args) {
        SpringApplication.run(ScannerApplication.class, args);
    }
}
