package com.itwillf.scanner.collect;

import com.itwillf.adapters.binance.BinanceAdapter;
import com.itwillf.adapters.binance.BinanceSettings;
import com.itwillf.adapters.bybit.BybitAdapter;
import com.itwillf.adapters.bybit.BybitSettings;
import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.detect.CoinTable;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.scanner.detect.CoinsFile;
import com.itwillf.scanner.detect.DetectionProperties;
import com.itwillf.scanner.detect.EventPublisher;
import com.itwillf.scanner.detect.Heartbeat;
import com.itwillf.scanner.detect.LiveWatch;
import com.itwillf.scanner.detect.PageFeed;
import com.itwillf.scanner.detect.PageFeedServlet;
import com.itwillf.scanner.detect.SharedStart;
import com.itwillf.scanner.detect.Takeover;
import com.itwillf.scanner.detect.WarmUp;
import com.itwillf.store.BarStore;
import com.itwillf.store.Cleanup;
import com.itwillf.store.Database;
import com.itwillf.store.EventStore;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Collects the trades of every enabled exchange into the price history and publishes the events found
 * in them, if there is a database.
 *
 * <p>Spring closes a bean before the beans it was made from. So on shutdown the adapters close
 * first, then the loop, the warm-ups, the event publisher, the history writer and the pools, and
 * each hands what it still has to the next.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({CollectorProperties.class, DetectionProperties.class})
class CollectorConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CollectorConfiguration.class);

    /** Of each exchange. */
    private static final int QUEUE_SIZE = 100_000;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(5);

    CollectorConfiguration(CollectorProperties properties) {
        log.info(StringUtils.hasText(properties.databaseUrl())
                ? "Collecting the trades of " + String.join(" and ", properties.exchanges()) + " into the database"
                : "No DATABASE_URL, so nothing is collected");
    }

    static final class HasDatabase implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return StringUtils.hasText(context.getEnvironment().getProperty("itwillf.database-url"));
        }
    }

    @Configuration(proxyBeanMethods = false)
    @Conditional(HasDatabase.class)
    static class Collecting {

        /** For the price history. The publisher has a pool of its own, so that neither holds up the other. */
        @Bean
        HikariDataSource historyPool(CollectorProperties properties) {
            return Database.open(properties.databaseUrl(), 2);
        }

        @Bean
        HikariDataSource eventPool(CollectorProperties properties) {
            return Database.open(properties.databaseUrl(), 1);
        }

        @Bean
        BarStore barStore(@Qualifier("historyPool") HikariDataSource pool) {
            return new BarStore(pool);
        }

        @Bean
        HistoryWriter historyWriter(BarStore store) {
            return new HistoryWriter(store, RETRY_DELAY);
        }

        /** After the writer, so that it closes before it. */
        @Bean
        @DependsOn("historyWriter")
        EventPublisher eventPublisher(@Qualifier("eventPool") HikariDataSource pool, PageFeed feed,
                                      CollectorProperties properties) {
            return new EventPublisher(
                    new Takeover(new EventStore(pool), properties.exchanges(), Clock.systemUTC()), feed);
        }

        @Bean
        PageFeed pageFeed(@Qualifier("eventPool") HikariDataSource pool) {
            return new PageFeed(new EventStore(pool));
        }

        /** For the web machines, over Fly's private network. The scanner has no public address. */
        @Bean
        ServletRegistrationBean<PageFeedServlet> pageFeedServlet(PageFeed feed) {
            return new ServletRegistrationBean<>(new PageFeedServlet(feed), PageFeedServlet.PATH);
        }

        @Bean
        CoinsFile.Coins coins(CollectorProperties properties) {
            return CoinsFile.read(properties.exchanges());
        }

        @Bean
        LiveWatch liveWatch(CollectorProperties properties, CoinsFile.Coins coins, DetectionProperties detection,
                            EventPublisher publisher) {
            // In the order of the properties: the first one is special.
            var tables = new LinkedHashMap<String, CoinTable>();
            properties.exchanges().forEach(exchange -> tables.put(exchange, coins.byExchange().get(exchange)));
            return new LiveWatch(new MarketWatch(tables, new CoinRules(coins.joined(), coins.separate()),
                    detection.settings(), UUID::randomUUID, publisher::changed, publisher::joined, found -> { }));
        }

        @Bean
        PerExchange<WarmUp> warmUps(CollectorProperties properties, BarStore store, LiveWatch watch,
                                    EventPublisher publisher) {
            var start = new SharedStart(properties.exchanges(), properties.startPatience(), publisher::begin);
            return perExchange(properties,
                    exchange -> new WarmUp(exchange, store, watch, start, Clock.systemUTC()));
        }

        @Bean
        Heartbeat heartbeat(LiveWatch watch, PerExchange<WarmUp> warmUps, EventPublisher publisher) {
            var heartbeat = new Heartbeat(watch,
                    () -> warmUps.byExchange().values().stream().mapToInt(WarmUp::ready).sum(), Clock.systemUTC());
            publisher.start(heartbeat::status);
            return heartbeat;
        }

        /** After the warm-ups, so that it closes before them: what it still does may make events. */
        @Bean(initMethod = "start")
        @DependsOn("warmUps")
        MarketLoop marketLoop(CollectorProperties properties, LiveWatch watch, HistoryWriter writer) {
            return new MarketLoop(properties.exchanges(), QUEUE_SIZE, watch, minute -> {
                writer.add(minute);
                watch.history(minute);
            }, Clock.systemUTC());
        }

        /** Started here, which returns at once, so that the loop and the warm-ups are known to outlive them. */
        @Bean
        PerExchange<ExchangeAdapter> adapters(CollectorProperties properties, CoinsFile.Coins coins,
                                              MarketLoop loop, PerExchange<WarmUp> warmUps) {
            PerExchange<ExchangeAdapter> adapters =
                    perExchange(properties, exchange -> adapter(exchange, properties, coins));
            adapters.byExchange().forEach((exchange, adapter) -> {
                warmUps.of(exchange).start(adapter, loop.coverage(exchange), work -> loop.execute(exchange, work));
                adapter.start(loop.feed(exchange));
            });
            return adapters;
        }

        private static ExchangeAdapter adapter(String exchange, CollectorProperties properties,
                                               CoinsFile.Coins coins) {
            return switch (exchange) {
                case CollectorProperties.BINANCE -> new BinanceAdapter(BinanceSettings.defaults(
                        properties.binance().restUrl(), properties.binance().streamUrl()));
                case CollectorProperties.BYBIT -> new BybitAdapter(BybitSettings.defaults(
                        properties.bybit().restUrl(), properties.bybit().streamUrl())
                        .withKnownStocks(coins.byExchange().get(exchange).stocks()));
                default -> throw new IllegalArgumentException("no adapter for " + exchange);
            };
        }

        private static <T extends AutoCloseable> PerExchange<T> perExchange(CollectorProperties properties,
                                                                            Function<String, T> part) {
            var parts = new LinkedHashMap<String, T>();
            properties.exchanges().forEach(exchange -> parts.put(exchange, part.apply(exchange)));
            return new PerExchange<>(parts);
        }

        @Bean(initMethod = "start")
        Housekeeping housekeeping(CollectorProperties properties, BarStore store,
                                  @Qualifier("historyPool") HikariDataSource pool) {
            return new Housekeeping(properties.exchanges(), store, new Cleanup(pool), Clock.systemUTC());
        }

        @Bean(initMethod = "start")
        MinuteReport minuteReport(MarketLoop loop, HistoryWriter writer, PerExchange<WarmUp> warmUps,
                                  LiveWatch watch, EventPublisher publisher) {
            return new MinuteReport(loop, writer, warmUps.byExchange(), watch, publisher);
        }
    }
}
