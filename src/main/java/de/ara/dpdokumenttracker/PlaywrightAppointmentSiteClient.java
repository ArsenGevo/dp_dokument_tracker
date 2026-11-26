package de.ara.dpdokumenttracker;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

import com.microsoft.playwright.JSHandle;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;

/** Borrows the session. Its owner creates, uses and closes it on the same thread. */
public final class PlaywrightAppointmentSiteClient implements AppointmentSiteClient {
    private static final Logger LOG = TrackerLogger.getLogger();
    private static final int REQUEST_MS = 30_000;
    private static final String READ_STATE = """
            () => {
                if (document.querySelector('#challenge-running, #challenge-form, script[src*="/cdn-cgi/challenge-platform/"]')
                        || /^just a moment[.…]*$/i.test(document.title.trim())) return 'access-check';
                if (document.readyState === 'loading') return false;
                if (document.body?.innerText.includes('Наразі всі місця зайняті.')) return 'busy';
                const form = document.querySelector('#services');
                if (!form) return false;
                const data = (form.closest('[x-data]') || form.querySelector('[x-data]'))?.getAttribute('x-data');
                const csrf = data?.match(/"csrf"\\s*:\\s*"([^"]+)"/)?.[1];
                const center = data?.match(/"center"\\s*:\\s*"([^"]+)"/)?.[1];
                return csrf?.trim() && center?.trim() ? {csrf, center} : false;
            }
            """;

    private static final String FETCH_DAYS = """
            async ({url, csrf, center, timeout}) => {
                const body = new FormData();
                body.append('form', 'days');
                body.append('ServiceCenterId', center);
                body.append('ServiceId', '4');
                body.append(csrf, '1');
                try {
                    const response = await fetch(url, {
                        method: 'POST', body, mode: 'same-origin', credentials: 'same-origin',
                        redirect: 'manual', signal: AbortSignal.timeout(timeout),
                        headers: {Accept: 'application/json, text/plain, */*'}
                    });
                    if (response.type === 'opaqueredirect') return {redirect: true};
                    if (response.status !== 200) return {status: response.status};
                    const text = await response.text();
                    try {
                        return {status: 200, payload: JSON.parse(text)};
                    } catch (e) {
                        return {status: 200, invalidJson: true};
                    }
                } catch (e) {
                    return {networkError: e.name === 'TimeoutError' ? 'timeout' : 'fetch failed'};
                }
            }
            """;

    private final ChromiumSession session;
    private final String url;
    private final int readinessMs;

    public PlaywrightAppointmentSiteClient(ChromiumSession session, String url) {
        this(session, url, Integer.parseInt(System.getProperty("dp.browser.readinessTimeoutMs", "10000")));
    }

    PlaywrightAppointmentSiteClient(ChromiumSession session, String url, int readinessMs) {
        if (readinessMs <= 0) throw new IllegalArgumentException("Readiness timeout must be positive");
        this.session = session;
        this.url = url;
        this.readinessMs = readinessMs;
    }

    @Override
    public AvailabilityResult checkAvailability() {
        String html = null;
        String phase = "session";
        try {
            Page page = session.page();
            phase = "navigation";
            LOG.info("navigation | started");
            Response response = page.navigate(url, new Page.NavigateOptions()
                    .setWaitUntil(WaitUntilState.COMMIT).setTimeout(REQUEST_MS));
            // Only take snapshots after this navigation commits, never from the preceding check.
            html = page.content();
            if (response == null) {
                LOG.warning("Navigation returned no HTTP response");
                return result(AppointmentStatus.ERROR, html);
            }
            LOG.info("navigation | HTTP " + response.status());
            if (!response.ok()) {
                try {
                    page.waitForLoadState(LoadState.DOMCONTENTLOADED,
                            new Page.WaitForLoadStateOptions().setTimeout(readinessMs));
                } catch (TimeoutError timeout) {
                    LOG.warning("navigation | HTTP error document still loading");
                }
                return httpError(response.status(), page.content());
            }

            phase = "page readiness";
            LOG.info("page readiness | waiting up to " + readinessMs + " ms");
            JSHandle state;
            try {
                state = page.waitForFunction(READ_STATE, null,
                        new Page.WaitForFunctionOptions().setTimeout(readinessMs));
            } catch (TimeoutError missingState) {
                html = page.content();
                boolean loading = (boolean) page.evaluate("""
                        () => document.readyState !== 'complete'
                            || !!document.querySelector('body[aria-busy="true"], main[aria-busy="true"], #services[aria-busy="true"]')
                        """);
                LOG.warning(loading ? "page readiness | timeout while page still loading"
                        : "page readiness | timeout on completed page: booking markers missing");
                return result(loading ? AppointmentStatus.NETWORK_ERROR : AppointmentStatus.PAGE_CHANGED, html);
            }
            Object data;
            try {
                data = state.jsonValue();
            } finally {
                state.dispose();
            }
            html = page.content();
            if ("access-check".equals(data)) {
                LOG.warning("page readiness | access verification in progress");
                return result(AppointmentStatus.ERROR, html);
            }
            if ("busy".equals(data)) {
                LOG.info("page readiness | fully booked message");
                return result(AppointmentStatus.FULLY_BOOKED, html);
            }

            phase = "days POST";
            LOG.info("page readiness | booking form ready");
            LOG.info("days POST | started");
            Map<?, ?> form = (Map<?, ?>) data;
            Map<?, ?> reply = (Map<?, ?>) page.evaluate(FETCH_DAYS, Map.of(
                    "url", url, "csrf", form.get("csrf"), "center", form.get("center"), "timeout", REQUEST_MS));
            if (reply.containsKey("redirect")) {
                LOG.warning("days POST | redirect received");
                return result(AppointmentStatus.ERROR, html);
            }
            if (reply.containsKey("networkError")) {
                LOG.warning("Days POST failed: " + reply.get("networkError"));
                return result(AppointmentStatus.NETWORK_ERROR, html);
            }
            int status = ((Number) reply.get("status")).intValue();
            AvailabilityResult outcome = status == 200 ? parseDays(reply.get("payload"), html) : httpError(status, html);
            LOG.info("days POST | HTTP " + status + " | " + outcome.getStatus());
            return outcome;
        } catch (TimeoutError e) {
            LOG.warning(phase + " | timeout");
            return result(AppointmentStatus.NETWORK_ERROR, html);
        } catch (PlaywrightException | IllegalStateException e) {
            if (e instanceof PlaywrightException) session.observeFailure(e);
            boolean network = phase.equals("navigation") && String.valueOf(e.getMessage()).contains("net::ERR_");
            LOG.warning(phase + (network ? " | network failure" : " | session or browser operation unavailable"));
            return result(network ? AppointmentStatus.NETWORK_ERROR : AppointmentStatus.ERROR, html);
        }
    }

    private static AvailabilityResult parseDays(Object payload, String html) {
        if (!(payload instanceof Map<?, ?> object) || !(object.get("days") instanceof List<?> days)) {
            LOG.warning("Days POST returned invalid JSON or missing days array");
            return result(AppointmentStatus.ERROR, html);
        }
        List<String> dates = new ArrayList<>();
        for (Object item : days) {
            if (!(item instanceof Map<?, ?> day) || !(day.get("date") instanceof String date)
                    || !date.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                return result(AppointmentStatus.ERROR, html);
            }
            try {
                LocalDate.parse(date);
            } catch (DateTimeParseException e) {
                return result(AppointmentStatus.ERROR, html);
            }
            dates.add(date);
        }
        return new AvailabilityResult(dates.isEmpty() ? AppointmentStatus.FULLY_BOOKED
                : AppointmentStatus.AVAILABLE, dates, html);
    }

    private static AvailabilityResult httpError(int status, String html) {
        LOG.warning("Unexpected HTTP status " + status);
        AppointmentStatus classification = switch (status) {
            case 403 -> AppointmentStatus.ACCESS_FORBIDDEN;
            case 429 -> AppointmentStatus.RATE_LIMITED;
            default -> status >= 500 && status < 600 ? AppointmentStatus.SERVER_ERROR : AppointmentStatus.ERROR;
        };
        return result(classification, html);
    }

    private static AvailabilityResult result(AppointmentStatus status, String html) {
        return new AvailabilityResult(status, List.of(), html);
    }
}
