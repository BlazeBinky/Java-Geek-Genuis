package com.blazebinky.blazemap;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.core.BlockPos;

import com.mojang.brigadier.exceptions.CommandSyntaxException;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

public final class BlazeMap implements ModInitializer {
    public static final String MOD_ID = "blazemap";

    // One chunk is scanned per server tick. This keeps map generation from
    // hammering the world with hundreds of chunk loads at once.
    private static final int CHUNKS_PER_TICK = 1;
    private static final long AUTO_REFRESH_DELAY_TICKS = 6000L; // 5 minutes

    private static final Map<UUID, FillTask> TASKS = new HashMap<>();
    private static final Map<UUID, Long> NEXT_AUTO_REFRESH = new HashMap<>();
    private static long serverTicks = 0L;

    @Override
    public void onInitialize() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var mapFill = Commands.literal("mapfill")
                .executes(context -> startFromCommand(context.getSource()))
                .then(Commands.literal("refresh")
                    .executes(context -> startFromCommand(context.getSource())))
                .then(Commands.literal("status")
                    .executes(context -> showStatus(context.getSource())))
                .then(Commands.literal("cancel")
                    .executes(context -> cancelTask(context.getSource())));

            dispatcher.register(mapFill);
            dispatcher.register(Commands.literal("blazemap")
                .executes(context -> startFromCommand(context.getSource()))
                .then(Commands.literal("refresh")
                    .executes(context -> startFromCommand(context.getSource())))
                .then(Commands.literal("status")
                    .executes(context -> showStatus(context.getSource())))
                .then(Commands.literal("cancel")
                    .executes(context -> cancelTask(context.getSource()))));
        });

        ServerTickEvents.END_SERVER_TICK.register(BlazeMap::onServerTick);
    }

    private static int startFromCommand(net.minecraft.commands.CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        return startTask(player, true);
    }

    private static int startTask(ServerPlayer player, boolean manual) {
        ItemStack held = player.getMainHandItem();

        if (!(held.getItem() instanceof MapItem mapItem)) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: Hold a filled map in your main hand first."
            ));
            return 0;
        }

        ServerLevel level = (ServerLevel) player.level();
        MapItemSavedData data = MapItem.getSavedData(held, level);

        if (data == null) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: I couldn't find the saved data for this map."
            ));
            return 0;
        }

        if (data.locked) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: This map is locked with glass, so it will not be changed."
            ));
            return 0;
        }

        if (!data.dimension.equals(level.dimension())) {
            player.sendSystemMessage(Component.literal(
                "BlazeMap: This first build can only scan maps belonging to your current dimension."
            ));
            return 0;
        }

        int blocksPerPixel = 1 << data.scale;
        int mapWidthInBlocks = 128 * blocksPerPixel;
        int minBlockX = data.centerX - mapWidthInBlocks / 2;
        int minBlockZ = data.centerZ - mapWidthInBlocks / 2;
        // Vanilla MapItem.update scans a 256x256-block patch (and only one
        // of 16 vertical pixel-column phases) per call in normal dimensions.
        // Tile the map into those patches, with 16 calls per tile.
        int tilesPerSide = (mapWidthInBlocks + 255) / 256;

        FillTask task = new FillTask(
            player.getUUID(),
            level,
            mapItem,
            data,
            minBlockX,
            minBlockZ,
            tilesPerSide
        );

        TASKS.put(player.getUUID(), task);
        player.sendSystemMessage(Component.literal(
            "BlazeMap: Started scanning this map area. Use /mapfill status to check progress."
        ));
        return 1;
    }

    private static int showStatus(net.minecraft.commands.CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        FillTask task = TASKS.get(player.getUUID());

        if (task == null) {
            player.sendSystemMessage(Component.literal("BlazeMap: No map scan is currently running."));
            return 0;
        }

        int total = task.totalUpdates();
        int done = task.cursor;
        int percent = total == 0 ? 100 : (done * 100 / total);

        player.sendSystemMessage(Component.literal(
            "BlazeMap: " + done + " / " + total + " map slices refreshed (" + percent + "%)."
        ));
        return 1;
    }

    private static int cancelTask(net.minecraft.commands.CommandSourceStack source)
            throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        FillTask removed = TASKS.remove(player.getUUID());

        if (removed == null) {
            player.sendSystemMessage(Component.literal("BlazeMap: There is no scan to cancel."));
            return 0;
        }

        NEXT_AUTO_REFRESH.put(player.getUUID(), serverTicks + AUTO_REFRESH_DELAY_TICKS);
        player.sendSystemMessage(Component.literal("BlazeMap: Scan cancelled."));
        return 1;
    }

    private static void onServerTick(MinecraftServer server) {
        serverTicks++;

        // Automatically start a scan when an unlocked map is held in the main hand.
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            UUID id = player.getUUID();
            if (TASKS.containsKey(id) || serverTicks < NEXT_AUTO_REFRESH.getOrDefault(id, 0L)) {
                continue;
            }

            ItemStack held = player.getMainHandItem();
            if (!(held.getItem() instanceof MapItem)) {
                continue;
            }

            MapItemSavedData data = MapItem.getSavedData(held, (ServerLevel) player.level());
            if (data != null && !data.locked
                    && data.dimension.equals((ServerLevel) player.level().dimension())) {
                startTask(player, false);
            }
        }

        // Process a small, steady number of chunks globally per server tick.
        int budget = CHUNKS_PER_TICK;
        Iterator<Map.Entry<UUID, FillTask>> iterator = TASKS.entrySet().iterator();

        while (iterator.hasNext() && budget > 0) {
            Map.Entry<UUID, FillTask> entry = iterator.next();
            UUID playerId = entry.getKey();
            FillTask task = entry.getValue();
            ServerPlayer player = server.getPlayerList().getPlayer(playerId);

            if (player == null || player.level() != task.level) {
                iterator.remove();
                continue;
            }

            // If the player is now holding a glass-locked map, stop the old scan too.
            ItemStack currentlyHeld = player.getMainHandItem();
            if (currentlyHeld.getItem() instanceof MapItem) {
                MapItemSavedData currentlyHeldData = MapItem.getSavedData(currentlyHeld, task.level);
                if (currentlyHeldData != null && currentlyHeldData.locked) {
                    iterator.remove();
                    NEXT_AUTO_REFRESH.put(playerId, serverTicks + AUTO_REFRESH_DELAY_TICKS);
                    player.sendSystemMessage(Component.literal(
                        "BlazeMap: Detected a glass-locked map. Stopped scanning."
                    ));
                    continue;
                }
            }

            if (task.data.locked) {
                iterator.remove();
                continue;
            }

            if (task.isComplete()) {
                iterator.remove();
                NEXT_AUTO_REFRESH.put(playerId, serverTicks + AUTO_REFRESH_DELAY_TICKS);
                player.sendSystemMessage(Component.literal(
                    "BlazeMap: Map scan complete!"
                ));
                continue;
            }

            scanNextSlice(task, player);
            budget--;
        }
    }

    private static void scanNextSlice(FillTask task, ServerPlayer player) {
        int tileIndex = task.cursor / 16;
        int phase = task.cursor % 16;

        int tileX = tileIndex % task.tilesPerSide;
        int tileZ = tileIndex / task.tilesPerSide;

        // Each vanilla update covers a 256-block square in normal dimensions.
        // Position the player at the center of the current square.
        int sampleX = task.minBlockX + tileX * 256 + 128;
        int sampleZ = task.minBlockZ + tileZ * 256 + 128;

        task.level.getChunkAt(new BlockPos(sampleX, task.level.getMinY(), sampleZ));

        double oldX = player.getX();
        double oldY = player.getY();
        double oldZ = player.getZ();

        try {
            // Vanilla's renderer uses the entity's position to select a map patch.
            // The move is synchronous and immediately undone before the next tick.
            player.setPos(sampleX + 0.5, oldY, sampleZ + 0.5);
            task.mapItem.update(task.level, player, task.data);
        } finally {
            player.setPos(oldX, oldY, oldZ);
        }

        task.cursor++;
    }

    private static final class FillTask {
        private final UUID playerId;
        private final ServerLevel level;
        private final MapItem mapItem;
        private final MapItemSavedData data;
        private final int minBlockX;
        private final int minBlockZ;
        private final int tilesPerSide;
        private int cursor;

        private FillTask(
                UUID playerId,
                ServerLevel level,
                MapItem mapItem,
                MapItemSavedData data,
                int minBlockX,
                int minBlockZ,
                int tilesPerSide
        ) {
            this.playerId = playerId;
            this.level = level;
            this.mapItem = mapItem;
            this.data = data;
            this.minBlockX = minBlockX;
            this.minBlockZ = minBlockZ;
            this.tilesPerSide = tilesPerSide;
            this.cursor = 0;
        }

        private int totalUpdates() {
            return tilesPerSide * tilesPerSide * 16;
        }

        private boolean isComplete() {
            return cursor >= totalUpdates();
        }
    }
}
