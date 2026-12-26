package plugin;

import com.destroystokyo.paper.entity.Pathfinder;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.IronGolem;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.Villager;
import org.bukkit.entity.memory.MemoryKey;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityBreedEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetLivingEntityEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.logging.Level;

/** Villager tracking, bed and job searches, raid integration and iron golem behavior. */
public final class BetterVillagers implements Listener, CommandExecutor {
    private static final double GOLEM_FLEE_DISTANCE = 6.0;
    private static final double GOLEM_REQUIRED_SEPARATION = 5.0;
    private static final double GOLEM_CLOSE_RANGE = 10.0;
    private static final double GOLEM_CLOSE_RANGE_SQUARED = GOLEM_CLOSE_RANGE * GOLEM_CLOSE_RANGE;
    private static final double GOLEM_NOTICE_HORIZONTAL_RANGE = 15.0;
    private static final double GOLEM_NOTICE_VERTICAL_RANGE = 10.0;
    private static final double GOLEM_VILLAGER_DETECTION_RANGE = 16.0;
    private static final double MIN_GOLEM_RATE = 0.0;
    private static final double MAX_GOLEM_RATE = 10.0;

    private static final String GOLEM_RATE_PATH = "better-villagers.golem-rate";

    private final JavaPlugin plugin;
    private final Map<UUID, GolemFleeState> fleeingGolems = new HashMap<>();
    private final Set<UUID> managedGolemMemories = new HashSet<>();
    private BukkitTask tickTask;
    private double golemRate;
    private boolean raidBoost;
    private Raid raidSystem;
    private VillagePaths villagePaths;
    private VillagerRespawns villagerRespawns;

    public BetterVillagers(JavaPlugin plugin) {
        this.plugin = plugin;
        this.golemRate = loadGolemRate();
    }

    public void register() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        PluginCommand command = plugin.getCommand("vgolemrate");
        if (command == null) {
            throw new IllegalStateException("The vgolemrate command is missing from plugin.yml.");
        }
        command.setExecutor(this);
        raidSystem = new Raid(plugin, this);
        raidSystem.register();
        villagerRespawns = new VillagerRespawns(plugin, raidSystem);
        villagerRespawns.register();
        try {
            villagePaths = new VillagePaths(plugin);
            villagePaths.start();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE,
                    "Extended villager paths require the Paper 1.18.2 POI API. Using vanilla range.", ex);
        }
        tickTask = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 10L);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!command.getName().equalsIgnoreCase("vgolemrate")) {
            return false;
        }
        if (args.length != 1) {
            sender.sendMessage(ChatColor.YELLOW + "Usage: /vgolemrate <multiplier>");
            sender.sendMessage(
                    ChatColor.GRAY
                            + "Choose a number from 0 to 10. Decimals are allowed; 1 is normal.");
            return true;
        }

        final double requestedRate;
        try {
            requestedRate = Double.parseDouble(args[0]);
        } catch (NumberFormatException exception) {
            sender.sendMessage(ChatColor.RED + "The multiplier must be a number from 0 to 10.");
            return true;
        }
        if (!Double.isFinite(requestedRate)
                || requestedRate < MIN_GOLEM_RATE
                || requestedRate > MAX_GOLEM_RATE) {
            sender.sendMessage(ChatColor.RED + "The multiplier must be between 0 and 10.");
            return true;
        }

        double previousRate = effectiveGolemRate();
        golemRate = requestedRate;
        plugin.getConfig().set(GOLEM_RATE_PATH, golemRate);
        plugin.saveConfig();
        sender.sendMessage(
                ChatColor.GREEN
                        + "Village iron golem spawn rate set to "
                        + formatRate(golemRate)
                        + "x normal.");
        if (effectiveGolemRate() < previousRate) {
            int removed = removeExcessLoadedGolems();
            sender.sendMessage(ChatColor.GRAY + "Removed " + removed + " excess loaded golem(s).");
        }
        return true;
    }

    public void shutdown() {
        if (villagerRespawns != null) villagerRespawns.shutdown();
        if (villagePaths != null) villagePaths.stop();
        if (raidSystem != null) {
            raidSystem.shutdown();
        }
        if (tickTask != null) {
            tickTask.cancel();
        }
        for (GolemFleeState state : fleeingGolems.values()) {
            if (state.golem.isValid()) {
                state.golem.getPathfinder().stopPathfinding();
                state.golem.setTarget(null);
            }
        }
        fleeingGolems.clear();
        clearManagedGolemMemories();
    }

    double effectiveGolemRate() {
        return golemRate * (raidBoost ? 3.0 : 1.0);
    }

    void setRaidBoost(boolean enabled) {
        double previous = effectiveGolemRate();
        raidBoost = enabled;
        if (effectiveGolemRate() < previous) {
            removeExcessLoadedGolems();
        }
    }

    /** Villager breeding is disabled, including vanilla breeding. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVanillaVillagerBreed(EntityBreedEvent event) {
        if (event.getEntity() instanceof Villager) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onVillagerBreedingSpawn(CreatureSpawnEvent event) {
        if (event.getEntity() instanceof Villager
                && event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.BREEDING) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Villager villager
                    && managedGolemMemories.remove(villager.getUniqueId())) {
                villager.setMemory(MemoryKey.GOLEM_DETECTED_RECENTLY, null);
            }
            if (entity instanceof IronGolem golem) {
                GolemFleeState state = fleeingGolems.remove(golem.getUniqueId());
                if (state != null && golem.isValid()) {
                    golem.getPathfinder().stopPathfinding();
                    golem.setTarget(null);
                }
            }
        }
    }

    /** Cancels a golem's target selection when that target is vertically unsafe. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onIronGolemTarget(EntityTargetLivingEntityEvent event) {
        if (!(event.getEntity() instanceof IronGolem golem)) {
            return;
        }
        LivingEntity target = event.getTarget();
        if (target != null && !(target instanceof Player)) {
            GolemFleeState state = fleeingGolems.remove(golem.getUniqueId());
            if (state != null) golem.getPathfinder().stopPathfinding();
            return;
        }
        if (target != null && isVerticallyUnsafeTarget(golem, target)) {
            event.setCancelled(true);
            startGolemFlee(golem, target);
        }
    }

    /** Damage events are a second guard if target selection was missed. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onIronGolemDamage(EntityDamageByEntityEvent event) {
        if (!(event.getDamager() instanceof IronGolem golem)
                || !(event.getEntity() instanceof LivingEntity target)
                || !isVerticallyUnsafeTarget(golem, target)) {
            return;
        }
        event.setCancelled(true);
        startGolemFlee(golem, target);
    }

    /** Limits the iron drop from an iron golem to one ingot. */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onIronGolemDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof IronGolem golem)) {
            return;
        }
        event.getDrops().removeIf(drop -> drop.getType() == Material.IRON_INGOT);
        if (Boolean.TRUE.equals(golem.getWorld().getGameRuleValue(GameRule.DO_MOB_LOOT))) {
            event.getDrops().add(new ItemStack(Material.IRON_INGOT, 1));
        }
    }

    /** Alerts nearby iron golems when a player damages a villager. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onVillagerAttacked(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Villager villager)) {
            return;
        }
        Player attacker = findPlayerAttacker(event.getDamager());
        if (attacker == null || !attacker.getWorld().equals(villager.getWorld())) {
            return;
        }

        List<UUID> alertedGolems = new ArrayList<>();
        Location villagerLocation = villager.getLocation();
        for (Entity entity :
                villager.getNearbyEntities(
                        GOLEM_NOTICE_HORIZONTAL_RANGE,
                        GOLEM_NOTICE_VERTICAL_RANGE,
                        GOLEM_NOTICE_HORIZONTAL_RANGE)) {
            if (entity instanceof IronGolem golem
                    && isWithinGolemNoticeRange(golem.getLocation(), villagerLocation)) {
                alertedGolems.add(golem.getUniqueId());
            }
        }
        if (alertedGolems.isEmpty()) {
            return;
        }

        UUID attackerId = attacker.getUniqueId();
        Bukkit.getScheduler()
                .runTask(
                        plugin,
                        () -> {
                            Entity currentAttacker = Bukkit.getEntity(attackerId);
                            if (!(currentAttacker instanceof Player player) || !player.isOnline()) {
                                return;
                            }
                            for (UUID golemId : alertedGolems) {
                                Entity entity = Bukkit.getEntity(golemId);
                                if (entity instanceof IronGolem golem
                                        && golem.isValid()
                                        && !golem.isDead()
                                        && golem.getWorld().equals(player.getWorld())) {
                                    golem.setTarget(player);
                                }
                            }
                        });
    }

    /** Reduces the chance of a natural village-defense spawn when the multiplier is below 1. */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onNaturalGolemSpawnRateLimit(CreatureSpawnEvent event) {
        if (event.getEntity() instanceof IronGolem
                && event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.VILLAGE_DEFENSE
                && effectiveGolemRate() < 1.0
                && ThreadLocalRandom.current().nextDouble() >= effectiveGolemRate()) {
            event.setCancelled(true);
        }
    }

    /** Adds statistically scaled extra golems after each successful village-defense spawn. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onNaturalGolemSpawnRateBoost(CreatureSpawnEvent event) {
        if (!(event.getEntity() instanceof IronGolem)
                || event.getSpawnReason() != CreatureSpawnEvent.SpawnReason.VILLAGE_DEFENSE
                || effectiveGolemRate() <= 1.0) {
            return;
        }

        double extraRate = effectiveGolemRate() - 1.0;
        int extraGolems = (int) Math.floor(extraRate);
        if (ThreadLocalRandom.current().nextDouble() < extraRate - extraGolems) {
            extraGolems++;
        }
        if (extraGolems <= 0) {
            return;
        }

        World world = event.getLocation().getWorld();
        Location origin = event.getLocation().clone();
        int additionalCount = extraGolems;
        plugin.getServer()
                .getScheduler()
                .runTask(plugin, () -> spawnExtraGolems(world, origin, additionalCount));
    }

    private double loadGolemRate() {
        double configuredRate = plugin.getConfig().getDouble(GOLEM_RATE_PATH, 1.0);
        if (!Double.isFinite(configuredRate)
                || configuredRate < MIN_GOLEM_RATE
                || configuredRate > MAX_GOLEM_RATE) {
            plugin.getLogger()
                    .warning(
                            "Invalid "
                                    + GOLEM_RATE_PATH
                                    + " value; using the default rate of 1.0.");
            return 1.0;
        }
        return configuredRate;
    }

    private static Player findPlayerAttacker(Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        if (damager instanceof Projectile projectile) {
            ProjectileSource shooter = projectile.getShooter();
            if (shooter instanceof Player player) {
                return player;
            }
        }
        return null;
    }

    private static boolean isWithinGolemNoticeRange(Location golem, Location villager) {
        if (!golem.getWorld().equals(villager.getWorld())) {
            return false;
        }
        return Math.abs(golem.getX() - villager.getX()) <= GOLEM_NOTICE_HORIZONTAL_RANGE
                && Math.abs(golem.getZ() - villager.getZ()) <= GOLEM_NOTICE_HORIZONTAL_RANGE
                && Math.abs(golem.getY() - villager.getY()) <= GOLEM_NOTICE_VERTICAL_RANGE;
    }

    private void spawnExtraGolems(World world, Location origin, int requestedCount) {
        if (world == null
                || !world.isChunkLoaded(origin.getBlockX() >> 4, origin.getBlockZ() >> 4)) {
            return;
        }

        // Avoid adding a full batch when villagers are replacing a missing golem.
        // The original spawn is already present by the time this task runs.
        int cap = (int) Math.ceil(effectiveGolemRate());
        int nearbyGolems = countNearbyGolems(world, origin, cap);
        requestedCount = Math.min(requestedCount, Math.max(0, cap - nearbyGolems));
        if (requestedCount == 0) {
            return;
        }

        List<Location> candidates = new ArrayList<>();
        double[] radii = {2.5, 4.5, 6.5};
        int[] verticalOffsets = {0, 1, -1};
        double startingAngle = ThreadLocalRandom.current().nextDouble(0.0, 2.0 * Math.PI);
        for (double radius : radii) {
            for (int angleIndex = 0; angleIndex < 16; angleIndex++) {
                double angle = startingAngle + angleIndex * (2.0 * Math.PI / 16.0);
                int blockX = origin.getBlockX() + (int) Math.round(Math.cos(angle) * radius);
                int blockZ = origin.getBlockZ() + (int) Math.round(Math.sin(angle) * radius);
                for (int yOffset : verticalOffsets) {
                    Location candidate =
                            new Location(
                                    world,
                                    blockX + 0.5,
                                    origin.getBlockY() + yOffset,
                                    blockZ + 0.5);
                    if (world.isChunkLoaded(
                            candidate.getBlockX() >> 4, candidate.getBlockZ() >> 4)) {
                        candidates.add(candidate);
                    }
                }
            }
        }
        Collections.shuffle(candidates, ThreadLocalRandom.current());

        int spawned = 0;
        for (Location candidate : candidates) {
            if (!hasGolemSpawnSpace(world, candidate)) {
                continue;
            }
            try {
                world.spawn(candidate, IronGolem.class, CreatureSpawnEvent.SpawnReason.CUSTOM);
                spawned++;
                if (spawned >= requestedCount) {
                    return;
                }
            } catch (IllegalArgumentException exception) {
                // The server or another plugin may reject this location. Try another candidate.
            }
        }

        if (spawned < requestedCount) {
            plugin.getLogger()
                    .fine(
                            "Could only place "
                                    + spawned
                                    + " of "
                                    + requestedCount
                                    + " extra village iron golems at "
                                    + origin.getBlockX()
                                    + ", "
                                    + origin.getBlockY()
                                    + ", "
                                    + origin.getBlockZ()
                                    + ".");
        }
    }

    private static boolean hasGolemSpawnSpace(World world, Location candidate) {
        int blockX = candidate.getBlockX();
        int blockY = candidate.getBlockY();
        int blockZ = candidate.getBlockZ();
        Block floor = world.getBlockAt(blockX, blockY - 1, blockZ);
        if (!floor.getType().isSolid()) {
            return false;
        }
        for (int y = blockY; y < blockY + 3; y++) {
            if (!world.getBlockAt(blockX, y, blockZ).isPassable()) {
                return false;
            }
        }
        for (Entity entity : world.getNearbyEntities(candidate, 1.25, 3.0, 1.25)) {
            if (entity instanceof LivingEntity
                    && Math.abs(entity.getLocation().getX() - candidate.getX()) < 1.25
                    && Math.abs(entity.getLocation().getY() - candidate.getY()) < 3.0
                    && Math.abs(entity.getLocation().getZ() - candidate.getZ()) < 1.25) {
                return false;
            }
        }
        return true;
    }

    private static String formatRate(double rate) {
        return java.math.BigDecimal.valueOf(rate).stripTrailingZeros().toPlainString();
    }

    private void tick() {
        detectUnsafeGolemTargets();
        updateVillagerGolemMemories();
        long now = System.currentTimeMillis();
        for (GolemFleeState state : new ArrayList<>(fleeingGolems.values())) {
            tickGolemFlee(state, now);
        }
    }

    /** Adjusts the local golem detection threshold used by each villager. */
    private void updateVillagerGolemMemories() {
        if (effectiveGolemRate() <= 1.0) {
            clearManagedGolemMemories();
            return;
        }
        for (World world : Bukkit.getWorlds()) {
            for (Villager villager : world.getEntitiesByClass(Villager.class)) {
                if (!villager.isValid() || villager.isDead() || !villager.isAdult()) {
                    continue;
                }
                int cap = localGolemCap(villager);
                int nearby = countNearbyGolems(world, villager.getLocation(), cap);
                if (nearby >= cap) {
                    villager.setMemory(MemoryKey.GOLEM_DETECTED_RECENTLY, true);
                    managedGolemMemories.add(villager.getUniqueId());
                } else if (nearby > 0) {
                    villager.setMemory(MemoryKey.GOLEM_DETECTED_RECENTLY, null);
                    managedGolemMemories.remove(villager.getUniqueId());
                } else if (managedGolemMemories.remove(villager.getUniqueId())) {
                    villager.setMemory(MemoryKey.GOLEM_DETECTED_RECENTLY, null);
                }
            }
        }
    }

    private void clearManagedGolemMemories() {
        for (UUID id : managedGolemMemories) {
            Entity entity = Bukkit.getEntity(id);
            if (entity instanceof Villager villager && villager.isValid()) {
                villager.setMemory(MemoryKey.GOLEM_DETECTED_RECENTLY, null);
            }
        }
        managedGolemMemories.clear();
    }

    private int localGolemCap(Villager villager) {
        double rate = effectiveGolemRate();
        int whole = (int) Math.floor(rate);
        double fraction = rate - whole;
        // A stable choice avoids changing the target on every tick.
        long bits = villager.getUniqueId().getMostSignificantBits();
        double sample = (bits >>> 11) * 0x1.0p-53;
        return whole + (sample < fraction ? 1 : 0);
    }

    /** Applies a reduced threshold to golems near loaded villagers. */
    private int removeExcessLoadedGolems() {
        int removed = 0;
        for (World world : Bukkit.getWorlds()) {
            for (Villager villager : world.getEntitiesByClass(Villager.class)) {
                if (!villager.isValid() || villager.isDead() || !villager.isAdult()) {
                    continue;
                }
                List<IronGolem> nearby = new ArrayList<>();
                for (Entity entity :
                        villager.getNearbyEntities(
                                GOLEM_VILLAGER_DETECTION_RANGE,
                                GOLEM_VILLAGER_DETECTION_RANGE,
                                GOLEM_VILLAGER_DETECTION_RANGE)) {
                    if (entity instanceof IronGolem golem && golem.isValid() && !golem.isDead()) {
                        nearby.add(golem);
                    }
                }
                int excess = nearby.size() - localGolemCap(villager);
                for (IronGolem golem : nearby) {
                    if (excess <= 0) {
                        break;
                    }
                    if (golem.isPlayerCreated() || golem.getCustomName() != null) {
                        continue;
                    }
                    golem.remove();
                    fleeingGolems.remove(golem.getUniqueId());
                    excess--;
                    removed++;
                }
            }
        }
        return removed;
    }

    private static int countNearbyGolems(World world, Location center, int stopAt) {
        int count = 0;
        for (Entity entity :
                world.getNearbyEntities(
                        center,
                        GOLEM_VILLAGER_DETECTION_RANGE,
                        GOLEM_VILLAGER_DETECTION_RANGE,
                        GOLEM_VILLAGER_DETECTION_RANGE)) {
            if (entity instanceof IronGolem golem && golem.isValid() && !golem.isDead()) {
                count++;
                if (count >= stopAt) {
                    break;
                }
            }
        }
        return count;
    }

    private void detectUnsafeGolemTargets() {
        for (World world : Bukkit.getWorlds()) {
            for (IronGolem golem : world.getEntitiesByClass(IronGolem.class)) {
                LivingEntity target = golem.getTarget();
                if (target != null && isVerticallyUnsafeTarget(golem, target)) {
                    startGolemFlee(golem, target);
                }
            }
        }
    }

    private void startGolemFlee(IronGolem golem, LivingEntity target) {
        GolemFleeState state = fleeingGolems.get(golem.getUniqueId());
        if (state == null || !state.target.getUniqueId().equals(target.getUniqueId())) {
            fleeingGolems.put(
                    golem.getUniqueId(),
                    new GolemFleeState(golem, target, golem.getLocation().clone()));
            golem.getPathfinder().stopPathfinding();
        }
        golem.setTarget(null);
    }

    private static boolean isVerticallyUnsafeTarget(IronGolem golem, LivingEntity target) {
        if (!(target instanceof Player) || !golem.getWorld().equals(target.getWorld())) {
            return false;
        }
        double verticalDifference =
                target.getBoundingBox().getMinY() - golem.getBoundingBox().getMinY();
        if (verticalDifference <= -2.0) {
            return true;
        }
        return verticalDifference >= 3.0
                && golem.getLocation().distanceSquared(target.getLocation())
                        < GOLEM_CLOSE_RANGE_SQUARED;
    }

    private void tickGolemFlee(GolemFleeState state, long now) {
        IronGolem golem = state.golem;
        LivingEntity target = state.target;
        if (!golem.isValid()
                || golem.isDead()
                || !target.isValid()
                || target.isDead()
                || !golem.getWorld().equals(target.getWorld())) {
            fleeingGolems.remove(golem.getUniqueId());
            return;
        }
        LivingEntity currentTarget = golem.getTarget();
        if (currentTarget != null && !(currentTarget instanceof Player)) {
            fleeingGolems.remove(golem.getUniqueId());
            golem.getPathfinder().stopPathfinding();
            return;
        }
        if (!isVerticallyUnsafeTarget(golem, target)) {
            fleeingGolems.remove(golem.getUniqueId());
            golem.getPathfinder().stopPathfinding();
            return;
        }

        golem.setTarget(null);
        boolean movedFiveBlocks =
                horizontalDistanceSquared(golem.getLocation(), state.origin) >= 25.0;
        boolean threatTooClose = golem.getLocation().distanceSquared(target.getLocation()) < 25.0;
        if ((!movedFiveBlocks || threatTooClose) && now >= state.nextMoveAt) {
            Pathfinder.PathResult path = findGolemFleePath(golem, target);
            if (path != null) {
                golem.getPathfinder().moveTo(path, 1.0);
            }
            state.nextMoveAt = now + 500L;
        } else if (movedFiveBlocks && !threatTooClose) {
            golem.getPathfinder().stopPathfinding();
        }
    }

    private Pathfinder.PathResult findGolemFleePath(IronGolem golem, LivingEntity target) {
        Location current = golem.getLocation();
        Vector away = current.toVector().subtract(target.getLocation().toVector());
        away.setY(0.0);
        double baseAngle;
        if (away.lengthSquared() < 0.0001) {
            baseAngle = (Math.abs(golem.getUniqueId().hashCode()) % 360) * Math.PI / 180.0;
        } else {
            baseAngle = Math.atan2(away.getZ(), away.getX());
        }

        double[] offsets = {0.0, 0.45, -0.45, 0.9, -0.9, 1.35, -1.35};
        for (double offset : offsets) {
            double angle = baseAngle + offset;
            Location candidate =
                    current.clone()
                            .add(
                                    Math.cos(angle) * GOLEM_FLEE_DISTANCE,
                                    0.0,
                                    Math.sin(angle) * GOLEM_FLEE_DISTANCE);
            Pathfinder.PathResult path = golem.getPathfinder().findPath(candidate);
            if (path == null || path.getFinalPoint() == null) continue;
            if (path.getFinalPoint().distanceSquared(target.getLocation())
                            >= GOLEM_REQUIRED_SEPARATION * GOLEM_REQUIRED_SEPARATION
                    && horizontalDistanceSquared(path.getFinalPoint(), current)
                            >= GOLEM_REQUIRED_SEPARATION * GOLEM_REQUIRED_SEPARATION) {
                return path;
            }
        }
        return null;
    }

    private static double horizontalDistanceSquared(Location first, Location second) {
        double dx = first.getX() - second.getX();
        double dz = first.getZ() - second.getZ();
        return dx * dx + dz * dz;
    }

    /**
     * Paper 1.18.2 hard-codes a 48-block POI search independently of the navigation
     * range. Use its loaded POI index, pathfinder and ticket system for the outer
     * ring. Keep vanilla AI in charge of moving, working, sleeping and releasing POIs.
     *
     * These version-specific calls are resolved once, so the project can still
     * compile against paper-api alone. No access to private server fields is needed.
     */
    private static final class VillagePaths implements Runnable {
        private static final int NORMAL = 48;
        private static final int RANGE = NORMAL * 2;
        private static final int SCAN_INTERVAL = 100;
        private static final UUID RANGE_ID = UUID.fromString("23fce849-3345-4674-a516-939a79fe34fa");

        private final JavaPlugin plugin;
        private final ArrayDeque<UUID> queue = new ArrayDeque<>();
        private final Map<Villager.Profession, Object> jobFilters = new EnumMap<>(Villager.Profession.class);
        private final Method worldHandle, entityHandle, poiManager, blockPosition, navigation;
        private final Method nearest, pathTo, canReach, destination, toLocation, take, release;
        private final Method attribute, modifierById, addTransient;
        private final Object homeFilter, hasSpace, followRange, rangeModifier;
        private BukkitTask task;
        private int remaining;

        VillagePaths(JavaPlugin plugin) throws ReflectiveOperationException {
            this.plugin = plugin;
            String craft = Bukkit.getServer().getClass().getPackageName();
            Class<?> craftVillager = Class.forName(craft + ".entity.CraftVillager");
            worldHandle = Class.forName(craft + ".CraftWorld").getMethod("getHandle");
            entityHandle = craftVillager.getMethod("getHandle");
            poiManager = worldHandle.getReturnType().getMethod("z");
            blockPosition = entityHandle.getReturnType().getMethod("cW");
            navigation = entityHandle.getReturnType().getMethod("D");

            Class<?> pos = blockPosition.getReturnType();
            Class<?> manager = poiManager.getReturnType();
            Class<?> occupancy = Class.forName(manager.getName() + "$Occupancy");
            Class<?> type = Class.forName(manager.getName() + "Type");
            hasSpace = occupancy.getField("a").get(null);
            Method filter = type.getMethod("c");
            homeFilter = filter.invoke(type.getField("r").get(null));
            Method profession = craftVillager.getMethod("bukkitToNmsProfession", Villager.Profession.class);
            Method jobType = profession.getReturnType().getMethod("b");
            for (Villager.Profession job : Villager.Profession.values()) {
                jobFilters.put(job, filter.invoke(jobType.invoke(profession.invoke(null, job))));
            }

            nearest = Class.forName("io.papermc.paper.util.PoiAccess").getMethod(
                    "findNearestPoiPositions", manager, Predicate.class, Predicate.class,
                    pos, int.class, double.class, occupancy, boolean.class, int.class, List.class);
            pathTo = navigation.getReturnType().getDeclaredMethod(
                    "createPath", Set.class, Class.forName("net.minecraft.world.entity.Entity"),
                    int.class, boolean.class, int.class, float.class);
            pathTo.setAccessible(true);
            canReach = pathTo.getReturnType().getMethod("j");
            destination = pathTo.getReturnType().getMethod("m");
            toLocation = Class.forName("net.minecraft.server.MCUtil").getMethod(
                    "toLocation", Class.forName("net.minecraft.world.level.World"), pos);
            take = manager.getMethod("a", Predicate.class, Predicate.class, pos, int.class);
            release = manager.getMethod("b", pos);

            // A transient modifier never gets saved to the villager's NBT, even on a crash.
            String attributes = "net.minecraft.world.entity.ai.attributes.";
            followRange = Class.forName(attributes + "GenericAttributes").getField("b").get(null);
            attribute = entityHandle.getReturnType().getMethod("a", Class.forName(attributes + "AttributeBase"));
            modifierById = attribute.getReturnType().getMethod("a", UUID.class);
            addTransient = attribute.getReturnType().getMethod("b", modifierById.getReturnType());
            rangeModifier = Class.forName(craft + ".attribute.CraftAttributeInstance")
                    .getMethod("convert", AttributeModifier.class).invoke(null, RANGE_BONUS);
        }

        private static final AttributeModifier RANGE_BONUS = new AttributeModifier(
                RANGE_ID, "BetterVillagers POI range", 1.0, AttributeModifier.Operation.MULTIPLY_SCALAR_1);

        void start() {
            task = Bukkit.getScheduler().runTaskTimer(plugin, this, 40L, 1L);
        }

        void stop() {
            if (task != null) task.cancel();
            queue.clear();
            for (World world : Bukkit.getWorlds()) {
                for (Villager v : world.getEntitiesByClass(Villager.class)) removeBonus(v);
            }
        }

        private static void removeBonus(Villager v) {
            AttributeInstance range = v.getAttribute(Attribute.GENERIC_FOLLOW_RANGE);
            if (range != null && range.getModifiers().contains(RANGE_BONUS)) {
                range.removeModifier(RANGE_BONUS);
            }
        }

        @Override
        public void run() {
            // Spread the searches across ticks, even when a trading hall loads all at once.
            if (remaining > 0) remaining--;
            if (queue.isEmpty() && remaining == 0) {
                remaining = SCAN_INTERVAL;
                for (World world : Bukkit.getWorlds()) {
                    for (Villager v : world.getEntitiesByClass(Villager.class)) queue.add(v.getUniqueId());
                }
            }
            UUID id = queue.poll();
            if (id == null || !(Bukkit.getEntity(id) instanceof Villager v)
                    || !v.isValid() || v.isDead()) return;
            try {
                update(v);
            } catch (ReflectiveOperationException | RuntimeException ex) {
                stop();
                plugin.getLogger().log(Level.SEVERE, "Disabling extended villager pathfinding", ex);
            }
        }

        private void update(Villager v) throws ReflectiveOperationException {
            if (!v.hasAI() || !v.isAware()) {
                removeBonus(v);
                return;
            }
            Object handle = entityHandle.invoke(v);
            Object level = worldHandle.invoke(v.getWorld());
            Object manager = poiManager.invoke(level);
            Object range = attribute.invoke(handle, followRange);
            if (!v.isSleeping() && !v.isInsideVehicle()) {
                if (v.getMemory(MemoryKey.HOME) == null) {
                    tryClaim(v, handle, level, manager, homeFilter, MemoryKey.HOME);
                }
                if (v.isAdult() && v.getProfession() != Villager.Profession.NITWIT
                        && v.getMemory(MemoryKey.JOB_SITE) == null
                        && v.getMemory(MemoryKey.POTENTIAL_JOB_SITE) == null) {
                    tryClaim(v, handle, level, manager, jobFilters.get(v.getProfession()),
                            MemoryKey.POTENTIAL_JOB_SITE);
                }
            }
            Location here = v.getLocation().toBlockLocation();
            if (distant(here, v.getMemory(MemoryKey.HOME))
                    || distant(here, v.getMemory(MemoryKey.JOB_SITE))
                    || distant(here, v.getMemory(MemoryKey.POTENTIAL_JOB_SITE))) {
                extend(range);
            } else if (modifierById.invoke(range, RANGE_ID) != null) {
                removeBonus(v);
            }
        }

        private static boolean distant(Location here, Location target) {
            if (target == null || !here.getWorld().equals(target.getWorld())) return false;
            double d = here.distanceSquared(target);
            return d > NORMAL * NORMAL && d <= RANGE * RANGE;
        }

        private void extend(Object range) throws ReflectiveOperationException {
            if (modifierById.invoke(range, RANGE_ID) == null) addTransient.invoke(range, rangeModifier);
        }

        private void tryClaim(Villager v, Object handle, Object level, Object manager,
                              Object filter, MemoryKey<Location> memory)
                throws ReflectiveOperationException {
            List<Object> positions = new ArrayList<>(5);
            // Same candidate limit and occupancy as AcquirePoi. false skips unloaded POI data.
            nearest.invoke(null, manager, filter, (Predicate<Object>) p -> true, blockPosition.invoke(handle),
                    RANGE, (double) RANGE * RANGE, hasSpace, false, 5, positions);
            if (positions.isEmpty()) return;

            Location here = v.getLocation().toBlockLocation();
            boolean hasDistant = false;
            for (Object pos : positions) {
                if (distant(here, (Location) toLocation.invoke(null, level, pos))) {
                    hasDistant = true;
                    break;
                }
            }
            if (!hasDistant) return;
            // Let nearby reachable sites win, and respect cancelled EntityPathfindEvents (vzone).
            // Paper tests total walking length with a strict upper bound. A bed facing
            // away can require stepping up on its foot to reach its head. Give that
            // step two blocks of route budget without widening the 96-block search.
            Object path = pathTo.invoke(navigation.invoke(handle), new HashSet<>(positions),
                    null, 8, false, 1, RANGE + 2.0f);
            if (path == null || !(boolean) canReach.invoke(path)) return;
            Object pos = destination.invoke(path);
            Location target = (Location) toLocation.invoke(null, level, pos);
            if (!distant(here, target) || !v.isValid() || !v.getWorld().equals(target.getWorld())
                    || !v.getWorld().isChunkLoaded(target.getBlockX() >> 4, target.getBlockZ() >> 4)
                    || v.getMemory(memory) != null
                    || (memory == MemoryKey.POTENTIAL_JOB_SITE && v.getMemory(MemoryKey.JOB_SITE) != null)) return;

            // Claim exactly this POI before setting memory. Never overwrite another resident.
            Predicate<Object> exact = pos::equals;
            Optional<?> ticket = (Optional<?>) take.invoke(manager, filter, exact, pos, 1);
            if (ticket.isEmpty()) return;
            try {
                v.setMemory(memory, target);
            } catch (RuntimeException ex) {
                release.invoke(manager, pos);
                throw ex;
            }
        }
    }

    private static final class GolemFleeState {
        private final IronGolem golem;
        private final LivingEntity target;
        private final Location origin;
        private long nextMoveAt;

        private GolemFleeState(IronGolem golem, LivingEntity target, Location origin) {
            this.golem = golem;
            this.target = target;
            this.origin = origin;
        }
    }


}

/** Tracks loaded villagers and restores casualties after any raid in their world. */
final class VillagerRespawns implements Listener {
    private static final String PENDING = "better-villagers.pending-villager-respawns";
    private final JavaPlugin plugin;
    private final Raid raids;
    private final Map<UUID, VillagerRecord> loaded = new HashMap<>();
    private BukkitTask task;
    private PoiReservation reservations;

    VillagerRespawns(JavaPlugin plugin, Raid raids) {
        this.plugin = plugin;
        this.raids = raids;
    }

    void register() {
        try {
            reservations = new PoiReservation();
        } catch (ReflectiveOperationException | RuntimeException ex) {
            plugin.getLogger().log(Level.WARNING, "Cannot initialize villager bed/workstation reservations", ex);
        }
        Bukkit.getPluginManager().registerEvents(this, plugin);
        refreshLoaded();
        task = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            refreshLoaded();
            processPending();
        }, 1L, 10L);
    }

    void shutdown() {
        if (task != null) task.cancel();
        loaded.clear();
    }

    private void refreshLoaded() {
        Set<UUID> present = new HashSet<>();
        for (World world : Bukkit.getWorlds()) {
            for (Villager villager : world.getEntitiesByClass(Villager.class)) {
                if (!villager.isValid() || villager.isDead()) continue;
                present.add(villager.getUniqueId());
                loaded.put(villager.getUniqueId(), new VillagerRecord(villager));
            }
        }
        loaded.keySet().retainAll(present);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(org.bukkit.event.world.EntitiesLoadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Villager villager && !villager.isDead())
                loaded.put(villager.getUniqueId(), new VillagerRecord(villager));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Villager) loaded.remove(entity.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Villager villager)) return;
        announce(villager, " died.", net.kyori.adventure.text.format.NamedTextColor.RED);
        UUID id = villager.getUniqueId();
        loaded.remove(id);
        VillagerRecord now = new VillagerRecord(villager);
        Location job = now.job;
        Location home = now.home;
        try {
            byte[] data = serializeVillager(villager);
            if (data == null || data.length == 0) throw new IllegalStateException("Empty villager snapshot");
            String path = PENDING + "." + id;
            plugin.getConfig().set(path + ".entity", java.util.Base64.getEncoder().encodeToString(data));
            plugin.getConfig().set(path + ".persistent", villager.isPersistent());
            plugin.getConfig().set(path + ".deferred", raidInProgress(villager.getWorld()));
            writeLocation(path + ".death", villager.getLocation());
            writeLocation(path + ".job", job);
            writeLocation(path + ".home", home);
            plugin.saveConfig();
            raids.recordVillagerDeath(villager);
            // The original's death event must finish before a replacement is added.
            Bukkit.getScheduler().runTask(plugin, this::processPending);
        } catch (RuntimeException ex) {
            plugin.getLogger().log(Level.SEVERE, "Could not save deceased villager " + id, ex);
        }
    }

    /** Paper's public serializer skips non-persistent entities and passengers. */
    private byte[] serializeVillager(Villager villager) {
        if (villager.isPersistent() && !villager.isInsideVehicle()) {
            return Bukkit.getUnsafe().serializeEntity(villager);
        }
        try {
            Object handle = villager.getClass().getMethod("getHandle").invoke(villager);
            Class<?> compound = Class.forName("net.minecraft.nbt.NBTTagCompound");
            Object tag = compound.getConstructor().newInstance();
            handle.getClass().getMethod("f", compound).invoke(handle, tag);
            compound.getMethod("a", String.class, String.class).invoke(tag, "id", "minecraft:villager");
            compound.getMethod("a", String.class, int.class).invoke(tag, "DataVersion", Bukkit.getUnsafe().getDataVersion());
            // Never clone entities riding the villager or its former vehicle.
            compound.getMethod("r", String.class).invoke(tag, "Passengers");
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            Class.forName("net.minecraft.nbt.NBTCompressedStreamTools")
                    .getMethod("a", compound, java.io.OutputStream.class).invoke(null, tag, bytes);
            return bytes.toByteArray();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Cannot serialize villager in vehicle or marked non-persistent", ex);
        }
    }

    private void writeLocation(String path, Location location) {
        if (location == null || location.getWorld() == null) {
            plugin.getConfig().set(path, null);
            return;
        }
        plugin.getConfig().set(path + ".world", location.getWorld().getUID().toString());
        plugin.getConfig().set(path + ".x", location.getX());
        plugin.getConfig().set(path + ".y", location.getY());
        plugin.getConfig().set(path + ".z", location.getZ());
        plugin.getConfig().set(path + ".yaw", (double) location.getYaw());
        plugin.getConfig().set(path + ".pitch", (double) location.getPitch());
    }

    private Location readLocation(String path) {
        String id = plugin.getConfig().getString(path + ".world");
        if (id == null) return null;
        World world = Bukkit.getWorld(UUID.fromString(id));
        if (world == null) return null;
        return new Location(world, plugin.getConfig().getDouble(path + ".x"),
                plugin.getConfig().getDouble(path + ".y"), plugin.getConfig().getDouble(path + ".z"),
                (float) plugin.getConfig().getDouble(path + ".yaw"),
                (float) plugin.getConfig().getDouble(path + ".pitch"));
    }

    private boolean raidInProgress(World world) {
        if (raids.isActiveInWorld(world.getUID())) return true;
        for (org.bukkit.Raid raid : world.getRaids()) {
            if (raid.getStatus() == org.bukkit.Raid.RaidStatus.ONGOING) return true;
        }
        return false;
    }

    private void announce(Villager villager, String action,
                          net.kyori.adventure.text.format.NamedTextColor color) {
        net.kyori.adventure.text.Component name = villager.customName();
        net.kyori.adventure.text.Component subject = name == null
                ? net.kyori.adventure.text.Component.text("A villager")
                : net.kyori.adventure.text.Component.text("Villager ").append(name);
        Bukkit.broadcast(subject.append(net.kyori.adventure.text.Component.text(action, color)));
    }

    private void processPending() {
        org.bukkit.configuration.ConfigurationSection section =
                plugin.getConfig().getConfigurationSection(PENDING);
        if (section == null) return;
        for (String id : new ArrayList<>(section.getKeys(false))) {
            String path = PENDING + "." + id;
            try {
                Location death = readLocation(path + ".death");
                // Leave the record intact when its world is not loaded.
                if (death == null || (plugin.getConfig().getBoolean(path + ".deferred", true)
                        && raidInProgress(death.getWorld()))) continue;
                Location job = readLocation(path + ".job");
                Location home = readLocation(path + ".home");
                // Preserve a missing world's record instead of choosing a different location.
                if ((plugin.getConfig().contains(path + ".job.world") && job == null)
                        || (plugin.getConfig().contains(path + ".home.world") && home == null)) continue;
                Location target = job != null ? job : home != null ? home : death;
                Location spawn = findSpawnPosition(target);
                if (spawn == null) continue;
                byte[] data = java.util.Base64.getDecoder().decode(
                        plugin.getConfig().getString(path + ".entity", ""));
                Entity entity = Bukkit.getUnsafe().deserializeEntity(data, spawn.getWorld(), false);
                if (!(entity instanceof Villager villager)) throw new IllegalStateException("Not a villager snapshot");
                villager.setPersistent(plugin.getConfig().getBoolean(path + ".persistent", true));
                villager.setHealth(villager.getAttribute(Attribute.GENERIC_MAX_HEALTH).getValue());
                villager.setFireTicks(0);
                villager.setFreezeTicks(0);
                villager.setRemainingAir(villager.getMaximumAir());
                // The old villager released its POI tickets on death. Claim fresh tickets below.
                villager.setMemory(MemoryKey.HOME, null);
                villager.setMemory(MemoryKey.JOB_SITE, null);
                villager.setMemory(MemoryKey.POTENTIAL_JOB_SITE, null);
                if (!villager.spawnAt(spawn, CreatureSpawnEvent.SpawnReason.CUSTOM)
                        || !villager.isValid() || villager.isDead()) continue;
                announce(villager, " respawned.", net.kyori.adventure.text.format.NamedTextColor.GREEN);
                if (reservations != null) {
                    reservations.restore(villager, home, MemoryKey.HOME);
                    reservations.restore(villager, job, MemoryKey.JOB_SITE);
                } else if (home != null || job != null) {
                    plugin.getLogger().warning("Could not reserve original bed/workstation for " + id);
                }
                loaded.put(villager.getUniqueId(), new VillagerRecord(villager));
                plugin.getConfig().set(path, null);
                plugin.saveConfig();
            } catch (RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Cannot restore villager " + id + "; will retry", ex);
            }
        }
    }

    private Location findSpawnPosition(Location target) {
        World world = target.getWorld();
        int baseX = target.getBlockX(), baseY = target.getBlockY(), baseZ = target.getBlockZ();
        // Include the block above the workstation, then nearby floor-level blocks.
        int[] levels = {1, 0, 2, -1, -2};
        for (int radius = 0; radius <= 3; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) continue;
                    int x = baseX + dx, z = baseZ + dz;
                    world.getChunkAt(x >> 4, z >> 4);
                    for (int dy : levels) {
                        int y = baseY + dy;
                        if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()) continue;
                        Block floor = world.getBlockAt(x, y - 1, z);
                        Block feet = world.getBlockAt(x, y, z);
                        Block head = world.getBlockAt(x, y + 1, z);
                        if (floor.getType().isSolid() && feet.isPassable() && head.isPassable()
                                && !feet.isLiquid() && !head.isLiquid()) {
                            return new Location(world, x + 0.5, y, z + 0.5, target.getYaw(), target.getPitch());
                        }
                    }
                }
            }
        }
        return null;
    }

    private static final class VillagerRecord {
        final Villager.Type type;
        final Villager.Profession profession;
        final int level;
        final net.kyori.adventure.text.Component name;
        final Location job, home;

        VillagerRecord(Villager villager) {
            type = villager.getVillagerType();
            profession = villager.getProfession();
            level = villager.getVillagerLevel();
            name = villager.customName();
            job = cloneLocation(villager.getMemory(MemoryKey.JOB_SITE));
            home = cloneLocation(villager.getMemory(MemoryKey.HOME));
        }

        private static Location cloneLocation(Location value) {
            return value == null ? null : value.clone();
        }
    }

    /** Paper 1.18.2 internal POI tickets keep two villagers from claiming the same site. */
    private final class PoiReservation {
        private final Method worldHandle, poiManager, take, filter, profession;
        private final java.lang.reflect.Constructor<?> position;
        private final Object bedType;

        PoiReservation() throws ReflectiveOperationException {
            String craft = Bukkit.getServer().getClass().getPackageName();
            worldHandle = Class.forName(craft + ".CraftWorld").getMethod("getHandle");
            poiManager = worldHandle.getReturnType().getMethod("z");
            Class<?> manager = poiManager.getReturnType();
            Class<?> type = Class.forName(manager.getName() + "Type");
            Class<?> pos = Class.forName("net.minecraft.core.BlockPosition");
            position = pos.getConstructor(int.class, int.class, int.class);
            bedType = type.getField("r").get(null);
            filter = type.getMethod("c");
            take = manager.getMethod("a", Predicate.class, Predicate.class, pos, int.class);
            profession = Class.forName(craft + ".entity.CraftVillager")
                    .getMethod("bukkitToNmsProfession", Villager.Profession.class);
        }

        @SuppressWarnings("unchecked")
        void restore(Villager villager, Location location, MemoryKey<Location> memory) {
            if (location == null) return;
            try {
                location.getWorld().getChunkAt(location.getBlockX() >> 4, location.getBlockZ() >> 4);
                Object poiType = memory == MemoryKey.HOME ? bedType
                        : profession.getReturnType().getMethod("b").invoke(profession.invoke(null, villager.getProfession()));
                Predicate<Object> typePredicate = (Predicate<Object>) filter.invoke(poiType);
                Object pos = position.newInstance(location.getBlockX(), location.getBlockY(), location.getBlockZ());
                Object manager = poiManager.invoke(worldHandle.invoke(location.getWorld()));
                Optional<?> reserved = (Optional<?>) take.invoke(manager, typePredicate,
                        (Predicate<Object>) pos::equals, pos, 1);
                if (reserved.isPresent()) villager.setMemory(memory, location);
                else plugin.getLogger().warning("Original " + (memory == MemoryKey.HOME ? "bed" : "workstation")
                        + " is unavailable or already claimed at " + location);
            } catch (ReflectiveOperationException | RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Could not reclaim villager point of interest at " + location, ex);
            }
        }
    }
}
