package com.qrevent.server;

import com.qrevent.Config;
import com.qrevent.protocol.Codec;
import com.qrevent.protocol.Message;
import com.qrevent.protocol.ProtocolException;
import com.qrevent.protocol.ResponseCode;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * TLS/TCP server: accepts connections, reads framed JSON requests, and hands
 * them to the {@link Router}.
 */
public final class TlsServer implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(TlsServer.class.getName());

    private final Config config;
    private final Router router;
    private final SSLContext sslContext;
    private final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastOverloadWarning = new AtomicLong();

    private SSLServerSocket serverSocket;
    private ExecutorService workers;
    private Thread acceptThread;
    private volatile boolean running;

    public TlsServer(Config config, Router router) throws Exception {
        this.config = config;
        this.router = router;
        this.sslContext = buildSslContext(config);
    }

    /**
     * Binds the listener and starts accepting connections.
     *
     * @return the bound port (useful when port 0 is configured in tests)
     */
    public int start() throws IOException {
        serverSocket = (SSLServerSocket) sslContext.getServerSocketFactory()
                .createServerSocket(config.port, 64,
                        java.net.InetAddress.getByName(config.bindHost));
        serverSocket.setEnabledProtocols(config.tlsProtocols.toArray(String[]::new));
        serverSocket.setNeedClientAuth(false);

        workers = new ThreadPoolExecutor(
                config.workerThreads, config.workerThreads,
                0L, TimeUnit.MILLISECONDS,
                config.queueCapacity == 0
                        ? new SynchronousQueue<>()
                        : new ArrayBlockingQueue<>(config.queueCapacity));

        running = true;
        acceptThread = new Thread(this::acceptLoop, "qrevent-accept");
        acceptThread.start();
        return serverSocket.getLocalPort();
    }

    public int port() {
        return serverSocket == null ? -1 : serverSocket.getLocalPort();
    }

    public boolean isRunning() {
        return running;
    }

    public int activeConnections() {
        return connections.size();
    }

    public void awaitTermination() throws InterruptedException {
        Thread thread = acceptThread;
        if (thread != null) {
            thread.join();
        }
    }

    @Override
    public void close() {
        shutdown();
    }

    public void shutdown() {
        if (!running) {
            return;
        }
        running = false;
        try {
            if (serverSocket != null) {
                serverSocket.close();
            }
        } catch (IOException ignored) {
            // Closing the listener is best effort.
        }
        if (workers != null) {
            workers.shutdown();
            try {
                if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                    workers.shutdownNow();
                }
            } catch (InterruptedException e) {
                workers.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        for (Socket socket : connections) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Best effort.
            }
        }
        connections.clear();
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket socket = serverSocket.accept();
                connections.add(socket);
                try {
                    workers.execute(() -> serve(socket));
                } catch (RejectedExecutionException e) {
                    connections.remove(socket);
                    closeQuietly(socket);
                    warnOverload();
                }
            } catch (SocketException e) {
                if (running) {
                    LOGGER.log(Level.WARNING, "Listener failed: " + e.getClass().getSimpleName());
                }
            } catch (IOException e) {
                if (running) {
                    LOGGER.log(Level.WARNING, "Accept failed: " + e.getClass().getSimpleName());
                }
            }
        }
    }

    private void serve(Socket raw) {
        try (SSLSocket socket = (SSLSocket) raw) {
            socket.setUseClientMode(false);
            socket.setSoTimeout(config.handshakeTimeoutSeconds * 1000);
            socket.startHandshake();
            socket.setSoTimeout(config.readTimeoutSeconds * 1000);

            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            String remote = socket.getInetAddress().getHostAddress();

            while (running && !socket.isClosed()) {
                final byte[] frame;
                try {
                    frame = Codec.readFrame(input);
                } catch (EOFException e) {
                    break;
                } catch (ProtocolException e) {
                    write(output, Message.Response.error(null, ResponseCode.PROTOCOL_ERROR,
                            "Invalid frame"));
                    break;
                } catch (SocketTimeoutException e) {
                    break;
                }

                Message.Response response;
                try {
                    String json = Codec.decodeUtf8(frame);
                    Message.Request request = Message.parseRequest(json);
                    response = router.route(request, remote);
                } catch (ProtocolException e) {
                    response = Message.Response.error(null, ResponseCode.PROTOCOL_ERROR,
                            e.getMessage());
                }
                write(output, response);
            }
        } catch (SocketTimeoutException e) {
            LOGGER.log(Level.FINE, "Connection timed out");
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.FINE, "Connection closed: " + e.getClass().getSimpleName());
        } finally {
            connections.remove(raw);
        }
    }

    private static void write(OutputStream output, Message.Response response) throws IOException {
        Codec.writeFrame(output, Codec.toJson(response).getBytes(StandardCharsets.UTF_8));
    }

    private void warnOverload() {
        long now = System.currentTimeMillis();
        long last = lastOverloadWarning.get();
        if (now - last > 1000 && lastOverloadWarning.compareAndSet(last, now)) {
            LOGGER.log(Level.WARNING, "Connection rejected: server is overloaded");
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Best effort.
        }
    }

    private static SSLContext buildSslContext(Config config) throws Exception {
        if (!Files.isRegularFile(config.keystore)) {
            throw new IOException("TLS keystore not found: " + config.keystore);
        }
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(config.keystore)) {
            keyStore.load(input, config.keystorePassword);
        }
        KeyManagerFactory keyManagers =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, config.keystorePassword);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keyManagers.getKeyManagers(), null, null);
        return context;
    }
}
