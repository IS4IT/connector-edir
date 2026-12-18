/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap;

import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.api.APIConfiguration;
import org.identityconnectors.framework.api.ConnectorFacadeFactory;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.test.common.TestHelpers;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import java.io.InputStream;
import java.util.Properties;

import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector;

/**
 * Configuration checks ConnId runs before the connector is used. Needs no server: validate()
 * does not connect.
 */
public class TestConfigurationValidation {

    private static final String PAGING_BLOCK_SIZE_KEY = "pagingBlockSize.illegalValue";

    /**
     * A page size of 0 asks the server for no paging at all (RFC 2696): it returns the whole result
     * in one response, or fails on its own size limit. A negative one is outside the control's range.
     */
    @DataProvider
    public Object[][] invalidPagingBlockSizes() {
        return new Object[][] { { 0 }, { -1 } };
    }

    @Test(dataProvider = "invalidPagingBlockSizes")
    public void testPagingBlockSizeMustBePositive(int pagingBlockSize) {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setPagingBlockSize(pagingBlockSize);

        try {
            validate(configuration);
            Assert.fail("pagingBlockSize=" + pagingBlockSize + " was accepted");
        } catch (ConfigurationException e) {
            // ConnId's TestHelpers renders messages as their key; the deployed connector shows the text.
            Assert.assertTrue(e.getMessage().startsWith(PAGING_BLOCK_SIZE_KEY), "Unexpected message: " + e.getMessage());
        }
    }

    /** The key has a text in the eDirectory connector's own catalog, or midPoint would show the bare key. */
    @Test
    public void testPagingBlockSizeMessageHasText() throws Exception {
        Properties messages = new Properties();
        try (InputStream in = EDirectoryLdapConnector.class.getResourceAsStream("Messages.properties")) {
            Assert.assertNotNull(in, "No message catalog next to EDirectoryLdapConnector");
            messages.load(in);
        }
        Assert.assertTrue(messages.getProperty(PAGING_BLOCK_SIZE_KEY, "").startsWith("Paging block size must be at least 1"),
                "Missing or unexpected text for " + PAGING_BLOCK_SIZE_KEY + ": " + messages.getProperty(PAGING_BLOCK_SIZE_KEY));
    }

    @Test
    public void testSmallestPagingBlockSizeIsAccepted() {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setPagingBlockSize(1);

        validate(configuration);
    }

    @Test
    public void testMissingHostIsRefused() {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setHost(" ");

        assertRefusedWith(configuration, "host.blank");
    }

    @DataProvider
    public Object[][] invalidPorts() {
        return new Object[][] { { -1 }, { 65536 } };
    }

    @Test(dataProvider = "invalidPorts")
    public void testPortOutOfRangeIsRefused(int port) {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setPort(port);

        assertRefusedWith(configuration, "port.illegalValue");
    }

    /** The port is an Integer here, so it can be missing; that is a configuration error, not an NPE. */
    @Test
    public void testMissingPortIsRefused() {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setPort(null);

        try {
            validate(configuration);
            Assert.fail("A missing port was accepted");
        } catch (ConfigurationException e) {
            // ConnId refuses a missing required property itself, or validate() does.
        }
    }

    @Test
    public void testInvalidBaseContextIsRefused() {
        EDirectoryLdapConfiguration configuration = validConfiguration();
        configuration.setBaseContext("not a dn");

        assertRefusedWith(configuration, "baseContext.invalidDn");
    }

    /** Every key validate() can raise has a text in both catalogs, or midPoint shows the bare key. */
    @DataProvider
    public Object[][] validationKeys() {
        return new Object[][] {
                { "host.blank" }, { "port.illegalValue" }, { "baseContext.invalidDn" }, { PAGING_BLOCK_SIZE_KEY } };
    }

    @Test(dataProvider = "validationKeys")
    public void testValidationMessageHasText(String key) throws Exception {
        for (Class<?> catalogOwner : new Class<?>[] { EDirectoryLdapConnector.class, AbstractLdapConnector.class }) {
            Properties messages = new Properties();
            try (InputStream in = catalogOwner.getResourceAsStream("Messages.properties")) {
                Assert.assertNotNull(in, "No message catalog next to " + catalogOwner.getSimpleName());
                messages.load(in);
            }
            Assert.assertFalse(messages.getProperty(key, "").isBlank(),
                    "No text for " + key + " in the catalog next to " + catalogOwner.getSimpleName());
        }
    }

    private static void assertRefusedWith(EDirectoryLdapConfiguration configuration, String key) {
        try {
            validate(configuration);
            Assert.fail("Configuration accepted, expected " + key);
        } catch (ConfigurationException e) {
            // ConnId's TestHelpers renders messages as their key; the deployed connector shows the text.
            Assert.assertTrue(e.getMessage().startsWith(key), "Unexpected message: " + e.getMessage());
        }
    }

    private static EDirectoryLdapConfiguration validConfiguration() {
        EDirectoryLdapConfiguration configuration = new EDirectoryLdapConfiguration();
        configuration.setHost("edir.example.com");
        configuration.setPort(636);
        configuration.setConnectionSecurity("ssl");
        configuration.setBindDn("cn=admin,o=system");
        configuration.setBindPassword(new GuardedString("secret".toCharArray()));
        configuration.setBaseContext("o=data");
        return configuration;
    }

    private static void validate(EDirectoryLdapConfiguration configuration) {
        APIConfiguration apiConfiguration = TestHelpers.createTestConfiguration(EDirectoryLdapConnector.class, configuration);
        ConnectorFacadeFactory.getInstance().newInstance(apiConfiguration).validate();
    }
}
