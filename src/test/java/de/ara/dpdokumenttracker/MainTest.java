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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;
import com.sun.net.httpserver.HttpServer;

class MainTest {
    @ParameterizedTest
    @CsvSource({"ACCESS_FORBIDDEN,forbiddenAlert,forbiddenBackoffUntil,2",
            "RATE_LIMITED,rateLimitAlert,rateLimitBackoffUntil,1",
            "NETWORK_ERROR,technicalFailureAlert,,3"})
    void unconfirmedAlertIsAttemptedOnceAndRearmedAfterRecovery(AppointmentStatus status,
            String alertField, String backoffField, int threshold) throws Exception {
        var alert = Main.class.getDeclaredField(alertField);
        alert.setAccessible(true);
        var counter = Main.class.getDeclaredField("consecutiveTechnicalFailureCount");
        counter.setAccessible(true);
        var until = backoffField == null ? null : Main.class.getDeclaredField(backoffField);
        if (until != null) until.setAccessible(true);
        AppointmentSiteClient healthy = () -> new AvailabilityResult(AppointmentStatus.FULLY_BOOKED, List.of());
        AppointmentSiteClient incident = () -> new AvailabilityResult(status, List.of());
        try (var telegram = mockStatic(TelegramNotifier.class)) {
            try {
                Main.safeCheckOnce(healthy);
                telegram.clearInvocations();
                telegram.when(() -> TelegramNotifier.sendMessage(anyString()))
                        .thenThrow(new IllegalStateException("fixture transport failure")).thenReturn(true);
                for (int i = 0; i < threshold; i++) Main.safeCheckOnce(incident);
                assertEquals("UNCONFIRMED", alert.get(null).toString());
                assertEquals(backoffField == null ? threshold : 0, counter.getInt(null));
                if (until != null) until.set(null, Instant.EPOCH); // Simulate expiry of the site's backoff.
                Main.safeCheckOnce(incident);
                telegram.verify(() -> TelegramNotifier.sendMessage(anyString()), times(1));
                if (until != null) until.set(null, Instant.EPOCH);
                Main.safeCheckOnce(healthy);
                for (int i = 0; i < threshold; i++) Main.safeCheckOnce(incident);
                assertEquals("SENT", alert.get(null).toString());
                telegram.verify(() -> TelegramNotifier.sendMessage(anyString()), times(2));
            } finally {
                if (until != null) until.set(null, Instant.EPOCH);
                Main.safeCheckOnce(healthy);
            }
        }
    }
    @Test
    void diagnosticDelayAcceptsWholeNonNegativeSeconds() {
        assertEquals(0, Main.diagnosticKeepOpenSeconds("0"));
        assertEquals(30, Main.diagnosticKeepOpenSeconds("30"));
        assertThrows(IllegalArgumentException.class, () -> Main.diagnosticKeepOpenSeconds("-1"));
        assertThrows(IllegalArgumentException.class, () -> Main.diagnosticKeepOpenSeconds("1.5"));
    }

    @Test
    void ordinaryMainIgnoresDiagnosticDelay(@TempDir Path dir) throws Exception {
        var firstRequest = new java.util.concurrent.CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(403, -1);
                firstRequest.countDown();
            }
        });
        server.start();
        try {
            ProcessBuilder builder = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                    "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                    "-Ddp.site.url=http://127.0.0.1:" + server.getAddress().getPort() + "/",
                    "-Ddp.diagnostic.keepOpenSeconds=unused", Main.class.getName());
            builder.environment().remove("TELEGRAM_BOT_TOKEN");
            builder.environment().remove("TELEGRAM_CHAT_ID");
            Process process = builder.directory(dir.toFile()).redirectErrorStream(true)
                    .redirectOutput(dir.resolve("console.txt").toFile()).start();
            try {
                assertTrue(firstRequest.await(15, TimeUnit.SECONDS));
                assertTrue(process.isAlive());
                assertFalse(Files.exists(dir.resolve("browser-profile")));
            } finally {
                process.destroy();
                if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
            }
        } finally {
            server.stop(0);
        }
    }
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
    void validatesDaysStrategyBeforeOpeningBrowser() {
        Properties properties = new Properties();
        properties.setProperty("dp.site.client", "playwright");
        assertEquals(DaysStrategy.FETCH, SiteClientConfig.load(properties).daysStrategy());
        properties.setProperty("dp.browser.daysStrategy", "ui");
        assertEquals(DaysStrategy.UI, SiteClientConfig.load(properties).daysStrategy());
        properties.setProperty("dp.browser.daysStrategy", "unknown");
        var failure = assertThrows(IllegalArgumentException.class, () -> SiteClientConfig.load(properties));
        assertTrue(failure.getMessage().contains("dp.browser.daysStrategy"));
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
                    "-Ddp.diagnostic.keepOpenSeconds=" + (mode.equals("playwright") ? "1" : "unused"),
                    "-Ddp.site.url=http://127.0.0.1:" + server.getAddress().getPort() + "/queue",
                    "-Ddp.browser.readinessTimeoutMs=500",
                    "-Ddp.browser.channel=" + System.getProperty("dp.browser.channel", "chromium"),
                    "-Ddp.browser.sandbox=" + System.getProperty("dp.browser.sandbox", "false"),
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
                assertEquals(mode.equals("playwright"), console.contains("keeping browser open for 1 s"));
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
