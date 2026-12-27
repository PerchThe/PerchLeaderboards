package evergreen;

import evergreen.leaderboard.CommunityLeaderboard;
import evergreen.leaderboard.Leaderboard;
import evergreen.leaderboard.TimedLeaderboard;
import evergreen.leaderboard.TimedTask;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.command.*;
import org.jspecify.annotations.NonNull;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

public class LeaderboardsCommands implements CommandExecutor, TabCompleter {

    private final Leaderboards plugin;

    public LeaderboardsCommands(Leaderboards plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(@NonNull CommandSender sender,
                             @NonNull Command command,
                             @NonNull String label,
                             String[] args) {

        if (args.length == 0) {

            if (sender.hasPermission("evergreen.leaderboards.admin")) {
                plugin.getMessages().send(sender, "admin-usage",
                        msg -> msg
                                .replace("{reload}", "/evergreenlb reload")
                                .replace("{info}", "/evergreenlb info <leaderboard>")
                );
            }

            if (sender.hasPermission("evergreen.leaderboards.top")) {
                plugin.getMessages().send(sender, "top-usage",
                        msg -> msg.replace("{top}", "/evergreenlb top <leaderboard> <page>")
                );
            }

            return true;
        }

        switch (args[0].toLowerCase()) {

            case "reload" -> {

                if (!sender.hasPermission("evergreen.leaderboards.admin")) {
                    plugin.getMessages().send(sender, "no-permission");
                    return true;
                }

                plugin.getLeaderboardManager().reload();
                plugin.getMessages().reload();
                plugin.getMessages().send(sender, "reload-success");
            }

            case "info" -> {

                if (!sender.hasPermission("evergreen.leaderboards.admin")) {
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
                }

                if (lb instanceof CommunityLeaderboard community) {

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

                if (!sender.hasPermission("evergreen.leaderboards.top")) {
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
                } else {
                    if (sender instanceof org.bukkit.entity.Player player) {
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

                    sender.sendMessage(MiniMessage.miniMessage().deserialize(
                            prevBtn + "<dark_gray>  |  </dark_gray><gray>Page </gray><white>" + finalPage + "</white><dark_gray>/</dark_gray><white>" + maxPages + "</white><dark_gray>  |  </dark_gray>" + nextBtn
                    ));
                }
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

            if (sender.hasPermission("evergreen.leaderboards.admin")) {
                list.add("reload");
                list.add("info");
            }

            if (sender.hasPermission("evergreen.leaderboards.top")) {
                list.add("top");
            }
        }

        if (args.length == 2) {

            if ((args[0].equalsIgnoreCase("info")
                    && sender.hasPermission("evergreen.leaderboards.admin"))
                    ||
                    (args[0].equalsIgnoreCase("top")
                            && sender.hasPermission("evergreen.leaderboards.top"))) {

                list.addAll(
                        plugin.getLeaderboardManager()
                                .getLeaderboardNames()
                );
            }
        }

        if (args.length == 3
                && args[0].equalsIgnoreCase("top")
                && sender.hasPermission("evergreen.leaderboards.top")) {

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