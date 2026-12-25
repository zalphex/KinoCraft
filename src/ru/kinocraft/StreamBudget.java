package ru.kinocraft;

/** Refill on elapsed server time. Reserve whole video units and a separate audio allowance. */
final class StreamBudget {
    private static final int PART=KinoCraft.PART;
    private static final class Bucket {
        final long rate,cap;
        long credit;
        Bucket(int rate,int burst){this.rate=rate;credit=cap=burst*1000L;}
        void fill(long ms){credit=Math.min(cap,credit+rate*ms);}
        boolean has(int n){return credit>=1000L*n;}
        void use(int n){credit-=1000L*n;}
    }
    private final Bucket frames=new Bucket(73,40),pictureBytes=new Bucket(810000,520000),
        videoPackets=new Bucket(108,60),audioPackets=new Bucket(36,20),audioBytes=new Bucket(26000,14000);
    private long last;
    private int serial,next,count;
    private String kind;
    private long version;

    boolean accept(long now,long stream,String type,int sequence,int index,int parts,int size){
        long ms=Math.clamp(now-last,0L,1000L);
        last=now;
        if(ms!=0){
            frames.fill(ms);pictureBytes.fill(ms);videoPackets.fill(ms);
            audioPackets.fill(ms);audioBytes.fill(ms);
        }
        if(type.equals("opus")){
            if(!audioPackets.has(1)||!audioBytes.has(size))return false;
            audioPackets.use(1);audioBytes.use(size);
            return true;
        }
        if(index==0){
            next=0;
            boolean picture=!type.equals("still");
            int reserve=parts==1?size:parts*PART;
            if((picture&&!frames.has(1))||!videoPackets.has(parts)||!pictureBytes.has(reserve))return false;
            if(picture)frames.use(1);
            videoPackets.use(parts);pictureBytes.use(reserve);
            serial=sequence;version=stream;kind=type;count=parts;
        }else if(next==0||index!=next||sequence!=serial||stream!=version||!type.equals(kind)||parts!=count){
            return false;
        }
        next=index+1;
        if(next==count){
            next=0;
            // Last fragment may be short. Only its unused allowance is refunded.
            if(count>1)pictureBytes.credit=Math.min(pictureBytes.cap,pictureBytes.credit+(PART-size)*1000L);
        }
        return true;
    }
}
