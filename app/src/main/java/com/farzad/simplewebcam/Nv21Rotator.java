package com.farzad.simplewebcam;

/**
 * Rotates a camera preview frame in NV21 format without converting it to a bitmap.
 *
 * <p>NV21 stores a full-size luma plane followed by half-size interleaved V/U chroma
 * samples. Rotating the luma plane and the 2x2 chroma blocks directly is much cheaper
 * than decoding the frame to RGB and encoding it again.</p>
 */
final class Nv21Rotator {

    private Nv21Rotator() {
    }

    /**
     * Rotates {@code source} clockwise by {@code rotation} degrees into {@code destination}.
     * Dimensions must be even and the buffers must be distinct and large enough for a full frame.
     */
    static void rotateInto(byte[] source, byte[] destination, int width, int height, int rotation) {
        if (source == null || destination == null) {
            throw new NullPointerException("source and destination are required");
        }
        if (source == destination) {
            throw new IllegalArgumentException("source and destination must be different buffers");
        }
        if (rotation != 90 && rotation != 180 && rotation != 270) {
            throw new IllegalArgumentException("Unsupported rotation: " + rotation);
        }
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("Dimensions must be positive and even");
        }

        int frameSize = width * height;
        int frameBytes = frameSize * 3 / 2;
        if (source.length < frameBytes || destination.length < frameBytes) {
            throw new IllegalArgumentException("Buffer is too small for the frame");
        }

        boolean swapDimensions = rotation != 180;
        int rotatedWidth = swapDimensions ? height : width;
        int rotatedHeight = swapDimensions ? width : height;

        rotateLuma(source, destination, width, height, rotation, rotatedWidth, rotatedHeight);
        rotateChroma(source, destination, width, height, rotation, rotatedWidth, rotatedHeight);
    }

    private static void rotateLuma(byte[] source, byte[] destination, int width, int height,
            int rotation, int rotatedWidth, int rotatedHeight) {
        if (rotation == 90) {
            // destination (x, y) <- source (y, height - 1 - x)
            for (int y = 0; y < rotatedHeight; y++) {
                int destinationRow = y * rotatedWidth;
                for (int x = 0; x < rotatedWidth; x++) {
                    destination[destinationRow + x] = source[(height - 1 - x) * width + y];
                }
            }
        } else if (rotation == 180) {
            for (int y = 0; y < height; y++) {
                int sourceRow = (height - 1 - y) * width;
                int destinationRow = y * width;
                for (int x = 0; x < width; x++) {
                    destination[destinationRow + x] = source[sourceRow + width - 1 - x];
                }
            }
        } else {
            // 270 degrees clockwise: destination (x, y) <- source (width - 1 - y, x)
            for (int y = 0; y < rotatedHeight; y++) {
                int destinationRow = y * rotatedWidth;
                int sourceColumn = width - 1 - y;
                for (int x = 0; x < rotatedWidth; x++) {
                    destination[destinationRow + x] = source[x * width + sourceColumn];
                }
            }
        }
    }

    private static void rotateChroma(byte[] source, byte[] destination, int width, int height,
            int rotation, int rotatedWidth, int rotatedHeight) {
        int chromaWidth = width / 2;
        int chromaHeight = height / 2;
        int rotatedChromaWidth = rotatedWidth / 2;
        int sourceBase = width * height;
        int destinationBase = rotatedWidth * rotatedHeight;

        for (int cy = 0; cy < chromaHeight; cy++) {
            for (int cx = 0; cx < chromaWidth; cx++) {
                int destinationX;
                int destinationY;
                if (rotation == 90) {
                    destinationX = chromaHeight - 1 - cy;
                    destinationY = cx;
                } else if (rotation == 180) {
                    destinationX = chromaWidth - 1 - cx;
                    destinationY = chromaHeight - 1 - cy;
                } else {
                    destinationX = cy;
                    destinationY = chromaWidth - 1 - cx;
                }

                int sourceIndex = sourceBase + (cy * chromaWidth + cx) * 2;
                int destinationIndex =
                        destinationBase + (destinationY * rotatedChromaWidth + destinationX) * 2;
                destination[destinationIndex] = source[sourceIndex];
                destination[destinationIndex + 1] = source[sourceIndex + 1];
            }
        }
    }
}
