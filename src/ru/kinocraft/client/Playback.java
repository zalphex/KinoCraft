package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import java.util.List;
import java.util.ArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import ru.kinocraft.Hardware;
import ru.kinocraft.KinoCraft;
import ru.kinocraft.Links;
import ru.kinocraft.Wiring;
import static ru.kinocraft.KinoCraft.now;

/** Local player and server clock for exactly one computer. */
final class Playback {
    final KinoClient owner;
    final ClientLevel level;
    final BlockPos pc;
    private BlockPos panel;
    boolean closed;
    private final List<BlockPos> speakers=new ArrayList<>();
    private long anchor,lastPacket,lastReport,lastAudio,lastSync,lastMessage,lastScan;
    private String lastStatus="",lastView="";
    private long lastViewAt,lastTake,lastFollow,awaitUntil;
    private boolean canHost,automatic,casting;
    private int gain, lastPan=Integer.MIN_VALUE;
    private double balanceX,balanceZ;
    private int beforeMute=20;
    private long lastPulse;
    private String previousSource="";
    private boolean errorSent;
    private long badSince, retry;
    private int retries, restarts;
    private long restartAt, healthySince;
    private boolean lostProcess;
    private boolean manualAd;
    private long manualPendingUntil;
    boolean keyboard,mouse;
    KinoCraft.State state;
    Browser browser;
    String notice="";
    Playback(KinoClient owner,ClientLevel level,BlockPos pc){
        this.owner=owner;this.level=level;this.pc=pc.immutable();
    }
    private boolean hasConsole(){
        return Minecraft.getInstance().gui.screen() instanceof ConsoleScreen ui && ui.client==this;
    }
    void togglePause(){
        if(browser==null || !isVideo())return;
        boolean ended=browser.status.equals("end");
        if(ended)seek(0);
        command(ended||state.paused()?"play":"pause",0);
    }
    private void hud(String text){Minecraft.getInstance().gui.hud.setOverlayMessage(Component.literal(text),false);}
    boolean join(){
        devices();
        if(panel==null||!mouse||!keyboard||!withinRange(KinoCraft.SOUND_RADIUS))return false;
        automatic=true;
        lastPacket=now();
        awaitUntil=lastPacket+2500;
        send("join",0,"");
        return true;
    }
    void open(BlockPos pos){
        var mc=Minecraft.getInstance();
        if(Hardware.isPanel(Hardware.loadedState(level,pos))){
            for(var tile:Hardware.findPanels(level,pos)){
                if(pc.equals(Wiring.computer(level,tile))){panel=tile;break;}
            }
        }
        devices();
        lastPacket=now();
        canHost=driver()||state==null||state.link().isEmpty();automatic=false;
        send("open",0,"");
        mc.gui.setScreen(new ConsoleScreen(this));
    }
    private void devices(){
        boolean wasReady=keyboard&&mouse&&panel!=null;
        keyboard=mouse=false;
        boolean wasSilent=speakers.isEmpty();
        speakers.clear();
        BlockPos first=null;
        for(var pos:Wiring.links(level,pc)){
            var s=Hardware.loadedState(level,pos);
            if(Hardware.isPanel(s)){
                if(first==null||pos.equals(panel))first=pos;
            }else if(Hardware.isSpeaker(s))speakers.add(pos);
            else if(Hardware.isMouse(s))mouse=true;
            else if(Hardware.isKeyboard(s))keyboard=true;
        }
        if(wasSilent!=speakers.isEmpty())lastAudio=lastSync=0;
        panel=first;
        if(!wasReady&&panel!=null&&mouse&&keyboard)notice="";
        lastScan=now();
    }
    private boolean ready(){
        devices();
        if(panel==null){notice=I18n.get("kinocraft.ui.screen");return false;}
        if(!keyboard||!mouse){notice=!keyboard?I18n.get("kinocraft.ui.keyboard"):I18n.get("kinocraft.ui.mouse");return false;}
        return true;
    }
    private void send(String action,long value,String text){
        if(!closed&&Minecraft.getInstance().getConnection()!=null)
            ClientPacketDistributor.sendToServer(new KinoCraft.Input(pc,action,state==null?0:state.version(),value,text));
    }
    void command(String action,long n){
        if(action.equals("ad")){
            manualAd=true;
            manualPendingUntil=now()+3000;
        }
        if(action.equals("ready")||action.equals("skipwait"))manualAd=false;
        send(action,n,"");
    }
    boolean waiting(){return state!=null && !state.waiting().isBlank();}
    boolean frozen(){return state==null || state.paused()||waiting();}
    boolean manual(){return manualAd;}
    long time(){
        if(state==null)return 0;
        long pos=state.position()+(frozen()?0:Math.max(0,now()-anchor));
        if(browser!=null && browser.shared && browser.duration>0)pos=Math.min(pos,browser.duration);
        return Math.max(0,pos);
    }
    void seek(long value){
        if(!isVideo())return;
        long d=browser==null?0:browser.duration;
        command("seek",Math.clamp(value,0,d>0?d:86_400_000L));
    }
    boolean isVideo(){return state!=null&&state.video();}
    int localVolume(){return owner.volumes.get(level.dimension(),pc);}
    void localVolume(int value){
        if(value>0)beforeMute=value;
        owner.volumes.set(level.dimension(),pc,value);
        lastAudio=lastSync=0;
    }
    private boolean withinRange(int radius){
        var ear=Minecraft.getInstance().player.getEyePosition();
        return speakers.stream().anyMatch(p->ear.distanceToSqr(Vec3.atCenterOf(p))<radius*radius);
    }
    void openHome(){navigate(Links.HOME);}
    void navigate(String input){tryNavigate(input);}
    boolean tryNavigate(String input){
        if(!ready()||state==null)return false;
        String link=Links.input(input);
        if(link.isEmpty()){notice=I18n.get("kinocraft.ui.invalid");return false;}
        notice="";canHost=true;automatic=false;
        send("start",0,link);return true;
    }
    void back(){
        if(state==null)return;
        canHost=true;automatic=false;
        send("back",0,"");
    }
    void reload(){
        restarts=0;restartAt=healthySince=0;lostProcess=false;
        if(state==null||state.link().isEmpty()){openHome();return;}
        if(!driver()){take();return;}
        if(browser==null||!browser.problem.isBlank())launch(state);
        else browser.navigate(state.link(),isVideo(),false);
        lastSync=0;badSince=now();notice="";
    }
    boolean driver(){
        var me=Minecraft.getInstance().player;
        return me!=null && state!=null && me.getId()==state.driver();
    }
    void take(){
        long t=now();
        if(!driver() && t-lastTake>=300){
            canHost=true;automatic=false;
            send("take",0,"");lastTake=t;
        }
        notice="";
    }
    void browseClick(String pos){
        if(browser==null||!mouse)return;
        if(browser.remote){
            if(isVideo())togglePause();
            else notice=I18n.get("kinocraft.ui.take_hint_short");
            return;
        }
        take();browser.send("down "+pos);
    }
    void browseMove(String pos){
        if(browser==null||browser.remote||!mouse)return;
        browser.send("move "+pos);
    }
    void browseWheel(String pos,int dy){
        if(browser==null||browser.remote||!mouse)return;
        take();browser.send("wheel "+pos+" "+dy);
    }
    void browseText(String text){
        if(browser==null||browser.remote||!keyboard||text.isEmpty()||text.length()>2048)return;
        take();browser.send("text "+Browser.encode(text));
    }
    void browseKey(int key,int modifiers){
        if(browser==null||browser.remote||!keyboard)return;
        take();browser.send("key "+key+" "+modifiers);
    }
    private void launch(KinoCraft.State s){
        closeBrowser();
        browser=new Browser(s.link(),s.video(),!driver()||!canHost);
        lastReport=lastScan=lastSync=lastMessage=lastAudio=0;
        gain=0;lastPan=Integer.MIN_VALUE;
        badSince=now();retry=0;retries=0;
        notice=lastStatus=lastView="";
    }
    private void closeBrowser(){
        if(browser!=null)browser.close();
        browser=null;manualAd=casting=false;
    }
    // A spectator must never be told to fetch an arbitrary third-party site.
    // Only offer a known clip, a page we already hosted, or explicit local opt-in.
    private boolean standby(String link){
        return !link.isBlank()&&!Boolean.getBoolean("kinocraft.noStandby")&&
                (link.equals("demo")||link.matches("https://www\\.youtube\\.com/watch\\?v=[a-zA-Z0-9_-]{11}(&t=[0-9]{1,5}s)?")
                 ||link.equals(previousSource)||Boolean.getBoolean("kinocraft.standbyAllSites"));
    }
    void disconnect(){send("leave",0,"");close();}
    void close(){
        closeBrowser();closed=true;
    }
    void update(KinoCraft.State s){
        var mc=Minecraft.getInstance();
        if(!s.pc().equals(pc)||mc.level!=level||mc.player==null||mc.getConnection()==null||closed)return;
        if(!s.link().isEmpty()&&!s.link().equals(Links.normalize(s.link())))return;
        if(state!=null&&s.version()<state.version())return;
        var info=mc.getConnection().getPlayerInfo(mc.player.getUUID());
        long expected=state==null?0:time();
        lastPacket=now();
        anchor=lastPacket-(info==null?0:Math.clamp(info.getLatency()/2,0,500));
        boolean different=state==null||state.version()!=s.version();
        boolean changed=different||state.paused()!=s.paused()||
                !state.waiting().equals(s.waiting())||Math.abs(time()-s.position())>450;
        if(!different&&browser!=null&&browser.stream!=null&&s.video()&&
                (state.paused()!=s.paused()||!state.waiting().equals(s.waiting())||Math.abs(expected-s.position())>1200)){
            // Old compressed frames may still be references. Decode through the
            // discontinuity but cancel their scheduled waits and all queued audio.
            browser.stream.clock.reset();
            browser.clearPictures();
            browser.stream.opus.flush();
            browser.sound.mute();
        }
        if(different&&browser!=null){
            if(driver()&&!browser.remote&&browser.publicPage)previousSource=state.link();
            browser.stopStream();
        }
        boolean promoted=different&&state!=null&&state.link().equals(s.link())&&browser!=null&&browser.remote;
        state=s;
        if(driver()&&promoted&&standby(s.link())){canHost=true;automatic=false;}
        if(browser!=null)awaitUntil=0;
        else if(different)awaitUntil=lastPacket+4000;
        if(!driver()&&different)canHost=false;
        // A periodic snapshot sent just before our wait request can arrive first.
        // Keep the Ready action until the wait is acknowledged or the request expires.
        if(waiting())manualPendingUntil=0;
        else if(lastPacket>=manualPendingUntil)manualAd=false;
        if(changed)lastSync=lastAudio=0;
        boolean remote=!(driver()&&canHost);
        boolean switchSource=browser!=null&&browser.remote!=remote;
        if(different||switchSource){
            restarts=0;restartAt=healthySince=0;lostProcess=false;
            lastPulse=0;errorSent=false;
            notice=lastStatus=lastView="";
            manualAd=false;lastReport=0;badSince=now();retry=0;retries=0;
            if(s.link().isEmpty()){closeBrowser();return;}
            if(!ready())return;
            // Keep the embedded clip isolated. A pending HTTPS redirect can otherwise
            // supersede NavigateToString, leaving the startup clock waiting on the old page.
            if(browser==null||switchSource||!browser.problem.isBlank()||
                    !remote&&(s.link().equals("demo")||browser.url.equals("demo")))launch(s);
            else{
                // Preserve the driver's loaded player after an ordinary click inside the browser.
                boolean keep=driver()&&s.link().equals(Links.normalize(browser.address));
                browser.navigate(s.link(),s.video(),keep);
            }
            if(s.scroll()>0)browser.send("mirror "+s.scroll()+" -1 -1 -");
        }
        ensureStream();
        if(browser!=null&&changed&&s.video()&&frozen()){
            if(browser.stream!=null)browser.stream.opus.flush();
            browser.sound.mute();
        }
    }
    private void broadcastView(long t){
        if(!driver()||state.link().equals("demo")||browser.status.equals("private"))return;
        if(t-lastFollow>=400&&!browser.address.isBlank()&&!browser.status.equals("loading")){
            String page=Links.normalize(browser.address);
            boolean media=browser.status.equals("ok")&&!Links.youtube(page);
            if(!page.isEmpty()&&(!Links.samePage(page,state.link())||(!isVideo()&&media))){
                send("follow",media?1:0,page);
                lastFollow=t;return;
            }
        }
        if(t-lastViewAt<100)return;
        String view=Integer.toString(browser.scroll);
        if(!view.equals(lastView)){send("view",browser.scroll,"");lastView=view;}
        lastViewAt=t;
    }
    private boolean current(Browser target,long version){
        return !closed&&browser==target&&state!=null&&state.version()==version&&
                Minecraft.getInstance().level==level&&Minecraft.getInstance().getConnection()!=null;
    }
    private long stillCheck,seenPictures,lastRepair;
    private int audioSerial;
    void timing(KinoCraft.Timing p){
        if(!closed&&state!=null&&p.version()==state.version()&&browser!=null&&browser.stream!=null)
            browser.stream.clock.reply(p.sent(),p.server(),p.reserve(),now());
    }
    private void ensureStream(){
        var dst=browser;
        if(dst==null)return;
        long version=state.version();
        boolean solo=state.viewers()<2||state.driver()<0;
        if(dst.stream!=null&&dst.stream.local!=solo)dst.stopStream();
        if(solo&&dst.remote)return;
        if(dst.stream==null){
            dst.stream=new VideoPipe(dst,version,solo,frame->{
                if(!current(dst,version)||!driver()||state.viewers()<2)return;
                byte[] data=frame.bytes();
                int count=(data.length+KinoCraft.PART-1)/KinoCraft.PART;
                for(int index=0;index<count;index++){
                    int from=index*KinoCraft.PART;
                    byte[] piece=count==1?data:java.util.Arrays.copyOfRange(data,from,Math.min(data.length,from+KinoCraft.PART));
                    upload(new KinoCraft.PageFrame(pc,version,frame.kind(),frame.position(),frame.duration(),
                            frame.sequence(),frame.time(),index,count,piece,frame.reserve()));
                }
            },voice->{
                if(current(dst,version)&&driver()&&casting&&state.viewers()>1&&
                   !speakers.isEmpty()&&(!frozen()||!state.video()||dst.status.equals("ad")))
                    upload(new KinoCraft.PageFrame(pc,version,"opus",0,0,++audioSerial,voice.stamp(),0,1,voice.data(),voice.reserve()));
            });
        }
        dst.stream.playing=!frozen()||!state.video();
        long t=now();
        if(!solo&&dst.stream.clock.probe(t))
            send("clock",t,Integer.toString(dst.stream.clock.demand(t)));
    }
    private void upload(KinoCraft.PageFrame packet){
        if(packet.valid())ClientPacketDistributor.sendToServer(new KinoCraft.Upload(packet));
    }
    void receive(KinoCraft.PageFrame packet){
        var dst=browser;
        if(dst==null||!current(dst,packet.version())||!packet.valid())return;
        if(packet.kind().equals("idr")){
            if(driver()&&dst.stream!=null)dst.stream.requestKey();
            return;
        }
        if(!dst.remote)return;
        if(packet.kind().equals("still")){
            dst.lastSeen=now();dst.position=packet.position();dst.duration=packet.duration();
            dst.status=KinoCraft.MEDIA_STATE.get(packet.sequence());
        }else if(packet.kind().equals("opus")){
            if(dst.stream!=null&&!speakers.isEmpty()&&(!frozen()||dst.status.equals("ad")||!state.video()))
                dst.stream.opus.offer(packet.data(),packet.captureMs(),
                        dst.stream.clock.due(packet.captureMs(),packet.reserve(),now(),true)-20);
        }else if(dst.stream!=null)dst.stream.accept(packet,
                packet.kind().equals("ad")||(!frozen()&&packet.kind().equals("ok")));
    }
    // Rendering and game ticks have different rates. Upload the newest frame before extraction.
    void frame(){
        if(browser==null||panel==null||level!=Minecraft.getInstance().level)return;
        browser.upload();
        if(browser.texture!=null)browser.display.setScreen(pc,panel,browser.texture,browser.width,browser.height);
    }
    // A vanished WebView is different from a page that is still buffering.
    // Keep the shared position pinned until the replacement player is ready.
    private boolean recover(long t){
        if(browser.remote||!driver())return false;
        if(!browser.terminated && t-browser.lastSeen<15000){
            if("ok".equals(browser.status)||"page".equals(browser.status)){
                if(healthySince==0)healthySince=t;
                if(t-healthySince>=5000)restarts=0;
                lostProcess=false;restartAt=0;
            }else healthySince=0;
            return false;
        }
        healthySince=0;
        if(restartAt==0){
            if(!lostProcess && isVideo())send("recover",browser.position,"");
            lostProcess=true;
            restartAt=t+(300L<<restarts);
            if(browser.stream!=null)browser.stopStream();
            if(state.viewers()>1)upload(new KinoCraft.PageFrame(pc,state.version(),"still",browser.position,
                    browser.duration,KinoCraft.MEDIA_STATE.indexOf("error"),0,0,1,new byte[0]));
        }
        if(restarts>=3){
            notice=I18n.get("kinocraft.ui.retry");
            return true;
        }
        notice=I18n.get("kinocraft.ui.recovering");
        if(t>=restartAt){
            restartAt=0;restarts++;
            launch(state);
            if(state.scroll()>0)browser.send("mirror "+state.scroll()+" -1 -1 -");
            org.slf4j.LoggerFactory.getLogger("KinoCraft").info("WebView restart attempt {}",restarts);
        }
        return true;
    }
    void tick(boolean pressed){
        var mc=Minecraft.getInstance();
        long t=now();
        if(level!=mc.level||mc.player==null||mc.getConnection()==null||
                !mc.player.isAlive()||mc.player.position().distanceToSqr(Vec3.atCenterOf(pc))>KinoCraft.RANGE*KinoCraft.RANGE||
                !Hardware.isComputer(Hardware.loadedState(level,pc))||t-lastPacket>15000){
            send("leave",0,"");close();
            if(hasConsole())mc.gui.setScreen(null);
            return;
        }
        if(t-lastScan>=(browser==null?400:150)){
            devices();
            if(automatic&&!speakers.isEmpty()&&!withinRange(KinoCraft.SOUND_RADIUS+2)){
                send("leave",0,"");close();if(hasConsole())mc.gui.setScreen(null);return;
            }
            if(browser!=null && (panel==null||!mouse||!keyboard)){
                closeBrowser();awaitUntil=t+4000;
                if(hasConsole()){notice=I18n.get("kinocraft.ui.unwired");hud(notice);}
            }
        }
        if(pressed&&mc.gui.screen()==null)
            mc.gui.setScreen(new ConsoleScreen(this));
        if(browser==null){
            if(state!=null&&!state.link().isBlank()&&panel!=null&&mouse&&keyboard&&(hasConsole()||automatic)){
                launch(state);ensureStream();
                if(browser.remote)send("keyframe",0,"");
                return;
            }
            if(t>awaitUntil&&!hasConsole()){send("leave",0,"");close();}
            return;
        }
        if(recover(t))return;
        if(t-lastAudio>=150){
            int next=volume(localVolume());
            if(gain>0&&next==0){
                if(browser.remote&&browser.stream!=null){browser.stream.opus.flush();}
                browser.sound.mute();
            }
            gain=next;lastAudio=t;
        }
        // Orientation changes every tick. Wall ray tests only run on the slower volume scan.
        int pan=StereoField.pan(mc.player.getYRot(),balanceX,balanceZ);
        browser.sound.listen(gain,pan);
        if(!browser.remote&&(lastPan==Integer.MIN_VALUE||Math.abs(lastPan-pan)>=5||pan==0&&lastPan!=0)){
            browser.send("pan "+pan);lastPan=pan;
        }
        ensureStream();
        if(t-lastPulse>=1000&&!mc.player.isSpectator()){
            if(!browser.remote&&driver())send("pulse",0,"");
            else if(browser.remote&&!driver()&&standby(state.link()))send("standby",0,"");
            lastPulse=t;
        }
        if(browser.remote){
            if(browser.stream!=null&&browser.stream.needsRepair(t)&&t-lastRepair>=500){
                send("keyframe",0,"");lastRepair=t;
            }
            return;
        }
        broadcastView(t);
        for(String event;(event=browser.pollControl())!=null;){
            if(!driver()||!browser.publicPage)continue;
            if(event.startsWith("volume=")){
                try{
                    int value=Integer.parseInt(event.substring(7));
                    if(value>=0&&value<=100){localVolume(value);gain=volume(value);}
                }catch(NumberFormatException ignored){}
                continue;
            }
            if(!isVideo())continue;
            switch(event){
                case "toggle" -> togglePause();
                case "mute" -> {
                    if(localVolume()>0){beforeMute=localVolume();localVolume(0);}
                    else localVolume(beforeMute);
                    gain=volume(localVolume());
                }
            }
        }
        if(browser.status.equals("error")&&!errorSent&&state.viewers()>1&&driver()){
            upload(new KinoCraft.PageFrame(pc,state.version(),"still",0,0,
                    KinoCraft.MEDIA_STATE.indexOf("error"),0,0,1,new byte[0]));
            errorSent=true;
        }else if(!browser.status.equals("error"))errorSent=false;
        boolean shareSound=state.viewers()>1&&!speakers.isEmpty();
        if(browser.stream!=null)browser.stream.sharingAudio=shareSound&&driver()&&!browser.stream.local;
        if(casting!=shareSound){
            casting=shareSound;browser.send("cast "+(casting?2:0));
            if(!casting)browser.sound.mute();
            if(browser.stream!=null)browser.stream.opus.flush();
        }
        if(browser.stream!=null&&!browser.stream.local&&driver()&&browser.publicPage&&t-browser.lastSeen<800&&t-stillCheck>=500){
            // Seeking while paused can change buffering state without a single new pixel.
            int status=KinoCraft.MEDIA_STATE.indexOf(browser.status);
            if(seenPictures==browser.stream.frames&&seenPictures!=0&&status>=0)
                upload(new KinoCraft.PageFrame(pc,state.version(),"still",browser.position,browser.duration,status,0,0,1,new byte[0]));
            seenPictures=browser.stream.frames;stillCheck=t;
        }
        if(t-lastSync>=200){
            boolean shared=isVideo();
            boolean console=hasConsole();
            boolean visible=console||browser.display.inView()||state.viewers()>1;
            int rate=!visible?3:shared&&frozen()&&!"ad".equals(browser.status)&&!console?4:60;
            browser.frameRate=rate;
            browser.send("sync "+(shared?1:0)+" "+(shared&&frozen()?1:0)+" "+time()+" "+gain+" "+rate+" "+localVolume());
            lastSync=t;
        }
        if(!isVideo())return;
        String status=t-browser.lastSeen>=5000 || browser.status.equals("loading")&&badSince!=0&&t-badSince>20000?"error":
            t-browser.lastSeen>=1200&&"ok".equals(browser.status)?"buffer":browser.status;
        if(status.equals("ok")||status.equals("end")||status.equals("ad")){
            badSince=retry=0;retries=0;
        }else {
            if(badSince==0)badSince=t;
            if(status.equals("error") && browser.problem.isBlank() && t-badSince>6000 && t>=retry && retries<3){
                retry=t+(10_000L<<retries++);
                if(state.link().equals("demo"))browser.navigate("demo",true,false);
                else browser.send("reload");
            }
        }
        if(t-lastReport>=500 || !status.equals(lastStatus)&&t-lastReport>=150){
            send("report",status.equals("end")?browser.duration:browser.position,status);
            lastReport=t;lastStatus=status;
        }
        if(owner.selected(this) && !(mc.gui.screen() instanceof ConsoleScreen) && t-lastMessage>1400){
            if(waiting()||state.paused()||status.equals("error"))hud(label());
            lastMessage=t;
        }
    }
    String label(){
        if(!notice.isBlank())return notice;
        if(browser!=null&&!browser.problem.isBlank())return browser.problem;
        if(browser!=null&&!browser.streamProblem.isBlank())return browser.streamProblem;
        if(panel==null)return I18n.get("kinocraft.ui.lcd");
        if(!mouse||!keyboard)return !keyboard?I18n.get("kinocraft.ui.keyboard"):I18n.get("kinocraft.ui.mouse");
        if(state==null)return I18n.get("kinocraft.ui.connecting");
        if(browser!=null&&browser.status.equals("private"))return I18n.get("kinocraft.ui.private");
        if(state.driver()<0&&!state.link().isEmpty())return I18n.get("kinocraft.ui.gone");
        if(state.link().isBlank())return I18n.get("kinocraft.ui.idle");
        if(state.driver()<0)return I18n.get("kinocraft.ui.gone");
        if(browser==null)return I18n.get("kinocraft.ui.opening");
        if(!isVideo()){
            if(browser.status.equals("error"))return I18n.get("kinocraft.ui.failed");
            return I18n.get("kinocraft.ui.visible")+state.viewers();
        }
        if(browser.status.equals("ad"))return I18n.get("kinocraft.ui.ad");
        if(waiting())return I18n.get("kinocraft.ui.waiting")+(state.waiting().equals("-")?I18n.get("kinocraft.ui.player"):state.waiting())+" · "+((state.remaining()+999)/1000)+I18n.get("kinocraft.ui.seconds");
        if(browser.status.equals("error")||(!state.paused()&&now()-browser.lastSeen>6000) || !browser.remote&&badSince!=0 && now()-badSince>15000)return I18n.get("kinocraft.ui.unavailable");
        if(state.starting())return I18n.get("kinocraft.ui.loading_video");
        if(state.paused()&&!"end".equals(browser.status))return I18n.get("kinocraft.ui.paused");
        return switch(browser.status){
            case "end"->I18n.get("kinocraft.ui.finished");
            case "buffer","loading"->I18n.get("kinocraft.ui.loading");
            default->speakers.isEmpty()?I18n.get("kinocraft.ui.no_sound"):I18n.get("kinocraft.ui.playing");
        };
    }
    private int volume(int master){
        balanceX=balanceZ=0;
        if(speakers.isEmpty())return 0;
        var ear=Minecraft.getInstance().player.getEyePosition();
        double best=0,total=0;
        for(var p:speakers){
            Vec3 source=Vec3.atCenterOf(p);
            double distance=ear.distanceTo(source);
            if(distance>=KinoCraft.SOUND_RADIUS)continue;
            double level=attenuation(ear,source,distance);
            best=Math.max(best,level);
            // A loud, nearby speaker should dominate. Opposite sources cancel their
            // directions, never their audio. Vertical displacement narrows the stereo image.
            double weight=level*level/Math.max(1,distance);
            double contribution=weight/Math.max(.5,distance);
            balanceX+=(source.x-ear.x)*contribution;
            balanceZ+=(source.z-ear.z)*contribution;
            total+=weight;
        }
        if(total>0){balanceX/=total;balanceZ/=total;}
        double mix=Minecraft.getInstance().options.getFinalSoundSourceVolume(SoundSource.RECORDS);
        return LocalVolumes.gain(master,mix,best);
    }
    private double attenuation(Vec3 ear,Vec3 source,double d){
        double radius=KinoCraft.SOUND_RADIUS;
        double scale=LocalVolumes.distanceGain(d,radius);
        double walls=1.0;
        BlockPos previous=null;
        for(int i=1;i<d*2;i++){
            var hit=BlockPos.containing(ear.lerp(source,i/(d*2)));
            if(hit.equals(previous))continue;
            previous=hit;
            var block=Hardware.loadedState(level,hit);
            if(block!=null&&block.isSolidRender()&&!Hardware.isSpeaker(block)){
                walls*=0.72;
                if(walls<=0.4)break;
            }
        }
        return scale*Math.max(0.4,walls);
    }
}
