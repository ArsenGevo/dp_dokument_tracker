package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TrackerMonitorIT {
    @Test
    void inspectionKeepsSamePageAndPumpsEventsWithoutNetwork(@TempDir Path profile) throws Exception {
        AtomicInteger gets = new AtomicInteger();
        AtomicInteger posts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/queue", exchange -> {
            try (exchange) {
                boolean post = exchange.getRequestMethod().equals("POST");
                String content;
                if (post) {
                    posts.incrementAndGet();
                    content = "{\"days\":[]}";
                } else {
                    gets.incrementAndGet();
                    content = """
                            <form id="services" x-data='form({"csrf":"fixture","center":"1"})'></form>
                            <script>
                            addEventListener('offline', () => setTimeout(async () => {
                                try { await fetch('/queue', {method: 'POST'}); }
                                catch { console.log('inspection-offline'); }
                            }, 50));
                            </script>
                            """;
                }
                var body = content.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", post ? "application/json" : "text/html");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/queue";
        AtomicReference<ChromiumSession> session = new AtomicReference<>();
        try (var client = new ManagedPlaywrightClient(url, () -> {
            session.set(new ChromiumSession(profile));
            return session.get();
        })) {
            assertEquals(AppointmentStatus.FULLY_BOOKED, client.checkAvailability().getStatus());
            var page = session.get().page();
            AtomicInteger events = new AtomicInteger();
            page.onConsoleMessage(message -> {
                if ("inspection-offline".equals(message.text())) events.incrementAndGet();
            });
            long start = System.nanoTime();
            client.keepOpenForInspection(2);
            assertTrue(System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(2));
            assertEquals(1, events.get());
            assertEquals(url, page.url());
            assertSame(page, session.get().page());
            assertEquals(1, gets.get());
            assertEquals(1, posts.get());
        } finally {
            server.stop(0);
        }
        assertThrows(IllegalStateException.class, () -> session.get().page());
    }

    @Test
    void distinguishesSiteResultsFromSessionLossDuringPost(@TempDir Path profile) throws Exception {
        AtomicInteger status = new AtomicInteger(403);
        AtomicReference<String> body = new AtomicReference<>("<p>Fixture</p>");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] bytes = body.get().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html;charset=utf-8");
                exchange.sendResponseHeaders(status.get(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<ChromiumSession> current = new AtomicReference<>();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        try (var client = new ManagedPlaywrightClient(url, () -> {
            launches.incrementAndGet();
            current.set(new ChromiumSession(profile));
            return current.get();
        })) {
            assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
            status.set(429);
            assertEquals(AppointmentStatus.RATE_LIMITED, client.checkAvailability().getStatus());
            status.set(404);
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            status.set(200);
            assertEquals(AppointmentStatus.PAGE_CHANGED, client.checkAvailability().getStatus());
            var page = current.get().page();
            var context = page.context();
            context.newPage(); // Closing the checked page alone must not close this context.
            body.set("<form id='services' x-data='form({\"csrf\":\"test\",\"center\":\"1\"})'></form>");
            page.route("**/*", route -> {
                if ("POST".equals(route.request().method())) page.close();
                else route.resume();
            });
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            assertTrue(context.isClosed(), "Lost session must be released before returning the failed check");
            assertEquals(1, launches.get());
            status.set(403);
            assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
            assertEquals(2, launches.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stopWaitsForActiveNavigationAndOwnerCleanup(@TempDir Path profile) throws Exception {
        CountDownLatch navigating = new CountDownLatch(1);
        CountDownLatch reply = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/queue", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                navigating.countDown();
                if (!reply.await(15, TimeUnit.SECONDS)) return;
                byte[] body = "<p>Forbidden</p>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(403, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/queue";
        try (TrackerMonitor monitor = new TrackerMonitor()) {
            FutureTask<Void> task = new FutureTask<>(() -> {
                try (var client = new ManagedPlaywrightClient(url, () -> new ChromiumSession(profile))) {
                    monitor.repeat(() -> assertEquals(AppointmentStatus.ACCESS_FORBIDDEN,
                            client.checkAvailability().getStatus()));
                }
                return null;
            });
            monitor.start(task);
            assertTrue(navigating.await(30, TimeUnit.SECONDS));
            CountDownLatch stopping = new CountDownLatch(1);
            var stopped = CompletableFuture.runAsync(() -> {
                stopping.countDown();
                monitor.close(); // Same entry point as the JVM shutdown hook.
            });
            try {
                assertTrue(stopping.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> stopped.get(250, TimeUnit.MILLISECONDS));
            } finally {
                reply.countDown();
            }
            stopped.get(15, TimeUnit.SECONDS);
            task.get(1, TimeUnit.SECONDS);
            assertEquals(1, requests.get());
            try (var reopened = new ChromiumSession(profile)) {
                assertNotNull(reopened.page());
            }
        } finally {
            reply.countDown();
            server.stop(0);
        }
    }
    @Test
    void browserDiagnosticRunsOnce(@TempDir Path dir) throws Exception {
        MainTest.verifyDiagnostic(dir, "playwright");
    }

    @Test
    void workerReusesRecoversAndClosesItsOwnSession(@TempDir Path profile) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] bytes = "<p>Forbidden</p>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(403, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        AtomicInteger launches = new AtomicInteger();
        AtomicReference<ChromiumSession> current = new AtomicReference<>();
        CountDownLatch checksFinished = new CountDownLatch(1);
        try (TrackerMonitor monitor = new TrackerMonitor()) {
            FutureTask<Void> task = new FutureTask<>(() -> {
                try (var client = new ManagedPlaywrightClient(url, () -> {
                    launches.incrementAndGet();
                    ChromiumSession session = new ChromiumSession(profile);
                    current.set(session);
                    return session;
                })) {
                    monitor.repeat(() -> {
                        assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
                        var firstPage = current.get().page();
                        assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
                        assertSame(firstPage, current.get().page());
                        assertEquals(1, launches.get());
                        firstPage.context().close();
                        assertEquals(AppointmentStatus.ACCESS_FORBIDDEN, client.checkAvailability().getStatus());
                        assertEquals(2, launches.get());
                        assertNotSame(firstPage, current.get().page());
                        checksFinished.countDown();
                    });
                } finally {
                    checksFinished.countDown();
                }
                // Still on the owner thread after cleanup.
                assertThrows(IllegalStateException.class, () -> current.get().page());
                return null;
            });
            monitor.start(task);
            assertTrue(checksFinished.await(45, TimeUnit.SECONDS));
            monitor.close();
            task.get(5, TimeUnit.SECONDS);
            try (var reopened = new ChromiumSession(profile)) {
                assertNotNull(reopened.page());
            }
        } finally {
            server.stop(0);
        }
    }
}
