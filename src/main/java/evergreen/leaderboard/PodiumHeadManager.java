package evergreen.leaderboard;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import evergreen.Leaderboards;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Zero-lag automatic player-head updater for physical leaderboard podium ArmorStands.
 *
 * Design guarantees:
 * - Zero world/entity polling: stands are indexed by entity UUID + chunk coordinates and tagged via PDC.
 * - Zero main-thread Mojang/HTTP calls: profiles are fetched asynchronously via Paper's PlayerProfile#update()
 *   and cached in memory (12h TTL), or read directly from online players in O(1).
 * - Zero forced chunk loads during normal operation: unloaded stands catch up automatically via EntitiesLoadEvent.
 * - Dirty-only updates: only updates when a podium rank's player UUID or skin texture actually changes.
 */
public class PodiumHeadManager implements Listener {

    private static final long PROFILE_CACHE_TTL_MS = 12L * 60L * 60L * 1000L;
    private static final int MAX_PODIUM_RANK = 10;

    public record PodiumBinding(
            UUID entityUuid,
            String leaderboard,
            int rank,
            String worldName,
            int chunkX,
            int chunkZ,
            double x,
            double y,
            double z
    ) {}

    private record CachedProfile(PlayerProfile profile, String textureHash, long fetchedAtMs) {}

    public record AutoDetectReport(int boardsChecked, int boardsBound, int standsBound, List<String> details) {}

    private final Leaderboards plugin;
    private final File storageFile;

    private final NamespacedKey lbKey;
    private final NamespacedKey rankKey;
    private final NamespacedKey appliedUuidKey;
    private final NamespacedKey appliedSkinKey;

    // entityUuid -> binding
    private final Map<UUID, PodiumBinding> bindingsByEntity = new ConcurrentHashMap<>();
    // leaderboardName (lower) -> set of entityUuids bound to that board
    private final Map<String, Set<UUID>> entitiesByBoard = new ConcurrentHashMap<>();
    // "lb:rank" -> last known top UUID (for dirty detection)
    private final Map<String, UUID> lastTopUuid = new ConcurrentHashMap<>();
    // Quick O(1) lookup set of player UUIDs currently occupying any bound podium slot
    private final Set<UUID> activePodiumPlayers = ConcurrentHashMap.newKeySet();

    // Async textured profile cache
    private final Map<UUID, CachedProfile> profileCache = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<CachedProfile>> inFlightProfiles = new ConcurrentHashMap<>();

    public PodiumHeadManager(Leaderboards plugin) {
        this.plugin = plugin;
        this.storageFile = new File(plugin.getDataFolder(), "podium-heads.yml");
        this.lbKey = new NamespacedKey(plugin, "podium_lb");
        this.rankKey = new NamespacedKey(plugin, "podium_rank");
        this.appliedUuidKey = new NamespacedKey(plugin, "podium_player");
        this.appliedSkinKey = new NamespacedKey(plugin, "podium_skin");
    }

    public void load() {
        bindingsByEntity.clear();
        entitiesByBoard.clear();
        lastTopUuid.clear();
        activePodiumPlayers.clear();

        if (!storageFile.exists()) {
            return;
        }

        YamlConfiguration cfg = YamlConfiguration.loadConfiguration(storageFile);
        ConfigurationSection sec = cfg.getConfigurationSection("stands");
        if (sec == null) {
            return;
        }

        int loaded = 0;
        for (String key : sec.getKeys(false)) {
            try {
                UUID entityUuid = UUID.fromString(key);
                String lb = sec.getString(key + ".leaderboard", "").toLowerCase(Locale.ROOT);
                int rank = sec.getInt(key + ".rank", 0);
                String world = sec.getString(key + ".world", "");
                int cx = sec.getInt(key + ".chunkX", 0);
                int cz = sec.getInt(key + ".chunkZ", 0);
                double x = sec.getDouble(key + ".x", 0.0);
                double y = sec.getDouble(key + ".y", 0.0);
                double z = sec.getDouble(key + ".z", 0.0);
                if (lb.isEmpty() || rank < 1 || rank > MAX_PODIUM_RANK || world.isEmpty()) {
                    continue;
                }
                PodiumBinding binding = new PodiumBinding(entityUuid, lb, rank, world, cx, cz, x, y, z);
                indexBinding(binding);
                loaded++;
            } catch (IllegalArgumentException ignored) {}
        }

        if (loaded > 0) {
            plugin.getLogger().info("Loaded " + loaded + " leaderboard podium armor stand binding(s).");
            // Schedule a gentle catch-up refresh on loaded chunks 2s after startup/reload
            Bukkit.getScheduler().runTaskLater(plugin, () -> refreshAll(false), 40L);
        }
    }

    public void shutdown() {
        inFlightProfiles.clear();
    }

    private void indexBinding(PodiumBinding binding) {
        PodiumBinding prev = bindingsByEntity.put(binding.entityUuid(), binding);
        if (prev != null && !prev.leaderboard().equals(binding.leaderboard())) {
            Set<UUID> oldSet = entitiesByBoard.get(prev.leaderboard());
            if (oldSet != null) oldSet.remove(binding.entityUuid());
        }
        entitiesByBoard.computeIfAbsent(binding.leaderboard(), k -> ConcurrentHashMap.newKeySet())
                .add(binding.entityUuid());
    }

    private void saveAsync() {
        Map<UUID, PodiumBinding> snapshot = new LinkedHashMap<>(bindingsByEntity);
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> saveSnapshot(snapshot));
    }

    private synchronized void saveSnapshot(Map<UUID, PodiumBinding> snapshot) {
        YamlConfiguration cfg = new YamlConfiguration();
        for (PodiumBinding b : snapshot.values()) {
            String base = "stands." + b.entityUuid();
            cfg.set(base + ".leaderboard", b.leaderboard());
            cfg.set(base + ".rank", b.rank());
            cfg.set(base + ".world", b.worldName());
            cfg.set(base + ".chunkX", b.chunkX());
            cfg.set(base + ".chunkZ", b.chunkZ());
            cfg.set(base + ".x", Math.round(b.x() * 100.0) / 100.0);
            cfg.set(base + ".y", Math.round(b.y() * 100.0) / 100.0);
            cfg.set(base + ".z", Math.round(b.z() * 100.0) / 100.0);
        }
        try {
            cfg.save(storageFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed saving podium-heads.yml: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // Public API: Binding, Unbinding, Listing, Refreshing
    // -------------------------------------------------------------------------

    public PodiumBinding bindArmorStand(ArmorStand stand, Leaderboard lb, int rank) {
        if (stand == null || !stand.isValid() || lb == null || rank < 1 || rank > MAX_PODIUM_RANK) {
            return null;
        }
        String lbName = lb.getName().toLowerCase(Locale.ROOT);
        Location loc = stand.getLocation();
        Chunk chunk = loc.getChunk();

        PersistentDataContainer pdc = stand.getPersistentDataContainer();
        pdc.set(lbKey, PersistentDataType.STRING, lbName);
        pdc.set(rankKey, PersistentDataType.INTEGER, rank);
        // Clear applied markers so the head refreshes immediately
        pdc.remove(appliedUuidKey);
        pdc.remove(appliedSkinKey);

        PodiumBinding binding = new PodiumBinding(
                stand.getUniqueId(),
                lbName,
                rank,
                loc.getWorld().getName(),
                chunk.getX(),
                chunk.getZ(),
                loc.getX(),
                loc.getY(),
                loc.getZ()
        );
        indexBinding(binding);
        saveAsync();

        updateStandForRank(binding, lb, false);
        return binding;
    }

    public PodiumBinding unbindArmorStand(ArmorStand stand) {
        if (stand == null) return null;
        PersistentDataContainer pdc = stand.getPersistentDataContainer();
        pdc.remove(lbKey);
        pdc.remove(rankKey);
        pdc.remove(appliedUuidKey);
        pdc.remove(appliedSkinKey);

        PodiumBinding removed = bindingsByEntity.remove(stand.getUniqueId());
        if (removed != null) {
            Set<UUID> set = entitiesByBoard.get(removed.leaderboard());
            if (set != null) {
                set.remove(removed.entityUuid());
                if (set.isEmpty()) entitiesByBoard.remove(removed.leaderboard());
            }
            saveAsync();
        }
        return removed;
    }

    public ArmorStand findTargetArmorStand(Player player, double maxRange) {
        Location eye = player.getEyeLocation();
        Vector dir = eye.getDirection().normalize();
        ArmorStand best = null;
        double bestScore = Double.MAX_VALUE;

        for (Entity entity : player.getNearbyEntities(maxRange, maxRange, maxRange)) {
            if (!(entity instanceof ArmorStand stand) || !stand.isValid()) continue;
            Location center = stand.getLocation().clone().add(0, 1.0, 0);
            Vector toStand = center.toVector().subtract(eye.toVector());
            double dist = toStand.length();
            if (dist > maxRange || dist < 0.2) continue;

            double dot = toStand.clone().normalize().dot(dir);
            if (dot < 0.94) continue; // within ~20 degree cone

            double perpDist = toStand.clone().crossProduct(dir).length();
            if (perpDist > 0.85) continue;

            double score = perpDist * 3.0 + dist * 0.15;
            if (score < bestScore) {
                bestScore = score;
                best = stand;
            }
        }
        return best;
    }

    public List<PodiumBinding> getBindings(String lbFilter) {
        List<PodiumBinding> out = new ArrayList<>();
        if (lbFilter != null && !lbFilter.isBlank()) {
            Set<UUID> ids = entitiesByBoard.get(lbFilter.toLowerCase(Locale.ROOT));
            if (ids != null) {
                for (UUID id : ids) {
                    PodiumBinding b = bindingsByEntity.get(id);
                    if (b != null) out.add(b);
                }
            }
        } else {
            out.addAll(bindingsByEntity.values());
        }
        out.sort(Comparator.comparing(PodiumBinding::leaderboard).thenComparingInt(PodiumBinding::rank));
        return out;
    }

    /**
     * Called by Leaderboard implementations whenever their sorted cache changes.
     * Fast O(bound stands for that board) check; does zero work if top players didn't change.
     */
    public void onLeaderboardUpdated(Leaderboard lb) {
        if (lb == null || !plugin.isEnabled()) return;
        String lbName = lb.getName().toLowerCase(Locale.ROOT);
        Set<UUID> boundIds = entitiesByBoard.get(lbName);
        if (boundIds == null || boundIds.isEmpty()) return;

        // Collect which ranks are bound on this board
        Set<Integer> watchedRanks = new HashSet<>();
        for (UUID entityId : boundIds) {
            PodiumBinding b = bindingsByEntity.get(entityId);
            if (b != null) watchedRanks.add(b.rank());
        }

        boolean anyChanged = false;
        for (int rank : watchedRanks) {
            UUID currentTop = lb.getTopUuid(rank);
            String slotKey = lbName + ":" + rank;
            UUID prevTop = lastTopUuid.get(slotKey);
            if (!Objects.equals(prevTop, currentTop)) {
                if (currentTop != null) {
                    lastTopUuid.put(slotKey, currentTop);
                    activePodiumPlayers.add(currentTop);
                } else {
                    lastTopUuid.remove(slotKey);
                }
                anyChanged = true;
            }
        }

        if (!anyChanged) {
            return;
        }

        rebuildActivePodiumPlayers();
        for (UUID entityId : boundIds) {
            PodiumBinding b = bindingsByEntity.get(entityId);
            if (b != null) {
                updateStandForRank(b, lb, false);
            }
        }
    }

    public int refreshAll(boolean forceSkinRefetch) {
        if (forceSkinRefetch) {
            profileCache.clear();
        }
        int triggered = 0;
        LeaderboardManager mgr = plugin.getLeaderboardManager();
        if (mgr == null) return 0;

        for (PodiumBinding binding : bindingsByEntity.values()) {
            Leaderboard lb = mgr.getLeaderboard(binding.leaderboard());
            if (lb == null) continue;
            UUID topUuid = lb.getTopUuid(binding.rank());
            if (topUuid != null) {
                lastTopUuid.put(binding.leaderboard() + ":" + binding.rank(), topUuid);
            }
            updateStandForRank(binding, lb, forceSkinRefetch);
            triggered++;
        }
        rebuildActivePodiumPlayers();
        return triggered;
    }

    public int refreshLeaderboard(Leaderboard lb, boolean forceSkinRefetch) {
        if (lb == null) return 0;
        String lbName = lb.getName().toLowerCase(Locale.ROOT);
        Set<UUID> ids = entitiesByBoard.get(lbName);
        if (ids == null || ids.isEmpty()) return 0;

        int count = 0;
        for (UUID id : ids) {
            PodiumBinding b = bindingsByEntity.get(id);
            if (b == null) continue;
            if (forceSkinRefetch) {
                UUID topUuid = lb.getTopUuid(b.rank());
                if (topUuid != null) profileCache.remove(topUuid);
            }
            updateStandForRank(b, lb, forceSkinRefetch);
            count++;
        }
        rebuildActivePodiumPlayers();
        return count;
    }

    private void rebuildActivePodiumPlayers() {
        Set<UUID> next = new HashSet<>(lastTopUuid.values());
        activePodiumPlayers.retainAll(next);
        activePodiumPlayers.addAll(next);
    }

    // -------------------------------------------------------------------------
    // Async Auto-Detection Under Linked DecentHolograms Leaderboards
    // -------------------------------------------------------------------------

    /**
     * Async-friendly one-time auto-detector: loads each linked leaderboard hologram's surrounding
     * chunks via Paper's getChunkAtAsync (no main-thread freeze), finds the 3 podium ArmorStands
     * underneath (highest Y = #1, viewer-left = #2, viewer-right = #3), binds them, and updates heads.
     */
    public CompletableFuture<AutoDetectReport> autoDetectAndBind(Collection<Leaderboard> targetBoards) {
        List<Leaderboard> physical = new ArrayList<>();
        for (Leaderboard lb : targetBoards) {
            if (lb != null && lb.getHologramLocation() != null && lb.getHologramLocation().getWorld() != null) {
                physical.add(lb);
            }
        }
        if (physical.isEmpty()) {
            return CompletableFuture.completedFuture(new AutoDetectReport(0, 0, 0, List.of()));
        }

        CompletableFuture<AutoDetectReport> result = new CompletableFuture<>();
        AtomicInteger boardsBound = new AtomicInteger();
        AtomicInteger standsBound = new AtomicInteger();
        List<String> details = Collections.synchronizedList(new ArrayList<>());

        List<CompletableFuture<Void>> tasks = new ArrayList<>();
        for (Leaderboard lb : physical) {
            Location holo = lb.getHologramLocation();
            World world = holo.getWorld();
            int baseCx = holo.getBlockX() >> 4;
            int baseCz = holo.getBlockZ() >> 4;

            // Load the 3x3 chunk neighborhood around the hologram asynchronously (safe if podium crosses chunk border)
            List<CompletableFuture<Chunk>> chunkFutures = new ArrayList<>(9);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    chunkFutures.add(world.getChunkAtAsync(baseCx + dx, baseCz + dz, false));
                }
            }

            CompletableFuture<Void> boardTask = CompletableFuture.allOf(chunkFutures.toArray(new CompletableFuture[0]))
                    .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                        if (!plugin.isEnabled()) return;
                        int boundHere = detectPodiumForBoard(lb, holo, details);
                        if (boundHere > 0) {
                            boardsBound.incrementAndGet();
                            standsBound.addAndGet(boundHere);
                        }
                    }));
            tasks.add(boardTask);
        }

        CompletableFuture.allOf(tasks.toArray(new CompletableFuture[0])).whenComplete((v, err) -> {
            // Wait 2 ticks so all main-thread detectPodiumForBoard runnables finish cleanly
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                List<String> sortedDetails = new ArrayList<>(details);
                Collections.sort(sortedDetails);
                result.complete(new AutoDetectReport(physical.size(), boardsBound.get(), standsBound.get(), sortedDetails));
            }, 2L);
        });

        return result;
    }

    private int detectPodiumForBoard(Leaderboard lb, Location holo, List<String> details) {
        World world = holo.getWorld();
        if (world == null) return 0;

        List<ArmorStand> headStands = new ArrayList<>();
        List<ArmorStand> armoredStands = new ArrayList<>();

        for (Entity entity : world.getNearbyEntities(holo, 6.5, 8.0, 6.5)) {
            if (!(entity instanceof ArmorStand stand) || !stand.isValid()) continue;
            if (stand.isInvisible() || stand.isMarker()) continue;

            double dy = stand.getLocation().getY() - holo.getY();
            // Podium stands sit below the floating hologram (typically 1.5 to 6.5 blocks below)
            if (dy > 1.0 || dy < -7.5) continue;

            double dx = stand.getLocation().getX() - holo.getX();
            double dz = stand.getLocation().getZ() - holo.getZ();
            if (dx * dx + dz * dz > 6.0 * 6.0) continue;

            EntityEquipment eq = stand.getEquipment();
            if (eq == null) continue;
            ItemStack helmet = eq.getHelmet();
            if (helmet != null && helmet.getType() == Material.PLAYER_HEAD) {
                headStands.add(stand);
            } else if (hasAnyArmor(eq)) {
                armoredStands.add(stand);
            }
        }

        List<ArmorStand> candidates = headStands.size() >= 3 ? headStands : mergeCandidates(headStands, armoredStands);
        if (candidates.isEmpty()) {
            details.add(lb.getName() + ": no podium armor stands found nearby");
            return 0;
        }

        // Pick the 3 closest candidates to the hologram horizontally
        candidates.sort(Comparator.comparingDouble(s -> {
            double dx = s.getLocation().getX() - holo.getX();
            double dz = s.getLocation().getZ() - holo.getZ();
            return dx * dx + dz * dz;
        }));
        if (candidates.size() > 3) {
            candidates = new ArrayList<>(candidates.subList(0, 3));
        }

        // Identify #1: highest Y (tie-break by closest to hologram horizontal center)
        ArmorStand first = candidates.stream()
                .max(Comparator.comparingDouble((ArmorStand s) -> Math.round(s.getLocation().getY() * 4.0) / 4.0)
                        .thenComparingDouble(s -> {
                            double dx = s.getLocation().getX() - holo.getX();
                            double dz = s.getLocation().getZ() - holo.getZ();
                            return -(dx * dx + dz * dz);
                        }))
                .orElse(candidates.get(0));

        List<ArmorStand> others = new ArrayList<>();
        for (ArmorStand s : candidates) {
            if (s != first) others.add(s);
        }

        // Compute average facing direction of the podium stands to determine viewer-left (#2) vs viewer-right (#3)
        // If stands face F = (Fx, 0, Fz), then from a viewer standing in front looking back at them,
        // viewer's LEFT is (-Fz, 0, Fx).
        double fx = 0.0;
        double fz = 0.0;
        for (ArmorStand s : candidates) {
            Vector facing = s.getLocation().getDirection();
            fx += facing.getX();
            fz += facing.getZ();
        }
        if (fx * fx + fz * fz < 0.001) {
            // Fallback: vector from hologram toward safe visit spot if stands didn't provide a clear facing
            Location visit = plugin.getLeaderboardManager().resolveVisitLocation(lb);
            if (visit != null) {
                fx = visit.getX() - holo.getX();
                fz = visit.getZ() - holo.getZ();
            } else {
                fz = 1.0;
            }
        }
        double leftX = -fz;
        double leftZ = fx;

        others.sort((a, b) -> {
            double dotA = (a.getLocation().getX() - first.getLocation().getX()) * leftX
                    + (a.getLocation().getZ() - first.getLocation().getZ()) * leftZ;
            double dotB = (b.getLocation().getX() - first.getLocation().getX()) * leftX
                    + (b.getLocation().getZ() - first.getLocation().getZ()) * leftZ;
            return Double.compare(dotB, dotA); // higher viewer-left projection = #2 (left), lower = #3 (right)
        });

        int bound = 0;
        bindArmorStand(first, lb, 1);
        bound++;
        if (others.size() >= 1) {
            bindArmorStand(others.get(0), lb, 2);
            bound++;
        }
        if (others.size() >= 2) {
            bindArmorStand(others.get(1), lb, 3);
            bound++;
        }

        details.add(lb.getName() + ": bound " + bound + " stand(s) (#1"
                + (bound >= 2 ? ", #2" : "") + (bound >= 3 ? ", #3" : "") + ")");
        return bound;
    }

    private List<ArmorStand> mergeCandidates(List<ArmorStand> primary, List<ArmorStand> secondary) {
        List<ArmorStand> merged = new ArrayList<>(primary);
        merged.addAll(secondary);
        return merged;
    }

    private boolean hasAnyArmor(EntityEquipment eq) {
        return (eq.getChestplate() != null && !eq.getChestplate().getType().isAir())
                || (eq.getLeggings() != null && !eq.getLeggings().getType().isAir())
                || (eq.getBoots() != null && !eq.getBoots().getType().isAir());
    }

    // -------------------------------------------------------------------------
    // Core Zero-Lag Update Pipeline
    // -------------------------------------------------------------------------

    private void updateStandForRank(PodiumBinding binding, Leaderboard lb, boolean force) {
        World world = Bukkit.getWorld(binding.worldName());
        if (world == null || !world.isChunkLoaded(binding.chunkX(), binding.chunkZ())) {
            // Never force-load chunks; EntitiesLoadEvent will catch this stand up when a player walks near!
            return;
        }

        UUID topUuid = lb.getTopUuid(binding.rank());
        if (topUuid == null) {
            return;
        }

        Entity entity = Bukkit.getEntity(binding.entityUuid());
        if (!(entity instanceof ArmorStand stand) || !stand.isValid()) {
            return;
        }

        String topUuidStr = topUuid.toString();
        PersistentDataContainer pdc = stand.getPersistentDataContainer();
        String appliedUuid = pdc.get(appliedUuidKey, PersistentDataType.STRING);
        String appliedSkin = pdc.get(appliedSkinKey, PersistentDataType.STRING);

        // Fast-path: check in-memory cached profile
        CachedProfile cached = getFreshCachedProfile(topUuid);
        if (cached != null) {
            if (!force && topUuidStr.equals(appliedUuid) && Objects.equals(appliedSkin, cached.textureHash())) {
                return; // Already up to date! Zero work.
            }
            applyHeadToStand(stand, topUuid, cached);
            return;
        }

        // If player is online right now, read their profile directly on main thread with ZERO network I/O!
        Player online = Bukkit.getPlayer(topUuid);
        if (online != null && online.isOnline()) {
            PlayerProfile onlineProfile = online.getPlayerProfile();
            if (onlineProfile.hasTextures()) {
                CachedProfile fresh = new CachedProfile(onlineProfile, extractTextureHash(onlineProfile), System.currentTimeMillis());
                profileCache.put(topUuid, fresh);
                if (!force && topUuidStr.equals(appliedUuid) && Objects.equals(appliedSkin, fresh.textureHash())) {
                    return;
                }
                applyHeadToStand(stand, topUuid, fresh);
                return;
            }
        }

        // Otherwise resolve asynchronously via Paper's PlayerProfile#update() (never blocks main thread!)
        String knownName = lb.getTopName(binding.rank());
        fetchProfileAsync(topUuid, knownName).thenAccept(resolved -> {
            if (resolved == null || !plugin.isEnabled()) return;
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!plugin.isEnabled()) return;
                World w = Bukkit.getWorld(binding.worldName());
                if (w == null || !w.isChunkLoaded(binding.chunkX(), binding.chunkZ())) return;
                // Re-verify this player is still at this rank before applying!
                if (!topUuid.equals(lb.getTopUuid(binding.rank()))) return;

                Entity e = Bukkit.getEntity(binding.entityUuid());
                if (!(e instanceof ArmorStand loadedStand) || !loadedStand.isValid()) return;

                PersistentDataContainer latestPdc = loadedStand.getPersistentDataContainer();
                if (!force
                        && topUuidStr.equals(latestPdc.get(appliedUuidKey, PersistentDataType.STRING))
                        && Objects.equals(latestPdc.get(appliedSkinKey, PersistentDataType.STRING), resolved.textureHash())) {
                    return;
                }
                applyHeadToStand(loadedStand, topUuid, resolved);
            });
        });
    }

    private CachedProfile getFreshCachedProfile(UUID uuid) {
        CachedProfile cached = profileCache.get(uuid);
        if (cached == null) return null;
        if (System.currentTimeMillis() - cached.fetchedAtMs() > PROFILE_CACHE_TTL_MS) {
            profileCache.remove(uuid, cached);
            return null;
        }
        return cached;
    }

    private CompletableFuture<CachedProfile> fetchProfileAsync(UUID uuid, String knownName) {
        CachedProfile existing = getFreshCachedProfile(uuid);
        if (existing != null) {
            return CompletableFuture.completedFuture(existing);
        }

        return inFlightProfiles.computeIfAbsent(uuid, id -> {
            String safeName = (knownName != null && !knownName.isBlank()) ? knownName : null;
            if (safeName == null) {
                safeName = Bukkit.getOfflinePlayer(id).getName();
            }
            PlayerProfile profile = Bukkit.createProfile(id, safeName);
            return profile.update().handle((updated, err) -> {
                inFlightProfiles.remove(id);
                if (err != null || updated == null) {
                    return null;
                }
                CachedProfile cp = new CachedProfile(updated, extractTextureHash(updated), System.currentTimeMillis());
                profileCache.put(id, cp);
                return cp;
            });
        });
    }

    private void applyHeadToStand(ArmorStand stand, UUID playerUuid, CachedProfile cached) {
        EntityEquipment eq = stand.getEquipment();
        if (eq == null) return;

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        if (head.getItemMeta() instanceof SkullMeta meta) {
            meta.setPlayerProfile(cached.profile());
            String displayName = cached.profile().getName();
            if (displayName != null && !displayName.isBlank()) {
                meta.displayName(Component.text(displayName, NamedTextColor.WHITE)
                        .decoration(TextDecoration.ITALIC, false));
            }
            head.setItemMeta(meta);
        }

        eq.setHelmet(head);

        PersistentDataContainer pdc = stand.getPersistentDataContainer();
        pdc.set(appliedUuidKey, PersistentDataType.STRING, playerUuid.toString());
        pdc.set(appliedSkinKey, PersistentDataType.STRING, cached.textureHash());
    }

    private static String extractTextureHash(PlayerProfile profile) {
        if (profile == null) return "";
        for (ProfileProperty prop : profile.getProperties()) {
            if ("textures".equals(prop.getName()) && prop.getValue() != null) {
                return Integer.toHexString(prop.getValue().hashCode());
            }
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // Listeners: Chunk-Load Catch-Up & Fresh Skin on Join
    // -------------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (bindingsByEntity.isEmpty()) return;
        LeaderboardManager mgr = plugin.getLeaderboardManager();
        if (mgr == null) return;

        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof ArmorStand stand)) continue;

            PodiumBinding binding = bindingsByEntity.get(stand.getUniqueId());
            if (binding == null) {
                // Self-heal if entity has PDC tag (e.g. restored from backup)
                PersistentDataContainer pdc = stand.getPersistentDataContainer();
                String lbName = pdc.get(lbKey, PersistentDataType.STRING);
                Integer rank = pdc.get(rankKey, PersistentDataType.INTEGER);
                if (lbName == null || rank == null) continue;
                Location loc = stand.getLocation();
                binding = new PodiumBinding(
                        stand.getUniqueId(),
                        lbName.toLowerCase(Locale.ROOT),
                        rank,
                        loc.getWorld().getName(),
                        loc.getBlockX() >> 4,
                        loc.getBlockZ() >> 4,
                        loc.getX(),
                        loc.getY(),
                        loc.getZ()
                );
                indexBinding(binding);
                saveAsync();
            }

            Leaderboard lb = mgr.getLeaderboard(binding.leaderboard());
            if (lb != null) {
                updateStandForRank(binding, lb, false);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (!activePodiumPlayers.contains(uuid)) {
            return; // O(1) instant exit for 99% of joins!
        }

        PlayerProfile liveProfile = player.getPlayerProfile();
        if (!liveProfile.hasTextures()) return;

        String newHash = extractTextureHash(liveProfile);
        CachedProfile prev = profileCache.get(uuid);
        CachedProfile fresh = new CachedProfile(liveProfile, newHash, System.currentTimeMillis());
        profileCache.put(uuid, fresh);

        // If their skin changed since last cached, update any currently loaded stands showing them!
        if (prev != null && Objects.equals(prev.textureHash(), newHash)) {
            return;
        }

        LeaderboardManager mgr = plugin.getLeaderboardManager();
        if (mgr == null) return;
        for (PodiumBinding binding : bindingsByEntity.values()) {
            Leaderboard lb = mgr.getLeaderboard(binding.leaderboard());
            if (lb != null && uuid.equals(lb.getTopUuid(binding.rank()))) {
                updateStandForRank(binding, lb, false);
            }
        }
    }
}
