package ru.kinocraft;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

/** Common registration and read-only hardware discovery. No device tickers. */
public final class Hardware {
    public static final int RANGE = 32;
    public static final int MAX_PANELS = 4096;
    private static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks("kinocraft");
    private static final DeferredRegister.Items ITEMS = DeferredRegister.createItems("kinocraft");
    private static final DeferredRegister<CreativeModeTab> TABS =
        DeferredRegister.create(Registries.CREATIVE_MODE_TAB, "kinocraft");

    public static final DeferredBlock<Block> COMPUTER = device("computer", Block.box(3, 0, 1, 13, 16, 15));
    public static final DeferredBlock<Block> LCD = device("lcd", Block.box(0, 0, 14, 16, 16, 16));
    public static final DeferredBlock<Block> KEYBOARD = device("keyboard", Block.box(0, 0, 4, 16, 2, 12));
    public static final DeferredBlock<Block> MOUSE = device("mouse", Block.box(5, 0, 4, 11, 3, 12));
    public static final DeferredBlock<Block> SPEAKER = device("speaker", Block.box(3, 0, 3, 13, 15, 13));

    private Hardware() {}

    private static DeferredBlock<Block> device(String id, VoxelShape northShape) {
        DeferredBlock<Block> block = BLOCKS.registerBlock(id, props ->
            new Device(props.strength(1.0f).sound(BlockSoundSets.METAL).noOcclusion(), northShape));
        ITEMS.registerSimpleBlockItem(id, block);
        return block;
    }

    public static void register(IEventBus bus) {
        TABS.register("hardware", () -> CreativeModeTab.builder()
            .title(Component.translatable("itemGroup.kinocraft"))
            .icon(() -> new ItemStack(COMPUTER.get()))
            .displayItems((params, out) -> {
                ITEMS.getEntries().forEach(item -> out.accept(item.get()));
                Parts.addToTab(out);
            })
            .build());
        BLOCKS.register(bus);
        ITEMS.register(bus);
        TABS.register(bus);
    }

    public static boolean isComputer(BlockState s) { return s != null && s.getBlock() == COMPUTER.get(); }
    public static boolean isPanel(BlockState s) { return s != null && s.getBlock() == LCD.get(); }
    public static boolean isKeyboard(BlockState s) { return s != null && s.getBlock() == KEYBOARD.get(); }
    public static boolean isMouse(BlockState s) { return s != null && s.getBlock() == MOUSE.get(); }
    public static boolean isSpeaker(BlockState s) { return s != null && s.getBlock() == SPEAKER.get(); }
    public static boolean isDevice(BlockState s) { return s != null && s.getBlock() instanceof Device; }

    public static Direction facing(BlockState s) {
        return s.getValue(HorizontalDirectionalBlock.FACING);
    }

    private static final class Device extends HorizontalDirectionalBlock implements EntityBlock {
        private final Map<Direction, VoxelShape> shapes;

        Device(Properties props, VoxelShape northShape) {
            super(props);
            shapes = Shapes.rotateHorizontal(northShape);
            registerDefaultState(stateDefinition.any().setValue(FACING, Direction.NORTH));
        }

        @Override protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
            builder.add(FACING);
        }

        @Override public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
            return new Wiring.Socket(pos, state);
        }

        @Override public BlockState getStateForPlacement(BlockPlaceContext ctx) {
            Direction direction = ctx.getHorizontalDirection().getOpposite();
            if (this == LCD.get()) {
                Direction face = ctx.getClickedFace();
                BlockState backing = loadedState(ctx.getLevel(), ctx.getClickedPos().relative(face.getOpposite()));
                // Extending a panel sideways or vertically keeps its plane, even from a steep angle.
                if (isPanel(backing) && facing(backing).getAxis() != face.getAxis()) direction = facing(backing);
                else if (face.getAxis().isHorizontal()) direction = face;
            }
            return defaultBlockState().setValue(FACING, direction);
        }

        @Override protected VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext ctx) {
            return shapes.get(facing(state));
        }

        @Override protected InteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                                        Player player, InteractionHand hand, BlockHitResult hit) {
            if (stack.getItem() instanceof CableItem) return InteractionResult.PASS;
            return super.useItemOn(stack, state, level, pos, player, hand, hit);
        }

        @Override protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos,
                                                              Player player, BlockHitResult hit) {
            if (player.isSecondaryUseActive()) return InteractionResult.PASS;
            if (level.isClientSide()) KinoCraft.interact(pos.immutable());
            return InteractionResult.SUCCESS;
        }
    }

    /** Never request an absent chunk, including while traversing across chunk boundaries. */
    public static BlockState loadedState(Level level, BlockPos pos) {
        LevelChunk chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    /** Flood fill in the panel's own plane. Holes, corners and outlines are preserved. */
    public static List<BlockPos> findPanels(Level level, BlockPos panel) {
        BlockState first = loadedState(level, panel);
        if (!isPanel(first)) return List.of();
        Direction normal = facing(first);
        Direction[] steps = {Direction.UP, Direction.DOWN, normal.getClockWise(), normal.getCounterClockWise()};
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayList<BlockPos>();
        queue.add(panel.immutable());
        seen.add(panel.immutable());
        for (int i = 0; i < queue.size(); i++) {
            for (Direction direction : steps) {
                BlockPos next = queue.get(i).relative(direction);
                if (!seen.add(next)) continue;
                BlockState state = loadedState(level, next);
                if (!isPanel(state) || facing(state) != normal) continue;
                if (queue.size() == MAX_PANELS) return List.of();
                queue.add(next);
            }
        }
        return queue;
    }

    /** Scan only sections whose palettes contain possible matches. Radius is per axis. */
    public static List<BlockPos> nearbyAll(Level level, BlockPos pos, int radius, Predicate<BlockState> test) {
        int x0 = pos.getX() - radius, x1 = pos.getX() + radius;
        int y0 = Math.max(level.getMinY(), pos.getY() - radius);
        int y1 = Math.min(level.getMaxY(), pos.getY() + radius);
        int z0 = pos.getZ() - radius, z1 = pos.getZ() + radius;
        var matches = new ArrayList<BlockPos>();
        for (int cx = x0 >> 4; cx <= x1 >> 4; cx++) {
            for (int cz = z0 >> 4; cz <= z1 >> 4; cz++) {
                LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) continue;
                for (int cy = y0 >> 4; cy <= y1 >> 4; cy++) {
                    LevelChunkSection section = chunk.getSection(level.getSectionIndexFromSectionY(cy));
                    if (section.hasOnlyAir() || !section.maybeHas(test)) continue;
                    int xs = cx << 4, ys = cy << 4, zs = cz << 4;
                    for (int y = Math.max(ys, y0); y <= Math.min(ys + 15, y1); y++) {
                        for (int z = Math.max(zs, z0); z <= Math.min(zs + 15, z1); z++) {
                            for (int x = Math.max(xs, x0); x <= Math.min(xs + 15, x1); x++) {
                                if (test.test(section.getBlockState(x & 15, y & 15, z & 15))) {
                                    matches.add(new BlockPos(x, y, z));
                                    if (matches.size() == MAX_PANELS) return matches;
                                }
                            }
                        }
                    }
                }
            }
        }
        return matches;
    }

    public static BlockPos nearby(Level level, BlockPos center, int radius, Predicate<BlockState> test) {
        return nearbyAll(level, center, radius, test).stream()
            .min(Comparator.<BlockPos>comparingDouble(center::distSqr).thenComparing(BlockPos::compareTo))
            .orElse(null);
    }

    public static BlockPos findComputer(Level level, BlockPos pos) {
        BlockState start = loadedState(level, pos);
        if (!isDevice(start)) return null;
        if (isComputer(start)) return pos.immutable();
        if (!isPanel(start)) return Wiring.computer(level, pos);
        return computerForPanels(level, findPanels(level, pos));
    }

    /** Joining two screens on different computers leaves the video source ambiguous until unplugged. */
    public static BlockPos computerForPanels(Level level, List<BlockPos> panels) {
        BlockPos result = null;
        for (BlockPos panel : panels) {
            BlockPos pc = Wiring.computer(level, panel);
            if (pc == null) continue;
            if (result != null && !result.equals(pc)) return null;
            result = pc;
        }
        return result;
    }
}
