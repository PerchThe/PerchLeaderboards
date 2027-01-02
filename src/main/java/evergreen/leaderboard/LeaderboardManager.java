package evergreen.leaderboard;

import evergreen.Leaderboards;
import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class LeaderboardManager {

    private final Leaderboards plugin;
    private final Map<String, Leaderboard> leaderboards = new HashMap<>();

    // spacing between leaderboard update starts (in ticks)
    private static final long STAGGER_TICKS = 10L;

    // Matches DecentHolograms placeholders referencing a leaderboard name, e.g.
    // %perchlb_topname_cake-slices_2%, %perchlb_description_community%, %evergreenlb_topvalue_money_1%
    private static final Pattern HOLOGRAM_LB_PATTERN = Pattern.compile(
            "(?i)(?:perchlb|evergreenlb)_(?:topname|topvalue|topvalueformatted|description|progress|goal|percentage|playervalue|playerrank|threshold|thresholdmark)_([a-z0-9-]+)(?:[_%}]|$)"
    );

    public LeaderboardManager(Leaderboards plugin) {
        this.plugin = plugin;
    }

    public void loadLeaderboards() {

        leaderboards.values().forEach(Leaderboard::shutdown);
        leaderboards.clear();

        File folder = new File(plugin.getDataFolder(), "leaderboards");
        if (!folder.exists()) folder.mkdirs();

        File[] files = folder.listFiles((dir, name) -> name.endsWith(".yml"));
        if (files == null) return;

        Arrays.sort(files, Comparator.comparing(File::getName));

        int index = 0;

        for (File file : files) {

            String name = file.getName().replace(".yml", "").toLowerCase();
            YamlConfiguration config = YamlConfiguration.loadConfiguration(file);

            String type = config.getString("type", "simple").toLowerCase();

            long staggerDelay = index * STAGGER_TICKS;

            if (type.equals("simple")) {

                if (!config.contains("tasks")) {
                    plugin.getLogger().warning("Simple leaderboard '" + name + "' has no tasks section.");
                    continue;
                }

                List<Map<?, ?>> taskMaps = config.getMapList("tasks");

                if (taskMaps.isEmpty()) {
                    plugin.getLogger().warning("Simple leaderboard '" + name + "' has empty tasks list.");
                    continue;
                }

                Map<?, ?> task = taskMaps.get(0);

                String placeholder = String.valueOf(task.get("placeholder"));
                String taskDescription = String.valueOf(task.get("description"));

                int update = config.getInt("update-interval", 30);
                int save = config.getInt("save-interval", 300);

                SimpleLeaderboard lb = new SimpleLeaderboard(
                        name,
                        taskDescription,
                        placeholder,
                        update,
                        save,
                        staggerDelay
                );
                lb.setScoreFormat(config.getString("format", null));
                lb.setCustomWarpLocation(readWarpLocation(config));
                leaderboards.put(name, lb);
            }

            else if (type.equals("timed")) {

                if (!config.contains("tasks")) {
                    plugin.getLogger().warning("Timed leaderboard '" + name + "' has no tasks section.");
                    continue;
                }

                List<TimedTask> tasks = new ArrayList<>();

                for (Map<?, ?> map : config.getMapList("tasks")) {

                    if (!map.containsKey("placeholder") || !map.containsKey("description")) {
                        plugin.getLogger().warning("Invalid task in leaderboard '" + name + "'");
                        continue;
                    }

                    tasks.add(new TimedTask(
                            map.get("placeholder").toString(),
                            map.get("description").toString(),
                            0, // no goal for timed lb
                            0 // also no threshold
                    ));
                }

                if (tasks.isEmpty()) {
                    plugin.getLogger().warning("Timed leaderboard '" + name + "' has no valid tasks.");
                    continue;
                }

                Map<Integer, List<String>> rewards = new HashMap<>();

                if (config.contains("rewards")) {

                    for (String key : config.getConfigurationSection("rewards").getKeys(false)) {

                        try {
                            int position = Integer.parseInt(key);
                            List<String> commands = config.getStringList("rewards." + key);

                            if (!commands.isEmpty()) {
                                rewards.put(position, commands);
                            }

                        } catch (NumberFormatException e) {
                            plugin.getLogger().warning("Invalid reward position '" + key + "' in leaderboard '" + name + "'");
                        }
                    }
                }

                String cron = config.getString("cron", "0 0 0 1 * ?");
                int update = config.getInt("update-interval", 30);
                int save = config.getInt("save-interval", 300);

                TimedLeaderboard lb = new TimedLeaderboard(
                        name,
                        tasks,
                        rewards,
                        cron,
                        update,
                        save,
                        staggerDelay
                );
                lb.setScoreFormat(config.getString("format", null));
                lb.setCustomWarpLocation(readWarpLocation(config));
                leaderboards.put(name, lb);
            }

            else if (type.equals("community")) {

                if (!config.contains("tasks")) {
                    plugin.getLogger().warning("Community leaderboard '" + name + "' has no tasks section.");
                    continue;
                }

                List<TimedTask> tasks = new ArrayList<>();

                for (Map<?, ?> map : config.getMapList("tasks")) {

                    if (!map.containsKey("placeholder") || !map.containsKey("description")) {
                        plugin.getLogger().warning("Invalid task in leaderboard '" + name + "'");
                        continue;
                    }

                    double goal = 100;

                    if (map.containsKey("goal")) {
                        try {
                            goal = Double.parseDouble(map.get("goal").toString());
                        } catch (Exception ignored) {}
                    }

                    double threshold = 1;

                    if (map.containsKey("threshold")) {
                        try {
                            threshold = Double.parseDouble(map.get("threshold").toString());
                        } catch (Exception ignored) {}
                    }

                    tasks.add(new TimedTask(
                            map.get("placeholder").toString(),
                            map.get("description").toString(),
                            goal,
                            threshold
                    ));
                }

                if (tasks.isEmpty()) {
                    plugin.getLogger().warning("Community leaderboard '" + name + "' has no valid tasks.");
                    continue;
                }

                List<String> rewards = config.getStringList("rewards");

                String cron = config.getString("cron", "0 0 0 1 * ?");
                int update = config.getInt("update-interval", 30);
                int save = config.getInt("save-interval", 300);

                CommunityLeaderboard lb = new CommunityLeaderboard(
                        name,
                        tasks,
                        rewards,
                        cron,
                        update,
                        save,
                        staggerDelay
                );
                lb.setScoreFormat(config.getString("format", null));
                lb.setCustomWarpLocation(readWarpLocation(config));
                leaderboards.put(name, lb);
            }

            else {
                plugin.getLogger().warning("Unknown leaderboard type '" + type + "' in " + name);
            }

            index++;
        }

        scanDecentHologramsLocations();
    }

    private Location readWarpLocation(YamlConfiguration config) {
        ConfigurationSection sec = config.getConfigurationSection("warp");
        if (sec == null) return null;
        String worldName = sec.getString("world");
        if (worldName == null || worldName.isBlank()) return null;
        World world = Bukkit.getWorld(worldName);
        if (world == null) return null;
        double x = sec.getDouble("x");
        double y = sec.getDouble("y");
        double z = sec.getDouble("z");
        float yaw = (float) sec.getDouble("yaw", 0.0);
        float pitch = (float) sec.getDouble("pitch", 0.0);
        return new Location(world, x, y, z, yaw, pitch);
    }

    public boolean saveCustomWarpLocation(Leaderboard lb, Location loc) {
        if (lb == null) return false;
        File file = new File(new File(plugin.getDataFolder(), "leaderboards"), lb.getName() + ".yml");
        if (!file.exists()) return false;
        YamlConfiguration config = YamlConfiguration.loadConfiguration(file);
        if (loc == null) {
            config.set("warp", null);
            lb.setCustomWarpLocation(null);
        } else {
            config.set("warp.world", loc.getWorld().getName());
            config.set("warp.x", Math.round(loc.getX() * 100.0) / 100.0);
            config.set("warp.y", Math.round(loc.getY() * 100.0) / 100.0);
            config.set("warp.z", Math.round(loc.getZ() * 100.0) / 100.0);
            config.set("warp.yaw", Math.round(loc.getYaw() * 10.0) / 10.0);
            config.set("warp.pitch", Math.round(loc.getPitch() * 10.0) / 10.0);
            lb.setCustomWarpLocation(loc.clone());
        }
        try {
            config.save(file);
            return true;
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save warp for leaderboard '" + lb.getName() + "': " + e.getMessage());
            return false;
        }
    }

    private void scanDecentHologramsLocations() {
        File pluginsDir = plugin.getDataFolder().getParentFile();
        if (pluginsDir == null) return;
        File holoDir = new File(new File(pluginsDir, "DecentHolograms"), "holograms");
        if (!holoDir.isDirectory()) return;

        File[] files = holoDir.listFiles((dir, name) -> name.endsWith(".yml"));
        if (files == null) return;

        int linked = 0;
        for (File f : files) {
            try {
                String content = Files.readString(f.toPath());
                Location holoLoc = parseDecentHologramLocation(content);
                if (holoLoc == null) continue;

                Set<String> matchedLbs = new HashSet<>();
                Matcher m = HOLOGRAM_LB_PATTERN.matcher(content);
                while (m.find()) {
                    String candidate = m.group(1).toLowerCase(Locale.ROOT);
                    if (leaderboards.containsKey(candidate)) {
                        matchedLbs.add(candidate);
                    }
                }
                for (String lbName : matchedLbs) {
                    Leaderboard lb = leaderboards.get(lbName);
                    if (lb != null && lb.getHologramLocation() == null) {
                        lb.setHologramLocation(holoLoc);
                        linked++;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (linked > 0) {
            plugin.getLogger().info("Linked " + linked + " physical leaderboard hologram location(s) from DecentHolograms.");
        }
    }

    private Location parseDecentHologramLocation(String content) {
        for (String line : content.split("\n")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("location:")) continue;
            String raw = trimmed.substring("location:".length()).trim();
            if ((raw.startsWith("'") && raw.endsWith("'")) || (raw.startsWith("\"") && raw.endsWith("\""))) {
                raw = raw.substring(1, raw.length() - 1);
            }
            String[] parts = raw.split(":");
            if (parts.length < 4) return null;
            World world = Bukkit.getWorld(parts[0]);
            if (world == null) return null;
            try {
                double x = Double.parseDouble(parts[1]);
                double y = Double.parseDouble(parts[2]);
                double z = Double.parseDouble(parts[3]);
                return new Location(world, x, y, z);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public Location resolveVisitLocation(Leaderboard lb) {
        if (lb == null) return null;
        if (lb.getCustomWarpLocation() != null && lb.getCustomWarpLocation().getWorld() != null) {
            return lb.getCustomWarpLocation().clone();
        }
        Location cached = lb.getCachedSafeVisitLocation();
        if (cached != null && cached.getWorld() != null) {
            return cached.clone();
        }
        Location holo = lb.getHologramLocation();
        if (holo == null || holo.getWorld() == null) return null;

        Location safe = findSafeLocationFacingHologram(holo);
        if (safe != null) {
            lb.setCachedSafeVisitLocation(safe);
            return safe.clone();
        }
        return null;
    }

    private Location findSafeLocationFacingHologram(Location holo) {
        World world = holo.getWorld();
        if (world == null) return null;

        double hx = holo.getX();
        double hy = holo.getY();
        double hz = holo.getZ();
        int baseY = (int) Math.floor(hy);

        Location bestWithLos = null;
        double bestLosScore = Double.MAX_VALUE;
        Location bestFallback = null;
        double bestFallbackScore = Double.MAX_VALUE;

        double[] radii = {3.2, 2.5, 4.0, 5.0, 1.8};
        int angles = 16;

        for (double r : radii) {
            for (int a = 0; a < angles; a++) {
                double theta = (2.0 * Math.PI * a) / angles;
                int bx = (int) Math.floor(hx + Math.cos(theta) * r);
                int bz = (int) Math.floor(hz + Math.sin(theta) * r);

                for (int dy = 1; dy >= -9; dy--) {
                    int by = baseY + dy;
                    if (by <= world.getMinHeight() + 1 || by >= world.getMaxHeight() - 2) continue;

                    Block ground = world.getBlockAt(bx, by - 1, bz);
                    Block feet = world.getBlockAt(bx, by, bz);
                    Block head = world.getBlockAt(bx, by + 1, bz);

                    if (!isSafeGround(ground) || !isSafePassable(feet) || !isSafePassable(head)) continue;

                    double px = bx + 0.5;
                    double py = by;
                    double pz = bz + 0.5;

                    double targetY = hy - 1.4;
                    double dx = hx - px;
                    double dz = hz - pz;
                    double horizDist = Math.hypot(dx, dz);
                    double dyEye = targetY - (py + 1.62);

                    float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
                    float pitch = (float) Math.max(-35.0, Math.min(35.0, -Math.toDegrees(Math.atan2(dyEye, Math.max(0.1, horizDist)))));

                    Location candidate = new Location(world, px, py, pz, yaw, pitch);
                    double score = Math.abs(horizDist - 3.2) + Math.abs(dyEye) * 0.4;

                    boolean hasLos = hasClearLineOfSight(world, px, py + 1.62, pz, hx, targetY, hz);
                    if (hasLos) {
                        if (score < bestLosScore) {
                            bestLosScore = score;
                            bestWithLos = candidate;
                        }
                    } else if (score < bestFallbackScore) {
                        bestFallbackScore = score;
                        bestFallback = candidate;
                    }
                    break;
                }
            }
            if (bestWithLos != null && bestLosScore < 1.5) break;
        }

        return bestWithLos != null ? bestWithLos : bestFallback;
    }

    private boolean hasClearLineOfSight(World world, double x1, double y1, double z1, double x2, double y2, double z2) {
        Vector dir = new Vector(x2 - x1, y2 - y1, z2 - z1);
        double dist = dir.length();
        if (dist < 0.2) return true;
        RayTraceResult hit = world.rayTraceBlocks(new Location(world, x1, y1, z1), dir.normalize(), Math.max(0.1, dist - 0.5), FluidCollisionMode.NEVER, true);
        return hit == null;
    }

    private boolean isSafeGround(Block block) {
        Material m = block.getType();
        if (!m.isSolid()) return false;
        return !isHazard(m);
    }

    private boolean isSafePassable(Block block) {
        Material m = block.getType();
        if (block.isLiquid() || isHazard(m)) return false;
        return block.isPassable();
    }

    private boolean isHazard(Material m) {
        return switch (m) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, SWEET_BERRY_BUSH,
                 CAMPFIRE, SOUL_CAMPFIRE, POWDER_SNOW, COBWEB, POINTED_DRIPSTONE, WITHER_ROSE -> true;
            default -> false;
        };
    }

    public Leaderboard getLeaderboard(String name) {
        return leaderboards.get(name.toLowerCase());
    }

    public Collection<Leaderboard> getLeaderboards() {
        return leaderboards.values();
    }

    public Collection<String> getLeaderboardNames() {
        return leaderboards.keySet();
    }

    public void shutdown() {
        leaderboards.values().forEach(Leaderboard::shutdown);
    }

    public void reload() {
        shutdown();
        loadLeaderboards();
        if (plugin.getPodiumHeadManager() != null) {
            plugin.getPodiumHeadManager().load();
        }
    }
}
