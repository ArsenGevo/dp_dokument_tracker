package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.mockito.Mockito.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.sun.net.httpserver.HttpServer;

class MainTest {
    @Test
    void selectsClientAtInitialization() {
        Properties properties = new Properties();
        SiteClientConfig.load(properties).withClient(client -> assertInstanceOf(HttpAppointmentSiteClient.class, client));
        properties.setProperty("dp.site.client", "playwright");
        SiteClientConfig.load(properties).withClient(client -> assertInstanceOf(ManagedPlaywrightClient.class, client));
        properties.setProperty("dp.site.client", "unknown");
        assertThrows(IllegalArgumentException.class, () -> SiteClientConfig.load(properties));
    }

    @Test
    void throttlesLaunchFailures() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
        try (var client = new ManagedPlaywrightClient("http://127.0.0.1/", () -> {
            attempts.incrementAndGet();
            now.updateAndGet(t -> t.plusSeconds(7));
            throw new IllegalStateException("fixture launch failure");
        }, now::get)) {
            for (int attempt = 1; attempt <= 3; attempt++) {
                assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
                assertEquals(attempt, attempts.get());
                now.updateAndGet(t -> t.plusSeconds(119));
                assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
                assertEquals(attempt, attempts.get());
                now.updateAndGet(t -> t.plusSeconds(1));
            }
        }
    }

    @Test
    void failedCleanupPermanentlyBlocksReopening() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
        ChromiumSession session = mock(ChromiumSession.class);
        when(session.page()).thenThrow(new IllegalStateException("closed test session"));
        doThrow(new IllegalStateException("fixture cleanup failure")).when(session).close();
        try (var client = new ManagedPlaywrightClient("http://127.0.0.1/", () -> {
            attempts.incrementAndGet();
            return session;
        }, now::get)) {
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            verify(session).close();
            now.set(Instant.EPOCH.plusSeconds(3600));
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            assertEquals(1, attempts.get());
        }
        verify(session, times(1)).close();
    }

    @Test
    void failedStartupCleanupAlsoBlocksFutureLaunches() {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
        try (var client = new ManagedPlaywrightClient("http://127.0.0.1/", () -> {
            attempts.incrementAndGet();
            throw new ChromiumSession.StartupCleanupFailure(new IllegalStateException("fixture"));
        }, now::get)) {
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            now.set(Instant.EPOCH.plusSeconds(3600));
            assertEquals(AppointmentStatus.ERROR, client.checkAvailability().getStatus());
            assertEquals(1, attempts.get());
        }
    }

    @Test
    void unexpectedFailuresShareTechnicalAlertThreshold() {
        AppointmentSiteClient broken = () -> { throw new IllegalStateException("fixture check failure"); };
        AppointmentSiteClient error = () -> new AvailabilityResult(AppointmentStatus.NETWORK_ERROR, List.of());
        AppointmentSiteClient healthy = () -> new AvailabilityResult(AppointmentStatus.FULLY_BOOKED, List.of());
        try (var telegram = mockStatic(TelegramNotifier.class)) {
            Main.safeCheckOnce(healthy);
            telegram.clearInvocations();
            for (int series = 0; series < 2; series++) {
                Main.safeCheckOnce(broken);
                Main.safeCheckOnce(error);
                telegram.verifyNoInteractions();
                Main.safeCheckOnce(broken);
                Main.safeCheckOnce(broken);
                telegram.verify(() -> TelegramNotifier.sendMessage(anyString()), times(1));
                Main.safeCheckOnce(healthy);
                telegram.clearInvocations();
            }
        }
    }

    @Test
    void httpDiagnosticRunsOnceWithoutBrowser(@TempDir Path dir) throws Exception {
        verifyDiagnostic(dir, "http");
    }

    @Test
    void ordinaryChecksUseDefaultHttpAndNotifyOnlyOnChange() throws Exception {
        AtomicInteger gets = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                gets.incrementAndGet();
                byte[] body = "<p>Наразі всі місця зайняті.</p>".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var telegram = mockStatic(TelegramNotifier.class)) {
            Main.safeCheckOnce(() -> new AvailabilityResult(AppointmentStatus.AVAILABLE, List.of("2028-03-01")));
            telegram.clearInvocations();
            Properties config = new Properties();
            config.setProperty("dp.site.url", "http://127.0.0.1:" + server.getAddress().getPort() + "/");
            SiteClientConfig.load(config).withClient(client -> {
                Main.safeCheckOnce(client);
                Main.safeCheckOnce(client);
            });
            assertEquals(2, gets.get());
            telegram.verify(() -> TelegramNotifier.sendMessage(contains("нет опубликованных дат")), times(1));
            telegram.verifyNoMoreInteractions();
        } finally {
            server.stop(0);
        }
    }

    static void verifyDiagnostic(Path dir, String mode) throws Exception {
        AtomicInteger gets = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/queue", exchange -> {
            try (exchange) {
                gets.incrementAndGet();
                byte[] body = "<p>Unknown diagnostic fixture</p>".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String java = ProcessHandle.current().info().command().orElseThrow();
            Path output = dir.resolve("console.txt");
            ProcessBuilder builder = new ProcessBuilder(java, "-cp",
                    System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    "-Ddp.run.once=true", "-Ddp.site.client=" + mode,
                    "-Ddp.site.url=http://127.0.0.1:" + server.getAddress().getPort() + "/queue",
                    "-Ddp.browser.readinessTimeoutMs=500",
                    "-Ddp.browser.channel=" + System.getProperty("dp.browser.channel", "chromium"),
                    "-Ddp.browser.headless=" + Boolean.getBoolean("dp.browser.headless"), Main.class.getName());
            builder.environment().remove("TELEGRAM_BOT_TOKEN");
            builder.environment().remove("TELEGRAM_CHAT_ID");
            Process process = builder.directory(dir.toFile()).redirectErrorStream(true)
                    .redirectOutput(output.toFile()).start();
            try {
                assertTrue(process.waitFor(45, TimeUnit.SECONDS));
                String console = new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
                assertEquals(0, process.exitValue(), console);
                assertTrue(console.contains("DIAGNOSTIC | client=" + mode + " | status=PAGE_CHANGED"), console);
                assertFalse(console.contains("STATUS_CHANGE"));
                assertEquals(1, gets.get());
                assertFalse(Files.exists(dir.resolve("snapshots")));
                assertEquals(mode.equals("playwright"), Files.exists(dir.resolve("browser-profile")));
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        } finally {
            server.stop(0);
        }
    }
}
