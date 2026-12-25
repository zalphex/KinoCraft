package ru.kinocraft;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Prediction;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;

/** Persistent, non-ticking endpoints. A link exists only when the two saved IDs match. */
public final class Wiring {
    private static final DeferredRegister<BlockEntityType<?>> TYPES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, "kinocraft");
    private static final java.util.function.Supplier<BlockEntityType<Socket>> SOCKET =
            TYPES.register("socket", () -> new BlockEntityType<>(Socket::new, true, Hardware.COMPUTER.get(),
                    Hardware.KEYBOARD.get(), Hardware.MOUSE.get(), Hardware.SPEAKER.get(), Hardware.LCD.get()));

    private Wiring() {}
    public static void register(IEventBus modBus) { TYPES.register(modBus); }

    static boolean inRange(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) <= Hardware.RANGE &&
               Math.abs(a.getY() - b.getY()) <= Hardware.RANGE &&
               Math.abs(a.getZ() - b.getZ()) <= Hardware.RANGE;
    }

    private static Socket socket(Level world, BlockPos pos, boolean create) {
        var chunk = world.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null || !Hardware.isDevice(chunk.getBlockState(pos))) return null;
        // 0.1.0 worlds have no block entities. Upgrade only the selected ends when wiring.
        var mode = create ? LevelChunk.EntityCreationType.IMMEDIATE : LevelChunk.EntityCreationType.CHECK;
        return chunk.getBlockEntity(pos, mode) instanceof Socket endpoint ? endpoint : null;
    }

    public static BlockPos computer(Level world, BlockPos device) {
        Socket end = socket(world, device, false);
        if (end == null || end.isPc() || end.ports.isEmpty()) return null;
        var wire = end.ports.firstEntry();
        Socket pc = socket(world, wire.getKey(), false);
        return pc != null && pc.isPc() && wire.getValue().equals(pc.ports.get(device)) ? wire.getKey() : null;
    }

    public static List<BlockPos> links(Level world, BlockPos pc) {
        Socket hub = socket(world, pc, false);
        if (hub == null || !hub.isPc() || hub.ports.isEmpty()) return List.of();
        var result = new ArrayList<BlockPos>(hub.ports.size());
        for (var wire : hub.ports.entrySet()) {
            Socket end = socket(world, wire.getKey(), false);
            if (end != null && !end.isPc() && wire.getValue().equals(end.ports.get(pc)))
                result.add(wire.getKey());
        }
        return result;
    }

    /** A cable can be removed from any tile of a connected wall. Prefer the tile under the cursor. */
    private static Socket wiredEnd(ServerLevel world, BlockPos device, List<BlockPos> wall) {
        Socket end = socket(world, device, false);
        if (end != null && !end.isPc() && !end.ports.isEmpty()) return end;
        for (var panel : wall) {
            end = socket(world, panel, false);
            if (end != null && !end.ports.isEmpty()) return end;
        }
        return null;
    }

    /** A programmatic or creative connection never generates a cable item when removed. */
    public static boolean connect(ServerLevel world, BlockPos pc, BlockPos device) {
        return connect(world, pc, device, false);
    }

    static boolean connect(ServerLevel world, BlockPos pc, BlockPos device, boolean paid) {
        if (!inRange(pc, device) || !Hardware.isComputer(Hardware.loadedState(world, pc))) return false;
        BlockState state = Hardware.loadedState(world, device);
        if (!Hardware.isDevice(state) || Hardware.isComputer(state)) return false;
        List<BlockPos> wall = Hardware.findPanels(world, device);
        if (Hardware.isPanel(state) && wall.isEmpty()) return false;
        if (wiredEnd(world, device, wall) != null) return false;
        Socket hub = socket(world, pc, true);
        Socket end = socket(world, device, true);
        if (hub == null || end == null) return false;
        long id = world.getRandom().nextLong();
        hub.ports.put(device.immutable(), id);
        end.ports.put(pc.immutable(), id);
        end.paid = paid;
        hub.sync(world);
        end.sync(world);
        return true;
    }

    public static boolean disconnect(ServerLevel world, BlockPos device) {
        return disconnect(world, device, null);
    }

    static boolean disconnect(ServerLevel world, BlockPos device, Player player) {
        Socket end = wiredEnd(world, device, Hardware.findPanels(world, device));
        if (end == null) return false;
        end.release(world, player);
        end.sync(world);
        return true;
    }

    static final class Socket extends BlockEntity {
        private final LinkedHashMap<BlockPos, Long> ports = new LinkedHashMap<>();
        // Only the peripheral owns the item. Removing either end consumes this flag once.
        private boolean paid;

        Socket(BlockPos pos, BlockState state) {
            super(SOCKET.get(), pos, state);
        }

        boolean isPc() { return Hardware.isComputer(getBlockState()); }

        void sync(ServerLevel world) {
            setChanged();
            world.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_CLIENTS);
        }

        private void refund(ServerLevel world, BlockPos at, Player player) {
            if (!paid) return;
            paid = false;
            ItemStack cable = new ItemStack(Parts.CABLE.get());
            if (player == null) Block.popResource(world, at, cable);
            else player.getInventory().placeItemBackInInventory(cable, Prediction.SERVER_ONLY);
        }

        private void release(ServerLevel world, Player player) {
            for (var wire : ports.entrySet()) {
                Socket peer = socket(world, wire.getKey(), false);
                // Never load a remote chunk. Its unpaired end is inert and still recoverable.
                if (peer == null || !peer.ports.remove(worldPosition, wire.getValue())) continue;
                peer.refund(world, worldPosition, player);
                peer.sync(world);
            }
            ports.clear();
            refund(world, worldPosition, player);
        }

        @Override public void preRemoveSideEffects(BlockPos pos, BlockState state) {
            if (level instanceof ServerLevel server) release(server, null);
            super.preRemoveSideEffects(pos, state);
        }

        @Override protected void saveAdditional(ValueOutput out) {
            super.saveAdditional(out);
            // A nonempty tag also clears obsolete client data on the final disconnect.
            out.putLong("Origin", worldPosition.asLong());
            if (paid) out.putBoolean("Paid", true);
            if (ports.isEmpty()) return;
            var wires = out.childrenList("Wires");
            for (var wire : ports.entrySet()) {
                var child = wires.addChild();
                child.putLong("Peer", wire.getKey().asLong());
                child.putLong("Id", wire.getValue());
            }
        }

        @Override protected void loadAdditional(ValueInput in) {
            super.loadAdditional(in);
            ports.clear();
            paid = false;
            if (in.getLongOr("Origin", Long.MIN_VALUE) != worldPosition.asLong()) return;
            for (var wire : in.childrenListOrEmpty("Wires")) {
                BlockPos peer = BlockPos.of(wire.getLongOr("Peer", worldPosition.asLong()));
                if (!peer.equals(worldPosition) && inRange(peer, worldPosition) && wire.getLong("Id").isPresent()) {
                    ports.put(peer, wire.getLongOr("Id", 0));
                    if (!isPc()) break;
                }
            }
            paid = !isPc() && !ports.isEmpty() && in.getBooleanOr("Paid", false);
        }

        @Override public CompoundTag getUpdateTag(HolderGetter.Provider registries) {
            return saveWithoutMetadata(registries);
        }

        @Override public ClientboundBlockEntityDataPacket getUpdatePacket() {
            return ClientboundBlockEntityDataPacket.create(this);
        }
    }
}
