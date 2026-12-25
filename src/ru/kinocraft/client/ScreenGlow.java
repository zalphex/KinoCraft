package ru.kinocraft.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import ru.kinocraft.Hardware;

/** Cosmetic additive spill on nearby full cubes. Does not change Minecraft's light engine. */
final class ScreenGlow {
    private static final int RANGE = 5;
    private static final Direction[] FACES = Direction.values();
    private final Vec3 source;
    private final AABB bounds;
    private final List<Corner> mesh = new ArrayList<>();

    private record Corner(float x, float y, float z, int alpha) {}

    private ScreenGlow(Vec3 source) {
        this.source = source;
        this.bounds = new AABB(source, source).inflate(RANGE);
    }

    static ScreenGlow sample(ClientLevel level, Vec3 origin, Direction front, Vec3 center, List<BlockPos> tiles) {
        // A missing centre panel must not place the light source inside a wall.
        BlockPos lamp = tiles.getFirst();
        double closest = Double.MAX_VALUE;
        for (BlockPos tile : tiles) {
            double distance = tile.distToCenterSqr(center);
            if (distance < closest) {
                closest = distance;
                lamp = tile;
            }
        }
        Vec3 source = Vec3.atCenterOf(lamp);
        var glow = new ScreenGlow(source);
        for (BlockPos block : BlockPos.betweenClosed(glow.bounds)) {
            if (block.distToCenterSqr(source) > RANGE * RANGE) continue;
            Vec3 cube = Vec3.atCenterOf(block);
            if (cube.subtract(source).dot(front.getUnitVec3()) < 0) continue;
            var state = Hardware.loadedState(level, block);
            if (state == null || !state.isSolidRender()) continue;
            for (Direction side : FACES) {
                Vec3 middle = cube.relative(side, .502);
                if (source.subtract(middle).dot(side.getUnitVec3()) <= 0) continue;
                var next = block.relative(side);
                var neighbor = Hardware.loadedState(level, next);
                if (neighbor == null || neighbor.isSolidRender() || !glow.clearRay(level, middle)) continue;
                int light = level.getMaxLocalRawBrightness(next);
                float strength = 88 - 5 * light;
                Vec3 right = (side.getAxis().isVertical() ? Direction.EAST : side.getCounterClockWise())
                        .getUnitVec3().scale(.5);
                Vec3 up = side.getUnitVec3().cross(right);
                glow.corner(origin, middle.subtract(right).add(up), strength);
                glow.corner(origin, middle.subtract(right).subtract(up), strength);
                glow.corner(origin, middle.add(right).subtract(up), strength);
                glow.corner(origin, middle.add(right).add(up), strength);
            }
        }
        return glow;
    }

    private boolean clearRay(ClientLevel level, Vec3 end) {
        int steps = (int) Math.ceil(source.distanceTo(end) * 4);
        var pos = new BlockPos.MutableBlockPos();
        for (int i = 1; i < steps; i++) {
            var point = source.lerp(end, (double) i / steps);
            var state = Hardware.loadedState(level, pos.set(point.x, point.y, point.z));
            if (state == null || state.isSolidRender()) return false;
        }
        return true;
    }

    private void corner(Vec3 origin, Vec3 point, float strength) {
        double falloff = Math.max(0, 1 - source.distanceToSqr(point) / (RANGE * RANGE));
        Vec3 p = point.subtract(origin);
        mesh.add(new Corner((float) p.x, (float) p.y, (float) p.z, (int) (strength * falloff * falloff)));
    }

    boolean visible(Vec3 camera, Frustum frustum) {
        return !mesh.isEmpty() && source.distanceToSqr(camera) < 24 * 24 && frustum.isVisible(bounds);
    }

    void draw(PoseStack.Pose pose, VertexConsumer b, int rgb) {
        for (var corner : mesh)
            b.addVertex(pose, corner.x, corner.y, corner.z).setColor((corner.alpha << 24) | rgb);
    }
}
