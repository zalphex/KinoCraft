package ru.kinocraft.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.MossyCarpetBlock;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.common.NeoForge;
import ru.kinocraft.Hardware;
import ru.kinocraft.Wiring;

/** A cable is visual geometry. It never replaces a block, collides, or claims a placement face. */
final class CableRenderer {
    private static final Identifier SHEATH=Identifier.parse("kinocraft:textures/wire.png");
    private static final ContextKey<Scene> KEY=new ContextKey<>(Identifier.parse("kinocraft:cables"));
    private static final int SIDES=6;
    private static final double RADIUS=.022;
    private static final Vec3 UP=new Vec3(0,1,0);
    private record Joint(Vec3[] points,Vec3[] normals,int color,int light){}
    private record Cable(AABB bounds,List<Joint> joints){}
    private record Scene(List<Cable> cables,Vec3 eye){}
    private static ClientLevel level;
    private record Link(BlockPos pc,BlockPos end,int socket) {}
    private record Sample(BlockPos pos,BlockState state) {}
    private static final Map<Link,Job> active=new HashMap<>();
    private static final ArrayDeque<Job> pending=new ArrayDeque<>();
    private static int delay;
    private CableRenderer(){}

    static void init(){
        NeoForge.EVENT_BUS.addListener(CableRenderer::tick);
        NeoForge.EVENT_BUS.addListener(CableRenderer::extract);
        NeoForge.EVENT_BUS.addListener(CableRenderer::submit);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e)->reset(null));
    }

    private static void reset(ClientLevel current){
        level=current;
        active.clear();
        pending.clear();
        delay=0;
    }

    private static void tick(ClientTickEvent.Post e){
        Minecraft mc=Minecraft.getInstance();
        if(level!=mc.level)reset(mc.level);
        if(level==null||mc.player==null)return;
        if(--delay<=0){
            discover(mc.player.blockPosition());
            delay=8;
        }
        // Incremental and round-robin. A disconnected endpoint must not stall other cables.
        if(pending.isEmpty())return;
        long deadline=System.nanoTime()+1_500_000L;
        for(int slices=0;slices<10 && !pending.isEmpty();slices++){
            Job job=pending.removeFirst();
            if(active.get(job.link)!=job)continue;
            if(!job.advance())pending.addLast(job);
            if(System.nanoTime()>=deadline)break;
        }
    }

    private static void discover(BlockPos center){
        int cx=center.getX()>>4,cz=center.getZ()>>4;
        var seen=new HashSet<Link>();
        for(int x=cx-3;x<=cx+3;x++)for(int z=cz-3;z<=cz+3;z++){
            var chunk=level.getChunkSource().getChunkNow(x,z);
            if(chunk==null)continue;
            for(var entity:chunk.getBlockEntities().values()){
                if(!Hardware.isComputer(entity.getBlockState()))continue;
                var pc=entity.getBlockPos();
                if(pc.distSqr(center)>48*48)continue;
                int index=0;
                for(BlockPos end:Wiring.links(level,pc)){
                    var link=new Link(pc,end,index++);
                    seen.add(link);
                    var job=active.get(link);
                    if(job==null||job.changed()){
                        job=new Job(link);
                        active.put(link,job);
                        pending.addLast(job);
                    }
                }
            }
        }
        active.keySet().retainAll(seen);
    }

    /** Retain the block states consulted by the last search, never retain chunks. */
    private static final class Job {
        final Link link;
        final ArrayList<Sample> samples=new ArrayList<>();
        int cursor,color;
        CableRoute search;
        Cable cable;

        Job(Link link){this.link=link;}

        boolean changed(){
            // Check both ends and a rolling window, including air and formerly unloaded cells.
            if(samples.isEmpty())return false;
            for(int i=0;i<Math.min(96,samples.size());i++){
                var sample=samples.get(i<2?i:cursor);
                if(Hardware.loadedState(level,sample.pos)!=sample.state)return true;
                if(i>=2 && ++cursor>=samples.size())cursor=0;
            }
            return false;
        }

        BlockState observe(BlockPos p){
            var state=Hardware.loadedState(level,p);
            samples.add(new Sample(p,state));
            return state;
        }

        CableRoute.Cell shape(int x,int y,int z){
            var pos=link.pc.offset(x,y,z);
            BlockState state=observe(pos);
            if(state==null)return CableRoute.Cell.UNKNOWN;
            // The wire runs 1/32 above the support. Its outer edge stays below
            // the 1/16 carpet surface. Keep the floor as the cable's support,
            // so the carpet naturally occludes it without rerouting over the pile.
            if(state.isAir()||state.getBlock() instanceof CarpetBlock||
               state.getBlock() instanceof MossyCarpetBlock||state.is(BlockTags.WOOL_CARPETS))
                return CableRoute.Cell.AIR;
            if(Hardware.isPanel(state))return CableRoute.Cell.panel(Hardware.facing(state));
            // The state encodes stairs, slabs, walls etc. No dynamic query can load a chunk here.
            var shape=state.getCollisionShape(EmptyBlockGetter.INSTANCE,pos);
            if(shape.isEmpty())return CableRoute.Cell.AIR;
            if(shape==Shapes.block())return CableRoute.Cell.FULL;
            return CableRoute.Cell.shape(shape.toAabbs());
        }

        boolean advance(){
            if(search==null){
                var computer=observe(link.pc);
                var state=observe(link.end);
                if(!Hardware.isComputer(computer)||!Hardware.isDevice(state))return true;
                Direction front=Hardware.facing(state);
                boolean lcd=Hardware.isPanel(state),speaker=Hardware.isSpeaker(state),mouse=Hardware.isMouse(state);
                color=lcd?0xff60dfc3:speaker?0xffe6a845:mouse?0xff85adf4:0xfffa8866;
                int x=link.end.getX()-link.pc.getX(), y=link.end.getY()-link.pc.getY(), z=link.end.getZ()-link.pc.getZ();
                if(Math.max(Math.abs(x),Math.max(Math.abs(y),Math.abs(z)))>Hardware.RANGE)return true;
                search=new CableRoute(this::shape,x,y,z);
                int socket=link.socket%15;
                var a=search.port(0,0,0,Hardware.facing(computer),2,7+4*(socket/3),4*(socket%3-1));
                var b=search.port(x,y,z,front,lcd?2:speaker?6:8,speaker?7:3,0);
                search.start(a,b);
            }
            if(!search.advance(32))return false;
            var path=search.path();
            search=null;
            if(!path.isEmpty())cable=build(link.pc,path,color);
            return true;
        }
    }

    private static Cable build(BlockPos pc,List<Vec3> route,int color){
        var path=new ArrayList<Vec3>();
        var origin=new Vec3(pc.getX(),pc.getY(),pc.getZ());
        Vec3 first=origin.add(route.getFirst());
        path.add(first);
        // Keep the centre line on the supporting face, rounding only the last few millimetres.
        for(int i=1;i<route.size()-1;i++){
            Vec3 p=route.get(i),u=route.get(i-1).subtract(p),v=route.get(i+1).subtract(p);
            if(Math.abs(u.normalize().dot(v.normalize()))>.99)continue;
            double radius=Math.min(.042,.44*Math.min(u.length(),v.length()));
            Vec3 corner=origin.add(p);
            if(radius<.025){path.add(corner);continue;}
            u=u.normalize().scale(radius);
            v=v.normalize().scale(radius);
            path.add(corner.add(u));
            path.add(corner.add(u.add(v).scale(.25)));
            path.add(corner.add(v));
        }
        path.add(origin.add(route.getLast()));
        // Interpolate block light on long runs. Give each socket its own coloured strain relief.
        var pointsOnLine=new ArrayList<Vec3>();
        pointsOnLine.add(first);
        for(int i=1;i<path.size();i++){
            Vec3 a=path.get(i-1),b=path.get(i);
            double distance=a.distanceTo(b);
            if(distance<1.e-6)continue;
            int n=(int)Math.ceil(distance);
            if(i<=2 && distance>.19)pointsOnLine.add(a.lerp(b,.13/distance));
            for(int k=1;k<n;k++)pointsOnLine.add(a.lerp(b,k/(double)n));
            if(i>=path.size()-2 && distance>.28)pointsOnLine.add(a.lerp(b,1-.13/distance));
            pointsOnLine.add(b);
        }
        path=pointsOnLine;
        var bounds=new AABB(first,first);
        var rings=new ArrayList<Joint>();
        Vec3 prev=null;
        for(int i=0;i<path.size();i++){
            Vec3 center=path.get(i);
            bounds=bounds.minmax(new AABB(center,center));
            Vec3 tangent=center.subtract(path.get(Math.max(0,i-1))).normalize()
                    .add(path.get(Math.min(path.size()-1,i+1)).subtract(center).normalize()).normalize();
            if(tangent.lengthSqr()<.1)tangent=UP;
            Vec3 u=prev==null?Vec3.ZERO:prev.subtract(tangent.scale(prev.dot(tangent)));
            if(u.lengthSqr()<1.e-6)u=tangent.cross(Math.abs(tangent.y)>.9?new Vec3(1,0,0):UP);
            u=u.normalize();prev=u;
            Vec3 v=tangent.cross(u);
            double nearest=Math.min(center.distanceTo(first),center.distanceTo(path.getLast()));
            double radius=nearest<.15?.028:RADIUS;
            Vec3[] points=new Vec3[SIDES],normals=new Vec3[SIDES];
            for(int j=0;j<SIDES;j++){
                double angle=j*Math.PI*2/SIDES;
                normals[j]=u.scale(Math.cos(angle)).add(v.scale(Math.sin(angle)));
                points[j]=center.add(normals[j].scale(radius));
            }
            double d=i==path.size()-1?0:Math.min(center.distanceTo(first),path.get(i+1).distanceTo(path.getLast()));
            int shade=d<.05?color:d<.14?0xff475467:0xff252b37;
            var pos=BlockPos.containing(center);
            int light=Hardware.loadedState(level,pos)==null?0:LightCoordsUtil.getLightCoords(level,pos);
            rings.add(new Joint(points,normals,shade,light));
        }
        return new Cable(bounds.inflate(.06),List.copyOf(rings));
    }
    private static void extract(ExtractLevelRenderStateEvent e){
        if(level!=e.getLevel()||active.isEmpty())return;
        var visible=new ArrayList<Cable>();
        for(var job:active.values())if(job.cable!=null&&e.getFrustum().isVisible(job.cable.bounds))visible.add(job.cable);
        if(!visible.isEmpty())e.getRenderState().setRenderData(KEY,new Scene(visible,e.getCamera().position()));
    }
    private static void submit(SubmitCustomGeometryEvent e){
        var scene=e.getLevelRenderState().getRenderData(KEY);
        if(scene==null)return;
        e.getSubmitNodeCollector().submitCustomGeometry(e.getPoseStack(),RenderTypes.entitySolid(SHEATH),(pose,buffer)->{
            for(var cable:scene.cables){
                for(int i=1;i<cable.joints.size();i++){
                    Joint a=cable.joints.get(i-1),b=cable.joints.get(i);
                    for(int j=0;j<SIDES;j++){
                        int j2=(j+1)%SIDES;
                        vertex(pose,buffer,scene.eye,a,j,a.color);
                        vertex(pose,buffer,scene.eye,a,j2,a.color);
                        vertex(pose,buffer,scene.eye,b,j2,a.color);
                        vertex(pose,buffer,scene.eye,b,j,a.color);
                    }
                }
            }
        });
    }
    private static void vertex(PoseStack.Pose pose,VertexConsumer buffer,Vec3 eye,Joint joint,int i,int color){
        Vec3 a=joint.points[i],n=joint.normals[i];
        buffer.addVertex(pose,(float)(a.x-eye.x),(float)(a.y-eye.y),(float)(a.z-eye.z))
                .setColor(color).setUv(.5f,.5f).setOverlay(OverlayTexture.NO_OVERLAY).setLight(joint.light)
                .setNormal(pose,(float)n.x,(float)n.y,(float)n.z);
    }
}
