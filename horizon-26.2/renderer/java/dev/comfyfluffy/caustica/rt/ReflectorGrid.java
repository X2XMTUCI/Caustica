package dev.comfyfluffy.caustica.rt;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Conservative broad phase for directional and local light. Use a coarse bit for each
 * 4x4x4 cube containing a candidate. The GPU still has to hit a real reflective triangle.
 * No level access, chunk tickets, readback or per-pixel search through a list of lights.
 */
public final class ReflectorGrid {
    private record Entry(int x, int y, int z, long mask, long glass, long[] voxels) {}
    // Toroidal cache, bounded even when flying for hours. Tags prevent aliasing across wraps.
    private static final AtomicReferenceArray<Entry> sections = new AtomicReferenceArray<>(64 * 64 * 64);
    private static int slot(int x, int y, int z) {
        return (x & 63) | ((y & 63) << 6) | ((z & 63) << 12);
    }

    public static void publish(int x, int y, int z, long mask, long glass, long[] voxels) {
        int i = slot(x, y, z);
        Entry old = sections.get(i);
        if ((mask | glass) != 0) sections.set(i, new Entry(x,y,z,mask,glass,voxels.clone()));
        else if (old != null && old.x == x && old.y == y && old.z == z)
            sections.compareAndSet(i, old, null);
    }

    // One nibble per receiver cell. Bits 0..2 select the possible mirror axes.
    // Unchanged shader prefix, followed by one occupancy bit per block.
    static final int PREFIX = 16 + 2048;
    static final int BYTES = PREFIX + 64 * 64 * 64 / 8;
    private final Entry[] cells = new Entry[64];
    private final ByteBuffer fine = ByteBuffer.allocate(BYTES-PREFIX).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    private final int[] projection = new int[512];
    private final long[] sources = new long[64];
    private final long[] windows = new long[64];
    private int lastOctant = -1;

    void write(ByteBuffer buffer, int offset, boolean metal, boolean glass, int x, int y, int z,
               int bx, int by, int bz, float lx, float ly, float lz) {
        buffer.putFloat(offset + 12, 0f);
        if (!metal && !glass) return;
        // Centre the 64-block window on the nearest section corner.
        int ox = ((x + 8) >> 4) - 2, oy = ((y + 8) >> 4) - 2, oz = ((z + 8) >> 4) - 2;
        int octant = (lx < 0 ? 1 : 0) | (ly < 0 ? 2 : 0) | (lz < 0 ? 4 : 0);
        boolean dirty = octant != lastOctant;
        lastOctant = octant;
        boolean any = false, hasGlass = false;
        for (int i = 0; i < 64; i++) {
            int sx = ox + (i & 3), sy = oy + ((i >> 2) & 3), sz = oz + (i >> 4);
            Entry e = sections.get(slot(sx, sy, sz));
            long mask = 0L;
            if (e != null && e.x == sx && e.y == sy && e.z == sz)
                mask = (metal ? e.mask : 0L) | (glass ? e.glass : 0L);
            Entry next = mask==0L ? null : e;
            if (cells[i] != next) {
                cells[i] = next;
                dirty = true;
            }
            long dielectric = glass && next != null ? next.glass : 0L;
            dirty |= windows[i] != dielectric;
            windows[i] = dielectric;
            hasGlass |= dielectric != 0L;
            any |= mask != 0L;
            dirty |= sources[i] != mask;
            sources[i] = mask;
        }
        if (!any) return;
        if (dirty) project(lx < 0 ? -1 : 1, ly < 0 ? -1 : 1, lz < 0 ? -1 : 1);
        buffer.putFloat(offset, (ox << 4) - bx);
        buffer.putFloat(offset + 4, (oy << 4) - by);
        buffer.putFloat(offset + 8, (oz << 4) - bz);
        // Bit 0 allows conductors; bit 1 enables the alternate solar paths through glass.
        buffer.putFloat(offset + 12, (metal ? 1 : 0) + (hasGlass ? 2 : 0));
        for (int i = 0; i < projection.length; i++) buffer.putInt(offset + 16 + 4*i, projection[i]);
        buffer.put(offset+PREFIX, fine.array());
    }

    private void project(int sx, int sy, int sz) {
        Arrays.fill(projection, 0);
        Arrays.fill(fine.array(), (byte)0);
        // Reflection and a single internal reflection both flip one axis of -L. An eight-block
        // segment reaches at most two neighbouring cells along any coordinate.
        for (int i = 0; i < 64; i++) {
            for (long bits = sources[i]; bits != 0; bits &= bits - 1) {
                int bit = Long.numberOfTrailingZeros(bits);
                int x = (i & 3)*4 + (bit & 3);
                int y = (i & 12) + ((bit >> 2) & 3);
                int z = (i >> 4)*4 + (bit >> 4);
                fine.putLong(8 * (x + 16*y + 256*z), cells[i].voxels[bit]);
                // A broken path of length <=8 touches only blocks within four
                // units of the midpoint of the two endpoints (triangle inequality).
                stamp(x-1,y-1,z-1,1,1,1,8);
                stamp(x, y, z, sx, -sy, -sz, 1);
                stamp(x, y, z, -sx, sy, -sz, 2);
                stamp(x, y, z, -sx, -sy, sz, 4);
            }
        }
    }

    private void stamp(int x, int y, int z, int dx, int dy, int dz, int axis) {
        for (int k = 0; k <= 2; k++) for (int j = 0; j <= 2; j++) for (int i = 0; i <= 2; i++) {
            int u = x+i*dx, v = y+j*dy, w = z+k*dz;
            if (((u | v | w) & ~15) != 0) continue;
            int index = u + (v << 4) + (w << 8);
            projection[index >> 3] |= axis << ((index & 7) * 4);
        }
    }
}
