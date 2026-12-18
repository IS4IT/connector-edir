/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.schema;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;

import org.apache.directory.api.ldap.model.schema.AttributeType;
import org.apache.directory.api.ldap.model.schema.SchemaManager;
import org.apache.directory.api.ldap.schema.manager.impl.DefaultSchemaManager;
import org.testng.AssertJUnit;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.AbstractLdapConfiguration;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectorySchemaTranslator;

/**
 * The salt of a salted password hash ({SSHA}) must differ from hash to hash. It used to come
 * from a java.util.Random seeded with the current millisecond, so every password hashed in
 * the same millisecond got the same salt, and the salt of any password was one of the few
 * thousand milliseconds around the time it was set.
 *
 * <p>Needs no server: the translator runs on the standard schema the LDAP API ships.
 */
public class TestPasswordHashSalt {

    private static final String PASSWORD = "Qwe.123.Rty.456";
    private static final int SHA1_LENGTH = 20;
    private static final int SALT_LENGTH = 8;

    private EDirectorySchemaTranslator translator;
    private AttributeType userPassword;

    @BeforeClass
    public void beforeClass() throws Exception {
        SchemaManager schemaManager = new DefaultSchemaManager();
        EDirectoryLdapConfiguration configuration = new EDirectoryLdapConfiguration();
        configuration.setPasswordHashAlgorithm(AbstractLdapConfiguration.PASSWORD_HASH_ALGORITHM_SSHA);
        translator = new EDirectorySchemaTranslator(schemaManager, configuration);
        userPassword = schemaManager.lookupAttributeTypeRegistry("userPassword");
    }

    /**
     * Many hashes in a tight loop, most of them within the same millisecond: with a clock-seeded
     * salt this produced only a handful of distinct salts.
     */
    @Test
    public void test010SaltsDifferWithinOneMillisecond() throws Exception {
        int count = 200;
        Set<String> salts = new HashSet<>();
        for (int i = 0; i < count; i++) {
            salts.add(Base64.getEncoder().encodeToString(salt(hash())));
        }
        AssertJUnit.assertEquals("Salts repeated across " + count + " hashes", count, salts.size());
    }

    /** The value is still a valid {SSHA}: SHA-1 of password and salt, followed by the salt. */
    @Test
    public void test020HashVerifiesAgainstItsSalt() throws Exception {
        byte[] hashAndSalt = hash();
        AssertJUnit.assertEquals(SHA1_LENGTH + SALT_LENGTH, hashAndSalt.length);

        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        sha1.update(PASSWORD.getBytes(StandardCharsets.UTF_8));
        sha1.update(salt(hashAndSalt));
        AssertJUnit.assertTrue("Hash does not match password and salt",
                Arrays.equals(sha1.digest(), Arrays.copyOf(hashAndSalt, SHA1_LENGTH)));
    }

    private byte[] hash() {
        String value = translator.toLdapPasswordValue(userPassword, PASSWORD).getString();
        AssertJUnit.assertTrue("Not an {SSHA} value: " + value, value.startsWith("{SSHA}"));
        return decode(value);
    }

    private static byte[] decode(String value) {
        return Base64.getDecoder().decode(value.substring("{SSHA}".length()));
    }

    private static byte[] salt(byte[] hashAndSalt) {
        return Arrays.copyOfRange(hashAndSalt, SHA1_LENGTH, hashAndSalt.length);
    }
}
