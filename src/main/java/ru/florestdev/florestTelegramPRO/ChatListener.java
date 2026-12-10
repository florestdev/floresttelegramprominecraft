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
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

public class ChatListener implements Listener {

    private static final Pattern HEX_GRADIENT_PATTERN = Pattern.compile("(?i)&#[0-9A-F]{6}");
    private static final Pattern MC_FORMAT_PATTERN = Pattern.compile("(?i)[§&][0-9A-FK-OR]");

    private final FlorestTelegramPRO main;
    public final Methods methods;

    public ChatListener(FlorestTelegramPRO main, Methods methods) {
        this.main = main;
        this.methods = methods;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        String message = event.getMessage();
        Player player = event.getPlayer();

        if (main.getConfig().getBoolean("enable_restrictions_for_messages")) {
            String prefix = main.getConfig().getString("prefix_for_minecraft");
            if (prefix != null && !prefix.isEmpty() && message.startsWith(prefix)) {
                return;
            }
        }

        String token = main.getConfig().getString("telegram_bot_token");
        String chatId = main.getConfig().getString("telegram_chat_id");
        String messageFormat = main.getConfig().getString("telegram_message_format", "[MC] {player}: {message}");

        if (main.placeholderUtil != null) {
            messageFormat = PlaceholderUtil.parsePlaceholders(player, messageFormat);
        }

        String resolvedPrefix = resolvePrefix(player);
        String formattedMessage = messageFormat
                .replace("{prefix}", resolvedPrefix)
                .replace("{player}", player.getName())
                .replace("{message}", message);

        methods.sendTelegramMessage(token, chatId, formattedMessage);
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
