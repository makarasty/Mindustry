package mindustryX;

import arc.func.*;
import arc.util.*;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/**
 * World data on its way from the main thread, which serializes it, to the thread that deflates it. Every chunk is freed as
 * soon as it is deflated, so a joining player or an autosave does not cost a full uncompressed copy of the world, nor arrays
 * that double.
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
        if(!deflate(needed ? () -> collect : null)) return null;

        byte[] result = new byte[total[0]];
        int position = 0;
        for(byte[] part; (part = parts.poll()) != null; position += part.length){
            System.arraycopy(part, 0, result, position, part.length);
        }
        return result;
    }

    /**
     * Runs on the deflating thread until {@link #finish}, then closes the target.
     * @param target opened here, so that a failure to open it does not leave the main thread waiting; null to drop the data.
     * @return whether all data was written.
     */
    public boolean deflate(@Nullable Prov<OutputStream> target){
        Throwable error = null;
        boolean interrupted = false;
        Deflater deflater = null;
        OutputStream out = null;
        if(target != null){
            try{
                deflater = new Deflater();
                out = new DeflaterOutputStream(target.get(), deflater, chunkSize);
            }catch(Throwable e){
                error = e;
            }
        }

        //always read to the end, whatever fails: the main thread may be waiting for room
        while(true){
            byte[] chunk;
            try{
                chunk = chunks.take();
            }catch(InterruptedException e){
                interrupted = true;
                error = e;
                continue;
            }
            if(chunk == end) break;
            waiting.release();
            if(out == null || error != null) continue;
            try{
                out.write(chunk);
            }catch(Throwable e){
                error = e;
            }
        }

        try{
            if(out != null) out.close();
        }catch(Throwable e){
            if(error == null) error = e;
        }
        if(deflater != null) deflater.end();
        if(interrupted) Thread.currentThread().interrupt();
        if(error != null) Log.err("Failed to write world data", error);
        return out != null && complete && error == null;
    }
}
