/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.connection;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A minimal LDAP server on localhost, for tests that need a socket but no directory.
 *
 * <p>Answers each bind request with the next scripted result code, and every search with one
 * entry that has no attributes at all, the way a root DSE looks to a client the server's access
 * controls hide everything from. Connection n is the n-th accepted; its latch opens when the client
 * closes the socket. Anything else, unbind included, gets no answer.
 */
final class FakeLdapServer {

    static final int SUCCESS = 0;
    static final int INVALID_CREDENTIALS = 49;

    private static final long CLOSE_WAIT_SECONDS = 5;

    private static final int BIND_REQUEST = 0x60;
    private static final int BIND_RESPONSE = 0x61;
    private static final int SEARCH_REQUEST = 0x63;
    private static final int SEARCH_RESULT_ENTRY = 0x64;
    private static final int SEARCH_RESULT_DONE = 0x65;

    private final ServerSocket listener;
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final ConcurrentLinkedQueue<Integer> bindResults = new ConcurrentLinkedQueue<>();
    private final List<CountDownLatch> closed = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger searches = new AtomicInteger();

    FakeLdapServer() throws IOException {
        listener = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        executor.submit(this::acceptLoop);
    }

    int port() {
        return listener.getLocalPort();
    }

    void bindResults(Integer... results) {
        bindResults.addAll(Arrays.asList(results));
    }

    /** Search requests answered so far. */
    int searches() {
        return searches.get();
    }

    boolean awaitClosed(int connection) throws InterruptedException {
        return awaitClosed(connection, CLOSE_WAIT_SECONDS);
    }

    boolean awaitClosed(int connection, long seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (closed.size() <= connection) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        long left = deadline - System.nanoTime();
        return closed.get(connection).await(Math.max(left, 0), TimeUnit.NANOSECONDS);
    }

    void close() {
        executor.shutdownNow();
        try {
            listener.close();
        } catch (IOException e) {
            // the test is over either way
        }
    }

    private void acceptLoop() {
        while (!listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                CountDownLatch latch = new CountDownLatch(1);
                closed.add(latch);
                executor.submit(() -> serve(socket, latch));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void serve(Socket socket, CountDownLatch latch) {
        try (socket) {
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            byte[] request;
            while ((request = readMessage(in)) != null) {
                int idSize = request[1] & 0xff;
                int operation = request[2 + idSize] & 0xff;
                if (operation == BIND_REQUEST) {
                    Integer result = bindResults.poll();
                    respond(out, request, BIND_RESPONSE, result(result == null ? INVALID_CREDENTIALS : result));
                } else if (operation == SEARCH_REQUEST) {
                    searches.incrementAndGet();
                    // An empty DN and an empty attribute list.
                    respond(out, request, SEARCH_RESULT_ENTRY, new byte[] {4, 0, 0x30, 0});
                    respond(out, request, SEARCH_RESULT_DONE, result(SUCCESS));
                }
            }
        } catch (IOException e) {
            // a reset counts as closed too
        } finally {
            latch.countDown();
        }
    }

    /** An LDAPResult: the result code, an empty matched DN and an empty diagnostic message. */
    private static byte[] result(int resultCode) {
        return new byte[] {10, 1, (byte) resultCode, 4, 0, 4, 0};
    }

    /** One LDAPMessage body (after the outer SEQUENCE header), or null once the client has closed. */
    private static byte[] readMessage(InputStream in) throws IOException {
        int tag = in.read();
        if (tag < 0) {
            return null;
        }
        int length = in.read();
        if ((length & 0x80) != 0) {
            int count = length & 0x7f;
            length = 0;
            for (int n = 0; n < count; n++) {
                length = (length << 8) | in.read();
            }
        }
        byte[] body = in.readNBytes(length);
        return body.length == length ? body : null;
    }

    /** Sends a response with the request's message ID. Short responses only: one-byte lengths. */
    private static void respond(OutputStream out, byte[] request, int operation, byte[] content) throws IOException {
        int idSize = request[1] & 0xff;
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(Arrays.copyOf(request, 2 + idSize));
        body.write(operation);
        body.write(content.length);
        body.write(content);
        out.write(0x30);
        out.write(body.size());
        body.writeTo(out);
        out.flush();
    }
}
