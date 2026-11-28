package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.heightmap.HeightmapColumn;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager.AuthLevel;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess.SectionPosition;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Samples the engine heightmap, then reads the blocks and fluids around the surface.
 * Column and section loads complete before the corresponding reads run on the world thread.
 */
public class GetHeightmapFeature implements McpFeature {

    private static final Gson GSON = new Gson();
    private static final String FOLIAGE_ID_SUBSTRING = "_Leaves_";
    private static final int MAX_FOLIAGE_SKIP_DEPTH = 24;
    private static final int MAX_FLUID_SCAN_HEIGHT = 16;
    private final HytaleLogger logger;
    private final McpConfig config;

    public GetHeightmapFeature(HytaleLogger logger, McpConfig config) {
        this.logger = logger;
        this.config = config;
    }

    @Override
    public String getName() {
        return "get_heightmap";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(
                "get_heightmap",
                "Gets the ground surface height and top block type for every column in an X/Z area, plus the water surface height/type above it if any (fluids are tracked separately from block type, so they'd otherwise be invisible) - a compact terrain-shape query for roads/rivers/siting, much lighter than scan_region for the same area. Max "
                        + config.getFeatures().getMaxHeightmapSamples() + " sampled columns; use the stride parameter for a coarse scan over a large area.",
                "function"
        );
    }

    @Override
    public String getInputSchema() {
        return McpToolSchema.schemaWithProperties(
            java.util.Map.of(
                "x1", McpToolSchema.integerProperty("First corner X coordinate"),
                "z1", McpToolSchema.integerProperty("First corner Z coordinate"),
                "x2", McpToolSchema.integerProperty("Opposite corner X coordinate"),
                "z2", McpToolSchema.integerProperty("Opposite corner Z coordinate"),
                "stride", McpToolSchema.integerProperty("Sample every Nth block per axis (optional, default 1 - use a larger stride for a coarse scan over a large area)"),
                "world", McpToolSchema.stringProperty("World UUID"),
                "skipFoliage", McpToolSchema.booleanProperty("Walk down past overhanging tree canopy to report the actual ground surface instead of the literal topmost block (optional, default true)")
            ),
            java.util.List.of("x1", "z1", "x2", "z2", "world")
        );
    }

    @Override
    public McpToolResponse execute(McpToolCall call, AuthLevel authLevel) {

        int x1 = getArgumentAsInt(call, "x1");
        int z1 = getArgumentAsInt(call, "z1");
        int x2 = getArgumentAsInt(call, "x2");
        int z2 = getArgumentAsInt(call, "z2");
        Integer strideArg = getArgumentAsInteger(call, "stride");
        int stride = (strideArg == null || strideArg < 1) ? 1 : strideArg;
        String worldUuidStr = getArgumentAsString(call, "world");
        Boolean skipFoliageArg = getArgumentAsBoolean(call, "skipFoliage");
        boolean skipFoliage = skipFoliageArg == null || skipFoliageArg;

        if (x1 == Integer.MIN_VALUE || z1 == Integer.MIN_VALUE || x2 == Integer.MIN_VALUE || z2 == Integer.MIN_VALUE) {
            return McpToolResponse.error("x1, z1, x2 and z2 are required integers");
        }

        if (worldUuidStr == null) {
            return McpToolResponse.error("world UUID is required");
        }

        int minX = Math.min(x1, x2);
        int maxX = Math.max(x1, x2);
        int minZ = Math.min(z1, z2);
        int maxZ = Math.max(z1, z2);

        long samplesX = ((long) maxX - minX) / stride + 1;
        long samplesZ = ((long) maxZ - minZ) / stride + 1;
        int maxSamples = config.getFeatures().getMaxHeightmapSamples();
        if (WorldAccess.exceedsVolume(maxSamples, samplesX, 1, samplesZ)) {
            return McpToolResponse.error("Sample count exceeds maximum of " + maxSamples + " - shrink the area or increase stride");
        }
        long totalSamples = samplesX * samplesZ;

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

        List<Column> samples = new ArrayList<>();
        Set<Long> chunks = new HashSet<>();
        for (long x = minX; x <= maxX; x += stride) {
            for (long z = minZ; z <= maxZ; z += stride) {
                samples.add(new Column((int) x, (int) z));
                chunks.add(ChunkUtil.indexChunkFromBlock((int) x, (int) z));
            }
        }
        CompletableFuture.allOf(chunks.stream()
                .map(world.getChunkStore()::getChunkReferenceAsync)
                .toArray(CompletableFuture<?>[]::new))
            .thenComposeAsync(ignored -> loadSurfaceSections(world, samples, skipFoliage), world)
            .join();

        CompletableFuture<McpToolResponse> future = new CompletableFuture<>();
        world.execute(() -> {
            try {
                JsonArray columns = new JsonArray();
                int unloadedCount = 0;

                for (Column sample : samples) {
                    int x = sample.x();
                    int z = sample.z();
                    JsonObject column = new JsonObject();
                    column.addProperty("x", x);
                    column.addProperty("z", z);

                    int canopyTopY = WorldAccess.getSurfaceHeight(world, x, z);
                    if (canopyTopY == HeightmapColumn.NO_HEIGHT) {
                        column.addProperty("loaded", false);
                        unloadedCount++;
                        columns.add(column);
                        continue;
                    }

                    column.addProperty("loaded", true);

                    int groundY = canopyTopY;
                    BlockType canopyType = WorldAccess.getBlockType(world, x, groundY, z);
                    BlockType groundType = canopyType;
                    int skipped = 0;
                    if (skipFoliage) {
                        while (isFoliageCanopy(groundType) && skipped < MAX_FOLIAGE_SKIP_DEPTH) {
                            groundY--;
                            groundType = WorldAccess.getBlockType(world, x, groundY, z);
                            skipped++;
                        }
                    }

                    column.addProperty("surfaceY", groundY);
                    if (groundType != null && groundType != BlockType.EMPTY) {
                        column.addProperty("blockType", groundType.getId());
                    } else {
                        column.add("blockType", null);
                    }

                    if (skipped > 0) {
                        column.addProperty("canopyTopY", canopyTopY);
                        column.addProperty("canopyBlockType", canopyType != null ? canopyType.getId() : null);
                    }

                    Integer waterSurfaceY = null;
                    String fluidType = null;
                    for (int fy = groundY + 1; fy <= groundY + MAX_FLUID_SCAN_HEIGHT; fy++) {
                        WorldAccess.FluidInfo fluid = WorldAccess.getFluid(world, x, fy, z);
                        if (fluid != null && fluid.fluidNumericId() != 0) {
                            waterSurfaceY = fy;
                            fluidType = fluid.fluidId();
                        }
                    }
                    if (waterSurfaceY != null) {
                        column.addProperty("waterSurfaceY", waterSurfaceY);
                        column.addProperty("fluidType", fluidType);
                    }

                    columns.add(column);
                }

                JsonObject response = new JsonObject();
                response.addProperty("totalSamples", totalSamples);
                response.addProperty("unloadedCount", unloadedCount);
                response.add("columns", columns);

                logger.atInfo().log("[GET_HEIGHTMAP] Sampled " + totalSamples + " columns (" + unloadedCount + " unloaded)");

                future.complete(McpToolResponse.success(GSON.toJson(response)));

            } catch (Throwable t) {
                logger.atSevere().withCause(t).log("[GET_HEIGHTMAP] Exception");
                future.complete(McpToolResponse.error(t.toString()));
            }
        });

        return future.join();
    }

    private static CompletableFuture<Void> loadSurfaceSections(World world, List<Column> columns, boolean skipFoliage) {
        Set<SectionPosition> sections = new HashSet<>();
        for (Column column : columns) {
            int height = WorldAccess.getSurfaceHeight(world, column.x(), column.z());
            if (height == HeightmapColumn.NO_HEIGHT) {
                continue;
            }
            int bottomY = height - (skipFoliage ? MAX_FOLIAGE_SKIP_DEPTH : 0);
            int topY = height + MAX_FLUID_SCAN_HEIGHT;
            SectionPosition bottom = SectionPosition.atBlock(column.x(), bottomY, column.z());
            SectionPosition top = SectionPosition.atBlock(column.x(), topY, column.z());
            for (int y = bottom.y(); y <= top.y(); y++) {
                sections.add(new SectionPosition(bottom.x(), y, bottom.z()));
            }
        }
        return WorldAccess.loadSections(world, sections);
    }

    private record Column(int x, int z) {
    }

    @Override
    public boolean hasPermission(McpAuthManager.AuthLevel authLevel, McpConfig config) {
        if (authLevel == McpAuthManager.AuthLevel.ADMIN) {
            return config.getFeatures().getAdmins().canGetHeightmap();
        }
        if (authLevel == McpAuthManager.AuthLevel.PLAYER) {
            return config.getFeatures().getPlayers().canGetHeightmap();
        }
        return false;
    }

    private int getArgumentAsInt(McpToolCall call, String key) {
        try {
            Object value = call.getArguments().get(key);
            if (value == null) return Integer.MIN_VALUE;
            if (value instanceof Number) return ((Number) value).intValue();
            return Integer.parseInt(value.toString());
        } catch (Exception e) {
            return Integer.MIN_VALUE;
        }
    }

    private boolean isFoliageCanopy(BlockType type) {
        if (type == null || type == BlockType.EMPTY) {
            return false;
        }
        String id = type.getId();
        return id != null && id.contains(FOLIAGE_ID_SUBSTRING);
    }

    private Boolean getArgumentAsBoolean(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        if (value == null) return null;
        if (value instanceof Boolean) return (Boolean) value;
        return Boolean.parseBoolean(value.toString());
    }

    private Integer getArgumentAsInteger(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        if (value == null) return null;
        if (value instanceof Number) return ((Number) value).intValue();
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String getArgumentAsString(McpToolCall call, String key) {
        Object value = call.getArguments().get(key);
        return value != null ? value.toString() : null;
    }
}
