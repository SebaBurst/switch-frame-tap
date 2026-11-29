/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;
import java.io.IOException;
import java.io.InputStream;
import java.io.BufferedInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;

final class TcpTransport implements SftProtocol.Source {
        private final Socket socket = new Socket();
        private InputStream input;
        private OutputStream output;
        private volatile long readTimeouts;
        long readTimeouts() { return readTimeouts; }
        private long lastReadNs;
        private final long idleLimitNs;
        TcpTransport() { this(30_000_000_000L); }
        TcpTransport(long idleLimitNs) { this.idleLimitNs = idleLimitNs; }
        void connect(String host, int port) throws IOException {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.setSoTimeout(250);
            // A moderate receive window tolerates short Wi-Fi scheduling gaps.
            socket.setReceiveBufferSize(256 * 1024);
            socket.connect(new InetSocketAddress(host, port), 1800);
            input = new BufferedInputStream(socket.getInputStream(), 64 * 1024);
            output = socket.getOutputStream();
            lastReadNs = System.nanoTime();
        }
        @Override public int read(byte[] data, int offset, int length) throws IOException {
            try {
                int n = input.read(data, offset, length);
                if (n > 0) lastReadNs = System.nanoTime();
                return n;
            } catch (SocketTimeoutException e) {
                readTimeouts++;
                if (System.nanoTime() - lastReadNs >= idleLimitNs)
                    throw new IOException("Network stream inactive", e);
                return 0;
            }
        }
        @Override public synchronized boolean request(byte[] message) {   // the receiver and the pad both write
            try { output.write(message); return true; } catch (IOException e) { return false; }
        }
        @Override public void close() throws IOException { socket.close(); }
    }
