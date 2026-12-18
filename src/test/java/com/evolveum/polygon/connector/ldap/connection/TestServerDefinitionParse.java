/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.connection;

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.testng.Assert;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.ConnectionLog;
import com.evolveum.polygon.connector.ldap.ErrorHandler;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;

/**
 * How a line of the servers property is read. Spaces around "=" and ";" are layout: without
 * trimming, "host = ldap2" set nothing, and the "secondary" silently became a copy of the primary.
 */
public class TestServerDefinitionParse {

    @Test
    public void testSpacesAroundEqualsAreIgnored() {
        ServerDefinition def = ServerDefinition.parse(configuration(),
                "host = ldap2.example.com ; port = 1636 ; connectionSecurity = ssl ; primary = true", 1);

        Assert.assertEquals(def.getHost(), "ldap2.example.com");
        Assert.assertEquals(def.getPort(), 1636);
        Assert.assertEquals(def.getConnectionSecurity(), "ssl");
        Assert.assertTrue(def.isPrimary(), "primary = true read as false");
    }

    @Test
    public void testListElementsAreTrimmed() {
        ServerDefinition def = ServerDefinition.parse(configuration(),
                "host=ldap2.example.com; enabledSecurityProtocols = TLSv1.2, TLSv1.3", 1);

        Assert.assertEquals(def.getEnabledSecurityProtocols(), new String[] {"TLSv1.2", "TLSv1.3"});
    }

    /** A space may be part of a password; only the value of every other key is trimmed. */
    @Test
    public void testPasswordIsTakenAsWritten() {
        ServerDefinition def = ServerDefinition.parse(configuration(),
                "host=ldap2.example.com; bindPassword= pass word", 1);

        Assert.assertEquals(clear(def.getBindPassword()), " pass word");
    }

    @Test
    public void testBadNumberNamesTheLine() {
        ConfigurationException e = Assert.expectThrows(ConfigurationException.class,
                () -> ServerDefinition.parse(configuration(), "host=ldap2.example.com; port=636x", 3));

        Assert.assertTrue(e.getMessage().contains("line 3"), "No line in: " + e.getMessage());
        Assert.assertTrue(e.getMessage().contains("636x"), "No value in: " + e.getMessage());
    }

    /** An administrator counts the lines of the servers property from 1. */
    @Test
    public void testLinesAreCountedFromOne() {
        EDirectoryLdapConfiguration configuration = configuration();
        configuration.setServers(new String[] {"host=ldap2.example.com; port=x"});

        ConfigurationException e = Assert.expectThrows(ConfigurationException.class,
                () -> new ConnectionManager<>(configuration, new ErrorHandler(), new ConnectionLog()));

        Assert.assertTrue(e.getMessage().contains("line 1"), "Not line 1 in: " + e.getMessage());
    }

    private static EDirectoryLdapConfiguration configuration() {
        EDirectoryLdapConfiguration configuration = new EDirectoryLdapConfiguration();
        configuration.setHost("ldap1.example.com");
        configuration.setPort(636);
        configuration.setBaseContext("o=test");
        configuration.setBindDn("cn=admin,o=test");
        configuration.setBindPassword(new GuardedString("synthetic-only".toCharArray()));
        configuration.recompute();
        return configuration;
    }

    private static String clear(GuardedString guarded) {
        StringBuilder clear = new StringBuilder();
        guarded.access(chars -> clear.append(chars));
        return clear.toString();
    }
}
