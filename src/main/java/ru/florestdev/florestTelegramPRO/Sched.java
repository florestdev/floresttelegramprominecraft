package ru.florestdev.florestTelegramPRO;

import io.papermc.lib.PaperLib;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class Sched {

    private static final boolean PAPER_SCHEDULERS;
    private static final Method GET_GLOBAL_SCHED;
    private static final Method GET_ASYNC_SCHED;
    private static final Method GET_ENTITY_SCHED;

    static {
        Method global = null;
        Method async = null;
        Method entity = null;
        try {
            global = Bukkit.class.getMethod("getGlobalRegionScheduler");
            async = Bukkit.class.getMethod("getAsyncScheduler");
            entity = Entity.class.getMethod("getScheduler");
        } catch (NoSuchMethodException ignored) {
        }
        PAPER_SCHEDULERS = global != null && async != null && entity != null;
        GET_GLOBAL_SCHED = global;
        GET_ASYNC_SCHED = async;
        GET_ENTITY_SCHED = entity;
    }

    private Sched() {
    }

    public static void runGlobal(Plugin plug, Runnable task) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_GLOBAL_SCHED.invoke(null);
                Method exec = sched.getClass().getMethod("execute", Plugin.class, Runnable.class);
                exec.invoke(sched, plug, task);
                return;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        invokeLegacyRunTask("runTask", plug, task);
    }

    public static Runnable runGlobalTimer(Plugin plug, Runnable task, long delayTicks, long periodTicks) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_GLOBAL_SCHED.invoke(null);
                Method rate = sched.getClass().getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class);
                Object scheduled = rate.invoke(sched, plug, (Consumer<Object>) t -> task.run(),
                        Math.max(1L, delayTicks), Math.max(1L, periodTicks));
                return () -> cancelScheduled(scheduled);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        Object bukkitTask = invokeLegacyTimer("runTaskTimer", plug, task, delayTicks, periodTicks);
        return () -> cancelBukkitTask(bukkitTask);
    }

    public static void runAsync(Plugin plug, Runnable task) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_ASYNC_SCHED.invoke(null);
                Method runNow = sched.getClass().getMethod("runNow", Plugin.class, Consumer.class);
                runNow.invoke(sched, plug, (Consumer<Object>) t -> task.run());
                return;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        invokeLegacyRunTask("runTaskAsynchronously", plug, task);
    }

    public static void runAsyncLater(Plugin plug, Runnable task, long delayTicks) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_ASYNC_SCHED.invoke(null);
                Method runDelayed = sched.getClass().getMethod("runDelayed", Plugin.class, Consumer.class, long.class, TimeUnit.class);
                runDelayed.invoke(sched, plug, (Consumer<Object>) t -> task.run(), delayTicks * 50L, TimeUnit.MILLISECONDS);
                return;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        invokeLegacyLater("runTaskLaterAsynchronously", plug, task, delayTicks);
    }

    public static Runnable runAsyncTimer(Plugin plug, Runnable task, long delayTicks, long periodTicks) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_ASYNC_SCHED.invoke(null);
                Method rate = sched.getClass().getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class, TimeUnit.class);
                Object scheduled = rate.invoke(sched, plug, (Consumer<Object>) t -> task.run(),
                        Math.max(50L, delayTicks * 50L), Math.max(50L, periodTicks * 50L), TimeUnit.MILLISECONDS);
                return () -> cancelScheduled(scheduled);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        Object bukkitTask = invokeLegacyTimer("runTaskTimerAsynchronously", plug, task, delayTicks, periodTicks);
        return () -> cancelBukkitTask(bukkitTask);
    }

    public static void runAtEntity(Plugin plug, Entity entity, Runnable task) {
        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_ENTITY_SCHED.invoke(entity);
                Method exec = sched.getClass().getMethod("execute", Plugin.class, Runnable.class, Runnable.class, long.class);
                exec.invoke(sched, plug, task, null, 1L);
                return;
            } catch (ReflectiveOperationException ignored) {
            }
        }
        invokeLegacyRunTask("runTask", plug, task);
    }

    public static Runnable runEntityTimer(Plugin plug, Entity entity, Consumer<Runnable> task, long delayTicks, long periodTicks) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        Runnable[] cancelRef = new Runnable[1];
        Runnable cancelHandle = () -> {
            if (cancelled.compareAndSet(false, true) && cancelRef[0] != null) {
                cancelRef[0].run();
            }
        };

        if (PAPER_SCHEDULERS) {
            try {
                Object sched = GET_ENTITY_SCHED.invoke(entity);
                Method rate = sched.getClass().getMethod("runAtFixedRate", Plugin.class, Consumer.class, Runnable.class, long.class, long.class);
                Object scheduled = rate.invoke(sched, plug, (Consumer<Object>) t -> {
                    if (cancelled.get()) {
                        cancelScheduled(t);
                        return;
                    }
                    task.accept(() -> {
                        cancelled.set(true);
                        cancelScheduled(t);
                    });
                }, null, Math.max(1L, delayTicks), Math.max(1L, periodTicks));
                cancelRef[0] = () -> cancelScheduled(scheduled);
                return cancelHandle;
            } catch (ReflectiveOperationException ignored) {
            }
        }

        Object bukkitTask = invokeLegacyTimer("runTaskTimer", plug, () -> {
            if (!cancelled.get()) {
                task.accept(cancelHandle);
            }
        }, delayTicks, periodTicks);
        cancelRef[0] = () -> cancelBukkitTask(bukkitTask);
        return cancelHandle;
    }

    public static void teleportAsync(Entity entity, Location loc) {
        PaperLib.teleportAsync(entity, loc);
    }

    private static void cancelScheduled(Object scheduledTask) {
        if (scheduledTask == null) return;
        try {
            scheduledTask.getClass().getMethod("cancel").invoke(scheduledTask);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static void cancelBukkitTask(Object bukkitTask) {
        if (bukkitTask == null) return;
        try {
            bukkitTask.getClass().getMethod("cancel").invoke(bukkitTask);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static void invokeLegacyRunTask(String methodName, Plugin plug, Runnable task) {
        try {
            Object sched = Bukkit.class.getMethod("getScheduler").invoke(null);
            sched.getClass().getMethod(methodName, Plugin.class, Runnable.class).invoke(sched, plug, task);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static void invokeLegacyLater(String methodName, Plugin plug, Runnable task, long delayTicks) {
        try {
            Object sched = Bukkit.class.getMethod("getScheduler").invoke(null);
            sched.getClass().getMethod(methodName, Plugin.class, Runnable.class, long.class).invoke(sched, plug, task, delayTicks);
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static Object invokeLegacyTimer(String methodName, Plugin plug, Runnable task, long delayTicks, long periodTicks) {
        try {
            Object sched = Bukkit.class.getMethod("getScheduler").invoke(null);
            return sched.getClass().getMethod(methodName, Plugin.class, Runnable.class, long.class, long.class)
                    .invoke(sched, plug, task, delayTicks, periodTicks);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
