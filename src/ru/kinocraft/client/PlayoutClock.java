package ru.kinocraft.client;

import java.util.concurrent.TimeUnit;

/**
 * Time for one shared computer. The driver puts a capture time in server
 * milliseconds and its actual reserve on every frame, including Opus.
 * A receiver never starts its own timeline at packet arrival.
 */
final class PlayoutClock {
    static final int MAX_MS=1400;
    static final int FLOOR=Math.clamp(Integer.getInteger("kinocraft.bufferMs",240),160,MAX_MS);
    private final long[] sampleAt=new long[32], offsets=new long[32];
    private final int[] rtts=new int[32];
    private int index;
    private volatile long offset;
    private volatile boolean locked;
    private long nextProbe,lastReply;
    private volatile int generation;
    private final long[] buckets=new long[14];
    private final int[] peaks=new int[14],videoPeaks=new int[14],floorAge=new int[14];
    private record Ramp(long start,double initial,int target){
        double at(long now){
            long dt=Math.max(0,now-start);
            // Small changes in presentation rate, never an instantaneous freeze.
            return initial+Math.clamp(target-initial,-dt*.018,dt*.044);
        }
    }
    private static final int START=Math.max(340,FLOOR);
    private volatile Ramp ramp=new Ramp(0,START,START);
    int reserve(long now){return (int)Math.round(ramp.at(now));}
    int stamp(int local){return local+(int)offset;}
    int generation(){return generation;}
    void reset(){generation++;}
    boolean probe(long now){
        if(now<nextProbe)return false;
        nextProbe=now+(index<6?150:400);
        return true;
    }
    void reply(long sent,long server,int desired,long now){
        long dt=now-sent;
        if(dt<0||dt>2000||sent<=lastReply||desired<160||desired>MAX_MS)return;
        lastReply=sent;
        int k=index++&31;
        sampleAt[k]=now;rtts[k]=(int)dt;offsets[k]=server-(sent+dt/2);
        // Prefer short round trips. Downlink queueing must not move the clock.
        int best=k;
        for(int i=0;i<32;i++)
            if(sampleAt[i]!=0&&now-sampleAt[i]<12500&&rtts[i]<rtts[best])best=i;
        long estimate=offsets[best];
        if(!locked||Math.abs(estimate-offset)>250)offset=estimate;
        else offset+=Math.clamp(estimate-offset,-2L,2L);
        locked=true;
        var old=ramp;
        if(desired!=old.target)ramp=new Ramp(now,old.at(now),desired);
    }
    // Difference in signed 32-bit milliseconds also works across timestamp wraparound.
    long due(int capture,int wait,long now,boolean audio){
        int age=stamp((int)now)-capture;
        int delay=Math.clamp(wait,0,MAX_MS);
        if(!locked||age< -180||age>5000)return now+delay;
        if(age>=0){
            long sec=now/1000;
            int k=Math.floorMod(sec,peaks.length);
            if(buckets[k]!=sec){
                buckets[k]=sec;peaks[k]=videoPeaks[k]=0;floorAge[k]=Integer.MAX_VALUE;
            }
            // An audio block is 40 ms long and reaches the mixer slightly early.
            peaks[k]=Math.max(peaks[k],age+(audio?20:0));
            if(!audio){
                floorAge[k]=Math.min(floorAge[k],age);
                videoPeaks[k]=Math.max(videoPeaks[k],age);
            }
        }
        return now-age+delay;
    }
    int demand(long now){
        int max=0,base=Integer.MAX_VALUE,video=0;
        long sec=now/1000;
        for(int i=0;i<peaks.length;i++){
            if(sec-buckets[i]>=peaks.length)continue;
            max=Math.max(max,peaks[i]);
            video=Math.max(video,videoPeaks[i]);
            if(floorAge[i]>0)base=Math.min(base,floorAge[i]);
        }
        int bursts=0;
        for(int i=0;i<peaks.length;i++)
            if(sec-buckets[i]<peaks.length&&base!=Integer.MAX_VALUE&&videoPeaks[i]-base>=128)bursts++;
        // Persistent bursty delivery calls for more headroom than one slow frame.
        // Include the time to collect a complete audio block, plus room for a
        // new network burst before the next feedback round trip. A quiet LAN
        // keeps a few hundred milliseconds, not a full second.
        int required=max+Math.clamp(390-max,70,185);
        if(bursts>=2)required=Math.max(required,Math.min(1080,base+6*(video-base)));
        return Math.clamp((required+19)/20*20,FLOOR,MAX_MS);
    }
    void await(long target,int epoch) throws InterruptedException {
        while(epoch==generation){
            long left=target-System.nanoTime()/1_000_000L;
            if(left<=0)return;
            TimeUnit.MILLISECONDS.sleep(Math.min(left,12));
        }
    }
}
