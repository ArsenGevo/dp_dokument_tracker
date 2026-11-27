package de.ara.dpdokumenttracker;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.Strictness;

public class TelegramNotifier {
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Logger LOGGER = TrackerLogger.getLogger();

    public static boolean sendMessage(String text) {
        return sendMessage(URI.create("https://api.telegram.org/"), System.getenv("TELEGRAM_BOT_TOKEN"),
                System.getenv("TELEGRAM_CHAT_ID"), text, TIMEOUT);
    }

    static boolean sendMessage(URI base, String token, String chatId, String text, Duration timeout) {
        if (token == null || token.isBlank()) return failed("missing TELEGRAM_BOT_TOKEN");
        if (chatId == null || chatId.isBlank()) return failed("missing TELEGRAM_CHAT_ID");
        try {
            String body = "chat_id=" + URLEncoder.encode(chatId, StandardCharsets.UTF_8)
                    + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder(base.resolve("/bot" + URLEncoder.encode(token, StandardCharsets.UTF_8)
                            .replace("%3A", ":") + "/sendMessage"))
                    .timeout(timeout)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            var pending = HTTP_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            HttpResponse<String> response;
            try {
                // Bound the wait for the response body as well as its headers.
                response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                pending.cancel(true);
                Thread.currentThread().interrupt();
                return failed("interrupted; delivery unconfirmed");
            } catch (TimeoutException expired) {
                pending.cancel(true);
                return failed("timeout; delivery unconfirmed");
            } catch (ExecutionException failure) {
                return failed(failure.getCause().getClass().getSimpleName() + "; delivery unconfirmed");
            }
            int status = response.statusCode();
            if (status < 200 || status >= 300) return failed("HTTP " + status);
            JsonElement payload = JSON.fromJson(response.body(), JsonElement.class);
            JsonElement ok = payload != null && payload.isJsonObject() ? payload.getAsJsonObject().get("ok") : null;
            if (ok == null || !ok.isJsonPrimitive() || !ok.getAsJsonPrimitive().isBoolean() || !ok.getAsBoolean()) {
                return failed("HTTP " + status + "; Bot API did not confirm delivery");
            }
            LOGGER.info("TELEGRAM_SENT | HTTP " + status);
            return true;
        } catch (RuntimeException failure) {
            // Exception messages can contain the token-bearing URL or response content.
            return failed(failure.getClass().getSimpleName() + "; delivery unconfirmed");
        }
    }

    private static boolean failed(String reason) {
        LOGGER.warning("TELEGRAM_SEND_ERROR | " + reason);
        return false;
    }
}
