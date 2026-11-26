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
    private boolean closed;

    public ChromiumSession() {
        this(Path.of("browser-profile"));
    }

    ChromiumSession(Path profileDirectory) {
        boolean headless = Boolean.getBoolean("dp.browser.headless");
        Path profile = profileDirectory.toAbsolutePath().normalize();
        Playwright driver = null;
        try {
            driver = Playwright.create(new Playwright.CreateOptions()
                    .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
            context = driver.chromium().launchPersistentContext(profile,
                    new BrowserType.LaunchPersistentContextOptions()
                            .setHeadless(headless)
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
                }
            }
            throw new IllegalStateException("Could not start Chromium with profile " + profile
                    + " (headless=" + headless + ")", failure);
        }
    }

    public Page page() {
        requireOwner();
        if (closed || context.isClosed() || page.isClosed() || pageCrashed) {
            throw new IllegalStateException(pageCrashed ? "Chromium page crashed."
                    : "Chromium session, context or page is closed.");
        }
        return page;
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
