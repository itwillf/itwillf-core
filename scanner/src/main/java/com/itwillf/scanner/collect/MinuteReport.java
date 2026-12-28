package com.itwillf.scanner.collect;

import static java.util.Objects.requireNonNull;

import com.itwillf.scanner.detect.EventPublisher;
import com.itwillf.scanner.detect.LiveWatch;
import com.itwillf.scanner.detect.WarmUp;
import com.sun.management.OperatingSystemMXBean;
import java.lang.management.ManagementFactory;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Logs one line a minute that says how collecting and detection go. {@link MarketLoop.Counts} and
 * {@link LiveWatch.Counts} explain most of it.
 */
final class MinuteReport implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MinuteReport.class);

    private final MarketLoop loop;
    private final HistoryWriter writer;
    private final WarmUp warmUp;
    private final LiveWatch watch;
    private final EventPublisher publisher;
    private final OperatingSystemMXBean system =
            ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("minute-report").daemon().factory());
    private long cpuNanos = system.getProcessCpuTime();

    MinuteReport(MarketLoop loop, HistoryWriter writer, WarmUp warmUp, LiveWatch watch, EventPublisher publisher) {
        this.loop = requireNonNull(loop, "loop");
        this.writer = requireNonNull(writer, "writer");
        this.warmUp = requireNonNull(warmUp, "warmUp");
        this.watch = requireNonNull(watch, "watch");
        this.publisher = requireNonNull(publisher, "publisher");
    }

    void start() {
        timer.scheduleAtFixedRate(this::report, 1, 1, TimeUnit.MINUTES);
    }

    private void report() {
        try {
            log.info(line());
        } catch (Throwable e) {
            log.warn("Could not report the past minute", e); // Thrown on, it would end the reports.
        }
    }

    /** For one caller, because it starts the counts again. */
    String line() {
        MarketLoop.Counts counts = loop.takeCounts();
        LiveWatch.Counts detection = watch.takeCounts();
        long cpuBefore = cpuNanos;
        cpuNanos = system.getProcessCpuTime();
        long heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        return "pairs=" + counts.pairs()
                + " trades=" + counts.trades()
                + " tradesPerSecondPeak=" + counts.tradesPerSecondPeak()
                + " delayMs=" + counts.delayMs()
                + " late=" + counts.late()
                + " gaps=" + counts.gaps()
                + " lost=" + counts.lost()
                + " queueMax=" + counts.queueMax()
                + " cpuMs=" + (cpuNanos - cpuBefore) / 1_000_000
                + " heapMb=" + (heap >> 20)
                + " blockBytes=" + writer.takeBytes()
                + " blocksWaiting=" + writer.waiting()
                + " ready=" + warmUp.ready()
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
