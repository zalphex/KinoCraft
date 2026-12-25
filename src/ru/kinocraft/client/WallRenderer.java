package ru.kinocraft.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.common.NeoForge;
import ru.kinocraft.Hardware;

/** One instance per browser. The texture manager and render events belong to the client. */
public final class WallRenderer {
    private static final ContextKey<List<Frame>> FRAMES =
            new ContextKey<>(Identifier.parse("kinocraft:live/displays"));
    // RenderTypes caches by identifier. Reuse a bounded set across resizes, reconnects and worlds.
    private static final Slot[] SLOTS = new Slot[8];
    static {
        Arrays.setAll(SLOTS, Slot::new);
    }

    private static final class Slot {
        final Identifier video;
        WallRenderer owner;
        volatile long revision;
        Slot(int index) { video = Identifier.parse("kinocraft:live/display_" + index); }
    }

    // RGB remains unmodified. The opaque beam ignores alpha for blending.
    // The companion Iris pack recognizes 253/255 and restores SDR after bloom.
    private static final int PANEL_COLOR = 0xFDFFFFFF;
    private static boolean initialized, spill;
    private Slot slot;
    private TextureResources registered;
    private Target target;
    private Wall wall;
    private int glow;
    private long refreshAt, visibleUntil;
    public boolean inView() { return visibleUntil != 0 && visibleUntil - System.nanoTime() > 0; }

    private record Target(ClientLevel level, BlockPos computer, BlockPos panel, int width, int height) {}
    private record Frame(Slot slot, long revision, Wall wall, Vec3 offset, int color,
                         boolean videoVisible, boolean glowVisible) {}
    private record Wall(Vec3 origin, Direction normal, Direction right, AABB bounds,
                        List<Quad> quads, ScreenGlow lighting) {}
    private record Quad(float left, float top, float right, float bottom,
                        float u0, float v0, float u1, float v1) {}

    WallRenderer() {}

    public static void init(IEventBus modBus) {
        if (initialized) return;
        initialized = true;
        // Iris changes the lightning pass. Even a transparent overlay may cover the whole floor.
        var mods=net.neoforged.fml.ModList.get();
        spill=!mods.isLoaded("iris") && !mods.isLoaded("oculus") && !Boolean.getBoolean("kinocraft.disableGlow");
        NeoForge.EVENT_BUS.addListener(WallRenderer::extract);
        NeoForge.EVENT_BUS.addListener(WallRenderer::submit);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            for (var slot : SLOTS) if (slot.owner != null) slot.owner.clear();
        });
    }

    private boolean acquire() {
        if (slot != null) return true;
        for (var available : SLOTS) {
            if (available.owner == null) {
                available.owner = this;
                slot = available;
                return true;
            }
        }
        return false;
    }

    /** Called once per render frame. The browser owns the texture and closes it after clear(). */
    public void setScreen(BlockPos pc, BlockPos panel, TextureResources texture, int pixelWidth, int pixelHeight) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || pc == null || texture == null || pixelWidth < 1 || pixelHeight < 1) {
            clear();
            return;
        }
        if (!acquire()) return;
        if (registered != texture) {
            slot.revision++;
            mc.getTextureManager().registerProvider(slot.video, new ExternalTextureProvider(texture));
            registered = texture;
        }
        var next = new Target(mc.level, pc.immutable(), panel == null ? null : panel.immutable(), pixelWidth, pixelHeight);
        if (!next.equals(target) || System.nanoTime()>=refreshAt) {
            if (!next.equals(target)) visibleUntil = 0;
            target = next;
            wall = locate(next);
            if (wall == null) visibleUntil = 0;
            refreshAt = System.nanoTime()+500_000_000L;
        }
    }

    static boolean hasSpill(){return spill;}

    public void setGlow(int averageRgb) {
        glow = averageRgb & 0xFFFFFF;
    }

    public void clear() {
        wall = null;
        target = null;
        glow = 0;
        visibleUntil = refreshAt = 0;
        Slot old = slot;
        if (old == null) return;
        slot = null;
        old.revision++;
        old.owner = null;
        if (registered != null) {
            registered = null;
            Minecraft.getInstance().getTextureManager().release(old.video);
        }
    }

    private static Wall locate(Target target) {
        var level = target.level;
        BlockPos first = target.panel;
        if (first == null || !Hardware.isPanel(Hardware.loadedState(level, first))) return null;
        List<BlockPos> tiles = Hardware.findPanels(level, first);
        if (tiles.isEmpty()) return null;
        Direction normal = Hardware.facing(Hardware.loadedState(level, first));
        Direction right = normal.getCounterClockWise();
        int left = Integer.MAX_VALUE, end = Integer.MIN_VALUE, top = Integer.MIN_VALUE, bottom = Integer.MAX_VALUE;
        for (BlockPos p : tiles) {
            int x = column(p, right);
            left = Math.min(left, x);
            end = Math.max(end, x);
            top = Math.max(top, p.getY());
            bottom = Math.min(bottom, p.getY());
        }
        int width = end - left + 1, height = top - bottom + 1;
        // The panel is 2/16 thick at the rear of the cell. Keep a tiny gap for the depth test.
        Vec3 origin = Vec3.atCenterOf(first).relative(normal, -6.0/16 + .002)
                .relative(right, left - column(first, right) - .5).add(0, top - first.getY() + .5, 0);
        AABB bounds = new AABB(origin, origin.relative(right, width).add(0, -height, 0)).inflate(.01);
        Layout image = new Layout(width, height, target.width, target.height);
        if (width * height == tiles.size()) {
            image.clip(0, 0, width, height);
        } else {
            // Merge only contiguous runs. An L-shaped or perforated wall keeps its silhouette.
            int[] cells = new int[tiles.size()];
            int n = 0;
            for (BlockPos p : tiles)
                cells[n++] = (top - p.getY()) * width + (column(p, right) - left);
            Arrays.sort(cells);
            for (int i = 0; i < n;) {
                int start = cells[i++], y = start / width;
                while (i < n && cells[i] == cells[i - 1] + 1 && cells[i] / width == y) ++i;
                image.clip(start % width, y, cells[i - 1] % width + 1, y + 1);
            }
        }
        var lighting = spill ? ScreenGlow.sample(level, origin, normal, bounds.getCenter(), tiles) : null;
        return new Wall(origin, normal, right, bounds, List.copyOf(image.quads), lighting);
    }

    private static int column(BlockPos p, Direction right) {
        return p.getX() * right.getStepX() + p.getZ() * right.getStepZ();
    }

    /** Fit the movie into the panel bounds, preserving its aspect ratio even after a rebuild. */
    private static final class Layout {
        final List<Quad> quads = new ArrayList<>();
        final float left, top, width, height;

        Layout(int wallWidth, int wallHeight, int pixelWidth, int pixelHeight) {
            double scale = Math.min((double) wallWidth / pixelWidth, (double) wallHeight / pixelHeight);
            width = (float) (pixelWidth * scale);
            height = (float) (pixelHeight * scale);
            left = (wallWidth - width) / 2;
            top = (wallHeight - height) / 2;
        }

        void clip(float x0, float y0, float x1, float y1) {
            x0 = Math.max(left, x0);
            y0 = Math.max(top, y0);
            x1 = Math.min(left + width, x1);
            y1 = Math.min(top + height, y1);
            if (x1 > x0 && y1 > y0)
                quads.add(new Quad(x0, y0, x1, y1, (x0-left)/width, (y0-top)/height,
                        (x1-left)/width, (y1-top)/height));
        }
    }

    private static void extract(ExtractLevelRenderStateEvent event) {
        List<Frame> frames = null;
        Vec3 eye = event.getCamera().position();
        for (var slot : SLOTS) {
            WallRenderer display = slot.owner;
            if (display == null || display.wall == null || display.target.level != event.getLevel()) continue;
            Wall w = display.wall;
            Vec3 offset = w.origin.subtract(eye);
            boolean visible = offset.dot(w.normal.getUnitVec3()) < 0 && event.getFrustum().isVisible(w.bounds);
            boolean lit = w.lighting != null && display.glow != 0 && w.lighting.visible(eye, event.getFrustum());
            if (visible) display.visibleUntil = System.nanoTime() + 350_000_000L;
            if (!visible && !lit) continue;
            if (frames == null) frames = new ArrayList<>();
            frames.add(new Frame(slot, slot.revision, w, offset, display.glow, visible, lit));
        }
        event.getRenderState().setRenderData(FRAMES, frames);
    }

    private static void submit(SubmitCustomGeometryEvent event) {
        var frames = event.getLevelRenderState().getRenderData(FRAMES);
        if (frames == null) return;
        for (var frame : frames) {
            // A resize or close between extraction and submission can give this ID to another browser.
            if (frame.slot.revision == frame.revision) submitFrame(event, frame);
        }
    }

    private static void submitFrame(SubmitCustomGeometryEvent event, Frame frame) {
        var pose = event.getPoseStack();
        pose.pushPose();
        try {
            pose.translate(frame.offset);
            var out = event.getSubmitNodeCollector();
            // The opaque beam shader samples colour directly, with depth and fog but no sun tint.
            if (frame.videoVisible) out.submitCustomGeometry(pose, RenderTypes.beaconBeam(frame.slot.video, false),
                    (p, b) -> draw(frame.wall, p, b));
            if (frame.glowVisible) out.submitCustomGeometry(pose, RenderTypes.lightning(),
                    (p, b) -> frame.wall.lighting.draw(p, b, frame.color));
        } finally {
            pose.popPose();
        }
    }

    private static void draw(Wall wall, PoseStack.Pose pose, VertexConsumer b) {
        for (Quad q : wall.quads) {
            vertex(pose, b, wall, q.left, q.top, q.u0, q.v0);
            vertex(pose, b, wall, q.left, q.bottom, q.u0, q.v1);
            vertex(pose, b, wall, q.right, q.bottom, q.u1, q.v1);
            vertex(pose, b, wall, q.right, q.top, q.u1, q.v0);
        }
    }

    private static void vertex(PoseStack.Pose pose, VertexConsumer b, Wall wall, float x, float y, float u, float v) {
        b.addVertex(pose, x * wall.right.getStepX(), -y, x * wall.right.getStepZ())
                .setColor(PANEL_COLOR).setUv(u, v).setLight(LightCoordsUtil.FULL_BRIGHT)
                .setNormal(pose, wall.normal.getStepX(), 0, wall.normal.getStepZ());
    }
}
