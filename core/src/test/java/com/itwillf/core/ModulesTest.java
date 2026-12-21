package com.itwillf.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class ModulesTest {

    @Test
    void moduleIsOnTheClasspath() {
        assertEquals("core", Modules.CORE);
    }
}
