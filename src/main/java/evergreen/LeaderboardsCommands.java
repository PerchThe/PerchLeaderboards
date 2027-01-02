package evergreen;

import evergreen.leaderboard.CommunityLeaderboard;
import evergreen.leaderboard.Leaderboard;
import evergreen.leaderboard.PodiumHeadManager;
import evergreen.leaderboard.TimedLeaderboard;
import evergreen.leaderboard.TimedTask;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.command.*;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.jspecify.annotations.NonNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class LeaderboardsCommands implements CommandExecutor, TabCompleter {

    private static final long VISIT_COOLDOWN_MS = 3_000L;

    private final Leaderboards plugin;
    private final Map<UUID, Long> visitCooldowns = new ConcurrentHashMap<>();

    public LeaderboardsCommands(Leaderboards plugin) {
        this.plugin = plugin;
    }

    private boolean hasAdminPerm(CommandSender sender) {
        return sender.hasPermission("evergreen.leaderboards.admin") || sender.hasPermission("perchlb.admin");
    }

    private boolean hasTopPerm(CommandSender sender) {
        return sender.hasPermission("perchlb.top");
    }

    @Override
    public boolean onCommand(@NonNull CommandSender sender,
                             @NonNull Command command,
                             @NonNull String label,
                             String[] args) {

        if (args.length == 0) {

            if (hasAdminPerm(sender)) {
                plugin.getMessages().send(sender, "admin-usage",
                        msg -> msg
                                .replace("{reload}", "/" + label + " reload")
                                .replace("{info}", "/" + label + " info <leaderboard>")
                );
            }

            if (hasTopPerm(sender)) {
                plugin.getMessages().send(sender, "top-usage",
                        msg -> msg.replace("{top}", "/" + label + " top <leaderboard> <page>")
                );
            }

            return true;
        }

        switch (args[0].toLowerCase()) {

            case "reload" -> {

                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }

                plugin.getLeaderboardManager().reload();
                plugin.getMessages().reload();
                plugin.getMessages().send(sender, "reload-success");
            }

            case "info" -> {

                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }

                if (args.length != 2) {
                    plugin.getMessages().send(sender, "info-usage");
                    return true;
                }

                Leaderboard lb =
                        plugin.getLeaderboardManager()
                                .getLeaderboard(args[1]);

                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }

                plugin.getMessages().send(sender, "info-header",
                        msg -> msg.replace("{leaderboard}", lb.getName()));

                plugin.getMessages().send(sender, "info-type",
                        msg -> msg.replace("{type}", lb.getType()));

                if (lb instanceof TimedLeaderboard timed) {

                    List<TimedTask> tasks = timed.getTasks();
                    int activeIndex = timed.getCurrentTaskIndex();

                    StringBuilder placeholders = new StringBuilder();

                    for (int i = 0; i < tasks.size(); i++) {

                        TimedTask task = tasks.get(i);

                        if (i == activeIndex) {
                            placeholders.append("<green>")
                                    .append(task.getPlaceholder())
                                    .append("</green>");
                        } else {
                            placeholders.append("<gray>")
                                    .append(task.getPlaceholder())
                                    .append("</gray>");
                        }

                        if (i < tasks.size() - 1) {
                            placeholders.append("<dark_gray>, </dark_gray>");
                        }
                    }

                    final String formattedPlaceholders = placeholders.toString();

                    plugin.getMessages().send(sender, "info-placeholder",
                            msg -> msg.replace("{placeholder}", formattedPlaceholders), false);

                    plugin.getMessages().send(sender, "info-description",
                            msg -> msg.replace("{description}",
                                    tasks.get(activeIndex).getDescription()));

                    long remaining = timed.getTimeUntilResetMillis();

                    String time = remaining <= 0
                            ? "Soon"
                            : formatTime(remaining);

                    plugin.getMessages().send(sender, "info-reset",
                            msg -> msg.replace("{time}", time));
                } else if (lb instanceof CommunityLeaderboard community) {

                    List<TimedTask> tasks = community.getTasks();
                    int activeIndex = community.getCurrentTaskIndex();

                    StringBuilder placeholders = new StringBuilder();

                    for (int i = 0; i < tasks.size(); i++) {

                        TimedTask task = tasks.get(i);

                        if (i == activeIndex) {
                            placeholders.append("<green>")
                                    .append(task.getPlaceholder())
                                    .append("</green>");
                        } else {
                            placeholders.append("<gray>")
                                    .append(task.getPlaceholder())
                                    .append("</gray>");
                        }

                        if (i < tasks.size() - 1) {
                            placeholders.append("<dark_gray>, </dark_gray>");
                        }
                    }

                    final String formattedPlaceholders = placeholders.toString();

                    plugin.getMessages().send(sender, "info-placeholder",
                            msg -> msg.replace("{placeholder}", formattedPlaceholders), false);

                    plugin.getMessages().send(sender, "info-description",
                            msg -> msg.replace("{description}",
                                    tasks.get(activeIndex).getDescription()));

                    long remaining = community.getTimeUntilResetMillis();

                    String time = remaining <= 0
                            ? "Soon"
                            : formatTime(remaining);

                    plugin.getMessages().send(sender, "info-reset",
                            msg -> msg.replace("{time}", time));
                } else {

                    plugin.getMessages().send(sender, "info-placeholder",
                            msg -> msg.replace("{placeholder}",
                                    lb.getPlaceholder()), false);

                    plugin.getMessages().send(sender, "info-description",
                            msg -> msg.replace("{description}",
                                    lb.getDescription()));

                    plugin.getMessages().send(sender, "info-reset",
                            msg -> msg.replace("{time}", "Permanent"));
                }
            }

            case "top" -> {

                if (!hasTopPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }

                if (args.length < 2 || args.length > 3) {
                    plugin.getMessages().send(sender, "top-usage");
                    return true;
                }

                Leaderboard lb =
                        plugin.getLeaderboardManager()
                                .getLeaderboard(args[1]);

                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }

                int page = 1;

                if (args.length == 3) {
                    try {
                        page = Integer.parseInt(args[2]);
                    } catch (NumberFormatException ignored) {}
                }

                int maxPages = 1;
                for (int p = 2; p <= lb.getMaxPages(); p++) {
                    if (hasEntryAt(lb, (p - 1) * 10 + 1)) {
                        maxPages = p;
                    } else {
                        break;
                    }
                }

                if (page < 1) page = 1;
                if (page > maxPages) page = maxPages;
                final int finalPage = page;

                final int perPage = 10;
                final int start = (page - 1) * perPage + 1;
                final int end = start + perPage - 1;

                plugin.getMessages().send(sender, "top-header",
                        msg -> msg
                                .replace("{leaderboard}", lb.getName())
                                .replace("{page}", String.valueOf(finalPage))
                );

                if (lb instanceof CommunityLeaderboard community) {

                    double progress = community.getCurrentProgress();
                    double goal = community.getCurrentGoal();
                    double percent = goal <= 0 ? 0 : (progress / goal) * 100;

                    String formattedProgress = new BigDecimal(progress)
                            .stripTrailingZeros()
                            .toPlainString();

                    String formattedGoal = new BigDecimal(goal)
                            .stripTrailingZeros()
                            .toPlainString();

                    String formattedPercent = new BigDecimal(percent)
                            .setScale(2, java.math.RoundingMode.HALF_UP)
                            .stripTrailingZeros()
                            .toPlainString();

                    plugin.getMessages().send(sender, "top-community-progress",
                            msg -> msg
                                    .replace("{progress}", formattedProgress)
                                    .replace("{goal}", formattedGoal)
                                    .replace("{percentage}", formattedPercent)
                    );

                    plugin.getMessages().send(sender, "top-community-playerprogress",
                            msg -> msg.replace("{leaderboard}", lb.getName())
                    );
                }

                boolean any = false;

                for (int pos = start; pos <= end; pos++) {

                    final int finalPos = pos;
                    String name = lb.getTopName(pos);
                    String value = lb.getTopValue(pos);

                    if (name == null || name.isEmpty()) continue;
                    if (value == null || value.isEmpty()) continue;

                    double numeric;

                    try {
                        numeric = Double.parseDouble(value);
                    } catch (NumberFormatException e) {
                        continue;
                    }

                    if (numeric <= 0) continue;

                    String formattedValue = lb.formatScore(numeric);

                    any = true;

                    plugin.getMessages().send(sender, "top-entry",
                            msg -> msg
                                    .replace("{position}", String.valueOf(finalPos))
                                    .replace("{name}", name)
                                    .replace("{score}", formattedValue)
                    );
                }

                if (!any) {
                    plugin.getMessages().send(sender, "no-entries");
                    if (sender instanceof Player && lb.hasPhysicalLocation()) {
                        String visitBtn = "<click:run_command:'/" + label + " visit " + lb.getName()
                                + "'><hover:show_text:'<#48ab76>Visit Physical Leaderboard\n<gray>Click to warp to this leaderboard in the world!'><#48ab76>[Visit Leaderboard]</#48ab76></hover></click>";
                        sender.sendMessage(MiniMessage.miniMessage().deserialize(visitBtn));
                    }
                } else {
                    if (sender instanceof Player player) {
                        int myRank = lb.getPlayerRank(player.getUniqueId());
                        if (myRank > 0) {
                            String myScore = lb.formatScore(lb.getPlayerValue(player.getUniqueId()));
                            sender.sendMessage(MiniMessage.miniMessage().deserialize(
                                    "<#7db597>Your Rank<dark_gray>: </dark_gray><#48ab76>#" + myRank + "</#48ab76> <gray>(" + myScore + ")</gray>"
                            ));
                        } else {
                            sender.sendMessage(MiniMessage.miniMessage().deserialize(
                                    "<#7db597>Your Rank<dark_gray>: </dark_gray><gray>Unranked</gray>"
                            ));
                        }
                    }

                    String prevBtn = finalPage > 1
                            ? "<click:run_command:'/" + label + " top " + lb.getName() + " " + (finalPage - 1) + "'><hover:show_text:'<gray>Go to page " + (finalPage - 1) + "</gray>'><#48ab76>« Previous</#48ab76></hover></click>"
                            : "<dark_gray>« Previous</dark_gray>";
                    String nextBtn = finalPage < maxPages
                            ? "<click:run_command:'/" + label + " top " + lb.getName() + " " + (finalPage + 1) + "'><hover:show_text:'<gray>Go to page " + (finalPage + 1) + "</gray>'><#48ab76>Next »</#48ab76></hover></click>"
                            : "<dark_gray>Next »</dark_gray>";

                    String visitSuffix = (sender instanceof Player && lb.hasPhysicalLocation())
                            ? "<dark_gray>  |  </dark_gray><click:run_command:'/" + label + " visit " + lb.getName()
                            + "'><hover:show_text:'<#48ab76>Visit Physical Leaderboard\n<gray>Click to warp to this leaderboard in the world!'><#48ab76>[Visit]</#48ab76></hover></click>"
                            : "";

                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            prevBtn + "<dark_gray>  |  </dark_gray><gray>Page </gray><white>" + finalPage + "</white><dark_gray>/</dark_gray><white>" + maxPages + "</white><dark_gray>  |  </dark_gray>" + nextBtn + visitSuffix
                    ));
                }
            }

            case "visit", "warp", "tp" -> {
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<red>Only players can visit leaderboards.</red>"));
                    return true;
                }
                if (!hasTopPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                if (args.length != 2) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<gray>Usage: /" + label + " visit <leaderboard></gray>"));
                    return true;
                }

                Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }

                if (!lb.hasPhysicalLocation()) {
                    player.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><gray>This leaderboard does not have a physical location in the world.</gray>"
                    ));
                    return true;
                }

                long now = System.currentTimeMillis();
                long last = visitCooldowns.getOrDefault(player.getUniqueId(), 0L);
                if (now - last < VISIT_COOLDOWN_MS) {
                    player.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><red>Please wait a moment before warping again.</red>"
                    ));
                    return true;
                }

                Location dest = plugin.getLeaderboardManager().resolveVisitLocation(lb);
                if (dest == null) {
                    player.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><red>Could not find a safe spot next to this leaderboard.</red>"
                    ));
                    return true;
                }

                visitCooldowns.put(player.getUniqueId(), now);
                player.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.COMMAND).thenAccept(ok -> {
                    if (Boolean.TRUE.equals(ok) && player.isOnline()) {
                        player.playSound(dest, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 0.5f, 1.25f);
                        player.sendMessage(MiniMessage.miniMessage().deserialize(
                                "<dark_gray>» </dark_gray><white>Warped to the </white><#48ab76>" + lb.getName() + "</#48ab76><white> leaderboard!</white>"
                        ));
                    }
                });
            }

            case "setwarp" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<red>Players only.</red>"));
                    return true;
                }
                if (args.length != 2) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<gray>Usage: /" + label + " setwarp <leaderboard></gray>"));
                    return true;
                }
                Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }
                if (plugin.getLeaderboardManager().saveCustomWarpLocation(lb, player.getLocation())) {
                    player.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><#48ab76>Saved warp location for leaderboard <white>" + lb.getName() + "</white>.</#48ab76>"
                    ));
                } else {
                    player.sendMessage(MiniMessage.miniMessage().deserialize("<red>Failed to save warp location.</red>"));
                }
            }

            case "delwarp" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                if (args.length != 2) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<gray>Usage: /" + label + " delwarp <leaderboard></gray>"));
                    return true;
                }
                Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }
                plugin.getLeaderboardManager().saveCustomWarpLocation(lb, null);
                sender.sendMessage(MiniMessage.miniMessage().deserialize(
                        "<dark_gray>» </dark_gray><#48ab76>Cleared custom warp for <white>" + lb.getName() + "</white>.</#48ab76>"
                ));
            }

            case "bindhead" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<red>Players only.</red>"));
                    return true;
                }
                if (args.length != 3) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<gray>Usage: /" + label + " bindhead <leaderboard> <1-10> (look directly at the armor stand)</gray>"));
                    return true;
                }
                Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                if (lb == null) {
                    plugin.getMessages().send(sender, "leaderboard-not-found");
                    return true;
                }
                int rank;
                try {
                    rank = Integer.parseInt(args[2]);
                } catch (NumberFormatException e) {
                    rank = -1;
                }
                if (rank < 1 || rank > 10) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<red>Rank must be between 1 and 10.</red>"));
                    return true;
                }
                PodiumHeadManager podiums = plugin.getPodiumHeadManager();
                ArmorStand stand = podiums.findTargetArmorStand(player, 10.0);
                if (stand == null) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><red>Look directly at an armor stand within 10 blocks.</red>"));
                    return true;
                }
                podiums.bindArmorStand(stand, lb, rank);
                String topName = lb.getTopName(rank);
                String suffix = (topName != null && !topName.isBlank()) ? " <gray>(currently <white>" + topName + "</white>)</gray>" : "";
                sender.sendMessage(MiniMessage.miniMessage().deserialize(
                        "<dark_gray>» </dark_gray><#48ab76>Bound armor stand to <white>" + lb.getName()
                                + "</white> rank <white>#" + rank + "</white>" + suffix + "!</#48ab76>"));
            }

            case "unbindhead" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                if (!(sender instanceof Player player)) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize("<red>Players only.</red>"));
                    return true;
                }
                PodiumHeadManager podiums = plugin.getPodiumHeadManager();
                ArmorStand stand = podiums.findTargetArmorStand(player, 10.0);
                if (stand == null) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><red>Look directly at an armor stand within 10 blocks.</red>"));
                    return true;
                }
                PodiumHeadManager.PodiumBinding removed = podiums.unbindArmorStand(stand);
                if (removed == null) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><gray>That armor stand is not bound to any leaderboard.</gray>"));
                } else {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><#48ab76>Unbound armor stand from <white>" + removed.leaderboard()
                                    + " #" + removed.rank() + "</white>.</#48ab76>"));
                }
            }

            case "autopodium" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                List<Leaderboard> targets = new ArrayList<>();
                if (args.length >= 2) {
                    Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                    if (lb == null) {
                        plugin.getMessages().send(sender, "leaderboard-not-found");
                        return true;
                    }
                    targets.add(lb);
                } else {
                    targets.addAll(plugin.getLeaderboardManager().getLeaderboards());
                }
                sender.sendMessage(MiniMessage.miniMessage().deserialize(
                        "<dark_gray>» </dark_gray><#7db597>Scanning physical leaderboard podiums asynchronously...</#7db597>"));
                plugin.getPodiumHeadManager().autoDetectAndBind(targets).thenAccept(report -> {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><#48ab76>Auto-bound <white>" + report.standsBound()
                                    + "</white> podium stand(s) across <white>" + report.boardsBound()
                                    + "/" + report.boardsChecked() + "</white> physical leaderboard(s)!</#48ab76>"));
                    for (String line : report.details()) {
                        sender.sendMessage(MiniMessage.miniMessage().deserialize("<dark_gray>  • </dark_gray><gray>" + line + "</gray>"));
                    }
                });
            }

            case "listheads" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                String filter = args.length >= 2 ? args[1] : null;
                List<PodiumHeadManager.PodiumBinding> bindings = plugin.getPodiumHeadManager().getBindings(filter);
                if (bindings.isEmpty()) {
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>» </dark_gray><gray>No podium armor stands bound" + (filter != null ? " for " + filter : "") + ".</gray>"));
                    return true;
                }
                sender.sendMessage(MiniMessage.miniMessage().deserialize(
                        "<dark_gray>» </dark_gray><#48ab76>Bound Podium Armor Stands (<white>" + bindings.size() + "</white>):</#48ab76>"));
                for (PodiumHeadManager.PodiumBinding b : bindings) {
                    Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(b.leaderboard());
                    String topName = lb != null ? lb.getTopName(b.rank()) : "";
                    String who = (topName != null && !topName.isBlank()) ? topName : "—";
                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            "<dark_gray>  • </dark_gray><#7db597>" + b.leaderboard() + " #" + b.rank()
                                    + "</#7db597> <gray>→</gray> <white>" + who + "</white> <dark_gray>("
                                    + b.worldName() + " " + (int) Math.floor(b.x()) + ", " + (int) Math.floor(b.y()) + ", " + (int) Math.floor(b.z()) + ")</dark_gray>"));
                }
            }

            case "refreshheads" -> {
                if (!hasAdminPerm(sender)) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }
                int count;
                if (args.length >= 2) {
                    Leaderboard lb = plugin.getLeaderboardManager().getLeaderboard(args[1]);
                    if (lb == null) {
                        plugin.getMessages().send(sender, "leaderboard-not-found");
                        return true;
                    }
                    count = plugin.getPodiumHeadManager().refreshLeaderboard(lb, true);
                } else {
                    count = plugin.getPodiumHeadManager().refreshAll(true);
                }
                sender.sendMessage(MiniMessage.miniMessage().deserialize(
                        "<dark_gray>» </dark_gray><#48ab76>Queued async head refresh for <white>" + count + "</white> podium stand(s) (loaded chunks update now, unloaded update on approach).</#48ab76>"));
            }

            default -> plugin.getMessages().send(sender, "unknown-command");
        }

        return true;
    }

    @Override
    public List<String> onTabComplete(@NonNull CommandSender sender,
                                      @NonNull Command command,
                                      @NonNull String alias,
                                      String[] args) {

        List<String> list = new ArrayList<>();

        if (args.length == 1) {

            if (hasAdminPerm(sender)) {
                list.add("reload");
                list.add("info");
                list.add("setwarp");
                list.add("delwarp");
                list.add("autopodium");
                list.add("bindhead");
                list.add("unbindhead");
                list.add("listheads");
                list.add("refreshheads");
            }

            if (hasTopPerm(sender)) {
                list.add("top");
                list.add("visit");
            }
        }

        if (args.length == 2) {

            if (((args[0].equalsIgnoreCase("info")
                    || args[0].equalsIgnoreCase("setwarp")
                    || args[0].equalsIgnoreCase("delwarp")
                    || args[0].equalsIgnoreCase("autopodium")
                    || args[0].equalsIgnoreCase("bindhead")
                    || args[0].equalsIgnoreCase("listheads")
                    || args[0].equalsIgnoreCase("refreshheads"))
                    && hasAdminPerm(sender))
                    ||
                    ((args[0].equalsIgnoreCase("top")
                            || args[0].equalsIgnoreCase("visit")
                            || args[0].equalsIgnoreCase("warp"))
                            && hasTopPerm(sender))) {

                list.addAll(
                        plugin.getLeaderboardManager()
                                .getLeaderboardNames()
                );
            }
        }

        if (args.length == 3
                && (args[0].equalsIgnoreCase("top")
                        || (args[0].equalsIgnoreCase("bindhead") && hasAdminPerm(sender)))) {

            for (int p = 1; p <= 10; p++) {
                list.add(String.valueOf(p));
            }
        }

        return list;
    }

    private boolean hasEntryAt(Leaderboard lb, int pos) {
        String name = lb.getTopName(pos);
        String value = lb.getTopValue(pos);
        if (name == null || name.isEmpty() || value == null || value.isEmpty()) return false;
        try {
            return Double.parseDouble(value) > 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private String formatTime(long millis) {

        long days = TimeUnit.MILLISECONDS.toDays(millis);
        millis -= TimeUnit.DAYS.toMillis(days);

        long hours = TimeUnit.MILLISECONDS.toHours(millis);
        millis -= TimeUnit.HOURS.toMillis(hours);

        long minutes = TimeUnit.MILLISECONDS.toMinutes(millis);

        return days + " days, "
                + hours + " hours, "
                + minutes + " minutes";
    }
}