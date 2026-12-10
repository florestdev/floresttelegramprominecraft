package ru.florestdev.florestTelegramPRO;

import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.logging.Level;

public class TPSListener {
    private final FlorestTelegramPRO plugin;
    private final Deque<Long> tickTimes = new ConcurrentLinkedDeque<>();
    private Runnable cancelTask;
    private long lastMeasurementTime = System.currentTimeMillis();
    private long lastNotificationSent = 0L;
    private volatile double currentTPS = 20.0;

    public TPSListener(FlorestTelegramPRO plugin) {
        this.plugin = plugin;
    }

    public void startTPSUpdateTask() {
        if (cancelTask != null) {
            return;
        }
        lastMeasurementTime = System.currentTimeMillis();
        cancelTask = Sched.runGlobalTimer(plugin, () -> {
            long currentTime = System.currentTimeMillis();
            tickTimes.addLast(currentTime);
            long cutoff = currentTime - 1000L;
            while (true) {
                Long head = tickTimes.peekFirst();
                if (head == null || head >= cutoff) break;
                tickTimes.pollFirst();
            }

            long interval = currentTime - lastMeasurementTime;
            if (interval >= 1000L) {
                currentTPS = Math.min(20.0, tickTimes.size());
                int minimum = plugin.getConfig().getInt("tps_min", 15);
                if (currentTPS < minimum && (currentTime - lastNotificationSent > 300_000L)) {
                    String token = plugin.getConfig().getString("telegram_bot_token");
                    String chatId = plugin.getConfig().getString("telegram_chat_id");
                    String message = plugin.getConfig().getString("message_tps_lagg", "Low TPS: {tps}")
                            .replace("{tps}", String.format(Locale.ROOT, "%.2f", currentTPS));
                    plugin.methods.sendTelegramMessage(token, chatId, message);
                    lastNotificationSent = currentTime;
                }
                lastMeasurementTime = currentTime;
            }
        }, 1L, 1L);
        plugin.getLogger().log(Level.INFO, "Система отслеживания TPS (Telegram) запущена");
    }

    public void startTask() {
        startTPSUpdateTask();
    }

    public void stopTask() {
        if (cancelTask != null) {
            cancelTask.run();
            cancelTask = null;
        }
        tickTimes.clear();
    }

    public double getCurrentTPS() {
        return currentTPS;
    }
}
