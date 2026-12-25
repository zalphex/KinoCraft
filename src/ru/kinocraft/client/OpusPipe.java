package ru.kinocraft.client;

import net.minecraft.client.resources.language.I18n;

import org.slf4j.LoggerFactory;
import java.io.*;
import java.nio.file.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.function.Consumer;
import static ru.kinocraft.KinoCraft.now;

/** 24 kHz mono. CPU and untrusted Opus decoding stay outside Minecraft's game thread and JVM. */
final class OpusPipe implements AutoCloseable {
    private static final int PCM=1920;
    record Voice(byte[] data,int stamp,int reserve){}
    private record Chunk(byte[] data,int stamp,int generation,long time,int epoch){}
    // Playout cannot block the driver's encoder. Only a short PCM queue is needed.
    private final ArrayBlockingQueue<Chunk> monitor=new ArrayBlockingQueue<>(PlayoutClock.MAX_MS/40+16);
    private Thread speaker;
    private final PlayoutClock clock;
    private final Browser browser;
    private final Consumer<Voice> network;
    private final ArrayBlockingQueue<Chunk> queue=new ArrayBlockingQueue<>(PlayoutClock.MAX_MS/40+16);
    private volatile boolean closed;
    private volatile int generation;
    private volatile Process process;
    private Thread worker;
    volatile long packets,bytes;
    OpusPipe(Browser browser,Consumer<Voice> network,PlayoutClock clock){
        this.clock=clock;
        this.browser=browser;this.network=network;
    }
    synchronized void offer(byte[] data,int stamp,long time){
        if(closed)return;
        if(worker==null){
            speaker=Thread.ofPlatform().daemon().name("KinoCraft-monitor").start(this::play);
            worker=Thread.ofPlatform().daemon().name("KinoCraft-Opus").start(this::run);
        }
        var next=new Chunk(data,stamp,generation,time,clock.generation());
        if(!queue.offer(next)){queue.poll();queue.offer(next);}
    }
    synchronized void flush(){
        generation++;queue.clear();monitor.clear();notifyAll();
    }
    private void schedule(Chunk chunk){
        if(!monitor.offer(chunk)){monitor.poll();monitor.offer(chunk);}
    }
    private void play(){
        int last=-1,previousStamp=0;
        long previousTime=0;
        try{
            while(!closed){
                var chunk=monitor.take();
                synchronized(this){
                    long left;
                    while(!closed&&chunk.generation==generation&&chunk.epoch==clock.generation()
                            &&(left=chunk.time-now())>0)wait(left);
                    if(closed||chunk.generation!=generation||chunk.epoch!=clock.generation())continue;
                    if(now()-chunk.time>75&&!monitor.isEmpty())continue;
                    int interval=40;
                    if(last==generation&&Math.abs(chunk.stamp-previousStamp-40)<=8)
                        interval=Math.clamp(chunk.time-previousTime,37,43);
                    previousStamp=chunk.stamp;previousTime=chunk.time;last=generation;
                    browser.sound.playChunk(chunk.data,!browser.remote,chunk.stamp,interval);
                }
            }
        }catch(InterruptedException stopped){Thread.currentThread().interrupt();}
    }
    // Half-band low-pass for 48 kHz stereo -> 24 kHz mono. Keep the driver's
    // uncompressed samples at their native rate. Filter state spans packet edges.
    private final int[] history=new int[32];
    private int pos;
    private static final double[] FILTER=new double[31];
    static{
        double sum=0;
        for(int i=-15;i<=15;i++){
            double a=Math.PI*i/15;
            FILTER[i+15]=(i==0?.5:Math.sin(Math.PI*i/2)/(Math.PI*i))*(.42+.5*Math.cos(a)+.08*Math.cos(2*a));
            sum+=FILTER[i+15];
        }
        for(int i=0;i<31;i++)FILTER[i]/=sum;
    }
    private void mono(byte[] stereo,byte[] pcm){
        for(int i=0;i<stereo.length;i+=4){
            int l=(stereo[i]&255)|(stereo[i+1]<<8),r=(stereo[i+2]&255)|(stereo[i+3]<<8);
            history[pos++&31]=l+r;
            if((i&4)==0)continue;
            double v=0;
            for(int j=0;j<31;j++)v+=history[(pos-1-j)&31]*FILTER[j];
            int x=Math.clamp(Math.round(v*.5),-32768,32767);
            int k=(i-4)/4;
            pcm[k]=(byte)x;pcm[k+1]=(byte)(x>>8);
        }
    }
    private void run(){
        Path dir=null;
        try{
            dir=Files.createTempDirectory("KinoCraft-opus-");
            Browser.extract(dir,"KinoVideo.exe");
            if(closed)return;
            Process proc=new ProcessBuilder(dir.resolve("KinoVideo.exe").toString(),browser.remote?"opusdec":"opusenc")
                    .directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            process=proc;
            if(closed)return;
            try(DataInputStream in=new DataInputStream(proc.getInputStream());
                DataOutputStream out=new DataOutputStream(proc.getOutputStream())){
                if(in.readUnsignedByte()!='O')throw new IOException("Opus");
                int buffered=0,last=-1,captured=0;
                byte[] pcm=new byte[PCM],stereo=new byte[PCM*4];
                int nextStamp=0;
                boolean anchored=false;
                while(!closed){
                    var part=queue.take();
                    if(part.generation!=generation)continue;
                    if(last!=part.generation){buffered=0;anchored=false;last=part.generation;java.util.Arrays.fill(history,0);}
                    if(browser.remote){
                        out.writeShort(part.data.length);out.write(part.data);out.flush();
                        if(in.readUnsignedByte()!=1)continue;
                        in.readFully(pcm);
                        if(last!=generation||closed)continue;
                        bytes+=part.data.length;packets++;
                        schedule(new Chunk(pcm.clone(),part.stamp,last,part.time,part.epoch));
                    }else{
                        for(int offset=0;offset<part.data.length;){
                            if(buffered==0){
                                int measured=(int)part.time+offset/192;
                                int delta=measured-nextStamp;
                                captured=!anchored||Math.abs((long)delta)>110?measured:
                                        nextStamp+(Math.abs(delta)>24?Integer.signum(delta):0);
                                nextStamp=captured+40;anchored=true;
                            }
                            int n=Math.min(stereo.length-buffered,part.data.length-offset);
                            System.arraycopy(part.data,offset,stereo,buffered,n);offset+=n;buffered+=n;
                            if(buffered!=stereo.length)continue;
                            buffered=0;
                            int delay=clock.reserve(now());
                            int stamp=clock.stamp(captured);
                            long start=now();
                            long at=start+(captured-(int)start)+delay-20;
                            schedule(new Chunk(stereo.clone(),stamp,last,at,part.epoch));
                            mono(stereo,pcm);
                            out.write(pcm);out.flush();
                            int len=in.readUnsignedShort();
                            if(len==0||len>ru.kinocraft.KinoCraft.MAX_OPUS)throw new IOException("Opus size");
                            byte[] data=new byte[len];in.readFully(data);
                            if(last!=generation||closed||!browser.publicPage)continue;
                            bytes+=len;packets++;
                            int batch=last;
                            net.minecraft.client.Minecraft.getInstance().execute(()->{
                                if(!closed&&batch==generation&&browser.publicPage)network.accept(new Voice(data,stamp,delay));
                            });
                        }
                    }
                }
            }
        }catch(Exception e){
            if(!closed){
                browser.streamProblem=I18n.get("kinocraft.ui.opus");
                LoggerFactory.getLogger("KinoCraft").warn("Opus worker",e);
            }
        }finally{
            var p=process;
            if(p!=null&&p.isAlive()){
                try{p.getOutputStream().close();if(!p.waitFor(750,java.util.concurrent.TimeUnit.MILLISECONDS))p.destroyForcibly();}
                catch(Exception e){p.destroyForcibly();}
            }
            if(dir!=null){Browser.clean(dir.resolve("KinoVideo.exe"));Browser.clean(dir);}
        }
    }
    @Override public synchronized void close(){
        closed=true;flush();
        if(worker!=null)worker.interrupt();
        if(speaker!=null)speaker.interrupt();
        var p=process;
        if(p!=null&&p.isAlive())Thread.ofVirtual().start(()->{
            try{if(!p.waitFor(1200,java.util.concurrent.TimeUnit.MILLISECONDS))p.destroyForcibly();}
            catch(InterruptedException ignored){}
        });
    }
}
