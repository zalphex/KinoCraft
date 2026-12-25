package ru.kinocraft;

import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;

/** Server-only transient selection. Changing hands or using the final cable does not tag the stack. */
public final class CableItem extends Item {
    private record Selection(ResourceKey<Level> dimension, BlockPos computer) {}
    private final WeakHashMap<Player, Selection> selected = new WeakHashMap<>();

    public CableItem(Item.Properties properties) { super(properties); }

    @Override public InteractionResult useOn(UseOnContext ctx) {
        Player player = ctx.getPlayer();
        if (player == null || !Hardware.isDevice(ctx.getClickedBlockState())) return InteractionResult.PASS;
        if (!(ctx.getLevel() instanceof ServerLevel world)) return InteractionResult.SUCCESS;
        BlockPos at = ctx.getClickedPos().immutable();
        if (player.isSpectator() || !world.mayInteract(player, at)) return InteractionResult.FAIL;
        if (Hardware.isComputer(ctx.getClickedBlockState())) {
            selected.put(player, new Selection(world.dimension(), at));
            player.sendOverlayMessage(Component.translatable("kinocraft.wire.select", at.toShortString()));
            return InteractionResult.SUCCESS;
        }
        if (ctx.isSecondaryUseActive()) {
            return message(player, Wiring.disconnect(world, at, player) ? "disconnected" : "not_connected");
        }
        var link = selected.get(player);
        if (link == null) return message(player, "choose");
        BlockPos pc = link.computer();
        if (link.dimension() != world.dimension() || !Hardware.isComputer(Hardware.loadedState(world, pc))
                || !world.mayInteract(player, pc)) {
            selected.remove(player);
            return message(player, "missing");
        }
        if (!Wiring.inRange(pc, at)) return message(player, "range");
        if (ctx.getItemInHand().isEmpty() || !Wiring.connect(world, pc, at, !player.isCreative()))
            return message(player, "occupied");
        if (!player.isCreative()) ctx.getItemInHand().shrink(1);
        return message(player, "connected");
    }

    private static InteractionResult message(Player player, String key) {
        player.sendOverlayMessage(Component.translatable("kinocraft.wire." + key));
        return InteractionResult.SUCCESS;
    }
}
