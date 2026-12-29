package com.itwillf.scanner.detect;

import static java.util.Objects.requireNonNull;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code GET /feed?since=N}: an answer that does not end. First what changed after revision N, or
 * everything, then a line for each change and at least one every 10 s. The web machines ask, so the
 * scanner need not know them, and each gets what it missed whenever it connects.
 */
public final class PageFeedServlet extends HttpServlet {

    public static final String PATH = "/feed";

    private static final Logger log = LoggerFactory.getLogger(PageFeedServlet.class);

    /** Each holds a thread. There are two web machines, so more than this is a mistake. */
    private static final int MAX_CONNECTIONS = 20;

    private final transient PageFeed feed;
    private final transient Duration patience;
    private final transient Semaphore free = new Semaphore(MAX_CONNECTIONS);

    public PageFeedServlet(PageFeed feed) {
        this(feed, Duration.ofSeconds(10));
    }

    PageFeedServlet(PageFeed feed, Duration patience) {
        this.feed = requireNonNull(feed, "feed");
        this.patience = requireNonNull(patience, "patience");
    }

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        long since;
        try {
            String asked = request.getParameter("since");
            since = asked == null ? -1 : Long.parseLong(asked);
        } catch (NumberFormatException e) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        if (!feed.isReady() || !free.tryAcquire()) {
            response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        }
        log.info("A web machine follows from revision {}", since);
        try {
            response.setContentType("application/x-ndjson");
            response.flushBuffer(); // the web machine then knows it is connected, before the first line
            var out = response.getOutputStream();
            PageFeed.Position position = feed.from(since);
            for (PageFeed.Next next; (next = feed.next(position, patience)) != null; position = next.position()) {
                out.write(next.line().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.info("A web machine is gone: {}", e.getClass().getSimpleName());
        } finally {
            free.release();
        }
    }
}
