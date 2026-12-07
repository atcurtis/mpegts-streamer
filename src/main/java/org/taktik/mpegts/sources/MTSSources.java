package org.taktik.mpegts.sources;


import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.channels.ByteChannel;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;

import com.google.common.io.ByteSource;

public class MTSSources {
	public static MTSSource fromSources(MTSSource... sources) {
		return fromSources(1, false, sources);
	}

	public static MTSSource fromSources(int loops, MTSSource... sources) {
		return fromSources(loops, false, sources);
	}

	public static MTSSource fromSources(int loops, boolean fixContinuity, MTSSource... sources) {
		return MultiMTSSource.builder()
				.setFixContinuity(fixContinuity)
				.setSources(sources)
				.loops(loops)
				.build();
	}

	public static MTSSource from(ByteChannel channel) throws IOException {
		return ByteChannelMTSSource.builder()
				.setByteChannel(channel)
				.build();
	}

	public static ResettableMTSSource from(SeekableByteChannel channel) throws IOException {
		return SeekableByteChannelMTSSource.builder()
				.setByteChannel(channel)
				.build();
	}

	public static ResettableMTSSource from(File file) throws IOException {
		return SeekableByteChannelMTSSource.builder()
				.setByteChannel(FileChannel.open(file.toPath()))
				.build();
	}

	public static ResettableMTSSource from(ByteSource byteSource) throws IOException {
		return ByteSourceMTSSource.builder()
				.setByteSource(byteSource)
				.build();
	}

	/** Reads a {@code file:} or HTTP(S) URI: see {@link URIMTSSource}. */
	public static ResettableMTSSource from(URI uri) throws IOException {
		return URIMTSSource.builder()
				.setURI(uri)
				.build();
	}

	public static ResettableMTSSource from(URI uri, int bufferSize) throws IOException {
		return URIMTSSource.builder()
				.setURI(uri)
				.setBufferSize(bufferSize)
				.build();
	}

	public static MTSSource from(InputStream inputStream) throws IOException {
		return InputStreamMTSSource.builder()
				.setInputStream(inputStream)
				.build();
	}

	public static MTSSource loop(ResettableMTSSource source) {
		return LoopingMTSSource.builder()
				.setSource(source)
				.build();
	}

	public static MTSSource loop(ResettableMTSSource source, int maxLoops) {
		return LoopingMTSSource.builder()
				.setSource(source)
				.setMaxLoops(maxLoops)
				.build();
	}

	/** A programme of sources: see {@link ProgMTSSource}. */
	public static ProgMTSSource.ProgMTSSourceBuilder program() {
		return ProgMTSSource.builder();
	}

	/** The first variant of an on-demand HLS stream, from a master or media playlist. */
	public static HLSMTSSource hls(URI uri) throws IOException {
		return HLSMTSSource.builder().uri(uri).build();
	}

	/** Every variant of an on-demand HLS master playlist, one programme each. */
	public static MultiVariantHLSMTSSource hlsAllVariants(URI master) throws IOException {
		return MultiVariantHLSMTSSource.builder().uri(master).build();
	}

	/** {@code video} with its audio replaced by {@code audio}'s: see {@link ReDubSource}. */
	public static ReDubSource reDub(MTSSource video, MTSSource audio) {
		return ReDubSource.builder()
				.video(video)
				.audio(audio)
				.build();
	}

	/** A source with no packets: see {@link NullMTSSource}. */
	public static ResettableMTSSource nullSource() {
		return NullMTSSource.INSTANCE;
	}

}
