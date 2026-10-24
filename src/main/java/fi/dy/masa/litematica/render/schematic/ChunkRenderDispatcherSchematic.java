package fi.dy.masa.litematica.render.schematic;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

import com.mojang.blaze3d.systems.RenderSystem;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.position.LayerRange;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.Reference;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.render.IWorldSchematicRenderer;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacementManager.PlacementPart;
import fi.dy.masa.litematica.world.WorldSchematic;

public class ChunkRenderDispatcherSchematic
{
    protected record SectionRange(int min, int max)
    {
        protected static final SectionRange EMPTY = new SectionRange(0, -1);

        protected boolean isEmpty()
        {
            return this.min > this.max;
        }

        protected AABB getColumnBox(int chunkX, int chunkZ)
        {
            return new AABB(chunkX << 4, this.min << 4, chunkZ << 4, (chunkX << 4) + 16, (this.max + 1) << 4, (chunkZ << 4) + 16);
        }
    }

    protected final ConcurrentHashMap<Long, ChunkRendererSchematicVbo> chunkRenderers;
    protected final ConcurrentHashMap<Long, Boolean> pendingChunks;
    private volatile boolean pendingChunksChanged;
    protected final IWorldSchematicRenderer renderer;
    protected final IChunkRendererFactory chunkRendererFactory;
    protected final WorldSchematic world;
    protected int viewDistanceChunks;
    protected int viewDistanceBlocksSq;

    protected ChunkRenderDispatcherSchematic(WorldSchematic world, int viewDistanceChunks,
                                             IWorldSchematicRenderer worldRenderer,
                                             IChunkRendererFactory factory)
    {
        this.chunkRendererFactory = factory;
        this.chunkRenderers = new ConcurrentHashMap<>(1024, 0.9f, 2);
        this.pendingChunks = new ConcurrentHashMap<>(1024, 0.9f, 2);
        this.renderer = worldRenderer;
        this.world = world;
        this.setViewDistanceChunks(viewDistanceChunks);
    }

    protected void setViewDistanceChunks(int viewDistanceChunks)
    {
        this.viewDistanceChunks = viewDistanceChunks;
        this.viewDistanceBlocksSq = (viewDistanceChunks + 2) << 4; // Add like one extra chunk of margin just in case
        this.viewDistanceBlocksSq *= this.viewDistanceBlocksSq;
    }

    protected SectionRange getPlacementSectionRange(int chunkX, int chunkZ)
    {
        return toSectionRange(DataManager.getSchematicPlacementManager().getPlacementBoxInChunk(chunkX, chunkZ));
    }

    protected SectionRange getVisibleSectionRange(int chunkX, int chunkZ)
    {
        List<PlacementPart> parts = DataManager.getSchematicPlacementManager().getPlacementPartsInChunk(chunkX, chunkZ);

        if (parts.isEmpty())
        {
            return SectionRange.EMPTY;
        }

        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;

        for (PlacementPart part : parts)
        {
            minY = Math.min(minY, part.bb.minY());
            maxY = Math.max(maxY, part.bb.maxY());
        }

        minY = Math.max(minY, this.world.getMinY());
        maxY = Math.min(maxY, this.world.getMaxY() - 1);

        LayerRange range = DataManager.getRenderLayerRange();
        final int layerMin = range.getMinLayerBoundary();
        final int layerMax = range.getMaxLayerBoundary();

        switch (range.getAxis())
        {
            case X ->
            {
                final int minX = chunkX << 4;

                if (minX + 15 < layerMin || minX > layerMax)
                {
                    return SectionRange.EMPTY;
                }
            }
            case Y ->
            {
                minY = Math.max(minY, layerMin);
                maxY = Math.min(maxY, layerMax);
            }
            case Z ->
            {
                final int minZ = chunkZ << 4;

                if (minZ + 15 < layerMin || minZ > layerMax)
                {
                    return SectionRange.EMPTY;
                }
            }
        }

        return minY > maxY ? SectionRange.EMPTY : new SectionRange(minY >> 4, maxY >> 4);
    }

    private static SectionRange toSectionRange(@Nullable IntBoundingBox box)
    {
        return box == null ? SectionRange.EMPTY : new SectionRange(box.minY() >> 4, box.maxY() >> 4);
    }

    protected void delete()
    {
        RenderSystem.assertOnRenderThread();

        for (ChunkRendererSchematicVbo cr : this.chunkRenderers.values())
        {
//            ChunkRendererSchematicVbo chunkRenderer = this.chunkRenderers.get(key);
            if (cr != null)
            {
                cr.deleteGlResources();
            }
        }

        this.chunkRenderers.clear();
    }

//    private boolean rendererOutOfRange(ChunkRendererSchematicVbo cr)
//    {
//        if (cr == null) return false;
//
//        if (cr.getDistanceSq() > this.viewDistanceBlocksSq || cr.isEmpty())     // Also remove "Empty" chunks, and clear resources.
//        {
//            try
//            {
//                cr.deleteGlResources();
//            }
//            catch (Exception ignored) {}
//
//            return true;
//        }
//
//        return false;
//    }

    protected void removeOutOfRangeRenderers(@Nullable ChunkRenderGpuDispatcher uploaders)
    {
//        RenderSystem.assertOnRenderThread();

        if (!this.chunkRenderers.isEmpty())
        {
            int prevCount = this.chunkRenderers.size();

            try
            {
                this.chunkRenderers.entrySet()
                                   .removeIf(entry ->
                                    {
                                        ChunkRendererSchematicVbo cr = entry.getValue();

                                        if (cr != null && (cr.getDistanceSq() > this.viewDistanceBlocksSq || cr.isEmpty()))
                                        {
                                            if (uploaders != null)
                                            {
                                                ChunkPos cp = cr.getChunkPos();
                                                uploaders.removeUploader(cp.x(), cr.getSectionY(), cp.z());
                                            }
                                            try
                                            {
                                                cr.close();
                                            }
                                            catch (Exception e)
                                            {
                                                if (Reference.DEBUG_MODE)
                                                {
                                                    Litematica.debugLog("removeOutOfRangeRenderers: cr.close() threw an exception; {}", e.getLocalizedMessage());
                                                }
                                            }

                                            return true;
                                        }
                                        else
                                        {
                                            return false;
                                        }
                                    });
            }
            catch (Exception e)
            {
                if (Reference.DEBUG_MODE)
                {
                    Litematica.debugLog("removeOutOfRangeRenderers: keySet() threw an exception; {}", e.getLocalizedMessage());
                }
            }

            if (Reference.DEBUG_MODE && prevCount != this.chunkRenderers.size())
            {
                Litematica.LOGGER.warn("[Dispatch] removeOutOfRangeRenderers: [{}] -> [{}]", prevCount, this.chunkRenderers.size());
            }
        }
    }

    // Do not call getOrCreateChunkRenderer() from the PM Threads.  This is a work-around.
    // `immediate` is only to be used with 'setBlockDirty()`

    protected void scheduleChunkRender(int chunkX, int chunkZ, boolean immediate)
    {
        this.scheduleChunkRender(chunkX, chunkZ, Integer.MIN_VALUE, Integer.MAX_VALUE, immediate);
    }

    protected void scheduleChunkRender(int chunkX, int chunkZ, int minSectionY, int maxSectionY, boolean immediate)
    {
        SectionRange range = this.getPlacementSectionRange(chunkX, chunkZ);
        final int min = Math.max(range.min(), minSectionY);
        final int max = Math.min(range.max(), maxSectionY);

        for (int sectionY = min; sectionY <= max; sectionY++)
        {
            this.addPendingChunkRender(SectionPos.asLong(chunkX, sectionY, chunkZ), immediate);
        }
    }

    protected void scheduleChunkRender(int chunkX, int sectionY, int chunkZ, boolean immediate)
    {
        this.addPendingChunkRender(SectionPos.asLong(chunkX, sectionY, chunkZ), immediate);
    }

    private void addPendingChunkRender(final Long chunk, boolean immediate)
    {
        this.pendingChunks.putIfAbsent(chunk, immediate);
        this.pendingChunksChanged = true;
    }

    protected boolean consumePendingChunksChanged()
    {
        boolean changed = this.pendingChunksChanged;
        this.pendingChunksChanged = false;

        return changed;
    }

    protected int getRendererCount()
    {
        return this.chunkRenderers.size();
    }

    protected int getPendingChunkCount()
    {
        return this.pendingChunks.size();
    }

    protected boolean hasRenderer(Long chunk)
    {
        return this.chunkRenderers.containsKey(chunk);
    }

    @Nullable
    protected ChunkRendererSchematicVbo getChunkRenderer(int chunkX, int sectionY, int chunkZ)
    {
        final Long index = SectionPos.asLong(chunkX, sectionY, chunkZ);

        try
        {
            ChunkRendererSchematicVbo renderer = this.chunkRenderers.get(index);

            if (renderer == null)
            {
//                Litematica.LOGGER.warn("[Dispatch] chunkRenderer[{}, {}, {}] does not exist, factory create -->", chunkX, sectionY, chunkZ);
                renderer = this.chunkRendererFactory.create(this.world, this.renderer);

                renderer.setPosition(chunkX << 4, sectionY << 4, chunkZ << 4);
                renderer.setChunkPosition(chunkX, chunkZ);
                renderer.setNeedsUpdate(false);         // Not an immediate update

                this.chunkRenderers.put(index, renderer);
            }

            if (!this.pendingChunks.isEmpty())
            {
                Boolean immediate = this.pendingChunks.remove(index);

                if (immediate != null)
                {
                    renderer.setNeedsUpdate(immediate);
                }
            }

            return renderer;
        }
        catch (Exception e)
        {
            if (Reference.DEBUG_MODE)
            {
                Litematica.debugLog("getChunkRenderer: Exception obtaining a Chunk Renderer; {}", e.getLocalizedMessage());
            }
        }

        return null;
    }
}
