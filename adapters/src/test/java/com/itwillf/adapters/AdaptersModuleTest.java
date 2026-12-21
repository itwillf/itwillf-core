package com.itwillf.adapters;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.itwillf.core.Modules;
import org.junit.jupiter.api.Test;

class AdaptersModuleTest {

    @Test
    void seesCore() {
        assertEquals("core", Modules.CORE);
    }
}
