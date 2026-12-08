package ru.florestdev.florestTelegramPRO;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class CommandTracker implements Listener {

    private final FlorestTelegramPRO main;
    public final Methods methods;

    public CommandTracker(FlorestTelegramPRO main, Methods methods) {
        this.main = main;
        this.methods = methods;
    }

    public void register() {
        main.getServer().getPluginManager().registerEvents(this, main);
        main.getLogger().info("CommandTracker зарегистрирован");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerCommandPreprocess(PlayerCommandPreprocessEvent event) {
        String command = event.getMessage();
        if (!command.startsWith("/")) return;

        Player player = event.getPlayer();
        String baseCommand = normalizeCommand(command);
        if (baseCommand.isEmpty()) return;

        Set<String> whitelist = normalizeList(main.getConfig().getStringList("whitelist_commands"));
        Set<String> blacklist = normalizeList(main.getConfig().getStringList("blacklist_commands"));

        if (blacklist.contains(baseCommand)) return;
        if (!whitelist.contains("all") && !whitelist.contains(baseCommand)) return;

        String token = main.getConfig().getString("telegram_bot_token");
        String chatId = main.getConfig().getString("telegram_chat_id");
        String format = main.getConfig().getString("human_process_command", "{user} wrote: {command}");

        if (main.placeholderUtil != null) {
            format = PlaceholderUtil.parsePlaceholders(player, format);
        }

        String message = format
                .replace("{user}", player.getName())
                .replace("{command}", "/" + baseCommand);

        methods.sendTelegramMessage(token, chatId, message);
    }

    private static Set<String> normalizeList(List<String> entries) {
        Set<String> result = new HashSet<>();
        for (String entry : entries) {
            if (entry == null) continue;
            String norm = normalizeCommand(entry);
            if (!norm.isEmpty()) {
                result.add(norm);
            }
        }
        return result;
    }

    private static String normalizeCommand(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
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
}
