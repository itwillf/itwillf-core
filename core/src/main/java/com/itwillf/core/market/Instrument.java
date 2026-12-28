package com.itwillf.core.market;

import static java.util.Objects.requireNonNull;

/** One trading pair on one exchange. Every text field must be storable in PostgreSQL. */
public record Instrument(String exchange, String symbol, String base, String quote) {

    public Instrument {
        requireText(exchange, "exchange");
        requireText(symbol, "symbol");
        requireText(base, "base");
        requireText(quote, "quote");
    }

    /** Of the symbol alone, since instruments are looked up many times a second. */
    @Override
    public int hashCode() {
        return symbol.hashCode();
    }

    private static void requireText(String value, String name) {
        requireNonNull(value, name);
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " is empty");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0') {
                throw new IllegalArgumentException(name + " contains a NUL");
            }
            if (Character.isHighSurrogate(c) && i + 1 < value.length()
                    && Character.isLowSurrogate(value.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                throw new IllegalArgumentException(name + " contains a lone surrogate");
            }
        }
    }
}
