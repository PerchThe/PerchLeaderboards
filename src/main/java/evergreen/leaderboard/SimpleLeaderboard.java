package evergreen.leaderboard;

import me.clip.placeholderapi.PlaceholderAPI;
import evergreen.Leaderboards;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class SimpleLeaderboard extends Leaderboard {

    private static final int CACHE_LIMIT = 100;

    private final String placeholder;
    private final int updateInterval;
    private final int saveInterval;
    private final long startDelay;

    private final Map<UUID, Double> values = new ConcurrentHashMap<>();
    private volatile List<Map.Entry<UUID, Double>> cachedTop = new ArrayList<>();
    private volatile Map<UUID, Integer> cachedRanks = Collections.emptyMap();
    private volatile boolean dirty = false;
    private volatile boolean updating = false;

    private final File dataFile;

    private BukkitTask updateTask;
    private BukkitTask saveTask;
    private volatile BukkitTask activeBatchTask;

    public SimpleLeaderboard(String name,
                             String description,
                             String placeholder,
                             int updateInterval,
                             int saveInterval,
                             long startDelay) {

        super(name, "simple", description);

        this.placeholder = placeholder;
        this.updateInterval = updateInterval;
        this.saveInterval = saveInterval;
        this.startDelay = startDelay;

        this.dataFile = new File(
                Leaderboards.getInstance().getDataFolder(),
                "data/" + name + ".yml"
        );

        load();
        rebuildCache();
        startTasks();
    }

    @Override
    public String getPlaceholder() { return placeholder; }

    @Override
    public UUID getTopUuid(int pos) {
        if (pos <= 0 || pos > cachedTop.size()) return null;
        return cachedTop.get(pos - 1).getKey();
    }

    @Override
    public String getTopName(int pos) {
        if (pos <= 0 || pos > cachedTop.size()) return "";
        return Bukkit.getOfflinePlayer(
                cachedTop.get(pos - 1).getKey()
        ).getName();
    }

    @Override
    public String getTopValue(int pos) {
        if (pos <= 0 || pos > cachedTop.size()) return "";
        return String.valueOf(cachedTop.get(pos - 1).getValue());
    }

    @Override
    public double getPlayerValue(UUID uuid) {
        return values.getOrDefault(uuid, 0.0);
    }

    @Override
    public int getPlayerRank(UUID uuid) {
        return cachedRanks.getOrDefault(uuid, -1);
    }

    private void startTasks() {

        updateTask = Bukkit.getScheduler().runTaskTimer(
                Leaderboards.getInstance(),
                this::updateSync,
                20L + startDelay,
                updateInterval * 20L
        );

        saveTask = Bukkit.getScheduler().runTaskTimerAsynchronously(
                Leaderboards.getInstance(),
                this::saveAsync,
                saveInterval * 20L,
                saveInterval * 20L
        );
    }

    private void updateSync() {

        if (updating) return;
        updating = true;

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (players.isEmpty()) {
            updating = false;
            return;
        }

        final int batchSize = 10;

        activeBatchTask = new BukkitRunnable() {

            int index = 0;
            boolean changed = false;

            @Override
            public void run() {
                if (!Leaderboards.getInstance().isEnabled()) {
                    updating = false;
                    activeBatchTask = null;
                    cancel();
                    return;
                }

                int processed = 0;

                while (index < players.size() && processed < batchSize) {

                    Player player = players.get(index++);
                    processed++;

                    if (player == null || !player.isOnline()) continue;

                    if (player.hasPermission("evergreen.leaderboards.ignore") || player.hasPermission("perchlb.ignore")) {
                        continue;
                    }

                    String result =
                            PlaceholderAPI.setPlaceholders(player, placeholder);

                    double value;
                    try {
                        value = Double.parseDouble(result.replace(",", ""));
                    } catch (Exception e) {
                        continue;
                    }
                    if (!Double.isFinite(value)) continue;

                    UUID uuid = player.getUniqueId();
                    Double old = values.get(uuid);

                    if (old == null || Double.compare(old, value) != 0) {
                        values.put(uuid, value);
                        changed = true;
                    }
                }

                if (index >= players.size()) {

                    if (changed) {
                        rebuildCache();
                        dirty = true;
                    }

                    updating = false;
                    activeBatchTask = null;
                    cancel();
                }
            }

        }.runTaskTimer(Leaderboards.getInstance(), 0L, 1L);
    }

    private void rebuildCache() {
        List<Map.Entry<UUID, Double>> sorted = values.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue() > 0)
                .sorted(Map.Entry.<UUID, Double>comparingByValue().reversed())
                .collect(Collectors.toList());

        cachedTop = sorted.size() > CACHE_LIMIT
                ? new ArrayList<>(sorted.subList(0, CACHE_LIMIT))
                : sorted;

        Map<UUID, Integer> ranks = new HashMap<>(sorted.size());
        int rank = 1;
        for (Map.Entry<UUID, Double> entry : sorted) {
            ranks.put(entry.getKey(), rank++);
        }
        cachedRanks = ranks;
        notifyPodiumHeads();
    }

    private void load() {
        if (!dataFile.exists()) return;

        YamlConfiguration config = YamlConfiguration.loadConfiguration(dataFile);

        for (String key : config.getKeys(false)) {
            values.put(UUID.fromString(key), config.getDouble(key));
        }
    }

    private void saveAsync() {
        if (!dirty) return;
        dirty = false;

        YamlConfiguration config = new YamlConfiguration();
        values.forEach((u,v) -> config.set(u.toString(), v));

        try { config.save(dataFile); }
        catch (IOException e) { e.printStackTrace(); }
    }

    @Override
    public void shutdown() {

        if (updateTask != null) updateTask.cancel();
        if (saveTask != null) saveTask.cancel();
        if (activeBatchTask != null) {
            activeBatchTask.cancel();
            activeBatchTask = null;
        }
        updating = false;

        saveAsync();
    }
}
