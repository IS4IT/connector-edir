/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.connection;

import java.io.IOException;

import org.apache.directory.api.ldap.model.message.controls.PagedResults;
import org.identityconnectors.common.security.GuardedString;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.AbstractLdapConfiguration;
import com.evolveum.polygon.connector.ldap.ConnectionLog;
import com.evolveum.polygon.connector.ldap.ErrorHandler;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;

/**
 * A root DSE without supportedControl: the server does not publish it, or its access controls hide
 * it from the bind user. Every search asks whether a control is supported, so this has to mean
 * "none", not a NullPointerException on every search. Runs against a minimal LDAP server whose
 * root DSE has no attributes at all. Needs no directory.
 */
public class TestRootDseWithoutControls {

    private FakeLdapServer server;

    @BeforeMethod
    public void startServer() throws IOException {
        server = new FakeLdapServer();
    }

    @AfterMethod(alwaysRun = true)
    public void stopServer() {
        server.close();
    }

    @Test
    public void testNoControlIsSupported() {
        server.bindResults(FakeLdapServer.SUCCESS);
        ConnectionManager<EDirectoryLdapConfiguration> manager =
                new ConnectionManager<>(configuration(), new ErrorHandler(), new ConnectionLog());

        Assert.assertFalse(manager.isControlSupported(PagedResults.OID), "Paged results reported as supported");
        Assert.assertTrue(manager.getSupportedControls().isEmpty(), "Supported controls: " + manager.getSupportedControls());
    }

    /** Asked once and answered with nothing, the server is not asked again on every search. */
    @Test
    public void testMissingControlsAreNotFetchedAgain() {
        server.bindResults(FakeLdapServer.SUCCESS);
        ConnectionManager<EDirectoryLdapConfiguration> manager =
                new ConnectionManager<>(configuration(), new ErrorHandler(), new ConnectionLog());

        manager.isControlSupported(PagedResults.OID);
        int searches = server.searches();
        manager.isControlSupported(PagedResults.OID);
        manager.getSupportedControls();

        Assert.assertEquals(server.searches(), searches, "Root DSE searches after the first lookup");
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
}
