package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.math.vector.Rotation3f;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.npc.INonPlayerCharacter;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.storage.GetChunkFlags;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager.AuthLevel;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;
import it.unimi.dsi.fastutil.Pair;
import org.joml.Vector3d;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Spawns a real NPC entity by role name, either at an explicit position or near a named player.
 * Backed by NPCPlugin.spawnNPC(Store, role, flock, position, rotation) - the same call the real
 * "/npc spawn" player command uses internally (that command is AbstractPlayerCommand and can't be
 * driven from the console sender execute_command already uses, so this calls the underlying API
 * directly instead of shelling out). Use list_npc_roles first to find a valid role name.
 */
public class SpawnNpcFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private static final double DEFAULT_OFFSET_FORWARD = 3.0;
    private final HytaleLogger logger;
    public SpawnNpcFeature(HytaleLogger logger) {
        this.logger = logger;
    }

    @Override
    public String getName() {
        return "spawn_npc";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
                "spawn_npc",
                "Spawns an NPC by role name (see list_npc_roles for valid values). Either give an "
                        + "explicit x/y/z, or give player to spawn a few blocks in front of that player "
                        + "(control the distance with offsetForward, default " + DEFAULT_OFFSET_FORWARD + ").",
                "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            java.util.Map.of(
                "world", McpToolSchema.stringProperty("World UUID"),
                "role", McpToolSchema.stringProperty("NPC role name to spawn (see list_npc_roles)"),
                "player", McpToolSchema.stringProperty("Player name or UUID to spawn near. Required if x/y/z are omitted."),
                "offsetForward", McpToolSchema.stringProperty(
                        "Distance in blocks to spawn in front of the player, along their facing yaw. Only used with player. Defaults to " + DEFAULT_OFFSET_FORWARD + "."),
                "x", McpToolSchema.stringProperty("Explicit X coordinate. Required together with y/z if player is omitted."),
                "y", McpToolSchema.stringProperty("Explicit Y coordinate."),
                "z", McpToolSchema.stringProperty("Explicit Z coordinate.")
            ),
            java.util.List.of("world", "role")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, AuthLevel authLevel) {
        String worldUuidStr = getArgumentAsString(call, "world");
        String role = getArgumentAsString(call, "role");
        String playerIdentifier = getArgumentAsString(call, "player");
        Double explicitX = getArgumentAsDouble(call, "x");
        Double explicitY = getArgumentAsDouble(call, "y");
        Double explicitZ = getArgumentAsDouble(call, "z");
        double offsetForward = getArgumentAsDoubleOrDefault(call, "offsetForward", DEFAULT_OFFSET_FORWARD);

        if (worldUuidStr == null) {
            return McpToolResponse.error("world UUID is required");
        }
        if (role == null || role.isEmpty()) {
            return McpToolResponse.error("role is required");
        }

        boolean hasExplicitPosition = explicitX != null && explicitY != null && explicitZ != null;
        if (!hasExplicitPosition && playerIdentifier == null) {
            return McpToolResponse.error("Either player, or all of x/y/z, must be provided");
        }

        UUID worldUuid;
        try {
            worldUuid = UUID.fromString(worldUuidStr);
        } catch (IllegalArgumentException e) {
            return McpToolResponse.error("Invalid world UUID");
        }

        World world = Universe.get().getWorld(worldUuid);
        if (world == null) {
            return McpToolResponse.error("World not found: " + worldUuidStr);
        }

        return CompletableFuture.supplyAsync(() -> {
            if (hasExplicitPosition) {
                return new Vector3d(explicitX, explicitY, explicitZ);
            }

            PlayerRef player = WorldAccess.findPlayer(world, playerIdentifier);
            if (player == null) {
                throw new IllegalArgumentException("Player not found in this world: " + playerIdentifier);
            }
            Transform transform = player.getTransform();
            Vector3d forward = Transform.getDirection(0, transform.getRotation().yaw());
            return new Vector3d(transform.getPosition()).fma(offsetForward, forward);
        }, world).thenCompose(position -> {
            if (!Double.isFinite(position.x()) || !Double.isFinite(position.y()) || !Double.isFinite(position.z())
                || position.x() < Integer.MIN_VALUE || position.x() > Integer.MAX_VALUE
                || position.y() < Integer.MIN_VALUE || position.y() > Integer.MAX_VALUE
                || position.z() < Integer.MIN_VALUE || position.z() > Integer.MAX_VALUE) {
                return CompletableFuture.completedFuture(McpToolResponse.error("Spawn position is outside block coordinate bounds"));
            }
            // The entity store requires a ticking section before it can accept a spawn.
            return world.getChunkStore().getChunkSectionReferenceAtBlockAsync((int) Math.floor(position.x()),
                    (int) Math.floor(position.y()), (int) Math.floor(position.z()), GetChunkFlags.SET_TICKING)
                .thenApplyAsync(section -> section != null && section.isValid()
                    ? spawn(world, role, position)
                    : McpToolResponse.error("Spawn position is in an unavailable section"), world);
        }).exceptionally(error -> {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            logger.atWarning().withCause(cause).log("Failed to spawn NPC");
            return McpToolResponse.error("Failed to spawn NPC: " + cause.getMessage());
        }).join();
    }

    private McpToolResponse spawn(World world, String role, Vector3d position) {
        Store<EntityStore> store = world.getEntityStore().getStore();
        Pair<Ref<EntityStore>, INonPlayerCharacter> result =
            NPCPlugin.get().spawnNPC(store, role, null, position, Rotation3f.ZERO);
        if (result == null) {
            return McpToolResponse.error("Failed to spawn NPC with role '" + role
                + "'. Check list_npc_roles and the spawn position.");
        }

        JsonObject posJson = new JsonObject();
        posJson.addProperty("x", position.x());
        posJson.addProperty("y", position.y());
        posJson.addProperty("z", position.z());

        JsonObject response = new JsonObject();
        response.addProperty("role", role);
        response.addProperty("npcTypeId", result.second().getNPCTypeId());
        response.add("position", posJson);
        logger.atInfo().log("[SPAWN_NPC] Spawned role '" + role + "' at " + position);
        return McpToolResponse.success(GSON.toJson(response));
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canSpawnNpc();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canSpawnNpc();
        }
        return false;
    }

    private String getArgumentAsString(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        return value != null ? value.toString() : null;
    }

    private Double getArgumentAsDouble(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        if (value == null) return null;
        try {
            return Double.parseDouble(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private double getArgumentAsDoubleOrDefault(McpToolCall call, String key, double defaultValue) {
        Double value = getArgumentAsDouble(call, key);
        return value != null ? value : defaultValue;
    }
}
