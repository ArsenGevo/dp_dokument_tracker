package de.ara.dpdokumenttracker;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.SimpleFormatter;
import java.util.logging.StreamHandler;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TelegramNotifierTest {
    private static final String TOKEN = "123:fakeToken";
    private static final String CHAT = "privateChat";
    private final AtomicInteger calls = new AtomicInteger();
    private final ByteArrayOutputStream logs = new ByteArrayOutputStream();
    private final StreamHandler handler = new StreamHandler(logs, new SimpleFormatter());
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private HttpServer server;
    private URI base;
    private volatile int status = 200;
    private volatile String json = "{\"ok\":true}";
    private volatile boolean delayBody;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bot" + TOKEN + "/sendMessage", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                if (delayBody) releaseBody.await(5, TimeUnit.SECONDS);
                exchange.getResponseBody().write(bytes);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        base = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        TrackerLogger.getLogger().addHandler(handler);
    }

    @AfterEach
    void stop() {
        releaseBody.countDown();
        if (server != null) server.stop(0);
        TrackerLogger.getLogger().removeHandler(handler);
        handler.close();
        String log = logs.toString(StandardCharsets.UTF_8);
        for (String secret : new String[]{TOKEN, CHAT, "privateText", "privateResponse"}) {
            assertFalse(log.contains(secret));
        }
    }

    private boolean send(String token, String chat) {
        return TelegramNotifier.sendMessage(base, token, chat, "privateText", Duration.ofSeconds(3));
    }

    private String log() {
        handler.flush();
        return logs.toString(StandardCharsets.UTF_8);
    }

    @Test
    void rejectsMissingCredentialsBeforeRequest() {
        assertFalse(send(null, CHAT));
        assertFalse(send(TOKEN, "  "));
        assertEquals(0, calls.get());
        assertTrue(log().contains("missing TELEGRAM_BOT_TOKEN"));
        assertTrue(log().contains("missing TELEGRAM_CHAT_ID"));
        assertFalse(log().contains("TELEGRAM_SENT"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "200|{\"ok\":true}|true", "401|{\"ok\":false}|false", "429|{\"ok\":true}|false",
            "200|{\"ok\":false,\"description\":\"privateResponse\"}|false", "200|{bad|false",
            "200|{\"ok\":\"true\"}|false", "200|{\"result\":{}}|false", "200|{\"ok\":true} garbage|false"
    })
    void requiresSuccessfulHttpAndApiConfirmation(int code, String reply, boolean success) {
        status = code;
        json = reply;
        assertEquals(success, send(TOKEN, CHAT));
        assertEquals(1, calls.get());
        assertEquals(success, log().contains("TELEGRAM_SENT"));
        assertEquals(!success, log().contains("TELEGRAM_SEND_ERROR"));
    }

    @Test
    void connectionFailureIsUnconfirmed() {
        server.stop(0);
        server = null;
        assertFalse(send(TOKEN, CHAT));
        assertTrue(log().contains("TELEGRAM_SEND_ERROR"));
        assertFalse(log().contains("TELEGRAM_SENT"));
    }

    @Test
    void timeoutAfterHeadersDoesNotResend() {
        delayBody = true;
        assertFalse(TelegramNotifier.sendMessage(base, TOKEN, CHAT, "privateText", Duration.ofSeconds(1)));
        assertEquals(1, calls.get());
        assertTrue(log().contains("TELEGRAM_SEND_ERROR"));
        assertFalse(log().contains("TELEGRAM_SENT"));
    }
}
