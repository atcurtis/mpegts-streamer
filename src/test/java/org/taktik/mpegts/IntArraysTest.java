package org.taktik.mpegts;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

public class IntArraysTest {

	@Test
	public void everyElementHasTheValue() {
		assertArrayEquals(new int[] {-1, -1, -1, -1}, IntArrays.filled(4, -1));
		assertArrayEquals(new int[] {7, 7}, IntArrays.filled(2, 7));
	}

	@Test
	public void pidSizedTable() {
		int[] table = IntArrays.filled(0x2000, -1);
		assertEquals(0x2000, table.length);
		for (int value : table) {
			assertEquals(-1, value);
		}
	}

	@Test
	public void emptyArray() {
		assertEquals(0, IntArrays.filled(0, 5).length);
	}

	@Test
	public void eachCallReturnsANewArray() {
		assertNotSame(IntArrays.filled(3, 0), IntArrays.filled(3, 0));
	}

	@Test
	public void negativeLengthIsRejected() {
		assertThrows(NegativeArraySizeException.class, () -> IntArrays.filled(-1, 0));
	}
}
