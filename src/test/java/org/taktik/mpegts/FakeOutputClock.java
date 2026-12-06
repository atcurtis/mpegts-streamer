package org.taktik.mpegts;

/** A clock for tests: sleeping advances the time instantly. */
final class FakeOutputClock implements OutputClock {
	private volatile long nanos;

	FakeOutputClock(long startNanos) {
		this.nanos = startNanos;
	}

	@Override
	public long nanoTime() {
		return nanos;
	}

	@Override
	public synchronized void sleepNanos(long sleep) {
		if (sleep > 0) {
			nanos += sleep;
		}
	}

	synchronized void advanceNanos(long delta) {
		nanos += delta;
	}
}
