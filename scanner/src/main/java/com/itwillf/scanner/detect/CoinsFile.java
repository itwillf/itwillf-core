package com.itwillf.scanner.detect;

import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.detect.CoinTable.Rename;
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

    /** What may have a section of its own. */
    private static final Set<String> EXCHANGES = Set.of("binance", "bybit");
    /** Of every exchange. Stocks and renames are always those of one. */
    private static final Set<String> SHARED =
            Set.of("dollars", "fiat", "gold", "trackers", "joined", "separate");
    private static final Set<String> OF_ONE_EXCHANGE =
            Set.of("dollars", "fiat", "gold", "stocks", "trackers", "renames");

    /**
     * @param byExchange with what holds for every exchange
     * @param joined     tickers that are the same coin everywhere
     * @param separate   tickers that are never the same coin
     */
    public record Coins(Map<String, CoinTable> byExchange, Set<String> joined, Set<String> separate) {

        public Coins {
            byExchange = Map.copyOf(byExchange);
            joined = Set.copyOf(joined);
            separate = Set.copyOf(separate);
        }
    }

    private CoinsFile() {
    }

    /** From the class path. */
    public static Coins read(Set<String> exchanges) {
        try (InputStream file = CoinTable.class.getResourceAsStream("/coins.yml")) {
            if (file == null) {
                throw new IllegalStateException("coins.yml is not on the class path");
            }
            return parse(new String(file.readAllBytes(), StandardCharsets.UTF_8), exchanges);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Coins parse(String yaml, Set<String> exchanges) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        Map<?, ?> file = map(new Yaml(new SafeConstructor(options)).load(yaml), "the file");
        Map<String, CoinTable> tables = new HashMap<>();
        for (Object key : file.keySet()) {
            if (EXCHANGES.contains(key)) {
                // Also of an exchange that is off, so that a mistake does not wait for the day it is on.
                tables.put((String) key, table(file, (String) key));
            } else if (!SHARED.contains(key)) {
                throw wrong("unknown key " + key);
            }
        }
        for (String exchange : exchanges) {
            if (!tables.containsKey(exchange)) {
                throw wrong("nothing about the exchange " + exchange);
            }
        }

        Set<String> joined = names(file, "joined", "");
        Set<String> separate = names(file, "separate", "");
        tables.forEach((exchange, table) -> table.renames().forEach((name, rename) -> {
            if (joined.contains(name) || separate.contains(name)) {
                throw wrong(name + " in joined or separate must be " + rename.coin()
                        + ", as " + exchange + ".renames has it");
            }
        }));
        for (String name : joined) {
            if (separate.contains(name)) {
                throw wrong(name + " is both in joined and in separate");
            }
        }
        tables.keySet().retainAll(exchanges);
        return new Coins(tables, joined, separate);
    }

    /** What holds for every exchange, and what its own section adds. */
    private static CoinTable table(Map<?, ?> file, String exchange) {
        Map<?, ?> own = map(file.get(exchange), exchange);
        String place = exchange + ".";
        for (Object key : own.keySet()) {
            if (!OF_ONE_EXCHANGE.contains(key)) {
                throw wrong("unknown key " + place + key);
            }
        }
        Set<String> dollars = names(file, "dollars", "");
        Set<String> standalone = names(file, "fiat", "");
        standalone.addAll(names(file, "gold", ""));
        Map<String, Tracker> trackers = trackers(file, "");
        if (own.containsKey("dollars")) {
            dollars.addAll(names(own, "dollars", place));
        }
        for (String list : List.of("fiat", "gold")) {
            if (own.containsKey(list)) {
                standalone.addAll(names(own, list, place));
            }
        }
        if (own.containsKey("trackers")) {
            trackers(own, place).forEach((name, tracker) -> {
                if (trackers.put(name, tracker) != null) {
                    throw wrong(name + " is both in trackers and in " + place + "trackers");
                }
            });
        }
        return new CoinTable(dollars, standalone,
                own.containsKey("stocks") ? names(own, "stocks", place) : Set.of(), trackers,
                own.containsKey("renames") ? renames(own.get("renames"), place + "renames") : Map.of());
    }

    private static Map<String, Rename> renames(Object value, String place) {
        Map<String, Rename> renames = new HashMap<>();
        map(value, place).forEach((name, rename) ->
                renames.put(name(name, place), rename(rename, place + "." + name)));
        Set<String> coins = new HashSet<>();
        renames.forEach((name, rename) -> {
            if (renames.containsKey(rename.coin())) {
                throw wrong(place + "." + name + " leads to " + rename.coin() + ", which is renamed too");
            }
            if (!coins.add(rename.coin())) {
                throw wrong("two names lead to " + place + "." + rename.coin());
            }
        });
        return renames;
    }

    private static Map<String, Tracker> trackers(Map<?, ?> section, String place) {
        String at = place + "trackers";
        Map<String, Tracker> trackers = new HashMap<>();
        map(section.get("trackers"), at).forEach((name, value) ->
                trackers.put(name(name, at), tracker(value, at + "." + name)));
        return trackers;
    }

    private static Rename rename(Object value, String place) {
        Map<?, ?> fields = map(value, place);
        for (Object key : fields.keySet()) {
            if (!key.equals("coin") && !key.equals("units")) {
                throw wrong("unknown key " + key + " in " + place);
            }
        }
        Object units = fields.containsKey("units") ? fields.get("units") : 1;
        if (!(units instanceof Number number) || !(number.doubleValue() > 0)
                || Double.isInfinite(number.doubleValue())) {
            throw wrong("the units of " + place + " are not a number above 0: " + units);
        }
        return new Rename(name(fields.get("coin"), place), number.doubleValue());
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

    /** @param place what the key is in, with a dot at the end; empty for the file itself */
    private static Set<String> names(Map<?, ?> section, String key, String place) {
        if (!(section.get(key) instanceof List<?> list)) {
            throw wrong(place + key + " is not a list");
        }
        Set<String> names = new HashSet<>();
        for (Object name : list) {
            names.add(name(name, place + key));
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
