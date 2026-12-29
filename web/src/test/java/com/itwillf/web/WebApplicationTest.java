package com.itwillf.web;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;

class WebApplicationTest {

    /** The page is served without a scanner, but an address that can never work is a mistake. */
    @Test
    void doesNotStartWithAnAddressThatIsNone() {
        assertThatThrownBy(() -> SpringApplication.run(WebApplication.class,
                "--server.port=0", "--itwillf.scanner-url=itwillf-scanner.internal:8081").close())
                .hasRootCauseMessage("The scanner's address must look like http://host:port");
    }
}
