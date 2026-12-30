package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.scanner.detect.EventPublisher;
import com.itwillf.scanner.detect.LiveWatch;
import com.itwillf.scanner.detect.WarmUp;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs a few lines a minute that say how collecting and detection go: one for each exchange, and one
 * for all of them together. {@link MarketLoop.Counts} and
 * {@link LiveWatch.Counts} explain most of it.
 */
final class MinuteReport implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MinuteReport.class);

    private final MarketLoop loop;
    private final HistoryWriter writer;
    private final Map<String, WarmUp> warmUps;
    private final LiveWatch watch;
    private final EventPublisher publisher;
    private final OperatingSystemMXBean system =
            ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("minute-report").daemon().factory());
    private long cpuNanos = system.getProcessCpuTime();

    /** @param warmUps of every exchange, in the order of the lines */
    MinuteReport(MarketLoop loop, HistoryWriter writer, Map<String, WarmUp> warmUps, LiveWatch watch,
                 EventPublisher publisher) {
        this.loop = requireNonNull(loop, "loop");
        this.writer = requireNonNull(writer, "writer");
        this.warmUps = requireNonNull(warmUps, "warmUps");
        this.watch = requireNonNull(watch, "watch");
        this.publisher = requireNonNull(publisher, "publisher");
    }

    void start() {
        timer.scheduleAtFixedRate(this::report, 1, 1, TimeUnit.MINUTES);
    }

    private void report() {
        try {
            lines().forEach(log::info);
        } catch (Throwable e) {
            log.warn("Could not report the past minute", e); // Thrown on, it would end the reports.
        }
    }

    /** For one caller, because it starts the counts again. */
    List<String> lines() {
        List<String> lines = new ArrayList<>();
        warmUps.forEach((exchange, warmUp) -> lines.add(line(exchange, warmUp)));
        lines.add(processLine());
        return lines;
    }

    private String line(String exchange, WarmUp warmUp) {
        MarketLoop.Counts counts = loop.takeCounts(exchange);
        return "exchange=" + exchange
                + " pairs=" + counts.pairs()
                + " trades=" + counts.trades()
                + " tradesPerSecondPeak=" + counts.tradesPerSecondPeak()
                + " delayMs=" + counts.delayMs()
                + " late=" + counts.late()
                + " gaps=" + counts.gaps()
                + " lost=" + counts.lost()
                + " queueMax=" + counts.queueMax()
                + " ready=" + warmUp.ready();
    }

    private String processLine() {
        LiveWatch.Counts detection = watch.takeCounts();
        long cpuBefore = cpuNanos;
        cpuNanos = system.getProcessCpuTime();
        long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        return "cpuMs=" + (cpuNanos - cpuBefore) / 1_000_000
                + " heapMb=" + (heap >> 20)
                + " blockBytes=" + writer.takeBytes()
                + " blocksWaiting=" + writer.waiting()
                + " detections=" + detection.detections()
                + " eventsOpen=" + watch.openEvents()
                + " eventsWaiting=" + publisher.waiting()
                + " secondMsMax=" + detection.secondMsMax();
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
