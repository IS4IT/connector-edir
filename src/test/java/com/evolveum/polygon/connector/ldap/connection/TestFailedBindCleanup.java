/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.connection;

import java.io.IOException;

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

    private static final int SUCCESS = FakeLdapServer.SUCCESS;
    private static final int INVALID_CREDENTIALS = FakeLdapServer.INVALID_CREDENTIALS;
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
}
