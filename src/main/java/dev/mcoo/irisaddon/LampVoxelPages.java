package dev.mcoo.irisaddon;

import com.mojang.blaze3d.opengl.GlStateManager;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/**
 * Sparse off-window lamp volumes. The first 32 z slices of one RG8 texture
 * hold 64 page tables. The remaining 3584 slots each store one non-air
 * 16-cube. Overlapping lights share pages, never alias world coordinates.
 * All mutations, uploads and reads are on the client render thread.
 */
final class LampVoxelPages {
    private static final int SIDE = 32, TABLE_COUNT = 64, FIRST_SLOT = 512;
    private static final long BUDGET_NS = 800_000L;
    private static final int RETRY_FRAMES = 120;
    private final GpuVoxelGrid owner;
    private final Map<Long, Volume> lamps = new HashMap<>();
    private final Map<Long, Page> pages = new HashMap<>();
    private final BitSet tables = new BitSet(TABLE_COUNT);
    private final BitSet slots = new BitSet(4096);
    private final ArrayDeque<Volume> pending = new ArrayDeque<>();
    private int texture, frame = -1;
    private long serial;
    private boolean failed;
    private ByteBuffer tableBuffer;

    LampVoxelPages(GpuVoxelGrid owner) { this.owner = owner; }

    private static final class Page {
        int refs, slot;
        boolean valid;
    }

    static final class Volume {
        final int x, y, z, nx, ny, nz, table;
        final BeamSectionMask mask;
        final short[] entries;
        final BitSet dirty;
        final BitSet retained;
        long version;
        int lastSeen, retryFrame;
        boolean queued, waitingForSpace;

        Volume(int x, int y, int z, int nx, int ny, int nz, int table, BeamSectionMask mask) {
            this.mask = mask;
            this.x = x; this.y = y; this.z = z;
            this.nx = nx; this.ny = ny; this.nz = nz;
            this.table = table;
            entries = new short[nx * ny * nz];
            dirty = new BitSet(entries.length);
            retained = new BitSet(entries.length);
            for (int i = 0; i < entries.length; i++) {
                if (mask.touches(x+i%nx, y+i/nx%ny, z+i/(nx*ny))) dirty.set(i);
            }
        }

        int index(int sx, int sy, int sz) {
            return sx - x + nx * ((sy - y) + ny * (sz - z));
        }

        long key(int i) {
            return SectionPos.asLong(x + i % nx, y + i / nx % ny, z + i / (nx * ny));
        }
    }

    // Bound both the finite aperture and the far disk, including the shader's
    // radial padding. Sections outside the client's loaded terrain are air.
    Volume request(BlockPos lamp, VolumetricBeam beam) {
        if (failed) return null;
        var a = beam.axis();
        long key = lamp.asLong();
        Volume v = lamps.get(key);
        double slope = 1.04 * Math.max(1, beam.aspectY()) * beam.tanHalf();
        double radius = 1.04 * Math.max(1, beam.aspectY()) *
                ((beam.isLaser() ? beam.apertureRadius() : 0) + beam.tanHalf() * beam.coneLength());
        double near = 1.04 * Math.max(1, beam.aspectY()) *
                ((beam.isLaser() ? beam.apertureRadius() : 0) + Math.abs(beam.startOffset() * beam.tanHalf()));
        double bx = beam.originX(), by = beam.originY(), bz = beam.originZ();
        BeamSectionMask mask = new BeamSectionMask(bx, by, bz, a.x, a.y, a.z, beam.range(), near, slope);
        if (v != null && v.mask.covers(mask)) {
            v.lastSeen = VolumetricBeamCollector.frame();
            if (v.waitingForSpace) {
                if (v.lastSeen - v.retryFrame < 0) return null;
                v.waitingForSpace = false;
                enqueue(v);
            }
            return v.queued ? null : v;
        }
        if (v != null) {
            // Keep a tight footprint for stationary lights. Only expand the
            // volume once this lamp actually changes pose or size.
            mask = mask.withAimMargin();
            release(v);
            lamps.remove(key);
        }
        double ex = bx + a.x * beam.range(), ey = by + a.y * beam.range(), ez = bz + a.z * beam.range();
        double rx = radius * Math.sqrt(Math.max(0, 1 - a.x * a.x));
        double ry = radius * Math.sqrt(Math.max(0, 1 - a.y * a.y));
        double rz = radius * Math.sqrt(Math.max(0, 1 - a.z * a.z));
        int x, y, z, nx, ny, nz;
        for (;;) {
            double pad = 1 + mask.padding();
            x = section(Math.min(bx-near, ex-rx)-pad);
            y = section(Math.min(by-near, ey-ry)-pad);
            z = section(Math.min(bz-near, ez-rz)-pad);
            nx = section(Math.max(bx+near, ex+rx)+pad)-x+1;
            ny = section(Math.max(by+near, ey+ry)+pad)-y+1;
            nz = section(Math.max(bz+near, ez+rz)+pad)-z+1;
            if (nx >= 1 && ny >= 1 && nz >= 1 && nx <= SIDE && ny <= SIDE && nz <= SIDE) break;
            if (mask.padding() == 0) return null;
            mask = new BeamSectionMask(bx, by, bz, a.x, a.y, a.z, beam.range(), near, slope);
        }
        int table = tables.nextClearBit(0);
        if (table >= TABLE_COUNT) return null;
        tables.set(table);
        v = new Volume(x, y, z, nx, ny, nz, table, mask);
        lamps.put(key, v);
        enqueue(v);
        v.lastSeen = VolumetricBeamCollector.frame();
        return null;
    }

    private static int section(double coord) { return (int)Math.floor(coord / 16); }

    private void enqueue(Volume v) {
        if (!v.queued && !v.waitingForSpace) {
            v.queued = true;
            pending.addLast(v);
        }
    }

    void changed(int x, int y, int z) {
        if (lamps.isEmpty()) return;
        for (Volume v : lamps.values()) {
            if (x < v.x || x >= v.x + v.nx || z < v.z || z >= v.z + v.nz) continue;
            boolean column = y == Integer.MIN_VALUE;
            int end = column ? v.y + v.ny : y + 1;
            for (int sy = column ? v.y : y; sy < end; sy++) {
                if (sy < v.y || sy >= v.y + v.ny) continue;
                if (!v.mask.touches(x, sy, z)) continue;
                int i = v.index(x, sy, z);
                Page p = pages.get(v.key(i));
                if (p != null) p.valid = false;
                v.dirty.set(i);
                enqueue(v);
            }
        }
    }

    // Called once before beam draws. Never expose a partly populated table.
    void sync(ClientLevel level) {
        int now = VolumetricBeamCollector.frame();
        if (now == frame || failed || lamps.isEmpty()) return;
        frame = now;
        lamps.values().removeIf(v -> {
            if (now - v.lastSeen <= 3) return false;
            release(v);
            return true;
        });
        if (pending.isEmpty()) return;
        int pbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
            GpuVoxelGrid.resetUnpackState();
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + owner.textureUnit());
            IrisPipelineAccess.drainGlErrors();
            if (texture == 0) allocate();
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
            long start = System.nanoTime();
            int attempts = pending.size();
            while (attempts-- > 0) {
                Volume v = pending.removeFirst();
                v.queued = false;
                int i = v.dirty.nextSetBit(0);
                while (i >= 0) {
                    if (!load(level, v, i)) {
                        // Several half-built tables can otherwise hold all slots
                        // indefinitely without a single usable GPU result.
                        v.dirty.or(v.retained);
                        releasePages(v);
                        v.waitingForSpace = true;
                        v.retryFrame = now + RETRY_FRAMES + v.table;
                        break;
                    }
                    v.dirty.clear(i);
                    i = v.dirty.nextSetBit(i + 1);
                    if (System.nanoTime() - start >= BUDGET_NS) break;
                }
                if (i < 0) publish(v);
                else enqueue(v);
                if (System.nanoTime() - start >= BUDGET_NS) break;
            }
            if (GL11.glGetError() != GL11.GL_NO_ERROR) throw new IllegalStateException("Lamp volume upload");
        } catch (RuntimeException e) {
            failed = true;
            clear();
            McooLightIrisAddon.LOGGER.warn("远灯体素上传失败，保留 CPU 遮挡", e);
        } finally {
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            GlStateManager._activeTexture(GL13.GL_TEXTURE0);
            if (pbo != 0) GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pbo);
        }
    }

    private void allocate() {
        tableBuffer = BufferUtils.createByteBuffer(SIDE * SIDE * SIDE * 2);
        texture = GlStateManager._genTexture();
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, texture);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL30.GL_RG8, 256, 256, 256, 0,
                GL30.GL_RG, GL11.GL_UNSIGNED_BYTE, (ByteBuffer)null);
        if (texture == 0 || GL11.glGetError() != 0) throw new IllegalStateException("Lamp volume allocation");
    }

    private boolean load(ClientLevel level, Volume v, int i) {
        long key = v.key(i);
        Page p = pages.computeIfAbsent(key, k -> new Page());
        if (!v.retained.get(i)) {
            v.retained.set(i);
            p.refs++;
        }
        if (!p.valid) {
            int x = SectionPos.x(key), y = SectionPos.y(key), z = SectionPos.z(key);
            int index = level.getSectionIndexFromSectionY(y);
            LevelChunkSection section = index >= 0 && index < level.getSectionsCount() && level.hasChunk(x, z)
                    ? level.getChunk(x, z).getSection(index) : null;
            if (section == null || section.hasOnlyAir()) {
                slots.clear(p.slot);
                p.slot = 0;
            } else {
                if (p.slot == 0) {
                    int free = slots.nextClearBit(FIRST_SLOT);
                    if (free >= 4096) return false;
                    slots.set(free);
                    p.slot = free;
                }
                GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D, 0, (p.slot & 15) * 16,
                        (p.slot >> 4 & 15) * 16, (p.slot >> 8) * 16, 16, 16, 16,
                        GL30.GL_RG, GL11.GL_UNSIGNED_BYTE, owner.encodeSection(level, section, x, y, z));
            }
            p.valid = true;
        }
        v.entries[i] = (short)p.slot;
        return true;
    }

    private void publish(Volume v) {
        tableBuffer.clear();
        for (short slot : v.entries) tableBuffer.put((byte)slot).put((byte)(slot >>> 8));
        tableBuffer.flip();
        GL12.glTexSubImage3D(GL12.GL_TEXTURE_3D, 0, (v.table & 7) * SIDE, (v.table >> 3) * SIDE, 0,
                v.nx, v.ny, v.nz, GL30.GL_RG, GL11.GL_UNSIGNED_BYTE, tableBuffer);
        v.version = ++serial;
    }

    int texture() { return texture; }

    private void release(Volume v) {
        pending.remove(v);
        tables.clear(v.table);
        releasePages(v);
    }

    private void releasePages(Volume v) {
        for (int i = v.retained.nextSetBit(0); i >= 0; i = v.retained.nextSetBit(i+1)) {
            long key = v.key(i);
            Page p = pages.get(key);
            if (--p.refs == 0) {
                slots.clear(p.slot);
                pages.remove(key);
            }
        }
        v.retained.clear();
    }

    void clear() {
        pages.clear();
        lamps.clear();
        pending.clear();
        slots.clear();
        tables.clear();
        frame = -1;
    }

    void destroy() {
        clear();
        if (texture > 0) GlStateManager._deleteTexture(texture);
        texture = 0;
        failed = false;
    }
}
