package org.taktik.mpegts.sources;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taktik.mpegts.HLSFixture;

public class HLSFixtureTest {

	@TempDir
	Path dir;

	@Test
	public void fixtureIsAnOnDemandLadder() throws Exception {
		URI master = HLSFixture.write(dir);
		assertEquals(2, HLSPlaylists.variants(master).size());
		for (int v = 0; v < 2; v++) {
			List<HLSPlaylists.Segment> segments = HLSPlaylists.segments(master, v);
			assertTrue(segments.size() >= 2, "variant " + v + " has " + segments.size() + " segments");
			List<Path> files = HLSFixture.segmentFiles(dir, v);
			assertEquals(segments.size(), files.size());
			for (Path file : files) {
				assertTrue(Files.exists(file), file.toString());
				assertEquals(0, Files.size(file) % 188, file.toString());
			}
		}
	}
}
