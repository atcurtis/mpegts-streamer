package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.File;

import org.junit.jupiter.api.Test;

public class PlaceHolderMTSSourceTest {

	private static File sample() throws Exception {
		return new File(PlaceHolderMTSSourceTest.class.getResource("/file_example_MP4_480_1_5MG.ts").toURI());
	}

	@Test
	public void nullSourceIsEmptyAndResettable() throws Exception {
		MTSSource source = MTSSources.nullSource();
		assertNull(source.nextPacket());
		((ResettableMTSSource) source).reset();
		assertNull(source.nextPacket());
		source.close();
		assertNull(source.nextPacket());
	}

	@Test
	public void emptyPlaceHolderEnds() throws Exception {
		assertNull(new PlaceHolderMTSSource().nextPacket());
	}

	@Test
	public void placeHolderPlaysTheSourceSetLater() throws Exception {
		PlaceHolderMTSSource holder = new PlaceHolderMTSSource();
		assertNull(holder.nextPacket());
		holder.setSource(MTSSources.from(sample()));
		assertNotNull(holder.nextPacket());
		holder.close();
	}

	@Test
	public void setSourceHandsBackTheOneItReplaces() throws Exception {
		PlaceHolderMTSSource holder = new PlaceHolderMTSSource();
		MTSSource first = MTSSources.from(sample());
		assertNull(holder.setSource(first));
		assertSame(first, holder.setSource(MTSSources.nullSource()));
		first.close();
	}

	@Test
	public void closeClosesTheSource() throws Exception {
		PlaceHolderMTSSource holder = new PlaceHolderMTSSource();
		MTSSource inner = MTSSources.from(sample());
		holder.setSource(inner);
		holder.close();
		assertThrows(IllegalStateException.class, inner::nextPacket);
	}
}
