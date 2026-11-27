package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AsyncBookingFormIT {
    private static final String FORM = """
            <form id="services" x-data='form({"csrf":"fixture","center":"1"})'>
              <input type="hidden" name="form" value="days">
              <input type="hidden" name="ServiceCenterId" value="1">
              <input type="hidden" name="ServiceId" value="4">
              <input type="hidden" name="fixture" value="1">
              <button disabled>Dates</button>
            </form><output></output>
            <script>
              const form = document.querySelector('form');
              form.onsubmit = async event => {
                event.preventDefault();
                const response = await fetch('/queue', {method: 'POST', body: new FormData(form)});
                document.querySelector('output').textContent = await response.text();
              };
              addEventListener('load', async () => {
                const response = await fetch('/initialize');
                if (await response.text() === 'ready') {
                  document.cookie = 'fixture_ready=yes; Path=/';
                  form.querySelector('button').disabled = false;
                }
              });
            </script>
            """;

    @Test
    void clientPostsWhileLocalApplicationIsStillInitializing(@TempDir Path profile) throws Exception {
        var posts = new CopyOnWriteArrayList<Integer>();
        var finishInit = new CountDownLatch(1);
        var handlers = Executors.newCachedThreadPool();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(handlers);
        server.createContext("/initialize", exchange -> {
            try (exchange) {
                if (finishInit.await(15, TimeUnit.SECONDS)) respond(exchange, 200, "text/plain", "ready");
                else respond(exchange, 504, "text/plain", "fixture timeout");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/queue", exchange -> {
            try (exchange) {
                if ("GET".equals(exchange.getRequestMethod())) {
                    respond(exchange, 200, "text/html", FORM);
                } else if ("POST".equals(exchange.getRequestMethod())) {
                    boolean ready = "fixture_ready=yes".equals(exchange.getRequestHeaders().getFirst("Cookie"));
                    int status = ready ? 200 : 409;
                    posts.add(status);
                    respond(exchange, status, "application/json", ready ? "{\"days\":[]}" : "{}");
                }
            }
        });
        server.start();
        try (var session = new ChromiumSession(profile)) {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/queue";
            var client = new PlaywrightAppointmentSiteClient(session, url);
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            assertEquals(List.of(409), posts);
            var page = session.page();
            assertTrue(page.locator("button").isDisabled());
            finishInit.countDown();
            // Positive control: same page and endpoint, through the fixture's now-enabled action.
            page.locator("button").click();
            page.waitForFunction("() => document.querySelector('output').textContent === '{\"days\":[]}'");
            assertEquals(List.of(409, 200), posts);
        } finally {
            finishInit.countDown();
            server.stop(0);
            handlers.shutdownNow();
        }
    }

    private static void respond(HttpExchange exchange, int status, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", type + "; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
