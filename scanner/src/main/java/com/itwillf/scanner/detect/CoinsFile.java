package com.itwillf.scanner.detect;

import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Tracker;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** Reads core's coins.yml. Anything unexpected in it is an error that names the place. */
public final class CoinsFile {

    private static final Set<String> LISTS = Set.of("dollars", "fiat", "gold", "stocks");

    private CoinsFile() {
    }

    /** From the class path. */
    public static CoinTable read() {
        try (InputStream file = CoinTable.class.getResourceAsStream("/coins.yml")) {
            if (file == null) {
                throw new IllegalStateException("coins.yml is not on the class path");
            }
            return parse(new String(file.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static CoinTable parse(String yaml) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Map<?, ?> file = map(new Yaml(new SafeConstructor(options)).load(yaml), "the file");
        for (Object key : file.keySet()) {
            if (!LISTS.contains(key) && !key.equals("trackers")) {
                throw wrong("unknown key " + key);
            }
        }
        Set<String> standalone = new HashSet<>(names(file, "fiat"));
        standalone.addAll(names(file, "gold"));
        Map<String, Tracker> trackers = new HashMap<>();
        map(file.get("trackers"), "trackers").forEach((name, value) ->
                trackers.put(name(name, "trackers"), tracker(value, "trackers." + name)));
        return new CoinTable(names(file, "dollars"), standalone, names(file, "stocks"), trackers);
    }

    private static Tracker tracker(Object value, String place) {
        Map<?, ?> fields = map(value, place);
        for (Object key : fields.keySet()) {
            if (!key.equals("tracks") && !key.equals("leverage")) {
                throw wrong("unknown key " + key + " in " + place);
            }
        }
        Object leverage = fields.containsKey("leverage") ? fields.get("leverage") : 1;
        if (!(leverage instanceof Number number) || number.doubleValue() == 0) {
            throw wrong("the leverage of " + place + " is not a number other than 0: " + leverage);
        }
        return new Tracker(name(fields.get("tracks"), place), number.doubleValue());
    }

    private static Set<String> names(Map<?, ?> file, String key) {
        if (!(file.get(key) instanceof List<?> list)) {
            throw wrong(key + " is not a list");
        }
        Set<String> names = new HashSet<>();
        for (Object name : list) {
            names.add(name(name, key));
        }
        return names;
    }

    private static Map<?, ?> map(Object value, String place) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw wrong(place + " is not a map");
    }

    /** YAML reads names such as ON, NO and 123 as something else unless they are quoted. */
    private static String name(Object value, String place) {
        if (value instanceof String name) {
            return name;
        }
        throw wrong("a name in " + place + " is missing or needs quotes: " + value);
    }

    private static IllegalArgumentException wrong(String what) {
        return new IllegalArgumentException("coins.yml: " + what);
    }
}
