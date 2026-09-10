package fi.dy.masa.litematica.render.schematic;

import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

public class GpuBufferCache implements AutoCloseable
{
    private final ConcurrentHashMap<ChunkSectionLayer, ChunkRenderGpuBuffers> blockBuffers;
    private final ConcurrentHashMap<OverlayRenderType, ChunkRenderGpuBuffers> overlayBuffers;

    protected GpuBufferCache()
    {
	    this.blockBuffers = new ConcurrentHashMap<>(ByteBufferBuilderCache.BLOCK_LAYERS.size(), 0.9f, 1);
	    this.overlayBuffers = new ConcurrentHashMap<>(ByteBufferBuilderCache.TYPES.size(), 0.9f, 1);
    }

    protected boolean hasBuffers(ChunkSectionLayer layer)
    {
        return this.blockBuffers.containsKey(layer);
    }

    protected boolean hasBuffers(OverlayRenderType type)
    {
        return this.overlayBuffers.containsKey(type);
    }

    protected void saveBuffers(ChunkSectionLayer layer, @Nonnull ChunkRenderGpuBuffers newBuffer)
    {
        ChunkRenderGpuBuffers remove = this.blockBuffers.put(layer, newBuffer);

        if (remove != null)
        {
            try
            {
                remove.close();
            }
            catch (Exception err)
            {
                throw new RuntimeException("Exception closing Block Layer " + layer.label() + " Buffers; " + err.getMessage());
            }
        }
    }

    protected void saveBuffers(OverlayRenderType type, @Nonnull ChunkRenderGpuBuffers newBuffer)
    {
        ChunkRenderGpuBuffers remove = this.overlayBuffers.put(type, newBuffer);

        if (remove != null)
        {
            try
            {
                remove.close();
            }
            catch (Exception err)
            {
                throw new RuntimeException("Exception closing Overlay Type "+type.name()+" Buffers; "+ err.getMessage());
            }
        }
    }

    @Nullable
    protected ChunkRenderGpuBuffers getBuffersOrNull(ChunkSectionLayer layer)
    {
        return this.blockBuffers.get(layer);
    }

    @Nullable
    protected ChunkRenderGpuBuffers getBuffersOrNull(OverlayRenderType type)
    {
        return this.overlayBuffers.get(type);
    }

    protected void clearAll()
    {
//        Litematica.LOGGER.warn("GpuBufferCache clearAll()");
        this.blockBuffers.forEach(
                (layer, buffers) ->
                {
                    try
                    {
                        buffers.close();
                    }
                    catch (Exception err)
                    {
                        throw new RuntimeException("Exception closing Block Layer "+layer.label()+" Buffers; "+ err.getMessage());
                    }
                }
        );
        this.blockBuffers.clear();

        this.overlayBuffers.forEach(
                (type, buffers) ->
                {
                    try
                    {
                        buffers.close();
                    }
                    catch (Exception err)
                    {
                        throw new RuntimeException("Exception closing Overlay Type "+type.name()+" Buffers; "+ err.getMessage());
                    }
                }
        );
        this.overlayBuffers.clear();
    }

    /**
     * Drops the buffers for the layers and overlay types the freshly compiled mesh no longer uses.
     * Meant to run after that mesh has been uploaded, so that a rebuild never leaves the section with
     * nothing to draw.
     */
    protected void removeUnused(@Nonnull ChunkRenderDataSchematic compiledChunk)
    {
        this.blockBuffers.entrySet().removeIf(
                (entry) ->
                {
                    if (!compiledChunk.isBlockLayerEmpty(entry.getKey()))
                    {
                        return false;
                    }

                    try
                    {
                        entry.getValue().close();
                    }
                    catch (Exception err)
                    {
                        throw new RuntimeException("Exception closing Block Layer "+entry.getKey().label()+" Buffers; "+ err.getMessage());
                    }

                    return true;
                });

        this.overlayBuffers.entrySet().removeIf(
                (entry) ->
                {
                    if (!compiledChunk.isOverlayTypeEmpty(entry.getKey()))
                    {
                        return false;
                    }

                    try
                    {
                        entry.getValue().close();
                    }
                    catch (Exception err)
                    {
                        throw new RuntimeException("Exception closing Overlay Type "+entry.getKey().name()+" Buffers; "+ err.getMessage());
                    }

                    return true;
                });
    }

    protected boolean isEmpty()
    {
        return this.blockBuffers.isEmpty() && this.overlayBuffers.isEmpty();
    }

    @Override
    public void close() throws Exception
    {
        this.clearAll();
    }
}
