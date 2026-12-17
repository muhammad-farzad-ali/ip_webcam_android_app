package com.farzad.simplewebcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.fail;

import java.util.Random;

import org.junit.Test;

public final class Nv21RotatorTest {

    @Test
    public void rotatesLumaAndChromaInEveryDirection() {
        Random random = new Random(12345L);
        int[][] dimensions = {
                {2, 2}, {4, 2}, {2, 4}, {4, 4}, {6, 4}, {4, 6}, {8, 6}, {640, 480}, {480, 640}
        };
        for (int[] dimension : dimensions) {
            int width = dimension[0];
            int height = dimension[1];
            byte[] source = new byte[width * height * 3 / 2];
            random.nextBytes(source);
            for (int rotation : new int[] {90, 180, 270}) {
                byte[] destination = new byte[source.length];
                Nv21Rotator.rotateInto(source, destination, width, height, rotation);
                verifyRotation(source, destination, width, height, rotation);
            }
        }
    }

    @Test
    public void roundTripsBackToTheOriginalFrame() {
        Random random = new Random(54321L);
        int width = 8;
        int height = 6;
        byte[] source = new byte[width * height * 3 / 2];
        random.nextBytes(source);

        byte[] rotated = new byte[source.length];
        byte[] restored = new byte[source.length];

        Nv21Rotator.rotateInto(source, rotated, width, height, 90);
        Nv21Rotator.rotateInto(rotated, restored, height, width, 270);
        assertArrayEquals(source, restored);

        Nv21Rotator.rotateInto(source, rotated, width, height, 270);
        Nv21Rotator.rotateInto(rotated, restored, height, width, 90);
        assertArrayEquals(source, restored);

        Nv21Rotator.rotateInto(source, rotated, width, height, 180);
        Nv21Rotator.rotateInto(rotated, restored, width, height, 180);
        assertArrayEquals(source, restored);
    }

    @Test
    public void rejectsInvalidArguments() {
        expectIllegalArgument(new byte[16], new byte[16], 4, 4, 0);
        expectIllegalArgument(new byte[16], new byte[16], 4, 3, 90);
        expectIllegalArgument(new byte[16], new byte[16], 4, 4, 360);
        expectIllegalArgument(new byte[4], new byte[24], 4, 4, 90);
        expectIllegalArgument(new byte[24], new byte[4], 4, 4, 90);

        byte[] same = new byte[24];
        try {
            Nv21Rotator.rotateInto(same, same, 4, 4, 90);
            fail("Expected IllegalArgumentException for aliased buffers");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }

    private static void verifyRotation(byte[] source, byte[] destination, int width, int height,
            int rotation) {
        int rotatedWidth = rotation == 180 ? width : height;
        int rotatedHeight = rotation == 180 ? height : width;
        int sourceFrame = width * height;
        int destinationFrame = rotatedWidth * rotatedHeight;
        boolean[] lumaSeen = new boolean[destinationFrame];

        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int dx;
                int dy;
                if (rotation == 90) {
                    dx = height - 1 - y;
                    dy = x;
                } else if (rotation == 180) {
                    dx = width - 1 - x;
                    dy = height - 1 - y;
                } else {
                    dx = y;
                    dy = width - 1 - x;
                }
                int destinationIndex = dy * rotatedWidth + dx;
                if (lumaSeen[destinationIndex]) {
                    fail("Duplicate luma destination for " + rotation + " degrees");
                }
                lumaSeen[destinationIndex] = true;
                if (destination[destinationIndex] != source[y * width + x]) {
                    fail("Luma mismatch for " + rotation + " degrees at " + x + "," + y);
                }
            }
        }

        int chromaWidth = width / 2;
        int chromaHeight = height / 2;
        int sourceChromaBase = sourceFrame;
        int destinationChromaBase = destinationFrame;
        for (int cy = 0; cy < chromaHeight; cy++) {
            for (int cx = 0; cx < chromaWidth; cx++) {
                // Rotate opposite corners of a 2x2 chroma block; both must land in one block.
                int sx = cx * 2;
                int sy = cy * 2;
                int ax;
                int ay;
                int bx;
                int by;
                if (rotation == 90) {
                    ax = height - 1 - sy;
                    ay = sx;
                    bx = height - 2 - sy;
                    by = sx + 1;
                } else if (rotation == 180) {
                    ax = width - 1 - sx;
                    ay = height - 1 - sy;
                    bx = width - 2 - sx;
                    by = height - 2 - sy;
                } else {
                    ax = sy;
                    ay = width - 1 - sx;
                    bx = sy + 1;
                    by = width - 2 - sx;
                }
                int dx = Math.min(ax, bx);
                int dy = Math.min(ay, by);
                if ((dx & 1) != 0 || (dy & 1) != 0) {
                    fail("Chroma block misalignment for " + rotation + " degrees");
                }

                int sourceBlock = cy * chromaWidth + cx;
                int destinationBlock = (dy / 2) * (rotatedWidth / 2) + (dx / 2);
                int si = sourceChromaBase + sourceBlock * 2;
                int di = destinationChromaBase + destinationBlock * 2;
                if (destination[di] != source[si] || destination[di + 1] != source[si + 1]) {
                    fail("Chroma mismatch for " + rotation + " degrees at block " + cx + "," + cy);
                }
            }
        }
    }

    private static void expectIllegalArgument(byte[] source, byte[] destination, int width, int height,
            int rotation) {
        try {
            Nv21Rotator.rotateInto(source, destination, width, height, rotation);
            fail("Expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }
    }
}
