package com.itwillf.scanner.collect;

import com.itwillf.adapters.binance.BinanceAdapter;
import com.itwillf.adapters.binance.BinanceSettings;
import com.itwillf.core.market.ExchangeAdapter;
import com.itwillf.store.BarStore;
import com.itwillf.store.Cleanup;
import com.itwillf.store.Database;
import com.zaxxer.hikari.HikariDataSource;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.StringUtils;

/**
 * Collects Binance trades into the price history, if there is a database.
 *
 * <p>Spring closes a bean before the beans it was made from. So on shutdown the adapter closes
 * first, then the loop, the writer and the pool, and each hands what it still has to the next.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(CollectorProperties.class)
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

        @Bean
        HikariDataSource dataSource(CollectorProperties properties) {
            return Database.open(properties.databaseUrl(), 2);
        }

        @Bean
        BarStore barStore(HikariDataSource dataSource) {
            return new BarStore(dataSource);
        }

        @Bean
        HistoryWriter historyWriter(BarStore store) {
            return new HistoryWriter(store, RETRY_DELAY);
        }

        @Bean(initMethod = "start")
        MarketLoop marketLoop(HistoryWriter writer) {
            return new MarketLoop(BINANCE, QUEUE_SIZE, writer::add, Clock.systemUTC());
        }

        /** Started here, which returns at once, so that the loop is known to outlive it. */
        @Bean
        ExchangeAdapter binanceAdapter(CollectorProperties properties, MarketLoop loop) {
            var adapter = new BinanceAdapter(BinanceSettings.defaults(
                    properties.binance().restUrl(), properties.binance().streamUrl()));
            adapter.start(loop);
            return adapter;
        }

        @Bean(initMethod = "start")
        Housekeeping housekeeping(BarStore store, HikariDataSource dataSource) {
            return new Housekeeping(BINANCE, store, new Cleanup(dataSource), Clock.systemUTC());
        }

        @Bean(initMethod = "start")
        MinuteReport minuteReport(MarketLoop loop, HistoryWriter writer) {
            return new MinuteReport(loop, writer);
        }
    }
}
