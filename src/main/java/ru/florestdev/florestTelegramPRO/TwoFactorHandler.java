package ru.florestdev.florestTelegramPRO;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class TwoFactorHandler implements Listener {

    private final FlorestTelegramPRO plugin;
    private final Map<UUID, Location> frozenLocations = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> frozenPlayers = new ConcurrentHashMap<>();
    private final Map<UUID, Runnable> freezeTasks = new ConcurrentHashMap<>();
    private final Set<UUID> internalTeleports = ConcurrentHashMap.newKeySet();
    private final Map<UUID, LoginSession> loginSessions = new ConcurrentHashMap<>();
    private final Map<UUID, PendingLink> pendingLinks = new ConcurrentHashMap<>();

    public TwoFactorHandler(FlorestTelegramPRO plugin) {
        this.plugin = plugin;
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void freezePlayer(Player player) {
        UUID uuid = player.getUniqueId();
        frozenLocations.put(uuid, player.getLocation().clone());
        frozenPlayers.put(uuid, true);

        Runnable oldTask = freezeTasks.remove(uuid);
        if (oldTask != null) oldTask.run();

        player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, Integer.MAX_VALUE, 1, false, false));
        player.setAllowFlight(false);
        player.setFlying(false);

        String enterMsg = plugin.getConfig().getString("2fa_message_enter", "Enter your 2FA code: /2fa code <code>")
                .replace("{username}", player.getName());
        player.sendMessage(ChatColor.RED + enterMsg);

        Runnable task = Sched.runEntityTimer(plugin, player, cancel -> {
            if (!frozenPlayers.containsKey(uuid)) {
                cancel.run();
                return;
            }
            Player p = Bukkit.getPlayer(uuid);
            if (p == null || !p.isOnline()) {
                cancel.run();
                return;
            }
            Location freezeLoc = frozenLocations.get(uuid);
            if (freezeLoc == null || freezeLoc.getWorld() == null) return;
            if (!p.getWorld().equals(freezeLoc.getWorld()) || p.getLocation().distanceSquared(freezeLoc) > 0.25) {
                internalTeleports.add(uuid);
                Sched.teleportAsync(p, freezeLoc);
            }
        }, 5L, 5L);
        freezeTasks.put(uuid, task);
    }

    public void unfreezePlayer(Player player) {
        UUID uuid = player.getUniqueId();
        boolean wasFrozen = frozenPlayers.remove(uuid) != null;
        frozenLocations.remove(uuid);
        loginSessions.remove(uuid);
        internalTeleports.remove(uuid);
        Runnable task = freezeTasks.remove(uuid);
        if (task != null) task.run();

        if (!wasFrozen) return;

        Sched.runAtEntity(plugin, player, () -> {
            if (player.isOnline()) {
                player.removePotionEffect(PotionEffectType.BLINDNESS);
                player.sendMessage("§a2FA подтверждена. Добро пожаловать!");
            }
        });
    }

    public void clearPlayerState(UUID uuid) {
        frozenPlayers.remove(uuid);
        frozenLocations.remove(uuid);
        loginSessions.remove(uuid);
        pendingLinks.remove(uuid);
        internalTeleports.remove(uuid);
        Runnable task = freezeTasks.remove(uuid);
        if (task != null) task.run();
    }

    public boolean isFrozen(Player player) {
        return frozenPlayers.containsKey(player.getUniqueId());
    }

    public void registerLoginSession(UUID uuid, String token, long expiresAt) {
        loginSessions.put(uuid, new LoginSession(token, expiresAt));
    }

    public boolean consumeLoginSession(UUID uuid, String token) {
        if (token == null || token.isEmpty()) return false;
        LoginSession session = loginSessions.get(uuid);
        if (session == null) return false;
        if (System.currentTimeMillis() > session.expiresAt || !session.token.equals(token)) {
            return false;
        }
        return loginSessions.remove(uuid, session);
    }

    public void registerPendingLink(UUID uuid, String telegramId, String code, long expiresAt) {
        pendingLinks.put(uuid, new PendingLink(telegramId, code, expiresAt));
    }

    public PendingLink consumePendingLink(UUID uuid, String code) {
        if (code == null || code.isEmpty()) return null;
        PendingLink link = pendingLinks.get(uuid);
        if (link == null) return null;
        if (System.currentTimeMillis() > link.expiresAt) {
            pendingLinks.remove(uuid, link);
            return null;
        }
        if (!link.code.equals(code)) {
            return null;
        }
        pendingLinks.remove(uuid, link);
        return link;
    }

    public boolean hasPendingLink(UUID uuid) {
        PendingLink link = pendingLinks.get(uuid);
        if (link == null) return false;
        if (System.currentTimeMillis() > link.expiresAt) {
            pendingLinks.remove(uuid, link);
            return false;
        }
        return true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!isFrozen(event.getPlayer())) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to != null && from.getWorld() != null && from.getWorld().equals(to.getWorld())
                && from.getX() == to.getX() && from.getY() == to.getY() && from.getZ() == to.getZ()) {
            return;
        }
        Location freezeLoc = frozenLocations.get(event.getPlayer().getUniqueId());
        if (freezeLoc != null) {
            event.setTo(freezeLoc);
        } else {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (!frozenPlayers.containsKey(uuid)) return;
        if (internalTeleports.remove(uuid)) return;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteractEntity(PlayerInteractEntityEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerInteractAtEntity(PlayerInteractAtEntityEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDropItem(PlayerDropItemEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickupItem(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSwapHand(PlayerSwapHandItemsEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockBreak(BlockBreakEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityDamageByEntity(EntityDamageByEntityEvent event) {
        Player attacker = resolveAttacker(event.getDamager());
        if (attacker != null && isFrozen(attacker)) {
            event.setCancelled(true);
        }
    }

    private Player resolveAttacker(Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFoodLevelChange(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && isFrozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        if (isFrozen(event.getPlayer())) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_not_passed", "Pass 2FA first!"));
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerCommandPreprocess(PlayerCommandPreprocessEvent event) {
        if (!isFrozen(event.getPlayer())) return;

        String raw = event.getMessage().trim().toLowerCase(Locale.ROOT);
        String[] parts = raw.split("\\s+");
        String cmd = parts[0];

        boolean allowed = cmd.equals("/l")
                || cmd.equals("/login")
                || ((cmd.equals("/2fa") || cmd.equals("/2fa_tg"))
                && parts.length >= 2 && parts[1].equals("code"));

        if (allowed) {
            return;
        }

        event.setCancelled(true);
        event.getPlayer().sendMessage(ChatColor.RED + plugin.getConfig().getString("2fa_not_passed", "Pass 2FA first!"));
    }

    public record LoginSession(String token, long expiresAt) {}

    public record PendingLink(String telegramId, String code, long expiresAt) {}
}
