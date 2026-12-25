package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import java.util.ArrayList;
import java.util.Locale;
import net.minecraft.client.InputType;
import org.lwjgl.sdl.SDLMouse;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import static com.mojang.blaze3d.platform.InputConstants.*;

final class ConsoleScreen extends Screen {
    private static final int PAPER=0xffeef6ff, MUTED=0xffa7bdd3, MINT=0xff71e5c4, DARK=0xff09262b;
    private static final int BASE=0xff101c2c, KEY=0xff263c54, HOVER=0xff395977, RED=0xffffaba7;
    private enum Drag { NONE, VOLUME, TIME }
    private record Hit(int x,int y,int w,int h,Runnable fn) {
        boolean has(double u,double v){return u>=x&&u<x+w&&v>=y&&v<y+h;}
    }
    private record Track(int left,int right,int y) {
        boolean has(double a,double b){return a>=left-4&&a<=right+4&&Math.abs(b-y)<=7;}
        double fraction(double x){return Math.clamp((x-left)/Math.max(1,right-left),0,1);}
    }

    final Playback client;
    private final ArrayList<Hit> hits=new ArrayList<>();
    private EditBox address;
    private int x,y,w,h,mx,my,px,py,pw,ph,left,right,bottom,nav,searchStart,searchEnd;
    private Browser heldPage;
    private boolean typing,full,compact,narrow,overPage;
    private long typingVersion;
    private long showControlsUntil, pointerFrames;
    private Drag drag=Drag.NONE;
    private Track volumeTrack,timeTrack;
    private long seekPreview;

    ConsoleScreen(Playback client){
        super(Component.literal("KinoCraft"));
        this.client=client;
    }
    @Override public boolean isPauseScreen(){return false;}
    @Override public void extractBackground(GuiGraphicsExtractor g){}
    private void focusBrowser(boolean active){
        if(typing==active)return;
        typing=active;
        if(active&&client.state!=null)typingVersion=client.state.version();
        minecraft.onTextInputFocusChange(this,active);
    }
    @Override public boolean isInputCaptured(){return typing||super.isInputCaptured();}
    // Tab, selection and navigation keys can hide SDL's cursor before the screen
    // gets the key. Restore it through MouseHandler, keeping its hidden flag in sync.
    private void showPointer(){
        if(minecraft.getLastInputType()!=InputType.MOUSE)minecraft.setLastInputType(InputType.MOUSE);
        // A focus change can leave SDL hidden even with InputType.MOUSE.
        // Leave capture to Minecraft as soon as the console is no longer on top.
        if(minecraft.gui.screen()!=this)return;
        if(!SDLMouse.SDL_CursorVisible())SDLMouse.SDL_ShowCursor();
    }
    private void checkPointer(){
        if(minecraft.gui.screen()!=this)return;
        if(minecraft.isWindowActive()){
            var mouse=minecraft.mouseHandler;
            if(mouse.isMouseGrabbed())mouse.releaseMouse();
            long handle=minecraft.getWindow().handle();
            if(SDLMouse.SDL_GetWindowRelativeMouseMode(handle))
                SDLMouse.SDL_SetWindowRelativeMouseMode(handle,false);
        }
        showPointer();
    }
    // Local, frame-synchronous hotspot. Never wait for the encoded browser cursor
    // or the OS pointer, which can disappear while typing. The centre stays clear.
    private void pointer(GuiGraphicsExtractor g){
        if(mx<0||my<0||mx>=width||my>=height||minecraft.gui.screen()!=this)return;
        // Draw even when fullscreen controls fade, SDL reports a visible but
        // invisible hardware pointer, or the cursor crosses into the toolbar.
        pointerFrames++;
        g.nextStratum();
        for(int dx:new int[]{-1,1})for(int dy:new int[]{-1,1}){
            int a=mx+dx*4,b=my+dy*4;
            int x0=Math.min(a,a-2*dx),y0=Math.min(b,b-2*dy);
            g.fill(x0-1,b-1,x0+4,b+2,0xd8091722);
            g.fill(a-1,y0-1,a+2,y0+4,0xd8091722);
            g.fill(x0,b,x0+3,b+1,MINT);
            g.fill(a,y0,a+1,y0+3,MINT);
        }
    }
    private void releasePage(){
        if(heldPage!=null)heldPage.send("up");
        heldPage=null;
    }
    private void leavePage(){
        releasePage();
        if(overPage&&client.browser!=null&&!client.browser.remote)client.browser.send("leave");
        overPage=false;
    }
    @Override public void removed(){
        leavePage();
        showPointer();
        focusBrowser(false);
        client.owner.volumes.save();
        super.removed();
    }
    @Override public void tick(){
        checkPointer();
        if(typing && (client.browser==null||client.browser.remote||!client.keyboard||client.state==null||
                client.state.version()!=typingVersion))focusBrowser(false);
        if(!client.keyboard && address.isFocused())clearFocus();
        showFull(client.browser!=null && client.browser.fullscreen);
    }
    @Override protected void init(){
        leavePage();
        showPointer();
        focusBrowser(false);
        drag=Drag.NONE;
        w=Math.min(width-12,Math.clamp((height-128)*16/9+18,490,840));
        h=Math.min(height-8,(w-18)*9/16+126);
        x=(width-w)/2;y=(height-h)/2;
        compact=h<295;
        narrow=w<436;
        left=x+(narrow?6:9);right=x+w-(narrow?6:9);bottom=y+h;
        nav=y+(compact?22:26);
        searchStart=left+(narrow?75:153);
        searchEnd=right-(narrow?40:56);
        String old=address==null?"":address.getValue();
        address=addWidget(new EditBox(font,searchStart+16,nav+(compact?4:5),
                Math.max(12,searchEnd-searchStart-34),11,Component.literal(I18n.get("kinocraft.ui.search"))));
        address.setBordered(false);
        address.setTextShadow(false);
        address.setTextColor(PAPER);
        address.setMaxLength(1024);
        address.setHint(Component.literal(I18n.get("kinocraft.ui.search")).withColor(0xa6bdd5));
        address.setValue(old);
    }

    private void text(GuiGraphicsExtractor g,String s,int x,int y,int max,int color){
        if(max<=0)return;
        if(font.width(s)>max)s=font.plainSubstrByWidth(s,Math.max(0,max-font.width("…")))+"…";
        g.text(font,s,x,y,color,false);
    }
    private void hint(GuiGraphicsExtractor g,String label){
        g.setTooltipForNextFrame(Component.literal(label),mx,my);
    }
    private static void plate(GuiGraphicsExtractor g,int a,int b,int width,int height,int color){
        g.fill(a+1,b,a+width-1,b+height,color);
        g.fill(a,b+1,a+1,b+height-1,color);
        g.fill(a+width-1,b+1,a+width,b+height-1,color);
    }
    private void button(GuiGraphicsExtractor g,int a,int b,int width,int height,String label,
                        int color,int ink,String help,Runnable fn){
        Hit hit=new Hit(a,b,width,height,fn);
        if(fn!=null)hits.add(hit);
        boolean over=fn!=null&&hit.has(mx,my);
        int face=fn==null?0xff1a2a3c:!over?color:color==MINT?0xffa4f6df:ink==RED?0xff633040:HOVER;
        plate(g,a,b,width,height,face);
        if(over&&help!=null)hint(g,help);
        String fit=font.plainSubstrByWidth(label,width-3);
        g.text(font,fit,a+(width-font.width(fit))/2,b+(height-8)/2,fn==null?0xff798da2:ink,false);
    }
    private void key(GuiGraphicsExtractor g,int a,int b,int width,int height,String label,String help,Runnable fn){
        button(g,a,b,width,height,label,KEY,PAPER,help,fn);
    }
    private static String stamp(long time){
        long n=Math.max(0,time)/1000;
        return n>=3600?String.format(Locale.ROOT,"%d:%02d:%02d",n/3600,n/60%60,n%60)
                      :String.format(Locale.ROOT,"%02d:%02d",n/60,n%60);
    }

    private void showFull(boolean value){
        if(full==value)return;
        leavePage();
        showPointer();
        focusBrowser(false);
        clearFocus();
        full=value;
        hits.clear();
        drag=Drag.NONE;
        volumeTrack=timeTrack=null;
        pw=ph=0;
        showControlsUntil=System.nanoTime()+2_000_000_000L;
    }
    private void toggleFull(){
        Browser web=client.browser;
        if(web==null)return;
        boolean next=!full;
        web.fullscreen=next;
        web.send(next?"fullscreen 1":"fullscreen 0");
        showFull(next);
    }
    private void video(GuiGraphicsExtractor g,Browser web,int start,int top,int end,int base){
        g.fill(start,top,end,base,0xff040a12);
        double scale=Math.min((end-start)/16.0,(base-top)/9.0);
        pw=(int)Math.round(16*scale);
        ph=(int)Math.round(9*scale);
        px=(start+end-pw)/2;py=(top+base-ph)/2;
        if(web!=null&&web.texture!=null){
            var tex=web.texture;
            g.blit(tex.textureView(),tex.sampler(),px,py,px+pw,py+ph,0,1,0,1);
        }else{
            String msg=client.label();
            int available=end-start-20;
            text(g,msg,(start+end-Math.min(available,font.width(msg)))/2,(top+base)/2-4,available,MUTED);
        }
        if(typing)g.outline(px,py,pw,ph,MINT);
    }
    private void drawFull(GuiGraphicsExtractor g,Browser web){
        video(g,web,0,0,width,height);
        if(my<=29||System.nanoTime()<showControlsUntil){
            if(client.state!=null&&client.isVideo())
                key(g,6,6,55,18,client.state.paused()?I18n.get("kinocraft.ui.play"):I18n.get("kinocraft.ui.pause"),null,client::togglePause);
            key(g,width-145,6,53,18,I18n.get("kinocraft.ui.world"),null,this::onClose);
            button(g,width-89,6,83,18,I18n.get("kinocraft.ui.escape"),MINT,DARK,null,this::toggleFull);
        }
    }

    private void header(GuiGraphicsExtractor g,Browser web){
        int top=y+(compact?3:4),height=compact?16:18,base=top+(height-8)/2;
        int info=left;
        if(!narrow){
            g.fill(left,base+2,left+3,base+8,0xffff8169);
            g.fill(left+5,base-1,left+8,base+8,0xffffc461);
            g.fill(left+10,base+1,left+13,base+8,MINT);
            text(g,"KINOCRAFT",left+18,base,60,PAPER);
            g.fill(left+78,base-2,left+79,base+10,0xff38506a);
            info=left+88;
        }
        int expand=right-102;
        int off=expand-(narrow?55:89);
        key(g,off,top,expand-off-3,height,narrow?I18n.get("kinocraft.ui.off"):I18n.get("kinocraft.ui.disable"),
                I18n.get("kinocraft.ui.disable_hint"),client.owner::disable);
        String publicLabel=narrow?I18n.get("kinocraft.ui.public_short"):I18n.get("kinocraft.ui.public");
        text(g,publicLabel,info,base,off-info-4,MINT);
        if(client.state!=null){
            String viewers=I18n.get("kinocraft.ui.viewers")+client.state.viewers();
            int at=off-font.width(viewers)-10;
            if(at>info+font.width(publicLabel)+10)text(g,viewers,at,base,off-at,MUTED);
        }
        key(g,expand,top,81,height,I18n.get("kinocraft.ui.full"),I18n.get("kinocraft.ui.expand"),web==null?null:this::toggleFull);
        button(g,right-18,top,18,height,"×",KEY,RED,I18n.get("kinocraft.ui.close"),this::onClose);
    }

    // Pixel icons keep the three navigation controls distinct on the 320-wide GUI.
    private void navIcon(GuiGraphicsExtractor g,int which,int cx,int cy,int color){
        if(which==0){
            g.fill(cx-4,cy,cx+6,cy+1,color);
            for(int i=0;i<5;i++){
                g.fill(cx-5+i,cy-i,cx-3+i,cy-i+1,color);
                g.fill(cx-5+i,cy+i,cx-3+i,cy+i+1,color);
            }
        }else if(which==1){
            for(int i=0;i<6;i++)g.fill(cx-i,cy-5+i,cx+i+1,cy-4+i,color);
            g.fill(cx-4,cy+1,cx+5,cy+2,color);
            g.fill(cx-4,cy+2,cx-1,cy+5,color);
            g.fill(cx+2,cy+2,cx+5,cy+5,color);
        }else{
            g.fill(cx-3,cy-4,cx+3,cy-3,color);
            g.fill(cx-4,cy-3,cx-3,cy+4,color);
            g.fill(cx-3,cy+4,cx+4,cy+5,color);
            g.fill(cx+4,cy+1,cx+5,cy+4,color);
            for(int i=0;i<4;i++)g.fill(cx+4-i,cy-5+i,cx+5,cy-4+i,color);
        }
    }
    private void navigation(GuiGraphicsExtractor g){
        int nh=compact?16:18,cy=nav+nh/2;
        if(narrow){
            String[] labels={I18n.get("kinocraft.ui.back"),I18n.get("kinocraft.ui.home"),I18n.get("kinocraft.ui.refresh")};
            Runnable[] actions={client::back,client::openHome,client::reload};
            for(int i=0;i<3;i++){
                key(g,left+25*i,nav,22,nh,"",labels[i],actions[i]);
                navIcon(g,i,left+25*i+11,cy,PAPER);
            }
        }else{
            key(g,left,nav,43,nh,I18n.get("kinocraft.ui.back"),I18n.get("kinocraft.ui.go_back"),client::back);
            key(g,left+46,nav,44,nh,I18n.get("kinocraft.ui.home"),I18n.get("kinocraft.ui.youtube"),client::openHome);
            key(g,left+93,nav,57,nh,I18n.get("kinocraft.ui.refresh"),I18n.get("kinocraft.ui.reload"),client::reload);
        }
        plate(g,searchStart,nav,searchEnd-searchStart,nh,address.isFocused()?0xff102f37:0xff081321);
        g.outline(searchStart,nav,searchEnd-searchStart,nh,address.isFocused()?MINT:0xff37516b);
        g.outline(searchStart+5,cy-4,6,6,MUTED);
        for(int i=0;i<3;i++)g.fill(searchStart+10+i,cy+1+i,searchStart+12+i,cy+2+i,MUTED);
        address.extractRenderState(g);
        Hit submit=new Hit(searchEnd-17,nav,17,nh,this::submit);
        hits.add(submit);
        navIcon(g,0,searchEnd-9,cy+1,submit.has(mx,my)?PAPER:MINT);
        g.fill(searchEnd-5,cy-4,searchEnd-4,cy+1,submit.has(mx,my)?PAPER:MINT);
        if(submit.has(mx,my))hint(g,I18n.get("kinocraft.ui.open"));
        key(g,searchEnd+3,nav,right-searchEnd-3,nh,I18n.get("kinocraft.ui.test"),I18n.get("kinocraft.ui.test_hint"),()->client.navigate("demo"));
    }
    private void submit(){
        String value=address.getValue().strip();
        if(value.isEmpty())return;
        if(!client.tryNavigate(value)){
            setFocused(address);
            return;
        }
        clearFocus();
        address.setValue("");
    }

    private void track(GuiGraphicsExtractor g,Track track,double position,boolean grabbed){
        boolean hot=grabbed||track.has(mx,my);
        int a=track.left,b=track.right,cy=track.y;
        int knob=a+(int)Math.round((b-a)*Math.clamp(position,0,1));
        g.fill(a,cy-2,b,cy+2,hot?0xff516c86:0xff344b64);
        if(knob>a)g.fill(a,cy-2,knob,cy+2,MINT);
        int radius=hot?3:2;
        plate(g,knob-radius,cy-radius-2,2*radius+1,2*radius+5,grabbed?0xffffd18b:PAPER);
    }
    private void progress(GuiGraphicsExtractor g,Browser web,boolean video){
        int cy=bottom-(compact?56:64);
        String status=client.label();
        if(web!=null&&web.remote&&over(mx,my)&&!client.waiting())status=I18n.get("kinocraft.ui.take_to_type");
        else if(typing&&!client.waiting())status=I18n.get("kinocraft.ui.typing");
        else if(!video&&web!=null&&client.state!=null&&client.notice.isBlank()&&web.problem.isBlank()
                &&!"private".equals(web.status)&&!"error".equals(web.status)&&minecraft.level!=null){
            var driver=minecraft.level.getEntity(client.state.driver());
            if(driver instanceof Player player)status=player==minecraft.player?I18n.get("kinocraft.ui.mine"):I18n.get("kinocraft.ui.driver")+player.getName().getString();
        }
        long duration=web==null?0:web.duration;
        if(!video||duration<=0){
            text(g,status,left,cy-4,right-left,MUTED);
            if(!narrow&&!typing&&font.width(status)<right-left-153){
                String shortcut=I18n.get("kinocraft.ui.shortcut");
                text(g,shortcut,right-font.width(shortcut),cy-4,150,MUTED);
            }
            return;
        }
        long position=drag==Drag.TIME?seekPreview:client.time();
        String elapsed=stamp(position),end=stamp(duration);
        int statusWidth=Math.min(font.width(status),narrow?0:Math.min(171,(right-left)/3));
        int endX=right-(statusWidth>0?statusWidth+13:0)-font.width(end);
        text(g,elapsed,left,cy-4,65,PAPER);
        text(g,end,endX,cy-4,65,MUTED);
        timeTrack=new Track(left+font.width(elapsed)+10,endX-10,cy);
        track(g,timeTrack,position/(double)duration,drag==Drag.TIME);
        if(statusWidth>0){
            text(g,status,right-statusWidth,cy-4,statusWidth,client.waiting()?0xffffcd86:MUTED);
            if(mx>=right-statusWidth&&mx<=right&&Math.abs(my-cy)<=7&&font.width(status)>statusWidth)hint(g,status);
        }
        if(timeTrack.has(mx,my)||drag==Drag.TIME)hint(g,stamp(Math.round(duration*timeTrack.fraction(mx))));
    }
    private void transport(GuiGraphicsExtractor g,boolean video){
        int top=bottom-(compact?48:55),height=compact?21:24,cy=top+height/2;
        int skip=narrow?34:44,play=narrow?57:77;
        boolean ended=video&&"end".equals(client.browser.status);
        boolean paused=video&&client.state.paused();
        String label=ended?I18n.get("kinocraft.ui.replay"):paused||!video?I18n.get("kinocraft.ui.play"):I18n.get("kinocraft.ui.pause");
        key(g,left,top,skip,height,"−10",I18n.get("kinocraft.ui.rewind"),video?()->client.seek(client.time()-10000):null);
        button(g,left+skip+3,top,play,height,label,MINT,DARK,null,video?client::togglePause:null);
        key(g,left+skip+play+6,top,skip,height,"+10",I18n.get("kinocraft.ui.forward"),video?()->client.seek(client.time()+10000):null);
        int start=left+2*skip+play+6;
        String soundLabel=I18n.get("kinocraft.ui.volume");
        int trackLeft=narrow?start+22:start+font.width(soundLabel)+12;
        int trackRight=right-(narrow?32:41);
        int volume=client.localVolume();
        if(!narrow)text(g,soundLabel,start+4,cy-4,trackLeft-start-8,MUTED);
        else{
            g.fill(start+6,cy-2,start+9,cy+3,MUTED);
            for(int i=0;i<4;i++)g.fill(start+9+i,cy-2-i,start+10+i,cy+3+i,MUTED);
        }
        volumeTrack=new Track(trackLeft,trackRight,cy);
        track(g,volumeTrack,volume*.01,drag==Drag.VOLUME);
        String percentage=volume+"%";
        text(g,percentage,right-font.width(percentage),cy-4,32,volume>0?MINT:MUTED);
        if(volumeTrack.has(mx,my)||drag==Drag.VOLUME)
            hint(g,I18n.get("kinocraft.ui.my_volume")+(drag==Drag.VOLUME?volume:Math.round(100*volumeTrack.fraction(mx)))+"%");
    }
    private void footer(GuiGraphicsExtractor g,boolean video){
        int top=bottom-(compact?24:27),height=compact?18:20;
        int option=narrow?39:52,start=left+2*(option+3);
        int alt=narrow?52:102,fold=narrow?56:73,stop=narrow?36:48;
        int stopX=right-fold-stop-3;
        if(client.browser!=null&&client.browser.remote){
            button(g,left,top,option,height,I18n.get("kinocraft.ui.take"),MINT,DARK,I18n.get("kinocraft.ui.take_hint"),client::take);
            text(g,narrow?"720p":"720p 60",left+option+6,top+height/2-4,option-1,MUTED);
        }else{
            text(g,narrow?"720p 60":"720p · 60 FPS",left+4,top+height/2-4,start-left-8,MINT);
        }
        boolean ready=client.manual();
        String ad=ready?(narrow?I18n.get("kinocraft.ui.ready_short"):I18n.get("kinocraft.ui.ready")):(narrow?I18n.get("kinocraft.ui.wait_short"):I18n.get("kinocraft.ui.wait"));
        key(g,start,top,alt,height,ad,ready?I18n.get("kinocraft.ui.resume"):I18n.get("kinocraft.ui.wait_hint"),
                video||ready?()->client.command(ready?"ready":"ad",client.browser==null?0:client.browser.position):null);
        if(client.waiting()){
            int at=start+alt+3;
            button(g,at,top,Math.min(70,stopX-at-3),height,I18n.get("kinocraft.ui.skip"),0xff634329,0xffffd598,
                    I18n.get("kinocraft.ui.skip_hint"),()->client.command("skipwait",0));
        }
        button(g,stopX,top,stop,height,I18n.get("kinocraft.ui.stop"),0xff422b38,RED,I18n.get("kinocraft.ui.stop_hint"),
                client.state!=null?()->client.command("stop",0):null);
        key(g,right-fold,top,fold,height,I18n.get("kinocraft.ui.fold"),I18n.get("kinocraft.ui.fold_hint"),this::onClose);
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g){
        checkPointer();
        hits.clear();
        // Keyboard navigation may pass an off-screen sentinel for one frame.
        // Keep the last real point until Minecraft restores the mouse coordinates.
        if(g.mouseX()>=0&&g.mouseY()>=0&&g.mouseX()<width&&g.mouseY()<height){
            mx=g.mouseX();my=g.mouseY();
        }
        volumeTrack=timeTrack=null;
        Browser web=client.browser;
        if(full&&web!=null){drawFull(g,web);pointer(g);return;}
        boolean video=web!=null&&client.state!=null&&client.isVideo();
        g.fill(0,0,width,height,0x99050910);
        g.fill(x-2,y+2,x+w+2,bottom+3,0x9903060a);
        g.fill(x-1,y-1,x+w+1,bottom+1,0xff3b5870);
        g.fill(x,y,x+w,bottom,BASE);
        header(g,web);
        navigation(g);
        video(g,web,left,nav+(compact?19:22),right,bottom-(compact?64:74));
        progress(g,web,video);
        transport(g,video);
        footer(g,video);
        pointer(g);
    }

    private void dragTo(double x){
        if(drag==Drag.VOLUME&&volumeTrack!=null){
            client.localVolume((int)Math.round(100*volumeTrack.fraction(x)));
        }else if(drag==Drag.TIME&&timeTrack!=null&&client.browser!=null){
            seekPreview=Math.round(client.browser.duration*timeTrack.fraction(x));
        }
    }
    private boolean over(double a,double b){
        return client.browser!=null&&pw>0&&ph>0&&a>=px&&a<px+pw&&b>=py&&b<py+ph;
    }
    private String point(double a,double b){return (int)((a-px)*10000/pw)+" "+(int)((b-py)*10000/ph);}
    @Override public boolean mouseClicked(MouseButtonEvent e,boolean twice){
        showPointer();
        if(!over(e.x(),e.y()))leavePage();
        if(!e.isLeftMouse()){
            if(!typing&&!address.isFocused()){
                if(client.owner.expand.matchesMouse(e)&&expandModifierActive())toggleFull();
                else if(client.owner.panelPause.matchesMouse(e)&&panelModifierActive()&&client.isVideo())client.togglePause();
                else if(client.owner.remote.matchesMouse(e)&&remoteModifierActive())onClose();
                else if(e.isMouse4())client.back();
            }
            return true;
        }
        focusBrowser(false);
        drag=Drag.NONE;
        if(!full&&e.x()>=searchStart&&e.x()<searchEnd-17&&e.y()>=nav&&e.y()<nav+(compact?16:18)){
            if(!client.keyboard){client.notice=I18n.get("kinocraft.ui.keyboard");return true;}
            setFocused(address);
            if(address.isMouseOver(e.x(),e.y()))address.mouseClicked(e,twice);
            return true;
        }
        clearFocus();
        for(var hit:hits)if(hit.has(e.x(),e.y())){hit.fn.run();return true;}
        if(volumeTrack!=null&&volumeTrack.has(e.x(),e.y())&&client.state!=null){
            drag=Drag.VOLUME;dragTo(e.x());return true;
        }
        if(timeTrack!=null&&timeTrack.has(e.x(),e.y())){
            drag=Drag.TIME;dragTo(e.x());return true;
        }
        if(over(e.x(),e.y())&&client.mouse){
            overPage=!client.browser.remote;
            focusBrowser(client.keyboard&&!client.browser.remote);
            releasePage();
            if(!client.browser.remote)heldPage=client.browser;
            client.browseClick(point(e.x(),e.y()));
        }
        return true;
    }
    @Override public boolean mouseDragged(MouseButtonEvent e,double dx,double dy){
        if(heldPage!=null){pageDrag(e);return true;}
        if(drag!=Drag.NONE){dragTo(e.x());return true;}
        if(!full&&address.isFocused())return address.mouseDragged(e,dx,dy);
        return super.mouseDragged(e,dx,dy);
    }
    private void pageDrag(MouseButtonEvent e){
        if(pw>0&&ph>0)heldPage.send("move "+point(Math.clamp(e.x(),px,px+pw-1),Math.clamp(e.y(),py,py+ph-1)));
    }
    @Override public boolean mouseReleased(MouseButtonEvent e){
        if(e.isLeftMouse()&&heldPage!=null){pageDrag(e);releasePage();return true;}
        if(e.isLeftMouse()&&drag!=Drag.NONE){
            dragTo(e.x());
            if(drag==Drag.TIME&&client.isVideo())client.seek(seekPreview);
            drag=Drag.NONE;
            return true;
        }
        return super.mouseReleased(e);
    }
    @Override public void mouseMoved(double a,double b){
        showPointer();
        if(full)showControlsUntil=System.nanoTime()+1_800_000_000L;
        if(drag!=Drag.NONE||heldPage!=null)return;
        if(client.mouse&&over(a,b)&&!client.browser.remote){
            if(full)for(var hit:hits)if(hit.has(a,b)){leavePage();return;}
            overPage=true;
            client.browseMove(point(a,b));
        }else leavePage();
    }
    @Override public boolean mouseScrolled(double a,double b,double dx,double dy){
        if(client.mouse&&over(a,b)&&!client.browser.remote){
            overPage=true;
            client.browseWheel(point(a,b),(int)(-dy*140));
        }
        return true;
    }
    @Override public boolean charTyped(CharacterEvent e){
        showPointer();
        if(typing&&client.browser!=null){
            if(e.isAllowedChatCharacter())client.browseText(e.codepointAsString());
            return true;
        }
        return super.charTyped(e);
    }
    private boolean expandModifierActive(){
        return client.owner.expand.getKeyModifier().isActive(client.owner.expand.getKeyConflictContext());
    }
    private boolean panelModifierActive(){
        return client.owner.panelPause.getKeyModifier().isActive(client.owner.panelPause.getKeyConflictContext());
    }
    private boolean remoteModifierActive(){
        return client.owner.remote.getKeyModifier().isActive(KeyConflictContext.GUI);
    }
    @Override public boolean keyReleased(KeyEvent e){
        // KeyboardHandler changes input type on release too, including Tab.
        showPointer();
        return super.keyReleased(e);
    }
    @Override public boolean keyPressed(KeyEvent e){
        showPointer();
        if(e.key()==KEY_ESCAPE){
            if(!e.repeat()){if(full)toggleFull();else onClose();}
            return true;
        }
        if(!full&&client.keyboard&&e.key()==KEY_L&&(e.modifiers()&MOD_CONTROL)!=0){
            focusBrowser(false);
            setFocused(address);
            address.moveCursorToEnd(false);
            address.setHighlightPos(0);
            return true;
        }
        if(!typing&&!address.isFocused()&&client.owner.remote.matches(e)&&remoteModifierActive()){
            if(!e.repeat())onClose();
            return true;
        }
        if(!typing&&!address.isFocused()&&client.browser!=null&&client.owner.expand.matches(e)&&expandModifierActive()){
            if(!e.repeat())toggleFull();
            return true;
        }
        if(typing&&client.browser!=null){
            int key=switch(e.key()){
                case KEY_BACKSPACE->8;case KEY_RETURN,KEY_NUMPADENTER->13;case KEY_TAB->9;
                case KEY_DELETE->46;case KEY_LEFT->37;case KEY_RIGHT->39;
                case KEY_UP->38;case KEY_DOWN->40;
                case KEY_HOME->36;case KEY_END->35;case KEY_PAGEUP->33;case KEY_PAGEDOWN->34;
                case KEY_A,KEY_C,KEY_X,KEY_Y,KEY_Z -> (e.modifiers()&MOD_CONTROL)==0?0:
                    e.key()==KEY_A?65:e.key()==KEY_C?67:e.key()==KEY_X?88:e.key()==KEY_Y?89:90;
                default->0;
            };
            if(key!=0)client.browseKey(key,((e.modifiers()&MOD_CONTROL)!=0?2:0)|
                    ((e.modifiers()&MOD_SHIFT)!=0?8:0));
            if(e.key()==KEY_V&&(e.modifiers()&MOD_CONTROL)!=0){
                String s=minecraft.keyboardHandler.getClipboard();
                if(!s.isEmpty()&&s.length()<=2048)client.browseText(s);
            }
            return true;
        }
        if((e.key()==KEY_RETURN||e.key()==KEY_NUMPADENTER)&&address.isFocused()){
            if(!e.repeat())submit();
            return true;
        }
        if(!address.isFocused()&&client.owner.panelPause.matches(e)&&panelModifierActive()&&client.isVideo()){
            if(!e.repeat())client.togglePause();
            return true;
        }
        return super.keyPressed(e);
    }
}
