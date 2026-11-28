package com.top_serveurs.hytale.plugins.mcp.features;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.hypixel.hytale.builtin.buildertools.tooloperations.ToolOperation;
import com.hypixel.hytale.function.predicate.TriIntObjPredicate;
import com.hypixel.hytale.protocol.packets.buildertools.BrushShape;
import com.top_serveurs.hytale.plugins.mcp.auth.McpAuthManager.AuthLevel;
import com.top_serveurs.hytale.plugins.mcp.config.McpConfig;
import com.top_serveurs.hytale.plugins.mcp.models.McpTool;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolCall;
import com.top_serveurs.hytale.plugins.mcp.models.McpToolResponse;
import com.top_serveurs.hytale.plugins.mcp.util.WorldAccess;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

public class GenerateShapeFeature implements McpFeature {
    private static final Gson GSON = new Gson();
    private static final List<String> SHAPE_NAMES = Arrays.stream(BrushShape.values()).map(Enum::name).toList();
    private final McpConfig config;

    public GenerateShapeFeature(McpConfig config) {
        this.config = config;
    }

    @Override
    public String getName() {
        return "generate_shape";
    }

    @Override
    public McpTool getToolDefinition() {
        return new McpTool(getName(),
            "Returns the block coordinates for any built-in Hytale Builder Tools brush shape. "
                + "Pass the blocks array to set_blocks_batch to place it.",
            "function");
    }

    @Override
    public String getInputSchema() {
        JsonObject shape = McpToolSchema.stringProperty("Shape name from Hytale's Builder Tools");
        shape.add("enum", GSON.toJsonTree(SHAPE_NAMES));
        JsonObject origin = McpToolSchema.objectProperty(Map.of(
            "x", McpToolSchema.integerProperty("Origin X coordinate"),
            "y", McpToolSchema.integerProperty("Origin Y coordinate"),
            "z", McpToolSchema.integerProperty("Origin Z coordinate")
        ), List.of("x", "y", "z"), "Block coordinates of the brush pivot");

        return McpToolSchema.schemaWithProperties(Map.of(
            "shape", shape,
            "origin", origin,
            "blockType", McpToolSchema.stringProperty("Block type identifier"),
            "width", dimensionProperty("In-game brush Width in blocks", 1),
            "height", dimensionProperty("In-game brush Height. Defaults to width", 1),
            "thickness", dimensionProperty("Wall thickness for hollow brushes. Defaults to 0 for solid", 0),
            "capped", McpToolSchema.booleanProperty("Enable end caps for shapes that support them. Defaults to false"),
            "capBottom", McpToolSchema.booleanProperty("Cylinder only. Fill the bottom layer of a hollow cylinder. Defaults to capped"),
            "capTop", McpToolSchema.booleanProperty("Cylinder only. Fill the top layer of a hollow cylinder. Defaults to capped")
        ), List.of("shape", "origin", "width", "blockType"));
    }

    @Override
    public McpToolResponse execute(McpToolCall call, AuthLevel authLevel) {
        try {
            Map<String, Object> args = call.getArguments();
            BrushShape shape = parseShape(args.get("shape"));
            if (!(args.get("origin") instanceof Map<?, ?> origin)) {
                return McpToolResponse.error("origin must contain integer x, y, and z coordinates");
            }
            if (!(args.get("blockType") instanceof String blockType) || blockType.isBlank()) {
                return McpToolResponse.error("blockType is required");
            }

            int x = readInteger(origin.get("x"), "origin.x", Integer.MIN_VALUE);
            int y = readInteger(origin.get("y"), "origin.y", Integer.MIN_VALUE);
            int z = readInteger(origin.get("z"), "origin.z", Integer.MIN_VALUE);
            int width = readInteger(args.get("width"), "width", 1);
            int height = readInteger(args.getOrDefault("height", width), "height", 1);
            if (shape == BrushShape.Diamond && width > 1 && height == 1) {
                return McpToolResponse.error("Diamond requires a height of at least 2 when width exceeds 1");
            }
            int thickness = readInteger(args.getOrDefault("thickness", 0), "thickness", 0);
            boolean capped = readBoolean(args, "capped", false);
            boolean independentCaps = args.containsKey("capBottom") || args.containsKey("capTop");
            if (independentCaps && shape != BrushShape.Cylinder) {
                return McpToolResponse.error("capBottom and capTop are available for Cylinder");
            }
            boolean capBottom = readBoolean(args, "capBottom", capped);
            boolean capTop = readBoolean(args, "capTop", capped);

            int maxBlocks = config.getFeatures().getMaxBlocksBatch();
            long horizontal = width / 2L;
            long vertical = height / 2L;
            if (shape == BrushShape.Torus) {
                // Hytale gives the torus at least a one-block inner radius and tube radius.
                vertical = Math.max(1, height / 4L);
                horizontal = Math.max(horizontal, vertical + 1);
            }
            long span = horizontal * 2 + 1;
            if ((double) span * span * (vertical * 2 + 1) > maxBlocks * 8L) {
                return McpToolResponse.error("Brush dimensions are too large for the " + maxBlocks + "-block batch limit");
            }
            if (!WorldAccess.fitsBlockRange(x, horizontal, horizontal)
                || !WorldAccess.fitsBlockRange(y, vertical, vertical)
                || !WorldAccess.fitsBlockRange(z, horizontal, horizontal)) {
                return McpToolResponse.error("Brush extends outside block coordinate bounds");
            }

            JsonArray blocks = new JsonArray();
            boolean[] exceedsLimit = {false};
            TriIntObjPredicate<Void> addBlock = (blockX, blockY, blockZ, ignored) -> {
                if (blocks.size() >= maxBlocks) {
                    exceedsLimit[0] = true;
                    return false;
                }
                JsonObject block = new JsonObject();
                block.addProperty("x", blockX);
                block.addProperty("y", blockY);
                block.addProperty("z", blockZ);
                block.addProperty("blockType", blockType);
                blocks.add(block);
                return true;
            };
            if (independentCaps && thickness > 0 && width > 1 && (capBottom || capTop)) {
                generateCylinderWithCaps(x, y, z, width, height, thickness, capBottom, capTop, addBlock);
            } else {
                ToolOperation.executeShapeOperation(x, y, z, addBlock, shape, width, height, thickness,
                    capped && !independentCaps);
            }
            if (exceedsLimit[0]) {
                return McpToolResponse.error("Generated shape exceeds the " + maxBlocks + "-block set_blocks_batch limit");
            }

            JsonObject result = new JsonObject();
            result.addProperty("shape", shape.name());
            result.addProperty("total", blocks.size());
            result.add("blocks", blocks);
            return McpToolResponse.success(GSON.toJson(result));
        } catch (IllegalArgumentException e) {
            return McpToolResponse.error(e.getMessage());
        }
    }

    private static void generateCylinderWithCaps(int x, int y, int z, int width, int height, int thickness,
                                                boolean capBottom, boolean capTop, TriIntObjPredicate<Void> addBlock) {
        int baseY = y - height / 2;
        int bottom = capBottom ? 1 : 0;
        int top = capTop && height > bottom ? 1 : 0;
        int bodyHeight = height - bottom - top;

        // The engine expects a pivot halfway up each cylinder segment.
        if (bottom > 0) {
            ToolOperation.executeShapeOperation(x, baseY, z, addBlock, BrushShape.Cylinder, width, 1, 0, false);
        }
        if (bodyHeight > 0) {
            int bodyPivot = baseY + bottom + bodyHeight / 2;
            ToolOperation.executeShapeOperation(x, bodyPivot, z, addBlock, BrushShape.Cylinder,
                width, bodyHeight, thickness, false);
        }
        if (top > 0) {
            ToolOperation.executeShapeOperation(x, baseY + height - 1, z, addBlock, BrushShape.Cylinder,
                width, 1, 0, false);
        }
    }

    @Override
    public boolean hasPermission(AuthLevel authLevel, McpConfig config) {
        return switch (authLevel) {
            case ADMIN -> config.getFeatures().getAdmins().canScanRegion();
            case PLAYER -> config.getFeatures().getPlayers().canScanRegion();
            case NONE -> false;
        };
    }

    private static BrushShape parseShape(Object value) {
        if (value instanceof String name) {
            for (BrushShape shape : BrushShape.values()) {
                if (shape.name().equalsIgnoreCase(name)) {
                    return shape;
                }
            }
        }
        throw new IllegalArgumentException("Choose a shape from " + String.join(", ", SHAPE_NAMES));
    }

    private static JsonObject dimensionProperty(String description, int minimum) {
        JsonObject property = McpToolSchema.integerProperty(description);
        property.addProperty("minimum", minimum);
        return property;
    }

    private static int readInteger(Object value, String name, int minimum) {
        if (value instanceof Number number) {
            double numeric = number.doubleValue();
            if (numeric >= minimum && numeric <= Integer.MAX_VALUE && numeric == Math.rint(numeric)) {
                return (int) numeric;
            }
        }
        throw new IllegalArgumentException(name + " must be an integer in [" + minimum + ", " + Integer.MAX_VALUE + "]");
    }

    private static boolean readBoolean(Map<String, Object> args, String name, boolean defaultValue) {
        if (args.getOrDefault(name, defaultValue) instanceof Boolean value) {
            return value;
        }
        throw new IllegalArgumentException(name + " must be a boolean");
    }
}
