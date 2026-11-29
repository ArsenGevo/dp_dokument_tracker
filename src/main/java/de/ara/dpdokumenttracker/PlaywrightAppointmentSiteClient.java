package de.ara.dpdokumenttracker;

import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Logger;

import com.microsoft.playwright.JSHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.LoadState;
import com.microsoft.playwright.options.WaitUntilState;

/** Borrows the session. Its owner creates, uses and closes it on the same thread. */
public final class PlaywrightAppointmentSiteClient implements AppointmentSiteClient {
    private static final Logger LOG = TrackerLogger.getLogger();
    private static final int REQUEST_MS = 30_000;
    private static final String READ_STATE = """
            finalRead => {
                const form = document.querySelector('#services');
                const data = (form?.closest('[x-data]') || form?.querySelector('[x-data]'))?.getAttribute('x-data');
                const csrf = data?.match(/"csrf"\\s*:\\s*"([^"]+)"/)?.[1];
                const center = data?.match(/"center"\\s*:\\s*"([^"]+)"/)?.[1];
                const hasCsrf = !!csrf?.trim(), hasCenter = !!center?.trim();
                const markers = [];
                const challengeForm = !!document.querySelector('form#challenge-form');
                const running = !!document.querySelector('#challenge-running');
                const script = !!document.querySelector('script[src*="/cdn-cgi/challenge-platform/"]');
                const title = /^just a moment[.…]*$/i.test(document.title.trim());
                if (challengeForm) markers.push('challenge-form');
                if (running) markers.push('challenge-running');
                if (script) markers.push('challenge-platform-script');
                if (title) markers.push('just-a-moment-title');
                const challenge = (challengeForm || running) && (title || script || (challengeForm && running));
                let state;
                if (challenge) state = 'access-check';
                else if (document.readyState !== 'loading' &&
                        document.body?.innerText.includes('Наразі всі місця зайняті.')) state = 'busy';
                else if (document.readyState !== 'loading' && hasCsrf && hasCenter) state = 'booking-form';
                else if (document.readyState !== 'complete' || document.querySelector(
                        'body[aria-busy="true"], main[aria-busy="true"], #services[aria-busy="true"]')) state = 'loading';
                else state = 'unknown';

                if (!finalRead && state !== 'busy' && state !== 'booking-form') return false;
                // Paths may contain personal data. Only expose known public routes.
                const path = ['/', '/queue', '/solutions/e-queue'].includes(location.pathname)
                        ? location.pathname : '/[redacted]';
                return {state, markers: markers.join(',') || 'none', url: location.origin + path,
                        services: !!form, hasCsrf, hasCenter, csrf, center};
            }
            """;

    private static final String FETCH_DAYS = """
            async ({url, csrf, center, timeout}) => {
                const body = new FormData();
                body.append('form', 'days');
                body.append('ServiceCenterId', center);
                body.append('ServiceId', '4');
                body.append(csrf, '1');
                const fieldsPresent = ['form', 'ServiceCenterId', 'ServiceId', csrf].every(key => body.has(key));
                try {
                    const response = await fetch(url, {
                        method: 'POST', body, mode: 'same-origin', credentials: 'same-origin',
                        redirect: 'manual', signal: AbortSignal.timeout(timeout),
                        headers: {Accept: 'application/json, text/plain, */*'}
                    });
                    if (response.type === 'opaqueredirect') return {redirect: true};
                    const endpoint = new URL(response.url);
                    const path = ['/', '/queue', '/solutions/e-queue'].includes(endpoint.pathname)
                            ? endpoint.pathname : '/[redacted]';
                    const mime = (response.headers.get('content-type') || '').split(';')[0].trim().toLowerCase();
                    const json = mime === 'application/json' || mime.endsWith('+json');
                    const html = mime === 'text/html' || mime === 'application/xhtml+xml';
                    const publicTypes = ['text/html', 'application/xhtml+xml', 'application/json',
                            'application/problem+json', 'text/plain', 'application/octet-stream'];
                    const info = {status: response.status, url: endpoint.origin + path, fieldsPresent,
                            contentType: publicTypes.includes(mime) ? mime : (mime ? 'other' : 'missing'),
                            responseType: json ? 'JSON' : html ? 'HTML' : 'other',
                            cfRayPresent: response.headers.has('cf-ray'),
                            cfServer: response.headers.get('server')?.toLowerCase() === 'cloudflare',
                            cfChallengeHeader: response.headers.get('cf-mitigated')?.toLowerCase() === 'challenge',
                            cfChallengeMarkup: 'unchecked'};
                    if (response.status === 403 && html && response.body) {
                        // Inspect only a bounded prefix as text. Never render or export the error document.
                        const reader = response.body.getReader();
                        try {
                            const prefix = new Uint8Array(16384);
                            let size = 0;
                            while (size < prefix.length) {
                                const {value, done} = await reader.read();
                                if (done) break;
                                const chunk = value.subarray(0, prefix.length - size);
                                prefix.set(chunk, size);
                                size += chunk.length;
                            }
                            const sample = new TextDecoder().decode(prefix.subarray(0, size));
                            info.cfChallengeMarkup = sample.includes('/cdn-cgi/challenge-platform/')
                                    || sample.includes('window._cf_chl_opt') ? 'present' : 'not-seen';
                        } catch {
                            info.cfChallengeMarkup = 'unavailable';
                        } finally {
                            reader.cancel().catch(() => {});
                        }
                    }
                    if (response.status !== 200) return info;
                    const text = await response.text();
                    try {
                        return {...info, payload: JSON.parse(text)};
                    } catch (e) {
                        return info;
                    }
                } catch (e) {
                    return {networkError: e.name === 'TimeoutError' ? 'timeout' : 'fetch failed'};
                }
            }
            """;

    private final ChromiumSession session;
    private final String url;
    private final int readinessMs;
    private final DaysStrategy daysStrategy;

    public PlaywrightAppointmentSiteClient(ChromiumSession session, String url) {
        this(session, url, DaysStrategy.from(System.getProperties()));
    }

    PlaywrightAppointmentSiteClient(ChromiumSession session, String url, DaysStrategy daysStrategy) {
        this(session, url, Integer.parseInt(System.getProperty("dp.browser.readinessTimeoutMs", "10000")), daysStrategy);
    }

    PlaywrightAppointmentSiteClient(ChromiumSession session, String url, int readinessMs) {
        this(session, url, readinessMs, DaysStrategy.from(System.getProperties()));
    }

    PlaywrightAppointmentSiteClient(ChromiumSession session, String url, int readinessMs, DaysStrategy daysStrategy) {
        if (readinessMs <= 0) throw new IllegalArgumentException("Readiness timeout must be positive");
        this.session = session;
        this.url = url;
        this.readinessMs = readinessMs;
        this.daysStrategy = daysStrategy;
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
            Map<?, ?> form;
            try {
                JSHandle state = page.waitForFunction(READ_STATE, false,
                        new Page.WaitForFunctionOptions().setTimeout(readinessMs));
                try {
                    form = (Map<?, ?>) state.jsonValue();
                } finally {
                    state.dispose();
                }
            } catch (TimeoutError missingState) {
                form = (Map<?, ?>) page.evaluate(READ_STATE, true);
            }
            html = page.content();
            String state = (String) form.get("state");
            LOG.info("page readiness | state=" + state + " | markers=" + form.get("markers")
                    + " | url=" + form.get("url") + " | #services=" + form.get("services")
                    + " | csrfPresent=" + form.get("hasCsrf") + " | centerPresent=" + form.get("hasCenter"));
            switch (state) {
                case "access-check": return result(AppointmentStatus.ERROR, html);
                case "loading": return result(AppointmentStatus.NETWORK_ERROR, html);
                case "unknown": return result(AppointmentStatus.PAGE_CHANGED, html);
                case "busy": return result(AppointmentStatus.FULLY_BOOKED, html);
                case "booking-form": break;
                default: throw new IllegalStateException("Unknown page readiness state");
            }

            phase = "days POST";
            LOG.info("page readiness | booking form ready");
            LOG.info("days POST | started");
            if (daysStrategy == DaysStrategy.UI) return selectService(page, html);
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
            AvailabilityResult outcome = status == 200 ? DaysResponseParser.parse(reply.get("payload"), html) : httpError(status, html);
            LOG.info("days POST | HTTP " + status + " | " + outcome.getStatus()
                    + " | url=" + reply.get("url") + " | contentType=" + reply.get("contentType")
                    + " | responseType=" + reply.get("responseType") + " | fieldsPresent=" + reply.get("fieldsPresent")
                    + " | cfRayPresent=" + reply.get("cfRayPresent") + " | cfServer=" + reply.get("cfServer")
                    + " | cfChallengeHeader=" + reply.get("cfChallengeHeader")
                    + " | cfChallengeMarkup=" + reply.get("cfChallengeMarkup"));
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

    private AvailabilityResult selectService(Page page, String html) {
        Locator service = page.locator("select#service");
        boolean alreadySelected = "4".equals(service.inputValue(new Locator.InputValueOptions().setTimeout(readinessMs)));
        LOG.info("days POST | ui | service already selected=" + alreadySelected);
        // Completion can arrive while selectOption is still dispatching the change event.
        Set<Request> finished = new HashSet<>();
        Consumer<Request> onFinished = finished::add;
        page.onRequestFinished(onFinished);
        try {
            String endpoint = url.split("[?#]", 2)[0];
            Request post = page.waitForRequest(request -> {
                if (!"POST".equals(request.method()) || !endpoint.equals(request.url().split("[?#]", 2)[0])
                        || request.frame() != page.mainFrame()) return false;
                String body = request.postData();
                return body != null && body.contains("name=\"form\"\r\n\r\ndays\r\n")
                        && body.contains("name=\"ServiceId\"\r\n\r\n4\r\n");
            }, new Page.WaitForRequestOptions().setTimeout(readinessMs),
                    () -> service.selectOption("4", new Locator.SelectOptionOptions().setTimeout(readinessMs)));
            page.waitForCondition(() -> finished.contains(post) || post.failure() != null
                            || (post.existingResponse() != null && post.existingResponse().status() != 200),
                    new Page.WaitForConditionOptions().setTimeout(REQUEST_MS));
            Response response = post.existingResponse();
            if (response != null && response.status() != 200) return httpError(response.status(), html);
            if (post.failure() != null || response == null) return result(AppointmentStatus.NETWORK_ERROR, html);
            AvailabilityResult outcome = DaysResponseParser.parseJson(response.text(), html);
            LOG.info("days POST | ui | HTTP 200 | " + outcome.getStatus());
            return outcome;
        } finally {
            page.offRequestFinished(onFinished);
        }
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
