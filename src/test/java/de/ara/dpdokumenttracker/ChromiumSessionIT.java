package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.FutureTask;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.microsoft.playwright.Page;
import com.sun.net.httpserver.HttpServer;

class ChromiumSessionIT {
    @Test
    void sandboxSwitchMatchesConfiguration(@TempDir Path profile) {
        try (var session = new ChromiumSession(profile)) {
            Page page = session.page();
            page.navigate("chrome://version/");
            String commandLine = page.locator("#command_line").innerText();
            assertEquals(!Boolean.getBoolean("dp.browser.sandbox"),
                    List.of(commandLine.split("\\s+")).contains("--no-sandbox"));
        }
    }

    @Test
    void readsLocalDomAndHandlesBrowserClosure(@TempDir Path temp) {
        Path profile = temp.resolve("browser-profile");
        try (ChromiumSession session = new ChromiumSession(profile)) {
            Page first = session.page();
            first.setContent("<main><h1>Local Chromium check</h1></main>");
            Page next = session.page();
            assertSame(first, next);
            assertEquals("Local Chromium check", next.locator("main h1").textContent());

            first.context().close();
            assertThrows(IllegalStateException.class, session::page);
        }
        try (ChromiumSession reopened = new ChromiumSession(profile)) {
            reopened.page().setContent("<p>Reopened</p>");
            assertEquals("Reopened", reopened.page().locator("p").textContent());
        }
    }

    @Test
    void rejectsForeignThreadWithoutClosingSession(@TempDir Path profile) throws Exception {
        try (ChromiumSession session = new ChromiumSession(profile)) {
            FutureTask<Void> foreignCalls = new FutureTask<>(() -> {
                assertThrows(IllegalStateException.class, session::page);
                assertThrows(IllegalStateException.class, session::close);
                return null;
            });
            new Thread(foreignCalls).start();
            foreignCalls.get();
            session.page().setContent("<p>Still open</p>");
            session.close();
            assertThrows(IllegalStateException.class, session::page);
        }
    }

    @Test
    void releasesProfileAfterBrowserCrash(@TempDir Path profile) {
        try (ChromiumSession session = new ChromiumSession(profile)) {
            Page page = session.page();
            var cdp = page.context().browser().newBrowserCDPSession();
            var processes = cdp.send("SystemInfo.getProcessInfo").getAsJsonArray("processInfo");
            long browserPid = processes.asList().stream()
                    .map(entry -> entry.getAsJsonObject())
                    .filter(entry -> "browser".equals(entry.get("type").getAsString()))
                    .findFirst().orElseThrow().get("id").getAsLong();
            // Only terminate the browser reported by this session and owned by this test JVM.
            ProcessHandle browser = ProcessHandle.current().descendants()
                    .filter(child -> child.pid() == browserPid)
                    .findFirst().orElseThrow();
            page.waitForClose(new Page.WaitForCloseOptions().setTimeout(10000),
                    () -> assertTrue(browser.destroyForcibly()));
            assertThrows(IllegalStateException.class, session::page);
        }
        try (ChromiumSession reopened = new ChromiumSession(profile)) {
            reopened.page().setContent("<p>Recovered</p>");
            assertEquals("Recovered", reopened.page().locator("p").textContent());
        }
    }

    @Test
    void sendsPersistentCookieAfterRestart(@TempDir Path profile) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/set", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Set-Cookie", "sessionCheck=saved; Max-Age=3600; Path=/");
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext("/read", exchange -> {
            try (exchange) {
                String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                byte[] body = (cookie == null ? "empty" : cookie).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            try (ChromiumSession first = new ChromiumSession(profile)) {
                assertTrue(first.page().navigate(origin + "/set").ok());
            }
            try (ChromiumSession second = new ChromiumSession(profile)) {
                Page page = second.page();
                page.navigate(origin + "/read");
                assertEquals("sessionCheck=saved", page.locator("body").innerText());
            }
        } finally {
            server.stop(0);
        }
    }
}
