package fi.dy.masa.litematica.render.schematic;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;
import com.google.common.collect.Queues;
import com.google.common.primitives.Doubles;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListenableFutureTask;
import org.apache.logging.log4j.Logger;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.world.phys.Vec3;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.Reference;
import fi.dy.masa.litematica.config.Configs;

public class ChunkRenderDispatcherLitematica
{
    private static final Logger LOGGER = Litematica.LOGGER;

    private static final int MAX_PENDING_UPLOADS = 96;

    private final PriorityBlockingQueue<ChunkRenderTaskSchematic> queueChunkUpdates;
    private final Queue<PendingUpload> queueChunkUploads;
	private final Queue<ChunkRenderDispatcherBuffers> freeBufferPacks;
    private final ChunkRenderWorkerLitematica renderWorker;
    private final List<ChunkRenderWorkerLitematica> workers;
    private final List<Thread> workerThreads;
    private Vec3 cameraPos;

	protected ChunkRenderDispatcherLitematica()
    {
		this.queueChunkUpdates = Queues.newPriorityBlockingQueue();
		this.queueChunkUploads = Queues.newPriorityQueue();
	    this.freeBufferPacks = Queues.newConcurrentLinkedQueue();
        this.cameraPos = Vec3.ZERO;
        this.renderWorker = new ChunkRenderWorkerLitematica(this);
        this.workers = new ArrayList<>();
        this.workerThreads = new ArrayList<>();
    }

    private static int calculateWorkerCount()
    {
        return Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 1, 3);
    }

    protected void startWorkerThreads()
    {
        if (!this.workerThreads.isEmpty())
        {
            return;
        }

        final int count = calculateWorkerCount();

        for (int i = 0; i < count; i++)
        {
            ChunkRenderWorkerLitematica worker = new ChunkRenderWorkerLitematica(this);
            Thread thread = new Thread(worker, Reference.MOD_NAME + " Chunk Renderer " + (i + 1));

            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            thread.setUncaughtExceptionHandler((t, e) -> LOGGER.error("Uncaught exception in [{}]; {}", t.getName(), e.getLocalizedMessage(), e));

            this.workers.add(worker);
            this.workerThreads.add(thread);
            thread.start();
        }

        LOGGER.info("Started {} chunk render worker thread(s)", count);
    }

    private boolean hasRunningWorkers()
    {
        for (Thread thread : this.workerThreads)
        {
            if (thread.isAlive())
            {
                return true;
            }
        }

        return false;
    }

    private int pendingUploadCount()
    {
        synchronized (this.queueChunkUploads)
        {
            return this.queueChunkUploads.size();
        }
    }

    protected void awaitUploadBacklog() throws InterruptedException
    {
        synchronized (this.queueChunkUploads)
        {
            while (this.queueChunkUploads.size() > MAX_PENDING_UPLOADS)
            {
                this.queueChunkUploads.wait();
            }
        }
    }

	protected ChunkRenderDispatcherBuffers allocateBufferPack()
	{
		ChunkRenderDispatcherBuffers pack = this.freeBufferPacks.poll();
		return pack != null ? pack : new ChunkRenderDispatcherBuffers();
	}

	protected void freeBufferPack(ChunkRenderDispatcherBuffers pack)
	{
		pack.reset();
		this.freeBufferPacks.offer(pack);
	}

    protected void setCameraPosition(Vec3 cameraPos)
    {
        this.cameraPos = cameraPos;
    }

    public Vec3 getCameraPos()
    {
        return this.cameraPos;
    }

    protected String getDebugInfo()
    {
	    return String.format("pC: %03d, pU: %03d, aB: %1d, W: %1d", this.queueChunkUpdates.size(), this.pendingUploadCount(), this.freeBufferPacks.size(), this.workerThreads.size());
    }

    protected boolean runChunkUploads(long finishTimeNano)
    {
        boolean ranTasks = false;
        final boolean compileInline = !this.hasRunningWorkers();
        final boolean unlimited = finishTimeNano == Long.MAX_VALUE;
        final boolean singleStep = finishTimeNano == 0L;
        //LOGGER.warn("[Dispatch] runChunkUploads() - queueChunkUpdates({}) // queueChunkUploads({})", this.queueChunkUpdates.size(), this.queueChunkUploads.size());
//        profiler.push("run_chunk_uploads");

        while (true)
        {
            if (!unlimited && !singleStep && finishTimeNano < System.nanoTime())
            {
                break;
            }

            boolean processedTask = false;

            if (compileInline)
            {
                ChunkRenderTaskSchematic generator = this.queueChunkUpdates.poll();

                if (generator != null)
                {
                    try
                    {
                        this.renderWorker.processTask(generator);
                        processedTask = true;
                    }
                    catch (InterruptedException e)
                    {
                        LOGGER.warn("runChunkUploads(): Process Interrupted; error message: [{}]", e.getLocalizedMessage());
                    }
                }
            }

            PendingUpload upload;

            synchronized (this.queueChunkUploads)
            {
                upload = this.queueChunkUploads.poll();

                if (upload != null && this.queueChunkUploads.size() <= MAX_PENDING_UPLOADS)
                {
                    this.queueChunkUploads.notifyAll();
                }
            }

            if (upload != null)
            {
                upload.uploadTask.run();
                processedTask = true;
                ranTasks = true;
            }

            if (singleStep || !processedTask)
            {
                break;
            }
        }

//        profiler.pop();
        return ranTasks;
    }

    /**
     * Drops the uploader's buffers for layers the new mesh no longer uses. Closing them is a render
     * thread operation, and it is queued after this task's uploads (equal distance, higher sequence)
     * so that the section keeps drawing its old geometry until the new buffers are in place.
     */
    protected ListenableFuture<Object> pruneUploaderLater(final ChunkRenderGpuUploader uploader,
                                                          final ChunkRenderDataSchematic compiledChunk,
                                                          final double distanceSq)
    {
        if (Minecraft.getInstance().isSameThread())
        {
            uploader.retainOnly(compiledChunk);
            return Futures.immediateFuture(null);
        }

        ListenableFutureTask<Object> futureTask = ListenableFutureTask.create(() -> uploader.retainOnly(compiledChunk), null);

        synchronized (this.queueChunkUploads)
        {
            this.queueChunkUploads.add(new PendingUpload(futureTask, distanceSq));
        }

        return futureTask;
    }

    protected boolean updateChunkLater(ChunkRendererSchematicVbo renderChunk)
    {
//        LOGGER.warn("[Dispatch] updateChunkLater()");
//        profiler.push("update_chunk_later");

        renderChunk.getLockCompileTask().lock();
        boolean flag1;

        try
        {
            final ChunkRenderTaskSchematic generator = renderChunk.makeCompileTaskChunkSchematic(this::getCameraPos);

            generator.addFinishRunnable(() -> ChunkRenderDispatcherLitematica.this.queueChunkUpdates.remove(generator));

            boolean flag = this.queueChunkUpdates.offer(generator);

            if (!flag)
            {
                generator.finish();
            }

            flag1 = flag;
        }
        finally
        {
            renderChunk.getLockCompileTask().unlock();
        }

//        profiler.pop();
        return flag1;
    }

    protected boolean updateChunkNow(ChunkRendererSchematicVbo chunkRenderer)
    {
//        LOGGER.warn("[Dispatch] updateChunkNow()");
//        profiler.push("update_chunk_now");

        chunkRenderer.getLockCompileTask().lock();
        boolean flag;

        try
        {
            ChunkRenderTaskSchematic generator = chunkRenderer.makeCompileTaskChunkSchematic(this::getCameraPos);

            try
            {
                this.renderWorker.processTask(generator);
            }
            catch (InterruptedException ignored) { }

            flag = true;
        }
        finally
        {
            chunkRenderer.getLockCompileTask().unlock();
        }

//        profiler.pop();
        return flag;
    }

    protected void stopChunkUpdates()
    {
//        LOGGER.warn("[Dispatch] stopChunkUpdates()");
//        profiler.push("stop_chunk_updates");
        this.clearChunkUpdates();
        this.runChunkUploads(Long.MAX_VALUE);
//        profiler.pop();
    }

    protected ChunkRenderTaskSchematic getNextChunkUpdate() throws InterruptedException
    {
        return this.queueChunkUpdates.take();
    }

    protected boolean updateTransparencyLater(ChunkRendererSchematicVbo renderChunk)
    {
//        profiler.push("update_transparency_later");

        renderChunk.getLockCompileTask().lock();
        boolean flag;

        try
        {
            final ChunkRenderTaskSchematic generator = renderChunk.makeCompileTaskTransparencySchematic(this::getCameraPos);

            if (generator == null)
            {
                flag = true;
//                profiler.pop();
                return flag;
            }

            generator.addFinishRunnable(() -> ChunkRenderDispatcherLitematica.this.queueChunkUpdates.remove(generator));

            flag = this.queueChunkUpdates.offer(generator);
        }
        finally
        {
            renderChunk.getLockCompileTask().unlock();
        }

//        profiler.pop();
        return flag;
    }

    protected ListenableFuture<Object> uploadChunkBlocks(final ChunkSectionLayer layer, final ChunkRenderDataSchematic compiledChunk,
                                                         ChunkRenderDispatcherBuffers pack, ChunkRenderGpuUploader uploader,
                                                         final double distanceSq, boolean resortOnly)
    {
//        LOGGER.warn("[Dispatch] uploadChunkBlocks layer [{}]", layer.label());
//        profiler.push("upload_chunk_blocks");
        if (Minecraft.getInstance().isSameThread())
        {
            try
            {
                this.uploadVertexBufferByBlockLayer(layer, compiledChunk, pack, uploader, uploader.createVertexSorter(this.getCameraPos(), uploader.origin()), resortOnly);
            }
            catch (Exception e)
            {
                LOGGER.warn("uploadChunkBlocks(): [Dispatch] Error uploading Vertex Buffer for layer [{}], Caught error: [{}]", layer.label(), e.toString());
            }

//            profiler.pop();
            return Futures.immediateFuture(null);
        }
        else
        {
//            profiler.popPush("upload_chunk_blocks_later");

//            ListenableFutureTask<Object> futureTask = ListenableFutureTask.create(() -> ChunkRenderDispatcherLitematica.this.uploadChunkBlocks(layer, renderChunk, compiledChunk, pack, distanceSq, resortOnly), null);
	        ListenableFutureTask<Object> futureTask = ListenableFutureTask.create(() ->
	                                                                              {
																					  try
																					  {
																						  this.uploadVertexBufferByBlockLayer(layer, compiledChunk, pack, uploader, uploader.createVertexSorter(this.getCameraPos(), uploader.origin()), resortOnly);
																					  }
																					  catch (Exception e)
																					  {
																						  LOGGER.error("uploadChunkBlocks() -> [Dispatch] uploadVertexBufferByBlockLayer: Exception: {}", e.getLocalizedMessage());
																					  }
	                                                                              }, null);

            synchronized (this.queueChunkUploads)
            {
                this.queueChunkUploads.add(new PendingUpload(futureTask, distanceSq));
//                profiler.pop();
                return futureTask;
            }
        }
    }

    protected ListenableFuture<Object> uploadChunkOverlay(final OverlayRenderType type, final ChunkRenderDataSchematic compiledChunk,
                                                          ChunkRenderDispatcherBuffers pack, ChunkRenderGpuUploader uploader,
                                                          final double distanceSq, boolean resortOnly)
    {
//        LOGGER.warn("[Dispatch] uploadChunkOverlay type [{}]", type.name());
//        profiler.push("upload_chunk_overlay");

        if (Minecraft.getInstance().isSameThread())
        {
            try
            {
                this.uploadVertexBufferByType(type, compiledChunk, pack, uploader, uploader.createVertexSorter(this.getCameraPos(), uploader.origin()), resortOnly);
            }
            catch (Exception e)
            {
                // TODO --> This one will throw if it's not sorted as Translucent,
                //  but it will cause a crash during draw() --> Ignored
                LOGGER.error("uploadChunkOverlay(): [Dispatch] Error uploading Vertex Buffer for overlay type [{}], Caught error: [{}]", type.name(), e.toString());
            }

//            profiler.pop();
            return Futures.immediateFuture(null);
        }
        else
        {
//            profiler.popPush("upload_chunk_overlay_later");
//            ListenableFutureTask<Object> futureTask = ListenableFutureTask.<Object>create(() -> ChunkRenderDispatcherLitematica.this.uploadChunkOverlay(type, renderChunk, compiledChunk, pack, distanceSq, resortOnly), null);
	        ListenableFutureTask<Object> futureTask = ListenableFutureTask.<Object>create(() ->
	                                                                                      {
																							  try
																							  {
																								  this.uploadVertexBufferByType(type, compiledChunk, pack, uploader, uploader.createVertexSorter(this.getCameraPos(), uploader.origin()), resortOnly);
																							  }
																							  catch (Exception e)
																							  {
																								  LOGGER.error("uploadChunkOverlay() -> [Dispatch] uploadVertexBufferByType: Exception: {}", e.getLocalizedMessage());;
																							  }
	                                                                                      }, null);

            synchronized (this.queueChunkUploads)
            {
                this.queueChunkUploads.add(new PendingUpload(futureTask, distanceSq));
//                profiler.pop();
                return futureTask;
            }
        }
    }

    private void uploadVertexBufferByBlockLayer(final ChunkSectionLayer layer, final ChunkRenderDataSchematic compiledChunk,
                                                ChunkRenderDispatcherBuffers pack, ChunkRenderGpuUploader uploader,
                                                final VertexSorting sorter, boolean resortOnly)
            throws InterruptedException
    {
//        LOGGER.warn("[Dispatch] uploadVertexBufferByBlockLayer layer [{}]", layer.label());
//        profiler.push("upload_vbo_layer_"+layer.label());

        ByteBufferBuilder allocator = pack.allocatorCache().getAllocator(layer);
        final ChunkMeshDataSchematic chunkMeshData = compiledChunk.getMeshDataCache();
        MeshData meshData = chunkMeshData.getMeshDataOrNull(layer);
        boolean useResorting = Configs.Visuals.RENDER_ENABLE_TRANSLUCENT_RESORTING.getBooleanValue();

        if (allocator == null)
        {
            LOGGER.error("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> ALLOC NULL", layer.label());
	        pack.allocatorCache().closeByBlockLayer(layer);
            compiledChunk.setBlockLayerUnused(layer);
//            profiler.pop();
            throw new InterruptedException("BufferAllocators are invalid");
        }

        if (meshData == null)
        {
            LOGGER.error("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> MESHDATA NULL", layer.label());
            compiledChunk.setBlockLayerUnused(layer);
//            profiler.pop();
            return;
        }

        if (resortOnly == false)
        {
//            LOGGER.error("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> UPLOAD", layer.label());
            uploader.uploadBuffersByLayer(layer, meshData, useResorting);
        }

        if (layer == ChunkSectionLayer.TRANSLUCENT && useResorting)
        {
            MeshData.SortState sorting = chunkMeshData.getTransparentSortingDataForBlockLayer(layer);

            if (sorting == null)
            {
                sorting = meshData.sortQuads(allocator, sorter);

                if (sorting == null)
                {
//                    profiler.pop();
                    LOGGER.error("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> SORT FAILURE", layer.label());
                    throw new InterruptedException("Sort State failed to sortQuads()");
                }

                chunkMeshData.setTransparentSortingDataForBlockLayer(layer, sorting);
            }

            ByteBufferBuilder.Result result = sorting.buildSortedIndexBuffer(allocator, sorter);

            if (result != null)
            {
//                LOGGER.warn("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> UPLOAD INDEX", layer.label());
                uploader.uploadIndexByBlockLayer(layer, result);
                result.close();
            }
        }

//        LOGGER.warn("[Dispatch] uploadVertexBufferByBlockLayer layer [{}] --> DONE", layer.label());
//        profiler.pop();
    }

    private void uploadVertexBufferByType(final OverlayRenderType type, final ChunkRenderDataSchematic compiledChunk,
                                          ChunkRenderDispatcherBuffers pack, ChunkRenderGpuUploader uploader,
                                          final VertexSorting sorter, boolean resortOnly)
            throws InterruptedException
    {
//        LOGGER.warn("[Dispatch] uploadVertexBufferByType type [{}]", type.name());
//        profiler.push("upload_vbo_overlay_"+type.name());
        ByteBufferBuilder allocator = pack.allocatorCache().getAllocator(type);
        final ChunkMeshDataSchematic chunkMeshData = compiledChunk.getMeshDataCache();
        MeshData meshData = chunkMeshData.getMeshDataOrNull(type);
        boolean useResorting = false;

        if (allocator == null)
        {
            LOGGER.error("[Dispatch] uploadVertexBufferByType type [{}] --> ALLOC NULL", type.name());
	        pack.allocatorCache().closeByType(type);
            compiledChunk.setOverlayTypeUnused(type);
//            profiler.pop();
            throw new InterruptedException("BufferAllocators are invalid");
        }

        if (meshData == null)
        {
            LOGGER.error("[Dispatch] uploadVertexBufferByType type [{}] --> MESHDATA NULL", type.name());
            compiledChunk.setOverlayTypeUnused(type);
//            profiler.pop();
            return;
        }

        if (resortOnly == false)
        {
//            LOGGER.warn("[Dispatch] uploadVertexBufferByType type [{}] --> UPLOAD", type.name());
            uploader.uploadBuffersByType(type, meshData, useResorting);
        }

        if (type.translucent() && useResorting)
        {
            MeshData.SortState sorting = chunkMeshData.getTransparentSortingDataForOverlay(type);

            if (sorting == null)
            {
                sorting = meshData.sortQuads(allocator, sorter);

                if (sorting == null)
                {
//                    profiler.pop();
                    //LOGGER.warn("[Dispatch] uploadVertexBufferByType type [{}] --> SORT FAILURE", type.name());
                    throw new InterruptedException("Sort State failed to sortQuads()");
                }

                chunkMeshData.setTransparentSortingDataForOverlay(type, sorting);
            }

            ByteBufferBuilder.Result result = sorting.buildSortedIndexBuffer(allocator, sorter);

            if (result != null)
            {
                //LOGGER.warn("[Dispatch] uploadVertexBufferByType type [{}] --> UPLOAD INDEX", type.name());
                uploader.uploadIndexByType(type, result);
                result.close();
            }
        }

//        LOGGER.warn("[Dispatch] uploadVertexBufferByType type [{}] --> DONE", type.name());
//        profiler.pop();
    }

    protected void clearChunkUpdates()
    {
        while (this.queueChunkUpdates.isEmpty() == false)
        {
            ChunkRenderTaskSchematic generator = this.queueChunkUpdates.poll();

            if (generator != null)
            {
                generator.finish();
            }
        }
    }

    public boolean hasChunkUpdates()
    {
        return this.queueChunkUpdates.isEmpty() && this.queueChunkUploads.isEmpty();
    }

    protected void stopWorkerThreads()
    {
//        LOGGER.warn("[Dispatch] stopWorkerThreads()");
        for (ChunkRenderWorkerLitematica worker : this.workers)
        {
            worker.notifyToStop();
        }

        for (Thread thread : this.workerThreads)
        {
            thread.interrupt();
        }

        for (Thread thread : this.workerThreads)
        {
            try
            {
                thread.join(500L);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                break;
            }
        }

        this.workers.clear();
        this.workerThreads.clear();
        this.clearChunkUpdates();
        this.clearChunkUploads();
    }

    private void clearChunkUploads()
    {
        synchronized (this.queueChunkUploads)
        {
            PendingUpload upload;

            while ((upload = this.queueChunkUploads.poll()) != null)
            {
                upload.uploadTask.cancel(false);
            }

            this.queueChunkUploads.notifyAll();
        }
    }

    protected static class PendingUpload implements Comparable<PendingUpload>
    {
        private static final AtomicLong SEQUENCE = new AtomicLong();

        private final ListenableFutureTask<Object> uploadTask;
        private final double distanceSq;
        private final long sequence;

        public PendingUpload(ListenableFutureTask<Object> uploadTaskIn, double distanceSqIn)
        {
            this.uploadTask = uploadTaskIn;
            this.distanceSq = distanceSqIn;
            this.sequence = SEQUENCE.getAndIncrement();
        }

        public int compareTo(PendingUpload other)
        {
            int result = Doubles.compare(this.distanceSq, other.distanceSq);
            return result != 0 ? result : Long.compare(this.sequence, other.sequence);
        }
    }
}
