package com.itwillf.core.event;

/** JSON has no NaN or infinity, so no record may hold one. */
final class Numbers {

    private Numbers() {
    }

    static void requireFinite(double value, String name) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(name + " is not finite: " + value);
        }
    }

    static void requireFiniteIfPresent(Double value, String name) {
        if (value != null) {
            requireFinite(value, name);
        }
    }
}
