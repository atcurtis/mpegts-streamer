package org.taktik.mpegts;

import java.util.Arrays;

/** Helpers for {@code int[]}. */
public final class IntArrays {
	private IntArrays() {
	}

	/**
	 * Returns a new array of {@code length} elements, each set to {@code value}; for example a
	 * PID-indexed table where -1 marks an empty slot.
	 *
	 * @throws NegativeArraySizeException if {@code length} is negative
	 */
	public static int[] filled(int length, int value) {
		int[] array = new int[length];
		if (value != 0) {
			Arrays.fill(array, value);
		}
		return array;
	}
}
