package com.itwillf.scanner.collect;

import com.itwillf.adapters.binance.BinanceAdapter;
import com.itwillf.adapters.binance.BinanceSettings;
import com.itwillf.core.MarketWatch;
import com.itwillf.core.coin.CoinRules;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.scanner.detect.CoinsFile;
import com.itwillf.scanner.detect.DetectionProperties;
import com.itwillf.scanner.detect.EventPublisher;
import com.itwillf.scanner.detect.Heartbeat;
import com.itwillf.scanner.detect.LiveWatch;
import com.itwillf.scanner.detect.PageFeed;
import com.itwillf.scanner.detect.PageFeedServlet;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
 * Collects Binance trades into the price history and publishes the events found in them, if there
 * is a database.
 *
 * <p>Spring closes a bean before the beans it was made from. So on shutdown the adapter closes
 * first, then the loop, the warm-up, the event publisher, the history writer and the pools, and
 * each hands what it still has to the next.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({CollectorProperties.class, DetectionProperties.class})
class CollectorConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CollectorConfiguration.class);

    private static final String BINANCE = "binance";
    private static final int QUEUE_SIZE = 100_000;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(5);

    CollectorConfiguration(CollectorProperties properties) {
        log.info(StringUtils.hasText(properties.databaseUrl())
                ? "Collecting Binance trades into the database"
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
        EventPublisher eventPublisher(@Qualifier("eventPool") HikariDataSource pool, PageFeed feed) {
            return new EventPublisher(new Takeover(new EventStore(pool), Clock.systemUTC()), feed);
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
        LiveWatch liveWatch(DetectionProperties detection, EventPublisher publisher) {
            CoinsFile.Coins coins = CoinsFile.read(Set.of(BINANCE));
            return new LiveWatch(new MarketWatch(
                    new LinkedHashMap<>(Map.of(BINANCE, coins.byExchange().get(BINANCE))),
                    new CoinRules(coins.joined(), coins.separate()), detection.settings(),
                    UUID::randomUUID, publisher::changed, link -> { }, found -> { }));
        }

        @Bean
        WarmUp warmUp(BarStore store, LiveWatch watch, EventPublisher publisher) {
            return new WarmUp(BINANCE, store, watch, publisher::begin, Clock.systemUTC());
        }

        @Bean
        Heartbeat heartbeat(LiveWatch watch, WarmUp warmUp, EventPublisher publisher) {
            var heartbeat = new Heartbeat(BINANCE, watch, warmUp::ready, Clock.systemUTC());
            publisher.start(heartbeat::status);
            return heartbeat;
        }

        /** After the warm-up, so that it closes before it: what it still does may make events. */
        @Bean(initMethod = "start")
        @DependsOn("warmUp")
        MarketLoop marketLoop(LiveWatch watch, HistoryWriter writer) {
            return new MarketLoop(BINANCE, QUEUE_SIZE, watch, minute -> {
                writer.add(minute);
                watch.history(minute);
            }, Clock.systemUTC());
        }

        /** Started here, which returns at once, so that the loop and the warm-up are known to outlive it. */
        @Bean
        ExchangeAdapter binanceAdapter(CollectorProperties properties, MarketLoop loop, WarmUp warmUp) {
            var adapter = new BinanceAdapter(BinanceSettings.defaults(
                    properties.binance().restUrl(), properties.binance().streamUrl()));
            warmUp.start(adapter, loop.coverage(), loop::execute);
            adapter.start(loop);
            return adapter;
        }

        @Bean(initMethod = "start")
        Housekeeping housekeeping(BarStore store, @Qualifier("historyPool") HikariDataSource pool) {
            return new Housekeeping(BINANCE, store, new Cleanup(pool), Clock.systemUTC());
        }

        @Bean(initMethod = "start")
        MinuteReport minuteReport(MarketLoop loop, HistoryWriter writer, WarmUp warmUp, LiveWatch watch,
                                  EventPublisher publisher) {
            return new MinuteReport(loop, writer, warmUp, watch, publisher);
        }
    }
}
