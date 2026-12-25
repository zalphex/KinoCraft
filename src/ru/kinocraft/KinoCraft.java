package ru.kinocraft;

import java.util.*;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** No game client, native windows code, web access or media processing on the server. */
@Mod("kinocraft")
public final class KinoCraft {
    public static Consumer<BlockPos> onUse=p->{};
    public static void interact(BlockPos p){onUse.accept(p);}
    public static long now(){return System.nanoTime()/1_000_000L;}
    public static final int SOUND_RADIUS=60;
    // A listener can stand beyond the far corner of the cable cube. Include eye height
    // and the small disconnect margin. Discovery still requires an audible speaker.
    public static final int RANGE=SOUND_RADIUS+(int)Math.ceil(Hardware.RANGE*Math.sqrt(3))+5;
    private static final long LEASE_MS=4500;
    /** A discovery packet contains no address. Clients must find the wired PC in their own level. */
    public record Nearby(BlockPos pc) implements CustomPacketPayload {
        public static final Type<Nearby> TYPE=new Type<>(Identifier.parse("kinocraft:nearby"));
        static final StreamCodec<RegistryFriendlyByteBuf,Nearby> CODEC=StreamCodec.of(
                (b,p)->b.writeBlockPos(p.pc),b->new Nearby(b.readBlockPos()));
        @Override public Type<Nearby> type(){return TYPE;}
    }
    // Clientbound frames and serverbound uploads use different packet IDs. No decoding on the server.
    public static final List<String> MEDIA_STATE=List.of("ok","page","ad","end","buffer","loading","error");
    public static final int PART=28000, MAX_VIDEO=8*PART, MAX_PCM=12000, MAX_OPUS=1275;
    /** One H.264 access unit may span multiple 28 kB uploads. Opus never needs fragmentation. */
    public record PageFrame(BlockPos pc,long version,String kind,long position,long duration,
                            int sequence,int captureMs,int index,int count,byte[] data,int reserve) implements CustomPacketPayload {
        public PageFrame(BlockPos pc,long version,String kind,long position,long duration,
                         int sequence,int captureMs,int index,int count,byte[] data){
            this(pc,version,kind,position,duration,sequence,captureMs,index,count,data,0);
        }
        public static final Type<PageFrame> TYPE=new Type<>(Identifier.parse("kinocraft:stream"));
        static final StreamCodec<RegistryFriendlyByteBuf,PageFrame> CODEC=StreamCodec.of((b,p)->{
            b.writeBlockPos(p.pc);b.writeVarLong(p.version);b.writeUtf(p.kind,12);
            b.writeVarLong(p.position);b.writeVarLong(p.duration);b.writeInt(p.sequence);b.writeInt(p.captureMs);
            b.writeByte(p.index);b.writeByte(p.count);b.writeByteArray(p.data);b.writeShort(p.reserve);
        },b->new PageFrame(b.readBlockPos(),b.readVarLong(),b.readUtf(12),b.readVarLong(),b.readVarLong(),
                b.readInt(),b.readInt(),b.readUnsignedByte(),b.readUnsignedByte(),b.readByteArray(PART),b.readUnsignedShort()));
        public boolean valid(){
            if(reserve<0||reserve>1400)return false;
            if(kind.equals("opus"))return index==0&&count==1&&data.length>=1&&data.length<=MAX_OPUS;
            if(kind.equals("idr"))return index==0&&count==1&&data.length==0;
            if(kind.equals("still"))
                return index==0&&count==1&&data.length==0&&sequence>=0&&sequence<MEDIA_STATE.size()&&
                       position>=0&&position<=2147483647000L&&duration>=0&&duration<=2147483647000L;
            if(index<0||index>=count||count>8||data.length==0||data.length>PART||index<count-1&&data.length!=PART)return false;
            if(kind.equals("sharp"))return true;
            if(index==0&&(data.length<5||data[0]!=0||data[1]!=0||data[2]!=0||data[3]!=1))return false;
            return switch(kind){
                case "ok","page","ad","end","buffer","loading","error" ->
                    position>=0&&position<=2147483647000L && duration>=0&&duration<=2147483647000L;
                default -> false;
            };
        }
        @Override public Type<PageFrame> type(){return TYPE;}
    }
    /** A reply to a member's monotonic clock probe. Times never use the wall clock. */
    public record Timing(BlockPos pc,long version,long sent,long server,int reserve) implements CustomPacketPayload {
        public static final Type<Timing> TYPE=new Type<>(Identifier.parse("kinocraft:timing"));
        static final StreamCodec<RegistryFriendlyByteBuf,Timing> CODEC=StreamCodec.of((b,p)->{
            b.writeBlockPos(p.pc);b.writeVarLong(p.version);b.writeLong(p.sent);b.writeLong(p.server);b.writeShort(p.reserve);
        },b->new Timing(b.readBlockPos(),b.readVarLong(),b.readLong(),b.readLong(),b.readUnsignedShort()));
        @Override public Type<Timing> type(){return TYPE;}
    }
    public record Upload(PageFrame frame) implements CustomPacketPayload {
        static final Type<Upload> TYPE=new Type<>(Identifier.parse("kinocraft:upload"));
        static final StreamCodec<RegistryFriendlyByteBuf,Upload> CODEC=PageFrame.CODEC.map(Upload::new,Upload::frame);
        @Override public Type<Upload> type(){return TYPE;}
    }
    public static final int MAX_SESSIONS=8;
    public record Input(BlockPos pc,String action,long version,long value,String text) implements CustomPacketPayload {
        static final Type<Input> TYPE=new Type<>(Identifier.parse("kinocraft:control"));
        static final StreamCodec<RegistryFriendlyByteBuf,Input> CODEC=StreamCodec.of((b,p)->{
            b.writeBlockPos(p.pc); b.writeUtf(p.action,16); b.writeVarLong(p.version); b.writeVarLong(p.value);
            b.writeUtf(p.text,1024);
        },b->new Input(b.readBlockPos(),b.readUtf(16),b.readVarLong(),b.readVarLong(),b.readUtf(1024)));
        @Override public Type<Input> type(){return TYPE;}
    }
    public record State(BlockPos pc,long version,String link,long position,boolean paused,
                        String waiting,int remaining,int viewers,boolean starting,boolean video,int driver,
                        int scroll) implements CustomPacketPayload {
        public static final Type<State> TYPE=new Type<>(Identifier.parse("kinocraft:state"));
        static final StreamCodec<RegistryFriendlyByteBuf,State> CODEC=StreamCodec.of((b,p)->{
            b.writeBlockPos(p.pc); b.writeVarLong(p.version); b.writeUtf(p.link,1024); b.writeVarLong(p.position);
            b.writeBoolean(p.paused);b.writeUtf(p.waiting,32);
            b.writeVarInt(p.remaining);b.writeVarInt(p.viewers);b.writeBoolean(p.starting);
            b.writeBoolean(p.video);b.writeVarInt(p.driver);b.writeShort(p.scroll);
        },b->new State(b.readBlockPos(),b.readVarLong(),b.readUtf(1024),b.readVarLong(),
            b.readBoolean(),b.readUtf(32),b.readVarInt(),b.readVarInt(),b.readBoolean(),b.readBoolean(),b.readVarInt(),
            b.readShort()));
        @Override public Type<State> type(){return TYPE;}
    }
    private record Key(ServerLevel level,BlockPos pc){}
    private final Map<Key,Session> rooms=new HashMap<>();
    // Each PC has its own reports, controls and startup cooldown. Limit opens separately.
    private final Map<UUID,Map<Key,Budget>> subscribed=new HashMap<>();
    private final Map<UUID,Budget> opens=new HashMap<>();
    private long serial;
    private static final class Budget {
        long window, lastStart;
        int n;
        boolean allow(long now,boolean start){
            if(n==0||now-window>=1000){window=now;n=0;}
            if(++n>24 || start && lastStart!=0 && now-lastStart<180)return false;
            if(start)lastStart=now;
            return true;
        }
    }
    private static final class Session {
        final BlockPos pc;
        final Set<UUID> members=new HashSet<>();
        final Set<UUID> watching=new HashSet<>();
        WatchRoom clock;
        record Page(String url,int scroll){}
        final ArrayDeque<Page> history=new ArrayDeque<>();
        long version,emptySince,lastSent,lastTick,lastDiscovery,lastPointer,lastKey;
        record Demand(int ms,long time){}
        final Map<UUID,Demand> demands=new HashMap<>();
        int reserve;
        long adjusted;
        int buffer(UUID id,int ms,long t){
            demands.put(id,new Demand(Math.clamp(ms,160,1400),t));
            if(adjusted==0||t-adjusted>=180){
                adjusted=t;
                demands.entrySet().removeIf(e->!watching.contains(e.getKey())||t-e.getValue().time()>2600);
                reserve=160;
                for(var d:demands.values())reserve=Math.max(reserve,d.ms());
            }
            return reserve;
        }
        final StreamBudget streamBudget=new StreamBudget();
        String link="";
        UUID controller;
        // Most recent driver first, then the earliest viewer offering to take over.
        final Map<UUID,Long> backups=new LinkedHashMap<>();
        final Set<UUID> unavailable=new HashSet<>();
        UUID previous;
        long pulse,backupDeadline;
        boolean resumeOnHandover;
        int scroll;
        boolean starting,video,keyPending,recovering;
        Session(BlockPos p,long now){pc=p;clock=new WatchRoom(now);}
        void control(UUID who){
            if(controller!=null&&!controller.equals(who))previous=controller;
            pulse=now();backupDeadline=0;backups.clear();resumeOnHandover=false;
            demands.clear();adjusted=0;
            controller=who;lastPointer=lastKey=0;recovering=false;keyPending=false;
        }
        void replace(long id,String url,UUID owner,long now,boolean media,boolean remember){
            if(remember&&!link.isEmpty()&&!link.equals(url)){
                if(history.size()>=24)history.removeFirst();
                history.addLast(new Page(link,scroll));
            }
            if(url.isEmpty())history.clear();
            version=id;link=url;clock=new WatchRoom(now);watching.clear();
            unavailable.clear();
            video=media;starting=video;lastDiscovery=0;scroll=0;
            control(owner);
            clock.command(owner,"pause",0,now);
            long start=Links.startMillis(url);
            if(start>0)clock.command(owner,"seek",start,now);
            if(!url.isEmpty())watching.addAll(members);
        }
        State state(ServerLevel level,long now){
            String name="";
            if(clock.waiting()){
                var player=level.getServer().getPlayerList().getPlayer(clock.waitingFor());
                name=player==null?"-":player.getGameProfile().name();
            }
            var pilot=controller==null?null:level.getServer().getPlayerList().getPlayer(controller);
            return new State(pc,version,link,clock.position(now),clock.paused(),
                             name,(int)clock.waitLeft(now),watching.size(),starting,video,
                             pilot==null?-1:pilot.getId(),scroll);
        }
        void send(ServerLevel level,long now){
            lastSent=now;
            var payload=state(level,now);
            for(UUID id:members){
                var p=level.getServer().getPlayerList().getPlayer(id);
                if(p!=null && p.level()==level)PacketDistributor.sendToPlayer(p,payload);
            }
        }
    }
    public KinoCraft(IEventBus modBus){
        Hardware.register(modBus);
        Parts.register(modBus);
        Wiring.register(modBus);
        modBus.addListener((RegisterPayloadHandlersEvent event)->{
            var reg=event.registrar("9");
            reg.playToServer(Input.TYPE,Input.CODEC,(p,ctx)->{
                if(ctx.player() instanceof ServerPlayer player)input(player,p);
            });
            reg.playToClient(State.TYPE,State.CODEC);
            reg.playToClient(Timing.TYPE,Timing.CODEC);
            reg.playToClient(Nearby.TYPE,Nearby.CODEC);
            reg.playToServer(Upload.TYPE,Upload.CODEC,(p,ctx)->{
                if(ctx.player() instanceof ServerPlayer player)relay(player,p.frame);
            });
            reg.playToClient(PageFrame.TYPE,PageFrame.CODEC);
        });
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerChangedDimensionEvent e)->
            leaveLevel(e.getEntity().getUUID(),e.getEntity().level()));
        NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedOutEvent e)->{
            UUID id=e.getEntity().getUUID();
            leaveLevel(id,null);
            opens.remove(id);
        });
        NeoForge.EVENT_BUS.addListener((LevelEvent.Unload e)->{
            if(e.getLevel() instanceof ServerLevel level){
                for(Key key:List.copyOf(rooms.keySet()))
                    if(key.level==level)forget(key,rooms.remove(key));
            }
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent e)->{rooms.clear();subscribed.clear();opens.clear();});
    }
    private static boolean near(ServerPlayer player,Key key){
        return player!=null && player.level()==key.level && player.isAlive() &&
            player.position().distanceToSqr(Vec3.atCenterOf(key.pc))<=RANGE*RANGE;
    }
    private static boolean connected(Key key){
        boolean lcd=false,keys=false,mouse=false;
        for(var pos:Wiring.links(key.level,key.pc)){
            var s=Hardware.loadedState(key.level,pos);
            lcd|=Hardware.isPanel(s);
            keys|=Hardware.isKeyboard(s);
            mouse|=Hardware.isMouse(s);
            if(lcd&&keys&&mouse)return true;
        }
        return false;
    }
    private static List<Vec3> speakers(Key key){
        return Wiring.links(key.level,key.pc).stream().filter(p->Hardware.isSpeaker(Hardware.loadedState(key.level,p)))
                   .map(Vec3::atCenterOf).toList();
    }
    private static boolean inEarshot(ServerPlayer player,List<Vec3> positions){
        for(var pos:positions)if(player.getEyePosition().distanceToSqr(pos)<SOUND_RADIUS*SOUND_RADIUS)return true;
        return false;
    }
    private void leaveLevel(UUID id,ServerLevel keep){
        var active=subscribed.get(id);
        if(active==null)return;
        long t=now();
        for(Key key:List.copyOf(active.keySet()))if(key.level!=keep)leave(id,key,t);
    }
    private boolean unsubscribe(UUID id,Key key){
        var active=subscribed.get(id);
        if(active==null||active.remove(key)==null)return false;
        if(active.isEmpty())subscribed.remove(id);
        return true;
    }
    private void forget(Key key,Session room){
        for(UUID id:room.members)unsubscribe(id,key);
    }
    private boolean eligible(Key key,Session room,UUID id,long t){
        if(id==null||room.unavailable.contains(id)||!room.watching.contains(id)||!room.backups.containsKey(id)
                ||t-room.backups.get(id)>LEASE_MS)return false;
        var p=key.level.getServer().getPlayerList().getPlayer(id);
        return near(p,key)&&!p.isSpectator();
    }
    private void handover(Key key,Session room,long t){
        boolean resume=room.controller==null?room.resumeOnHandover:
                room.video&&(room.starting||!room.clock.paused());
        UUID next=room.previous;
        if(!eligible(key,room,next,t))
            next=room.backups.keySet().stream().filter(id->eligible(key,room,id,t)).findFirst().orElse(null);
        if(next==null&&room.controller==null)return;
        if(room.controller!=null)room.clock.remove(room.controller,t);
        // Freeze the old clock during startup. The first ready report restarts
        // it, except when the group had deliberately paused before the loss.
        room.clock.command(null,"pause",0,t);
        room.version=++serial;
        room.control(next);
        room.starting=next!=null&&resume;
        if(room.starting)room.backupDeadline=t+15000;
        room.resumeOnHandover=next==null&&resume;
        room.send(key.level,t);
    }
    private void leave(UUID id,Key key,long now){
        if(!unsubscribe(id,key))return;
        var room=rooms.get(key);
        if(room!=null){
            room.members.remove(id);room.watching.remove(id);room.clock.remove(id,now);
            room.demands.remove(id);
            room.backups.remove(id);
            room.unavailable.remove(id);
            if(!room.members.isEmpty()&&id.equals(room.controller)&&!room.link.isEmpty())handover(key,room,now);
            if(room.members.isEmpty()){room.emptySince=now;room.replace(++serial,"",null,now,false,false);}
        }
    }
    private void relay(ServerPlayer sender,PageFrame frame){
        var key=new Key(sender.level(),frame.pc);
        var room=rooms.get(key);
        long t=now();
        if(frame.kind.equals("idr")||room==null||room.members.size()<2||room.link.isEmpty()||room.version!=frame.version||
                !sender.getUUID().equals(room.controller)||!room.members.contains(room.controller)||
                sender.isSpectator()||!near(sender,key)||!frame.valid())return;
        if(!room.streamBudget.accept(t,frame.version,frame.kind,frame.sequence,frame.index,frame.count,frame.data.length)){
            if(frame.index==0&&!frame.kind.equals("opus")&&!frame.kind.equals("still")&&!frame.kind.equals("sharp"))
                requestKey(key,room,t);
            return;
        }
        for(var id:room.members){
            if(id.equals(room.controller))continue;
            var target=key.level.getServer().getPlayerList().getPlayer(id);
            if(near(target,key))PacketDistributor.sendToPlayer(target,frame);
        }
    }
    // A replacement viewer can leave the audience size unchanged. Always ask the
    // driver for an independent picture, even on a paused or completely static page.
    // Coalesce bursts, but don't lose the last arrival during the cooldown.
    private static void requestKey(Key key,Session room,long t){
        room.keyPending=false;
        if(room.controller==null||room.watching.size()<2||room.link.isEmpty())return;
        if(room.lastKey!=0&&t-room.lastKey<500){room.keyPending=true;return;}
        var host=key.level.getServer().getPlayerList().getPlayer(room.controller);
        if(!near(host,key))return;
        room.lastKey=t;
        PacketDistributor.sendToPlayer(host,new PageFrame(key.pc,room.version,"idr",0,0,0,0,0,1,new byte[0]));
    }
    private void input(ServerPlayer player,Input p){
        UUID id=player.getUUID();
        long t=now();
        var key=new Key(player.level(),p.pc);
        if(p.action.equals("leave")){leave(id,key,t);return;}
        boolean join=p.action.equals("join");
        if(join||p.action.equals("open")){
            if(!opens.computeIfAbsent(id,k->new Budget()).allow(t,false))return;
            if(!near(player,key)||!Hardware.isComputer(Hardware.loadedState(key.level,p.pc)))return;
            var existing=rooms.get(key);
            if(join && (existing==null||existing.controller==null||existing.link.isEmpty()||!connected(key)
                    ||!inEarshot(player,speakers(key))))return;
            if(existing==null && rooms.size()>=512)return;
            var active=subscribed.computeIfAbsent(id,k->new HashMap<>());
            if(!active.containsKey(key)&&active.size()>=MAX_SESSIONS)return;
            active.computeIfAbsent(key,k->new Budget());
            var room=rooms.computeIfAbsent(key,k->new Session(p.pc,t));
            boolean newMember=room.members.add(id);
            if(!join&&room.link.isEmpty()&&!player.isSpectator()&&connected(key)){
                room.replace(++serial,Links.HOME,id,t,false,false);
            }
            if(!room.link.isEmpty())room.watching.add(id);
            var state=room.state(key.level,t);
            PacketDistributor.sendToPlayer(player,state);
            if((join||newMember)&&room.controller!=null&&!id.equals(room.controller)&&!room.link.isEmpty()){
                // Start the host encoder immediately when the first guest arrives.
                // The driver must process the new state before receiving the key request.
                var host=key.level.getServer().getPlayerList().getPlayer(room.controller);
                if(near(host,key)){
                    PacketDistributor.sendToPlayer(host,state);
                    requestKey(key,room,t);
                }
            }
            return;
        }
        var active=subscribed.get(id);
        var budget=active==null?null:active.get(key);
        if(budget==null||!budget.allow(t,Set.of("start","back","follow").contains(p.action)))return;
        if(!near(player,key)||!Hardware.isComputer(Hardware.loadedState(key.level,p.pc)))return;
        var room=rooms.get(key);
        if(room==null||room.version!=p.version)return;
        var clock=room.clock;
        boolean wasWaiting=clock.waiting();
        switch(p.action){
            case "clock" -> {
                if(!room.watching.contains(id)||room.link.isEmpty()||p.text.length()>4)return;
                int ms;
                try{ms=Integer.parseInt(p.text);}catch(NumberFormatException ignored){return;}
                var prev=room.demands.get(id);
                if(prev!=null&&t-prev.time()<85)return;
                int reserve=room.buffer(id,ms,t);
                PacketDistributor.sendToPlayer(player,new Timing(p.pc,room.version,p.value,now(),reserve));
                return;
            }
            case "pulse" -> {
                if(id.equals(room.controller))room.pulse=t;
                return;
            }
            case "standby" -> {
                if(!player.isSpectator()&&!id.equals(room.controller)&&!room.unavailable.contains(id)&&
                        room.watching.contains(id)&&!room.link.isEmpty()){
                    room.backups.put(id,t);
                    if(room.controller==null&&connected(key))handover(key,room,t);
                }
                return;
            }
            case "keyframe" -> {
                if(!id.equals(room.controller)&&room.watching.contains(id))requestKey(key,room,t);
                return;
            }
            case "start","follow" -> {
                if(player.isSpectator()||!connected(key))return;
                boolean follow=p.action.equals("follow");
                if(follow&&!id.equals(room.controller))return;
                var url=Links.normalize(p.text);
                if(url.isEmpty())return;
                boolean movie=Links.movie(url)||(follow&&p.value==1&&!Links.youtube(url));
                if(follow&&url.equals(room.link)&&movie==room.video)return;
                room.replace(++serial,url,id,t,movie,true);
            }
            case "back" -> {
                if(player.isSpectator()||!connected(key))return;
                var prev=room.history.pollLast();
                String url=prev==null?Links.HOME:prev.url();
                room.replace(++serial,url,id,t,Links.movie(url),false);
                if(prev!=null)room.scroll=prev.scroll();
            }
            case "take" -> {
                if(player.isSpectator()||room.link.isEmpty()||!connected(key))return;
                if(room.controller!=null)clock.remove(room.controller,t);
                room.version=++serial;
                room.unavailable.clear();
                room.control(id);
            }
            case "view" -> {
                if(player.isSpectator()||!id.equals(room.controller)||room.link.isEmpty()||t-room.lastPointer<75)return;
                room.scroll=Math.clamp(p.value,0,10000);
                room.lastPointer=t;
                return;
            }
            case "recover" -> {
                if(!id.equals(room.controller)||!room.video||player.isSpectator())return;
                boolean resume=room.starting||!clock.paused();
                long here=clock.position(t);
                clock.command(id,"pause",0,t);
                // Ignore stale reports after a manual seek. Never advance on failure.
                if(resume && p.value>0 && p.value<=here && here-p.value<=2000)
                    clock.command(id,"seek",p.value,t);
                room.starting=resume;
                room.recovering=resume;
                room.pulse=t;
                room.backupDeadline=resume?t+15000:0;
            }
            case "report" -> {
                if(!room.video||!id.equals(room.controller))return;
                room.pulse=t;
                if(room.backupDeadline!=0&&p.text.equals("ad"))room.backupDeadline=t+15000;
                if(room.starting && p.text.equals("ok")){
                    if(room.recovering&&Math.abs(clock.position(t)-p.value)>450)return;
                    room.recovering=false;
                    room.backupDeadline=0;
                    clock.command(id,"play",0,t);room.starting=false;
                }else {
                    if(p.text.equals("end")){
                        if(room.starting && p.value>0 && p.value<=clock.position(t)+60){
                            room.starting=false;room.backupDeadline=0;
                            clock.command(id,"seek",p.value,t);
                            room.send(key.level,t);
                            return;
                        }
                        clock.remove(id,t);
                        // Delayed reports from before a seek must not finish the new position.
                        if(!clock.paused() && !clock.waiting() && p.value>0 &&
                                Math.abs(clock.position(t)-p.value)<1800 && p.value<=Integer.MAX_VALUE*1000L){
                            clock.command(id,"pause",0,t);
                            clock.command(id,"seek",p.value,t);
                            room.send(key.level,t);
                        }
                        return;
                    }
                    else clock.report(id,p.text,p.value,t);
                    if(wasWaiting==clock.waiting())return;
                }
            }
            case "play","pause","seek","ad","ready","skipwait","stop" -> {
                if(player.isSpectator()||!room.watching.contains(id)||!connected(key))return;
                if(p.action.equals("stop"))room.replace(++serial,"",id,t,false,false);
                else {
                    if(!room.video)return;
                    if(p.action.equals("pause")||p.action.equals("play"))room.starting=false;
                    clock.command(id,p.action,p.value,t);
                }
            }
            default -> {return;}
        }
        room.send(key.level,t);
    }
    private void tick(ServerTickEvent.Post event){
        long t=now();
        var players=event.getServer().getPlayerList();
        for(var it=rooms.entrySet().iterator();it.hasNext();){
            var pair=it.next();var key=pair.getKey();var room=pair.getValue();
            if(room.members.isEmpty() && (room.link.isEmpty()||t-room.emptySince>=600000)){it.remove();continue;}
            if(room.keyPending&&t-room.lastKey>=500)requestKey(key,room,t);
            if(t-room.lastTick<400)continue;
            room.lastTick=t;
            var block=Hardware.loadedState(key.level,key.pc);
            if(block!=null && !Hardware.isComputer(block)){
                forget(key,room);it.remove();continue;
            }
            if(block!=null&&room.controller!=null&&!room.link.isEmpty()&&t-room.lastDiscovery>=750){
                room.lastDiscovery=t;
                if(connected(key)){
                    var sources=speakers(key);
                    var offer=new Nearby(key.pc);
                    for(var candidate:key.level.players()){
                        if(!room.members.contains(candidate.getUUID())&&candidate.isAlive()
                                &&inEarshot(candidate,sources))
                            PacketDistributor.sendToPlayer(candidate,offer);
                    }
                }
            }
            if(room.members.isEmpty())continue;
            for(var id:List.copyOf(room.members))
                if(!near(players.getPlayer(id),key))leave(id,key,t);
            boolean expired=room.starting&&room.backupDeadline!=0&&t>=room.backupDeadline;
            if(room.controller!=null&&!room.link.isEmpty()&&
                    (expired||room.watching.size()>1&&t-room.pulse>=LEASE_MS)&&connected(key)){
                // A failed replacement must not be re-elected on the next heartbeat.
                room.unavailable.add(room.controller);
                handover(key,room,t);
            }
            room.clock.tick(t);
            if(t-room.lastSent>=380)room.send(key.level,t);
        }
    }
}
