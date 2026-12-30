package mindustryX;

import arc.util.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/**
 * World data on its way from the main thread, which serializes it, to the thread that deflates it. Every chunk is freed as
 * soon as it is deflated, so a joining player does not cost a full uncompressed copy of the world, nor arrays that double.
 */
public class WorldDataPipe extends OutputStream{
    private static final int chunkSize = 1 << 16;
    /** Chunks of all pipes that wait to be deflated, 64 MB. Beyond that the main thread waits: a short freeze instead of running out of memory. */
    static final int maxWaiting = 1024;
    static final Semaphore waiting = new Semaphore(maxWaiting);
    private static final byte[] end = {};

    private final LinkedBlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();
    private byte[] buffer = new byte[chunkSize];
    private int size;
    private volatile boolean complete;

    @Override
    public void write(int b){
        if(size == chunkSize) push();
        buffer[size++] = (byte)b;
    }

    @Override
    public void write(byte[] bytes, int offset, int length){
        while(length > 0){
            if(size == chunkSize) push();
            int amount = Math.min(length, chunkSize - size);
            System.arraycopy(bytes, offset, buffer, size, amount);
            size += amount;
            offset += amount;
            length -= amount;
        }
    }

    private void push(){
        waiting.acquireUninterruptibly();
        chunks.add(size == chunkSize ? buffer : Arrays.copyOf(buffer, size));
        buffer = new byte[chunkSize];
        size = 0;
    }

    /** Must be called when writing ends, also after an error: the deflating thread waits for it. NetworkIO closes the stream in both cases, so close() cannot tell. */
    public void finish(boolean complete){
        if(complete && size > 0) push();
        this.complete = complete;
        chunks.add(end);
    }

    /** Runs on the deflating thread until {@link #finish}. @return the deflated data, or null if it is not needed, incomplete or failed. */
    public @Nullable byte[] deflate(boolean needed){
        //parts instead of one growing array; written at most 64 KB at a time
        ArrayDeque<byte[]> parts = new ArrayDeque<>();
        int[] total = {0};
        OutputStream collect = new OutputStream(){
            @Override
            public void write(int b){
                write(new byte[]{(byte)b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length){
                parts.add(Arrays.copyOfRange(bytes, offset, offset + length));
                total[0] += length;
            }
        };

        Throwable error = null;
        Deflater deflater = new Deflater();
        try{
            DeflaterOutputStream out = new DeflaterOutputStream(collect, deflater, chunkSize);
            //always read to the end, whatever fails: the main thread may be waiting for room
            for(byte[] chunk; (chunk = chunks.take()) != end; ){
                waiting.release();
                if(!needed || error != null) continue;
                try{
                    out.write(chunk);
                }catch(Throwable e){
                    error = e;
                }
            }
            if(error == null) out.finish();
        }catch(IOException | InterruptedException e){
            error = e;
        }finally{
            deflater.end();
        }
        if(error != null) Log.err("Failed to compress world data", error);
        if(!needed || !complete || error != null) return null;

        byte[] result = new byte[total[0]];
        int position = 0;
        for(byte[] part; (part = parts.poll()) != null; position += part.length){
            System.arraycopy(part, 0, result, position, part.length);
        }
        return result;
    }
}
