package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

class PlaywrightAppointmentSiteClientIT {
    private static final String BUSY = "<p>Наразі всі місця зайняті.</p>";
    private static final String FORM = """
            <form id="services" x-data="form({&quot;csrf&quot;:&quot;csrf-fixture&quot;,
                &quot;center&quot;:&quot;27&quot;})"></form>
            """;

    private final AtomicInteger posts = new AtomicInteger();
    private final AtomicInteger gets = new AtomicInteger();
    private final AtomicReference<String> posted = new AtomicReference<>();
    private volatile String cookie;
    private volatile String fetchSite;
    private volatile String contentType;
    private volatile String html = FORM;
    private volatile String json = "{\"days\":[]}";
    private volatile int getStatus = 200;
    private volatile int postStatus = 200;
    private volatile String postContentType = "application/json";
    private volatile boolean cfProxy;
    private volatile boolean cfChallenge;

    private HttpServer server;
    private ChromiumSession session;
    private PlaywrightAppointmentSiteClient client;
    private String url;

    @BeforeEach
    void start(@TempDir Path profile) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/queue", this::serve);
        server.start();
        session = new ChromiumSession(profile);
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/queue";
        client = new PlaywrightAppointmentSiteClient(session, url);
    }

    @AfterEach
    void stop() {
        try {
            if (session != null) session.close();
        } finally {
            if (server != null) server.stop(0);
        }
    }

    private void serve(HttpExchange exchange) throws IOException {
        try (exchange) {
            if ("GET".equals(exchange.getRequestMethod())) {
                gets.incrementAndGet();
                exchange.getResponseHeaders().add("Set-Cookie", "booking=local; HttpOnly; Path=/");
                respond(exchange, getStatus, "text/html", html);
            } else if ("POST".equals(exchange.getRequestMethod())) {
                posts.incrementAndGet();
                posted.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                cookie = exchange.getRequestHeaders().getFirst("Cookie");
                fetchSite = exchange.getRequestHeaders().getFirst("Sec-Fetch-Site");
                contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                if (postStatus == 302) exchange.getResponseHeaders().add("Location", "/queue");
                if (cfProxy) {
                    exchange.getResponseHeaders().add("Server", "cloudflare");
                    exchange.getResponseHeaders().add("CF-Ray", "private-ray-fixture");
                }
                if (cfChallenge) exchange.getResponseHeaders().add("CF-Mitigated", "challenge");
                if (postStatus != 0) respond(exchange, postStatus, postContentType, json);
            }
        }
    }

    private void respond(HttpExchange exchange, int status, String type, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Test
    void reusesPageAcrossBusyAndAvailableChecks() {
        var page = session.page();
        html = BUSY;
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        assertEquals(0, posts.get());

        html = FORM;
        json = """
                {"days":[{"date":"2028-02-29","isAllowed":true},
                         {"date":"2028-03-01","isAllowed":false},
                         {"date":"2028-03-02","isAllowed":true}]}
                """;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.AVAILABLE, result.getStatus());
        assertEquals(List.of("2028-02-29", "2028-03-02"), result.getAvailableDates());
        assertSame(page, session.page());
        assertEquals(2, gets.get());
        assertEquals(1, posts.get());
        assertEquals("same-origin", fetchSite);
        assertEquals("booking=local", cookie);
        assertTrue(contentType.startsWith("multipart/form-data; boundary="));
        for (String field : List.of("form\"\r\n\r\ndays", "ServiceCenterId\"\r\n\r\n27",
                "ServiceId\"\r\n\r\n4", "csrf-fixture\"\r\n\r\n1")) {
            assertTrue(posted.get().contains("name=\"" + field + "\r\n"));
        }
    }

    @Test
    void emptyDaysConfirmsFullyBooked() {
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        assertEquals(1, posts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"date\":\"2028-02-29\",\"isAllowed\":false}",
            "{\"date\":\"2028-02-29\",\"isAllowed\":null}",
            "{\"date\":\"2028-02-29\",\"isAllowed\":\"true\"}",
            "{\"date\":\"2028-02-29\"}"
    })
    void dayWithoutBooleanPermissionIsFullyBooked(String day) {
        json = "{\"days\":[" + day + "]}";
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.FULLY_BOOKED, result.getStatus());
        assertTrue(result.getAvailableDates().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"403, ACCESS_FORBIDDEN", "429, RATE_LIMITED", "500, SERVER_ERROR", "404, ERROR"})
    void mapsHttpErrorsOnNavigationAndPost(int status, AppointmentStatus expected) {
        getStatus = status;
        assertEquals(expected, client.checkAvailability().getStatus());
        assertEquals(0, posts.get());
        getStatus = 200;
        postStatus = status;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(expected, result.getStatus());
        assertTrue(result.getPageHtml().contains("csrf-fixture"));
        assertEquals(1, posts.get());
        assertEquals(2, gets.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"<p>Unknown</p>", "<form id='services'></form>"})
    void unrecognizedOrIncompletePage(String body) {
        html = body;
        assertEquals(AppointmentStatus.PAGE_CHANGED, client.checkAvailability().getStatus());
        assertEquals(0, posts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{bad", "{}", "{\"days\":null}", "{\"days\":{}}", "{\"days\":[{}]}",
            "{\"days\":[{\"date\":\"2026-02-30\",\"isAllowed\":true}]}",
            "{\"days\":[{\"date\":\"2026-2-03\",\"isAllowed\":true}]}",
            "{\"days\":[{\"date\":\"2026-01-02\"},null]}"})
    void rejectsInvalidDaysResponse(String invalid) {
        json = invalid;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.ERROR, result.getStatus());
        assertTrue(result.getAvailableDates().isEmpty());
        assertTrue(result.getPageHtml().contains("csrf-fixture"));
    }

    @Test
    void retainsCurrentHtmlOnPostNetworkFailure() {
        postStatus = 0;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.NETWORK_ERROR, result.getStatus());
        assertTrue(result.getPageHtml().contains("csrf-fixture"));
    }

    @ParameterizedTest
    @CsvSource({
            "text/html, HTML, true, true, present",
            "text/html, HTML, false, false, not-seen",
            "application/problem+json, JSON, true, false, unchecked"
    })
    void diagnosesForbiddenPostWithoutExposingResponse(String mime, String type, boolean proxy,
            boolean challenge, String markup) {
        postStatus = 403;
        postContentType = mime + "; fixture=private-parameter";
        cfProxy = proxy;
        cfChallenge = challenge;
        json = type.equals("JSON") ? "{\"error\":\"private-body-fixture\"}" : "<p>private-body-fixture</p>";
        if (challenge) json += "<script src='/cdn-cgi/challenge-platform/fixture'></script>";
        client = new PlaywrightAppointmentSiteClient(session, url + "/private-segment?token=private-query");
        var output = new ByteArrayOutputStream();
        var handler = new StreamHandler(output, new SimpleFormatter());
        var logger = TrackerLogger.getLogger();
        logger.addHandler(handler);
        try {
            assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
        } finally {
            logger.removeHandler(handler);
            handler.close();
        }
        String log = output.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("days POST | HTTP 403 | ACCESS_FORBIDDEN | url=http://127.0.0.1:"
                + server.getAddress().getPort() + "/[redacted] | contentType=" + mime + " | responseType=" + type
                + " | fieldsPresent=true | cfRayPresent=" + proxy + " | cfServer=" + proxy
                + " | cfChallengeHeader=" + challenge + " | cfChallengeMarkup=" + markup));
        for (String secret : List.of("private-", "csrf-fixture", "booking=local")) {
            assertFalse(log.contains(secret));
        }
        assertEquals(1, gets.get());
        assertEquals(1, posts.get());
    }

    @Test
    void closedSessionIsAnInfrastructureError() {
        session.close();
        assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
        assertEquals(0, gets.get());
    }

    @Test
    void failedNavigationDoesNotReturnHtmlFromPreviousCheck() {
        html = BUSY;
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        server.stop(0);
        server = null;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.NETWORK_ERROR, result.getStatus());
        assertNull(result.getPageHtml());
    }

    @Test
    void navigationWithoutHttpResponseIsAnError() {
        var noResponse = new PlaywrightAppointmentSiteClient(session, "about:blank");
        assertEquals(AppointmentStatus.ERROR, noResponse.checkAvailability().getStatus());
    }

    @Test
    void waitsForDelayedBookingForm() {
        html = "<template id='fixture'>" + FORM + "</template><script>"
                + "setTimeout(() => document.body.append(fixture.content.cloneNode(true)), 3200)</script>";
        json = "{\"days\":[{\"date\":\"2028-03-01\",\"isAllowed\":true}]}";
        assertEquals(AppointmentStatus.AVAILABLE, client.checkAvailability().getStatus());
        assertEquals(1, posts.get());
    }

    @Test
    void preservesUnknownHtmlAfterConfiguredWait() {
        html = "<main>Unrecognized fixture</main>";
        client = new PlaywrightAppointmentSiteClient(session, url, 400);
        long start = System.nanoTime();
        AvailabilityResult result = client.checkAvailability();
        assertTrue(System.nanoTime() - start >= 400_000_000L);
        assertEquals(AppointmentStatus.PAGE_CHANGED, result.getStatus());
        assertTrue(result.getPageHtml().contains("Unrecognized fixture"));
    }

    @Test
    void unfinishedPageIsATechnicalTimeout() {
        html = "<main aria-busy='true'>Loading fixture</main>";
        client = new PlaywrightAppointmentSiteClient(session, url, 400);
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.NETWORK_ERROR, result.getStatus());
        assertTrue(result.getPageHtml().contains("Loading fixture"));
    }

    @Test
    void reportsIntermediateAccessCheckWithoutPosting() {
        html = "<title>Just a moment...</title><form id='challenge-form'><div id='challenge-running'></div></form>";
        client = new PlaywrightAppointmentSiteClient(session, url, 500);
        long start = System.nanoTime();
        AvailabilityResult result = client.checkAvailability();
        assertTrue(System.nanoTime() - start >= 500_000_000L);
        assertEquals(AppointmentStatus.ERROR, result.getStatus());
        assertTrue(result.getPageHtml().contains("challenge-form"));
        assertEquals(0, posts.get());
    }

    @Test
    void bookingPageWithGenericChallengeHintsPostsAndLogsOnlySafeFields() {
        html = "<title>Just a moment...</title><p>Just a moment...</p>"
                + "<script type='text/plain' src='/cdn-cgi/challenge-platform/fixture'></script>" + FORM;
        json = "{\"days\":[{\"date\":\"2028-03-01\",\"isAllowed\":true}]}";
        client = new PlaywrightAppointmentSiteClient(session,
                url + "/private-path-fixture?phone=phone-fixture#fragment-fixture");
        var output = new ByteArrayOutputStream();
        var handler = new StreamHandler(output, new SimpleFormatter());
        var logger = TrackerLogger.getLogger();
        logger.addHandler(handler);
        try {
            assertEquals(AppointmentStatus.AVAILABLE, client.checkAvailability().getStatus());
            assertEquals(1, posts.get());
        } finally {
            logger.removeHandler(handler);
            handler.close();
        }
        String log = output.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("state=booking-form | markers=challenge-platform-script,just-a-moment-title"));
        assertTrue(log.contains("url=http://127.0.0.1:" + server.getAddress().getPort() + "/[redacted]"));
        assertTrue(log.contains("#services=true | csrfPresent=true | centerPresent=true"));
        for (String secret : List.of("private-path-fixture", "phone-fixture", "fragment-fixture", "csrf-fixture", "booking=local")) {
            assertFalse(log.contains(secret));
        }
    }

    @Test
    void waitsForAccessCheckToGiveWayToBookingPage() {
        html = "<title>Just a moment...</title><form id='challenge-form'></form>"
                + "<template id='fixture'>" + FORM + "</template><script>"
                + "setTimeout(() => document.querySelector('#challenge-form').replaceWith("
                + "document.querySelector('#fixture').content.cloneNode(true)), 250)</script>";
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        assertEquals(1, gets.get());
        assertEquals(1, posts.get());
    }

    @Test
    void rejectsPostRedirectWithoutFollowingIt() {
        postStatus = 302;
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.ERROR, result.getStatus());
        assertTrue(result.getPageHtml().contains("id=\"services\""));
        assertEquals(1, posts.get());
        assertEquals(1, gets.get());
    }

    @Test
    void sessionUnavailableBetweenChecks() {
        html = BUSY;
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        session.page().context().close();
        AvailabilityResult result = client.checkAvailability();
        assertEquals(AppointmentStatus.ERROR, result.getStatus());
        assertNull(result.getPageHtml());
        assertEquals(1, gets.get());
    }
}
