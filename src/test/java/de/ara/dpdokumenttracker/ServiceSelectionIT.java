package de.ara.dpdokumenttracker;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Objects;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ServiceSelectionIT {
    @TempDir Path profile;
    private final CopyOnWriteArrayList<String> posts = new CopyOnWriteArrayList<>();
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile int status = 200;
    private volatile String json = "{\"days\":[]}";
    private volatile boolean stall;
    private volatile String html;
    private HttpServer server;
    private String url;
    private ChromiumSession session;
    private Page page;

    @BeforeEach
    void openForm() throws IOException {
        try (var resource = Objects.requireNonNull(getClass().getResourceAsStream("/state-b.html"))) {
            html = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/queue", exchange -> {
            try (exchange) {
                if ("GET".equals(exchange.getRequestMethod())) {
                    respond(exchange, 200, "text/html", html.getBytes(StandardCharsets.UTF_8));
                } else if ("POST".equals(exchange.getRequestMethod())) {
                    posts.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    if (stall) {
                        try {
                            release.await(45, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return;
                    }
                    respond(exchange, status, "application/json", json.getBytes(StandardCharsets.UTF_8));
                } else {
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/queue";
        session = new ChromiumSession(profile);
        page = session.page();
        page.navigate(url);
        assertEquals("", page.locator("#service").inputValue());
        assertTrue(posts.isEmpty());
    }

    @AfterEach
    void close() {
        release.countDown();
        try {
            if (session != null) session.close();
        } finally {
            if (server != null) server.stop(0);
        }
    }

    @Test
    void emptyCalendar() {
        selectAndCheck("FULLY_BOOKED", "[]");
    }

    @Test
    void selectingAlreadyCurrentServiceStillInvokesHandlerOnce() {
        page.locator("#service").evaluate("select => select.value = '4'");
        assertEquals("4", page.locator("#service").inputValue());
        assertTrue(posts.isEmpty());
        selectAndCheck("FULLY_BOOKED", "[]");
        page.locator("#service").selectOption("");
        assertEquals("IDLE", page.locator("#days").getAttribute("data-status"));
        assertEquals(1, posts.size());
    }

    @Test
    void onlyBooleanTrueAllowsADate() {
        json = """
                {"days":[{"date":"2027-01-01","isAllowed":false},
                         {"date":"2027-01-02","isAllowed":true,"datePart":"02","allowedJobCount":2},
                         {"date":"2027-01-03","isAllowed":"true"},
                         {"date":"2027-01-04"}]}
                """;
        selectAndCheck("AVAILABLE", "[{\"datePart\":\"02\",\"date\":\"2027-01-02\",\"allowedJobCount\":2}]");
    }

    @Test
    void forbiddenDatesAloneAreFullyBooked() {
        json = """
                {"days":[{"date":"2027-01-01","isAllowed":false}]}
                """;
        selectAndCheck("FULLY_BOOKED", "[]");
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 429, 500})
    void httpFailureDoesNotPublishDates(int code) {
        status = code;
        selectAndCheck("HTTP_" + code, "");
    }

    @Test
    void unansweredPostTimesOutOnce() {
        stall = true;
        page.evaluate("document.body.dataset.timeoutMs = '1000'");
        page.waitForRequest(this::isDaysPost, this::selectService);
        checkOutcome("TIMEOUT", "");
    }

    private void selectAndCheck(String outcome, String dates) {
        var response = page.waitForResponse(r -> isDaysPost(r.request()), this::selectService);
        assertEquals(status, response.status());
        checkOutcome(outcome, dates);
    }

    private PlaywrightAppointmentSiteClient uiClient() {
        return new PlaywrightAppointmentSiteClient(session, url, 1500, DaysStrategy.UI);
    }

    @Test
    void clientReusesContextAndPostsOnceEvenWhenPreselected() {
        var client = uiClient();
        var context = page.context();
        assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
        assertEquals(1, posts.size());
        html = html.replace("option value=\"4\"", "option selected value=\"4\"");
        json = """
                {"days":[{"date":"2027-01-01","isAllowed":false},{"date":"2027-01-02","isAllowed":true}]}
                """;
        var available = client.checkAvailability();
        assertEquals(AppointmentStatus.AVAILABLE, available.getStatus());
        assertEquals(List.of("2027-01-02"), available.getAvailableDates());
        assertEquals(2, posts.size());
        assertSame(context, session.page().context());
        assertSame(page, session.page());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "200 | {\"days\":[{\"date\":\"2027-01-01\",\"isAllowed\":false}]} | FULLY_BOOKED",
            "200 | {\"days\":[{\"isAllowed\":true}]} | ERROR",
            "200 | invalid-json | ERROR",
            "403 | {} | ACCESS_FORBIDDEN", "429 | {} | RATE_LIMITED", "500 | {} | SERVER_ERROR"
    })
    void clientClassifiesSingleUiPost(int code, String body, AppointmentStatus expected) {
        status = code;
        json = body;
        var outcome = uiClient().checkAvailability();
        assertEquals(expected, outcome.getStatus());
        assertTrue(outcome.getAvailableDates().isEmpty());
        assertEquals(1, posts.size());
    }

    @Test
    void clientTimesOutWithoutChangeHandler() {
        html = html.replace("service.addEventListener(\"change\", getDays);", "");
        assertEquals(AppointmentStatus.NETWORK_ERROR, uiClient().checkAvailability().getStatus());
        assertTrue(posts.isEmpty());
    }

    @Test
    void clientTimesOutWaitingForResponse() {
        stall = true;
        html = html.replace("|| 10000", "|| 60000");
        assertEquals(AppointmentStatus.NETWORK_ERROR, uiClient().checkAvailability().getStatus());
        assertEquals(1, posts.size());
    }

    @Test
    void failedUiRequestIsNetworkError() {
        page.route("**/queue", route -> {
            if ("POST".equals(route.request().method())) route.abort();
            else route.resume();
        });
        assertEquals(AppointmentStatus.NETWORK_ERROR, uiClient().checkAvailability().getStatus());
        assertTrue(posts.isEmpty());
    }

    private void selectService() {
        page.locator("#service").selectOption("4");
    }

    private boolean isDaysPost(Request request) {
        return url.equals(request.url()) && "POST".equals(request.method())
                && request.postData() != null && request.postData().contains(field("form", "days"));
    }

    private void checkOutcome(String expected, String dates) {
        page.waitForFunction("() => !!document.querySelector('#days').dataset.status");
        var output = page.locator("#days");
        assertEquals(expected, output.getAttribute("data-status"));
        assertEquals(dates, output.textContent());
        assertEquals("4", page.locator("#service").inputValue());
        assertEquals(1, posts.size());
        String body = posts.get(0);
        assertTrue(body.contains(field("form", "days")));
        assertTrue(body.contains(field("ServiceCenterId", "local-center")));
        assertTrue(body.contains(field("ServiceId", "4")));
        assertTrue(body.contains(field("fixture_csrf", "1")));
    }

    private static String field(String name, String value) {
        return "name=\"" + name + "\"\r\n\r\n" + value + "\r\n";
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
