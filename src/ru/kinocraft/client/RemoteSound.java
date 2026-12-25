package ru.kinocraft.client;

import java.util.ArrayDeque;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.LineUnavailableException;
import javax.sound.sampled.SourceDataLine;

/** One listener, 24 kHz mono or 48 kHz stereo PCM16LE, stereo output. Only the daemon touches the audio device. */
final class RemoteSound implements AutoCloseable {
    private static final int MAX_BYTES=12_000; // 250 ms, for both a packet and the queue
    private static final int SLICE=960;        // check mute at least every 20 ms of PCM
    private record Packet(byte[] data,long generation,long arrival,boolean wide,int interval){}
    @FunctionalInterface interface LineOpener { SourceDataLine open() throws LineUnavailableException; }

    private final LineOpener opener;
    private final boolean silent=Boolean.getBoolean("kinocraft.muteTest");
    private final ArrayDeque<Packet> pending=new ArrayDeque<>();
    private int queuedBytes;
    private boolean started,flush;
    private volatile long generation;
    private volatile int gain,pan;
    private volatile boolean tracking;
    void listen(int level,int direction){
        gain=Math.clamp(level,0,100);
        pan=Math.clamp(direction,-950,950);
        tracking=true;
    }
    private volatile boolean closed;
    volatile int samplesReceived;
    // The muted pair test needs to distinguish actual PCM after attenuation from silent packets.
    volatile long audibleSamples;

    RemoteSound(){ this(RemoteSound::openLine); }
    RemoteSound(LineOpener opener){ this.opener=opener; }

    volatile int playedStamp;
    volatile long playedAt;
    synchronized void playChunk(byte[] pcm,boolean wide,int stamp,int interval){
        playedStamp=stamp;playedAt=System.nanoTime()/1_000_000L;
        accept(pcm,gain,wide,interval);
    }
    void accept(byte[] pcm,int volume){accept(pcm,volume,false,40);}
    private synchronized void accept(byte[] pcm,int volume,boolean wide,int interval){
        if(closed||pcm==null||pcm.length==0||(pcm.length&1)!=0||pcm.length>MAX_BYTES)return;
        samplesReceived+=pcm.length/2;
        if(!tracking)gain=Math.clamp(volume,0,100);
        if(gain<=0){mute();return;}
        if(silent){
            int audible=0;
            for(int i=0;i<pcm.length;i+=2)if(scaledSample(pcm,i,gain)!=0)audible++;
            audibleSamples+=audible;
            return;
        }
        while(pending.size()>=16||queuedBytes+pcm.length>(wide?4:1)*MAX_BYTES)
            queuedBytes-=pending.removeFirst().data.length;
        pending.addLast(new Packet(pcm.clone(),generation,System.nanoTime(),wide,interval));
        queuedBytes+=pcm.length;
        if(!started){
            started=true;
            Thread.ofPlatform().daemon().name("KinoCraft-PCM").start(this::play);
        }
        notifyAll();
    }

    synchronized void mute(){
        gain=0;
        if(!started||closed)return;
        generation++;
        pending.clear();
        queuedBytes=0;
        flush=true;
        notifyAll();
    }

    @Override public synchronized void close(){
        mute();
        closed=true;
        notifyAll();
    }

    // A flush takes priority over new packets received immediately after a pause.
    private synchronized Packet next() throws InterruptedException {
        while(!closed&&!flush&&pending.isEmpty())wait();
        if(closed||flush){flush=false;return null;}
        Packet packet=pending.removeFirst();
        queuedBytes-=packet.data.length;
        return packet;
    }

    private static SourceDataLine openLine() throws LineUnavailableException {
        var format=new AudioFormat(48_000,16,2,true,false);
        try {
            return open(format);
        } catch(LineUnavailableException|IllegalArgumentException ex) {
            // Some mixers expose only their native stereo sample rate.
            return open(new AudioFormat(24_000,16,2,true,false));
        }
    }

    private static SourceDataLine open(AudioFormat format) throws LineUnavailableException {
        SourceDataLine line=AudioSystem.getSourceDataLine(format);
        try {
            line.open(format,(int)(format.getFrameRate()*format.getFrameSize()/12));
            line.start();
            return line;
        } catch(LineUnavailableException|RuntimeException ex) {
            dispose(line);
            throw ex;
        }
    }

    private static void dispose(SourceDataLine line){
        if(line==null)return;
        try{line.flush();}catch(RuntimeException ignored){}
        try{line.close();}catch(RuntimeException ignored){}
    }

    private static int scaledSample(byte[] pcm,int i,int gain){
        int scaled=((pcm[i]&255)|(pcm[i+1]<<8))*gain;
        // Round both polarities symmetrically, retaining quiet samples at low listener gains.
        return (scaled+(scaled<0?-50:50))/100;
    }

    private static double interpolate(byte[] data,int stride,int channel,double at,int level){
        int frame=(int)at;
        int i=frame*stride+channel;
        int a=scaledSample(data,i,level);
        if(i+stride>=data.length||at==frame)return a;
        return a+(scaledSample(data,i+stride,level)-a)*(at-frame);
    }
    private void play(){
        SourceDataLine line=null;
        long retry=0;
        int lastPan=0;
        byte[] output=new byte[SLICE*4];
        try {
            while(!closed){
                Packet packet=next();
                try {
                    if(packet==null){if(line!=null)line.flush();lastPan=pan;continue;}
                    if(line==null){
                        if(retry!=0&&System.nanoTime()-retry<0)continue;
                        line=opener.open();
                        retry=0;
                    }
                    boolean stereo=line.getFormat().getChannels()==2;
                    int hz=(int)line.getFormat().getSampleRate();
                    int stride=packet.wide?4:2;
                    int input=packet.data.length/stride;
                    int total=Math.max(1,(int)Math.round(input*(double)hz/(packet.wide?48000:24000)*packet.interval/40));
                    // A small change in room reserve stretches both listeners' packets
                    // by the same amount instead of dropping a block or making a gap.
                    for(int offset=0;offset<total;){
                        if(packet.generation!=generation||closed||System.nanoTime()-packet.arrival>350_000_000L)break;
                        int end=Math.min(total,offset+hz/50);
                        int n=0,level=gain,target=pan;
                        double l=StereoField.left(lastPan),r=StereoField.left(-lastPan);
                        double dl=(StereoField.left(target)-l)/(end-offset);
                        double dr=(StereoField.left(-target)-r)/(end-offset);
                        for(int i=offset;i<end;i++){
                            double at=(double)i*input/total;
                            if(!packet.wide&&packet.interval==40)at=(int)at;
                            double a=interpolate(packet.data,stride,0,at,level);
                            double b=packet.wide?interpolate(packet.data,stride,2,at,level):a;
                            l+=dl;r+=dr;
                            int left=stereo?(int)Math.round(a*l):(int)Math.round(a);
                            int right=(int)Math.round(b*r);
                            output[n++]=(byte)left;output[n++]=(byte)(left>>8);
                            if(stereo){output[n++]=(byte)right;output[n++]=(byte)(right>>8);}
                        }
                        offset=end;
                        lastPan=target;
                        if(line.write(output,0,n)!=n)break;
                    }
                } catch(LineUnavailableException|RuntimeException|LinkageError failure){
                    dispose(line);
                    line=null;
                    retry=System.nanoTime()+5_000_000_000L;
                }
            }
        } catch(InterruptedException stopped){
            Thread.currentThread().interrupt();
        } finally {
            dispose(line);
        }
    }
}
