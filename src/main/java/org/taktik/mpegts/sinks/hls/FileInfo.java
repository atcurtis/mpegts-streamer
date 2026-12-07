package org.taktik.mpegts.sinks.hls;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What {@link HLSSinkStore#stat} reports about a file. Each field is empty unless it was asked for.
 *
 * @param length       the length in bytes ({@code WANTS_FILESIZE})
 * @param lastModified when it last changed ({@code WANTS_LAST_MODIFIED})
 * @param crc32        the CRC32 of its content ({@code WANTS_CRC})
 */
public record FileInfo(String name, OptionalLong length, Optional<Instant> lastModified, OptionalLong crc32) {
}
