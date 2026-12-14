package com.example.restockstorage;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Vault;
import org.bukkit.block.data.BlockData;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public class RestockStorage extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private volatile long cooldownMillis;
    private volatile String cooldownStr;
    private final Map<Location, UUID> activeOpener = new ConcurrentHashMap<>();
    private final Map<Location, Map<UUID, Long>> playerCooldowns = new ConcurrentHashMap<>();
    private boolean isFoliaOrRegionScheduler = false;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        cooldownStr = getConfig().getString("cooldown", "1min");
        cooldownMillis = parseTimeToMillis(cooldownStr);
        if (cooldownMillis <= 0) {
            cooldownMillis = 60_000L;
            cooldownStr = "1min";
        }

        try {
            Bukkit.class.getMethod("getRegionScheduler");
            isFoliaOrRegionScheduler = true;
        } catch (NoSuchMethodException ignored) {
            isFoliaOrRegionScheduler = false;
        }

        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("restock") != null) {
            getCommand("restock").setExecutor(this);
            getCommand("restock").setTabCompleter(this);
        } else {
            getLogger().severe("Команда 'restock' не найдена в plugin.yml!");
        }

        getLogger().info("RestockStorage запущен (RegionScheduler: " + isFoliaOrRegionScheduler + ")");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVaultInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.getHand() != EquipmentSlot.HAND) return;

        Block block = event.getClickedBlock();
        if (block == null || block.getType() != Material.VAULT) return;

        ItemStack item = event.getItem();
        if (item == null) return;

        Material itemType = item.getType();
        if (itemType != Material.TRIAL_KEY && itemType != Material.OMINOUS_TRIAL_KEY) return;

        Location loc = block.getLocation().toBlockLocation();
        UUID playerUuid = event.getPlayer().getUniqueId();

        Map<UUID, Long> perVault = playerCooldowns.get(loc);
        if (perVault != null && perVault.containsKey(playerUuid)) return;

        if (activeOpener.putIfAbsent(loc, playerUuid) == null) {
            runAtLocationLater(loc, 2L, () -> watchEjectingPhase(loc, playerUuid, false, 0));
        }
    }

    private void watchEjectingPhase(Location loc, UUID playerUuid, boolean wasEjecting, int attempts) {
        if (attempts > 400) {
            activeOpener.remove(loc, playerUuid);
            return;
        }

        Block block = loc.getBlock();
        if (block.getType() != Material.VAULT) {
            activeOpener.remove(loc, playerUuid);
            return;
        }

        BlockData data = block.getBlockData();
        if (data instanceof org.bukkit.block.data.type.Vault vaultData) {
            org.bukkit.block.data.type.Vault.State state = vaultData.getVaultState();

            if (state == org.bukkit.block.data.type.Vault.State.UNLOCKING
                    || state == org.bukkit.block.data.type.Vault.State.EJECTING) {
                runAtLocationLater(loc, 5L, () -> watchEjectingPhase(loc, playerUuid, true, attempts + 1));
                return;
            }

            if (wasEjecting) {
                activeOpener.remove(loc, playerUuid);
                startPlayerCooldown(loc, playerUuid);
                return;
            }
        }

        BlockState tileState = block.getState();
        if (tileState instanceof Vault vaultTile && vaultTile.getRewardedPlayers().contains(playerUuid)) {
            activeOpener.remove(loc, playerUuid);
            startPlayerCooldown(loc, playerUuid);
            return;
        }

        activeOpener.remove(loc, playerUuid);
    }

    private void startPlayerCooldown(Location loc, UUID playerUuid) {
        playerCooldowns.computeIfAbsent(loc, k -> new ConcurrentHashMap<>())
                .put(playerUuid, System.currentTimeMillis());
        pollPlayerCooldown(loc, playerUuid);
    }

    private void pollPlayerCooldown(Location loc, UUID playerUuid) {
        Map<UUID, Long> perVault = playerCooldowns.get(loc);
        if (perVault == null) return;

        Long closedAt = perVault.get(playerUuid);
        if (closedAt == null) return;

        long elapsed = System.currentTimeMillis() - closedAt;
        long targetCooldown = cooldownMillis;

        if (elapsed >= targetCooldown) {
            if (perVault.remove(playerUuid) != null) {
                if (perVault.isEmpty()) {
                    playerCooldowns.remove(loc, perVault);
                }
                resetVaultForPlayer(loc.getBlock(), playerUuid);
            }
            return;
        }

        long remainingMillis = targetCooldown - elapsed;
        long nextCheckTicks = Math.max(1L, Math.min(5L, remainingMillis / 50L));
        runAtLocationLater(loc, nextCheckTicks, () -> pollPlayerCooldown(loc, playerUuid));
    }

    private void resetVaultForPlayer(Block block, UUID playerUuid) {
        if (block.getType() != Material.VAULT) return;
        BlockState state = block.getState();
        if (state instanceof Vault vaultState) {
            vaultState.removeRewardedPlayer(playerUuid);
            vaultState.update(true, false);
        }
    }

    private void resetVaultAll(Block block) {
        if (block.getType() != Material.VAULT) return;
        BlockState state = block.getState();
        if (state instanceof Vault vaultState) {
            List<UUID> rewarded = new ArrayList<>(vaultState.getRewardedPlayers());
            for (UUID uuid : rewarded) {
                vaultState.removeRewardedPlayer(uuid);
            }
            vaultState.update(true, false);
        }
    }

    private void runAtLocationLater(Location loc, long delayTicks, Runnable task) {
        if (isFoliaOrRegionScheduler) {
            try {
                Object regionScheduler = Bukkit.class.getMethod("getRegionScheduler").invoke(null);
                Method runDelayed = regionScheduler.getClass().getMethod(
                        "runDelayed", Plugin.class, Location.class, Consumer.class, long.class
                );
                Consumer<Object> consumer = scheduledTask -> task.run();
                runDelayed.invoke(regionScheduler, this, loc, consumer, Math.max(1L, delayTicks));
                return;
            } catch (Exception ignored) {
            }
        }
        Bukkit.getScheduler().runTaskLater(this, task, Math.max(1L, delayTicks));
    }

    private long parseTimeToMillis(String input) {
        try {
            if (input.endsWith("tick")) return Long.parseLong(input.replace("tick", "")) * 50L;
            if (input.endsWith("sec")) return Long.parseLong(input.replace("sec", "")) * 1000L;
            if (input.endsWith("min")) return Long.parseLong(input.replace("min", "")) * 60L * 1000L;
            if (input.endsWith("day")) return Long.parseLong(input.replace("day", "")) * 24L * 60L * 60L * 1000L;
            if (input.endsWith("week")) return Long.parseLong(input.replace("week", "")) * 7L * 24L * 60L * 60L * 1000L;
            if (input.endsWith("mon")) return Long.parseLong(input.replace("mon", "")) * 30L * 24L * 60L * 60L * 1000L;
        } catch (NumberFormatException e) {
            return -1;
        }
        return -1;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("restockstorage.admin")) {
            sender.sendMessage("§cУ вас нет прав на использование этой команды!");
            return true;
        }

        if (args.length == 0) {
            sender.sendMessage("§b[Vault time: " + cooldownStr + "] §eДоступные команды:\n" +
                    "§7/restock time <время> §8- Изменить время отката\n" +
                    "§7/restock storage §8- Обновить хранилище, на которое вы смотрите");
            return true;
        }

        if (args[0].equalsIgnoreCase("time")) {
            if (args.length < 2) {
                sender.sendMessage("§cИспользование: /restock time 1tick 1sec 1min 1day 1week 1mon");
                return true;
            }
            String input = args[1].toLowerCase();
            long parsedTime = parseTimeToMillis(input);
            if (parsedTime <= 0) {
                sender.sendMessage("§cОшибка: Неверный формат времени!");
                return true;
            }
            cooldownMillis = parsedTime;
            cooldownStr = input;
            getConfig().set("cooldown", input);
            saveConfig();

            for (Map.Entry<Location, Map<UUID, Long>> entry : playerCooldowns.entrySet()) {
                Location loc = entry.getKey();
                for (UUID uuid : new ArrayList<>(entry.getValue().keySet())) {
                    runAtLocationLater(loc, 1L, () -> pollPlayerCooldown(loc, uuid));
                }
            }

            sender.sendMessage("§bТекущее время перезарядки Vault: " + input);
            return true;
        }

        if (args[0].equalsIgnoreCase("storage")) {
            if (!(sender instanceof Player player)) {
                sender.sendMessage("§cТолько игрок может использовать данную команду!");
                return true;
            }

            runAtLocationLater(player.getLocation(), 1L, () -> {
                Block targetBlock = player.getTargetBlockExact(5);
                if (targetBlock == null || targetBlock.getType() != Material.VAULT) {
                    player.sendMessage("§cОшибка: Вы должны смотреть на Хранилище!");
                    return;
                }
                Location targetLoc = targetBlock.getLocation().toBlockLocation();
                activeOpener.remove(targetLoc);
                playerCooldowns.remove(targetLoc);
                resetVaultAll(targetBlock);
                player.sendMessage("§bVault обновлён");
            });
            return true;
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!sender.hasPermission("restockstorage.admin")) return Collections.emptyList();

        List<String> suggestions = new ArrayList<>();
        if (args.length == 1) {
            String current = args[0].toLowerCase();
            if ("time".startsWith(current)) suggestions.add("time");
            if ("storage".startsWith(current)) suggestions.add("storage");
        } else if (args.length == 2 && args[0].equalsIgnoreCase("time")) {
            suggestions.addAll(Arrays.asList("10sec", "1min", "30min", "1day", "1week"));
        }
        return suggestions;
    }
}