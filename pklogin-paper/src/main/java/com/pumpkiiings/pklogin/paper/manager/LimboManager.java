package com.pumpkiiings.pklogin.paper.manager;

import com.pumpkiiings.pklogin.common.settings.Settings;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class LimboManager {

    /** Speed that immobilises a player; not configurable, anything else lets them move. */
    private static final float FROZEN_SPEED = 0.0f;

    private static final String SPAWN_FILE = "spawn.yml";
    private static final String LAST_LOCATIONS_FILE = "last-locations.yml";
    private static final Object FILE_LOCK = new Object();

    private static final class SavedLocation {
        private final String worldName;
        private final double x;
        private final double y;
        private final double z;
        private final float yaw;
        private final float pitch;

        private SavedLocation(String worldName, double x, double y, double z, float yaw, float pitch) {
            this.worldName = worldName;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
        }

        private static SavedLocation fromLocation(Location loc) {
            if (loc == null || loc.getWorld() == null) return null;
            return new SavedLocation(loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(),
                    loc.getYaw(), loc.getPitch());
        }

        private static SavedLocation fromSection(ConfigurationSection section) {
            if (section == null) return null;
            String world = section.getString("world");
            if (world == null || world.isEmpty()) return null;
            return new SavedLocation(
                    world,
                    section.getDouble("x"),
                    section.getDouble("y"),
                    section.getDouble("z"),
                    (float) section.getDouble("yaw"),
                    (float) section.getDouble("pitch")
            );
        }

        private void writeTo(ConfigurationSection section) {
            section.set("world", worldName);
            section.set("x", x);
            section.set("y", y);
            section.set("z", z);
            section.set("yaw", (double) yaw);
            section.set("pitch", (double) pitch);
        }

        private Location toBukkitLocation() {
            World world = Bukkit.getWorld(worldName);
            return world == null ? null : new Location(world, x, y, z, yaw, pitch);
        }
    }

    private static final Map<UUID, SavedLocation> lastLocations = new ConcurrentHashMap<>();
    private static final Map<UUID, ItemStack[]> savedInventories = new ConcurrentHashMap<>();
    private static final Map<UUID, ItemStack[]> savedArmor = new ConcurrentHashMap<>();

    private static volatile SavedLocation cachedSpawn;
    private static volatile boolean spawnLoaded;
    private static volatile File dataFolder;

    /** Loads the configured login spawn and any pending pre-login locations from disk. */
    public static void init(JavaPlugin plugin) {
        dataFolder = plugin.getDataFolder();
        loadSpawn(plugin);
        loadLastLocations(plugin);
    }

    /** Refreshes the cached login spawn from {@code spawn.yml}. */
    public static void reload(JavaPlugin plugin) {
        dataFolder = plugin.getDataFolder();
        loadSpawn(plugin);
    }

    /** Saves and caches the pre-login spawn location ({@code /pklogin setspawn}). */
    public static boolean setSpawn(JavaPlugin plugin, Location location) {
        if (location == null || location.getWorld() == null) return false;
        dataFolder = plugin.getDataFolder();
        cachedSpawn = SavedLocation.fromLocation(location);
        spawnLoaded = true;

        synchronized (FILE_LOCK) {
            File file = new File(plugin.getDataFolder(), SPAWN_FILE);
            YamlConfiguration config = file.exists() ? YamlConfiguration.loadConfiguration(file) : new YamlConfiguration();
            config.set("spawn", location.clone());
            try {
                config.save(file);
                return true;
            } catch (IOException e) {
                e.printStackTrace();
                return false;
            }
        }
    }

    /** Saves an authenticated player's disconnect location so their next login restores it. */
    public static void saveDisconnectLocation(JavaPlugin plugin, Player player) {
        dataFolder = plugin.getDataFolder();
        if (!Settings.TELEPORT_LAST_LOCATION.asBoolean()) return;

        SavedLocation saved = SavedLocation.fromLocation(player.getLocation());
        if (saved == null) return;

        lastLocations.put(player.getUniqueId(), saved);
        syncLastLocationAsync(plugin, player.getUniqueId());
    }

    public static void teleportToSpawn(JavaPlugin plugin, Player player) {
        dataFolder = plugin.getDataFolder();

        if (Settings.TELEPORT_LAST_LOCATION.asBoolean()) {
            // Keep an already-stored location if the player disconnected before
            // authenticating on a previous attempt, so spawn.yml never overwrites
            // their real world position.
            if (!lastLocations.containsKey(player.getUniqueId())) {
                SavedLocation saved = SavedLocation.fromLocation(player.getLocation());
                if (saved != null) {
                    lastLocations.put(player.getUniqueId(), saved);
                    syncLastLocationAsync(plugin, player.getUniqueId());
                }
            }
        }

        if (!spawnLoaded) {
            loadSpawn(plugin);
        }

        SavedLocation spawn = cachedSpawn;
        Location spawnLoc = spawn != null ? spawn.toBukkitLocation() : null;
        if (spawnLoc != null) {
            player.teleportAsync(spawnLoc);
            return;
        }

        // Fallback to world spawn if spawn.yml does not exist or its world is unavailable
        player.teleportAsync(player.getWorld().getSpawnLocation());
    }

    public static void restoreLastLocation(Player player) {
        restoreLastLocation(null, player);
    }

    public static void restoreLastLocation(JavaPlugin plugin, Player player) {
        SavedLocation saved = lastLocations.remove(player.getUniqueId());
        if (saved == null) return;

        if (plugin != null) {
            syncLastLocationAsync(plugin, player.getUniqueId());
        } else {
            syncLastLocationEntry(player.getUniqueId());
        }

        if (Settings.TELEPORT_LAST_LOCATION.asBoolean()) {
            Location loc = saved.toBukkitLocation();
            if (loc != null) {
                Location current = player.getLocation();
                if (current.getWorld() != null && current.getWorld().equals(loc.getWorld())
                        && current.distanceSquared(loc) < 0.25) {
                    return;
                }
                player.teleportAsync(loc);
            }
        }
    }

    /**
     * Takes a player out of limbo after a successful authentication.
     *
     * <p>Callers must use this instead of calling {@link #removeLimboState} and
     * {@link #restoreLastLocation} themselves: the stored location has to be read
     * before the limbo state is torn down, and getting that order wrong silently
     * drops the player wherever the safe-spawn teleport left them.</p>
     */
    public static void leaveLimbo(JavaPlugin plugin, Player player) {
        restoreLastLocation(plugin, player);
        removeLimboState(plugin, player);
    }

    /**
     * Restores limbo-held inventory/effects for a player who left without
     * authenticating, while keeping any saved pre-login location intact so
     * their real disconnect position is not overwritten by the login spawn.
     */
    public static void discard(JavaPlugin plugin, Player player) {
        removeLimboState(plugin, player);
    }

    private static void loadSpawn(JavaPlugin plugin) {
        synchronized (FILE_LOCK) {
            File file = new File(plugin.getDataFolder(), SPAWN_FILE);
            if (!file.exists()) {
                cachedSpawn = null;
                spawnLoaded = true;
                return;
            }
            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
            SavedLocation loaded = null;
            try {
                Location loc = config.getLocation("spawn");
                if (loc != null) {
                    loaded = SavedLocation.fromLocation(loc);
                }
            } catch (Exception ignored) {
                // World may not be loaded yet; fall through to section fields if present.
            }
            if (loaded == null && config.isConfigurationSection("spawn")) {
                loaded = SavedLocation.fromSection(config.getConfigurationSection("spawn"));
            }
            cachedSpawn = loaded;
            spawnLoaded = true;
        }
    }

    private static void loadLastLocations(JavaPlugin plugin) {
        synchronized (FILE_LOCK) {
            File file = new File(plugin.getDataFolder(), LAST_LOCATIONS_FILE);
            if (!file.exists()) return;
            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
            for (String key : config.getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    SavedLocation saved = SavedLocation.fromSection(config.getConfigurationSection(key));
                    if (saved != null) {
                        lastLocations.put(uuid, saved);
                    }
                } catch (IllegalArgumentException ignored) {}
            }
        }
    }

    private static void syncLastLocationAsync(JavaPlugin plugin, UUID uuid) {
        Bukkit.getAsyncScheduler().runNow(plugin, task -> syncLastLocationEntry(uuid));
    }

    private static void syncLastLocationEntry(UUID uuid) {
        File folder = dataFolder;
        if (folder == null) return;

        synchronized (FILE_LOCK) {
            File file = new File(folder, LAST_LOCATIONS_FILE);
            SavedLocation current = lastLocations.get(uuid);
            if (current == null && !file.exists()) return;

            YamlConfiguration config = file.exists() ? YamlConfiguration.loadConfiguration(file) : new YamlConfiguration();
            String key = uuid.toString();
            if (current == null) {
                config.set(key, null);
            } else {
                ConfigurationSection section = config.getConfigurationSection(key);
                if (section == null) {
                    section = config.createSection(key);
                }
                current.writeTo(section);
            }
            try {
                if (config.getKeys(false).isEmpty()) {
                    if (file.exists()) file.delete();
                } else {
                    config.save(file);
                }
            } catch (IOException ignored) {}
        }
    }

    public static void applyLimboState(JavaPlugin plugin, Player player) {
        if (Settings.LIMBO_BLINDNESS_EFFECT.asBoolean()) {
            player.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, Integer.MAX_VALUE, 0, false, false));
        }

        if (Settings.LIMBO_BLOCK_WALK.asBoolean()) {
            player.setWalkSpeed(FROZEN_SPEED);
            player.setFlySpeed(FROZEN_SPEED);
        }

        if (Settings.LIMBO_HIDE_INVENTORY.asBoolean()) {
            savedInventories.put(player.getUniqueId(), player.getInventory().getContents());
            savedArmor.put(player.getUniqueId(), player.getInventory().getArmorContents());
            player.getInventory().clear();
            player.getInventory().setArmorContents(null);
        }

        if (Settings.LIMBO_HIDE_PLAYERS.asBoolean()) {
            for (Player p : org.bukkit.Bukkit.getOnlinePlayers()) {
                player.hidePlayer(plugin, p);
                p.hidePlayer(plugin, player);
            }
        }
    }

    public static void removeLimboState(JavaPlugin plugin, Player player) {
        player.removePotionEffect(PotionEffectType.BLINDNESS);

        if (Settings.LIMBO_BLOCK_WALK.asBoolean()) {
            player.setWalkSpeed(Settings.LIMBO_RESTORE_WALK_SPEED.asFloat());
            player.setFlySpeed(Settings.LIMBO_RESTORE_FLY_SPEED.asFloat());
        }

        if (Settings.LIMBO_HIDE_INVENTORY.asBoolean()) {
            ItemStack[] contents = savedInventories.remove(player.getUniqueId());
            ItemStack[] armor = savedArmor.remove(player.getUniqueId());
            if (contents != null) player.getInventory().setContents(contents);
            if (armor != null) player.getInventory().setArmorContents(armor);
        }

        if (Settings.LIMBO_HIDE_PLAYERS.asBoolean()) {
            for (Player p : org.bukkit.Bukkit.getOnlinePlayers()) {
                player.showPlayer(plugin, p);
                p.showPlayer(plugin, player);
            }
        }
    }
}
