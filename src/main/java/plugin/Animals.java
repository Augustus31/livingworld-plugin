package plugin;

import com.destroystokyo.paper.entity.Pathfinder;
import com.destroystokyo.paper.entity.ai.Goal;
import com.destroystokyo.paper.entity.ai.GoalKey;
import com.destroystokyo.paper.entity.ai.GoalType;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;

import io.papermc.paper.event.entity.EntityMoveEvent;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;

import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;

/** Herds and wild predators for Paper 1.18.2. Call register() and shutdown() from Main. */
public final class Animals implements Listener {
    // A multiplier on elapsed plugin time. 2.0 halves durations, 0.5 doubles them.
    // Deadlines in animals.yml and entity data stay in logical ticks at any speed.
    private static final double MOD_SPEED = 1.0;
    private static final long SECOND = 20L, MINUTE = 60 * SECOND, DAY = 20 * MINUTE;
    private static final long PASS_TICKS = 5L, SAVE_INTERVAL = MINUTE;
    private static final long THINK_INTERVAL = 10L, DRIVE_INTERVAL = 10L;
    private static final long HUNT_TIMEOUT = MINUTE, HUNT_SEARCH = 2 * SECOND;
    private static final long REPOSITION_TIMEOUT = 20 * SECOND;
    private static final long PANIC_TICKS = 15 * SECOND, DEATH_WINDOW = 10 * SECOND;
    private static final long THREAT_MEMORY = 30 * SECOND, HIT_MEMORY = 2 * SECOND;
    private static final long SOCIAL_INTERVAL = 3 * SECOND, SPLIT_COOLDOWN = 2 * MINUTE;
    private static final long REFUGE_INTERVAL = 5 * SECOND, STARVATION_RECHECK = 5 * SECOND;
    private static final double RETRIGGER_RADIUS = 7.0, PREY_RADIUS = 56.0;
    private static final double CHASE_RADIUS = 72.0;
    private static final double GROUP_JOIN_RADIUS = 20.0, BREED_RADIUS = 8.0;
    private static final int MAX_HERD = 16;
    private static final int ANIMALS_PER_PASS = 96, MAX_BIRTHS_PER_PASS = 2;
    // Movement rates belong to Paper physics. The multiplier controls when we update
    // paths and attack, never the distance an entity moves in one server tick.
    private static final double WALK_SPEED = 1.0, FLEE_SPEED = 1.65, CHASE_SPEED = 1.35;

    // Population tuning. At 20 TPS, one Minecraft day is 20 real minutes.
    private static final long WOLF_MEAL = 4 * MINUTE + 45 * SECOND; // Shared by the whole pack.
    private static final long SOLITARY_MEAL = 4 * MINUTE;
    private static final long STARVATION_TICKS = 7 * MINUTE; // Starts after satiation ends.
    private static final long NEUTRAL_HUNGER = STARVATION_TICKS / 4;
    private static final long PLAYER_HUNGER = STARVATION_TICKS - MINUTE;
    private static final long PREY_BREED_COOLDOWN = 8 * MINUTE;
    private static final long PREDATOR_BREED_COOLDOWN = 12 * MINUTE;
    private static final long MATURATION = DAY, BREED_SEARCH_INTERVAL = 10 * SECOND;
    private static final long SPAWN_INTERVAL = MINUTE;
    // Nearby animals share a minimum interval for natural arrivals and automatic births.
    // Prey and predators have independent clocks, so one can never block the other.
    private static final long PREY_ARRIVAL_GAP = 25 * SECOND;
    private static final long PREDATOR_ARRIVAL_GAP = 40 * SECOND;
    private static final long STARVATION_SPREAD = 90 * SECOND;
    private static final long PACK_STARVATION_GAP = 40 * SECOND;
    private static final int SPAWN_CHUNKS_PER_PLAYER = 16, SPAWN_CHUNK_RADIUS = 3;
    private static final double ECOLOGY_RADIUS = 96.0;
    private static final int PREY_CAP = 24, PREDATOR_CAP = 12;
    private static final int WOLF_LOCAL_SPAWN_CAP = 10, POLAR_BEAR_LOCAL_SPAWN_CAP = 5;
    private static final int FOX_LOCAL_SPAWN_CAP = 5;
    private static final int MIN_PREY_FOR_PREDATORS = 14, MIN_FOOD_FOR_FOXES = 3;
    private static final int ESTABLISHED_HUNTERS = 3;
    private static final int MIN_PREY_FOR_MORE_PREDATORS = 10;
    private static final int PREY_FOR_MAX_PREDATOR_SPAWNS = 20;
    private static final int PREDATORS_FOR_MIN_PREY_SPAWNS = 3;
    private static final double PREY_SPAWN_FACTOR = 0.75;
    private static final double MIN_PREDATOR_MULTIPLIER = 0.1, MAX_PREDATOR_MULTIPLIER = 3.0;
    // Per eligible chunk per pass, before the local food or pressure multiplier.
    private static final double WOLF_CHUNK_CHANCE = 0.055;
    private static final double POLAR_BEAR_CHUNK_CHANCE = 0.028;
    private static final double FOX_CHUNK_CHANCE = 0.040;
    private static final double PREY_CHUNK_CHANCE = 0.060;
    private static final Set<EntityType> LAND_PREY = EnumSet.of(
            EntityType.COW, EntityType.SHEEP, EntityType.CHICKEN, EntityType.PIG,
            EntityType.RABBIT, EntityType.HORSE, EntityType.DONKEY, EntityType.MULE,
            EntityType.LLAMA, EntityType.GOAT, EntityType.MUSHROOM_COW);
    private static final List<EntityType> GRASS_PREY = List.of(
            EntityType.CHICKEN, EntityType.PIG, EntityType.COW, EntityType.SHEEP);
    private static final List<EntityType> PREDATOR_TYPES =
            List.of(EntityType.WOLF, EntityType.POLAR_BEAR, EntityType.FOX);
    private static final Set<Biome> FOX_BIOMES =
            EnumSet.of(
                    Biome.TAIGA,
                    Biome.SNOWY_TAIGA,
                    Biome.OLD_GROWTH_PINE_TAIGA,
                    Biome.OLD_GROWTH_SPRUCE_TAIGA,
                    Biome.GROVE);
    private static final Set<Biome> NO_WOLF_BIOMES =
            EnumSet.of(
                    Biome.DESERT,
                    Biome.JUNGLE,
                    Biome.SPARSE_JUNGLE,
                    Biome.BAMBOO_JUNGLE,
                    Biome.BADLANDS,
                    Biome.WOODED_BADLANDS,
                    Biome.ERODED_BADLANDS);
    private static final Set<EntityType> HERDS =
            EnumSet.of(
                    EntityType.PIG,
                    EntityType.COW,
                    EntityType.SHEEP,
                    EntityType.HORSE,
                    EntityType.CHICKEN,
                    EntityType.GOAT,
                    EntityType.LLAMA,
                    EntityType.WOLF);
    private static final Set<EntityType> PASSIVE_PREY =
            EnumSet.of(
                    EntityType.PIG,
                    EntityType.COW,
                    EntityType.MUSHROOM_COW,
                    EntityType.SHEEP,
                    EntityType.HORSE,
                    EntityType.DONKEY,
                    EntityType.MULE,
                    EntityType.CHICKEN,
                    EntityType.RABBIT,
                    EntityType.TURTLE,
                    EntityType.CAT,
                    EntityType.OCELOT,
                    EntityType.COD,
                    EntityType.SALMON,
                    EntityType.TROPICAL_FISH,
                    EntityType.PUFFERFISH,
                    EntityType.SQUID,
                    EntityType.GLOW_SQUID,
                    EntityType.AXOLOTL,
                    EntityType.BAT,
                    EntityType.STRIDER);
    private static final Set<EntityType> NEUTRAL_PREY =
            EnumSet.of(
                    EntityType.GOAT,
                    EntityType.LLAMA,
                    EntityType.TRADER_LLAMA,
                    EntityType.BEE,
                    EntityType.PANDA,
                    EntityType.DOLPHIN,
                    EntityType.ENDERMAN,
                    EntityType.ZOMBIFIED_PIGLIN,
                    EntityType.SPIDER,
                    EntityType.CAVE_SPIDER);
    private static final Set<Material> WOLF_OFFERINGS =
            EnumSet.of(
                    Material.BONE,
                    Material.BEEF,
                    Material.PORKCHOP,
                    Material.MUTTON,
                    Material.CHICKEN,
                    Material.RABBIT,
                    Material.COD,
                    Material.SALMON,
                    Material.TROPICAL_FISH,
                    Material.PUFFERFISH);
    private static final Set<Biome> BEAR_BIOMES =
            EnumSet.of(
                    Biome.SNOWY_PLAINS,
                    Biome.ICE_SPIKES,
                    Biome.SNOWY_TAIGA,
                    Biome.GROVE,
                    Biome.SNOWY_SLOPES,
                    Biome.FROZEN_PEAKS,
                    Biome.JAGGED_PEAKS,
                    Biome.STONY_PEAKS,
                    Biome.FROZEN_RIVER,
                    Biome.FROZEN_OCEAN,
                    Biome.DEEP_FROZEN_OCEAN,
                    Biome.WINDSWEPT_HILLS,
                    Biome.WINDSWEPT_GRAVELLY_HILLS,
                    Biome.WINDSWEPT_FOREST,
                    Biome.MEADOW);

    private final JavaPlugin plugin;
    private final NamespacedKey groupKey;
    private final NamespacedKey hostileSpawnKey;
    private static final String HOSTILE_SPAWN_RULE = "dohostilemobspawn";
    private final Map<Object, Object> hostileRuleNodes = new IdentityHashMap<>();
    private final NamespacedKey breedKey, growthSpeedKey;
    private final long passPeriod;
    private double clockFraction;
    private final GoalKey<Mob> driveKey;
    private final Path file;
    private final Map<UUID, Group> groups = new LinkedHashMap<>();
    private final Map<UUID, State> loaded = new HashMap<>();
    private final Map<UUID, UUID> owners = new HashMap<>();
    private final Map<EntityType, Set<State>> species = new EnumMap<>(EntityType.class);
    private final ArrayDeque<UUID> queue = new ArrayDeque<>();
    private final Set<UUID> queued = new HashSet<>();
    private final Map<UUID, Hit> huntHits = new HashMap<>();
    private final List<Arrival> recentArrivals = new ArrayList<>();
    private BukkitTask task;
    private boolean running, dirty, settingTarget, ecologySpawning;
    private long clock, nextSave, nextSpawn;
    private int birthsThisPass;

    public Animals(JavaPlugin plugin) {
        this.plugin = Objects.requireNonNull(plugin);
        if (!Double.isFinite(MOD_SPEED) || MOD_SPEED <= 0)
            throw new IllegalArgumentException("MOD_SPEED must be positive and finite");
        passPeriod = serverTicks(PASS_TICKS);
        growthSpeedKey = new NamespacedKey(plugin, "animal_growth_speed_v1");
        groupKey = new NamespacedKey(plugin, "animal_group_v1");
        hostileSpawnKey = new NamespacedKey(plugin, HOSTILE_SPAWN_RULE);
        breedKey = new NamespacedKey(plugin, "animal_next_birth_v1");
        driveKey = GoalKey.of(Mob.class, new NamespacedKey(plugin, "animal_movement"));
        file = plugin.getDataFolder().toPath().resolve("animals.yml");
    }

    private static long serverTicks(long ticks) {
        return Math.max(1L, Math.round(ticks / MOD_SPEED));
    }

    public void register() {
        if (running) throw new IllegalStateException("Animals is already registered.");
        read();
        running = true;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        installHostileSpawnRule();
        for (World world : Bukkit.getWorlds())
            for (Chunk chunk : world.getLoadedChunks())
                for (Entity entity : chunk.getEntities()) if (entity instanceof Mob mob) track(mob);
        task = Bukkit.getScheduler().runTaskTimer(plugin, this::tick, passPeriod, passPeriod);
        nextSave = clock + SAVE_INTERVAL;
        nextSpawn = clock + SPAWN_INTERVAL;
    }

    public void shutdown() {
        if (!running) return;
        running = false;
        if (task != null) task.cancel();
        HandlerList.unregisterAll(this);
        removeHostileSpawnRule();
        for (State state : new ArrayList<>(loaded.values())) detachGoal(state);
        save();
        loaded.clear();
        species.clear();
        queue.clear();
        queued.clear();
        huntHits.clear();
        recentArrivals.clear();
    }

    private static boolean managed(Mob mob) {
        return HERDS.contains(mob.getType())
                || mob instanceof Breedable && !(mob instanceof AbstractVillager);
    }

    private static boolean predator(EntityType type) {
        return type == EntityType.WOLF || type == EntityType.FOX || type == EntityType.POLAR_BEAR;
    }

    private boolean hostileSpawning(World world) {
        return world.getPersistentDataContainer()
                .getOrDefault(hostileSpawnKey, PersistentDataType.BYTE, (byte) 1) != 0;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onHostileSpawnCheck(CreatureSpawnEvent event) {
        if (naturalReason(event.getSpawnReason())
                && event.getEntity().getSpawnCategory() == SpawnCategory.MONSTER
                && !hostileSpawning(event.getLocation().getWorld())) event.setCancelled(true);
    }

    @EventHandler
    public void onServerLoaded(ServerLoadEvent event) {
        installHostileSpawnRule();
    }

    @EventHandler
    public void onServerResourcesReloaded(ServerResourcesReloadedEvent event) {
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (running) installHostileSpawnRule();
        });
    }

    // Paper 1.18.2 has no Bukkit API for adding a gamerule. Extend its existing
    // Brigadier tree so the normal permissions, completion and execute context work.
    // Reflection keeps this single source file compilable with just the Paper API.
    private List<Object> gameruleRoots() throws ReflectiveOperationException {
        Object server = Bukkit.getServer().getClass().getMethod("getServer").invoke(Bukkit.getServer());
        Object vanilla = server.getClass().getField("vanillaCommandDispatcher").get(server);
        Object active = null;
        for (Method method : server.getClass().getMethods()) {
            if (method.getParameterCount() == 0
                    && method.getReturnType().getName().equals("net.minecraft.commands.CommandDispatcher")) {
                active = method.invoke(server);
                break;
            }
        }
        List<Object> roots = new ArrayList<>();
        for (Object dispatcher : new Object[] {vanilla, active}) {
            if (dispatcher == null) continue;
            for (Method method : dispatcher.getClass().getMethods()) {
                if (method.getParameterCount() == 0
                        && method.getReturnType().getName().equals("com.mojang.brigadier.CommandDispatcher")) {
                    Object brigadier = method.invoke(dispatcher);
                    roots.add(brigadier.getClass().getMethod("getRoot").invoke(brigadier));
                    break;
                }
            }
        }
        return roots;
    }

    private Object hostileRuleCommand(boolean setting) throws ReflectiveOperationException {
        Class<?> command = Class.forName("com.mojang.brigadier.Command");
        Class<?> context = Class.forName("com.mojang.brigadier.context.CommandContext");
        return Proxy.newProxyInstance(command.getClassLoader(), new Class<?>[] {command}, (proxy, method, args) -> {
            if (method.getName().equals("toString")) return HOSTILE_SPAWN_RULE;
            if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
            if (method.getName().equals("equals")) return proxy == args[0];
            if (!running) return 0;
            Object source = context.getMethod("getSource").invoke(args[0]);
            World world = commandWorld(source);
            CommandSender sender = (CommandSender) source.getClass()
                    .getMethod("getBukkitSender").invoke(source);
            boolean enabled = setting
                    ? (Boolean) context.getMethod("getArgument", String.class, Class.class)
                            .invoke(args[0], "value", Boolean.class)
                    : hostileSpawning(world);
            if (setting)
                world.getPersistentDataContainer().set(hostileSpawnKey, PersistentDataType.BYTE,
                        enabled ? (byte) 1 : (byte) 0);
            sender.sendMessage("Gamerule " + HOSTILE_SPAWN_RULE
                    + " in " + world.getName() + (setting ? " is now " : " is ") + enabled);
            return enabled ? 1 : 0;
        });
    }

    private World commandWorld(Object source) throws ReflectiveOperationException {
        // Read the execution world's handle, including /execute in contexts.
        // This does not require Paper's BukkitBrigadierCommandSource interface.
        for (Method method : source.getClass().getMethods()) {
            if (method.getParameterCount() == 0
                    && method.getReturnType().getName().equals("net.minecraft.server.level.WorldServer")) {
                Object world = method.invoke(source);
                return (World) world.getClass().getMethod("getWorld").invoke(world);
            }
        }
        throw new IllegalStateException("Could not determine the gamerule command's world.");
    }

    private void installHostileSpawnRule() {
        try {
            Class<?> node = Class.forName("com.mojang.brigadier.tree.CommandNode");
            Class<?> builder = Class.forName("com.mojang.brigadier.builder.ArgumentBuilder");
            Class<?> literal = Class.forName("com.mojang.brigadier.builder.LiteralArgumentBuilder");
            Class<?> argument = Class.forName("com.mojang.brigadier.builder.RequiredArgumentBuilder");
            Class<?> type = Class.forName("com.mojang.brigadier.arguments.ArgumentType");
            Class<?> bool = Class.forName("com.mojang.brigadier.arguments.BoolArgumentType");
            Class<?> command = Class.forName("com.mojang.brigadier.Command");
            for (Object root : gameruleRoots()) {
                for (String name : new String[] {"gamerule", "minecraft:gamerule"}) {
                    Object parent = node.getMethod("getChild", String.class).invoke(root, name);
                    if (parent == null) continue;
                    Object existing = node.getMethod("getChild", String.class).invoke(parent, HOSTILE_SPAWN_RULE);
                    if (existing != null) {
                        if (hostileRuleNodes.containsValue(existing)) {
                            hostileRuleNodes.put(parent, existing);
                            continue;
                        }
                        throw new IllegalStateException(HOSTILE_SPAWN_RULE + " is already registered by another plugin.");
                    }
                    Object rule = literal.getMethod("literal", String.class).invoke(null, HOSTILE_SPAWN_RULE);
                    builder.getMethod("executes", command).invoke(rule, hostileRuleCommand(false));
                    Object value = argument.getMethod("argument", String.class, type)
                            .invoke(null, "value", bool.getMethod("bool").invoke(null));
                    builder.getMethod("executes", command).invoke(value, hostileRuleCommand(true));
                    builder.getMethod("then", builder).invoke(rule, value);
                    Object built = literal.getMethod("build").invoke(rule);
                    node.getMethod("addChild", node).invoke(parent, built);
                    hostileRuleNodes.put(parent, built);
                }
            }
            if (hostileRuleNodes.isEmpty()) throw new IllegalStateException("The gamerule command is unavailable.");
            for (Player player : Bukkit.getOnlinePlayers()) player.updateCommands();
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Could not register " + HOSTILE_SPAWN_RULE + " on Paper 1.18.2.", ex);
        }
    }

    private void removeHostileSpawnRule() {
        try {
            Class<?> node = Class.forName("com.mojang.brigadier.tree.CommandNode");
            // Command aliases can share the same child node, so include all live roots.
            Set<Object> owned = Collections.newSetFromMap(new IdentityHashMap<>());
            owned.addAll(hostileRuleNodes.values());
            for (Object root : gameruleRoots()) {
                for (Object parent : (Collection<?>) node.getMethod("getChildren").invoke(root)) {
                    Object child = node.getMethod("getChild", String.class).invoke(parent, HOSTILE_SPAWN_RULE);
                    if (owned.contains(child)) hostileRuleNodes.put(parent, child);
                }
            }
            for (Map.Entry<Object, Object> entry : hostileRuleNodes.entrySet()) {
                for (String name : new String[] {"children", "literals", "arguments"}) {
                    Field field = node.getDeclaredField(name);
                    field.setAccessible(true);
                    Map<?, ?> children = (Map<?, ?>) field.get(entry.getKey());
                    if (children.get(HOSTILE_SPAWN_RULE) == entry.getValue()) children.remove(HOSTILE_SPAWN_RULE);
                }
            }
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().log(Level.WARNING, "Could not remove the custom hostile-spawning command.", ex);
        } finally {
            hostileRuleNodes.clear();
        }
    }

    // Parrots and tamed animals are neither automatic breeders nor hunting targets.
    private static boolean protectedAnimal(LivingEntity animal) {
        return animal instanceof Parrot || animal instanceof Tameable tame && tame.isTamed();
    }

    private static boolean defender(EntityType type) {
        return type == EntityType.WOLF || type == EntityType.GOAT || type == EntityType.LLAMA;
    }

    private static boolean adult(Mob mob) {
        return !(mob instanceof Ageable ageable) || ageable.isAdult();
    }

    private State track(Mob mob) {
        if (!running || !mob.isValid() || mob.isDead() || !managed(mob)) return null;
        State present = loaded.get(mob.getUniqueId());
        if (present != null) return present;
        Group group = groups.get(owners.get(mob.getUniqueId()));
        String saved = mob.getPersistentDataContainer().get(groupKey, PersistentDataType.STRING);
        if (group == null && saved != null) {
            try {
                group = groups.get(UUID.fromString(saved));
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (group == null || group.type != mob.getType()) group = newGroup(mob.getType());
        scaleGrowth(mob);
        State state = new State(mob, group);
        loaded.put(mob.getUniqueId(), state);
        species.computeIfAbsent(mob.getType(), ignored -> new HashSet<>()).add(state);
        if (queued.add(mob.getUniqueId())) queue.addLast(mob.getUniqueId());
        attach(state, group);
        Bukkit.getMobGoals().addGoal(mob, 0, state.goal);
        state.nextThink = clock;
        return state;
    }

    private Group newGroup(EntityType type) {
        Group group = new Group(UUID.randomUUID(), type);
        group.satedUntil = clock; // New wild predators begin the first hunger stage.
        groups.put(group.id, group);
        dirty = true;
        return group;
    }

    private void attach(State state, Group group) {
        Group before = state.group;
        UUID id = state.mob.getUniqueId();
        if (before != group) {
            before.members.remove(id);
            if (before.members.isEmpty()) groups.remove(before.id);
        }
        state.group = group;
        group.members.put(id, adult(state.mob));
        owners.put(id, group.id);
        state.mob
                .getPersistentDataContainer()
                .set(groupKey, PersistentDataType.STRING, group.id.toString());
        dirty = true;
    }

    private void forget(State state, boolean dead) {
        loaded.remove(state.mob.getUniqueId());
        Set<State> sameSpecies = species.get(state.mob.getType());
        if (sameSpecies != null) sameSpecies.remove(state);
        detachGoal(state);
        if (dead) {
            state.group.members.remove(state.mob.getUniqueId());
            owners.remove(state.mob.getUniqueId());
            if (state.group.members.isEmpty()) groups.remove(state.group.id);
            dirty = true;
        }
    }

    private void detachGoal(State state) {
        if (state.mob.isValid()) {
            Bukkit.getMobGoals().removeGoal(state.mob, state.goal);
            if (state.target != null
                    && state.mob.getTarget() != null
                    && state.target.equals(state.mob.getTarget().getUniqueId()))
                state.mob.setTarget(null);
            state.mob.getPathfinder().stopPathfinding();
            if (state.mob instanceof Wolf wolf && !wolf.isTamed()) wolf.setAngry(false);
        }
    }

    private void tick() {
        // Fractional speeds must not lose a fraction of a tick on each pass.
        clockFraction += MOD_SPEED * passPeriod;
        long elapsed = (long) clockFraction;
        clockFraction -= elapsed;
        clock += elapsed;
        recentArrivals.removeIf(a -> a.until <= clock);
        birthsThisPass = 0;
        int checks = Math.min(ANIMALS_PER_PASS, queue.size());
        while (checks-- > 0 && !queue.isEmpty()) {
            UUID id = queue.removeFirst();
            State state = loaded.get(id);
            if (state == null) {
                queued.remove(id);
                continue;
            }
            if (!state.mob.isValid() || state.mob.isDead() || !managed(state.mob)) {
                queued.remove(id);
                forget(state, state.mob.isDead() || !managed(state.mob));
                continue;
            }
            queue.addLast(id);
            if (clock < state.nextThink) continue;
            state.nextThink = clock + THINK_INTERVAL;
            think(state);
        }
        if (clock >= nextSpawn) {
            // Retain the phase of interval checks, with at most one pulse per pass.
            nextSpawn += (1 + (clock - nextSpawn) / SPAWN_INTERVAL) * SPAWN_INTERVAL;
            spawnAnimals();
        }
        if (clock >= nextSave) {
            nextSave = clock + SAVE_INTERVAL;
            huntHits.entrySet().removeIf(e -> clock - e.getValue().at > HIT_MEMORY);
            save();
        }
    }

    private void think(State state) {
        Mob mob = state.mob;
        Group group = state.group;
        // CraftMob#setTarget can skip EntityTargetLivingEntityEvent on 1.18.2.
        // Also clear a target assigned externally or carried over from a previous run.
        if (predator(mob.getType()) && mob.getTarget() instanceof AbstractVillager) {
            mob.setTarget(null);
            mob.getPathfinder().stopPathfinding();
            if (mob instanceof Wolf wolf && !wolf.isTamed()) wolf.setAngry(false);
        }
        boolean grown = adult(mob);
        if (predator(mob.getType()) && !grown && group.members.size() == 1) {
            // An unaccompanied cub cannot hunt. Start its hunger clock at maturity.
            group.satedUntil = Math.max(group.satedUntil, clock);
        }
        if (predator(mob.getType())
                && !(mob instanceof Tameable tame && tame.isTamed())
                && clock >= group.satedUntil
                && clock - group.satedUntil >= state.starvationLimit
                && clock >= group.nextStarvation
                && starve(state)) {
            if (group.type == EntityType.WOLF)
                group.nextStarvation = clock + PACK_STARVATION_GAP;
            return;
        }
        syncBreedingAge(mob);
        if (!Objects.equals(group.members.get(mob.getUniqueId()), grown)) {
            group.members.put(mob.getUniqueId(), grown);
            dirty = true;
        }
        if (group.type == EntityType.WOLF) split(group);
        group = state.group;
        group.threats
                .entrySet()
                .removeIf(e -> e.getValue() < clock || living(e.getKey(), mob.getWorld()) == null);
        if (clock >= state.nextBreedSearch && birthsThisPass < MAX_BIRTHS_PER_PASS) {
            state.nextBreedSearch = clock + BREED_SEARCH_INTERVAL;
            naturalBreed(state);
        }
        if (controlled(mob)) {
            idle(state);
            return;
        }
        if (mob instanceof PolarBear && !bearBiome(mob.getLocation())) {
            if (clock >= state.nextSearch) {
                state.nextSearch = clock + REFUGE_INTERVAL;
                state.destination = bearRefuge(mob);
            }
            intent(state, Mode.RETURN, null, state.destination);
            return;
        }
        LivingEntity nearestThreat = nearestThreat(mob, group);
        if (group.panicUntil > clock || group.retreating) {
            if (nearestThreat != null
                    && mob.getLocation().distanceSquared(nearestThreat.getLocation())
                            <= RETRIGGER_RADIUS * RETRIGGER_RADIUS) {
                group.panicUntil = clock + PANIC_TICKS;
                group.threats.put(nearestThreat.getUniqueId(), clock + THREAT_MEMORY);
            }
            if (group.panicUntil > clock) {
                if (clock >= state.nextZigzag || state.destination == null) {
                    state.nextZigzag = clock + random(10, 21);
                    state.destination = fleeDestination(mob, nearestThreat);
                }
                intent(state, Mode.FLEE, null, state.destination);
                return;
            }
            group.retreating = false;
            group.threats.clear();
            nearestThreat = null;
        }
        if (predator(group.type) && group.reposition != null) {
            if (group.reposition.getWorld() != mob.getWorld() || clock >= group.repositionUntil)
                group.reposition = null;
            else if (mob.getLocation().distanceSquared(group.reposition) <= 4
                    && (group.type != EntityType.WOLF || packAtDestination(group, mob.getWorld()))) {
                group.reposition = null;
                group.prey = null;
                group.nextHuntSearch = 0;
            } else {
                intent(state, Mode.RETURN, null, group.reposition);
                return;
            }
        }
        if (nearestThreat != null && nearestThreat.getUniqueId().equals(group.prey)) {
            if (!nearestThreat.getUniqueId().equals(group.timedPrey)) {
                group.timedPrey = nearestThreat.getUniqueId();
                group.lastHuntProgress = clock;
            }
            if (clock - group.lastHuntProgress >= HUNT_TIMEOUT) nearestThreat = null;
        }
        if (nearestThreat != null && (defender(group.type) || predator(group.type))) {
            if (mob.getLocation().distanceSquared(nearestThreat.getLocation()) <= 48 * 48) {
                boolean hunting =
                        nearestThreat.getUniqueId().equals(group.prey)
                                && canHunt(state, nearestThreat);
                intent(state, hunting ? Mode.HUNT : Mode.FIGHT, nearestThreat, null);
                return;
            }
        }
        if (HERDS.contains(group.type) && socialize(state)) return;
        group = state.group;
        if (predator(group.type) && grown && clock >= group.satedUntil) {
            LivingEntity prey = living(group.prey, mob.getWorld());
            if (prey == null
                    || !canHunt(state, prey)
                    || mob.getLocation().distanceSquared(prey.getLocation()) > CHASE_RADIUS * CHASE_RADIUS) {
                group.prey = null;
                if (clock >= group.nextHuntSearch) {
                    group.nextHuntSearch = clock + HUNT_SEARCH;
                    prey = findPrey(state);
                    if (prey != null) group.prey = prey.getUniqueId();
                    group.avoidedPrey = null;
                } else prey = null;
            }
            if (prey != null) {
                if (!prey.getUniqueId().equals(group.timedPrey)) {
                    group.timedPrey = prey.getUniqueId();
                    group.lastHuntProgress = clock;
                }
                if (clock - group.lastHuntProgress >= HUNT_TIMEOUT) {
                    Location point = fleeDestination(mob, prey);
                    if (point != null) {
                        group.reposition = point;
                        group.repositionUntil = clock + REPOSITION_TIMEOUT;
                        group.avoidedPrey = group.prey;
                        group.prey = null;
                        group.timedPrey = null;
                        intent(state, Mode.RETURN, null, point);
                        return;
                    }
                    group.lastHuntProgress = clock - HUNT_TIMEOUT + HUNT_SEARCH;
                }
                intent(state, Mode.HUNT, prey, null);
                return;
            }
        } else if (clock < group.satedUntil) group.prey = null;
        if (HERDS.contains(group.type)) herd(state);
        else idle(state);
    }

    private static boolean controlled(Mob mob) {
        return mob.isLeashed()
                || mob.isInsideVehicle()
                || !mob.getPassengers().isEmpty()
                || !mob.hasAI()
                || !mob.isAware()
                || mob instanceof Wolf wolf && wolf.isTamed();
    }

    private void herd(State state) {
        List<State> members = members(state.group, state.mob.getWorld());
        if (members.size() <= 1) {
            idle(state);
            return;
        }
        State leader =
                members.stream()
                        .filter(s -> adult(s.mob))
                        .min(Comparator.comparing(s -> s.mob.getUniqueId()))
                        .orElse(members.get(0));
        if (state != leader) {
            if (state.mob.getLocation().distanceSquared(leader.mob.getLocation()) > 16) {
                Location target =
                        leader.mob.getLocation().clone().add(random(-2, 3), 0, random(-2, 3));
                intent(state, Mode.FOLLOW, null, nearbyWaypoint(state.mob, target));
            } else idle(state);
        } else idle(state); // Native wandering leads the herd.
    }

    private boolean socialize(State state) {
        List<State> members = members(state.group, state.mob.getWorld());
        if (clock >= state.nextSocial) {
            state.nextSocial = clock + SOCIAL_INTERVAL;
            state.friend = null;
            if (members.size() <= 1 || state.group.members.size() < MAX_HERD) {
                State other = nearestSpecies(state);
                if (other != null) {
                    double distance =
                            state.mob.getLocation().distanceSquared(other.mob.getLocation());
                    if (distance <= GROUP_JOIN_RADIUS * GROUP_JOIN_RADIUS
                            && mayMerge(state.group, other.group)) {
                        merge(state.group, other.group);
                        members = members(state.group, state.mob.getWorld());
                    } else if (members.size() <= 1) {
                        state.friend = other.mob.getUniqueId();
                    }
                }
            }
        }
        if (members.size() <= 1) {
            LivingEntity friend = living(state.friend, state.mob.getWorld());
            if (friend != null) {
                intent(state, Mode.FOLLOW, null, nearbyWaypoint(state.mob, friend.getLocation()));
                return true;
            }
        }
        return false;
    }

    private State nearestSpecies(State state) {
        State best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (State other : species.getOrDefault(state.mob.getType(), Set.of())) {
            if (other == state
                    || other.group == state.group
                    || other.mob.getType() != state.mob.getType()
                    || !other.mob.isValid()
                    || controlled(other.mob)
                    || other.mob.getWorld() != state.mob.getWorld()) continue;
            double d = other.mob.getLocation().distanceSquared(state.mob.getLocation());
            if (d < distance && mayMerge(state.group, other.group)) {
                best = other;
                distance = d;
            }
        }
        return best;
    }

    private boolean mayMerge(Group a, Group b) {
        if (a == b
                || a.type != b.type
                || !HERDS.contains(a.type)
                || a.members.size() + b.members.size() > MAX_HERD
                || a.noMergeUntil > clock
                || b.noMergeUntil > clock
                || a.panicUntil > clock
                || b.panicUntil > clock) return false;
        return a.type != EntityType.WOLF || a.members.size() < 3 || b.members.size() < 3;
    }

    private void merge(Group a, Group b) {
        if (!mayMerge(a, b)) return;
        Group keep = a.members.size() >= b.members.size() ? a : b;
        Group lose = keep == a ? b : a;
        keep.satedUntil = Math.max(keep.satedUntil, lose.satedUntil);
        keep.nextStarvation = Math.max(keep.nextStarvation, lose.nextStarvation);
        keep.breedUntil = Math.max(keep.breedUntil, lose.breedUntil);
        keep.members.putAll(lose.members);
        for (UUID id : lose.members.keySet()) owners.put(id, keep.id);
        for (UUID id : new ArrayList<>(lose.members.keySet())) {
            State state = loaded.get(id);
            if (state != null) attach(state, keep);
        }
        lose.members.clear();
        groups.remove(lose.id);
        dirty = true;
        if (keep.type == EntityType.WOLF) split(keep);
    }

    private void split(Group group) {
        List<UUID> adults = new ArrayList<>(), babies = new ArrayList<>();
        for (Map.Entry<UUID, Boolean> e : group.members.entrySet())
            (e.getValue() ? adults : babies).add(e.getKey());
        if (adults.size() < 6) return;
        Collections.shuffle(adults);
        Group other = newGroup(EntityType.WOLF);
        other.satedUntil = group.satedUntil;
        other.nextStarvation = group.nextStarvation;
        other.breedUntil = group.breedUntil;
        other.panicUntil = group.panicUntil;
        other.retreating = group.retreating;
        other.threats.putAll(group.threats);
        other.noMergeUntil = group.noMergeUntil = clock + SPLIT_COOLDOWN;
        Set<UUID> move = new HashSet<>(adults.subList(0, 3));
        for (UUID baby : babies) if (ThreadLocalRandom.current().nextBoolean()) move.add(baby);
        for (UUID id : move) {
            Boolean grown = group.members.remove(id);
            other.members.put(id, grown);
            owners.put(id, other.id);
            State state = loaded.get(id);
            if (state != null) attach(state, other);
        }
        group.prey = null;
        dirty = true;
        if (group.members.values().stream().filter(Boolean::booleanValue).count() >= 6)
            split(group);
    }

    private boolean packAtDestination(Group group, World world) {
        for (State member : members(group, world))
            if (!controlled(member.mob)
                    && member.mob.getLocation().distanceSquared(group.reposition) > 4) return false;
        return true;
    }

    private List<State> members(Group group, World world) {
        List<State> result = new ArrayList<>();
        for (UUID id : group.members.keySet()) {
            State state = loaded.get(id);
            if (state != null
                    && state.mob.isValid()
                    && !state.mob.isDead()
                    && state.mob.getWorld() == world) result.add(state);
        }
        return result;
    }

    private LivingEntity nearestThreat(Mob mob, Group group) {
        LivingEntity result = null;
        double nearest = Double.POSITIVE_INFINITY;
        for (UUID id : group.threats.keySet()) {
            LivingEntity entity = living(id, mob.getWorld());
            if (entity == null || entity instanceof AbstractVillager
                    || entity instanceof Player player && !survival(player)) continue;
            double distance = entity.getLocation().distanceSquared(mob.getLocation());
            if (distance < nearest) {
                result = entity;
                nearest = distance;
            }
        }
        return result;
    }

    private LivingEntity findPrey(State state) {
        LivingEntity nearest = null;
        double score = Double.POSITIVE_INFINITY;
        for (Entity entity : state.mob.getNearbyEntities(PREY_RADIUS, 24, PREY_RADIUS)) {
            if (!(entity instanceof LivingEntity prey)
                    || !canHunt(state, prey)
                    || prey.getUniqueId().equals(state.group.avoidedPrey)) continue;
            double distance = prey.getLocation().distanceSquared(state.mob.getLocation());
            if (distance > PREY_RADIUS * PREY_RADIUS
                    || distance >= score
                    || !state.mob.hasLineOfSight(prey)) continue;
            nearest = prey;
            score = distance;
        }
        return nearest;
    }

    private boolean canHunt(State state, LivingEntity prey) {
        Mob hunter = state.mob;
        if (!predator(hunter.getType())
                || clock < state.group.satedUntil
                || !adult(hunter)
                || !prey.isValid()
                || prey.isDead()
                || prey.isInvulnerable()
                || hunter.getWorld() != prey.getWorld()
                || hunter == prey
                || predator(prey.getType())
                || prey instanceof AbstractVillager
                || protectedAnimal(prey)
                || prey instanceof Golem
                || prey instanceof ArmorStand) return false;
        if (hunter instanceof Fox) return foxPrey(prey);
        // Fish includes all four fish species; Squid also includes glow squid.
        if (prey instanceof Fish || prey instanceof Squid) return false;
        if (hunter instanceof PolarBear && !bearBiome(prey.getLocation())) return false;
        long hungry = Math.max(0, clock - state.group.satedUntil);
        if (prey instanceof Player player) return hungry >= PLAYER_HUNGER && survival(player);
        return PASSIVE_PREY.contains(prey.getType())
                || hungry >= NEUTRAL_HUNGER && NEUTRAL_PREY.contains(prey.getType());
    }

    private static boolean foxPrey(LivingEntity prey) {
        return prey instanceof Chicken
                || prey instanceof Rabbit
                || prey instanceof Cod
                || prey instanceof Salmon
                || prey instanceof TropicalFish
                || prey instanceof Turtle turtle && !turtle.isAdult() && !turtle.isInWater();
    }

    private static boolean survival(Player player) {
        return player.isOnline()
                && player.getGameMode() != GameMode.CREATIVE
                && player.getGameMode() != GameMode.SPECTATOR;
    }

    private static boolean spawningPlayer(Player player) {
        return player.isOnline()
                && player.getGameMode() != GameMode.SPECTATOR
                && player.getAffectsSpawning();
    }

    private void intent(State state, Mode mode, LivingEntity target, Location destination) {
        if (state.mode != mode
                || !Objects.equals(state.target, target == null ? null : target.getUniqueId())) {
            state.nextDrive = 0;
            if (target == null && state.mob.getTarget() != null) state.mob.setTarget(null);
        }
        state.mode = mode;
        state.target = target == null ? null : target.getUniqueId();
        state.destination = destination;
    }

    private void idle(State state) {
        if (state.mode != Mode.NONE) {
            state.mob.getPathfinder().stopPathfinding();
            if (state.mob.getTarget() != null
                    && state.target != null
                    && state.target.equals(state.mob.getTarget().getUniqueId()))
                state.mob.setTarget(null);
            if (state.mob instanceof Wolf wolf && !wolf.isTamed()) wolf.setAngry(false);
        }
        state.mode = Mode.NONE;
        state.target = null;
        state.destination = null;
    }

    private void drive(State state) {
        if (clock < state.nextDrive || controlled(state.mob)) return;
        state.nextDrive = clock + DRIVE_INTERVAL;
        Mob mob = state.mob;
        LivingEntity target = living(state.target, mob.getWorld());
        Location destination = state.destination;
        if (state.mode == Mode.HUNT || state.mode == Mode.FIGHT) {
            if (target == null || target instanceof AbstractVillager
                    || state.mode == Mode.HUNT && !canHunt(state, target)) {
                idle(state);
                return;
            }
            if (mob.getTarget() != target) {
                settingTarget = true;
                try {
                    mob.setTarget(target);
                } finally {
                    settingTarget = false;
                }
            }
            if (mob.getTarget() != target) {
                idle(state);
                return;
            }
            if (mob instanceof Fox fox) {
                fox.setSleeping(false);
                fox.setCrouching(false);
            }
            if (mob instanceof Wolf wolf) wolf.setAngry(true);
            mob.lookAt(target);
            destination = target.getLocation();
            double reach = mob instanceof PolarBear ? 3.0 : 2.1;
            double distance = mob.getLocation().distanceSquared(target.getLocation());
            if (clock >= state.nextAttack && mob.hasLineOfSight(target)) {
                if (mob instanceof Llama llama && distance <= 16 * 16) {
                    Vector direction =
                            target.getEyeLocation()
                                    .toVector()
                                    .subtract(llama.getEyeLocation().toVector());
                    if (direction.lengthSquared() > 0.01)
                        llama.launchProjectile(
                                LlamaSpit.class, direction.normalize().multiply(1.5));
                    state.nextAttack = clock + 2 * SECOND;
                } else if (distance <= reach * reach) {
                    state.nextAttack = clock + SECOND;
                    if (mob instanceof Goat) target.damage(adult(mob) ? 4.0 : 2.0, mob);
                    else mob.attack(target);
                }
            }
        }
        if (destination == null || destination.getWorld() != mob.getWorld()) return;
        if (mob.getLocation().distanceSquared(destination) < 1.5) return;
        if (!loadedRectangle(mob.getLocation(), destination)) return;
        // Let navigation choose the route to prey. A straight-line ground waypoint can be
        // missing on slopes, in water or behind obstacles, leaving an angry animal motionless.
        Pathfinder.PathResult path =
                state.mode == Mode.HUNT || state.mode == Mode.FIGHT
                        ? mob.getPathfinder().findPath(target)
                        : mob.getPathfinder().findPath(destination);
        // A visible animal can be outside the native pathfinder's search range.
        // Use a short loaded waypoint only if the direct route failed.
        if (path == null && state.mode == Mode.HUNT
                && mob.getLocation().distanceSquared(destination) > 14 * 14) {
            Location step = nearbyWaypoint(mob, destination);
            if (step != null) path = mob.getPathfinder().findPath(step);
        }
        if (path == null) return;
        if (mob instanceof PolarBear && bearBiome(mob.getLocation())) {
            for (Location point : path.getPoints()) if (!bearBiome(point)) return;
        }
        mob.getPathfinder()
                .moveTo(
                        path,
                        state.mode == Mode.FLEE
                                ? FLEE_SPEED
                                : state.mode == Mode.HUNT || state.mode == Mode.FIGHT
                                        ? CHASE_SPEED
                                        : WALK_SPEED);
    }

    private Location fleeDestination(Mob mob, LivingEntity attacker) {
        double randomAngle = ThreadLocalRandom.current().nextDouble(Math.PI * 2);
        Vector away =
                attacker == null
                        ? new Vector(Math.cos(randomAngle), 0, Math.sin(randomAngle))
                        : mob.getLocation()
                                .toVector()
                                .subtract(attacker.getLocation().toVector())
                                .setY(0);
        if (away.lengthSquared() < .01) away = new Vector(1, 0, 0);
        double angle = Math.atan2(away.getZ(), away.getX());
        for (int tries = 0; tries < 10; tries++) {
            double turn = angle + ThreadLocalRandom.current().nextDouble(-1.05, 1.05);
            double distance = ThreadLocalRandom.current().nextDouble(5, 10);
            Location point =
                    ground(
                            mob,
                            mob.getLocation().getX() + Math.cos(turn) * distance,
                            mob.getLocation().getZ() + Math.sin(turn) * distance);
            if (point != null) return point;
        }
        return null;
    }

    private Location nearbyWaypoint(Mob mob, Location target) {
        Location from = mob.getLocation();
        Vector offset = target.toVector().subtract(from.toVector());
        if (offset.lengthSquared() <= 14 * 14) return target.clone();
        offset.setY(0);
        if (offset.lengthSquared() < .01) return null;
        offset.normalize().multiply(12);
        return ground(mob, from.getX() + offset.getX(), from.getZ() + offset.getZ());
    }

    private Location ground(Mob mob, double x, double z) {
        World world = mob.getWorld();
        int bx = (int) Math.floor(x), bz = (int) Math.floor(z);
        if (!world.isChunkLoaded(bx >> 4, bz >> 4)) return null;
        for (int offset : new int[] {0, 1, -1, 2, -2, 3, -3}) {
            int y = mob.getLocation().getBlockY() + offset;
            if (y <= world.getMinHeight() || y + 1 >= world.getMaxHeight()) continue;
            Block feet = world.getBlockAt(bx, y, bz), below = feet.getRelative(0, -1, 0);
            if (!feet.isPassable()
                    || feet.isLiquid()
                    || !feet.getRelative(0, 1, 0).isPassable()
                    || !below.getType().isSolid()
                    || below.getType() == Material.MAGMA_BLOCK
                    || below.getType() == Material.CACTUS
                    || below.getType() == Material.CAMPFIRE
                    || below.getType() == Material.SOUL_CAMPFIRE
                    || below.getType() == Material.POWDER_SNOW) continue;
            Location result = new Location(world, bx + .5, y, bz + .5);
            if (mob instanceof PolarBear && !bearBiome(result)) continue;
            return result;
        }
        return null;
    }

    private static boolean loadedRectangle(Location from, Location to) {
        World world = from.getWorld();
        for (int x = Math.min(from.getBlockX(), to.getBlockX()) >> 4;
                x <= (Math.max(from.getBlockX(), to.getBlockX()) >> 4);
                x++)
            for (int z = Math.min(from.getBlockZ(), to.getBlockZ()) >> 4;
                    z <= (Math.max(from.getBlockZ(), to.getBlockZ()) >> 4);
                    z++) if (!world.isChunkLoaded(x, z)) return false;
        return true;
    }

    private static boolean bearBiome(Location location) {
        return BEAR_BIOMES.contains(location.getBlock().getBiome());
    }

    private Location bearRefuge(Mob mob) {
        Location best = null;
        double closest = Double.POSITIVE_INFINITY;
        Location from = mob.getLocation();
        World world = mob.getWorld();
        for (int dx = -48; dx <= 48; dx += 4)
            for (int dz = -48; dz <= 48; dz += 4) {
                int x = from.getBlockX() + dx, z = from.getBlockZ() + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                Block top = world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                Location point = top.getLocation().add(.5, 1, .5);
                if (!bearBiome(point) || !point.getBlock().isPassable()) continue;
                double distance = from.distanceSquared(point);
                if (distance < closest) {
                    closest = distance;
                    best = point;
                }
            }
        return best;
    }

    private static LivingEntity living(UUID id, World world) {
        if (id == null) return null;
        Entity entity = Bukkit.getEntity(id);
        return entity instanceof LivingEntity living
                        && living.isValid()
                        && !living.isDead()
                        && living.getWorld() == world
                ? living
                : null;
    }

    private static LivingEntity attacker(Entity entity) {
        if (entity instanceof LivingEntity living) return living;
        if (entity instanceof Projectile projectile) {
            ProjectileSource source = projectile.getShooter();
            if (source instanceof LivingEntity living) return living;
        }
        if (entity instanceof TNTPrimed tnt && tnt.getSource() instanceof LivingEntity living)
            return living;
        return null;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (event.getFinalDamage() <= 0) return;
        LivingEntity attacker = attacker(event.getDamager());
        if (attacker == null) return;
        State hunter = loaded.get(attacker.getUniqueId());
        if (hunter != null
                && hunter.mode == Mode.HUNT
                && hunter.target != null
                && hunter.target.equals(event.getEntity().getUniqueId())
                && event.getEntity() instanceof LivingEntity prey
                && canHunt(hunter, prey)) {
            hunter.group.lastHuntProgress = clock;
            huntHits.put(
                    event.getEntity().getUniqueId(),
                    new Hit(attacker.getUniqueId(), hunter.group.id, clock));
        } else huntHits.remove(event.getEntity().getUniqueId());
        State victim = loaded.get(event.getEntity().getUniqueId());
        if (victim == null) return;
        Group group = victim.group;
        if (!HERDS.contains(group.type) && !predator(group.type)) return;
        if (hunter != null && hunter.group == group) return;
        group.threats.put(attacker.getUniqueId(), clock + THREAT_MEMORY);
        if (!defender(group.type) && !predator(group.type)) {
            group.panicUntil = clock + PANIC_TICKS;
            group.retreating = true;
        }
        if (!attacker.getUniqueId().equals(group.prey)) group.prey = null;
        for (State member : members(group, victim.mob.getWorld())) member.nextThink = clock;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onControlledAttack(EntityDamageByEntityEvent event) {
        LivingEntity source = attacker(event.getDamager());
        if (source == null) return;
        if (event.getEntity() instanceof AbstractVillager && predator(source.getType())) {
            event.setCancelled(true);
            return;
        }
        State state = loaded.get(source.getUniqueId());
        if (predator(source.getType())
                && !(source instanceof Tameable tame && tame.isTamed())
                && event.getEntity() instanceof LivingEntity target
                && protectedAnimal(target)
                && (state == null || state.group.threats.getOrDefault(target.getUniqueId(), 0L) <= clock)) {
            event.setCancelled(true);
            return;
        }
        if (state == null) return;
        State victim = loaded.get(event.getEntity().getUniqueId());
        if (state.group.retreating
                || state.group.panicUntil > clock
                || victim != null && victim.group == state.group
                || state.mode == Mode.HUNT
                        && event.getEntity() instanceof LivingEntity prey
                        && !canHunt(state, prey)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(EntityDeathEvent event) {
        UUID id = event.getEntity().getUniqueId();
        Hit hit = huntHits.remove(id);
        if (hit != null
                && clock - hit.at <= HIT_MEMORY
                && event.getEntity().getLastDamageCause()
                        instanceof EntityDamageByEntityEvent damage) {
            LivingEntity source = attacker(damage.getDamager());
            Group group = groups.get(hit.group);
            if (source != null && source.getUniqueId().equals(hit.hunter) && group != null) {
                if (!(event.getEntity() instanceof Player)) {
                    event.getDrops().clear();
                    event.setDroppedExp(0);
                }
                satiate(group);
            }
        }
        State victim = loaded.get(id);
        if (victim == null) return;
        Group group = victim.group;
        group.deaths.addLast(clock);
        while (!group.deaths.isEmpty() && clock - group.deaths.peekFirst() > DEATH_WINDOW)
            group.deaths.removeFirst();
        if (defender(group.type) && group.deaths.size() >= 2) {
            group.panicUntil = clock + PANIC_TICKS;
            group.retreating = true;
            group.prey = null;
            for (State member : members(group, victim.mob.getWorld())) {
                idle(member);
                member.nextThink = clock;
            }
        }
        forget(victim, true);
    }

    private void satiate(Group group) {
        long duration =
                group.type == EntityType.WOLF
                        ? Math.max(1, WOLF_MEAL / Math.max(1, group.members.size()))
                        : SOLITARY_MEAL;
        group.satedUntil = clock + duration;
        group.prey = null;
        group.timedPrey = null;
        group.reposition = null;
        group.avoidedPrey = null;
        group.threats.clear();
        group.panicUntil = 0;
        group.retreating = false;
        for (UUID id : group.members.keySet()) {
            State state = loaded.get(id);
            if (state != null) {
                idle(state);
                state.nextThink = clock;
            }
        }
        dirty = true;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFeed(PlayerInteractEntityEvent event) {
        if (!(event.getRightClicked() instanceof Wolf)) return;
        State wolf = loaded.get(event.getRightClicked().getUniqueId());
        if (wolf == null || clock < wolf.group.satedUntil) return;
        boolean hunted =
                !((Wolf) wolf.mob).isTamed()
                        && event.getPlayer().getUniqueId().equals(wolf.group.prey);
        if (!hunted)
            for (State member : members(wolf.group, wolf.mob.getWorld()))
                if (member.mode == Mode.HUNT
                        && event.getPlayer().getUniqueId().equals(member.target)) hunted = true;
        if (!hunted) return;
        EquipmentSlot hand = event.getHand();
        ItemStack item =
                hand == EquipmentSlot.HAND
                        ? event.getPlayer().getInventory().getItemInMainHand()
                        : event.getPlayer().getInventory().getItemInOffHand();
        if (!WOLF_OFFERINGS.contains(item.getType()) || item.getAmount() <= 0) return;
        event.setCancelled(true);
        item.setAmount(item.getAmount() - 1);
        if (hand == EquipmentSlot.HAND) event.getPlayer().getInventory().setItemInMainHand(item);
        else event.getPlayer().getInventory().setItemInOffHand(item);
        satiate(wolf.group);
        wolf.mob.getWorld().playSound(wolf.mob.getLocation(), Sound.ENTITY_GENERIC_EAT, .7f, 1f);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onTarget(EntityTargetLivingEntityEvent event) {
        State state = loaded.get(event.getEntity().getUniqueId());
        LivingEntity target = event.getTarget();
        if (target instanceof AbstractVillager && predator(event.getEntityType())) {
            event.setCancelled(true);
            return;
        }
        if (target != null && predator(event.getEntityType())
                && !(event.getEntity() instanceof Tameable tame && tame.isTamed())
                && protectedAnimal(target)
                && (state == null || state.group.threats.getOrDefault(target.getUniqueId(), 0L) <= clock)) {
            event.setCancelled(true);
            return;
        }
        if (state == null || target == null || settingTarget) return;
        if (state.mob instanceof Wolf wolf && wolf.isTamed()) return;
        if (state.group.panicUntil > clock || state.group.retreating) {
            event.setCancelled(true);
            return;
        }
        if (predator(state.mob.getType()) || defender(state.mob.getType())) {
            boolean defense = state.group.threats.getOrDefault(target.getUniqueId(), 0L) > clock;
            boolean hunt =
                    state.mode == Mode.HUNT
                            && target.getUniqueId().equals(state.target)
                            && canHunt(state, target);
            if (!defense && !hunt) event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBearMove(EntityMoveEvent event) {
        if (!(event.getEntity() instanceof PolarBear) || !running) return;
        Location from = event.getFrom(), to = event.getTo();
        if (from.getBlockX() == to.getBlockX()
                && from.getBlockY() == to.getBlockY()
                && from.getBlockZ() == to.getBlockZ()) return;
        if (bearBiome(from) && !bearBiome(to)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpawnCheck(CreatureSpawnEvent event) {
        if (!naturalReason(event.getSpawnReason())) return;
        EntityType type = event.getEntityType();
        if (!ecologySpecies(type)) return;
        Location at = event.getLocation();
        if (predator(type) && !predatorBiome(type, at.getBlock().getBiome())) {
            event.setCancelled(true);
            return;
        }
        // World generation can precede the loading of prey and observers. Keep its
        // original animal groups, then use feedback for subsequent live spawns.
        if (event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.CHUNK_GEN) return;
        if (!arrivalOpen(type, at) || !spawningAllowed(at)) {
            event.setCancelled(true);
            return;
        }
        Population local = population(at, event.getEntity());
        // The supplemental spawner already rolled its chance. Never roll twice.
        if (!local.roomFor(type, 1)
                || !ecologySpawning && ThreadLocalRandom.current().nextDouble() >= local.multiplier(type))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent event) {
        if (event.getSpawnReason() == CreatureSpawnEvent.SpawnReason.NATURAL
                && ecologySpecies(event.getEntityType()))
            rememberArrival(event.getEntityType(), event.getLocation());
        if (!(event.getEntity() instanceof Mob mob) || !managed(mob)) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!running || !mob.isValid()) return;
            State state = track(mob);
            if (state == null || !HERDS.contains(mob.getType())) return;
            State neighbor = nearestSpecies(state);
            if (neighbor != null
                    && mob.getLocation().distanceSquared(neighbor.mob.getLocation())
                            <= GROUP_JOIN_RADIUS * GROUP_JOIN_RADIUS)
                merge(state.group, neighbor.group);
        }, serverTicks(1));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreed(EntityBreedEvent event) {
        // Let Minecraft manage player-bred pets without imposing herd cooldowns.
        if (protectedAnimal(event.getMother()) || protectedAnimal(event.getFather())) return;
        if (event.getMother() instanceof Mob mother && managed(mother))
            breedingGroupCooldown(mother, clock + breedInterval(mother));
        if (event.getFather() instanceof Mob father && managed(father))
            breedingGroupCooldown(father, clock + breedInterval(father));
        if (!(event.getEntity() instanceof Mob baby) || !managed(baby)) return;
        breedingCooldown(baby, clock + MATURATION);
        Bukkit.getScheduler()
                .runTask(
                        plugin,
                        () -> {
                            if (!running || !baby.isValid()) return;
                            State child = track(baby),
                                    mother = loaded.get(event.getMother().getUniqueId());
                            if (child != null
                                    && mother != null
                                    && HERDS.contains(child.mob.getType())
                                    && child.mob.getType() == mother.mob.getType())
                                attach(child, mother.group);
                        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTame(EntityTameEvent event) {
        if (!(event.getEntity() instanceof Wolf)) return;
        State state = loaded.get(event.getEntity().getUniqueId());
        if (state != null) {
            long until = state.group.satedUntil;
            idle(state);
            Group pet = newGroup(EntityType.WOLF);
            pet.satedUntil = until;
            attach(state, pet);
        }
    }

    @EventHandler
    public void onLoad(EntitiesLoadEvent event) {
        if (!running) return;
        for (Entity entity : event.getEntities()) if (entity instanceof Mob mob) track(mob);
    }

    @EventHandler
    public void onUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            State state = loaded.get(entity.getUniqueId());
            if (state != null) forget(state, false);
        }
    }

    @EventHandler
    public void onRemoved(EntityRemoveFromWorldEvent event) {
        UUID id = event.getEntity().getUniqueId();
        if (!loaded.containsKey(id) || !running) return;
        // Chunk unload notifications remove runtime state first. Other removals also
        // need to delete membership so pack sizes cannot retain nonexistent animals.
        Bukkit.getScheduler()
                .runTask(
                        plugin,
                        () -> {
                            State state = loaded.get(id);
                            if (running && state != null && !state.mob.isValid())
                                forget(state, true);
                        });
    }

    private static int random(int min, int max) {
        return ThreadLocalRandom.current().nextInt(min, max);
    }

    private boolean starve(State state) {
        if (state.mob instanceof Tameable tame && tame.isTamed()) return false;
        if (clock < state.nextStarvationCheck) return false;
        state.nextStarvationCheck = clock + STARVATION_RECHECK;
        EntityDamageEvent event =
                new EntityDamageEvent(
                        state.mob, EntityDamageEvent.DamageCause.STARVATION, state.mob.getHealth());
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled() || !state.mob.isValid() || state.mob.isDead())
            return state.mob.isDead();
        huntHits.remove(state.mob.getUniqueId());
        state.mob.setLastDamageCause(event);
        state.mob.setHealth(0);
        return true;
    }

    // Vanilla advances negative ages itself, once per server tick. Convert the remaining
    // growth time once, including when reloading a baby after a speed change.
    private void scaleGrowth(Mob mob) {
        if (!(mob instanceof Ageable age) || age.isAdult() || age.getAgeLock()) return;
        var data = mob.getPersistentDataContainer();
        double previous = data.getOrDefault(growthSpeedKey, PersistentDataType.DOUBLE, 1.0);
        if (previous == MOD_SPEED) return;
        long ticks = Math.round(-age.getAge() * previous / MOD_SPEED);
        age.setAge(-(int) Math.max(1L, Math.min(Integer.MAX_VALUE, ticks)));
        data.set(growthSpeedKey, PersistentDataType.DOUBLE, MOD_SPEED);
    }

    private static long breedInterval(Mob mob) {
        return predator(mob.getType()) ? PREDATOR_BREED_COOLDOWN : PREY_BREED_COOLDOWN;
    }

    private long nextBirth(Mob mob) {
        return mob.getPersistentDataContainer().getOrDefault(breedKey, PersistentDataType.LONG, 0L);
    }

    private void breedingGroupCooldown(Mob mob, long until) {
        breedingCooldown(mob, until);
        State state = loaded.get(mob.getUniqueId());
        if (state == null) return;
        state.group.breedUntil = Math.max(state.group.breedUntil, until);
        // Foxes and bears have individual groups, so apply the same cooldown to nearby peers.
        if (!HERDS.contains(mob.getType()) && predator(mob.getType()))
            for (State peer : species.getOrDefault(mob.getType(), Set.of()))
                if (peer.mob.getWorld() == mob.getWorld()
                        && peer.mob.isValid()
                        && peer.mob.getLocation().distanceSquared(mob.getLocation())
                                <= GROUP_JOIN_RADIUS * GROUP_JOIN_RADIUS)
                    peer.group.breedUntil = Math.max(peer.group.breedUntil, until);
        dirty = true;
    }

    private long effectiveBirth(Mob mob) {
        State state = loaded.get(mob.getUniqueId());
        return Math.max(nextBirth(mob), state == null ? 0 : state.group.breedUntil);
    }

    private void breedingCooldown(Mob mob, long until) {
        mob.getPersistentDataContainer().set(breedKey, PersistentDataType.LONG, until);
        syncBreedingAge(mob);
    }

    private void syncBreedingAge(Mob mob) {
        if (protectedAnimal(mob)) {
            mob.getPersistentDataContainer().remove(breedKey);
            return;
        }
        if (mob instanceof Breedable animal
                && animal.isAdult()
                && !animal.getAgeLock()
                && mob.getPersistentDataContainer().has(breedKey, PersistentDataType.LONG)) {
            long left = nextBirth(mob) - clock;
            animal.setAge(left <= 0 ? 0 : (int) Math.min(Integer.MAX_VALUE, serverTicks(left)));
            if (left <= 0) mob.getPersistentDataContainer().remove(breedKey);
        }
    }

    private boolean readyToBreed(State state) {
        Mob mob = state.mob;
        return mob instanceof Breedable animal
                && !(mob instanceof AbstractVillager)
                && !protectedAnimal(mob)
                && animal.isAdult()
                && !animal.getAgeLock()
                && mob.hasAI()
                && mob.isValid()
                && !mob.isDead()
                && !mob.isInsideVehicle()
                && mob.getPassengers().isEmpty()
                && (!predator(mob.getType()) || state.group.satedUntil > clock)
                && effectiveBirth(mob) <= clock
                && !state.group.retreating
                && state.group.panicUntil <= clock
                && state.group.threats.isEmpty()
                && state.mode != Mode.HUNT
                && state.mode != Mode.FIGHT
                && state.mode != Mode.FLEE;
    }

    private void naturalBreed(State mother) {
        if (!readyToBreed(mother) || birthsThisPass >= MAX_BIRTHS_PER_PASS) return;
        State father = null;
        double nearest = BREED_RADIUS * BREED_RADIUS;
        for (State other : species.getOrDefault(mother.mob.getType(), Set.of())) {
            if (other == mother
                    || !readyToBreed(other)
                    || other.mob.getWorld() != mother.mob.getWorld()) continue;
            double distance = mother.mob.getLocation().distanceSquared(other.mob.getLocation());
            if (distance <= nearest && mother.mob.hasLineOfSight(other.mob)) {
                father = other;
                nearest = distance;
            }
        }
        if (father == null) return;
        EntityType type = mother.mob.getType();
        Location midpoint =
                mother.mob.getLocation().clone().add(father.mob.getLocation()).multiply(.5);
        Location at =
                mother.mob instanceof Axolotl
                        ? midpoint
                        : ground(mother.mob, midpoint.getX(), midpoint.getZ());
        if (at == null || !at.getWorld().isChunkLoaded(at.getBlockX() >> 4, at.getBlockZ() >> 4))
            return;
        if (ecologySpecies(type)) {
            if (!arrivalOpen(type, at)) return;
            Population local = population(at, null);
            if (!local.roomFor(type, 1) || predator(type) && local.prey < local.preyNeeded())
                return;
        }
        Mob parentA = mother.mob, parentB = father.mob;
        Entity spawned =
                parentA.getWorld()
                        .spawnEntity(
                                at,
                                parentA.getType(),
                                CreatureSpawnEvent.SpawnReason.BREEDING,
                                baby -> {
                                    if (baby instanceof Ageable ageable) ageable.setAge(-(int) MATURATION);
                                    if (baby instanceof Mob offspring) {
                                        inherit(offspring, parentA, parentB);
                                        breedingCooldown(offspring, clock + MATURATION);
                                    }
                                });
        if (!(spawned instanceof Mob baby) || !baby.isValid()) return;
        EntityBreedEvent event =
                new EntityBreedEvent(baby, parentA, parentB, null, null, random(1, 8));
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            baby.remove();
            return;
        }
        if (ecologySpecies(type)) rememberArrival(type, at);
        birthsThisPass++;
        if (parentA instanceof org.bukkit.entity.Animals animal) animal.setLoveModeTicks(0);
        if (parentB instanceof org.bukkit.entity.Animals animal) animal.setLoveModeTicks(0);
        parentA.getWorld()
                .spawnParticle(Particle.HEART, at.clone().add(0, .7, 0), 6, .4, .3, .4, 0);
        if (event.getExperience() > 0)
            parentA.getWorld().spawn(at, ExperienceOrb.class).setExperience(event.getExperience());
    }

    private static void inherit(Mob baby, Mob a, Mob b) {
        Mob choice = ThreadLocalRandom.current().nextBoolean() ? a : b;
        if (baby instanceof Sheep child && choice instanceof Sheep parent)
            child.setColor(parent.getColor());
        if (baby instanceof MushroomCow child && choice instanceof MushroomCow parent)
            child.setVariant(parent.getVariant());
        if (baby instanceof Horse child && choice instanceof Horse parent) {
            child.setColor(parent.getColor());
            child.setStyle(parent.getStyle());
        }
        if (baby instanceof Llama child && choice instanceof Llama parent) {
            child.setColor(parent.getColor());
            if (a instanceof Llama first && b instanceof Llama second)
                child.setStrength(
                        random(1, Math.max(first.getStrength(), second.getStrength()) + 1));
        }
        if (baby instanceof Rabbit child && choice instanceof Rabbit parent)
            child.setRabbitType(parent.getRabbitType());
        if (baby instanceof Fox child && choice instanceof Fox parent)
            child.setFoxType(parent.getFoxType());
        if (baby instanceof Cat child && choice instanceof Cat parent)
            child.setCatType(parent.getCatType());
        if (baby instanceof Parrot child && choice instanceof Parrot parent)
            child.setVariant(parent.getVariant());
        if (baby instanceof Axolotl child && choice instanceof Axolotl parent)
            child.setVariant(parent.getVariant());
        if (baby instanceof Panda child && a instanceof Panda first && b instanceof Panda second) {
            child.setMainGene(first.getMainGene());
            child.setHiddenGene(second.getMainGene());
        }
        if (baby instanceof Tameable child) {
            Tameable parent =
                    a instanceof Tameable first && first.isTamed()
                            ? first
                            : b instanceof Tameable second && second.isTamed() ? second : null;
            if (parent != null && parent.getOwner() != null) child.setOwner(parent.getOwner());
        }
        if (baby instanceof AbstractHorse child
                && a instanceof AbstractHorse first
                && b instanceof AbstractHorse second) {
            for (org.bukkit.attribute.Attribute attribute :
                    new org.bukkit.attribute.Attribute[] {
                        org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH,
                        org.bukkit.attribute.Attribute.GENERIC_MOVEMENT_SPEED,
                        org.bukkit.attribute.Attribute.HORSE_JUMP_STRENGTH
                    }) {
                var one = first.getAttribute(attribute);
                var two = second.getAttribute(attribute);
                var result = child.getAttribute(attribute);
                if (one != null && two != null && result != null)
                    result.setBaseValue(
                            (one.getBaseValue() + two.getBaseValue() + result.getBaseValue())
                                    / 3.0);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBreedCheck(EntityBreedEvent event) {
        if (protectedAnimal(event.getMother()) || protectedAnimal(event.getFather())) {
            if (!(event.getBreeder() instanceof Player)) event.setCancelled(true);
            return;
        }
        if (event.getMother() instanceof Mob mother
                        && managed(mother)
                        && effectiveBirth(mother) > clock
                || event.getFather() instanceof Mob father
                        && managed(father)
                        && effectiveBirth(father) > clock) event.setCancelled(true);
    }

    private static boolean naturalReason(CreatureSpawnEvent.SpawnReason reason) {
        return reason == CreatureSpawnEvent.SpawnReason.NATURAL
                || reason == CreatureSpawnEvent.SpawnReason.CHUNK_GEN;
    }

    private static boolean wolfBiome(Biome biome) {
        return !NO_WOLF_BIOMES.contains(biome);
    }

    private static boolean predatorBiome(EntityType type, Biome biome) {
        return switch (type) {
            case WOLF -> wolfBiome(biome);
            case POLAR_BEAR -> BEAR_BIOMES.contains(biome);
            case FOX -> FOX_BIOMES.contains(biome);
            default -> false;
        };
    }

    private static int predatorSpawnCap(EntityType type) {
        return switch (type) {
            case WOLF -> WOLF_LOCAL_SPAWN_CAP;
            case POLAR_BEAR -> POLAR_BEAR_LOCAL_SPAWN_CAP;
            case FOX -> FOX_LOCAL_SPAWN_CAP;
            default -> 0;
        };
    }

    private static double predatorSpawnChance(EntityType type) {
        return switch (type) {
            case WOLF -> WOLF_CHUNK_CHANCE;
            case POLAR_BEAR -> POLAR_BEAR_CHUNK_CHANCE;
            case FOX -> FOX_CHUNK_CHANCE;
            default -> 0;
        };
    }

    private static boolean ecologySpecies(EntityType type) {
        return predator(type) || LAND_PREY.contains(type);
    }

    // Count actual nearby animals. In particular, neither pets, villagers, hostile
    // mobs nor rival predators can inflate the supply of food for new predators.
    private static final class Population {
        int prey, foxFood, bearFood, wolves, bears, foxes, hunters;
        int predators() { return wolves + bears + foxes; }

        boolean roomFor(EntityType type, int count) {
            if (count <= 0) return false;
            if (!predator(type)) return prey + count <= PREY_CAP;
            int same = type == EntityType.WOLF ? wolves : type == EntityType.FOX ? foxes : bears;
            return same + count <= predatorSpawnCap(type) && predators() + count <= PREDATOR_CAP;
        }

        // Give recovering herds room to grow when only one or two hunters remain.
        // An established population can still grow through the start of a decline.
        int preyNeeded() {
            return hunters >= ESTABLISHED_HUNTERS
                    ? MIN_PREY_FOR_MORE_PREDATORS : MIN_PREY_FOR_PREDATORS;
        }

        double multiplier(EntityType type) {
            if (!roomFor(type, 1)) return 0;
            if (!predator(type)) {
                double pressure = Math.min(1.0, hunters / (double) PREDATORS_FOR_MIN_PREY_SPAWNS);
                return PREY_SPAWN_FACTOR * Math.pow(1 - pressure, 3);
            }
            int food = type == EntityType.FOX ? foxFood
                    : type == EntityType.POLAR_BEAR ? bearFood : prey;
            int required = preyNeeded();
            if (prey < required || food < (type == EntityType.FOX ? MIN_FOOD_FOR_FOXES : required))
                return 0;
            double abundance = Math.min(1.0, food / (double) PREY_FOR_MAX_PREDATOR_SPAWNS);
            return MIN_PREDATOR_MULTIPLIER
                    + (MAX_PREDATOR_MULTIPLIER - MIN_PREDATOR_MULTIPLIER) * abundance;
        }
    }

    private Population population(Location at, Entity incoming) {
        Population p = new Population();
        for (Entity e : at.getWorld().getNearbyEntities(at, ECOLOGY_RADIUS, ECOLOGY_RADIUS, ECOLOGY_RADIUS)) {
            if (e == incoming || !ecologySpecies(e.getType()) || e.isDead() || !e.isValid()
                    || e instanceof Tameable tame && tame.isTamed()
                    || e.getLocation().distanceSquared(at) > ECOLOGY_RADIUS * ECOLOGY_RADIUS) continue;
            if (predator(e.getType()) && e instanceof Mob mob && adult(mob)) p.hunters++;
            switch (e.getType()) {
                case WOLF -> p.wolves++;
                case FOX -> p.foxes++;
                case POLAR_BEAR -> p.bears++;
                default -> {
                    if (e.isInvulnerable()) continue;
                    p.prey++;
                    if (e instanceof Chicken || e instanceof Rabbit) p.foxFood++;
                    if (bearBiome(e.getLocation())) p.bearFood++;
                }
            }
        }
        return p;
    }

    // Keep just one short-lived record per successful local addition. No queued
    // spawns, no chunk tickets and no stored World or Entity references.
    private record Arrival(UUID world, double x, double y, double z, boolean hunter, long until) {}

    private boolean arrivalOpen(EntityType type, Location at) {
        boolean hunter = predator(type);
        UUID world = at.getWorld().getUID();
        for (Arrival recent : recentArrivals) {
            if (recent.hunter != hunter || !recent.world.equals(world)) continue;
            double dx = at.getX() - recent.x, dy = at.getY() - recent.y, dz = at.getZ() - recent.z;
            if (dx * dx + dy * dy + dz * dz <= ECOLOGY_RADIUS * ECOLOGY_RADIUS) return false;
        }
        return true;
    }

    private void rememberArrival(EntityType type, Location at) {
        boolean hunter = predator(type);
        long gap = hunter ? PREDATOR_ARRIVAL_GAP : PREY_ARRIVAL_GAP;
        recentArrivals.add(new Arrival(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ(),
                hunter, clock + gap));
    }

    private static boolean room(Location at, double width, double height, boolean water) {
        World world = at.getWorld();
        double radius = width / 2;
        for (int x = (int) Math.floor(at.getX() - radius);
                x <= (int) Math.floor(at.getX() + radius);
                x++)
            for (int z = (int) Math.floor(at.getZ() - radius);
                    z <= (int) Math.floor(at.getZ() + radius);
                    z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
                for (int y = at.getBlockY(); y < (int) Math.ceil(at.getY() + height); y++) {
                    if (y < world.getMinHeight() || y >= world.getMaxHeight()) return false;
                    Block block = world.getBlockAt(x, y, z);
                    if (!block.isPassable() || block.isLiquid() && !water) return false;
                }
            }
        return true;
    }

    private boolean spawningAllowed(Location at) {
        World world = at.getWorld();
        return world.getAllowAnimals()
                && Boolean.TRUE.equals(world.getGameRuleValue(GameRule.DO_MOB_SPAWNING))
                && world.getSpawnLimit(SpawnCategory.ANIMAL) > 0
                && spawnObserver(at) != null;
    }

    private Player spawnObserver(Location at) {
        World world = at.getWorld();
        Player observer = null;
        double nearest = 128 * 128;
        for (Player player : world.getPlayers()) {
            if (!spawningPlayer(player)) continue;
            double distance = player.getLocation().distanceSquared(at);
            if (distance < 24 * 24) return null;
            if (distance <= nearest) {
                nearest = distance;
                observer = player;
            }
        }
        return observer;
    }

    // Only supplement land prey on sunlit grass in common grazing habitats.
    // Other biomes retain their own native prey species.
    private Location preySpawnLocation(World world, int x, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return null;
        Block top = world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        if (top.getType() == Material.SNOW) top = top.getRelative(0, -1, 0);
        if (top.getType() != Material.GRASS_BLOCK) return null;
        Block feet = top.getRelative(0, 1, 0);
        if (feet.getType() == Material.SNOW) feet = feet.getRelative(0, 1, 0);
        if (feet.getLightLevel() < 9) return null;
        switch (feet.getBiome()) {
            case PLAINS, SUNFLOWER_PLAINS, FOREST, FLOWER_FOREST, BIRCH_FOREST,
                    OLD_GROWTH_BIRCH_FOREST, DARK_FOREST, TAIGA, SNOWY_TAIGA,
                    OLD_GROWTH_PINE_TAIGA, OLD_GROWTH_SPRUCE_TAIGA, MEADOW,
                    WINDSWEPT_HILLS, WINDSWEPT_GRAVELLY_HILLS, WINDSWEPT_FOREST,
                    SAVANNA, SAVANNA_PLATEAU, WINDSWEPT_SAVANNA, SNOWY_PLAINS -> {
                Location at = feet.getLocation().add(.5, 0, .5);
                return room(at, .95, 1.5, false) ? at : null;
            }
            default -> { return null; }
        }
    }

    private Location predatorSpawnLocation(World world, int x, int z, EntityType type) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return null;
        Block surface = world.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        // Some snow layers do not contribute to this height map. Spawn above them either way.
        if (surface.getRelative(0, 1, 0).getType() == Material.SNOW)
            surface = surface.getRelative(0, 1, 0);
        Block support =
                surface.getType() == Material.SNOW ? surface.getRelative(0, -1, 0) : surface;
        Material material = support.getType();
        if (!material.isSolid()
                || Tag.LEAVES.isTagged(material)
                || material == Material.MAGMA_BLOCK
                || material == Material.CACTUS
                || material == Material.CAMPFIRE
                || material == Material.SOUL_CAMPFIRE
                || material == Material.POWDER_SNOW) return null;
        Location at = surface.getLocation().add(.5, 1, .5);
        return predatorBiome(type, at.getBlock().getBiome())
                        && at.getBlock().getLightLevel() >= 9
                        && room(
                                at,
                                type == EntityType.POLAR_BEAR ? 1.4 : .6,
                                type == EntityType.POLAR_BEAR ? 1.4 : .85,
                                false)
                ? at
                : null;
    }

    private void spawnAnimals() {
        for (World world : Bukkit.getWorlds()) {
            if (world.getEnvironment() != World.Environment.NORMAL || !world.getAllowAnimals()
                    || !Boolean.TRUE.equals(world.getGameRuleValue(GameRule.DO_MOB_SPAWNING))
                    || world.getSpawnLimit(SpawnCategory.ANIMAL) <= 0) continue;
            Set<Long> visited = new HashSet<>();
            List<Player> players = new ArrayList<>(world.getPlayers());
            Collections.shuffle(players);
            for (Player player : players) {
                if (!spawningPlayer(player)) continue;
                List<Long> chunks = new ArrayList<>();
                int cx = player.getLocation().getBlockX() >> 4;
                int cz = player.getLocation().getBlockZ() >> 4;
                for (int dx = -SPAWN_CHUNK_RADIUS; dx <= SPAWN_CHUNK_RADIUS; dx++)
                    for (int dz = -SPAWN_CHUNK_RADIUS; dz <= SPAWN_CHUNK_RADIUS; dz++) {
                        int x = cx + dx, z = cz + dz;
                        long key = ((long) x << 32) | (z & 0xffffffffL);
                        if (world.isChunkLoaded(x, z) && visited.add(key)) chunks.add(key);
                    }
                if (chunks.isEmpty()) continue;
                tryArrival(world, chunks, GRASS_PREY.get(random(0, GRASS_PREY.size())));
                List<EntityType> hunters = new ArrayList<>(PREDATOR_TYPES);
                Collections.shuffle(hunters);
                for (EntityType type : hunters) tryArrival(world, chunks, type);
            }
        }
    }

    private void tryArrival(World world, List<Long> candidates, EntityType type) {
        Collections.shuffle(candidates);
        boolean hunter = predator(type);
        double chance = hunter ? predatorSpawnChance(type) : PREY_CHUNK_CHANCE;
        for (int i = 0; i < Math.min(SPAWN_CHUNKS_PER_PLAYER, candidates.size()); i++) {
            // Reject impossible rolls before any block or entity query.
            double roll = ThreadLocalRandom.current().nextDouble();
            if (roll >= chance * (hunter ? MAX_PREDATOR_MULTIPLIER : PREY_SPAWN_FACTOR)) continue;
            long packed = candidates.get(i);
            int x = ((int) (packed >> 32) << 4) + random(0, 16);
            int z = ((int) packed << 4) + random(0, 16);
            Location at = hunter ? predatorSpawnLocation(world, x, z, type)
                    : preySpawnLocation(world, x, z);
            if (at == null || !arrivalOpen(type, at) || spawnObserver(at) == null) continue;
            Population p = population(at, null);
            if (roll >= chance * p.multiplier(type)) continue;
            ecologySpawning = true;
            try {
                Entity entity = world.spawnEntity(at, type, CreatureSpawnEvent.SpawnReason.NATURAL);
                if (!(entity instanceof Mob animal) || !animal.isValid()) continue;
                if (animal instanceof Fox fox) {
                    Biome biome = at.getBlock().getBiome();
                    fox.setFoxType(biome == Biome.SNOWY_TAIGA || biome == Biome.GROVE
                            ? Fox.Type.SNOW : Fox.Type.RED);
                }
                track(animal);
                return;
            } finally {
                ecologySpawning = false;
            }
        }
    }

    private void read() {
        groups.clear();
        owners.clear();
        if (!Files.exists(file)) return;
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(file.toFile());
            clock = Math.max(0, yaml.getLong("clock"));
            ConfigurationSection saved = yaml.getConfigurationSection("groups");
            if (saved == null) return;
            for (String key : saved.getKeys(false)) {
                ConfigurationSection entry = saved.getConfigurationSection(key);
                if (entry == null) continue;
                Group group =
                        new Group(
                                UUID.fromString(key),
                                EntityType.valueOf(entry.getString("type", "PIG")));
                group.satedUntil = entry.getLong("sated-until", clock);
                group.breedUntil = entry.getLong("breed-until");
                group.noMergeUntil = entry.getLong("no-merge-until");
                ConfigurationSection members = entry.getConfigurationSection("members");
                if (members != null)
                    for (String member : members.getKeys(false))
                        group.members.put(UUID.fromString(member), members.getBoolean(member));
                groups.put(group.id, group);
                for (UUID member : group.members.keySet()) owners.put(member, group.id);
            }
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "Cannot read animals.yml; existing animal records were preserved.", ex);
        }
    }

    private void save() {
        try {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("clock", clock);
            for (Group group : groups.values()) {
                String key = "groups." + group.id;
                yaml.set(key + ".type", group.type.name());
                yaml.set(key + ".sated-until", group.satedUntil);
                yaml.set(key + ".breed-until", group.breedUntil);
                yaml.set(key + ".no-merge-until", group.noMergeUntil);
                for (Map.Entry<UUID, Boolean> member : group.members.entrySet())
                    yaml.set(key + ".members." + member.getKey(), member.getValue());
            }
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("animals.yml.tmp");
            Files.writeString(temp, yaml.saveToString());
            try {
                Files.move(
                        temp,
                        file,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException ex) {
            plugin.getLogger()
                    .log(Level.SEVERE, "Could not save animal hunger and herd records.", ex);
        }
    }

    private enum Mode {
        NONE,
        FOLLOW,
        RETURN,
        FLEE,
        HUNT,
        FIGHT
    }

    private final class State {
        final Mob mob;
        final Goal<Mob> goal;
        final long starvationLimit;
        Group group;
        Mode mode = Mode.NONE;
        UUID target, friend;
        Location destination;
        long nextThink,
                nextDrive,
                nextAttack,
                nextSearch,
                nextSocial,
                nextZigzag,
                nextBreedSearch,
                nextStarvationCheck;

        State(Mob mob, Group group) {
            this.mob = mob;
            // Stable per animal across chunk unloads. Sharing a meal does not give
            // every pack member identical tolerance for hunger.
            starvationLimit = STARVATION_TICKS
                    + Math.floorMod(mob.getUniqueId().hashCode(), STARVATION_SPREAD + 1);
            this.group = group;
            goal = new DriveGoal(this);
        }
    }

    private final class DriveGoal implements Goal<Mob> {
        final State state;

        DriveGoal(State state) {
            this.state = state;
        }

        public boolean shouldActivate() {
            return running && state.mode != Mode.NONE && !controlled(state.mob);
        }

        public boolean shouldStayActive() {
            return shouldActivate();
        }

        public void tick() {
            drive(state);
        }

        public void stop() {
            if (state.mob.isValid()) state.mob.getPathfinder().stopPathfinding();
        }

        public GoalKey<Mob> getKey() {
            return driveKey;
        }

        public EnumSet<GoalType> getTypes() {
            return EnumSet.of(GoalType.MOVE, GoalType.LOOK);
        }
    }

    private static final class Group {
        final UUID id;
        final EntityType type;
        final Map<UUID, Boolean> members = new LinkedHashMap<>();
        final Map<UUID, Long> threats = new HashMap<>();
        final ArrayDeque<Long> deaths = new ArrayDeque<>();
        UUID prey, timedPrey, avoidedPrey;
        Location reposition;
        long nextStarvation, repositionUntil, satedUntil, panicUntil, noMergeUntil, nextHuntSearch, breedUntil, lastHuntProgress;
        boolean retreating;

        Group(UUID id, EntityType type) {
            this.id = id;
            this.type = type;
        }
    }

    private record Hit(UUID hunter, UUID group, long at) {}
}
