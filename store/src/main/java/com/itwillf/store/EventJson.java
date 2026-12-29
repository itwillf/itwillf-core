package com.itwillf.store;

import com.itwillf.core.event.Event;
import com.itwillf.core.event.EventMemory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.json.JsonMapper;

/** The JSON format of events and status: lowercase enum values and ISO-8601 times. */
public final class EventJson {

    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(EnumFeature.WRITE_ENUMS_TO_LOWERCASE)
            .enable(MapperFeature.ACCEPT_CASE_INSENSITIVE_ENUMS)
            // Otherwise a record written without a newer boolean field cannot be read.
            .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .build();

    private EventJson() {
    }

    public static JsonMapper mapper() {
        return MAPPER;
    }

    public static String write(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    public static Event readEvent(String json) {
        return MAPPER.readValue(json, Event.class);
    }

    /**
     * Stricter than for events: a number that is missing fails, since 0 would pass for a time, and
     * so does a memory without the start price of its lead.
     */
    static EventMemory readMemory(String json) {
        EventMemory memory = MAPPER.readerFor(EventMemory.class)
                .with(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .readValue(json);
        if (!memory.startPrices().containsKey(memory.leadSymbol())) {
            throw new IllegalArgumentException("The lead has no start price");
        }
        return memory;
    }
}
