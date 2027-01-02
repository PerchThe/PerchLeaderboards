package evergreen.leaderboard;

import com.cronutils.model.Cron;
import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import me.clip.placeholderapi.PlaceholderAPI;
import evergreen.Leaderboards;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class CommunityLeaderboard extends Leaderboard {

    private static final int CACHE_LIMIT = 100;

    private final List<TimedTask> tasks;
    private final List<String> rewardCommands;

    private int currentTaskIndex = 0;

    private final int updateInterval;
    private final int saveInterval;
    private final long startDelay;

    private final Map<UUID, Double> baseline = new ConcurrentHashMap<>();
    private final Map<UUID, Double> values = new ConcurrentHashMap<>();
    private final Set<UUID> thresholdNotified = ConcurrentHashMap.newKeySet();
    private volatile boolean goalNotified = false;

    private static final LegacyComponentSerializer AMPERSAND_HEX =
            LegacyComponentSerializer.builder().character('&').hexCharacter('#').build();

    private volatile List<Map.Entry<UUID, Double>> cachedTop = new ArrayList<>();
    private volatile Map<UUID, Integer> cachedRanks = Collections.emptyMap();
    private volatile boolean dirty = false;
    private volatile boolean updating = false;
    private volatile boolean resetting = false;

    private final File dataFile;
    private long lastReset;

    private final ExecutionTime executionTime;

    private BukkitTask updateTask;
    private BukkitTask saveTask;
    private volatile BukkitTask activeBatchTask;
    private volatile BukkitTask activeResetTask;

    public CommunityLeaderboard(String name,
                                List<TimedTask> tasks,
                                List<String> rewardCommands,
                                String cronExpression,
                                int updateInterval,
                                int saveInterval,
                                long startDelay) {

        super(name, "community", "");

        if (tasks == null || tasks.isEmpty())
            throw new IllegalArgumentException("Community leaderboard must have at least one task.");

        this.tasks = tasks;
        this.rewardCommands = rewardCommands != null ? rewardCommands : new ArrayList<>();
        this.updateInterval = updateInterval;
        this.saveInterval = saveInterval;
        this.startDelay = startDelay;

        this.dataFile = new File(
                Leaderboards.getInstance().getDataFolder(),
                "data/" + name + ".yml"
        );

        CronParser parser = new CronParser(
                CronDefinitionBuilder.instanceDefinitionFor(CronType.QUARTZ)
        );
        Cron cron = parser.parse(cronExpression);
        executionTime = ExecutionTime.forCron(cron);

        load();
        rebuildCache();
        startTasks();
    }

    private TimedTask getCurrentTask() {
        if (currentTaskIndex < 0 || currentTaskIndex >= tasks.size()) {
            currentTaskIndex = 0;
        }
        return tasks.get(currentTaskIndex);
    }

    @Override
    public String getPlaceholder() {
        return getCurrentTask().getPlaceholder();
    }

    public String getCurrentTaskDescription() {
        return getCurrentTask().getDescription();
    }

    public double getCurrentGoal() {
        return getCurrentTask().getGoal();
    }

    public double getCurrentThreshold() { return getCurrentTask().getThreshold(); }

    public double getCurrentProgress() {
        return values.values()
                .stream()
                .filter(v -> v != null && v > 0.0 && Double.isFinite(v))
                .mapToDouble(Double::doubleValue)
                .sum();
    }

    @Override
    public double getPlayerValue(UUID uuid) {
        return values.getOrDefault(uuid, 0.0);
    }

    @Override
    public int getPlayerRank(UUID uuid) {
        return cachedRanks.getOrDefault(uuid, -1);
    }

    public List<TimedTask> getTasks() {
        return tasks;
    }

    public int getCurrentTaskIndex() {
        return currentTaskIndex;
    }

    public long getTimeUntilResetMillis() {

        ZonedDateTime now = ZonedDateTime.now();

        Optional<ZonedDateTime> next =
                executionTime.nextExecution(
                        ZonedDateTime.ofInstant(
                                new Date(lastReset).toInstant(),
                                now.getZone()
                        )
                );

        if (next.isEmpty()) return -1;

        return next.get().toInstant().toEpochMilli()
                - System.currentTimeMillis();
    }

    @Override
    public UUID getTopUuid(int position) {
        if (position <= 0 || position > cachedTop.size()) return null;
        return cachedTop.get(position - 1).getKey();
    }

    @Override
    public String getTopName(int position) {
        if (position <= 0 || position > cachedTop.size()) return "";
        UUID uuid = cachedTop.get(position - 1).getKey();
        return Optional.ofNullable(
                Bukkit.getOfflinePlayer(uuid).getName()
        ).orElse("");
    }

    @Override
    public String getTopValue(int position) {
        if (position <= 0 || position > cachedTop.size()) return "";
        return String.valueOf(
                cachedTop.get(position - 1).getValue()
        );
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
                this::saveIfDirtyAsync,
                saveInterval * 20L,
                saveInterval * 20L
        );
    }

    private void updateSync() {

        if (updating || resetting) return;
        updating = true;

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (players.isEmpty()) {
            updating = false;
            checkReset();
            return;
        }

        final int batchSize = 10;

        activeBatchTask = new BukkitRunnable() {

            int index = 0;
            boolean changed = false;
            final String activePlaceholder = getPlaceholder();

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
                            PlaceholderAPI.setPlaceholders(player, activePlaceholder);

                    double current;
                    try {
                        current = Double.parseDouble(result.replace(",", ""));
                    } catch (Exception e) {
                        continue;
                    }
                    if (!Double.isFinite(current)) continue;

                    UUID uuid = player.getUniqueId();

                    baseline.putIfAbsent(uuid, current);
                    double earned = Math.max(0.0, current - baseline.get(uuid));

                    Double old = values.get(uuid);

                    if (old == null || Double.compare(old, earned) != 0) {
                        values.put(uuid, earned);
                        changed = true;
                    }

                    double threshold = getCurrentThreshold();
                    if (threshold > 0 && earned >= threshold && thresholdNotified.add(uuid)) {
                        dirty = true;
                        Component descComp = AMPERSAND_HEX.deserialize(getCurrentTaskDescription());
                        String formattedThreshold = formatScore(threshold);
                        player.sendMessage(MiniMessage.miniMessage().deserialize(
                                "<#48ab76>✔ <white>You reached the community leaderboard threshold (<#7db597>"
                                        + formattedThreshold + "</#7db597>) for "
                        ).append(descComp).append(MiniMessage.miniMessage().deserialize(
                                "<white>! If the community goal is reached, you'll receive the rewards."
                        )));
                    }
                }

                if (index >= players.size()) {

                    if (changed) {
                        rebuildCache();
                        dirty = true;

                        double goal = getCurrentGoal();
                        if (goal > 0 && !goalNotified && getCurrentProgress() >= goal) {
                            goalNotified = true;
                            Component descComp = AMPERSAND_HEX.deserialize(getCurrentTaskDescription());
                            Component broadcast = MiniMessage.miniMessage().deserialize(
                                    "<#48ab76>★ <white>The community leaderboard goal (<#7db597>"
                                            + formatScore(goal) + "</#7db597>) for "
                            ).append(descComp).append(MiniMessage.miniMessage().deserialize(
                                    "<white> has been reached! Everyone who meets the threshold will receive rewards when the cycle ends."
                            ));
                            for (Player online : Bukkit.getOnlinePlayers()) {
                                online.sendMessage(broadcast);
                            }
                        }
                    }

                    updating = false;
                    activeBatchTask = null;
                    checkReset();
                    cancel();
                }
            }

        }.runTaskTimer(Leaderboards.getInstance(), 0L, 1L);
    }

    private void checkReset() {

        if (getTimeUntilResetMillis() > 0) return;
        if (resetting) return;

        resetting = true;

        distributeCommunityRewards();
        broadcastResetMessage();

        currentTaskIndex++;
        if (currentTaskIndex >= tasks.size()) {
            currentTaskIndex = 0;
        }

        lastReset = System.currentTimeMillis();

        baseline.clear();
        values.clear();
        thresholdNotified.clear();
        goalNotified = false;
        cachedTop = new ArrayList<>();
        cachedRanks = Collections.emptyMap();

        List<Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        if (players.isEmpty()) {
            dirty = true;
            resetting = false;
            return;
        }

        final int batchSize = 10;
        final String placeholder = getPlaceholder();

        activeResetTask = new BukkitRunnable() {
            int index = 0;

            @Override
            public void run() {
                if (!Leaderboards.getInstance().isEnabled()) {
                    resetting = false;
                    activeResetTask = null;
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
                    String result = PlaceholderAPI.setPlaceholders(player, placeholder);
                    try {
                        double value = Double.parseDouble(result.replace(",", ""));
                        if (Double.isFinite(value)) {
                            baseline.put(player.getUniqueId(), value);
                        }
                    } catch (Exception ignored) {}
                }

                if (index >= players.size()) {
                    dirty = true;
                    resetting = false;
                    activeResetTask = null;
                    cancel();
                }
            }
        }.runTaskTimer(Leaderboards.getInstance(), 0L, 1L);
    }

    private void distributeCommunityRewards() {

        if (rewardCommands.isEmpty()) return;
        if (values.isEmpty()) return;

        double total = getCurrentProgress();

        double goal = getCurrentGoal();
        if (total < goal) return;

        double threshold = getCurrentThreshold();

        for (Map.Entry<UUID, Double> entry : values.entrySet()) {

            double playerScore = entry.getValue();
            if (playerScore < threshold) continue;

            UUID uuid = entry.getKey();
            String playerName = Bukkit.getOfflinePlayer(uuid).getName();

            if (playerName == null) continue;

            for (String command : rewardCommands) {

                String parsed = command
                        .replace("{player}", playerName)
                        .replace("{score}", String.valueOf(playerScore))
                        .replace("{total}", String.valueOf(total))
                        .replace("{goal}", String.valueOf(goal));

                Bukkit.dispatchCommand(
                        Bukkit.getConsoleSender(),
                        parsed
                );
            }
        }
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

        if (!dataFile.exists()) {
            lastReset = System.currentTimeMillis();
            return;
        }

        YamlConfiguration config = YamlConfiguration.loadConfiguration(dataFile);

        lastReset = config.getLong("last-reset", System.currentTimeMillis());
        currentTaskIndex = config.getInt("current-task-index", 0);
        if (currentTaskIndex < 0 || currentTaskIndex >= tasks.size()) {
            currentTaskIndex = 0;
        }

        if (config.contains("baseline")) {
            for (String key : config.getConfigurationSection("baseline").getKeys(false)) {
                baseline.put(
                        UUID.fromString(key),
                        config.getDouble("baseline." + key)
                );
            }
        }

        if (config.contains("values")) {
            for (String key : config.getConfigurationSection("values").getKeys(false)) {
                double val = config.getDouble("values." + key);
                values.put(
                        UUID.fromString(key),
                        Math.max(0.0, Double.isFinite(val) ? val : 0.0)
                );
            }
        }

        goalNotified = config.getBoolean("goal-notified", false);
        for (String key : config.getStringList("threshold-notified")) {
            try {
                thresholdNotified.add(UUID.fromString(key));
            } catch (IllegalArgumentException ignored) {}
        }
    }

    private void saveIfDirtyAsync() {

        if (!dirty) return;
        dirty = false;

        Map<UUID, Double> baselineSnapshot = new HashMap<>(baseline);
        Map<UUID, Double> valuesSnapshot = new HashMap<>(values);

        YamlConfiguration config = new YamlConfiguration();

        config.set("last-reset", lastReset);
        config.set("current-task-index", currentTaskIndex);

        baselineSnapshot.forEach((uuid, value) ->
                config.set("baseline." + uuid.toString(), value));

        valuesSnapshot.forEach((uuid, value) ->
                config.set("values." + uuid.toString(), value));

        config.set("goal-notified", goalNotified);
        config.set("threshold-notified", thresholdNotified.stream().map(UUID::toString).collect(Collectors.toList()));

        try {
            config.save(dataFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Override
    public void shutdown() {

        if (updateTask != null) updateTask.cancel();
        if (saveTask != null) saveTask.cancel();
        if (activeBatchTask != null) {
            activeBatchTask.cancel();
            activeBatchTask = null;
        }
        if (activeResetTask != null) {
            activeResetTask.cancel();
            activeResetTask = null;
        }
        updating = false;
        resetting = false;

        saveIfDirtyAsync();
    }
}