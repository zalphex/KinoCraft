package ru.kinocraft.client;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** A single optional refinement for a stationary browser page. All sizes are fixed or capped. */
final class StillFrame {
    private StillFrame(){}
    static byte[] pack(ByteBuffer raw,int limit){
        try(var codec=new Deflater(2)){
            byte[] data=new byte[limit];
            codec.setInput(raw);codec.finish();
            int size=codec.deflate(data);
            return codec.finished()?Arrays.copyOf(data,size):null;
        }
    }
    static boolean unpack(byte[] packet,ByteBuffer target){
        try(var codec=new Inflater()){
            codec.setInput(packet);
            codec.inflate(target);
            return !target.hasRemaining()&&codec.finished()&&codec.getRemaining()==0;
        }catch(DataFormatException bad){
            return false;
        }
    }
}
