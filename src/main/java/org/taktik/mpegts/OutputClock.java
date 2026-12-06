package org.taktik.mpegts;

import java.time.Duration;

/** The time source used by {@link Streamer} for its output timebase. Replaced in tests. */
interface OutputClock {
	long nanoTime();

	void sleepNanos(long nanos) throws InterruptedException;

	static OutputClock system() {
		return new OutputClock() {
			@Override
			public long nanoTime() {
				return System.nanoTime();
			}

			@Override
			public void sleepNanos(long nanos) throws InterruptedException {
				if (nanos > 0) {
					Thread.sleep(Duration.ofNanos(nanos));
				}
			}
		};
	}
}
