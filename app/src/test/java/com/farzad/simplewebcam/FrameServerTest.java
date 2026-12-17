package com.farzad.simplewebcam;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

public final class FrameServerTest {

    @Test(timeout = 15000)
    public void servesThePageAndRejectsOtherRoutes() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();
        try {
            try (Socket socket = connect(port)) {
                send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
                String response = readUntilEof(socket);
                assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"));
                assertTrue(response.contains("Content-Type: text/html; charset=utf-8\r\n"));
                assertTrue(response.contains("<img id=\"a\""));
                assertTrue(response.contains("/frame?t="));
                assertTrue(response.contains("id=\"battery\""));
                assertTrue(response.contains("/battery?t="));
                assertTrue(response.contains("Content-Length: "));
            }

            try (Socket socket = connect(port)) {
                send(socket, "GET /missing HTTP/1.1\r\nHost: test\r\n\r\n");
                assertTrue(readUntilEof(socket).startsWith("HTTP/1.1 404 Not Found\r\n"));
            }

            try (Socket socket = connect(port)) {
                send(socket, "POST / HTTP/1.1\r\nHost: test\r\nContent-Length: 0\r\n\r\n");
                assertTrue(readUntilEof(socket).startsWith("HTTP/1.1 405 Method Not Allowed\r\n"));
            }
        } finally {
            server.stop();
        }
    }

    @Test(timeout = 15000)
    public void servesTheLatestBatteryStatusAsPlainText() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();
        try {
            server.setBatteryStatus("Battery: 79% - Charging (USB)");
            String first = fetchText(port, "/battery?ignored=1");
            assertTrue(first.startsWith("HTTP/1.1 200 OK\r\n"));
            assertTrue(first.contains("Content-Type: text/plain; charset=utf-8\r\n"));
            assertTrue(first.endsWith("\r\n\r\nBattery: 79% - Charging (USB)"));

            server.setBatteryStatus("Battery: 78% - On battery");
            String second = fetchText(port, "/battery");
            assertTrue(second.endsWith("\r\n\r\nBattery: 78% - On battery"));
        } finally {
            server.stop();
        }
    }

    @Test(timeout = 15000)
    public void frameRequestReturnsOneFreshJpegAndClosesTheConnection() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();
        Socket socket = connect(port);
        FramePublisher publisher = null;
        try {
            // An older frame exists, and another frame is published while the request is still
            // being sent. The response must not be either of those stale frames.
            server.publishFrame(new byte[] {1, 1, 1});
            send(socket, "GET /frame?ignored=1 HTTP/1.1\r\nHost: test\r\n");
            awaitTrue(server, true);
            server.publishFrame(new byte[] {2, 2, 2});
            send(socket, "\r\n");

            // Keep publishing fresh frames until the response arrives. This avoids depending on
            // exactly when the server thread starts waiting.
            publisher = new FramePublisher(server);
            publisher.start();

            InputStream input = socket.getInputStream();
            String headers = readHeaders(input);
            assertTrue(headers.startsWith("HTTP/1.1 200 OK\r\n"));
            assertTrue(headers.contains("Content-Type: image/jpeg\r\n"));
            assertTrue(headers.contains("Cache-Control: no-store\r\n"));
            int length = parseContentLength(headers);
            byte[] body = readExactly(input, length);

            assertEquals(4, body.length);
            assertEquals("Expected a frame published after the request", 9, body[0]);
            assertEquals(9, body[1]);
            assertEquals(9, body[2]);
            assertEquals("Connection should close after the single frame", -1, input.read());
        } finally {
            if (publisher != null) {
                publisher.finish();
            }
            socket.close();
            server.stop();
        }
    }

    @Test(timeout = 15000)
    public void sequentialRequestsDeliverMatchingFrames() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();
        try {
            byte[] first = new byte[] {10, 11, 12, 13};
            assertArrayEquals(first, requestFrame(server, port, first));

            byte[] second = new byte[512];
            for (int i = 0; i < second.length; i++) {
                second[i] = (byte) (i * 7);
            }
            assertArrayEquals(second, requestFrame(server, port, second));
        } finally {
            server.stop();
        }
    }

    @Test(timeout = 15000)
    public void stopReleasesThePortAndServerCanRestart() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();

        try (Socket socket = connect(port)) {
            send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
            assertTrue(readUntilEof(socket).startsWith("HTTP/1.1 200 OK\r\n"));
        } finally {
            server.stop();
        }
        assertFalse(server.hasClients());

        ServerSocket rebound = new ServerSocket();
        try {
            rebound.setReuseAddress(true);
            rebound.bind(new InetSocketAddress(port));
        } finally {
            rebound.close();
        }

        server.start();
        try (Socket socket = connect(port)) {
            send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
            assertTrue(readUntilEof(socket).startsWith("HTTP/1.1 200 OK\r\n"));
        } finally {
            server.stop();
        }
        assertFalse(server.hasClients());
    }

    @Test(timeout = 15000)
    public void viewerActivityStopsSoonAfterTheLastRequest() throws Exception {
        int port = findFreePort();
        FrameServer server = new FrameServer(port);
        server.start();
        try {
            assertFalse(server.hasClients());
            try (Socket socket = connect(port)) {
                send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
                readUntilEof(socket);
            }
            // A short grace period lets the next sequential frame request arrive without
            // dropping the camera pipeline between frames.
            assertTrue(server.hasClients());
            awaitTrue(server, false);
        } finally {
            server.stop();
        }
    }

    private static byte[] requestFrame(FrameServer server, int port, byte[] frame) throws Exception {
        Socket socket = connect(port);
        try {
            send(socket, "GET /frame HTTP/1.1\r\nHost: test\r\n\r\n");
            Thread publisher = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    server.publishFrame(frame);
                }
            });
            publisher.setDaemon(true);
            publisher.start();

            InputStream input = socket.getInputStream();
            String headers = readHeaders(input);
            assertTrue(headers.startsWith("HTTP/1.1 200 OK\r\n"));
            int length = parseContentLength(headers);
            byte[] body = readExactly(input, length);
            assertEquals(-1, input.read());
            publisher.join(2000L);
            return body;
        } finally {
            socket.close();
        }
    }

    private static final class FramePublisher extends Thread {
        private final FrameServer server;
        private volatile boolean finished;

        FramePublisher(FrameServer server) {
            this.server = server;
            setDaemon(true);
        }

        @Override
        public void run() {
            for (int i = 0; i < 150 && !finished; i++) {
                server.publishFrame(new byte[] {9, 9, 9, (byte) i});
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        void finish() throws InterruptedException {
            finished = true;
            join(2000L);
        }
    }

    private static void awaitTrue(FrameServer server, boolean expected) throws InterruptedException {
        long deadline = System.nanoTime() + 2_000_000_000L;
        while (server.hasClients() != expected) {
            if (System.nanoTime() >= deadline) {
                fail("Timed out waiting for hasClients() == " + expected);
            }
            Thread.sleep(10L);
        }
    }

    private static String fetchText(int port, String path) throws IOException {
        try (Socket socket = connect(port)) {
            send(socket, "GET " + path + " HTTP/1.1\r\nHost: test\r\n\r\n");
            return readUntilEof(socket);
        }
    }

    private static int findFreePort() throws IOException {
        ServerSocket probe = new ServerSocket(0);
        try {
            return probe.getLocalPort();
        } finally {
            probe.close();
        }
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        socket.setSoTimeout(3000);
        return socket;
    }

    private static void send(Socket socket, String request) throws IOException {
        OutputStream output = socket.getOutputStream();
        output.write(request.getBytes(StandardCharsets.US_ASCII));
        output.flush();
    }

    private static String readUntilEof(Socket socket) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        InputStream input = socket.getInputStream();
        byte[] buffer = new byte[1024];
        int read;
        while ((read = input.read(buffer)) != -1) {
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static String readHeaders(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        int matched = 0;
        int value;
        while ((value = input.read()) != -1) {
            output.write(value);
            if ((matched == 0 || matched == 2) && value == '\r') {
                matched++;
            } else if ((matched == 1 || matched == 3) && value == '\n') {
                matched++;
                if (matched == 4) {
                    break;
                }
            } else {
                matched = value == '\r' ? 1 : 0;
            }
        }
        return new String(output.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static int parseContentLength(String headers) {
        String marker = "Content-Length: ";
        int start = headers.indexOf(marker);
        if (start < 0) {
            fail("Missing Content-Length header");
        }
        int end = headers.indexOf("\r\n", start);
        return Integer.parseInt(headers.substring(start + marker.length(), end));
    }

    private static byte[] readExactly(InputStream input, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = input.read(data, offset, length - offset);
            if (read == -1) {
                throw new IOException("Unexpected EOF after " + offset + " of " + length + " bytes");
            }
            offset += read;
        }
        return data;
    }
}
