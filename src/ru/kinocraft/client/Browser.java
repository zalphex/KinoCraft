package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.texture.TextureResources;
import org.lwjgl.stb.STBImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;
import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import ru.kinocraft.KinoCraft;
import ru.kinocraft.Links;

/** A short bounded queue absorbs two frames arriving during one game render. */
final class Browser implements AutoCloseable {
    private static final String DIR="/kinocraft-win/";
    private static final List<String> FILES=List.of("KinoHost.exe","WebView2Loader.dll",
            "Microsoft.Web.WebView2.Core.dll","Microsoft.Web.WebView2.WinForms.dll");
    private record Frame(NativeImage image,long due,int stamp,int reserve){
        void discard(){if(due!=0)queued.decrementAndGet();image.close();}
    }
    private static final java.util.concurrent.atomic.AtomicInteger queued=new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.ArrayDeque<Frame> pendingImages=new java.util.ArrayDeque<>();
    volatile int displayedStamp,displayedReserve;
    volatile long displayedAt;
    private final BlockingDeque<String> commands=new LinkedBlockingDeque<>(96);
    private final AtomicBoolean stopped=new AtomicBoolean();
    private volatile Process process;
    private volatile Thread writer;
    final WallRenderer display=new WallRenderer();
    volatile VideoPipe stream;
    volatile boolean publicPage;
    volatile long window;
    volatile int frameRate=60;
    volatile boolean surfaceMode;
    long pid(){var p=process;return p==null?0:p.pid();}
    void surface(boolean on){
        surfaceMode=on;
        send(on?"surface 1":"surface 0");
    }
    void preview(NativeImage img){
        if(stopped.get()){img.close();return;}
        swap(img);
        if(stopped.get())swap(null);
    }
    volatile String streamProblem="";
    void stopStream(){
        var v=stream;stream=null;
        if(v!=null)v.close();
        clearPictures();sound.mute();
        streamProblem="";
    }
    final RemoteSound sound=new RemoteSound();
    final boolean remote;
    volatile String url;
    final boolean shared=true;
    volatile int scroll;
    volatile String query="";
    private volatile int opening;
    private int opened;
    private final ArrayBlockingQueue<String> controls=new ArrayBlockingQueue<>(16);
    String pollControl(){return controls.poll();}
    private void openPage(String link,boolean cinema){
        controls.clear();
        send("open "+encode(link)+" "+(cinema?1:0)+" "+(++opening));
    }

    volatile String address="", status="loading", problem="";
    volatile boolean fullscreen,terminated;
    volatile long position,duration,lastSeen=KinoCraft.now();
    TextureResources texture;
    int width,height;
    int framesUploaded;
    Browser(String link,boolean cinema,boolean remote){
        this.url=link;
        this.remote=remote;
        if(remote){address=link;return;}
        if(!System.getProperty("os.name","").startsWith("Windows") ||
           !Set.of("amd64","x86_64").contains(System.getProperty("os.arch"))){
            problem=I18n.get("kinocraft.ui.requirements");status="error";return;
        }
        if(!link.equals(Links.normalize(link))||link.isBlank())throw new IllegalArgumentException("Invalid address");
        send("window");
        send("language "+I18n.get("kinocraft.ui.locale"));
        send("size 1280");
        openPage(link,cinema);
        Thread.ofPlatform().daemon().name("KinoCraft-WebView").start(this::start);
    }
    void navigate(String link,boolean cinema,boolean samePage){
        if(!link.equals(Links.normalize(link))||link.isBlank())return;
        url=link;
        publicPage=false;sound.mute();
        if(remote){
            // A failed navigation must not leave the last site's texture on the wall.
            swap(null);release();width=height=0;
            address=link;status="loading";position=duration=0;lastSeen=KinoCraft.now();return;
        }
        send("mirror -1 -1 -1 -");
        if(samePage){
            send("cinema "+(cinema?1:0));
        }else{
            address=query="";status="loading";scroll=0;position=duration=0;
            fullscreen=false;
            openPage(link,cinema);
        }
    }
    static String encode(String s){return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));}
    synchronized void send(String msg){
        if(remote||stopped.get()||!problem.isEmpty())return;
        // A high-polling mouse must not fill the pipe queue ahead of text or clicks.
        if(msg.startsWith("move ")){
            String tail=commands.peekLast();
            if(tail!=null&&tail.startsWith("move "))commands.removeLastOccurrence(tail);
            if(commands.remainingCapacity()<8)return;
        }
        commands.offerLast(msg);
    }
    private static byte[] resource(String name)throws IOException{
        try(var in=Browser.class.getResourceAsStream(DIR+name)){
            if(in==null)throw new IOException("Missing "+name);
            return in.readAllBytes();
        }
    }
    static void extract(Path dir,String name)throws Exception{
        var index=new String(resource("files.sha256"),StandardCharsets.US_ASCII).lines().toList();
        byte[] data=resource(name);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        if(!index.contains(hash+" "+name))throw new IOException("Incorrect binary "+name);
        Files.write(dir.resolve(name),data,StandardOpenOption.CREATE_NEW);
    }
    private void start(){
        Path dir=null;
        try{
            dir=Files.createTempDirectory("KinoCraft-").toAbsolutePath();
            for(String name:FILES)extract(dir,name);
            if(stopped.get())return;
            Process proc=new ProcessBuilder(dir.resolve(FILES.getFirst()).toString()).directory(dir.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            process=proc;
            if(stopped.get())return;
            writer=Thread.ofPlatform().daemon().name("KinoCraft-Input").start(()->{
                try(var out=proc.outputWriter(StandardCharsets.UTF_8)){
                    while(!stopped.get()){out.write(commands.take());out.newLine();out.flush();}
                }catch(InterruptedException|IOException ignored){}
            });
            try(var in=new DataInputStream(new BufferedInputStream(proc.getInputStream()))){
                while(!stopped.get()){
                    int length=in.readInt();
                    if(length<1||length>5_000_000)throw new IOException("Invalid browser frame");
                    byte[] data=new byte[length];in.readFully(data);
                    if(length>2 && data[0]==-1 && data[1]==-40){
                        if(!surfaceMode)decode(data);
                    }
                    else if(length==8196&&data[0]==80&&data[1]==67&&data[2]==83&&data[3]==33){
                        var pipe=stream;
                        if(pipe!=null&&pipe.sharingAudio&&publicPage&&(pipe.playing||"ad".equals(status))){
                            // Keep the 20 Hz game tick out of the media path.
                            long stamp=KinoCraft.now()-(length-4)/192;
                            pipe.opus.offer(Arrays.copyOfRange(data,4,length),0,stamp);
                        }
                    }else info(new String(data,StandardCharsets.UTF_8));
                }
            }
        }catch(Exception e){
            if(!stopped.get()){
                if(problem.isEmpty())problem=I18n.get("kinocraft.ui.launch_failed");
                status="error";
                LoggerFactory.getLogger("KinoCraft").warn("WebView2",e);
            }
        }finally{
            if(!stopped.get())terminated=true;
            shutdown();
            if(dir!=null){
                for(String f:FILES)clean(dir.resolve(f));
                clean(dir);
            }
        }
    }
    static void clean(Path file){
        try{Files.deleteIfExists(file);}catch(IOException e){file.toFile().deleteOnExit();}
    }
    private void shutdown(){
        Thread w=writer;if(w!=null)w.interrupt();
        Process p=process;
        if(p!=null && p.isAlive()){
            try{p.getOutputStream().close();if(!p.waitFor(1500,TimeUnit.MILLISECONDS))p.destroyForcibly();}
            catch(Exception e){p.destroyForcibly();}
        }
    }
    private void info(String s)throws IOException{
        String[] parts=s.split("\t",-1);
        if(parts[0].equals("fail"))throw new IOException("WebView2: "+s);
        if(parts.length==2 && parts[0].equals("window")){
            window=Long.parseLong(parts[1]);return;
        }
        if(parts.length==2&&parts[0].equals("opened")){
            opened=Integer.parseInt(parts[1]);return;
        }
        if(opened!=opening)return;
        if(parts.length==3&&parts[0].equals("control")){
            if(Integer.parseInt(parts[1])==opened)controls.offer(parts[2]);
            return;
        }
        if(parts.length==2 && parts[0].equals("fullscreen")){
            fullscreen=parts[1].equals("1");
            return;
        }
        if(parts.length<4)return;
        try{
            position=Math.max(0,Long.parseLong(parts[1]));
            duration=Math.max(0,Long.parseLong(parts[2]));
            address=parts[3];
            scroll=parts.length<5?0:Math.clamp(Integer.parseInt(parts[4]),0,10000);
            query=parts.length<6?"":Links.query(new String(Base64.getDecoder().decode(parts[5]),StandardCharsets.UTF_8));
            status=parts[0];lastSeen=KinoCraft.now();
            publicPage=!status.equals("private")&&(url.equals("demo")||Links.samePage(url,Links.normalize(address)));

            var pipe=stream;
            if(pipe!=null)pipe.confirm(publicPage);
        }catch(IllegalArgumentException ignored){}
    }
    void present(NativeImage img,KinoCraft.PageFrame packet){
        if(!remote||stopped.get()){img.close();return;}
        queue(img,0,packet.captureMs(),packet.reserve());
        position=packet.position();duration=packet.duration();
        status=packet.kind();lastSeen=KinoCraft.now();
    }
    private void decode(byte[] jpeg){
        try(var stack=MemoryStack.stackPush()){
            var w=stack.mallocInt(1);var h=stack.mallocInt(1);var comp=stack.mallocInt(1);
            var buffer=MemoryUtil.memAlloc(jpeg.length);
            try{
                buffer.put(jpeg).flip();
                var pixels=STBImage.stbi_load_from_memory(buffer,w,h,comp,4);
                if(pixels==null)return;
                try{
                    int x=w.get(0),y=h.get(0);
                    if(x!=1280||y!=720||stopped.get())return;
                    var pipe=stream;
                    long captured=KinoCraft.now();
                    boolean movie=publicPage&&(status.equals("ok")||status.equals("ad"));
                    if(pipe!=null&&captured-lastSeen<800)
                        pipe.offer(MemoryUtil.memAddress(pixels),movie,captured);
                    // Transfer the STB allocation directly. NativeImage.close() uses stbi_image_free.
                    NativeImage image=new NativeImage(NativeImage.Format.RGBA,x,y,true,MemoryUtil.memAddress(pixels));
                    pixels=null;
                    if(pipe!=null&&movie&&!pipe.local&&pipe.playing)
                        queue(image,captured+pipe.clock.reserve(captured),pipe.clock.stamp((int)captured),pipe.clock.reserve(captured));
                    else swap(image);
                    if(stopped.get())swap(null);
                }finally{if(pixels!=null)STBImage.stbi_image_free(pixels);}
            }finally{MemoryUtil.memFree(buffer);}
        }
    }
    synchronized void clearPictures(){
        while(!pendingImages.isEmpty())pendingImages.removeFirst().discard();
    }
    private void swap(NativeImage image){
        if(image==null)clearPictures();else queue(image,0,0,0);
    }
    synchronized void queue(NativeImage img,long due,int stamp,int reserve){
        if(stopped.get()){img.close();return;}
        if(!pendingImages.isEmpty()&&((pendingImages.getFirst().due!=0)!=(due!=0)))clearPictures();
        if(due!=0){
            // Preserve the driver's original RGBA quality. Bound native memory even
            // with several active walls or a minimized game.
            if(pendingImages.size()>=90)pendingImages.removeFirst().discard();
            if(queued.incrementAndGet()>120){
                queued.decrementAndGet();
                if(pendingImages.size()<2){img.close();return;}
                pendingImages.removeFirst().discard();
                queued.incrementAndGet();
            }
        }else{
            int cap="ok".equals(status)?3:1;
            while(pendingImages.size()>=cap)pendingImages.removeFirst().discard();
        }
        pendingImages.addLast(new Frame(img,due,stamp,reserve));
    }
    private synchronized NativeImage nextImage(){
        long now=KinoCraft.now();
        Frame next=pendingImages.peekFirst();
        if(next==null||next.due>now)return null;
        pendingImages.removeFirst();
        while(!pendingImages.isEmpty()&&pendingImages.getFirst().due<=now&&
                (next.due!=0||pendingImages.size()>1)){
            next.discard();next=pendingImages.removeFirst();
        }
        if(next.due!=0)queued.decrementAndGet();
        displayedStamp=next.stamp;displayedReserve=next.reserve;displayedAt=now;
        return next.image;
    }
    void upload(){
        try(var image=nextImage()){
            if(image==null)return;
            if(width!=image.getWidth() || height!=image.getHeight()){
                release();
                width=image.getWidth();height=image.getHeight();
                texture=TextureResources.from2dImage(()->"KinoCraft",image,RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            }else image.writeToGpuTexture(RenderSystem.getDevice().createCommandEncoder(),texture.texture());
            framesUploaded++;
            if(!WallRenderer.hasSpill())return;
            int r=0,g=0,b=0,n=0;
            for(int y=height/20;y<height;y+=Math.max(1,height/10))
                for(int x=width/32;x<width;x+=Math.max(1,width/16)){
                    int c=image.getPixel(x,y);
                    r+=(c>>16)&255;g+=(c>>8)&255;b+=c&255;n++;
                }
            int glow=((r/n)<<16)|((g/n)<<8)|(b/n);
            display.setGlow(glow);
        }
    }
    private void release(){
        display.clear();
        if(texture!=null)texture.close();
        texture=null;
    }
    @Override public void close(){
        if(stopped.compareAndSet(false,true)){
            stopStream();swap(null);release();sound.close();
            Thread.ofVirtual().start(this::shutdown);
        }
    }
}
