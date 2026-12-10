package ru.florestdev.florestTelegramPRO;

import com.earth2me.essentials.Essentials;
import net.luckperms.api.LuckPerms;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.text.SimpleDateFormat;
import java.util.Date;

public final class FlorestTelegramPRO extends JavaPlugin {

    Methods methods = new Methods(this);
    public static Essentials essentials;

    private WebServer server = null;
    private TPSListener tpsListener = null;
    private Runnable pollingTask = null;
    public TelegramReceiver telegramReceiver = null;
    public PlaceholderUtil placeholderUtil = null;

    private TwoFactorDatabase twoFactorDatabase;
    private TwoFactorHandler twoFactorHandler;

    public TGToDiscord tgToDiscord;

    public Essentials getEssentials() {
        return essentials;
    }

    public TwoFactorDatabase getTwoFactorDatabase() {
        return twoFactorDatabase;
    }

    public TwoFactorHandler getTwoFactorHandler() {
        return twoFactorHandler;
    }

    public void updateTgToDiscord(TGToDiscord tgToDiscord) {
        this.tgToDiscord = tgToDiscord;
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();

        String botToken = getConfig().getString("telegram_bot_token");
        if (botToken == null || botToken.isEmpty() || "your-token".equals(botToken)) {
            getLogger().severe("Токен Telegram не указан в конфиге! Плагин выключается.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        if (getConfig().getBoolean("support_prefix")) {
            if (getServer().getPluginManager().getPlugin("LuckPerms") == null
                    || Bukkit.getServicesManager().getRegistration(LuckPerms.class) == null) {
                getLogger().severe("LuckPerms не найден при включённом support_prefix! Плагин выключается.");
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }

        this.twoFactorDatabase = new TwoFactorDatabase(this);
        if (!isEnabled()) return;

        this.twoFactorHandler = new TwoFactorHandler(this);
        essentials = (Essentials) Bukkit.getPluginManager().getPlugin("Essentials");

        getServer().getPluginManager().registerEvents(new ChatListener(this, methods), this);
        new PlayerTracker(this, methods).register();

        if (getConfig().getBoolean("processing_tracking_enable")) {
            new CommandTracker(this, methods).register();
        }

        PluginCommand mainCommand = getCommand("floresttelegram");
        if (mainCommand != null) {
            mainCommand.setExecutor(new CommandHandler(this, methods));
        }

        PluginCommand twofactorCommand = getCommand("2fa");
        if (twofactorCommand != null) {
            twofactorCommand.setExecutor(new TwoFactorCommand(this));
        }

        if (getConfig().getBoolean("enable_advancements")) {
            getServer().getPluginManager().registerEvents(new AchievementManager(this, methods, this), this);
        }

        if (getConfig().getBoolean("enable_tps_tracking")) {
            this.tpsListener = new TPSListener(this);
            this.tpsListener.startTask();
        }

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            getLogger().info("PlaceholderAPI найден, плейсхолдеры включены");
            placeholderUtil = new PlaceholderUtil();
        }

        getServer().getPluginManager().registerEvents(new ServerStarted(this), this);

        telegramReceiver = new TelegramReceiver(this, botToken);

        String chatId = getConfig().getString("telegram_chat_id");
        String helloMsg = getConfig().getString("hello_message");
        if (chatId != null && !chatId.isEmpty() && helloMsg != null && !helloMsg.isEmpty()) {
            methods.sendTelegramMessage(botToken, chatId, helloMsg);
        }

        String typeAuth = getConfig().getString("type-auth", "polling");
        if ("polling".equalsIgnoreCase(typeAuth)) {
            pollingTask = Sched.runAsyncTimer(this, () -> telegramReceiver.processMessages(null), 1L, 100L);
        } else {
            Sched.runAsync(this, () -> {
                server = new WebServer(this);
                server.startWebServer();
            });
        }

        if (getConfig().getBoolean("desc_editing_bool")) {
            SimpleDateFormat formatter = new SimpleDateFormat("dd-MM-yyyy HH:mm:ss");
            String formattedDate = formatter.format(new Date());
            String descTemplate = getConfig().getString("on_online_desc", "Online: {players_online}/{players_max}");
            methods.setChatDescription(botToken, chatId, descTemplate
                    .replace("{players_online}", String.valueOf(getServer().getOnlinePlayers().size()))
                    .replace("{players_max}", String.valueOf(getServer().getMaxPlayers()))
                    .replace("{time}", formattedDate));
        }

        getLogger().info("FlorestTelegramPRO запущен");
    }

    @Override
    public void onDisable() {
        if (pollingTask != null) {
            pollingTask.run();
            pollingTask = null;
        }
        if (tpsListener != null) {
            tpsListener.stopTask();
            tpsListener = null;
        }

        try {
            String botToken = getConfig().getString("telegram_bot_token");
            String chatId = getConfig().getString("telegram_chat_id");
            String byeTemplate = getConfig().getString("goodbye_message");
            if (botToken != null && !botToken.isEmpty() && chatId != null && !chatId.isEmpty() && byeTemplate != null) {
                String message = byeTemplate.replace("{was_players}", String.valueOf(getServer().getOnlinePlayers().size()));
                methods.sendTelegramMessage(botToken, chatId, message);
                String offDesc = getConfig().getString("off_desc");
                if (offDesc != null) {
                    methods.setChatDescription(botToken, chatId, offDesc);
                }
            }
        } catch (Exception e) {
            getLogger().warning("Не удалось отправить сообщение при выключении: " + e.getMessage());
        }

        if (server != null) {
            server.stopWebServer();
            server = null;
        }
        if (telegramReceiver != null) {
            telegramReceiver.shutdown();
            telegramReceiver = null;
        }
        if (twoFactorDatabase != null) {
            twoFactorDatabase.close();
        }
        methods.close();
        getLogger().info("FlorestTelegramPRO выключен");
    }
}
