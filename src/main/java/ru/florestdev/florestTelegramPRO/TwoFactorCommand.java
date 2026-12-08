package ru.florestdev.florestTelegramPRO;

import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.regex.Pattern;

public class TwoFactorCommand implements CommandExecutor {

    private static final int MAX_ATTEMPTS = 3;
    private static final long BLOCK_DURATION_MS = 600_000L;
    private static final long CONFIRM_TTL_MS = 120_000L;
    private static final Pattern TELEGRAM_ID_PATTERN = Pattern.compile("^\\d{5,20}$");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final FlorestTelegramPRO plugin;

    public TwoFactorCommand(FlorestTelegramPRO plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) {
            sender.sendMessage(ChatColor.RED + "Использование: /2fa <enable|confirm|disable|code> <аргумент>");
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "disable" -> handleDisable(sender, args);
            case "enable" -> handleEnable(sender, args);
            case "confirm" -> handleConfirm(sender, args);
            case "code" -> handleCode(sender, args);
            default -> sender.sendMessage(ChatColor.RED + "Использование: /2fa <enable|confirm|disable|code> <аргумент>");
        }
        return true;
    }

    private void handleDisable(CommandSender sender, String[] args) {
        if (args.length == 1) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("Использование из консоли: /2fa disable <игрок>");
                return;
            }
            if (plugin.getTwoFactorHandler().isFrozen(player)) {
                player.sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_not_passed", "Сначала пройдите 2FA."));
                return;
            }
            UUID uuid = player.getUniqueId();
            String name = player.getName();
            Sched.runAsync(plugin, () -> {
                TwoFactorDatabase.TwoFactorData data = plugin.getTwoFactorDatabase().getByPlayer(uuid, name);
                if (data == null || !data.enabled) {
                    Sched.runAtEntity(plugin, player, () ->
                            player.sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_inactive", "2FA не активирована.")));
                    return;
                }
                plugin.getTwoFactorDatabase().delete(uuid, name);
                Sched.runAtEntity(plugin, player, () ->
                        player.sendMessage(ChatColor.YELLOW + plugin.getConfig().getString("2fa_disabled", "2FA отключена.")));
            });
            return;
        }

        if (!sender.hasPermission("2fa.admin")) {
            sender.sendMessage(ChatColor.RED + "Нет доступа.");
            return;
        }
        String targetName = args[1];
        Sched.runAsync(plugin, () -> {
            TwoFactorDatabase.TwoFactorData data = plugin.getTwoFactorDatabase().getByUsername(targetName);
            if (data == null || !data.enabled) {
                Sched.runGlobal(plugin, () ->
                        sender.sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_inactive", "2FA не активирована.")));
                return;
            }
            plugin.getTwoFactorDatabase().delete(targetName);
            Sched.runGlobal(plugin, () ->
                    sender.sendMessage(ChatColor.YELLOW + plugin.getConfig().getString("2fa_disabled", "2FA отключена.")));
        });
    }

    private void handleEnable(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Команда доступна только игрокам.");
            return;
        }
        if (args.length < 2) {
            player.sendMessage(ChatColor.RED + "Использование: /2fa enable <Telegram User ID>");
            return;
        }
        String telegramId = args[1].trim();
        if (!TELEGRAM_ID_PATTERN.matcher(telegramId).matches()) {
            player.sendMessage(ChatColor.RED + "Укажите числовой Telegram User ID.");
            return;
        }

        UUID uuid = player.getUniqueId();
        String name = player.getName();
        Sched.runAsync(plugin, () -> {
            TwoFactorDatabase.TwoFactorData existing = plugin.getTwoFactorDatabase().getByPlayer(uuid, name);
            if (existing != null && existing.enabled) {
                Sched.runAtEntity(plugin, player, () ->
                        player.sendMessage(ChatColor.RED + "2FA уже привязана. Сначала отключите её через /2fa disable."));
                return;
            }

            String confirmCode = String.format("%06d", SECURE_RANDOM.nextInt(1_000_000));
            plugin.getTwoFactorHandler().registerPendingLink(uuid, telegramId, confirmCode,
                    System.currentTimeMillis() + CONFIRM_TTL_MS);

            String token = plugin.getConfig().getString("telegram_bot_token", "");
            String dmText = plugin.getConfig().getString("2fa_connected",
                            "Запрос привязки Telegram к аккаунту {player}. Код: {code}")
                    .replace("{player}", name)
                    .replace("{code}", confirmCode);
            if (!dmText.contains(confirmCode)) {
                dmText = dmText + "\nКод подтверждения: " + confirmCode;
            }
            plugin.methods.sendTelegramMessageToUser(token, telegramId, dmText);

            Sched.runAtEntity(plugin, player, () -> {
                player.sendMessage(ChatColor.GREEN + plugin.getConfig().getString("2fa_connected_minecraft",
                        "Код подтверждения отправлен в Telegram."));
                player.sendMessage(ChatColor.YELLOW + "Введите /2fa confirm <код> в течение 2 минут.");
            });
        });
    }

    private void handleConfirm(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Команда доступна только игрокам.");
            return;
        }
        if (args.length < 2) {
            player.sendMessage(ChatColor.RED + "Использование: /2fa confirm <код>");
            return;
        }
        confirmPendingLink(player, args[1].trim());
    }

    private void confirmPendingLink(Player player, String code) {
        UUID uuid = player.getUniqueId();
        TwoFactorHandler.PendingLink link = plugin.getTwoFactorHandler().consumePendingLink(uuid, code);
        if (link == null) {
            player.sendMessage(ChatColor.RED + "Код подтверждения неверен или истёк.");
            return;
        }
        String name = player.getName();
        Sched.runAsync(plugin, () -> {
            TwoFactorDatabase.TwoFactorData existing = plugin.getTwoFactorDatabase().getByPlayer(uuid, name);
            if (existing != null && existing.enabled) {
                Sched.runAtEntity(plugin, player, () ->
                        player.sendMessage(ChatColor.RED + "2FA уже привязана."));
                return;
            }
            plugin.getTwoFactorDatabase().saveOrUpdate(uuid, name, link.telegramId(), "0", 0L, true);
            Sched.runAtEntity(plugin, player, () ->
                    player.sendMessage(ChatColor.GREEN + "2FA успешно привязана к Telegram ID " + link.telegramId() + "."));
        });
    }

    private void handleCode(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage("Команда доступна только игрокам.");
            return;
        }
        if (args.length < 2) {
            player.sendMessage(ChatColor.RED + "Использование: /2fa code <код>");
            return;
        }
        String inputCode = args[1].trim();
        UUID uuid = player.getUniqueId();

        if (!plugin.getTwoFactorHandler().isFrozen(player) && plugin.getTwoFactorHandler().hasPendingLink(uuid)) {
            confirmPendingLink(player, inputCode);
            return;
        }

        String name = player.getName();
        Sched.runAsync(plugin, () -> {
            TwoFactorDatabase.TwoFactorData data = plugin.getTwoFactorDatabase().getByPlayer(uuid, name);
            if (data == null || !data.enabled) {
                Sched.runAtEntity(plugin, player, () ->
                        player.sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_inactive", "2FA не активирована.")));
                return;
            }
            if ("0".equalsIgnoreCase(data.code)) {
                Sched.runAtEntity(plugin, player, () ->
                        player.sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_passed", "2FA уже пройдена.")));
                return;
            }
            if (data.isBlocked(MAX_ATTEMPTS, BLOCK_DURATION_MS)) {
                Sched.runAtEntity(plugin, player, () -> {
                    if (player.isOnline()) {
                        player.kickPlayer("§cСлишком много попыток. Подождите 10 минут.");
                    }
                });
                return;
            }

            if (data.isCodeValid(inputCode, System.currentTimeMillis())) {
                plugin.getTwoFactorDatabase().resetAttempts(uuid, name);
                plugin.getTwoFactorDatabase().updateCode(uuid, name, "0", 0L);
                Sched.runAtEntity(plugin, player, () -> {
                    player.sendMessage(ChatColor.GREEN + plugin.getConfig().getString("2fa_verified", "Успешный вход."));
                    plugin.getTwoFactorHandler().unfreezePlayer(player);
                });
            } else {
                int attempts = plugin.getTwoFactorDatabase().incrementAttemptsAndGet(uuid, name);
                Sched.runAtEntity(plugin, player, () -> {
                    if (!player.isOnline()) return;
                    if (attempts >= MAX_ATTEMPTS) {
                        player.kickPlayer(ChatColor.RED + plugin.getConfig().getString("2fa_failed",
                                "Превышен лимит попыток 2FA. Подождите 10 минут."));
                    } else {
                        int left = MAX_ATTEMPTS - attempts;
                        player.sendMessage(ChatColor.RED + "Неверный код 2FA. Осталось попыток: " + left);
                    }
                });
            }
        });
    }
}
