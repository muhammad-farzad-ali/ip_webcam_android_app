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
 *     <li>{@code GET /} serves a page that requests one JPEG at a time.</li>
 *     <li>{@code GET /frame} waits for the next camera frame and serves that single JPEG.</li>
 *     <li>{@code GET /battery} serves the latest battery/power-status line as plain text.</li>
 * </ul>
 *
 * <p>The browser requests its next frame only after the previous image has finished loading,
 * so a slow network can never build a multi-frame backlog in the kernel's TCP buffers.
 * Viewers share the most recent frame, and only one JPEG is encoded at a time.</p>
 */
final class FrameServer {

    private static final String PAGE =
            "<!doctype html><html><head><meta charset=\"utf-8\">"
                    + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                    + "<title>Simple Webcam</title>"
                    + "<style>html,body{margin:0;height:100%;background:#000;overflow:hidden}"
                    + "img{position:absolute;top:0;left:0;width:100%;height:100%;"
                    + "object-fit:contain;opacity:0}"
                    + "#battery{position:absolute;top:10px;left:10px;right:10px;z-index:2;"
                    + "padding:6px 10px;background:rgba(0,0,0,.55);color:#fff;"
                    + "font:14px sans-serif;text-align:center;border-radius:4px;"
                    + "pointer-events:none}</style>"
                    + "</head><body>"
                    + "<img id=\"a\" alt=\"Live camera stream\"><img id=\"b\" alt=\"\">"
                    + "<div id=\"battery\">Battery: ...</div>"
                    + "<script>(function(){"
                    + "var i=[document.getElementById('a'),document.getElementById('b')],f=0;"
                    + "function load(){i[1-f].src='/frame?t='+Date.now();}"
                    + "function show(){var n=1-f;i[n].style.opacity=1;i[f].style.opacity=0;f=n;load();}"
                    + "function retry(){setTimeout(load,500);}"
                    + "i[0].onload=show;i[0].onerror=retry;"
                    + "i[1].onload=show;i[1].onerror=retry;"
                    + "load();"
                    + "var bat=document.getElementById('battery');"
                    + "function battery(){var x=new XMLHttpRequest();"
                    + "x.open('GET','/battery?t='+Date.now(),true);"
                    + "x.onload=function(){if(x.status===200)bat.textContent=x.responseText;};"
                    + "x.send();}"
                    + "battery();setInterval(battery,5000);"
                    + "})();</script></body></html>";

    private static final byte[] PAGE_BYTES = PAGE.getBytes(StandardCharsets.US_ASCII);
    private static final byte[] NOT_FOUND_BYTES = "Not found\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BAD_REQUEST_BYTES = "Bad request\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] METHOD_NOT_ALLOWED_BYTES =
            "Method not allowed\n".getBytes(StandardCharsets.US_ASCII);

    private static final int MAX_LINE_LENGTH = 2048;
    private static final int MAX_HEADER_LINES = 64;
    private static final int REQUEST_TIMEOUT_MS = 5000;
    private static final int CLIENT_BUFFER_BYTES = 16 * 1024;

    // Keep encoding briefly after a request completes so the next frame can follow immediately
    // instead of waiting for a new request to arrive. Encoding stops soon after the page closes
    // or is hidden and stops requesting frames.
    private static final long CLIENT_GRACE_NANOS = 500_000_000L;

    private final int port;
    private final Object frameLock = new Object();
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<Socket>());
    private final AtomicInteger nextClientId = new AtomicInteger();

    private volatile boolean running;
    private volatile long lastClientActivityNanos;
    private volatile String batteryStatus = "Battery: ...";
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private byte[] latestFrame;
    private long frameSequence;

    FrameServer(int port) {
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
                lastClientActivityNanos = 0L;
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
                        acceptThread = null;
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
            lastClientActivityNanos = 0L;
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

    /**
     * True while a viewer is connected or has requested a frame recently. The camera worker uses
     * this to skip JPEG encoding entirely when nobody is watching.
     */
    boolean hasClients() {
        if (!clients.isEmpty()) {
            return true;
        }
        long lastActivity = lastClientActivityNanos;
        if (lastActivity == 0L) {
            return false;
        }
        long idleNanos = System.nanoTime() - lastActivity;
        return idleNanos >= 0L && idleNanos < CLIENT_GRACE_NANOS;
    }

    void setBatteryStatus(String status) {
        if (status != null && !status.isEmpty()) {
            batteryStatus = status;
        }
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
                lastClientActivityNanos = System.nanoTime();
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
                writeResponse(client, "400 Bad Request", "text/plain; charset=utf-8", BAD_REQUEST_BYTES);
                return;
            }
            if (!"GET".equals(parts[0])) {
                writeResponse(client, "405 Method Not Allowed", "text/plain; charset=utf-8",
                        METHOD_NOT_ALLOWED_BYTES);
                return;
            }

            String path = parts[1];
            int queryStart = path.indexOf('?');
            if (queryStart >= 0) {
                path = path.substring(0, queryStart);
            }

            if ("/".equals(path)) {
                writeResponse(client, "200 OK", "text/html; charset=utf-8", PAGE_BYTES);
            } else if ("/frame".equals(path)) {
                writeFrame(client);
            } else if ("/battery".equals(path)) {
                writeResponse(client, "200 OK", "text/plain; charset=utf-8",
                        batteryStatus.getBytes(StandardCharsets.UTF_8));
            } else {
                writeResponse(client, "404 Not Found", "text/plain; charset=utf-8", NOT_FOUND_BYTES);
            }
        } catch (IOException ignored) {
            // The client disconnected or sent an unreadable request.
        } finally {
            clients.remove(client);
            lastClientActivityNanos = System.nanoTime();
            closeQuietly(client);
        }
    }

    /**
     * Waits for a frame newer than the moment the request was read and returns exactly that
     * one JPEG. Because each response contains a single bounded image, the kernel send buffer
     * can hold at most one frame for this viewer.
     */
    private void writeFrame(Socket client) throws IOException {
        long sequenceAtRequest;
        synchronized (frameLock) {
            sequenceAtRequest = frameSequence;
        }

        byte[] frame;
        synchronized (frameLock) {
            while (running && frameSequence == sequenceAtRequest) {
                try {
                    frameLock.wait(1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!running || latestFrame == null) {
                return;
            }
            frame = latestFrame;
        }

        writeResponse(client, "200 OK", "image/jpeg", frame);
    }

    private static void writeResponse(Socket client, String status, String contentType, byte[] body)
            throws IOException {
        OutputStream output = new BufferedOutputStream(client.getOutputStream(), CLIENT_BUFFER_BYTES);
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
