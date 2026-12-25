package ru.kinocraft.client;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Incremental surface routing, in coordinates relative to the tower. Collision faces are on
 * even grid lines (one sixteenth of a block), wire centres on odd lines, 1/32 from a face.
 * The search may round a convex edge but cannot step unsupported across a gap.
 */
final class CableRoute {
    private static final int LIMIT = 7_000;
    private static final int FLOOR = 8;
    private static final int[] DIRECTIONS = {1, -1, 3, -3, -2, 2};
    private static final int MARGIN = 4;

    @FunctionalInterface interface World {
        Cell read(int x, int y, int z);
    }

    private record Box(int x0, int y0, int z0, int x1, int y1, int z1) {}

    static final class Cell {
        static final Cell UNKNOWN = new Cell(0);
        static final Cell AIR = new Cell(0);
        static final Cell FULL = new Cell(0, new Box(0, 0, 0, 32, 32, 32));
        private final Box[] boxes;
        private final int forbidden;

        private Cell(int forbidden, Box... boxes) {
            this.boxes = boxes;
            this.forbidden = forbidden;
        }

        static Cell shape(List<AABB> shapes) {
            if (shapes.isEmpty()) return AIR;
            Box[] boxes = new Box[shapes.size()];
            for (int i = 0; i < boxes.length; i++) {
                var b = shapes.get(i);
                boxes[i] = new Box(min(b.minX), min(b.minY), min(b.minZ),
                                   max(b.maxX), max(b.maxY), max(b.maxZ));
            }
            return new Cell(0, boxes);
        }

        private static int min(double x) { return 2 * (int)Math.floor(x * 16); }
        private static int max(double x) { return 2 * (int)Math.ceil(x * 16); }

        // Reserve a recessed channel behind each LCD. Even a flush wall can hide its wiring.
        // The entire outward face is off limits, including for cables to other devices.
        static Cell panel(Direction front) {
            return switch (front) {
                case NORTH -> new Cell(16, new Box(0, 0, 28, 32, 32, 30));
                case SOUTH -> new Cell(32, new Box(0, 0, 2, 32, 32, 4));
                case WEST -> new Cell(1, new Box(28, 0, 0, 30, 32, 32));
                case EAST -> new Cell(2, new Box(2, 0, 0, 4, 32, 32));
                default -> throw new IllegalArgumentException("LCD orientation");
            };
        }

        /** Outside expanded boxes = no support. Inside a solid or over glass = forbidden. */
        int contact(int x, int y, int z) {
            int sides = 0;
            for (Box b : boxes) {
                if (x < b.x0-1 || y < b.y0-1 || z < b.z0-1 ||
                    x > b.x1+1 || y > b.y1+1 || z > b.z1+1) continue;
                int normal = (x < b.x0 ? 1 : x > b.x1 ? 2 : 0)
                           | (y < b.y0 ? 4 : y > b.y1 ? 8 : 0)
                           | (z < b.z0 ? 16 : z > b.z1 ? 32 : 0);
                if (normal == 0 || normal == forbidden) return -1;
                sides |= normal;
            }
            return sides;
        }
    }

    record Point(int x, int y, int z) {
        Point move(int axis, int delta) {
            return switch (axis) {
                case 1 -> new Point(x + delta, y, z);
                case 2 -> new Point(x, y + delta, z);
                default -> new Point(x, y, z + delta);
            };
        }
        int coord(int axis) { return axis == 1 ? x : axis == 2 ? y : z; }
        int distance(Point p) { return Math.abs(x-p.x) + Math.abs(y-p.y) + Math.abs(z-p.z); }
        Vec3 vector() { return new Vec3(x/32.0, y/32.0, z/32.0); }
    }

    /** A socket and its contact with the device's rear surface or mounting wall. */
    record Port(Point socket, Point anchor) {}
    private record Node(Point p, int sides, int axis, int cost, int estimate, Node prev) {}
    private final PriorityQueue<Node> pending = new PriorityQueue<>(
            Comparator.comparingInt(Node::estimate).thenComparingInt(n -> -n.cost));
    private final HashMap<Point, Integer> costs = new HashMap<>();
    private final World world;
    private final Cell[] cells;
    private final int x0, y0, z0, nx, ny, nz;
    private Port start, finish;
    private int visited;
    private List<Vec3> path;

    CableRoute(World world, int dx, int dy, int dz) {
        this.world = world;
        x0 = Math.min(0, dx)-MARGIN;
        y0 = Math.min(0, dy)-MARGIN;
        z0 = Math.min(0, dz)-MARGIN;
        nx = Math.abs(dx)+2*MARGIN+1;
        ny = Math.abs(dy)+2*MARGIN+1;
        nz = Math.abs(dz)+2*MARGIN+1;
        cells = new Cell[nx*ny*nz];
    }

    private Cell cell(int x, int y, int z) {
        int a=x-x0, b=y-y0, c=z-z0;
        if (a<0 || a>=nx || b<0 || b>=ny || c<0 || c>=nz) return Cell.UNKNOWN;
        int index = (b*nz+c)*nx+a;
        Cell found = cells[index];
        if (found == null) cells[index] = found = world.read(x,y,z);
        return found;
    }

    int contact(Point p) {
        int x=p.x, y=p.y, z=p.z;
        if (cell(x>>5,y>>5,z>>5) == Cell.UNKNOWN) return -1;
        int mask=0;
        for (int bx=(x-2)>>5; bx<=((x+1)>>5); bx++) {
            for (int bz=(z-2)>>5; bz<=((z+1)>>5); bz++) {
                // Fences and walls can extend half a block into the cell above them.
                for (int by=(y-18)>>5; by<=((y+1)>>5); by++) {
                    Cell c=cell(bx,by,bz);
                    if (c == Cell.AIR || c == Cell.UNKNOWN) continue;
                    int sides=c.contact(x-(bx<<5),y-(by<<5),z-(bz<<5));
                    if (sides<0) return -1;
                    mask |= sides;
                }
            }
        }
        return mask;
    }

    /** Inset and height in 1/32 units. A short straight plug bridges the device's mounting recess. */
    Port port(int x, int y, int z, Direction front, int inset, int height, int lateral) {
        int axis = front.getStepX() != 0 ? 1 : 3;
        int sign = front.getStepX() + front.getStepZ();
        int along = 15+lateral;
        Point base = new Point(x*32+along,y*32+height,z*32+along);
        Point socket = base.move(axis, (sign>0 ? inset : 32-inset)-along);
        Point anchor = socket.move(axis,-sign);
        for (int i=3;i<inset;i+=2) {
            Point mount=socket.move(axis,-sign*i);
            int support=contact(mount);
            if (support<0) break;
            if (support>0) anchor=mount;
        }
        return new Port(socket,anchor);
    }

    void start(Port a, Port b) {
        start = a;
        finish = b;
        int support = contact(a.anchor);
        if (support<=0 || contact(b.anchor)<=0) {
            path = List.of();
            return;
        }
        pending.add(new Node(a.anchor, support, 0, 0, 0, null));
        costs.put(a.anchor, 0);
    }

    /** Expand only a small quota per client tick, with no background access to the world. */
    boolean advance(int budget) {
        while (path==null && budget-->0) {
            var n = pending.poll();
            if (n==null || ++visited>LIMIT) {
                path=List.of();
                break;
            }
            if (costs.get(n.p)!=n.cost) continue;
            if (n.p.equals(finish.anchor)) {
                path=trace(n);
                break;
            }
            for (int dir : DIRECTIONS) step(n,dir);
        }
        return path!=null;
    }

    List<Vec3> path() { return path; }

    private void step(Node from, int dir) {
        int axis=Math.abs(dir), sign=Integer.signum(dir);
        Point p=from.p;
        int sides=from.sides;
        // Jump along flat runs. Inspect every 1/16, stopping at a change of support or a turn.
        for (int i=0;i<8;i++) {
            Point next=p.move(axis,sign*2);
            int mask=contact(next);
            if (mask<=0) break;
            p=next;
            sides=mask;
            int v=p.coord(axis);
            if (mask!=from.sides || v==finish.anchor.coord(axis) || (v & 15)==1 || (v & 15)==15) break;
        }
        if (p==from.p) return;
        int distance=p.distance(from.p);
        int cost=from.cost+distance+((sides&FLOOR)==0 ? distance/4 : 0)
                +(from.axis!=0 && from.axis!=axis ? 9 : 0);
        if (cost>=costs.getOrDefault(p,Integer.MAX_VALUE)) return;
        costs.put(p,cost);
        int remaining=p.distance(finish.anchor);
        pending.add(new Node(p,sides,axis,cost,cost+remaining+remaining/3,from));
    }

    private List<Vec3> trace(Node n) {
        var points = new ArrayList<Vec3>();
        points.add(finish.socket.vector());
        int axis = 0;
        for (; n!=null; n=n.prev) {
            if (n.axis!=axis) points.add(n.p.vector());
            axis=n.axis;
        }
        points.add(start.socket.vector());
        Collections.reverse(points);
        return points;
    }
}
