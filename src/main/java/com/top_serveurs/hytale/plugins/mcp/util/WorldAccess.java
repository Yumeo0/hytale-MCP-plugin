package com.top_serveurs.hytale.plugins.mcp.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.Rotation;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.RotationTuple;
import com.hypixel.hytale.server.core.asset.type.fluid.Fluid;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.chunk.BlockOperations;
import com.hypixel.hytale.server.core.universe.world.chunk.heightmap.HeightmapColumn;
import com.hypixel.hytale.server.core.universe.world.chunk.section.BlockSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.FluidSection;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;

import javax.annotation.Nullable;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Reads and edits block, fluid and heightmap components on the world thread.
 * The asynchronous load methods can be called before scheduling that work.
 */
public final class WorldAccess {

    private WorldAccess() {
    }

    @Nullable
    public static World firstWorld() {
        Map<String, World> worlds = Universe.get().getWorlds();
        return worlds.isEmpty() ? null : worlds.values().iterator().next();
    }

    @Nullable
    public static PlayerRef findPlayer(World world, String identifier) {
        for (PlayerRef player : world.getPlayerRefs()) {
            if ((player.getUsername().equalsIgnoreCase(identifier) || player.getUuid().toString().equalsIgnoreCase(identifier))
                && player.getReference() != null && player.getReference().isValid()) {
                return player;
            }
        }
        return null;
    }

    /**
     * Resolves a world by UUID string or by world name (case-insensitive). Returns the first
     * loaded world when the identifier is empty.
     */
    @Nullable
    public static World resolveWorld(@Nullable String worldIdentifier) {
        if (worldIdentifier == null || worldIdentifier.isEmpty()) {
            return firstWorld();
        }
        try {
            World world = Universe.get().getWorld(worldIdentifier);
            if (world != null) {
                return world;
            }
        } catch (Throwable ignored) {
            // Not a known name; try other forms below.
        }
        try {
            World world = Universe.get().getWorld(UUID.fromString(worldIdentifier));
            if (world != null) {
                return world;
            }
        } catch (Throwable ignored) {
            // Not a UUID.
        }
        for (World world : Universe.get().getWorlds().values()) {
            if (worldIdentifier.equalsIgnoreCase(world.getName())) {
                return world;
            }
        }
        return null;
    }

    public record BlockInfo(String blockId, int blockNumericId, int rotationIndex) {
    }

    public record FluidInfo(String fluidId, int fluidNumericId, int level) {
    }

    public record SectionPosition(int x, int y, int z) {
        public static SectionPosition atBlock(int x, int y, int z) {
            return new SectionPosition(ChunkUtil.chunkCoordinate(x), ChunkUtil.chunkCoordinate(y), ChunkUtil.chunkCoordinate(z));
        }
    }

    public static CompletableFuture<Void> loadSections(World world, Set<SectionPosition> sections) {
        ChunkStore chunks = world.getChunkStore();
        return CompletableFuture.allOf(sections.stream()
            .map(section -> chunks.getChunkSectionReferenceAsync(section.x(), section.y(), section.z()))
            .toArray(CompletableFuture<?>[]::new));
    }

    public static CompletableFuture<Void> loadRegion(World world, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Set<SectionPosition> sections = new HashSet<>();
        SectionPosition first = SectionPosition.atBlock(minX, minY, minZ);
        SectionPosition last = SectionPosition.atBlock(maxX, maxY, maxZ);
        for (int x = first.x(); x <= last.x(); x++) {
            for (int z = first.z(); z <= last.z(); z++) {
                for (int y = first.y(); y <= last.y(); y++) {
                    sections.add(new SectionPosition(x, y, z));
                }
            }
        }
        return loadSections(world, sections);
    }

    public static CompletableFuture<Void> loadBlockPositions(World world, JsonArray blocks, boolean includeSupport) {
        Set<SectionPosition> sections = new HashSet<>();
        for (JsonElement element : blocks) {
            JsonObject block = element.getAsJsonObject();
            int x = block.get("x").getAsInt();
            int y = block.get("y").getAsInt();
            int z = block.get("z").getAsInt();
            sections.add(SectionPosition.atBlock(x, y, z));
            if (includeSupport && y > Integer.MIN_VALUE) {
                sections.add(SectionPosition.atBlock(x, y - 1, z));
            }
        }
        return loadSections(world, sections);
    }

    public static boolean exceedsVolume(int limit, long width, long height, long depth) {
        return width > limit || height > limit / width || depth > limit / (width * height);
    }

    public static boolean fitsBlockRange(int center, long below, long above) {
        return center - below >= Integer.MIN_VALUE && center + above < Integer.MAX_VALUE;
    }

    public static int getSurfaceHeight(World world, int x, int z) {
        HeightmapColumn heightmap = world.getChunkStore().getChunkComponent(
            ChunkUtil.indexChunkFromBlock(x, z), HeightmapColumn.getComponentType());
        return heightmap == null ? HeightmapColumn.NO_HEIGHT
            : heightmap.getHeight(x & ChunkUtil.SIZE_MASK, z & ChunkUtil.SIZE_MASK);
    }

    @Nullable
    private static Ref<ChunkStore> sectionRef(World world, int x, int y, int z) {
        ChunkStore chunkStore = world.getChunkStore();
        Ref<ChunkStore> sectionRef = chunkStore.getChunkSectionReferenceAtBlock(x, y, z);
        if (sectionRef != null && sectionRef.isValid()) {
            return sectionRef;
        }
        // Not loaded: kick off an async load for the next attempt. Never block here - callers run
        // on the world thread and the chunk loader itself needs that thread to make progress.
        chunkStore.getChunkSectionReferenceAtBlockAsync(x, y, z, 0);
        return null;
    }

    /**
     * Completes once the chunk containing (x, y, z) is loaded, starting a load if necessary.
     * Callers must not block the world thread waiting on this future.
     */
    public static CompletableFuture<Boolean> ensureLoaded(World world, int x, int y, int z) {
        ChunkStore chunkStore = world.getChunkStore();
        Ref<ChunkStore> sectionRef = chunkStore.getChunkSectionReferenceAtBlock(x, y, z);
        if (sectionRef != null && sectionRef.isValid()) {
            return CompletableFuture.completedFuture(true);
        }
        return chunkStore.getChunkSectionReferenceAtBlockAsync(x, y, z, 0)
            .thenApply(ref -> ref != null && ref.isValid())
            .exceptionally(throwable -> false);
    }

    @Nullable
    public static BlockSection blockSection(World world, int x, int y, int z) {
        Ref<ChunkStore> sectionRef = sectionRef(world, x, y, z);
        if (sectionRef == null || !sectionRef.isValid()) {
            return null;
        }
        Store<ChunkStore> store = world.getChunkStore().getStore();
        return store.getComponent(sectionRef, BlockSection.getComponentType());
    }

    @Nullable
    public static FluidSection fluidSection(World world, int x, int y, int z) {
        Ref<ChunkStore> sectionRef = sectionRef(world, x, y, z);
        if (sectionRef == null || !sectionRef.isValid()) {
            return null;
        }
        Store<ChunkStore> store = world.getChunkStore().getStore();
        return store.getComponent(sectionRef, FluidSection.getComponentType());
    }

    @Nullable
    public static BlockInfo getBlock(World world, int x, int y, int z) {
        BlockSection section = blockSection(world, x, y, z);
        if (section == null) {
            return null;
        }
        int id = section.get(x, y, z);
        BlockType type = BlockType.getAssetMap().getAsset(id);
        return new BlockInfo(type == null ? "?" : type.getId(), id, section.getRotationIndex(x, y, z));
    }

    @Nullable
    public static BlockType getBlockType(World world, int x, int y, int z) {
        BlockSection section = blockSection(world, x, y, z);
        return section == null ? null : BlockType.getAssetMap().getAsset(section.get(x, y, z));
    }

    @Nullable
    public static FluidInfo getFluid(World world, int x, int y, int z) {
        FluidSection section = fluidSection(world, x, y, z);
        if (section == null) {
            return null;
        }
        int id = section.getFluidId(x, y, z);
        Fluid fluid = id == 0 ? null : Fluid.getAssetMap().getAsset(id);
        return new FluidInfo(fluid == null ? "EMPTY" : fluid.getId(), id, section.getFluidLevel(x, y, z));
    }

    public static boolean setBlock(World world, int x, int y, int z, BlockType blockType) {
        return setBlock(world, x, y, z, blockType, Rotation.None);
    }

    public static boolean setBlock(World world, int x, int y, int z, BlockType blockType, Rotation yaw) {
        if (blockType == null || blockType.getId() == null) {
            return false;
        }
        int id = BlockType.getAssetMap().getIndex(blockType.getId());
        if (id < 0) {
            return false;
        }
        Ref<ChunkStore> sectionRef = sectionRef(world, x, y, z);
        if (sectionRef == null || !sectionRef.isValid()) {
            return false;
        }
        int rotation = RotationTuple.index(yaw, Rotation.None, Rotation.None);
        // The engine can return false when the requested block and rotation are already present.
        if (BlockOperations.setBlock(world.getChunkStore(), sectionRef, x, y, z, id, blockType, rotation, 0, 0)) {
            return true;
        }
        BlockInfo current = getBlock(world, x, y, z);
        return current != null && current.blockNumericId() == id && current.rotationIndex() == rotation;
    }

    public static boolean breakBlock(World world, int x, int y, int z) {
        ChunkStore chunks = world.getChunkStore();
        Ref<ChunkStore> section = sectionRef(world, x, y, z);
        return section != null && BlockOperations.setBlock(chunks, section, x, y, z,
            0, BlockType.EMPTY, RotationTuple.NONE_INDEX, 0, 0);
    }

    /**
     * Writes a fluid cell. Hytale stores fluid as (fluidId, level) where level 8 is a full cell,
     * 1..7 are thinner flowing cells and 0 is used as the source level by some code paths.
     * Marking the cell as ticking lets the fluid ticker spread it.
     */
    public static boolean setFluid(World world, int x, int y, int z, String fluidName, int level, boolean ticking) {
        FluidSection fluidSection = fluidSection(world, x, y, z);
        if (fluidSection == null) {
            return false;
        }

        int id = 0;
        byte storedLevel = 0;
        if (fluidName != null && !fluidName.isEmpty() && !"EMPTY".equalsIgnoreCase(fluidName)) {
            Fluid fluid = Fluid.getAssetMap().getAsset(fluidName);
            if (fluid == null) {
                return false;
            }
            id = Fluid.getAssetMap().getIndex(fluidName);
            storedLevel = (byte) level;
        }

        boolean changed = fluidSection.setFluid(x, y, z, id, storedLevel);
        if (ticking) {
            BlockSection blockSection = blockSection(world, x, y, z);
            if (blockSection != null) {
                blockSection.setTicking(x, y, z, true);
            }
        }
        return changed;
    }
}
