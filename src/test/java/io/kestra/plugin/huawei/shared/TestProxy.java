package io.kestra.plugin.huawei.shared;

import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.models.property.Property;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-process HTTP proxy for tests: answers {@code 407} until it receives the expected Basic
 * {@code Proxy-Authorization}, then forwards plain HTTP requests and tunnels {@code CONNECT}.
 *
 * <p>Everything it let through is recorded in {@link #accepted()} (e.g. {@code CONNECT localhost:8443},
 * {@code GET /path}), and every rejected attempt in {@link #rejections()}, so a test can assert both that
 * traffic really went through the proxy and that it was authenticated.
 */
public final class TestProxy implements AutoCloseable {

    public static final String USERNAME = "proxy-user";
    public static final String PASSWORD = "p@ss:w0rd";

    private final ServerSocket server;
    private final String expectedAuthorization;
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        var thread = new Thread(r, "test-proxy");
        thread.setDaemon(true);
        return thread;
    });
    private final List<String> accepted = new CopyOnWriteArrayList<>();
    private final List<String> rejections = new CopyOnWriteArrayList<>();
    private final List<Socket> sockets = new CopyOnWriteArrayList<>();
    private volatile int connectRefusalStatus;

    public TestProxy() throws IOException {
        this(USERNAME, PASSWORD);
    }

    public TestProxy(String username, String password) throws IOException {
        this.expectedAuthorization = "Basic " + Base64.getEncoder()
            .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        executor.submit(this::acceptLoop);
    }

    public int port() {
        return server.getLocalPort();
    }

    /** Requests forwarded after a correct {@code Proxy-Authorization}, as {@code "<METHOD> <target>"}. */
    public List<String> accepted() {
        return Collections.unmodifiableList(accepted);
    }

    /** Request lines answered with 407. */
    public List<String> rejections() {
        return Collections.unmodifiableList(rejections);
    }

    /** Answers every authenticated {@code CONNECT} with this status instead of opening a tunnel (e.g. an ACL denial). */
    public TestProxy refuseConnectWith(int status) {
        this.connectRefusalStatus = status;
        return this;
    }

    public ProxyConfiguration configuration() {
        return configuration(USERNAME, PASSWORD);
    }

    public ProxyConfiguration configuration(String username, String password) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(Proxy.Type.HTTP))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(port()))
            .username(Property.ofValue(username))
            .password(Property.ofValue(password))
            .build();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                var socket = server.accept();
                sockets.add(socket);
                executor.submit(() -> serve(socket));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket client) {
        try (client) {
            var in = new BufferedInputStream(client.getInputStream());
            var out = client.getOutputStream();
            while (true) {
                var head = readHead(in);
                if (head == null) {
                    return;
                }
                var lines = head.split("\r\n");
                var requestLine = lines[0];
                var headers = new HashMap<String, String>();
                for (var i = 1; i < lines.length; i++) {
                    var idx = lines[i].indexOf(':');
                    if (idx > 0) {
                        headers.put(lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT), lines[i].substring(idx + 1).trim());
                    }
                }

                if (!expectedAuthorization.equals(headers.get("proxy-authorization"))) {
                    rejections.add(requestLine);
                    // drain the body so it is not read as the start of the retried request
                    in.readNBytes(Integer.parseInt(headers.getOrDefault("content-length", "0")));
                    out.write(("HTTP/1.1 407 Proxy Authentication Required\r\n" +
                        "Proxy-Authenticate: Basic realm=\"test\"\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    // keep the connection open: the client may retry on it with credentials
                    continue;
                }

                var parts = requestLine.split(" ");
                accepted.add(parts[0] + " " + parts[1]);
                if ("CONNECT".equals(parts[0]) && connectRefusalStatus != 0) {
                    out.write(("HTTP/1.1 " + connectRefusalStatus + " Refused\r\nContent-Length: 0\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                if ("CONNECT".equals(parts[0])) {
                    tunnel(client, in, out, parts[1]);
                } else {
                    forward(client, in, out, parts, headers);
                }
                return;
            }
        } catch (IOException ignored) {
            // client went away
        }
    }

    private void tunnel(Socket client, InputStream in, OutputStream out, String hostPort) throws IOException {
        var idx = hostPort.lastIndexOf(':');
        try (var origin = new Socket(hostPort.substring(0, idx), Integer.parseInt(hostPort.substring(idx + 1)))) {
            sockets.add(origin);
            out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            var originOut = origin.getOutputStream();
            var upstream = executor.submit(() -> pipe(in, originOut));
            pipe(origin.getInputStream(), out);
            upstream.cancel(true);
        }
    }

    private void forward(Socket client, InputStream in, OutputStream out, String[] requestLine, Map<String, String> headers)
        throws IOException {
        var uri = URI.create(requestLine[1]);
        var port = uri.getPort() == -1 ? 80 : uri.getPort();
        var path = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath()) +
            (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());

        var length = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        var body = in.readNBytes(length);

        try (var origin = new Socket(uri.getHost(), port)) {
            sockets.add(origin);
            var request = new ByteArrayOutputStream();
            request.write((requestLine[0] + " " + path + " HTTP/1.1\r\n").getBytes(StandardCharsets.US_ASCII));
            headers.forEach((name, value) -> {
                if (!name.startsWith("proxy-") && !name.equals("connection")) {
                    request.writeBytes((name + ": " + value + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                }
            });
            request.write("Connection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            request.write(body);
            origin.getOutputStream().write(request.toByteArray());
            origin.getOutputStream().flush();
            pipe(origin.getInputStream(), out);
        }
    }

    private static void pipe(InputStream from, OutputStream to) {
        try {
            from.transferTo(new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    to.write(b);
                    to.flush();
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    to.write(b, off, len);
                    to.flush();
                }
            });
        } catch (IOException ignored) {
            // either side closed
        }
    }

    private static String readHead(InputStream in) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var window = new int[4];
        int b;
        while ((b = in.read()) != -1) {
            buffer.write(b);
            window[0] = window[1];
            window[1] = window[2];
            window[2] = window[3];
            window[3] = b;
            if (window[0] == '\r' && window[1] == '\n' && window[2] == '\r' && window[3] == '\n') {
                return buffer.toString(StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    @Override
    public void close() throws IOException {
        server.close();
        new ArrayList<>(sockets).forEach(s -> {
            try {
                s.close();
            } catch (IOException ignored) {
                // best effort
            }
        });
        executor.shutdownNow();
    }
}
