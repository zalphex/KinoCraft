package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import com.mojang.blaze3d.platform.NativeImage;
import com.sun.jna.Pointer;
import com.sun.jna.platform.win32.Kernel32;
import com.sun.jna.platform.win32.WinBase;
import com.sun.jna.platform.win32.WinNT;
import java.io.*;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;
import ru.kinocraft.KinoCraft;

/** One RAM-backed RGBA surface per live stream. Direct3D surfaces remain in the native worker. */
final class VideoPipe implements AutoCloseable {
    static final int WIDTH=1280,HEIGHT=720,BYTES=WIDTH*HEIGHT*4;
    record Encoded(int sequence,int time,int reserve,String kind,long position,long duration,byte[] bytes){}
    private record Picture(KinoCraft.PageFrame packet,byte[] data,long due,int epoch){}
    final PlayoutClock clock=new PlayoutClock();
    private volatile long missed,overflow;
    private long lastWarning;
    private void lost(){
        needKey=true;
        missed++;
        long now=KinoCraft.now();
        if(now-lastWarning>10000){
            lastWarning=now;
            LoggerFactory.getLogger("KinoCraft").warn("Stream {} resync: {} gaps, {} decoder overflows",version,missed,overflow);
        }
    }
    private final Browser browser;
    private final Consumer<Encoded> sender;
    final long version;
    final boolean encoding,local;
    final OpusPipe opus;
    private volatile int sequence;
    private int checks;
    private volatile boolean approved;
    private volatile long lastSurface;
    private volatile boolean direct;
    volatile long duplicates,refinements,refinedBytes;
    private final long born=KinoCraft.now();
    boolean needsRepair(long now){return needKey&&(previous!=0||now-born>1700);}
    private final AtomicBoolean key=new AtomicBoolean(true);
    private final AtomicInteger pending=new AtomicInteger();
    private final ArrayBlockingQueue<Picture> inbox=new ArrayBlockingQueue<>(PlayoutClock.MAX_MS*60/1000+32);
    private final Thread worker;
    private volatile Process child;
    private volatile boolean closed;
    volatile String codec="…";
    volatile long frames,bytes;
    // At most one access unit is under assembly. All fragment operations run on the game thread.
    private byte[] fragments;
    private int index,serial,parts,previous;
    private volatile boolean needKey=true;
    // The encoder owns the mapping while busy. No locks are held across I/O.
    private long surface;
    private boolean busy,staged,ready;
    private int stamp,stagedReserve;
    volatile boolean playing,sharingAudio;

    VideoPipe(Browser browser,long version,boolean local,Consumer<Encoded> sender,Consumer<OpusPipe.Voice> sendAudio){
        this.browser=browser;this.version=version;this.sender=sender;
        encoding=!browser.remote;
        this.local=local;
        opus=new OpusPipe(browser,sendAudio,clock);
        worker=Thread.ofPlatform().daemon().name("KinoCraft-"+(encoding?"encode":"decode")).start(this::run);
    }
    void requestKey(){key.set(true);}

    // The browser calls this before handing its local STB allocation to the render thread.
    synchronized void offer(long pixels,boolean movie,long captured){
        if(closed||direct||local||busy||surface==0||!encoding)return;
        MemoryUtil.memCopy(pixels,surface,BYTES);
        stamp=clock.stamp((int)captured);
        stagedReserve=movie&&playing?clock.reserve(captured):0;
        staged=true;
        ready=movie;
        if(ready)notifyAll();
    }
    synchronized void confirm(boolean allowed){
        checks++;approved=allowed;notifyAll();
        if(!allowed){staged=ready=false;key.set(true);}
        else if(staged){ready=true;notifyAll();}
    }
    private void encode(DataInputStream in,DataOutputStream out)throws Exception{

        while(!closed){
            int captured,delay;
            synchronized(this){
                while(!closed&&!ready)wait();
                if(closed)return;
                captured=stamp;delay=stagedReserve;staged=ready=false;busy=true;
            }
            String status=browser.status;
            long position=browser.position,duration=browser.duration;
            out.writeByte(key.getAndSet(false)?1:0);out.flush();
            int size=in.readInt();
            if(size<0||size>KinoCraft.MAX_VIDEO)throw new IOException("Invalid H.264 output length");
            byte[] data=new byte[size];in.readFully(data);
            synchronized(this){busy=false;}
            if(size==0)continue;
            if(closed)return;
            publish(data,captured,delay,status,position,duration);
        }
    }
    private void publish(byte[] data,int captured,int delay,String status,long position,long duration){
            if(closed||pending.get()>=10||status.equals("private")||!browser.publicPage){
                key.set(true);return;
            }
            var packet=new Encoded(++sequence,captured,delay,status,position,duration,data);
            frames++;bytes+=data.length;
            pending.incrementAndGet();
            Minecraft.getInstance().execute(()->{
                try{
                    if(!closed&&browser.stream==this&&browser.publicPage)sender.accept(packet);
                    else key.set(true);
                }finally{pending.decrementAndGet();}
            });
    }
    private static NativeImage raw(long mapping){
        long address=MemoryUtil.nmemAllocChecked(BYTES);
        MemoryUtil.memCopy(mapping,address,BYTES);
        return new NativeImage(NativeImage.Format.RGBA,WIDTH,HEIGHT,false,address);
    }
    private byte[] request(DataInputStream in,DataOutputStream out,int flags,long ptr,long due,int stamp,int reserve)throws Exception{
        out.writeByte(flags);out.flush();
        int result=in.readUnsignedByte();
        int size=in.readInt();
        if(result>2||size<0||size>KinoCraft.MAX_VIDEO)throw new IOException("Invalid surface result");
        byte[] data=new byte[size];in.readFully(data);
        if(result==1){
            lastSurface=KinoCraft.now();
            synchronized(this){
                if(!closed){
                    if(!browser.surfaceMode)browser.surface(true);
                    browser.queue(raw(ptr),due,stamp,reserve);
                }
            }
        }else if(result==2)duplicates++;
        return data;
    }
    private void window(DataInputStream in,DataOutputStream out,long ptr)throws Exception{
        long due=0,start=KinoCraft.now();
        boolean dirty=false;
        int refined=0;
        long lastSent=0;
        while(!closed){
            long now=System.nanoTime();
            while(due>now&&!closed){LockSupport.parkNanos(due-now);now=System.nanoTime();}
            if(closed)return;
            long captureTime=KinoCraft.now();
            int captured=clock.stamp((int)captureTime);
            var state=browser.status;
            long position=browser.position,duration=browser.duration;
            boolean allowed=!local&&browser.publicPage&&KinoCraft.now()-browser.lastSeen<800;
            boolean film=allowed&&(state.equals("ok")||state.equals("ad"));
            int delay=film&&(playing||state.equals("ad"))?clock.reserve(captureTime):0;
            boolean force=film&&key.getAndSet(false);
            long before=lastSurface;
            int fps=Math.clamp(browser.frameRate,3,60);
            byte[] data=request(in,out,2|(film?(force?1:0):4)|(fps<60||(!film&&!local)?16:0),ptr,delay==0?0:captureTime+delay,captured,delay);
            long interval=1_000_000_000L/fps;
            // Throttle new content, not empty wakeups from the Windows frame pool.
            if(lastSurface!=before||fps<60){
                if(due==0||now-due>interval*2)due=now;
                due+=interval;
            }
            if(lastSurface==0){
                key.set(true);
                if(KinoCraft.now()-start>2500)throw new IOException("No WebView surface");
                continue;
            }
            if(local)continue;
            dirty|=before!=lastSurface;
            if(!allowed){key.set(true);continue;}
            if(!film&&(dirty||key.get())){
                // Only forward a non-media page after a subsequent form/privacy check.
                synchronized(this){
                    int serial=checks;
                    while(serial==checks&&!closed&&KinoCraft.now()-browser.lastSeen<800)wait(200);
                    if(closed)return;
                    if(serial==checks||!approved||!browser.publicPage){key.set(true);continue;}
                }
                data=request(in,out,8|(key.getAndSet(false)?1:0),ptr,0,captured,0);
            }else if(film&&data.length==0&&dirty){
                data=request(in,out,8|(key.getAndSet(false)?1:0),ptr,0,captured,0);
            }
            if(data.length>0){
                dirty=false;
                publish(data,captured,delay,state,position,duration);
                lastSent=KinoCraft.now();
            }else if(!film&&sequence!=refined&&state.equals("page")&&!dirty&&
                     KinoCraft.now()-Math.max(lastSurface,lastSent)>900&&approved&&browser.publicPage){
                // Keep the first visible frame responsive. A compact, unchanged page can then
                // replace the preview with exact RGBA. No repeat until the content changes.
                refined=sequence;
                byte[] sharp=StillFrame.pack(MemoryUtil.memByteBuffer(ptr,BYTES),KinoCraft.MAX_VIDEO);
                if(sharp!=null&&browser.publicPage&&!closed){
                    var packet=new Encoded(sequence,captured,0,"sharp",0,0,sharp);
                    Minecraft.getInstance().execute(()->{
                        if(!closed&&browser.stream==this&&browser.publicPage&&sequence==packet.sequence()){
                            sender.accept(packet);refinements++;refinedBytes+=sharp.length;
                        }
                    });
                }
            }
        }
    }
    private static boolean independent(byte[] data){
        // The encoders emit Annex B with inline parameter sets for every IDR.
        boolean sps=false,pps=false;
        for(int i=2;i+1<data.length;i++){
            if(data[i]!=1||data[i-1]!=0||data[i-2]!=0)continue;
            int type=data[i+1]&31;
            if(type==7)sps=true;
            if(type==8)pps=true;
            if(type==5)return sps&&pps;
            if(type==1)return false;
        }
        return false;
    }
    void accept(KinoCraft.PageFrame packet,boolean playing){
        if(closed||encoding||version!=packet.version())return;
        boolean sharp=packet.kind().equals("sharp");
        if(sharp&&(packet.sequence()!=previous||needKey))return;
        if(packet.index()==0){
            if(!sharp&&packet.sequence()!=previous+1){if(previous==0)needKey=true;else lost();}
            index=0;serial=packet.sequence();parts=packet.count();
            fragments=parts>1?new byte[parts*KinoCraft.PART]:null;
        }
        if(serial!=packet.sequence()||index!=packet.index()||parts!=packet.count()){
            fragments=null;lost();return;
        }
        byte[] data=packet.data();
        if(parts>1){
            if(fragments==null)return;
            int start=index++*KinoCraft.PART;
            System.arraycopy(data,0,fragments,start,data.length);
            if(index<parts)return;
            data=java.util.Arrays.copyOf(fragments,start+data.length);
            fragments=null;
        }
        if(sharp){
            if(inbox.size()<2)inbox.offer(new Picture(packet,data,0,clock.generation()));
            return;
        }
        previous=serial;
        if(needKey&&!independent(data))return;
        // Browser pages, paused controls and static refinements stay immediate.
        long due=playing&&packet.reserve()>0?clock.due(packet.captureMs(),packet.reserve(),KinoCraft.now(),false):0;
        var picture=new Picture(packet,data,due,clock.generation());
        if(!inbox.offer(picture)){
            // Preserve a fresh keyframe even when a long stall filled the inbox.
            overflow++;inbox.clear();lost();
            if(!independent(data)||!inbox.offer(picture))return;
        }
        needKey=false;
        bytes+=data.length;
    }
    private void decode(DataInputStream in,DataOutputStream out,long mapping)throws Exception{
        while(!closed){
            Picture item=inbox.take();
            if(item.packet.kind().equals("sharp")){
                if(!inbox.isEmpty()||!StillFrame.unpack(item.data,MemoryUtil.memByteBuffer(mapping,BYTES)))continue;
                synchronized(this){
                    if(!closed&&inbox.isEmpty()){
                        browser.preview(raw(mapping));
                        refinements++;refinedBytes+=item.data.length;
                    }
                }
                continue;
            }
            out.writeInt(item.data.length);out.write(item.data);out.flush();
            int result=in.readUnsignedByte();
            if(result==0)continue;
            if(result!=1&&result!=2)throw new IOException("Invalid decoder response");
            String actual=result==2?"DXVA":"MF decode";
            if(!codec.equals(actual)){
                codec=actual;
                LoggerFactory.getLogger("KinoCraft").info("720p60 {} output confirmed",actual);
            }
            // Decode all references, even when skipping a stale display on a seek.
            // Network bursts do not change playback speed.
            if(item.due!=0)clock.await(item.due,item.epoch);
            if(closed)return;
            if(item.epoch!=clock.generation()||(!inbox.isEmpty()&&item.due!=0&&KinoCraft.now()-item.due>65))continue;
            NativeImage img=raw(mapping);
            frames++;
            synchronized(this){
                if(closed)img.close();
                else browser.present(img,item.packet);
            }
        }
    }
    private void run(){
        Path dir=null;
        WinNT.HANDLE handle=null;
        Pointer map=null;
        try{
            dir=Files.createTempDirectory("KinoCraft-video-");
            Browser.extract(dir,"KinoVideo.exe");
            String name="Local\\KinoCraft-"+UUID.randomUUID();
            var win=Kernel32.INSTANCE;
            handle=win.CreateFileMapping(WinBase.INVALID_HANDLE_VALUE,null,4,0,BYTES,name);
            if(handle==null)throw new IOException("No video mapping");
            map=win.MapViewOfFile(handle,2,0,0,BYTES);
            if(map==null)throw new IOException("Mapping failed");
            long ptr=Pointer.nativeValue(map);
            if(closed)return;
            if(encoding){
                for(int i=0;i<350&&!closed&&browser.window==0;i++)Thread.sleep(10);
            }
            String mode=local?"local":encoding?"encode":"decode";
            if(mode.equals("encode")){
                String forced=System.getProperty("kinocraft.encoder","");
                if(java.util.Set.of("amf","qsv","nvenc","software").contains(forced))mode=forced;
            }
            boolean capture=encoding&&browser.window!=0&&browser.pid()!=0&&!Boolean.getBoolean("kinocraft.compatCapture");
            if(!encoding&&Boolean.getBoolean("kinocraft.softwareDecode"))mode="softdecode";
            for(int attempt=0;!closed;attempt++){
                if(local&&!capture){browser.surface(false);return;}
                try{
                    process(dir,name,ptr,mode,capture);
                    return;
                }catch(Exception error){
                    if(closed)return;
                    if(attempt>=2)throw error;
                    LoggerFactory.getLogger("KinoCraft").warn("Retry {} (direct={}) after {}",mode,capture,error.toString());
                    if(capture){
                        capture=false;
                        synchronized(this){if(!closed)browser.surface(false);}
                    }else if(encoding)mode="software";
                    else{mode="softdecode";inbox.clear();needKey=true;}
                    key.set(true);
                }finally{
                    synchronized(this){surface=0;busy=ready=staged=false;}
                    Process failed=child;
                    if(failed!=null&&failed.isAlive()){
                        try{if(!failed.waitFor(450,TimeUnit.MILLISECONDS))failed.destroyForcibly();}
                        catch(InterruptedException stopped){failed.destroyForcibly();}
                    }
                }
            }
        }catch(Exception|LinkageError e){
            if(!closed){
                LoggerFactory.getLogger("KinoCraft").warn("Video worker",e);
                if(browser.stream==this)browser.streamProblem=I18n.get("kinocraft.ui.codec");
            }
        }finally{
            synchronized(this){surface=0;}
            Process proc=child;
            if(proc!=null&&proc.isAlive()){
                try{proc.getOutputStream().close();if(!proc.waitFor(750,TimeUnit.MILLISECONDS))proc.destroyForcibly();}
                catch(Exception e){proc.destroyForcibly();}
            }
            if(map!=null)Kernel32.INSTANCE.UnmapViewOfFile(map);
            if(handle!=null)Kernel32.INSTANCE.CloseHandle(handle);
            if(dir!=null){Browser.clean(dir.resolve("KinoVideo.exe"));Browser.clean(dir);}
        }
    }
    private void process(Path dir,String name,long ptr,String mode,boolean capture)throws Exception{
        var builder=new ProcessBuilder(dir.resolve("KinoVideo.exe").toString(),mode,name);
        if(capture)builder.command().addAll(java.util.List.of(Long.toString(browser.pid()),Long.toString(browser.window)));
        direct=capture;lastSurface=0;
        Process proc=builder.directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        child=proc;
        if(closed)return;
        try(var in=new DataInputStream(proc.getInputStream());var out=new DataOutputStream(proc.getOutputStream())){
            int backend=in.readUnsignedByte();
            boolean hybrid=backend=='a'||backend=='q'||backend=='n';
            codec=switch(hybrid?backend-32:backend){
                case 'N'->"NVENC";case 'A'->"AMF";case 'Q'->"QSV";case 'L'->"Local";
                case 'D'->"MF decode";case 'X'->"D3D11";case 'S'->"MF";default->throw new IOException("Unknown codec");
            };
            LoggerFactory.getLogger("KinoCraft").info("720p60 {} {} version {}",codec,hybrid?"GPU hybrid":capture?"GPU surface":encoding?"compat":"receiver",version);
            if(capture)window(in,out,ptr);
            else if(encoding){
                synchronized(this){surface=ptr;}
                encode(in,out);
            }else decode(in,out,ptr);
        }
    }
    @Override public synchronized void close(){
        opus.close();
        closed=true;inbox.clear();fragments=null;ready=staged=false;notifyAll();
        worker.interrupt();
        var proc=child;
        if(proc!=null&&proc.isAlive())Thread.ofVirtual().start(()->{
            try{if(!proc.waitFor(1200,TimeUnit.MILLISECONDS))proc.destroyForcibly();}
            catch(InterruptedException ignored){}
        });
    }
}
