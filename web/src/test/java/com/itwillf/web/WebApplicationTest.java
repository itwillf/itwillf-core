package com.itwillf.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class WebApplicationTest {

    @Test
    void doesNotStartWithoutADatabase(CapturedOutput output) {
        for (String url : new String[] {"", " "}) {
            assertThatThrownBy(() -> start(url))
                    .hasRootCauseMessage("DATABASE_URL is not set, and the web app needs a database");
        }

        assertThat(output).contains("DATABASE_URL is not set").doesNotContain("postgresql://");
    }

    @Test
    void doesNotRepeatABadDatabaseUrl(CapturedOutput output) {
        for (String url : new String[] {"postgresql://me:s3cret word@db/x", "mysql://me:s3cret@db/x"}) {
            assertThatThrownBy(() -> start(url)).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }

        assertThat(output).contains("Database URL must look like").doesNotContain("s3cret");
    }

    private static void start(String databaseUrl) {
        SpringApplication.run(WebApplication.class, "--server.port=0", "--itwillf.database-url=" + databaseUrl)
                .close();
    }
}
