package de.ara.dpdokumenttracker;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.concurrent.TimeUnit;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;

/** Owns the browser for a single diagnostic call or the lifetime of one monitoring worker. */
final class ManagedPlaywrightClient implements AppointmentSiteClient, AutoCloseable {
    private static final Logger LOG = TrackerLogger.getLogger();
    private static final Duration RETRY_DELAY = Duration.ofMinutes(2);
    private final Thread owner = Thread.currentThread();
    private final String url;
    private final Supplier<ChromiumSession> open;
    private final Supplier<Instant> now;
    private final DaysStrategy daysStrategy;
    private ChromiumSession session;
    private PlaywrightAppointmentSiteClient client;
    private Instant nextLaunch = Instant.MIN;
    private boolean closed;
    private boolean startedBefore;

    ManagedPlaywrightClient(String url, Supplier<ChromiumSession> open) {
        this(url, open, Instant::now);
    }

    ManagedPlaywrightClient(String url, Supplier<ChromiumSession> open, Supplier<Instant> now) {
        this(url, open, now, DaysStrategy.from(System.getProperties()));
    }

    ManagedPlaywrightClient(String url, Supplier<ChromiumSession> open, Supplier<Instant> now, DaysStrategy daysStrategy) {
        this.url = url;
        this.open = open;
        this.now = now;
        this.daysStrategy = daysStrategy;
    }

    @Override
    public AvailabilityResult checkAvailability() {
        requireOwner();
        if (closed) return error();
        releaseIfUnavailable();
        if (session == null) {
            if (closed || now.get().isBefore(nextLaunch)) return error();
            nextLaunch = now.get().plus(RETRY_DELAY);
            try {
                session = open.get();
                client = new PlaywrightAppointmentSiteClient(session, url, daysStrategy);
                if (!startedBefore) nextLaunch = Instant.MIN;
                startedBefore = true;
                LOG.info("Browser session ready");
            } catch (RuntimeException failure) {
                if (failure instanceof ChromiumSession.StartupCleanupFailure) {
                    closed = true;
                    LOG.severe("Browser startup cleanup failed; automatic profile reuse disabled");
                    return error();
                }
                nextLaunch = now.get().plus(RETRY_DELAY);
                Throwable cause = failure.getCause() == null ? failure : failure.getCause();
                LOG.warning("Browser initialization failed (" + cause.getClass().getSimpleName()
                        + "); verify browser installation, profile access and configuration. Next attempt after " + nextLaunch);
                releaseSession();
                return error();
            }
        }
        AvailabilityResult result = client.checkAvailability();
        if (result.getStatus() == AppointmentStatus.ERROR) releaseIfUnavailable();
        return result;
    }

    private void releaseIfUnavailable() {
        if (session == null) return;
        try {
            session.page();
        } catch (IllegalStateException unavailable) {
            LOG.warning("Browser unavailable: " + unavailable.getMessage());
            releaseSession();
        }
    }

    void keepOpenForInspection(int seconds) {
        requireOwner();
        if (session == null) return;
        try {
            Page page = session.page();
            page.context().setOffline(true);
            LOG.info("DIAGNOSTIC | keeping browser open for " + seconds + " s");
            long start = System.nanoTime();
            long duration = TimeUnit.SECONDS.toNanos(seconds);
            page.waitForCondition(() -> page.isClosed() || System.nanoTime() - start >= duration,
                    new Page.WaitForConditionOptions().setTimeout(0));
        } catch (PlaywrightException | IllegalStateException unavailable) {
            LOG.warning("DIAGNOSTIC | inspection ended: browser unavailable");
        }
    }

    private void releaseSession() {
        if (session == null) return;
        try {
            session.close();
        } catch (RuntimeException failure) {
            closed = true;
            LOG.severe("Browser cleanup failed (" + failure.getClass().getSimpleName()
                    + "); automatic profile reuse disabled");
        } finally {
            session = null;
            client = null;
        }
    }

    @Override
    public void close() {
        requireOwner();
        closed = true;
        releaseSession();
    }

    private void requireOwner() {
        if (Thread.currentThread() != owner) throw new IllegalStateException("Browser worker thread required");
    }

    private static AvailabilityResult error() {
        return new AvailabilityResult(AppointmentStatus.ERROR, List.of());
    }
}
