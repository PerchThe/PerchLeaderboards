package evergreen.leaderboard;

import evergreen.Leaderboards;
import org.bukkit.Bukkit;
import org.bukkit.Location;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;
import java.util.UUID;

public abstract class Leaderboard {

    protected final String name;
    protected final String type;
    protected final String description;
    protected String scoreFormat;
    protected Location customWarpLocation;
    protected Location hologramLocation;
    protected Location cachedSafeVisitLocation;

    public Leaderboard(String name, String type, String description) {
        this.name = name.toLowerCase();
        this.type = type.toLowerCase();
        this.description = description;
    }

    public String getName() { return name; }
    public String getType() { return type; }
    public String getDescription() { return description; }
    public String getScoreFormat() { return scoreFormat; }
    public void setScoreFormat(String scoreFormat) { this.scoreFormat = scoreFormat; }

    public Location getCustomWarpLocation() { return customWarpLocation; }
    public void setCustomWarpLocation(Location loc) {
        this.customWarpLocation = loc;
        this.cachedSafeVisitLocation = null;
    }

    public Location getHologramLocation() { return hologramLocation; }
    public void setHologramLocation(Location loc) {
        this.hologramLocation = loc;
        this.cachedSafeVisitLocation = null;
    }

    public boolean hasPhysicalLocation() {
        return customWarpLocation != null || hologramLocation != null;
    }

    public Location getCachedSafeVisitLocation() { return cachedSafeVisitLocation; }
    public void setCachedSafeVisitLocation(Location loc) { this.cachedSafeVisitLocation = loc; }

    public String formatScore(double value) {
        String pattern = this.scoreFormat;
        if (pattern == null || pattern.isBlank()) {
            String ph = getPlaceholder();
            if (name.equalsIgnoreCase("money") || (ph != null && ph.toLowerCase(Locale.ROOT).contains("eco_balance"))) {
                pattern = "$#,##0.00";
            } else {
                pattern = "#,##0.##";
            }
        }
        try {
            return new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.US)).format(value);
        } catch (IllegalArgumentException ex) {
            return new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US)).format(value);
        }
    }

    public abstract double getPlayerValue(UUID uuid);
    public abstract int getPlayerRank(UUID uuid);
    public int getMaxPages() { return 10; }

    public abstract String getPlaceholder();
    public abstract UUID getTopUuid(int position);
    public abstract String getTopName(int position);
    public abstract String getTopValue(int position);
    public abstract void shutdown();

    protected void notifyPodiumHeads() {
        Leaderboards plugin = Leaderboards.getInstance();
        if (plugin != null && plugin.getPodiumHeadManager() != null) {
            plugin.getPodiumHeadManager().onLeaderboardUpdated(this);
        }
    }

    protected void broadcastResetMessage() {

        Leaderboards plugin = Leaderboards.getInstance();

        Bukkit.getOnlinePlayers().forEach(player ->
                plugin.getMessages().send(
                        player,
                        "leaderboard-reset",
                        msg -> msg.replace("{leaderboard}", name)
                )
        );
    }
}
