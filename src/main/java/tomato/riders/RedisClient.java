package tomato.riders;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.net.ssl.SSLSocketFactory;

/** Just enough of the Redis protocol (RESP) for the location store. Supports redis:// and rediss://. */
final class RedisClient {
    private record Conn(java.net.Socket socket, InputStream in, OutputStream out) {}

    private final URI uri;
    private final ConcurrentLinkedQueue<Conn> idle = new ConcurrentLinkedQueue<>();

    RedisClient(String url) {
        this.uri = URI.create(url);
        call("PING");
    }

    Object call(String... args) {
        Conn c = idle.poll();
        try {
            if (c == null) c = connect();
            Object reply = send(c, args);
            idle.add(c);
            return reply;
        } catch (IOException e) {
            if (c != null) close(c);
            throw new UncheckedIOException("Redis: " + e.getMessage(), e);
        }
    }

    private Conn connect() throws IOException {
        int port = uri.getPort() > 0 ? uri.getPort() : 6379;
        java.net.Socket s = "rediss".equals(uri.getScheme())
                ? SSLSocketFactory.getDefault().createSocket(uri.getHost(), port)
                : new java.net.Socket(uri.getHost(), port);
        s.setSoTimeout(5000);
        s.setTcpNoDelay(true);
        Conn c = new Conn(s, new BufferedInputStream(s.getInputStream()), new BufferedOutputStream(s.getOutputStream()));
        if (uri.getUserInfo() != null) {
            String[] u = uri.getUserInfo().split(":", 2);
            if (u.length == 1) send(c, "AUTH", u[0]);
            else if (u[0].isEmpty()) send(c, "AUTH", u[1]);
            else send(c, "AUTH", u[0], u[1]);
        }
        return c;
    }

    private static Object send(Conn c, String... args) throws IOException {
        StringBuilder sb = new StringBuilder("*" + args.length + "\r\n");
        for (String a : args) sb.append('$').append(a.getBytes(StandardCharsets.UTF_8).length).append("\r\n").append(a).append("\r\n");
        c.out().write(sb.toString().getBytes(StandardCharsets.UTF_8));
        c.out().flush();
        return read(c.in());
    }

    private static Object read(InputStream in) throws IOException {
        int type = in.read();
        String line = line(in);
        switch (type) {
            case '+':
                return line;
            case ':':
                return Long.parseLong(line);
            case '-':
                throw new IOException(line);
            case '$': {
                int n = Integer.parseInt(line);
                if (n < 0) return null;
                byte[] data = in.readNBytes(n);
                in.readNBytes(2);
                return new String(data, StandardCharsets.UTF_8);
            }
            case '*': {
                int n = Integer.parseInt(line);
                if (n < 0) return null;
                List<Object> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) list.add(read(in));
                return list;
            }
            default:
                throw new IOException("Connection closed");
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int b; (b = in.read()) != '\r'; ) {
            if (b < 0) throw new EOFException();
            sb.append((char) b);
        }
        in.read();
        return sb.toString();
    }

    private static void close(Conn c) {
        try {
            c.socket().close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
