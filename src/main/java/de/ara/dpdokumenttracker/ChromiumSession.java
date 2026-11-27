package de.ara.dpdokumenttracker;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.impl.TargetClosedError;

/** Use the session, its page and all derived Playwright objects on the creating thread. */
public final class ChromiumSession implements AutoCloseable {
    private final Thread owner = Thread.currentThread();
    private final Playwright playwright;
    private final BrowserContext context;
    private final Page page;
    private boolean pageCrashed;
    private boolean connectionLost;
    private boolean closed;

    public ChromiumSession() {
        this(Path.of("browser-profile"));
    }

    ChromiumSession(Path profileDirectory) {
        boolean headless = Boolean.getBoolean("dp.browser.headless");
        boolean sandbox = switch (System.getProperty("dp.browser.sandbox", "false").toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("dp.browser.sandbox must be true or false");
        };
        Path profile = profileDirectory.toAbsolutePath().normalize();
        Playwright driver = null;
        try {
            driver = Playwright.create(new Playwright.CreateOptions()
                    .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
            context = driver.chromium().launchPersistentContext(profile,
                    new BrowserType.LaunchPersistentContextOptions()
                            .setHeadless(headless)
                            .setChromiumSandbox(sandbox)
                            .setChannel(System.getProperty("dp.browser.channel")));
            List<Page> pages = context.pages();
            page = pages.isEmpty() ? context.newPage() : pages.get(0);
            page.onCrash(ignored -> pageCrashed = true);
            playwright = driver;
        } catch (RuntimeException failure) {
            if (driver != null) {
                try {
                    driver.close();
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                    throw new StartupCleanupFailure(failure);
                }
            }
            throw new IllegalStateException("Could not start Chromium with profile " + profile
                    + " (headless=" + headless + ", sandbox=" + sandbox + ")", failure);
        }
    }

    static final class StartupCleanupFailure extends IllegalStateException {
        StartupCleanupFailure(RuntimeException cause) {
            super("Chromium startup failed and driver cleanup could not be confirmed", cause);
        }
    }

    public Page page() {
        requireOwner();
        if (connectionLost) throw new IllegalStateException("Chromium target or driver connection lost.");
        if (closed || context.isClosed() || page.isClosed() || pageCrashed || !context.browser().isConnected()) {
            throw new IllegalStateException(pageCrashed ? "Chromium page crashed."
                    : "Chromium session, context or page is closed.");
        }
        return page;
    }

    void observeFailure(RuntimeException failure) {
        requireOwner();
        // The driver can report a lost target before close/disconnect events reach Java.
        if (failure instanceof TargetClosedError || "Playwright connection closed".equals(failure.getMessage())
                || "Failed to read message from driver, pipe closed.".equals(failure.getMessage())) {
            connectionLost = true;
        }
    }

    @Override
    public void close() {
        requireOwner();
        if (closed) {
            return;
        }
        closed = true;
        try (Playwright driver = playwright) {
            if (!context.isClosed()) {
                try {
                    context.close();
                } catch (TargetClosedError alreadyClosed) {
                    // The browser can exit before Playwright delivers the context-close event.
                }
            }
        }
    }

    private void requireOwner() {
        if (Thread.currentThread() != owner) {
            throw new IllegalStateException("Use and close ChromiumSession on its creating thread.");
        }
    }
}
