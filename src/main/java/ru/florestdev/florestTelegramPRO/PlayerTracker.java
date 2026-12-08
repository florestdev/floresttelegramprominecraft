package ru.florestdev.florestTelegramPRO;

import net.luckperms.api.LuckPerms;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.NodeType;
import net.luckperms.api.node.types.PrefixNode;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public class PlayerTracker implements Listener {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern HEX_GRADIENT_PATTERN = Pattern.compile("(?i)&#[0-9A-F]{6}");
    private static final Pattern MC_FORMAT_PATTERN = Pattern.compile("(?i)[§&][0-9A-FK-OR]");

    private final FlorestTelegramPRO main;
    public final Methods methods;
    private final Map<UUID, TwoFactorDatabase.TwoFactorData> preLoginCache = new ConcurrentHashMap<>();

    public PlayerTracker(FlorestTelegramPRO main, Methods methods) {
        this.main = main;
        this.methods = methods;
    }

    public void register() {
        main.getServer().getPluginManager().registerEvents(this, main);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) return;
        TwoFactorDatabase.TwoFactorData data = main.getTwoFactorDatabase()
                .getByPlayer(event.getUniqueId(), event.getName());
        if (data != null) {
            preLoginCache.put(event.getUniqueId(), data);
        } else {
            preLoginCache.remove(event.getUniqueId());
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();

        TwoFactorDatabase.TwoFactorData cached = preLoginCache.remove(uuid);
        if (cached != null) {
            if (handleTwoFactorJoin(player, cached)) return;
        } else {
            Sched.runAsync(main, () -> {
                TwoFactorDatabase.TwoFactorData loaded = main.getTwoFactorDatabase()
                        .getByPlayer(uuid, player.getName());
                if (loaded != null && loaded.enabled) {
                    Sched.runAtEntity(main, player, () -> {
                        if (player.isOnline()) {
                            handleTwoFactorJoin(player, loaded);
                        }
                    });
                }
            });
        }

        String token = main.getConfig().getString("telegram_bot_token");
        String chatId = main.getConfig().getString("telegram_chat_id");

        if (main.getConfig().getBoolean("desc_editing_bool")) {
            SimpleDateFormat formatter = new SimpleDateFormat("dd-MM-yyyy HH:mm:ss");
            String formattedDate = formatter.format(new Date());
            String descTemplate = main.getConfig().getString("on_online_desc", "Online: {players_online}/{players_max}");
            methods.setChatDescription(token, chatId, descTemplate
                    .replace("{players_online}", String.valueOf(main.getServer().getOnlinePlayers().size()))
                    .replace("{players_max}", String.valueOf(main.getServer().getMaxPlayers()))
                    .replace("{time}", formattedDate));
        }

        String template = main.getConfig().getString("human_joined", "{user} joined the server.");
        if (main.placeholderUtil != null) {
            template = PlaceholderUtil.parsePlaceholders(player, template);
        }
        String message = template
                .replace("{user}", player.getName())
                .replace("{prefix}", resolvePrefix(player));

        methods.sendTelegramMessage(token, chatId, message);
    }

    private boolean handleTwoFactorJoin(Player player, TwoFactorDatabase.TwoFactorData data) {
        if (!data.enabled) return false;

        if (data.isBlocked(3, 600_000L)) {
            player.kickPlayer("§cСлишком много попыток. Подождите 10 минут.");
            return true;
        }

        main.getTwoFactorHandler().freezePlayer(player);

        UUID uuid = player.getUniqueId();
        String code = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
        String sessionToken = String.format("%08x", SECURE_RANDOM.nextInt());
        long expires = System.currentTimeMillis() + 120_000L;

        main.getTwoFactorHandler().registerLoginSession(uuid, sessionToken, expires);

        String ip = (player.getAddress() != null && player.getAddress().getAddress() != null)
                ? player.getAddress().getAddress().getHostAddress()
                : "unknown";

        String acceptText = main.getConfig().getString("button_accept_login", "It's me");
        String denyText = main.getConfig().getString("button_its_not_me", "It's not me");
        String copyText = main.getConfig().getString("button_copy_code", "Copy code");

        String keyboard = new JSONObject()
                .put("inline_keyboard", new JSONArray()
                        .put(new JSONArray()
                                .put(new JSONObject()
                                        .put("text", acceptText)
                                        .put("callback_data", uuid + "|its_me|" + sessionToken))
                                .put(new JSONObject()
                                        .put("text", denyText)
                                        .put("callback_data", uuid + "|its_not_me|" + sessionToken)))
                        .put(new JSONArray()
                                .put(new JSONObject()
                                        .put("text", copyText)
                                        .put("copy_text", new JSONObject().put("text", code)))))
                .toString();

        String msgTemplate = main.getConfig().getString("2fa_message",
                "Login request for {username}\nIP: {ip}\nCode: {code}");
        String msg = msgTemplate
                .replace("{username}", player.getName())
                .replace("{ip}", ip)
                .replace("{code}", code);

        String botToken = main.getConfig().getString("telegram_bot_token");
        Sched.runAsync(main, () -> {
            main.getTwoFactorDatabase().updateCode(uuid, player.getName(), code, expires);
            methods.sendTelegramMessageToUser(botToken, data.telegramId, msg, keyboard);
        });
        return false;
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        preLoginCache.remove(uuid);
        main.getTwoFactorHandler().clearPlayerState(uuid);

        String token = main.getConfig().getString("telegram_bot_token");
        String chatId = main.getConfig().getString("telegram_chat_id");

        if (main.getConfig().getBoolean("desc_editing_bool")) {
            Sched.runAsyncLater(main, () -> {
                SimpleDateFormat formatter = new SimpleDateFormat("dd-MM-yyyy HH:mm:ss");
                String formattedDate = formatter.format(new Date());
                String descTemplate = main.getConfig().getString("on_online_desc", "Online: {players_online}/{players_max}");
                methods.setChatDescription(token, chatId, descTemplate
                        .replace("{players_online}", String.valueOf(Math.max(0, main.getServer().getOnlinePlayers().size() - 1)))
                        .replace("{players_max}", String.valueOf(main.getServer().getMaxPlayers()))
                        .replace("{time}", formattedDate));
            }, 60L);
        }

        String template = main.getConfig().getString("human_quited", "{user} left the server.");
        if (main.placeholderUtil != null) {
            template = PlaceholderUtil.parsePlaceholders(player, template);
        }
        String message = template
                .replace("{user}", player.getName())
                .replace("{prefix}", resolvePrefix(player));

        methods.sendTelegramMessage(token, chatId, message);
    }

    private String resolvePrefix(Player player) {
        if (!main.getConfig().getBoolean("support_prefix")) return "";
        try {
            RegisteredServiceProvider<LuckPerms> provider = Bukkit.getServicesManager().getRegistration(LuckPerms.class);
            if (provider == null) return "";
            User user = provider.getProvider().getUserManager().getUser(player.getUniqueId());
            if (user == null) return "";
            List<Group> list = new ArrayList<>(user.getInheritedGroups(user.getQueryOptions()));
            if (list.isEmpty()) return "";
            Collection<PrefixNode> groupPrefixes = list.getFirst().getNodes(NodeType.PREFIX);
            if (groupPrefixes.isEmpty()) return "";
            return removeMinecraftFormatting(groupPrefixes.stream().toList().getFirst().getMetaValue());
        } catch (Exception e) {
            return "";
        }
    }

    public static String removeMinecraftFormatting(String text) {
        if (text == null) return "";
        text = HEX_GRADIENT_PATTERN.matcher(text).replaceAll("");
        text = MC_FORMAT_PATTERN.matcher(text).replaceAll("");
        return text;
    }
}
