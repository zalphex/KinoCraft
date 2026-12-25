package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.function.Consumer;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ExtractBlockOutlineRenderStateEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.network.event.RegisterClientPayloadHandlersEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.common.NeoForge;
import ru.kinocraft.Hardware;
import ru.kinocraft.KinoCraft;
import static com.mojang.blaze3d.platform.InputConstants.*;

/** Only the last selected computer owns the shortcuts. Playback belongs to each PC. */
@Mod(value="kinocraft",dist=Dist.CLIENT)
public final class KinoClient {
    private final LinkedHashMap<BlockPos,Playback> sessions=new LinkedHashMap<>();
    final LocalVolumes volumes=new LocalVolumes();
    KeyMapping remote;

    KeyMapping panelPause,expand;
    private record Shortcut(KeyMapping key,Consumer<Playback> action) {}
    private final List<Shortcut> shortcuts=new ArrayList<>();
    public KinoClient(IEventBus modBus){
        KinoCraft.onUse=this::use;
        modBus.addListener((RegisterKeyMappingsEvent e)->{
            var group=new KeyMapping.Category(Identifier.parse("kinocraft:remote"));
            e.registerCategory(group);
            e.register(remote=new KeyMapping("key.kinocraft.remote",KEY_K,group));
            remote.setKeyConflictContext(KeyConflictContext.IN_GAME);
            panelPause=new KeyMapping("key.kinocraft.panelpause",KEY_SPACE,group);
            panelPause.setKeyConflictContext(KeyConflictContext.GUI);
            e.register(panelPause);
            expand=new KeyMapping("key.kinocraft.fullscreen",KEY_F,group);
            expand.setKeyConflictContext(KeyConflictContext.GUI);
            e.register(expand);
            bind(e,group,"pause",KEY_NUMPAD5,Playback::togglePause);
            bind(e,group,"rewind",KEY_NUMPAD4,p->p.seek(p.time()-10000));
            bind(e,group,"forward",KEY_NUMPAD6,p->p.seek(p.time()+10000));
            bind(e,group,"quieter",KEY_NUMPAD2,p->p.localVolume(p.localVolume()-10));
            bind(e,group,"louder",KEY_NUMPAD8,p->p.localVolume(p.localVolume()+10));
            bind(e,group,"ad",UNKNOWN.getValue(),p->p.command(p.manual()?"ready":"ad",p.browser.position));
            bind(e,group,"skipwait",UNKNOWN.getValue(),p->{if(p.waiting())p.command("skipwait",0);});
        });
        WallRenderer.init(modBus);
        CableRenderer.init();
        // Keep the panel's hit shape intact for interaction and mining.
        NeoForge.EVENT_BUS.addListener((ExtractBlockOutlineRenderStateEvent event)->{
            if(Hardware.isPanel(event.getBlockState()))event.setCanceled(true);
        });
        NeoForge.EVENT_BUS.addListener((RenderFrameEvent.Pre e)->sessions.values().forEach(Playback::frame));
        modBus.addListener((RegisterClientPayloadHandlersEvent e)->{
            e.register(KinoCraft.State.TYPE,(s,ctx)->{
                var session=sessions.get(s.pc());
                if(session!=null){session.update(s);return;}
                // A chunk reload can drop local playback while the server still
                // considers us subscribed and therefore stops sending Nearby.
                // Recheck local hardware and ask for fresh state before receiving.
                var me=Minecraft.getInstance().player;
                if(me!=null&&s.driver()>=0&&s.driver()!=me.getId()&&!s.link().isEmpty())discover(s.pc());
            });
            e.register(KinoCraft.Timing.TYPE,(reply,ctx)->{
                var playback=sessions.get(reply.pc());
                if(playback!=null)playback.timing(reply);
            });
            e.register(KinoCraft.PageFrame.TYPE,(frame,ctx)->{
                var playback=sessions.get(frame.pc());
                if(playback!=null)playback.receive(frame);
            });
            e.register(KinoCraft.Nearby.TYPE,(offer,ctx)->discover(offer.pc()));
        });
        NeoForge.EVENT_BUS.addListener(this::tick);
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut e)->reset());
    }
    private boolean loaded;
    private void preferences(){
        var mc=Minecraft.getInstance();
        if(loaded||mc.player==null||mc.level==null||mc.getConnection()==null)return;
        var local=mc.getSingleplayerServer();
        var server=mc.getCurrentServer();
        String world=local!=null?"world:"+local.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).toAbsolutePath().normalize()
                :"server:"+(server==null?"unknown":server.ip);
        volumes.load(mc.gameDirectory.toPath().resolve("config/kinocraft/"+mc.getUser().getProfileId()+".properties"),world);
        loaded=true;
    }
    void disable(){
        volumes.disabled(true);
        var mc=Minecraft.getInstance();
        if(mc.gui.screen() instanceof ConsoleScreen)mc.gui.setScreen(null);
        for(var s:sessions.values())s.disconnect();
        sessions.clear();
        hud(I18n.get("kinocraft.ui.turned_off"));
    }
    private void enablePrompt(BlockPos pos){
        var mc=Minecraft.getInstance();
        var level=mc.level;
        mc.gui.setScreen(new net.minecraft.client.gui.screens.ConfirmScreen(yes->{
            mc.gui.setScreen(null);
            if(!yes||mc.level!=level||mc.player==null)return;
            volumes.disabled(false);
            if(pos!=null)use(pos);else hud(I18n.get("kinocraft.ui.turned_on"));
        },Component.literal(I18n.get("kinocraft.ui.ask")),
        Component.literal(I18n.get("kinocraft.ui.confirm")),
        Component.literal(I18n.get("kinocraft.ui.enable")),Component.literal(I18n.get("kinocraft.ui.cancel"))));
    }
    private void reset(){
        loaded=false;
        sessions.values().forEach(Playback::close);
        sessions.clear();
        volumes.clear();
    }
    private void bind(RegisterKeyMappingsEvent event,KeyMapping.Category group,String name,int code,Consumer<Playback> action){
        var key=new KeyMapping("key.kinocraft."+name,code,group);
        key.setKeyConflictContext(KeyConflictContext.IN_GAME);
        event.register(key);
        shortcuts.add(new Shortcut(key,action));
    }
    private void hud(String text){Minecraft.getInstance().gui.hud.setOverlayMessage(Component.literal(text),false);}
    private void discover(BlockPos pc){
        var mc=Minecraft.getInstance();
        preferences();
        if(!loaded||volumes.disabled()||Boolean.getBoolean("kinocraft.noAutoJoin")||mc.level==null||mc.player==null||mc.getConnection()==null
                ||sessions.containsKey(pc)||sessions.size()>=KinoCraft.MAX_SESSIONS
                ||mc.player.position().distanceToSqr(Vec3.atCenterOf(pc))>KinoCraft.RANGE*KinoCraft.RANGE
                ||!Hardware.isComputer(Hardware.loadedState(mc.level,pc)))return;
        var watcher=new Playback(this,mc.level,pc);
        if(watcher.join())sessions.putFirst(pc,watcher);
    }
    private void use(BlockPos pos){
        var mc=Minecraft.getInstance();
        if(mc.level==null||mc.player==null)return;
        if(!sessions.isEmpty()&&sessions.firstEntry().getValue().level!=mc.level)reset();
        preferences();
        if(!loaded)return;
        if(volumes.disabled()){enablePrompt(pos);return;}
        var target=Hardware.findComputer(mc.level,pos);
        if(target==null){hud(I18n.get("kinocraft.ui.connect"));return;}
        if(mc.player.position().distanceToSqr(Vec3.atCenterOf(target))>KinoCraft.RANGE*KinoCraft.RANGE){
            hud(I18n.get("kinocraft.ui.closer"));return;
        }
        Playback session=sessions.get(target);
        if(session==null){
            if(sessions.size()>=KinoCraft.MAX_SESSIONS){
                hud(I18n.get("kinocraft.ui.limit"));return;
            }
            session=new Playback(this,mc.level,target);
        }
        sessions.putLast(target,session);
        session.open(pos);
    }
    boolean selected(Playback p){return !sessions.isEmpty()&&sessions.lastEntry().getValue()==p;}
    private void tick(ClientTickEvent.Post e){
        var mc=Minecraft.getInstance();
        preferences();volumes.tick();
        var last=sessions.lastEntry();
        var active=last==null?null:last.getValue();
        boolean pressed=remote!=null&&remote.consumeClick();
        if(pressed&&loaded&&volumes.disabled()&&mc.gui.screen()==null)enablePrompt(null);
        for(var shortcut:shortcuts){
            if(shortcut.key.consumeClick() && mc.gui.screen()==null && active!=null && active.level==mc.level &&
                    active.browser!=null && active.state!=null)
                shortcut.action.accept(active);
        }
        for(var it=sessions.values().iterator();it.hasNext();){
            var session=it.next();
            session.tick(pressed&&session==active);
            if(session.closed)it.remove();
        }
    }
}
