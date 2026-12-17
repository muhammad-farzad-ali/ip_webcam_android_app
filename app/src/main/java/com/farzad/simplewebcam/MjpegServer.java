package com.farzad.simplewebcam;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A deliberately small HTTP server with two routes:
 *
 * <ul>
 *     <li>{@code GET /} serves a page containing a single image element.</li>
 *     <li>{@code GET /stream} serves MJPEG frames with multipart/x-mixed-replace.</li>
 * </ul>
 *
 * <p>Only the most recent JPEG is kept. Each viewer reads the latest frame and skips any
 * frames produced while it was still sending, so a slow client can never build a backlog.</p>
 */
final class MjpegServer {

    private static final String BOUNDARY = "webcamframe";
    private static final String PAGE =
            "<!doctype html><html><head><meta charset=\"utf-8\">"
                    + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                    + "<title>Simple Webcam</title>"
                    + "<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}"
                    + "img{display:block;width:100%;height:100%;object-fit:contain}</style>"
                    + "</head><body><img src=\"/stream\" alt=\"Live camera stream\"></body></html>";
    private static final byte[] PAGE_BYTES = PAGE.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NOT_FOUND_BYTES = "Not found\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] STREAM_HEADERS = (
            "HTTP/1.1 200 OK\r\n"
                    + "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n"
                    + "Cache-Control: no-store, no-cache, must-revalidate\r\n"
                    + "Pragma: no-cache\r\n"
                    + "Connection: close\r\n"
                    + "\r\n").getBytes(StandardCharsets.US_ASCII);

    private static final int MAX_LINE_LENGTH = 2048;
    private static final int MAX_HEADER_LINES = 64;
    private static final int REQUEST_TIMEOUT_MS = 5000;
    private static final int CLIENT_BUFFER_BYTES = 16 * 1024;

    private final int port;
    private final Object frameLock = new Object();
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());
    private final AtomicInteger nextClientId = new AtomicInteger();

    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private byte[] latestFrame;
    private long frameSequence;

    MjpegServer(int port) {
        this.port = port;
    }

    void start() throws IOException {
        ServerSocket socket = new ServerSocket();
        boolean started = false;
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(port));

            Thread newAcceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(socket);
                }
            }, "webcam-accept");
            newAcceptThread.setDaemon(true);

            synchronized (this) {
                if (running) {
                    throw new IllegalStateException("Server is already running");
                }
                serverSocket = socket;
                acceptThread = newAcceptThread;
                running = true;
                synchronized (frameLock) {
                    latestFrame = null;
                    frameSequence = 0L;
                }
            }

            newAcceptThread.start();
            started = true;
        } finally {
            if (!started) {
                synchronized (this) {
                    if (serverSocket == socket) {
                        serverSocket = null;
                        running = false;
                    }
                }
                closeQuietly(socket);
            }
        }
    }

    void stop() {
        ServerSocket listening;
        Thread accepting;
        synchronized (this) {
            if (!running && serverSocket == null) {
                return;
            }
            running = false;
            listening = serverSocket;
            serverSocket = null;
            accepting = acceptThread;
            acceptThread = null;
        }

        synchronized (frameLock) {
            latestFrame = null;
            frameLock.notifyAll();
        }

        closeQuietly(listening);
        if (accepting != null && accepting != Thread.currentThread()) {
            // Wait for accept() to unwind so the listening port is free as soon as stop() returns.
            try {
                accepting.join(500L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        List<Socket> toClose;
        synchronized (clients) {
            toClose = new ArrayList<Socket>(clients);
            clients.clear();
        }
        for (int i = 0; i < toClose.size(); i++) {
            closeQuietly(toClose.get(i));
        }
    }

    boolean hasClients() {
        return !clients.isEmpty();
    }

    void publishFrame(byte[] jpeg) {
        if (jpeg == null) {
            return;
        }
        synchronized (frameLock) {
            if (!running) {
                return;
            }
            latestFrame = jpeg;
            frameSequence++;
            frameLock.notifyAll();
        }
    }

    private void acceptLoop(ServerSocket listening) {
        while (running) {
            Socket client;
            try {
                client = listening.accept();
            } catch (IOException e) {
                break;
            }

            synchronized (clients) {
                if (!running) {
                    closeQuietly(client);
                    break;
                }
                clients.add(client);
            }

            final Socket accepted = client;
            Thread clientThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    handleClient(accepted);
                }
            }, "webcam-client-" + nextClientId.incrementAndGet());
            clientThread.setDaemon(true);
            clientThread.start();
        }
    }

    private void handleClient(Socket client) {
        try {
            client.setSoTimeout(REQUEST_TIMEOUT_MS);
            client.setTcpNoDelay(true);

            InputStream input = client.getInputStream();
            String requestLine = readLine(input);
            if (requestLine == null) {
                return;
            }
            for (int i = 0; i < MAX_HEADER_LINES; i++) {
                String header = readLine(input);
                if (header == null || header.isEmpty()) {
                    break;
                }
            }

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeSimpleResponse(client, "400 Bad Request", "text/plain; charset=utf-8",
                        "Bad request\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            if (!"GET".equals(parts[0])) {
                writeSimpleResponse(client, "405 Method Not Allowed", "text/plain; charset=utf-8",
                        "Method not allowed\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }

            String path = parts[1];
            int queryStart = path.indexOf('?');
            if (queryStart >= 0) {
                path = path.substring(0, queryStart);
            }

            if ("/".equals(path)) {
                writeSimpleResponse(client, "200 OK", "text/html; charset=utf-8", PAGE_BYTES);
            } else if ("/stream".equals(path)) {
                stream(client);
            } else {
                writeSimpleResponse(client, "404 Not Found", "text/plain; charset=utf-8", NOT_FOUND_BYTES);
            }
        } catch (IOException ignored) {
            // The client disconnected or sent an unreadable request.
        } finally {
            clients.remove(client);
            closeQuietly(client);
        }
    }

    private void stream(Socket client) throws IOException {
        OutputStream output = new BufferedOutputStream(client.getOutputStream(), CLIENT_BUFFER_BYTES);
        output.write(STREAM_HEADERS);
        output.flush();

        long lastSequence = -1L;
        while (running) {
            byte[] frame;
            long sequence;
            synchronized (frameLock) {
                while (running && (latestFrame == null || frameSequence == lastSequence)) {
                    try {
                        frameLock.wait(1000L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (!running) {
                    return;
                }
                frame = latestFrame;
                sequence = frameSequence;
            }
            lastSequence = sequence;

            byte[] partHeader = ("--" + BOUNDARY + "\r\n"
                    + "Content-Type: image/jpeg\r\n"
                    + "Content-Length: " + frame.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            output.write(partHeader);
            output.write(frame);
            output.write(CRLF);
            output.flush();
        }
    }

    private static void writeSimpleResponse(Socket client, String status, String contentType, byte[] body)
            throws IOException {
        OutputStream output = client.getOutputStream();
        String headers = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n"
                + "\r\n";
        output.write(headers.getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }

    /**
     * Reads one CRLF- or LF-terminated header line. Returns null on EOF, an overlong line, or
     * when no bytes were available at all.
     */
    private static String readLine(InputStream input) throws IOException {
        StringBuilder line = new StringBuilder(64);
        boolean sawAnyByte = false;
        int value;
        while ((value = input.read()) != -1) {
            sawAnyByte = true;
            if (value == '\n') {
                return line.toString();
            }
            if (value != '\r') {
                if (line.length() >= MAX_LINE_LENGTH) {
                    return null;
                }
                line.append((char) value);
            }
        }
        return sawAnyByte ? line.toString() : null;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // Nothing useful to do while closing.
            }
        }
    }
}
