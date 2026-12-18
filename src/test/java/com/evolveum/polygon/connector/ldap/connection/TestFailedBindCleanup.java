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

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConnectionFailedException;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.AbstractLdapConfiguration;
import com.evolveum.polygon.connector.ldap.ConnectionLog;
import com.evolveum.polygon.connector.ldap.ErrorHandler;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;

/**
 * A connection whose bind failed has to be closed, and only that connection. Runs against a
 * minimal LDAP server on localhost that answers binds with a scripted result code and records
 * when the client closes each socket. Needs no directory.
 *
 * <p>midPoint retries failed binds, so a connection left open on each failure piles up sockets,
 * TLS sessions and MINA I/O threads for as long as the bind keeps failing.
 */
public class TestFailedBindCleanup {

    private static final int SUCCESS = 0;
    private static final int INVALID_CREDENTIALS = 49;
    private static final long CLOSE_WAIT_SECONDS = 5;

    private FakeLdapServer server;

    @BeforeMethod
    public void startServer() throws IOException {
        server = new FakeLdapServer();
    }

    @AfterMethod(alwaysRun = true)
    public void stopServer() {
        server.close();
    }

    /** The pool's own bind fails: the connection it just opened must be closed. */
    @Test
    public void testFailedBindClosesItsConnection() throws Exception {
        server.bindResults(INVALID_CREDENTIALS);
        ServerConnectionPool<EDirectoryLdapConfiguration> pool = pool(configuration());
        ServerDefinition serverDef = pool.getServers().get(0);

        Assert.assertThrows(ConnectionFailedException.class, () -> pool.connectServer(serverDef));

        Assert.assertTrue(server.awaitClosed(0), "The connection whose bind failed was left open");
        Assert.assertNull(serverDef.getConnection(), "A failed connection must not become the pooled one");
    }

    /**
     * A runAs bind fails: its own connection must be closed, and the server's pooled
     * connection, which every other operation shares, must be left alone.
     */
    @Test
    public void testFailedRunAsBindLeavesPooledConnection() throws Exception {
        server.bindResults(SUCCESS, INVALID_CREDENTIALS);
        EDirectoryLdapConfiguration configuration = configuration();
        configuration.setRunAsStrategy(AbstractLdapConfiguration.RUN_AS_STRATEGY_BIND);
        ServerConnectionPool<EDirectoryLdapConfiguration> pool = pool(configuration);
        ServerDefinition serverDef = pool.getServers().get(0);
        pool.connectServer(serverDef);

        OperationOptionsBuilder runAs = new OperationOptionsBuilder()
                .setRunAsUser("cn=someone,o=test")
                .setRunWithPassword(new GuardedString("wrong".toCharArray()));
        Assert.assertThrows(RuntimeException.class, () -> pool.getConnection(runAs.build()));

        Assert.assertTrue(server.awaitClosed(1), "The runAs connection whose bind failed was left open");
        Assert.assertTrue(serverDef.isConnected(), "The pooled connection was torn down by someone else's failed bind");
        Assert.assertFalse(server.awaitClosed(0, 1), "The pooled connection was closed");
    }

    private EDirectoryLdapConfiguration configuration() {
        EDirectoryLdapConfiguration configuration = new EDirectoryLdapConfiguration();
        configuration.setHost("127.0.0.1");
        configuration.setPort(server.port());
        configuration.setConnectionSecurity(AbstractLdapConfiguration.CONNECTION_SECURITY_NONE);
        configuration.setBaseContext("o=test");
        configuration.setBindDn("cn=admin,o=test");
        configuration.setBindPassword(new GuardedString("synthetic-only".toCharArray()));
        configuration.setGlobalTimeout(3000L);
        configuration.recompute();
        return configuration;
    }

    private static ServerConnectionPool<EDirectoryLdapConfiguration> pool(EDirectoryLdapConfiguration configuration) {
        ServerConnectionPool<EDirectoryLdapConfiguration> pool =
                new ServerConnectionPool<>(configuration, new ErrorHandler(), new ConnectionLog());
        pool.addServerDefinition(ServerDefinition.createDefaultDefinition(configuration));
        return pool;
    }

    /**
     * Accepts connections and answers each bind request with the next scripted result code.
     * Connection n is the n-th accepted; its latch opens when the client closes the socket.
     */
    private static final class FakeLdapServer {

        private static final int BIND_REQUEST = 0x60;
        private static final int BIND_RESPONSE = 0x61;

        private final ServerSocket listener;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final ConcurrentLinkedQueue<Integer> bindResults = new ConcurrentLinkedQueue<>();
        private final List<CountDownLatch> closed = Collections.synchronizedList(new ArrayList<>());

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
                    if ((request[2 + idSize] & 0xff) == BIND_REQUEST) {
                        Integer result = bindResults.poll();
                        respond(out, request, BIND_RESPONSE, result == null ? INVALID_CREDENTIALS : result);
                    }
                    // Anything else, unbind included, needs no answer.
                }
            } catch (IOException e) {
                // a reset counts as closed too
            } finally {
                latch.countDown();
            }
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

        private static void respond(OutputStream out, byte[] request, int operation, int result) throws IOException {
            int idSize = request[1] & 0xff;
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(Arrays.copyOf(request, 2 + idSize));
            body.write(new byte[] {(byte) operation, 7, 10, 1, (byte) result, 4, 0, 4, 0});
            out.write(0x30);
            out.write(body.size());
            body.writeTo(out);
            out.flush();
        }
    }
}
