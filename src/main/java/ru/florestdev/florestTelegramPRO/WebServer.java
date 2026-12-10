package ru.florestdev.florestTelegramPRO;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;

public class WebServer {

    private static final int MAX_BODY_BYTES = 1_048_576;
    private static final String SECRET_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final FlorestTelegramPRO tg;
    private final String secretToken;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private ExecutorService executor;
    public HttpServer server = null;

    public WebServer(FlorestTelegramPRO tg) {
        this.tg = tg;
        String configured = tg.getConfig().getString("webhook-secret", "");
        this.secretToken = (configured != null && !configured.isBlank())
                ? configured.trim()
                : generateSecretToken();
    }

    private static String generateSecretToken() {
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) {
            sb.append(SECRET_ALPHABET.charAt(SECURE_RANDOM.nextInt(SECRET_ALPHABET.length())));
        }
        return sb.toString();
    }

    public List<String> getNewMessages(String body) {
        List<String> messages = new ArrayList<>();
        try {
            JsonObject upd = JsonParser.parseString(body).getAsJsonObject();
            if (!upd.has("update_id")) return messages;

            if (upd.has("message")) {
                JsonObject msg = upd.getAsJsonObject("message");
                if (msg.has("photo")) {
                    tg.telegramReceiver.handlePhoto(msg);
                } else {
                    tg.telegramReceiver.handleMessage(msg, messages);
                }
            } else if (upd.has("edited_message")) {
                tg.telegramReceiver.handleEdited(upd.getAsJsonObject("edited_message"), messages);
            } else if (upd.has("message_reaction")) {
                tg.telegramReceiver.handleReaction(upd.getAsJsonObject("message_reaction"), messages);
            } else if (upd.has("callback_query")) {
                tg.telegramReceiver.handleButton(upd.getAsJsonObject("callback_query"), messages);
            }
        } catch (Exception e) {
            tg.getLogger().warning("Ошибка парсинга JSON вебхука: " + e.getMessage());
        }
        return messages;
    }

    public void registerWebhookAsync() {
        Sched.runAsync(tg, () -> {
            try {
                String token = tg.getConfig().getString("telegram_bot_token", "");
                String webhookUrl = tg.getConfig().getString("webhook-url", "");
                String allowedUpdates = "[\"message\",\"edited_message\",\"message_reaction\",\"callback_query\"]";

                String body = "url=" + URLEncoder.encode(webhookUrl, StandardCharsets.UTF_8)
                        + "&secret_token=" + URLEncoder.encode(secretToken, StandardCharsets.UTF_8)
                        + "&allowed_updates=" + URLEncoder.encode(allowedUpdates, StandardCharsets.UTF_8);

                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.telegram.org/bot" + token + "/setWebhook"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200) {
                    tg.getLogger().info("Вебхук Telegram зарегистрирован с secret_token");
                } else {
                    tg.getLogger().warning("Ошибка регистрации вебхука! Код: " + response.statusCode());
                }
            } catch (Exception e) {
                tg.getLogger().log(Level.SEVERE, "Ошибка при регистрации вебхука", e);
            }
        });
    }

    public void startWebServer() {
        String address = tg.getConfig().getString("webhook-ip", "0.0.0.0");
        int port = tg.getConfig().getInt("webhook-port", 8080);

        try {
            server = HttpServer.create(new InetSocketAddress(address, port), 0);

            server.createContext("/webhook", exchange -> {
                try {
                    if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                        sendText(exchange, 405, "Method Not Allowed");
                        return;
                    }

                    String headerSecret = exchange.getRequestHeaders().getFirst("X-Telegram-Bot-Api-Secret-Token");
                    if (headerSecret == null || !MessageDigest.isEqual(
                            headerSecret.getBytes(StandardCharsets.UTF_8),
                            secretToken.getBytes(StandardCharsets.UTF_8))) {
                        sendText(exchange, 403, "Forbidden");
                        return;
                    }

                    String contentLength = exchange.getRequestHeaders().getFirst("Content-Length");
                    if (contentLength != null) {
                        try {
                            if (Long.parseLong(contentLength.trim()) > MAX_BODY_BYTES) {
                                sendText(exchange, 413, "Payload Too Large");
                                return;
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }

                    String jsonString = readBoundedBody(exchange.getRequestBody(), MAX_BODY_BYTES);
                    if (jsonString == null) {
                        sendText(exchange, 413, "Payload Too Large");
                        return;
                    }

                    sendText(exchange, 200, "OK");

                    if (!jsonString.isEmpty()) {
                        List<String> messages = getNewMessages(jsonString);
                        tg.telegramReceiver.processMessages(messages);
                    }
                } catch (Exception e) {
                    tg.getLogger().warning("Ошибка обработки webhook запроса: " + e.getMessage());
                } finally {
                    exchange.close();
                }
            });

            executor = Executors.newFixedThreadPool(2);
            server.setExecutor(executor);
            server.start();

            tg.getLogger().info("Webhook сервер запущен на " + address + ":" + port);
            registerWebhookAsync();
        } catch (IOException e) {
            tg.getLogger().log(Level.SEVERE, "Не удалось запустить webhook сервер", e);
        }
    }

    private static String readBoundedBody(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buf)) != -1) {
            total += read;
            if (total > maxBytes) {
                return null;
            }
            out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void sendText(com.sun.net.httpserver.HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    public void stopWebServer() {
        if (server != null) {
            server.stop(0);
            server = null;
            tg.getLogger().info("Webhook сервер остановлен");
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        httpClient.close();
    }
}
