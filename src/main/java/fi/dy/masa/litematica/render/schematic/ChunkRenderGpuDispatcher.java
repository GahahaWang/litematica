package fi.dy.masa.litematica.render.schematic;

import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

import net.minecraft.core.SectionPos;

import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.Reference;
import fi.dy.masa.litematica.render.IWorldSchematicRenderer;
import fi.dy.masa.litematica.world.WorldSchematic;

public class ChunkRenderGpuDispatcher
{
	protected final ConcurrentHashMap<Long, ChunkRenderGpuUploader> uploaders;
	protected final WorldSchematic world;
	protected final IWorldSchematicRenderer renderer;

	protected ChunkRenderGpuDispatcher(WorldSchematic world, IWorldSchematicRenderer renderer)
	{
		this.uploaders = new ConcurrentHashMap<>(1024, 0.9f, 2);
		this.world = world;
		this.renderer = renderer;
	}

	protected int size()
	{
		return this.uploaders.size();
	}

	@Nullable
	protected ChunkRenderGpuUploader getUploader(final int cx, final int sy, final int cz)
	{
		return this.uploaders.get(SectionPos.asLong(cx, sy, cz));
	}

	protected ChunkRenderGpuUploader addOrGetUploader(final int cx, final int sy, final int cz)
	{
		final Long index = SectionPos.asLong(cx, sy, cz);
		ChunkRenderGpuUploader existing = this.uploaders.get(index);

		if (existing != null)
		{
			return existing;
		}

		try
		{
			return this.uploaders.computeIfAbsent(index,
			                                      (key) ->
			                                      {
				                                      ChunkRenderGpuUploader uploader = new ChunkRenderGpuUploader(this.world, this.renderer);

				                                      uploader.setPosition(cx << 4, sy << 4, cz << 4);

				                                      return uploader;
			                                      });
		}
		catch (Exception e)
		{
			if (Reference.DEBUG_MODE)
			{
				Litematica.debugLog("addOrGetUploader: Exception obtaining a Chunk Uploader; {}", e.getLocalizedMessage());
			}
		}

		return null;
	}

	protected void removeUploader(final int cx, final int sy, final int cz)
	{
		final long index = SectionPos.asLong(cx, sy, cz);

		try
		{
			ChunkRenderGpuUploader oldUploader = this.uploaders.remove(index);

			if (oldUploader != null)
			{
				oldUploader.clear();
			}
		}
		catch (Exception e)
		{
			if (Reference.DEBUG_MODE)
			{
				Litematica.debugLog("removeUploader: Exception removing a Chunk Uploader; {}", e.getLocalizedMessage());
			}
		}
	}

	protected void destroy()
	{
		for (ChunkRenderGpuUploader uploader : this.uploaders.values())
		{
			if (uploader != null)
			{
				uploader.clear();
			}
		}

		this.uploaders.clear();
	}
}
