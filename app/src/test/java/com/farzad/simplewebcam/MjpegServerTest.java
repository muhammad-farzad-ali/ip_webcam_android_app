package com.farzad.simplewebcam;

import static org.junit.Assert.assertArrayEquals;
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
import java.util.Arrays;

import org.junit.Test;

public final class MjpegServerTest {

    @Test(timeout = 15000)
    public void servesThePageAndRejectsOtherRoutes() throws Exception {
        int port = findFreePort();
        MjpegServer server = new MjpegServer(port);
        server.start();
        try {
            try (Socket socket = connect(port)) {
                send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
                String response = readUntilEof(socket);
                assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"));
                assertTrue(response.contains("Content-Type: text/html; charset=utf-8\r\n"));
                assertTrue(response.contains("<img src=\"/stream\""));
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
    public void streamDeliversFramesAndSkipsStaleOnes() throws Exception {
        int port = findFreePort();
        MjpegServer server = new MjpegServer(port);
        server.start();
        Socket socket = connect(port);
        try {
            send(socket, "GET /stream?ignored=1 HTTP/1.1\r\nHost: test\r\n\r\n");
            InputStream input = socket.getInputStream();

            String headers = readHeaders(input);
            assertTrue(headers.startsWith("HTTP/1.1 200 OK\r\n"));
            assertTrue(headers.contains("Content-Type: multipart/x-mixed-replace; boundary=webcamframe\r\n"));
            assertTrue(server.hasClients());

            byte[] frame1 = new byte[] {1, 2, 3, 4, 5};
            server.publishFrame(frame1);
            assertArrayEquals(frame1, readPart(input, frame1.length));

            byte[] frame2 = new byte[5000];
            for (int i = 0; i < frame2.length; i++) {
                frame2[i] = (byte) (i * 31);
            }
            server.publishFrame(frame2);
            assertArrayEquals(frame2, readPart(input, frame2.length));

            byte[] frame3 = new byte[] {(byte) 255};
            server.publishFrame(frame3);
            assertArrayEquals(frame3, readPart(input, frame3.length));

            // Publish a burst without reading. Only the newest frame matters; there must never be
            // a backlog that keeps delivering old frames.
            byte[] latest = null;
            for (int i = 0; i < 20; i++) {
                latest = new byte[] {9, 8, 7, (byte) i};
                server.publishFrame(latest);
            }
            boolean sawLatest = false;
            for (int i = 0; i < 25; i++) {
                if (Arrays.equals(latest, readPartAuto(input))) {
                    sawLatest = true;
                    break;
                }
            }
            assertTrue("Newest frame should arrive without a backlog", sawLatest);

            server.stop();
            socket.setSoTimeout(2000);
            try {
                int value = input.read();
                assertTrue("Stream should end when the server stops", value == -1);
            } catch (IOException expectedOnClose) {
                // Closing the socket can also surface as an IOException.
            }
        } finally {
            socket.close();
            server.stop();
        }
    }

    @Test(timeout = 15000)
    public void stopReleasesThePortAndServerCanRestart() throws Exception {
        int port = findFreePort();
        MjpegServer server = new MjpegServer(port);
        server.start();

        try (Socket socket = connect(port)) {
            send(socket, "GET / HTTP/1.1\r\nHost: test\r\n\r\n");
            assertTrue(readUntilEof(socket).startsWith("HTTP/1.1 200 OK\r\n"));
        } finally {
            server.stop();
        }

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

    private static byte[] readPart(InputStream input, int expectedLength) throws IOException {
        String headers = readHeaders(input);
        assertTrue(headers.startsWith("--webcamframe\r\n"));
        assertTrue(headers.contains("Content-Type: image/jpeg\r\n"));
        assertTrue(headers.contains("Content-Length: " + expectedLength + "\r\n"));
        byte[] body = readExactly(input, expectedLength);
        assertTrue(input.read() == '\r' && input.read() == '\n');
        return body;
    }

    private static byte[] readPartAuto(InputStream input) throws IOException {
        String headers = readHeaders(input);
        String marker = "Content-Length: ";
        int start = headers.indexOf(marker);
        if (start < 0) {
            fail("Missing Content-Length in multipart header");
        }
        int end = headers.indexOf("\r\n", start);
        int length = Integer.parseInt(headers.substring(start + marker.length(), end));
        byte[] body = readExactly(input, length);
        assertTrue(input.read() == '\r' && input.read() == '\n');
        return body;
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
