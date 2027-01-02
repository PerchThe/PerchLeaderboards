package evergreen;

import evergreen.leaderboard.LeaderboardManager;
import evergreen.leaderboard.PodiumHeadManager;
import evergreen.placeholder.EvergreenLeaderboardExpansion;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

public class Leaderboards extends JavaPlugin {

    private static Leaderboards instance;
    private LeaderboardManager leaderboardManager;
    private PodiumHeadManager podiumHeadManager;
    private Messages messages;
    private EvergreenLeaderboardExpansion evergreenExpansion;
    private EvergreenLeaderboardExpansion perchExpansion;

    private void migrateLegacyDataFolder(String legacyName) {
        java.io.File oldDir = new java.io.File(getDataFolder().getParentFile(), legacyName);
        java.io.File newDir = getDataFolder();
        if (!oldDir.isDirectory()) return;
        if (!newDir.exists()) newDir.mkdirs();
        int copied = 0;
        try (java.util.stream.Stream<java.nio.file.Path> stream = java.nio.file.Files.walk(oldDir.toPath())) {
            for (java.nio.file.Path src : stream.toList()) {
                java.nio.file.Path rel = oldDir.toPath().relativize(src);
                if (rel.toString().isEmpty()) continue;
                String name = src.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
                if (name.endsWith(".tar.gz") || name.endsWith(".zip")) continue;
                java.nio.file.Path dst = newDir.toPath().resolve(rel);
                if (java.nio.file.Files.isDirectory(src)) {
                    if (!java.nio.file.Files.exists(dst)) java.nio.file.Files.createDirectories(dst);
                } else if (!java.nio.file.Files.exists(dst)) {
                    if (dst.getParent() != null) java.nio.file.Files.createDirectories(dst.getParent());
                    java.nio.file.Files.copy(src, dst);
                    copied++;
                }
            }
        } catch (java.io.IOException e) {
            getLogger().warning("Failed migrating data from " + legacyName + ": " + e.getMessage());
        }
        if (copied > 0) {
            getLogger().info("Migrated " + copied + " file(s) from " + legacyName + " to " + getName() + ".");
        }
    }

    @Override
    public void onEnable() {

        instance = this;
        migrateLegacyDataFolder("PerchLeaderboards");
        new java.io.File(getDataFolder(), "data").mkdirs();

        messages = new Messages(this);
        podiumHeadManager = new PodiumHeadManager(this);
        leaderboardManager = new LeaderboardManager(this);
        leaderboardManager.loadLeaderboards();
        podiumHeadManager.load();
        Bukkit.getPluginManager().registerEvents(podiumHeadManager, this);

        LeaderboardsCommands commands = new LeaderboardsCommands(this);
        getCommand("evergreenlb").setExecutor(commands);
        getCommand("evergreenlb").setTabCompleter(commands);

        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            evergreenExpansion = new EvergreenLeaderboardExpansion(this, "evergreenlb");
            evergreenExpansion.register();
            perchExpansion = new EvergreenLeaderboardExpansion(this, "perchlb");
            perchExpansion.register();
        }

        getLogger().info("EvergreenLeaderboards enabled.");
    }

    @Override
    public void onDisable() {

        if (podiumHeadManager != null) {
            podiumHeadManager.shutdown();
        }

        if (leaderboardManager != null) {
            leaderboardManager.shutdown();
        }

        if (evergreenExpansion != null) {
            evergreenExpansion.unregister();
        }
        if (perchExpansion != null) {
            perchExpansion.unregister();
        }

        Bukkit.getScheduler().cancelTasks(this);
    }



    public static Leaderboards getInstance() {
        return instance;
    }

    public LeaderboardManager getLeaderboardManager() {
        return leaderboardManager;
    }

    public PodiumHeadManager getPodiumHeadManager() {
        return podiumHeadManager;
    }

    public Messages getMessages() { return messages; }
}