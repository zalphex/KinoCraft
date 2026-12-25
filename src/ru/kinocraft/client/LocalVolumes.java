package ru.kinocraft.client;

import java.util.LinkedHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

import java.io.IOException;
import java.nio.file.*;
import java.util.Properties;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.slf4j.LoggerFactory;

/** One local file per player. Persist only preferences, never addresses or URLs. */
final class LocalVolumes {
    static final int DEFAULT=20;
    private final LinkedHashMap<String,Integer> values=new LinkedHashMap<>(16,0.75f,true);
    private Path file;
    private String scope="";
    private boolean disabled,dirty;
    private long due;

    void load(Path path,String world){
        clear();
        file=path;
        scope=UUID.nameUUIDFromBytes(world.getBytes(StandardCharsets.UTF_8)).toString();
        if(!Files.exists(file))return;
        Properties data=new Properties();
        try(var in=Files.newInputStream(file)){
            data.load(in);
            disabled=Boolean.parseBoolean(data.getProperty("disabled"));
            for(String key:data.stringPropertyNames()){
                if(!key.startsWith("volume.")||values.size()>=512)continue;
                try{values.put(key,Math.clamp(Integer.parseInt(data.getProperty(key)),0,100));}
                catch(NumberFormatException ignored){}
            }
        }catch(IOException|IllegalArgumentException ex){
            LoggerFactory.getLogger("KinoCraft").warn("Cannot read local settings",ex);
        }
    }
    boolean disabled(){return disabled;}
    void disabled(boolean off){disabled=off;dirty=true;save();}
    void tick(){if(dirty&&System.nanoTime()>=due)save();}
    void save(){
        if(!dirty||file==null)return;
        Properties data=new Properties();
        data.setProperty("disabled",Boolean.toString(disabled));
        values.forEach((key,value)->data.setProperty(key,value.toString()));
        try{
            Files.createDirectories(file.getParent());
            Path tmp=file.resolveSibling(file.getFileName()+".tmp");
            try(var out=Files.newOutputStream(tmp)){data.store(out,"KinoCraft");}
            try{Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);}
            catch(AtomicMoveNotSupportedException e){Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING);}
            dirty=false;
        }catch(IOException ex){
            due=System.nanoTime()+10_000_000_000L;
            LoggerFactory.getLogger("KinoCraft").warn("Cannot save local settings",ex);
        }
    }
    private String key(ResourceKey<Level> dimension,BlockPos pc){
        return "volume."+scope+"."+(dimension==null?"test":dimension.identifier())+"."+pc.asLong();
    }
    int get(ResourceKey<Level> dimension,BlockPos pc){
        return values.getOrDefault(key(dimension,pc),DEFAULT);
    }
    void set(ResourceKey<Level> dimension,BlockPos pc,int volume){
        var k=key(dimension,pc);
        int level=Math.clamp(volume,0,100);
        if(values.getOrDefault(k,DEFAULT)==level)return;
        if(level==DEFAULT)values.remove(k);else values.put(k,level);
        if(values.size()>512)values.pollFirstEntry();
        dirty=true;due=System.nanoTime()+300_000_000L;
    }
    void clear(){save();values.clear();disabled=dirty=false;file=null;scope="";}

    // 1% is the smallest positive setting supported by the browser and the PCM mixer.
    static int gain(int personal,double minecraft,double propagation){
        double percent=personal*minecraft*propagation;
        return percent>0?Math.clamp(Math.round(percent),1,100):0;
    }
    static double distanceGain(double distance,double radius){
        return Math.clamp((radius-distance)/(radius-8.0),0,1);
    }
}
