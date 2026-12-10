package ru.florestdev.florestTelegramPRO;

import com.google.gson.*;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Server;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.conversations.Conversation;
import org.bukkit.conversations.ConversationAbandonedEvent;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

public class TelegramReceiver {

    private static final int MAX_PHOTO_BYTES = 5 * 1024 * 1024;

    private final FlorestTelegramPRO plugin;
    private final String botToken;
    private final HttpClient httpClient;
    private int lastUpdateId;
    public Runtime runtime = Runtime.getRuntime();

    private static class PendingCommand {
        final String command;
        final String chatId;
        final String senderName;

        PendingCommand(String command, String chatId, String senderName) {
            this.command = command;
            this.chatId = chatId;
            this.senderName = senderName;
        }
    }

    private final List<PendingCommand> commandQueue = Collections.synchronizedList(new ArrayList<>());

    private static class CachedMessage {
        final String author;
        final String text;

        CachedMessage(String author, String text) {
            this.author = author;
            this.text = text.length() > 100 ? text.substring(0, 100) + "..." : text;
        }
    }

    private final Map<Integer, CachedMessage> messageCache = Collections.synchronizedMap(
            new LinkedHashMap<Integer, CachedMessage>(1001, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, CachedMessage> eldest) {
                    return size() > 1000;
                }
            }
    );

    public TelegramReceiver(FlorestTelegramPRO plugin, String botToken) {
        this.plugin = plugin;
        this.botToken = botToken;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.lastUpdateId = 0;
    }

    public void shutdown() {
        httpClient.close();
    }

    public void SendTelegramFUNCTION(String botToken, String chatId, String message) {
        try {
            StringBuilder body = new StringBuilder(128);
            body.append("chat_id=").append(URLEncoder.encode(chatId, StandardCharsets.UTF_8));
            body.append("&text=").append(URLEncoder.encode(message, StandardCharsets.UTF_8));
            body.append("&parse_mode=HTML");

            if (plugin.getConfig().getBoolean("support_themes")) {
                int theme = plugin.getConfig().getInt("follow_theme");
                if (theme > 0) body.append("&message_thread_id=").append(theme);
            }

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + botToken + "/sendMessage"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();

            httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        try {
                            JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
                            if (json.has("ok") && json.get("ok").getAsBoolean()) {
                                JsonObject result = json.getAsJsonObject("result");
                                int msgId = result.get("message_id").getAsInt();
                                messageCache.put(msgId, new CachedMessage("Бот", message));
                            }
                        } catch (Exception ignored) {
                        }
                    });
        } catch (Exception ignored) {
        }
    }

    public List<String> getNewMessages() {
        List<String> messages = new ArrayList<>();
        try {
            String allowed = URLEncoder.encode("[\"message\",\"edited_message\",\"message_reaction\",\"callback_query\"]", StandardCharsets.UTF_8);
            String url = "https://api.telegram.org/bot" + botToken + "/getUpdates?offset=" + (lastUpdateId + 1) + "&allowed_updates=" + allowed;

            HttpRequest request = HttpRequest.newBuilder().uri(URI.create(url)).GET().build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) return messages;

            JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
            if (!root.has("ok") || !root.get("ok").getAsBoolean()) return messages;

            JsonArray updates = root.getAsJsonArray("result");
            for (JsonElement el : updates) {
                JsonObject upd = el.getAsJsonObject();
                lastUpdateId = upd.get("update_id").getAsInt();

                if (upd.has("message")) {
                    JsonObject msg = upd.getAsJsonObject("message");
                    if (msg.has("photo")) handlePhoto(msg);
                    else handleMessage(msg, messages);
                } else if (upd.has("edited_message")) {
                    handleEdited(upd.getAsJsonObject("edited_message"), messages);
                } else if (upd.has("message_reaction")) {
                    handleReaction(upd.getAsJsonObject("message_reaction"), messages);
                } else if (upd.has("callback_query")) {
                    handleButton(upd.getAsJsonObject("callback_query"), messages);
                }
            }
        } catch (Exception ignored) {
        }
        return messages;
    }

    public void handleButton(JsonObject msg, List<String> out) {
        try {
            String callbackId = msg.get("id").getAsString();
            String data = msg.get("data").getAsString();
            long id = msg.getAsJsonObject("from").get("id").getAsLong();

            String[] instruction = data.split("\\|", 3);
            if (instruction.length < 3) {
                answerCallback(callbackId, "Устаревшая кнопка входа.");
                return;
            }

            UUID uuid;
            try {
                uuid = UUID.fromString(instruction[0]);
            } catch (IllegalArgumentException ex) {
                answerCallback(callbackId, "Некорректная кнопка.");
                return;
            }
            String command = instruction[1];
            String sessionToken = instruction[2];

            TwoFactorDatabase.TwoFactorData data2 = plugin.getTwoFactorDatabase().getByPlayer(uuid, null);
            if (data2 == null || !data2.enabled || data2.telegramId == null) {
                answerCallback(callbackId, "2FA не найдена.");
                return;
            }
            if (!data2.telegramId.equals(String.valueOf(id))) {
                answerCallback(callbackId, "Это не ваш аккаунт.");
                return;
            }

            Player player = plugin.getServer().getPlayer(uuid);
            if (player == null || !player.isOnline()) {
                answerCallback(callbackId, "Игрок не в сети.");
                return;
            }

            if (!plugin.getTwoFactorHandler().consumeLoginSession(uuid, sessionToken)) {
                answerCallback(callbackId, "Сессия входа устарела.");
                return;
            }

            Sched.runAtEntity(plugin, player, () -> {
                if (!player.isOnline()) return;
                if ("its_not_me".equals(command)) {
                    player.kickPlayer(plugin.getConfig().getString("2fa_btn_its_not_me", "Вход отклонён."));
                } else if ("its_me".equals(command)) {
                    plugin.getTwoFactorHandler().unfreezePlayer(player);
                    Sched.runAsync(plugin, () -> {
                        plugin.getTwoFactorDatabase().resetAttempts(uuid, player.getName());
                        plugin.getTwoFactorDatabase().updateCode(uuid, player.getName(), "0", 0L);
                    });
                }
            });

            answerCallback(callbackId, "Готово");
        } catch (Exception e) {
            plugin.getLogger().log(Level.WARNING, "Ошибка обработки callback_query", e);
        }
    }

    private void answerCallback(String callbackId, String text) {
        String body = "callback_query_id=" + URLEncoder.encode(callbackId, StandardCharsets.UTF_8)
                + "&text=" + URLEncoder.encode(text, StandardCharsets.UTF_8);
        plugin.methods.makeApiRequest(botToken, "answerCallbackQuery", body)
                .exceptionally(ex -> null);
    }

    public void handleMessage(JsonObject msg, List<String> out) {
        if (!msg.has("text")) return;

        JsonObject chat = msg.getAsJsonObject("chat");
        String chatId = chat.get("id").getAsString();
        String chatType = chat.has("type") ? chat.get("type").getAsString() : "";

        boolean isPrivate = "private".equals(chatType);
        boolean isOurChat = chatId.equals(getChatID());

        if (!isPrivate && !isOurChat) return;

        int msgId = msg.get("message_id").getAsInt();
        String from = msg.getAsJsonObject("from").get("first_name").getAsString();
        String text = msg.get("text").getAsString();
        String userId = msg.getAsJsonObject("from").get("id").getAsString();

        if (!isPrivate) {
            if (plugin.tgToDiscord != null) {
                plugin.tgToDiscord.sendMessage(from, text);
            }
            messageCache.put(msgId, new CachedMessage(from, text));
        }

        if (!isPrivate && plugin.getConfig().getBoolean("support_themes")) {
            int theme = plugin.getConfig().getInt("follow_theme");
            if (theme > 0 && (!msg.has("message_thread_id")
                    || msg.get("message_thread_id").getAsInt() != theme)) return;
        }

        if (!text.startsWith("/")) {
            if (isPrivate) return;

            String format = plugin.getConfig()
                    .getString("minecraft_telegram_format", "[TG] {telegram_name}: {telegram_message}");
            String finalMessage = format
                    .replace("{telegram_name}", from)
                    .replace("{telegram_message}", text);
            out.add(finalMessage);
            return;
        }

        processInternalCommand(text, from, userId, chatId, isPrivate, out);
    }

    public void handleEdited(JsonObject msg, List<String> out) {
        if (!msg.has("text") || !msg.getAsJsonObject("chat").get("id").getAsString().equals(getChatID())) return;
        String from = msg.getAsJsonObject("from").get("first_name").getAsString();
        String text = msg.get("text").getAsString();
        messageCache.put(msg.get("message_id").getAsInt(), new CachedMessage(from, text));
        String format = plugin.getConfig().getString("minecraft_telegram_edited_message",
                "[TG] {telegram_name} edited message: {telegram_message}");
        out.add(format.replace("{telegram_name}", from).replace("{telegram_message}", text));
    }

    public void handleReaction(JsonObject reactionObj, List<String> out) {
        try {
            if (!reactionObj.getAsJsonObject("chat").get("id").getAsString().equals(getChatID())) return;
            int msgId = reactionObj.get("message_id").getAsInt();
            String reactorName = reactionObj.getAsJsonObject("user").get("first_name").getAsString();
            JsonArray newReactions = reactionObj.getAsJsonArray("new_reaction");
            if (newReactions.isEmpty()) return;
            String emoji = newReactions.get(newReactions.size() - 1).getAsJsonObject().get("emoji").getAsString();
            CachedMessage cached = messageCache.get(msgId);
            String author = (cached != null) ? cached.author : "Unknown";
            String originalText = (cached != null) ? cached.text : "...";
            String format = plugin.getConfig().getString("minecraft_telegram_reaction_received",
                    "[TG] {telegram_name} reacted {reaction} on {author}: {message}");
            out.add(format.replace("{telegram_name}", reactorName)
                    .replace("{reaction}", emoji)
                    .replace("{author}", author)
                    .replace("{message}", originalText));
        } catch (Exception ignored) {
        }
    }

    public void processInternalCommand(String text, String from, String userId, String chatId,
                                       boolean isPrivate, List<String> out) {
        String lower = text.toLowerCase(Locale.ROOT);
        if (lower.equals("/stats") || lower.startsWith("/stats ")) {
            String[] parts = text.split("\\s+", 2);
            String arg = parts.length > 1 ? parts[1] : null;
            sendStats(chatId, userId, isPrivate, arg);
            return;
        }

        if (lower.equals("/players") || lower.startsWith("/players ")) {
            if (!isPrivate && chatId.equals(getChatID())) {
                sendPlayersList(chatId);
            }
        } else if (lower.equals("/tps") || lower.startsWith("/tps ")) {
            if (!isPrivate && chatId.equals(getChatID())) {
                sendTpsInfo(chatId);
            }
        } else {
            handleTelegramCommand(from, userId, text, chatId, isPrivate);
        }
    }

    private void sendStats(String chatId, String userId, boolean isPrivate, String usernameArg) {
        if (!plugin.getConfig().getBoolean("stats_enabled", true)) {
            SendTelegramFUNCTION(botToken, chatId, "/stats отключён в конфиге.");
            return;
        }

        if (usernameArg == null || usernameArg.isBlank()) {
            SendTelegramFUNCTION(botToken, chatId, "Использование: <code>/stats &lt;nickname&gt;</code>");
            return;
        }

        String targetName = usernameArg.trim();
        TwoFactorDatabase.TwoFactorData dbData = plugin.getTwoFactorDatabase().getByUsername(targetName);

        if (dbData == null) {
            String notFound = plugin.getConfig().getString("stats_player_not_found",
                            "Player {player} not found in 2FA database!")
                    .replace("{player}", targetName);
            SendTelegramFUNCTION(botToken, chatId, notFound);
            return;
        }

        if (!dbData.enabled || dbData.telegramId == null) {
            String notLinked = plugin.getConfig().getString("stats_not_linked",
                            "Player {player} has not linked Telegram. Stats unavailable.")
                    .replace("{player}", targetName);
            SendTelegramFUNCTION(botToken, chatId, notLinked);
            return;
        }

        boolean isOwner = dbData.telegramId.equals(userId);
        if (!isPrivate || !isOwner) {
            if (isPrivate) {
                String notLinked = plugin.getConfig().getString("stats_not_linked",
                                "Player {player} has not linked Telegram. Stats unavailable.")
                        .replace("{player}", targetName);
                SendTelegramFUNCTION(botToken, chatId, notLinked);
            }
            return;
        }

        Sched.runGlobal(plugin, () -> {
            Player online = Bukkit.getPlayerExact(dbData.username);
            boolean isOnline = online != null && online.isOnline();
            if (isOnline) {
                Sched.runAtEntity(plugin, online, () -> sendStatsPayload(chatId, dbData.username, online, true));
            } else {
                sendStatsPayload(chatId, dbData.username, null, false);
            }
        });
    }

    private void sendStatsPayload(String chatId, String targetName, Player online, boolean isOnline) {
        String status = isOnline ? "Online" : "Offline";
        String lastIp = "unknown";
        if (plugin.getEssentials() != null) {
            try {
                com.earth2me.essentials.User essUser = plugin.getEssentials().getUserMap().getUser(targetName);
                if (essUser != null) {
                    String ip = essUser.getLastLoginAddress();
                    if (ip != null && !ip.isEmpty()) lastIp = ip;
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Не удалось получить IP из Essentials для " + targetName + ": " + e.getMessage());
            }
        }

        String format = plugin.getConfig().getString("stats_format",
                "<b>Stats for {player}</b>\n{status}\n\n" +
                        "Kills: <b>{kills}</b>\n" +
                        "Deaths: <b>{deaths}</b>\n" +
                        "Money: <b>{money}</b>\n" +
                        "Total playtime: <b>{total_time}</b>\n" +
                        "Last IP: <code>{last_ip}</code>");

        String result = format
                .replace("{player}", escapeHtml(targetName))
                .replace("{status}", escapeHtml(status));
        result = resolveStatsPlaceholders(result, online);
        result = result.replace("{last_ip}", escapeHtml(lastIp));

        plugin.methods.sendTelegramHtmlToUser(botToken, chatId, result);
    }

    private String resolveStatsPlaceholders(String text, Player onlinePlayer) {
        if (plugin.placeholderUtil == null) {
            return text
                    .replace("{kills}", "0")
                    .replace("{deaths}", "0")
                    .replace("{money}", "0")
                    .replace("{session_time}", "0m")
                    .replace("{total_time}", "0m");
        }

        String phKills = plugin.getConfig().getString("stats_placeholder_kills", "%statistic_player_kills%");
        String phDeaths = plugin.getConfig().getString("stats_placeholder_deaths", "%statistic_deaths%");
        String phMoney = plugin.getConfig().getString("stats_placeholder_money", "%vault_eco_balance_formatted%");
        String phSession = plugin.getConfig().getString("stats_placeholder_session", "%playtime_current_formatted%");
        String phTotal = plugin.getConfig().getString("stats_placeholder_total", "%playtime_total_formatted%");

        return text
                .replace("{kills}", escapeHtml(parsePlaceholderSafe(onlinePlayer, phKills)))
                .replace("{deaths}", escapeHtml(parsePlaceholderSafe(onlinePlayer, phDeaths)))
                .replace("{money}", escapeHtml(parsePlaceholderSafe(onlinePlayer, phMoney)))
                .replace("{session_time}", escapeHtml(parsePlaceholderSafe(onlinePlayer, phSession)))
                .replace("{total_time}", escapeHtml(parsePlaceholderSafe(onlinePlayer, phTotal)));
    }

    private String parsePlaceholderSafe(Player onlinePlayer, String placeholder) {
        if (placeholder == null || placeholder.isEmpty()) return "0";
        try {
            if (onlinePlayer != null) {
                return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(onlinePlayer, placeholder);
            }
            return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(
                    (org.bukkit.OfflinePlayer) null, placeholder);
        } catch (Exception e) {
            return placeholder;
        }
    }

    private void sendPlayersList(String chatId) {
        Sched.runGlobal(plugin, () -> {
            Collection<? extends Player> players = plugin.getServer().getOnlinePlayers();
            String msg = players.isEmpty()
                    ? plugin.getConfig().getString("no_players_on_server", "Server has 0 players.")
                    : plugin.getConfig().getString("players_msg_format", "Online: {online}/{max_players}\n{players_nicknames}")
                    .replace("{online}", String.valueOf(players.size()))
                    .replace("{max_players}", String.valueOf(plugin.getServer().getMaxPlayers()))
                    .replace("{players_nicknames}", String.join(", ", players.stream().map(Player::getName).toList()));
            SendTelegramFUNCTION(botToken, chatId, msg);
        });
    }

    private void sendTpsInfo(String chatId) {
        if (plugin.getEssentials() == null) {
            SendTelegramFUNCTION(botToken, chatId, "EssentialsX не найден!");
            return;
        }
        Sched.runGlobal(plugin, () -> {
            double tps = plugin.essentials.getTimer().getAverageTPS();
            long max = runtime.maxMemory() / 1024 / 1024;
            long used = (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024;
            String msg = plugin.getConfig().getString("tps_message", "TPS: {tps}\nRAM: {ram_usage}/{ram_maximum}")
                    .replace("{tps}", String.format(Locale.ROOT, "%.2f", tps))
                    .replace("{ram_usage}", String.valueOf(used))
                    .replace("{ram_maximum}", String.valueOf(max));
            SendTelegramFUNCTION(botToken, chatId, msg);
        });
    }

    public ItemStack createMapItem(BufferedImage image, Player player) {
        if (player == null) return null;
        MapView view = Bukkit.createMap(player.getWorld());
        for (MapRenderer renderer : view.getRenderers()) view.removeRenderer(renderer);
        view.addRenderer(new TelegramPhotoRenderer(image));
        ItemStack mapItem = new ItemStack(Material.FILLED_MAP);
        MapMeta meta = (MapMeta) mapItem.getItemMeta();
        if (meta != null) {
            meta.setMapView(view);
            meta.setDisplayName("§dФото с Telegram");
            mapItem.setItemMeta(meta);
        }
        return mapItem;
    }

    public void handlePhoto(JsonObject msg) {
        if (!msg.has("photo") || !msg.has("chat") || !msg.has("from")) return;
        String chatId = msg.getAsJsonObject("chat").get("id").getAsString();
        String userId = msg.getAsJsonObject("from").get("id").getAsString();

        boolean isOurChat = chatId.equals(getChatID());
        if (!isOurChat && !isAdditionalAdmin(userId)) {
            return;
        }

        String caption = msg.has("caption") ? msg.get("caption").getAsString().trim() : "";
        if (caption.isEmpty()) return;
        String playerName = caption.split("\\s+")[0];

        JsonArray photos = msg.getAsJsonArray("photo");
        if (photos.isEmpty()) return;
        String fileId = photos.get(photos.size() - 1).getAsJsonObject().get("file_id").getAsString();

        CompletableFuture.runAsync(() -> {
            try {
                if (!isAdditionalAdmin(userId) && !(isOurChat && isUserAdmin(botToken, chatId, userId))) {
                    return;
                }

                HttpRequest getFileRequest = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.telegram.org/bot" + botToken + "/getFile?file_id=" + URLEncoder.encode(fileId, StandardCharsets.UTF_8)))
                        .GET().build();
                HttpResponse<String> response = httpClient.send(getFileRequest, HttpResponse.BodyHandlers.ofString());
                JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
                if (!json.has("ok") || !json.get("ok").getAsBoolean()) return;

                String filePath = json.getAsJsonObject("result").get("file_path").getAsString();
                String downloadUrl = "https://api.telegram.org/file/bot" + botToken + "/" + filePath;
                HttpRequest downloadReq = HttpRequest.newBuilder()
                        .uri(URI.create(downloadUrl))
                        .timeout(Duration.ofSeconds(15))
                        .GET().build();
                HttpResponse<byte[]> imgResp = httpClient.send(downloadReq, HttpResponse.BodyHandlers.ofByteArray());
                if (imgResp.statusCode() != 200 || imgResp.body().length > MAX_PHOTO_BYTES) return;

                BufferedImage image;
                try (InputStream in = new ByteArrayInputStream(imgResp.body())) {
                    image = javax.imageio.ImageIO.read(in);
                }
                if (image == null) return;

                Sched.runGlobal(plugin, () -> {
                    Player player = Bukkit.getPlayerExact(playerName);
                    if (player == null || !player.isOnline()) return;
                    Sched.runAtEntity(plugin, player, () -> {
                        if (!player.isOnline()) return;
                        ItemStack map = createMapItem(image, player);
                        if (map == null) return;
                        player.getInventory().addItem(map).values()
                                .forEach(rem -> player.getWorld().dropItemNaturally(player.getLocation(), rem));
                        player.sendMessage("§a[TG] Вам прислали фото!");
                    });
                });
            } catch (Exception e) {
                plugin.getLogger().log(Level.WARNING, "Ошибка обработки фото из Telegram", e);
            }
        });
    }

    private void handleTelegramCommand(String from, String id, String text, String chat, boolean isPrivate) {
        boolean authorized = isAdditionalAdmin(id) || (!isPrivate && chat.equals(getChatID()) && isUserAdmin(botToken, chat, id));
        if (!authorized) {
            SendTelegramFUNCTION(botToken, chat,
                    plugin.getConfig().getString("you_havent_got_permission", "{user}, нет прав.").replace("{user}", from));
            return;
        }

        List<String> invoked = extractNormalizedCommands(text);
        if (invoked.isEmpty()) return;

        Set<String> banned = normalizeCommandSet(getBannedCommands());
        if (banned.contains("all")) {
            SendTelegramFUNCTION(botToken, chat,
                    plugin.getConfig().getString("command_was_banned", "{user}, команда запрещена.").replace("{user}", from));
            return;
        }
        for (String cmd : invoked) {
            if (banned.contains(cmd)) {
                SendTelegramFUNCTION(botToken, chat,
                        plugin.getConfig().getString("command_was_banned", "{user}, команда запрещена.").replace("{user}", from));
                return;
            }
        }

        String clean = text.startsWith("/") ? text.substring(1).trim() : text.trim();
        if (!clean.isEmpty()) {
            commandQueue.add(new PendingCommand(clean, chat, from));
        }
    }

    private boolean isAdditionalAdmin(String userId) {
        if (userId == null || userId.isBlank()) return false;
        for (String adminId : plugin.getConfig().getStringList("additional_admins")) {
            if (adminId != null && !adminId.isBlank() && adminId.trim().equals(userId)) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> normalizeCommandSet(List<String> rawList) {
        Set<String> set = new HashSet<>();
        for (String entry : rawList) {
            if (entry == null) continue;
            String norm = normalizeSingleCommand(entry);
            if (!norm.isEmpty()) {
                set.add(norm);
            }
        }
        return set;
    }

    private static List<String> extractNormalizedCommands(String rawCommand) {
        String trimmed = rawCommand.trim();
        if (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1).trim();
        }
        if (trimmed.isEmpty()) return List.of();

        String[] tokens = trimmed.split("\\s+");
        List<String> commands = new ArrayList<>();
        String root = normalizeSingleCommand(tokens[0]);
        if (!root.isEmpty()) {
            commands.add(root);
        }

        if ("execute".equals(root)) {
            for (int i = 1; i < tokens.length - 1; i++) {
                if ("run".equalsIgnoreCase(tokens[i])) {
                    String nested = normalizeSingleCommand(tokens[i + 1]);
                    if (!nested.isEmpty()) {
                        commands.add(nested);
                    }
                    break;
                }
            }
        }
        return commands;
    }

    private static String normalizeSingleCommand(String token) {
        String s = token.trim().toLowerCase(Locale.ROOT);
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        int space = s.indexOf(' ');
        if (space >= 0) {
            s = s.substring(0, space);
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(colon + 1);
        }
        return s;
    }

    public boolean isUserAdmin(String botToken, String chatId, String userId) {
        try {
            String body = "chat_id=" + URLEncoder.encode(chatId, StandardCharsets.UTF_8)
                    + "&user_id=" + URLEncoder.encode(userId, StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + botToken + "/getChatMember"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            String status = json.getAsJsonObject("result").get("status").getAsString();
            return "administrator".equals(status) || "creator".equals(status);
        } catch (Exception e) {
            return false;
        }
    }

    public void processMessages(List<String> messages_) {
        List<String> messages = (messages_ == null) ? getNewMessages() : messages_;

        if (messages != null && !messages.isEmpty()) {
            Sched.runGlobal(plugin, () -> {
                for (String msg : messages) {
                    Bukkit.broadcastMessage(ChatColor.translateAlternateColorCodes('&', msg));
                }
            });
        }

        synchronized (commandQueue) {
            if (commandQueue.isEmpty()) return;
            List<PendingCommand> toProcess = new ArrayList<>(commandQueue);
            commandQueue.clear();

            for (PendingCommand pending : toProcess) {
                Sched.runGlobal(plugin, () -> {
                    InterceptingSender captor = new InterceptingSender();
                    plugin.getServer().dispatchCommand(captor, pending.command);

                    List<String> captured = captor.getCapturedMessages();
                    String output = captured.isEmpty() ? "---" : String.join("\n", captured);
                    output = output.replaceAll("(?i)§[0-9a-fk-orx]", "");

                    String configMsg = plugin.getConfig().getString("command_sent_message", "{user}, результат:\n{output}");
                    String finalMsg = configMsg
                            .replace("{user}", escapeHtml(pending.senderName))
                            .replace("{output}", escapeHtml(output));

                    SendTelegramFUNCTION(botToken, pending.chatId, finalMsg);
                });
            }
        }
    }

    private static String escapeHtml(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    public List<String> getBannedCommands() {
        return plugin.getConfig().getStringList("banned_commands");
    }

    public String getChatID() {
        return plugin.getConfig().getString("telegram_chat_id");
    }

    private static class InterceptingSender implements ConsoleCommandSender {
        private final List<String> capturedMessages = new ArrayList<>();
        private final ConsoleCommandSender actualConsole = Bukkit.getConsoleSender();

        public List<String> getCapturedMessages() { return capturedMessages; }

        @Override public void sendMessage(@NotNull String message) { capturedMessages.add(message); }
        @Override public void sendMessage(@NotNull String[] messages) { Collections.addAll(capturedMessages, messages); }
        @Override public void sendMessage(@Nullable UUID sender, @NotNull String message) { capturedMessages.add(message); }
        @Override public void sendMessage(@Nullable UUID sender, @NotNull String[] messages) { Collections.addAll(capturedMessages, messages); }

        @Override public boolean isPermissionSet(@NotNull String name) { return actualConsole.isPermissionSet(name); }
        @Override public boolean isPermissionSet(@NotNull Permission perm) { return actualConsole.isPermissionSet(perm); }
        @Override public boolean hasPermission(@NotNull String name) { return actualConsole.hasPermission(name); }
        @Override public boolean hasPermission(@NotNull Permission perm) { return actualConsole.hasPermission(perm); }
        @Override public boolean isOp() { return true; }
        @NotNull @Override public Server getServer() { return Bukkit.getServer(); }
        @NotNull @Override public String getName() { return "TelegramConsole"; }
        @NotNull @Override public Spigot spigot() { return actualConsole.spigot(); }

        @Override public void setOp(boolean value) {}
        @NotNull @Override public PermissionAttachment addAttachment(@NotNull Plugin plugin, @NotNull String name, boolean value) { return actualConsole.addAttachment(plugin, name, value); }
        @NotNull @Override public PermissionAttachment addAttachment(@NotNull Plugin plugin) { return actualConsole.addAttachment(plugin); }
        @Nullable @Override public PermissionAttachment addAttachment(@NotNull Plugin plugin, @NotNull String name, boolean value, int ticks) { return null; }
        @Nullable @Override public PermissionAttachment addAttachment(@NotNull Plugin plugin, int ticks) { return null; }
        @Override public void removeAttachment(@NotNull PermissionAttachment attachment) {}
        @Override public void recalculatePermissions() {}
        @NotNull @Override public Set<PermissionAttachmentInfo> getEffectivePermissions() { return actualConsole.getEffectivePermissions(); }
        @Override public boolean isConversing() { return false; }
        @Override public void acceptConversationInput(@NotNull String input) {}
        @Override public boolean beginConversation(@NotNull Conversation conversation) { return false; }
        @Override public void abandonConversation(@NotNull Conversation conversation) {}
        @Override public void abandonConversation(@NotNull Conversation conversation, @NotNull ConversationAbandonedEvent event) {}
        @Override public void sendRawMessage(@NotNull String message) { capturedMessages.add(message); }
        @Override public void sendRawMessage(@Nullable UUID sender, @NotNull String message) { capturedMessages.add(message); }
    }
}
