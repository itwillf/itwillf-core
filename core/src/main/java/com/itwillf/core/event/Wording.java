package com.itwillf.core.event;

/** Every text that the public reads about an event. It describes, and never advises. */
final class Wording {

    /** From this share of the volume on, one side is named as the cause. */
    private static final double MOST_PCT = 55;

    private Wording() {
    }

    /** @param buySharePct null if unknown */
    static String headline(Direction direction, Double buySharePct, String coin) {
        return switch (direction) {
            case UP -> (buySharePct != null && buySharePct >= MOST_PCT
                    ? "🔺 Unusual buying on " : "🔺 Sharp rise on ") + coin;
            case DOWN -> (buySharePct != null && 100 - buySharePct >= MOST_PCT
                    ? "🔻 Unusual selling on " : "🔻 Sharp drop on ") + coin;
            case NONE -> "🔹 Unusual volume on " + coin;
        };
    }

    /** The same about a coin whose name has changed. */
    static String renamed(String headline, String before, String now) {
        return headline.endsWith(before)
                ? headline.substring(0, headline.length() - before.length()) + now : headline;
    }
}
