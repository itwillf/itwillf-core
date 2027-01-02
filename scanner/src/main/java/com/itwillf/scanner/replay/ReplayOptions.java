package com.itwillf.scanner.replay;

import com.itwillf.core.coin.CoinLink;
import com.itwillf.core.detect.DetectionSettings;
import com.itwillf.scanner.detect.DetectionProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** The command line of a replay: its own options, and settings that replace those of the app. */
public final class ReplayOptions {

    /** In the scanner's order. */
    private static final List<String> EXCHANGES = List.of("binance", "bybit");
    private static final String SETTING = "itwillf.detection.";

    private final Map<String, String> options = new HashMap<>();
    private final List<String> settings = new ArrayList<>();

    /** Not a configuration, or the app would find it. */
    @EnableConfigurationProperties(DetectionProperties.class)
    static class OnlySettings {
    }

    private ReplayOptions() {
    }

    /** @param known the names of the options besides the settings; any other one is an error */
    public static ReplayOptions parse(String[] args, Set<String> known) {
        var parsed = new ReplayOptions();
        for (String arg : args) {
            String[] parts = arg.split("=", 2);
            String name = parts[0].replaceFirst("^--", "");
            if (!arg.startsWith("--") || parts.length < 2
                    || !name.startsWith(SETTING) && !known.contains(name)) {
                throw new IllegalArgumentException("Unknown option " + arg + ". There are "
                        + known.stream().sorted().map(each -> "--" + each + "=").toList()
                        + " and --" + SETTING + "...=");
            }
            if (name.startsWith(SETTING)) {
                parsed.settings.add(arg);
            } else {
                parsed.options.put(name, parts[1]);
            }
        }
        return parsed;
    }

    public String required(String name) {
        String value = options.get(name);
        if (value == null) {
            throw new IllegalArgumentException("--" + name + "= is missing");
        }
        return value;
    }

    /** Null if it is not given. */
    public String optional(String name) {
        return options.get(name);
    }

    /** Those of {@code --exchanges}, or all of them, in the scanner's order. */
    public List<String> exchanges() {
        String given = optional("exchanges");
        if (given == null) {
            return EXCHANGES;
        }
        Set<String> names = Set.copyOf(Arrays.asList(given.split(",")));
        if (!EXCHANGES.containsAll(names)) {
            throw new IllegalArgumentException("--exchanges= takes one or more of "
                    + String.join(",", EXCHANGES) + ", not " + given);
        }
        return EXCHANGES.stream().filter(names::contains).toList();
    }

    /** What an earlier replay joined, from the file that {@code --links} names. Empty without it. */
    public List<CoinLink> links() throws IOException {
        String file = optional("links");
        if (file == null) {
            return List.of();
        }
        requireTwoExchanges("links");
        return Joins.read(Path.of(file), exchanges().getFirst(), exchanges().getLast());
    }

    /** The file for what this replay joins, or null. */
    public String joins() {
        String file = optional("joins");
        if (file != null) {
            requireTwoExchanges("joins");
        }
        return file;
    }

    private void requireTwoExchanges(String option) {
        if (exchanges().size() < 2) {
            throw new IllegalArgumentException("--" + option + "= needs two exchanges");
        }
    }

    /** The app's own, read in the same way, with those of the command line. */
    public DetectionSettings settings() {
        try (var context = new SpringApplicationBuilder(OnlySettings.class).web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF).logStartupInfo(false)
                .properties("logging.level.root=error").run(settings.toArray(String[]::new))) {
            return context.getBean(DetectionProperties.class).settings();
        }
    }
}
