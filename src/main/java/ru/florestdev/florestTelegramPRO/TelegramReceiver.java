package ru.florestdev.florestTelegramPRO;

import com.google.gson.*;
import org.bukkit.Bukkit;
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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CompletableFuture;

public class TelegramReceiver {

    private final FlorestTelegramPRO plugin;
    private final String botToken;
    private final HttpClient httpClient;
    private int lastUpdateId;
    public Runtime runtime = Runtime.getRuntime();

    // Очередь команд для обработки в основном потоке с захватом вывода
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
        this.httpClient = HttpClient.newHttpClient();
        this.lastUpdateId = 0;
    }

    public void SendTelegramFUNCTION(String botToken, String chatId, String message) {
        try {
            StringBuilder body = new StringBuilder(128);
            body.append("chat_id=").append(chatId);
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
                            if (json.get("ok").getAsBoolean()) {
                                JsonObject result = json.getAsJsonObject("result");
                                int msgId = result.get("message_id").getAsInt();
                                messageCache.put(msgId, new CachedMessage("Бот", message));
                            }
                        } catch (Exception ignored) {}
                    });

        } catch (Exception ignored) {}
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
            if (!root.get("ok").getAsBoolean()) return messages;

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
        } catch (Exception ignored) {}
        return messages;
    }

    public void handleButton(JsonObject msg, List<String> out) {
        try {
            String data = msg.get("data").getAsString();
            long id = msg.getAsJsonObject("from").get("id").getAsLong();

            String[] instruction = data.split("\\|");
            if (instruction.length < 2) return;

            String username = instruction[0];
            String command = instruction[1];

            TwoFactorDatabase.TwoFactorData data2 = plugin.getTwoFactorDatabase().getByUsername(username);
            if (data2 == null || data2.telegramId == null) return;
            if (!data2.telegramId.equals(String.valueOf(id))) return;

            String callbackId = msg.get("id").getAsString();

            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    Player player = plugin.getServer().getPlayerExact(username);
                    if (player == null || !player.isOnline()) return;

                    if (command.equals("its_not_me")) {
                        player.kickPlayer(plugin.getConfig().getString("2fa_btn_its_not_me"));
                    } else if (command.equals("its_me")) {
                        plugin.getTwoFactorHandler().unfreezePlayer(player);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                }
            });

            plugin.methods.makeApiRequest(botToken, "answerCallbackQuery",
                    "callback_query_id=" + callbackId);

        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public void handleMessage(JsonObject msg, List<String> out) {
        if (!msg.has("text")) return;

        JsonObject chat = msg.getAsJsonObject("chat");
        String chatId   = chat.get("id").getAsString();
        String chatType = chat.has("type") ? chat.get("type").getAsString() : "";

        boolean isPrivate  = chatType.equals("private");
        boolean isOurChat  = chatId.equals(getChatID());

        // Пропускаем всё, что не ЛС и не наш настроенный чат
        if (!isPrivate && !isOurChat) return;

        int    msgId  = msg.get("message_id").getAsInt();
        String from   = msg.getAsJsonObject("from").get("first_name").getAsString();
        String text   = msg.get("text").getAsString();
        String userId = msg.getAsJsonObject("from").get("id").getAsString();

        // В ЛС не пересылаем в Discord и не кэшируем
        if (!isPrivate) {
            if (plugin.tgToDiscord != null) {
                plugin.tgToDiscord.sendMessage(from, text);
            }
            messageCache.put(msgId, new CachedMessage(from, text));
        }

        // Проверка темы — только для групп
        if (!isPrivate && plugin.getConfig().getBoolean("support_themes")) {
            int theme = plugin.getConfig().getInt("follow_theme");
            if (theme > 0 && (!msg.has("message_thread_id")
                    || msg.get("message_thread_id").getAsInt() != theme)) return;
        }

        // Обычный текст
        if (!text.startsWith("/")) {
            if (isPrivate) return; // в ЛС обычный текст не выводим в MC-чат

            String format = plugin.getConfig()
                    .getString("minecraft_telegram_format", "[TG] {telegram_name}: {telegram_message}");
            String finalMessage = format
                    .replace("{telegram_name}", from)
                    .replace("{telegram_message}", text);
            out.add(finalMessage);
            return;
        }

        // Команды
        processInternalCommand(text, from, userId, chatId, isPrivate, out);
    }

    public void handleEdited(JsonObject msg, List<String> out) {
        if (!msg.has("text") || !msg.getAsJsonObject("chat").get("id").getAsString().equals(getChatID())) return;
        String from = msg.getAsJsonObject("from").get("first_name").getAsString();
        String text = msg.get("text").getAsString();
        messageCache.put(msg.get("message_id").getAsInt(), new CachedMessage(from, text));
        String format = plugin.getConfig().getString("minecraft_telegram_edited_message");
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
            String format = plugin.getConfig().getString("minecraft_telegram_reaction_received");
            out.add(format.replace("{telegram_name}", reactorName).replace("{reaction}", emoji).replace("{author}", author).replace("{message}", originalText));
        } catch (Exception ignored) {}
    }

    public void processInternalCommand(String text, String from, String userId, String chatId,
                                       boolean isPrivate, List<String> out) {
        if (text.equalsIgnoreCase("/stats") || text.toLowerCase().startsWith("/stats ")) {
            String[] parts = text.split("\\s+", 2);
            String arg = parts.length > 1 ? parts[1] : null;
            sendStats(chatId, userId, isPrivate, arg);
            return;
        }

        if (text.equalsIgnoreCase("/players")) {
            sendPlayersList(chatId);
        } else if (text.equalsIgnoreCase("/tps")) {
            sendTpsInfo(chatId);
        } else {
            handleTelegramCommand(from, userId, text, chatId, out);
        }
    }

    /**
     * Handles /stats. Works in BOTH private chat and the configured group.
     *
     * Access rules:
     *  - Private chat: the caller must be the Telegram account linked to the requested player.
     *  - Group chat:   the caller must be a Telegram admin in the group OR the linked owner of that player.
     *  - The requested player must exist in the 2FA database and have Telegram linking enabled.
     */
    private void sendStats(String chatId, String userId, boolean isPrivate, String usernameArg) {
        // 1. Feature toggle
        if (!plugin.getConfig().getBoolean("stats_enabled", true)) {
            SendTelegramFUNCTION(botToken, chatId, "❌ /stats is disabled in config.");
            return;
        }

        // 2. Require argument
        if (usernameArg == null || usernameArg.isBlank()) {
            SendTelegramFUNCTION(botToken, chatId,
                    "ℹ️ Usage: <code>/stats &lt;nickname&gt;</code>");
            return;
        }

        String targetName = usernameArg.trim();

        // 3. Validate against 2FA database
        TwoFactorDatabase.TwoFactorData dbData =
                plugin.getTwoFactorDatabase().getByUsername(targetName);

        if (dbData == null) {
            String notFound = plugin.getConfig().getString(
                            "stats_player_not_found",
                            "❌ Player {player} not found in 2FA database!")
                    .replace("{player}", targetName);
            SendTelegramFUNCTION(botToken, chatId, notFound);
            return;
        }

        if (!dbData.enabled || dbData.telegramId == null) {
            String notLinked = plugin.getConfig().getString(
                            "stats_not_linked",
                            "❌ Player {player} has not linked Telegram. Stats unavailable.")
                    .replace("{player}", targetName);
            SendTelegramFUNCTION(botToken, chatId, notLinked);
            return;
        }

        // 4. Access check
        boolean isOwner = dbData.telegramId.equals(userId);

        if (!isPrivate) {
            return;
        } else {
            // В ЛС — только сам владелец аккаунта
            if (!isOwner) {
                String notLinked = plugin.getConfig().getString(
                                "stats_not_linked",
                                "❌ Player {player} has not linked Telegram. Stats unavailable.")
                        .replace("{player}", targetName);
                SendTelegramFUNCTION(botToken, chatId, notLinked);
                return;
            }
        }

        // 5. Online / offline
        Player online = Bukkit.getPlayerExact(targetName);
        boolean isOnline = online != null && online.isOnline();
        String status = isOnline ? "🟢 Online" : "🔴 Offline";

        // 6. Fetch IP from Essentials (works for offline too)
        String lastIp = "unknown";
        if (plugin.getEssentials() != null) {
            try {
                com.earth2me.essentials.User essUser = plugin.getEssentials()
                        .getUserMap().getUser(targetName);
                if (essUser != null) {
                    String ip = essUser.getLastLoginAddress();
                    if (ip != null && !ip.isEmpty()) {
                        lastIp = ip;
                    }
                }
            } catch (Exception e) {
                plugin.getLogger().warning("Failed to fetch IP from Essentials for "
                        + targetName + ": " + e.getMessage());
            }
        }

        // 7. Build message
        String format = plugin.getConfig().getString("stats_format",
                "📊 <b>Stats for {player}</b>\n{status}\n\n" +
                        "⚔️ Kills: <b>{kills}</b>\n" +
                        "💀 Deaths: <b>{deaths}</b>\n" +
                        "💰 Money: <b>{money}</b>\n" +
                        "🕐 Total playtime: <b>{total_time}</b>\n" +
                        "🌐 Last IP: <code>{last_ip}</code>");

        String result = format
                .replace("{player}", targetName)
                .replace("{status}", status);

        // 8. Resolve PAPI stats placeholders
        result = resolveStatsPlaceholders(result, online, targetName);

        // 9. Inject IP
        result = result.replace("{last_ip}", lastIp);

        plugin.methods.sendTelegramMessageToUser(botToken, chatId, result);
    }

    private String resolveStatsPlaceholders(String text, Player onlinePlayer, String offlineName) {
        if (plugin.placeholderUtil == null) {
            return text
                    .replace("{kills}", "0")
                    .replace("{deaths}", "0")
                    .replace("{money}", "0")
                    .replace("{session_time}", "0m")
                    .replace("{total_time}", "0m");
        }

        String phKills   = plugin.getConfig().getString("stats_placeholder_kills",   "%statistic_player_kills%");
        String phDeaths  = plugin.getConfig().getString("stats_placeholder_deaths",  "%statistic_deaths%");
        String phMoney   = plugin.getConfig().getString("stats_placeholder_money",   "%vault_eco_balance_formatted%");
        String phSession = plugin.getConfig().getString("stats_placeholder_session", "%playtime_current_formatted%");
        String phTotal   = plugin.getConfig().getString("stats_placeholder_total",   "%playtime_total_formatted%");

        return text
                .replace("{kills}",        parsePlaceholderSafe(onlinePlayer, phKills))
                .replace("{deaths}",       parsePlaceholderSafe(onlinePlayer, phDeaths))
                .replace("{money}",        parsePlaceholderSafe(onlinePlayer, phMoney))
                .replace("{session_time}", parsePlaceholderSafe(onlinePlayer, phSession))
                .replace("{total_time}",   parsePlaceholderSafe(onlinePlayer, phTotal));
    }

    private String parsePlaceholderSafe(Player onlinePlayer, String placeholder) {
        if (placeholder == null || placeholder.isEmpty()) return "0";
        try {
            if (onlinePlayer != null) {
                return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(onlinePlayer, placeholder);
            } else {
                return me.clip.placeholderapi.PlaceholderAPI.setPlaceholders(
                        (org.bukkit.OfflinePlayer) null, placeholder);
            }
        } catch (Exception e) {
            return placeholder;
        }
    }

    private void sendPlayersList(String chatId) {
        Collection<? extends Player> players = plugin.getServer().getOnlinePlayers();
        String msg = players.isEmpty() ? plugin.getConfig().getString("no_players_on_server") :
                plugin.getConfig().getString("players_msg_format")
                .replace("{online}", String.valueOf(players.size()))
                .replace("{max_players}", String.valueOf(plugin.getServer().getMaxPlayers()))
                .replace("{players_nicknames}", String.join(", ", players.stream().map(Player::getName).toList()));
        SendTelegramFUNCTION(botToken, chatId, msg);
    }

    private void sendTpsInfo(String chatId) {
        if (plugin.getEssentials() == null) {
            SendTelegramFUNCTION(botToken, chatId, "EssentialsX not found!");
            return;
        }
        double tps = plugin.essentials.getTimer().getAverageTPS();
        long max = runtime.maxMemory() / 1024 / 1024;
        long used = max - (runtime.freeMemory() / 1024 / 1024);
        String msg = plugin.getConfig().getString("tps_message")
                .replace("{tps}", String.format("%.2f", tps))
                .replace("{ram_usage}", String.valueOf(used))
                .replace("{ram_maximum}", String.valueOf(max));
        SendTelegramFUNCTION(botToken, chatId, msg);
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
        if (!msg.has("photo")) return;
        String caption = msg.has("caption") ? msg.get("caption").getAsString() : "";
        if (caption.isEmpty()) return;
        String playerName = caption.split(" ")[0];
        JsonArray photos = msg.getAsJsonArray("photo");
        String fileId = photos.get(photos.size() - 1).getAsJsonObject().get("file_id").getAsString();

        CompletableFuture.runAsync(() -> {
            try {
                HttpRequest getFileRequest = HttpRequest.newBuilder()
                        .uri(URI.create("https://api.telegram.org/bot" + botToken + "/getFile?file_id=" + fileId))
                        .GET().build();
                HttpResponse<String> response = httpClient.send(getFileRequest, HttpResponse.BodyHandlers.ofString());
                JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
                if (json.get("ok").getAsBoolean()) {
                    String filePath = json.getAsJsonObject("result").get("file_path").getAsString();
                    String downloadUrl = "https://api.telegram.org/file/bot" + botToken + "/" + filePath;
                    java.io.InputStream in = new URI(downloadUrl).toURL().openStream();
                    BufferedImage image = javax.imageio.ImageIO.read(in);
                    Bukkit.getScheduler().runTask(plugin, () -> {
                        Player player = Bukkit.getPlayer(playerName);
                        if (player != null && player.isOnline()) {
                            ItemStack map = createMapItem(image, player);
                            player.getInventory().addItem(map).values().forEach(rem -> player.getWorld().dropItemNaturally(player.getLocation(), rem));
                            player.sendMessage("§a[TG] Вам прислали фото!");
                        }
                    });
                }
            } catch (Exception e) { e.printStackTrace(); }
        });
    }

    private void handleTelegramCommand(String from, String id, String text, String chat, List<String> out) {
        if (!isUserAdmin(botToken, chat, id) && !plugin.getConfig().getStringList("additional_admins").contains(id)) {
            SendTelegramFUNCTION(botToken, chat, plugin.getConfig().getString("you_havent_got_permission").replace("{user}", from));
            return;
        }
        String base = text.split(" ")[0];
        if (getBannedCommands().contains("all") || getBannedCommands().contains(text) || getBannedCommands().contains(base)) {
            SendTelegramFUNCTION(botToken, chat, plugin.getConfig().getString("command_was_banned").replace("{user}", from));
            return;
        }

        commandQueue.add(new PendingCommand(text.startsWith("/") ? text.substring(1) : text, chat, from));
    }

    public boolean isUserAdmin(String botToken, String chatId, String userId) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.telegram.org/bot" + botToken + "/getChatMember"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString("chat_id=" + chatId + "&user_id=" + userId))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            String status = json.getAsJsonObject("result").get("status").getAsString();
            return status.equals("administrator") || status.equals("creator");
        } catch (Exception e) { return false; }
    }

    public void processMessages(List<String> messages_) {
        List<String> messages;

        if (messages_ == null) {
            messages = getNewMessages();
        } else {
            messages = messages_;
        }

        if (messages != null && !messages.isEmpty()) {
            Bukkit.getScheduler().runTask(plugin, () -> {
                for (String msg : messages) {
                    Bukkit.broadcastMessage(org.bukkit.ChatColor.translateAlternateColorCodes('&', msg));
                }
            });
        }

        synchronized (commandQueue) {
            if (commandQueue.isEmpty()) return;
            List<PendingCommand> toProcess = new ArrayList<>(commandQueue);
            commandQueue.clear();

            for (PendingCommand pending : toProcess) {
                Bukkit.getScheduler().runTask(plugin, () -> {
                    InterceptingSender captor = new InterceptingSender();

                    plugin.getServer().dispatchCommand(captor, pending.command);

                    List<String> captured = captor.getCapturedMessages();
                    String output = captured.isEmpty() ? "---" : String.join("\n", captured);

                    output = output.replaceAll("(?i)§[0-9a-fk-orx]", "");

                    String configMsg = plugin.getConfig().getString("command_sent_message", "{user}, результат:\n{output}");
                    String finalMsg = configMsg.replace("{user}", pending.senderName).replace("{output}", output);

                    SendTelegramFUNCTION(botToken, pending.chatId, finalMsg);
                });
            }
        }
    }

    public List<String> getBannedCommands() { return plugin.getConfig().getStringList("banned_commands"); }
    public String getChatID() { return plugin.getConfig().getString("telegram_chat_id"); }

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