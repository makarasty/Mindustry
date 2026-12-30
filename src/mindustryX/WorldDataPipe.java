package mindustryX;

import arc.func.*;
import arc.struct.*;
import arc.util.*;

import java.io.*;
import java.util.Arrays;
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
        try{
            if(complete && size > 0) push();
            this.complete = complete;
        }finally{
            chunks.add(end);
        }
    }

    /** Runs on the deflating thread until {@link #finish}. @return the deflated data, or null if it is incomplete or failed. */
    public @Nullable Part deflate(boolean last){
        Part[] part = {null};
        return drain(() -> part[0] = new Part(last)) ? part[0] : null;
    }

    /**
     * Runs on the deflating thread until {@link #finish}, then closes the target.
     * @param target opened here, so that a failure to open it does not leave the main thread waiting.
     * @return whether all data was written.
     */
    public boolean deflate(Prov<OutputStream> target){
        return drain(() -> new DeflaterOutputStream(target.get()));
    }

    private boolean drain(Prov<OutputStream> target){
        Throwable error = null;
        boolean interrupted = false;
        OutputStream out = null;
        try{
            out = target.get();
        }catch(Throwable e){
            error = e;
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
            if(error != null) continue;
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
        if(interrupted) Thread.currentThread().interrupt();
        if(error != null) Log.err("Failed to write world data", error);
        return complete && error == null;
    }

    /**
     * A piece of a zlib stream, deflated on its own, so that players can share the pieces that are the same for all of them.
     * Only the last piece ends the stream.
     */
    public static class Part extends OutputStream{
        private final boolean last;
        private final Adler32 checksum = new Adler32();
        private final Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        /** Chunks instead of one array that doubles. */
        private final Seq<byte[]> chunks = new Seq<>();
        private final DeflaterOutputStream out = new DeflaterOutputStream(new OutputStream(){
            @Override
            public void write(int b){
                chunks.add(new byte[]{(byte)b});
            }

            @Override
            public void write(byte[] bytes, int offset, int length){
                if(length > 0) chunks.add(Arrays.copyOfRange(bytes, offset, offset + length));
            }
        }, deflater, chunkSize, true);
        private long length;

        public Part(boolean last){
            this.last = last;
        }

        @Override
        public void write(int b) throws IOException{
            write(new byte[]{(byte)b}, 0, 1);
        }

        @Override
        public void write(byte[] bytes, int offset, int amount) throws IOException{
            checksum.update(bytes, offset, amount);
            length += amount;
            out.write(bytes, offset, amount);
        }

        @Override
        public void close() throws IOException{
            try{
                if(last) out.finish();
                else out.flush();
            }finally{
                deflater.end();
            }
        }
    }

    /** @return a zlib stream of the data of all parts, in this order. The parts are not copied and can be in any number of streams. */
    public static ByteArrayInputStream join(Part... parts){
        Seq<byte[]> chunks = new Seq<>();
        chunks.add(new byte[]{0x78, (byte)0x9c});
        long checksum = 1;
        for(Part part : parts){
            chunks.addAll(part.chunks);
            checksum = combine(checksum, part.checksum.getValue(), part.length);
        }
        chunks.add(new byte[]{(byte)(checksum >> 24), (byte)(checksum >> 16), (byte)(checksum >> 8), (byte)checksum});
        return new ChunkInputStream(chunks);
    }

    /** adler32_combine() of zlib: the checksum of two blocks in a row from their own checksums and the length of the second. */
    static long combine(long first, long second, long secondLength){
        long base = 65521, length = secondLength % base;
        long a = ((first & 0xffff) + (second & 0xffff) + base - 1) % base;
        long b = (length * (first & 0xffff) + (first >> 16) + (second >> 16) + base - length) % base;
        return b << 16 | a;
    }

    /** A ByteArrayInputStream only because Streamable.stream, which mods can use, has that type; it reads the chunks, never the empty array. */
    private static class ChunkInputStream extends ByteArrayInputStream{
        private final Seq<byte[]> chunks;
        private int chunk, position, available;
        private int[] marked;

        ChunkInputStream(Seq<byte[]> chunks){
            super(new byte[0]);
            this.chunks = chunks;
            for(byte[] c : chunks) available += c.length;
            mark(0);
        }

        @Override
        public int read(){
            byte[] one = {0};
            return read(one, 0, 1) == -1 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] bytes, int offset, int length){
            if(length == 0) return 0;
            if(available == 0) return -1;
            int total = 0;
            while(total < length && available > 0){
                byte[] current = chunks.get(chunk);
                int amount = Math.min(length - total, current.length - position);
                System.arraycopy(current, position, bytes, offset + total, amount);
                total += amount;
                available -= amount;
                position += amount;
                if(position == current.length){
                    chunk ++;
                    position = 0;
                }
            }
            return total;
        }

        @Override
        public int available(){
            return available;
        }

        @Override
        public byte[] readAllBytes(){
            byte[] out = new byte[available];
            read(out, 0, out.length);
            return out;
        }

        @Override
        public int readNBytes(byte[] bytes, int offset, int length){
            return Math.max(0, read(bytes, offset, length));
        }

        @Override
        public long transferTo(OutputStream out) throws IOException{
            byte[] rest = readAllBytes();
            out.write(rest);
            return rest.length;
        }

        @Override
        public long skip(long amount){
            return readNBytes(new byte[(int)Math.max(0, Math.min(amount, available))], 0, (int)Math.max(0, Math.min(amount, available)));
        }

        @Override
        public void mark(int limit){
            marked = new int[]{chunk, position, available};
        }

        @Override
        public void reset(){
            chunk = marked[0];
            position = marked[1];
            available = marked[2];
        }
    }
}
