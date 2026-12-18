/*
 * Copyright (c) 2026 IS4IT
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.evolveum.polygon.connector.ldap;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.directory.api.ldap.model.cursor.SearchCursor;
import org.apache.directory.api.ldap.model.entry.Modification;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.identityconnectors.framework.common.exceptions.AlreadyExistsException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.AttributeDeltaBuilder;
import org.identityconnectors.framework.common.objects.AttributeInfo;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.ObjectClassInfo;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.OperationalAttributes;
import org.identityconnectors.framework.common.objects.Schema;
import org.identityconnectors.framework.common.objects.SyncDelta;
import org.identityconnectors.framework.common.objects.SyncToken;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.EqualsFilter;
import org.identityconnectors.framework.spi.SyncTokenResultsHandler;
import org.testng.AssertJUnit;
import org.testng.SkipException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.connection.ConnectionManager;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector;
import com.evolveum.polygon.connector.ldap.sync.ModifyTimestampSyncStrategy;

/**
 * Integration tests for the eDirectory connector, run directly against ConnId with no
 * midPoint involved.
 *
 * <p>Needs a live eDirectory, configured through {@code test.properties} on the test
 * classpath — copy {@code test.properties.example} and edit it. The defaults describe the
 * docker rig (see docker/README.md), but any eDirectory will do. The tests skip themselves
 * when that file is absent or the server cannot be reached, so a plain {@code mvn test}
 * stays green without one.
 *
 * <p>Each test creates the objects it needs, so they do not depend on execution order and
 * can be run individually. They are left behind for inspection and removed at the start of
 * the next run.
 */
public class TestEDirectory {

    private ObjectClass ocUser;
    private ObjectClass ocGroup;
    private String testPassword;

    private ConnectorFacade connector;
    private String usersContainer;
    private String groupsContainer;

    /**
     * Objects created here are left in the tree on purpose, so a run can be inspected
     * afterwards in eDirectory and in midPoint. The next run removes them; see
     * {@link EDirTestSupport#purgePreviousRuns}.
     */
    @BeforeClass
    public void beforeClass() {
        String[] missingProperties = EDirTestSupport.missingProperties(EDirTestSupport.PROPERTIES);
        if (missingProperties.length != 0) {
            throw new SkipException(
                    "Missing settings for the eDirectory connection: " + Arrays.toString(missingProperties)
                            + " - copy test.properties.example to test.properties to run these tests");
        }

        ocUser = EDirTestSupport.userObjectClass();
        ocGroup = EDirTestSupport.groupObjectClass();
        testPassword = EDirTestSupport.testPassword();
        usersContainer = EDirTestSupport.usersContainer();
        groupsContainer = EDirTestSupport.groupsContainer();

        if (!EDirTestSupport.edirReachable()) {
            throw new SkipException("eDirectory at " + EDirTestSupport.property(EDirTestSupport.PROPERTY_HOST)
                    + " is not reachable");
        }

        connector = EDirTestSupport.createConnectorFacade();
        // Reachable, so anything wrong from here on is configuration and must fail, not skip.
        connector.test();

        EDirTestSupport.purgePreviousRuns(connector);
    }

    /**
     * The schema translation has to survive every object class eDirectory reports,
     * including the ones using Novell-proprietary syntaxes under
     * {@code 2.16.840.1.113719.1.1.5.1}. A syntax the translator does not recognise
     * would surface here as an attribute with no type.
     */
    @Test
    public void test000Schema() {
        Schema schema = connector.schema();
        AssertJUnit.assertNotNull("No schema returned", schema);

        ObjectClassInfo userOci = findObjectClassInfo(schema, ocUser);
        AssertJUnit.assertNotNull("No object class info for " + ocUser, userOci);

        for (ObjectClassInfo oci : schema.getObjectClassInfo()) {
            for (AttributeInfo ai : oci.getAttributeInfo()) {
                AssertJUnit.assertNotNull(
                        "Attribute " + ai.getName() + " of object class " + oci.getType() + " has no type",
                        ai.getType());
            }
        }
    }

    /**
     * {@code EDirectorySchemaTranslator.extendObjectClassDefinition} adds __ENABLE__ and
     * __LOCK_OUT__ to user object classes, and {@code shouldTranslateAttribute} hides the
     * two eDirectory attributes they are built from.
     */
    @Test
    public void test010OperationalAttributesInSchema() {
        ObjectClassInfo userOci = findObjectClassInfo(connector.schema(), ocUser);
        AssertJUnit.assertNotNull(userOci);

        AssertJUnit.assertNotNull("__ENABLE__ missing from " + ocUser,
                findAttributeInfo(userOci, OperationalAttributes.ENABLE_NAME));
        AssertJUnit.assertNotNull("__LOCK_OUT__ missing from " + ocUser,
                findAttributeInfo(userOci, OperationalAttributes.LOCK_OUT_NAME));

        AssertJUnit.assertNull("loginDisabled should be hidden, it is exposed as __ENABLE__",
                findAttributeInfo(userOci, "loginDisabled"));
        AssertJUnit.assertNull("lockedByIntruder should be hidden, it is exposed as __LOCK_OUT__",
                findAttributeInfo(userOci, "lockedByIntruder"));
    }

    /**
     * Covers the {@code extendConnectorObject} hook: a freshly created account has neither
     * loginDisabled nor lockedByIntruder set, and the hook has to synthesise
     * __ENABLE__=true and __LOCK_OUT__=false from their absence.
     */
    @Test
    public void test020ExtendConnectorObject() {
        Uid uid = createUser("extend");

        ConnectorObject object = connector.getObject(ocUser, uid, null);
        AssertJUnit.assertNotNull(object);

        assertSingleValue(object, OperationalAttributes.ENABLE_NAME, Boolean.TRUE);
        assertSingleValue(object, OperationalAttributes.LOCK_OUT_NAME, Boolean.FALSE);
    }

    @Test
    public void test100CreateAccount() {
        Uid uid = createUser("create");
        AssertJUnit.assertNotNull(uid);
        AssertJUnit.assertNotNull(uid.getUidValue());

        ConnectorObject object = connector.getObject(ocUser, uid, null);
        AssertJUnit.assertNotNull("Created account cannot be read back", object);
        AssertJUnit.assertEquals(uid, object.getUid());
    }

    /**
     * __UID__ is GUID for this connector ({@code EDirectoryLdapConfiguration.recompute}),
     * which is a binary attribute — this exercises the binary identifier path in
     * {@code AbstractSchemaTranslator}.
     */
    @Test
    public void test110SearchByUid() {
        Uid uid = createUser("byuid");

        List<ConnectorObject> results = search(ocUser, new EqualsFilter(uid));

        AssertJUnit.assertEquals("Wrong number of results searching by __UID__", 1, results.size());
        AssertJUnit.assertEquals(uid, results.get(0).getUid());
    }

    /** Searching by __NAME__ is translated into a base-scoped search on the DN. */
    @Test
    public void test120SearchByName() {
        String cn = uniqueName("byname");
        String dn = "cn=" + cn + "," + usersContainer;
        createUserWithCn(cn);

        List<ConnectorObject> results = search(ocUser, new EqualsFilter(AttributeBuilder.build(Name.NAME, dn)));

        AssertJUnit.assertEquals("Wrong number of results searching by __NAME__", 1, results.size());
        // Compare as DNs. The server may return a different but equivalent spelling of the
        // container — "OU=Users,O=Data" for "ou=users,o=data" — and a string comparison would
        // fail on that cosmetic difference rather than on anything the test is about.
        AssertJUnit.assertEquals(LdapUtil.asDn(dn), LdapUtil.asDn(results.get(0).getName().getNameValue()));
    }

    @Test
    public void test130ModifyAttribute() {
        Uid uid = createUser("modify");

        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build("title", "Chief Testing Officer")),
                null);

        ConnectorObject object = connector.getObject(ocUser, uid, null);
        assertSingleValue(object, "title", "Chief Testing Officer");
    }

    /**
     * __ENABLE__ is stored inverted, as eDirectory's loginDisabled
     * ({@code EDirectorySchemaTranslator.toLdapValue} negates it).
     */
    @Test
    public void test140DisableAndEnable() {
        Uid uid = createUser("disable");

        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.FALSE)),
                null);
        assertSingleValue(connector.getObject(ocUser, uid, null), OperationalAttributes.ENABLE_NAME, Boolean.FALSE);

        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.TRUE)),
                null);
        assertSingleValue(connector.getObject(ocUser, uid, null), OperationalAttributes.ENABLE_NAME, Boolean.TRUE);
    }

    /**
     * Clearing __ENABLE__ (an empty replace) enables the account. That is a deliberate reading,
     * not a fallback: eDirectory treats an absent loginDisabled as enabled, and midPoint sends an
     * empty __ENABLE__ when administrativeStatus is removed from the shadow.
     */
    @Test
    public void test141ClearingEnableEnables() {
        Uid uid = createUser("clearenable");
        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.FALSE)),
                null);
        assertSingleValue(connector.getObject(ocUser, uid, null), OperationalAttributes.ENABLE_NAME, Boolean.FALSE);

        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Collections.emptyList())),
                null);
        assertSingleValue(connector.getObject(ocUser, uid, null), OperationalAttributes.ENABLE_NAME, Boolean.TRUE);
    }

    /**
     * A search on __ENABLE__ has to agree with what {@code getObject} reports for the same account,
     * in all three states loginDisabled can be in. eDirectory only materialises the attribute once
     * it has been set, so "enabled" covers both an absent loginDisabled and an explicit FALSE, and
     * a filter must match both.
     *
     * <p>Each search is asserted in both directions, with an account that must be in the result and
     * an account that must not. A one-sided assertion here would hold even if the search returned
     * nothing at all.
     */
    @Test
    public void test145EnableFilterAgreesWithRead() {
        // Never disabled: loginDisabled does not exist on this entry.
        Uid neverDisabled = createUser("enabledfilter-absent");
        // Explicitly disabled: loginDisabled=TRUE.
        Uid disabledUid = createUser("enabledfilter-disabled");
        connector.updateDelta(ocUser, disabledUid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.FALSE)), null);
        // Disabled then re-enabled: loginDisabled=FALSE, the other enabled state.
        Uid reEnabled = createUser("enabledfilter-false");
        connector.updateDelta(ocUser, reEnabled,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.FALSE)), null);
        connector.updateDelta(ocUser, reEnabled,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.TRUE)), null);

        assertSingleValue(connector.getObject(ocUser, neverDisabled, null), OperationalAttributes.ENABLE_NAME, Boolean.TRUE);
        assertSingleValue(connector.getObject(ocUser, disabledUid, null), OperationalAttributes.ENABLE_NAME, Boolean.FALSE);
        assertSingleValue(connector.getObject(ocUser, reEnabled, null), OperationalAttributes.ENABLE_NAME, Boolean.TRUE);

        List<ConnectorObject> enabled = search(ocUser,
                new EqualsFilter(AttributeBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.TRUE)));
        AssertJUnit.assertTrue("An account that was never disabled must be found among enabled accounts",
                containsUid(enabled, neverDisabled));
        AssertJUnit.assertTrue("An account re-enabled to loginDisabled=FALSE must be found among enabled accounts",
                containsUid(enabled, reEnabled));
        AssertJUnit.assertFalse("A disabled account must not be found among enabled accounts",
                containsUid(enabled, disabledUid));

        List<ConnectorObject> disabled = search(ocUser,
                new EqualsFilter(AttributeBuilder.build(OperationalAttributes.ENABLE_NAME, Boolean.FALSE)));
        AssertJUnit.assertTrue("A disabled account must be found among disabled accounts",
                containsUid(disabled, disabledUid));
        AssertJUnit.assertFalse("An account that was never disabled must not be found among disabled accounts",
                containsUid(disabled, neverDisabled));
        AssertJUnit.assertFalse("An account re-enabled to loginDisabled=FALSE must not be found among disabled accounts",
                containsUid(disabled, reEnabled));
    }

    private static boolean containsUid(List<ConnectorObject> objects, Uid uid) {
        return objects.stream().anyMatch(object -> uid.equals(object.getUid()));
    }

    /**
     * Unlocking clears lockedByIntruder and loginIntruderResetTime. Locking is
     * deliberately not supported — eDirectory sets the lock itself on failed binds.
     */
    @Test
    public void test150Unlock() {
        Uid uid = createUser("unlock");
        String dn = dnOf(ocUser, uid);

        // Lock it outside the connector; asserting on an account that was never locked would hold
        // whether or not unlocking works.
        EDirTestSupport.lockAccount(dn);

        // Read the way MidPoint does, with an explicit attributesToGet rather than everything:
        // that is the path where __LOCK_OUT__ has to resolve the attributes it is derived from.
        OperationOptions withLockOut = new OperationOptionsBuilder()
                .setAttributesToGet(OperationalAttributes.LOCK_OUT_NAME, Name.NAME)
                .build();
        assertSingleValue(connector.getObject(ocUser, uid, withLockOut),
                OperationalAttributes.LOCK_OUT_NAME, Boolean.TRUE);

        connector.updateDelta(ocUser, uid,
                Set.of(AttributeDeltaBuilder.build(OperationalAttributes.LOCK_OUT_NAME, Boolean.FALSE)),
                null);

        assertSingleValue(connector.getObject(ocUser, uid, withLockOut),
                OperationalAttributes.LOCK_OUT_NAME, Boolean.FALSE);
    }

    @Test
    public void test151LockIsRejected() {
        Uid uid = createUser("lock");

        try {
            connector.updateDelta(ocUser, uid,
                    Set.of(AttributeDeltaBuilder.build(OperationalAttributes.LOCK_OUT_NAME, Boolean.TRUE)),
                    null);
            AssertJUnit.fail("Locking an account should be rejected, but it succeeded");
        } catch (RuntimeException e) {
            AssertJUnit.assertTrue(
                    "Expected an UnsupportedOperationException in the cause chain, got: " + e,
                    hasCause(e, UnsupportedOperationException.class));
        }
    }

    /**
     * Adding a member to a group has to write the reciprocal groupMembership attribute
     * on the member itself ({@code EDirectoryLdapConnector.updateGroupMemberShip}).
     *
     * That happens in {@code postUpdate}, so the membership has to be added by an update:
     * a group created with an initial member does not go through it. The group is created
     * with a throwaway member because groupOfNames requires at least one.
     */
    @Test
    public void test160GroupMembership() {
        Uid initialMemberUid = createUser("initial-member");
        Uid userUid = createUser("member");
        String userDn = dnOf(ocUser, userUid);
        Uid groupUid = createGroup("grp", dnOf(ocUser, initialMemberUid));
        String groupDn = dnOf(ocGroup, groupUid);

        connector.updateDelta(ocGroup, groupUid,
                Set.of(AttributeDeltaBuilder.build("member", List.of(userDn), List.of())),
                null);

        ConnectorObject user = connector.getObject(ocUser, userUid, null);
        Attribute groupMembership = user.getAttributeByName("groupMembership");
        AssertJUnit.assertNotNull("groupMembership not set on the member", groupMembership);
        AssertJUnit.assertTrue(
                "groupMembership " + groupMembership.getValue() + " does not contain " + groupDn,
                containsIgnoreCase(groupMembership, groupDn));
    }

    /**
     * A replace of members cannot be mirrored onto groupMembership, so it is refused - before the
     * group is written, not after, which left the group rewritten and the operation failed.
     */
    @Test
    public void test161ReplaceOfMembersLeavesGroupUntouched() {
        Uid keptUid = createUser("kept-member");
        Uid otherUid = createUser("replacing-member");
        String keptDn = dnOf(ocUser, keptUid);
        Uid groupUid = createGroup("replace-grp", keptDn);

        try {
            connector.updateDelta(ocGroup, groupUid,
                    Set.of(AttributeDeltaBuilder.build("member", List.of(dnOf(ocUser, otherUid)))), null);
            AssertJUnit.fail("Replace of members was accepted");
        } catch (UnsupportedOperationException expected) {
            // expected
        }

        Attribute members = connector.getObject(ocGroup, groupUid, attributesToGet("member"))
                .getAttributeByName("member");
        AssertJUnit.assertEquals("Group members changed by a rejected replace: " + members,
                1, members.getValue().size());
        AssertJUnit.assertTrue("Group lost its member: " + members, containsIgnoreCase(members, keptDn));
    }

    /**
     * When one member's groupMembership cannot be written, the others still are, and the failure
     * names the member it is about. The group itself is already written at that point; stopping at
     * the first failure left every later member without groupMembership as well.
     *
     * <p>The rig's admin may write everything, so the failure is simulated for one member by a
     * connector whose modify throws for that DN; all other writes reach the server. Its type
     * decides whether midPoint retries: a permission problem must stay one, an I/O error must stay
     * retryable.
     */
    @Test
    public void test162MembershipWritesContinuePastAFailure() {
        assertPartialMembershipFailure("denied", new PermissionDeniedException("simulated: no write access"),
                PermissionDeniedException.class);
        assertPartialMembershipFailure("unreachable", new ConnectorIOException("simulated: connection lost"),
                ConnectorIOException.class);
    }

    private void assertPartialMembershipFailure(String purpose, RuntimeException simulated,
            Class<? extends RuntimeException> expected) {
        Uid firstUid = createUser("partial-first-" + purpose);
        Uid failingUid = createUser("partial-failing-" + purpose);
        Uid lastUid = createUser("partial-last-" + purpose);
        Uid groupUid = createGroup("partial-grp-" + purpose, dnOf(ocUser, createUser("partial-initial-" + purpose)));
        String groupDn = dnOf(ocGroup, groupUid);
        String failingDn = dnOf(ocUser, failingUid);

        EDirectoryLdapConnector failing = new EDirectoryLdapConnector() {
            @Override
            protected void modify(Dn dn, List<Modification> modifications, OperationOptions options) {
                if (dn.getName().equalsIgnoreCase(failingDn)) {
                    throw simulated;
                }
                super.modify(dn, modifications, options);
            }
        };
        failing.init(EDirTestSupport.createConfiguration());
        try {
            failing.updateDelta(ocGroup, groupUid, Set.of(AttributeDeltaBuilder.build("member",
                    List.of(dnOf(ocUser, firstUid), failingDn, dnOf(ocUser, lastUid)), null)),
                    new OperationOptionsBuilder().build());
            AssertJUnit.fail("The failed groupMembership write was not reported");
        } catch (RuntimeException e) {
            AssertJUnit.assertEquals("Wrong exception type for " + simulated + ": " + e, expected, e.getClass());
            AssertJUnit.assertTrue("Failure does not name the member: " + e.getMessage(),
                    e.getMessage().toLowerCase().contains(failingDn.toLowerCase()));
        } finally {
            failing.dispose();
        }

        for (Uid uid : List.of(firstUid, lastUid)) {
            Attribute groupMembership = connector.getObject(ocUser, uid, attributesToGet("groupMembership"))
                    .getAttributeByName("groupMembership");
            AssertJUnit.assertTrue("groupMembership not written on " + dnOf(ocUser, uid) + ": " + groupMembership,
                    groupMembership != null && containsIgnoreCase(groupMembership, groupDn));
        }
    }

    private static OperationOptions attributesToGet(String... attributes) {
        return new OperationOptionsBuilder().setAttributesToGet(attributes).build();
    }

    @Test
    public void test170Password() {
        String cn = uniqueName("passwd");
        Set<Attribute> attributes = userAttributes(cn);
        attributes.add(AttributeBuilder.build(OperationalAttributes.PASSWORD_NAME,
                new GuardedString(testPassword.toCharArray())));

        Uid uid = connector.create(ocUser, attributes, null);

        AssertJUnit.assertNotNull("Account with a password could not be created", uid);
        AssertJUnit.assertNotNull(connector.getObject(ocUser, uid, null));
    }

    /**
     * The add request is logged at INFO, the level an operator raises the log to when
     * provisioning fails, so it must not carry the new account's password. userPassword is
     * binary, so a leak shows as hex bytes rather than as the password itself; both are checked.
     *
     * <p>ConnId's default logger writes through System.out on every call, so capturing that
     * captures the log. The test insists on seeing this account's add request in it, so it
     * cannot pass just because logging was off.
     */
    @Test
    public void test171PasswordIsNotLoggedOnCreate() {
        String cn = uniqueName("passwdlog");
        Set<Attribute> attributes = userAttributes(cn);
        attributes.add(AttributeBuilder.build(OperationalAttributes.PASSWORD_NAME,
                new GuardedString(testPassword.toCharArray())));

        String log = captureLog(() -> connector.create(ocUser, attributes, null));

        AssertJUnit.assertTrue("The add request for " + cn + " was not logged, so this test proves nothing",
                log.contains("Add REQ Entry") && log.contains(cn));
        AssertJUnit.assertFalse("The password was logged in clear text", log.contains(testPassword));
        AssertJUnit.assertFalse("The password was logged as hex bytes",
                log.toLowerCase().contains(hexBytes(testPassword)));
    }

    /**
     * Runs the action and returns what ConnId's default logger wrote meanwhile: ERROR records go to
     * System.err, everything else to System.out. Both streams still reach the console.
     */
    private static String captureLog(Runnable action) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(tee(originalOut, captured));
        System.setErr(tee(originalErr, captured));
        try {
            action.run();
        } finally {
            System.out.flush();
            System.err.flush();
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return captured.toString(StandardCharsets.UTF_8);
    }

    private static PrintStream tee(PrintStream original, ByteArrayOutputStream captured) {
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                synchronized (captured) {
                    captured.write(b);
                }
                original.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                synchronized (captured) {
                    captured.write(b, off, len);
                }
                original.write(b, off, len);
            }
        }, true, StandardCharsets.UTF_8);
    }

    /** As the Directory API prints a binary value: "0x51 0x77 ...", lower-cased for comparison. */
    private static String hexBytes(String value) {
        StringBuilder sb = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(String.format("0x%02x", b));
        }
        return sb.toString();
    }

    /**
     * The connection log records an add the server refused as an error, not as a success. The
     * connector used to log success as soon as the response arrived, before reading its result.
     */
    @Test
    public void test172RefusedAddIsNotLoggedAsSuccess() {
        String cn = uniqueName("duplicate");
        createUserWithCn(cn);

        String log = captureLog(() -> {
            try {
                createUserWithCn(cn);
                AssertJUnit.fail("A second entry with the same DN was created");
            } catch (AlreadyExistsException expected) {
                // expected
            }
        });

        assertConnectionLog(log, "add", "cn=" + cn);
    }

    /** The same for a modify: here eDirectory refuses to change the naming attribute. */
    @Test
    public void test173RefusedModifyIsNotLoggedAsSuccess() {
        Uid uid = createUser("rdn-change");
        String dn = dnOf(ocUser, uid);

        String log = captureLog(() -> {
            try {
                connector.updateDelta(ocUser, uid,
                        Set.of(AttributeDeltaBuilder.build("cn", "renamed-" + EDirTestSupport.RUN_ID)), null);
                AssertJUnit.fail("Changing the naming attribute was accepted");
            } catch (ConnectorException expected) {
                // expected: refused by the server
            }
        });

        assertConnectionLog(log, "modify", dn);
    }

    private static void assertConnectionLog(String log, String operation, String dn) {
        String dnLower = dn.toLowerCase();
        List<String> records = log.lines()
                .filter(line -> line.contains("Message: CONN ") && line.contains(" " + operation + " ")
                        && line.toLowerCase().contains(dnLower))
                .collect(java.util.stream.Collectors.toList());
        AssertJUnit.assertTrue("Refused " + operation + " logged as success: " + records,
                records.stream().noneMatch(line -> line.contains(" " + operation + " success")));
        AssertJUnit.assertTrue("Refused " + operation + " not logged as an error at ERROR: " + records,
                records.stream().anyMatch(line -> line.contains(" " + operation + " error: ")
                        && line.contains("Level: ERROR")));
    }

    /** modifyTimestamp-based sync: a token taken before a create has to yield that create. */
    @Test
    public void test200Sync() {
        SyncToken token = connector.getLatestSyncToken(ocUser);
        AssertJUnit.assertNotNull("No sync token returned", token);

        Uid uid = createUser("sync");

        List<SyncDelta> deltas = new ArrayList<>();
        connector.sync(ocUser, token, delta -> {
            deltas.add(delta);
            return true;
        }, null);

        AssertJUnit.assertTrue("Created account " + uid + " did not show up in sync results",
                deltas.stream().anyMatch(d -> uid.equals(d.getUid())));
    }

    /**
     * A handler returning false asks the connector to stop: midPoint does that when the task is
     * suspended or the run's change limit is reached, and then keeps the old token so the next run
     * starts over. No further delta may arrive, and no final token either, since that would claim
     * every change up to it was delivered. The connection must stay usable afterwards.
     *
     * <p>Runs on the bare connector. Through a facade, ConnId's result buffer stops forwarding
     * deltas once the caller says stop, which hides a connector that keeps reading the search.
     */
    @Test
    public void test201SyncStopsWhenHandlerSaysSo() {
        SyncToken token = connector.getLatestSyncToken(ocUser);
        Uid first = createUser("syncstop1");
        Uid second = createUser("syncstop2");

        EDirectoryLdapConnector bare = new EDirectoryLdapConnector();
        bare.init(EDirTestSupport.createConfiguration());
        // The facade turns null options into empty ones; the connector itself does not accept null.
        OperationOptions options = new OperationOptionsBuilder().build();
        try {
            List<SyncDelta> delivered = new ArrayList<>();
            List<SyncToken> finalTokens = new ArrayList<>();
            bare.sync(ocUser, token, new SyncTokenResultsHandler() {
                @Override
                public boolean handle(SyncDelta delta) {
                    delivered.add(delta);
                    return false;
                }

                @Override
                public void handleResult(SyncToken finalToken) {
                    finalTokens.add(finalToken);
                }
            }, options);

            AssertJUnit.assertEquals("Deltas delivered after the handler asked to stop: " + delivered,
                    1, delivered.size());
            AssertJUnit.assertEquals("Final token reported although the sync was stopped: " + finalTokens,
                    0, finalTokens.size());

            List<SyncDelta> all = new ArrayList<>();
            bare.sync(ocUser, token, delta -> {
                all.add(delta);
                return true;
            }, options);
            for (Uid uid : List.of(first, second)) {
                AssertJUnit.assertTrue("Account " + uid + " missing from the full sync after the stopped one",
                        all.stream().anyMatch(d -> uid.equals(d.getUid())));
            }
        } finally {
            bare.dispose();
        }
    }

    @Test
    public void test202FailedSyncReleasesSearchAndConnection() throws Exception {
        SyncToken token = connector.getLatestSyncToken(ocUser);
        createUser("syncfail1");
        createUser("syncfail2");

        // The search cursor, not the EntryCursor wrapping it: EntryCursorImpl.close() closes the
        // search cursor but never reports itself closed.
        List<SearchCursor> cursors = new ArrayList<>();
        int[] returned = {0};
        EDirectoryLdapConnector bare = new EDirectoryLdapConnector() {
            @Override
            protected ModifyTimestampSyncStrategy<EDirectoryLdapConfiguration> createModifyTimestampSyncStrategy() {
                ConnectionManager<EDirectoryLdapConfiguration> manager = new ConnectionManager<>(
                        getConfiguration(), getErrorHandler(), getConnectionLog()) {
                    @Override
                    public LdapNetworkConnection getConnection(Dn base, OperationOptions options) {
                        LdapNetworkConnection connection =
                                new LdapNetworkConnection(EDirTestSupport.rigConnectionConfig()) {
                            @Override
                            public SearchCursor search(SearchRequest searchRequest) throws LdapException {
                                SearchCursor cursor = super.search(searchRequest);
                                cursors.add(cursor);
                                return cursor;
                            }
                        };
                        try {
                            connection.bind();
                        } catch (LdapException e) {
                            throw new IllegalStateException("Cannot bind the test connection", e);
                        }
                        return connection;
                    }

                    @Override
                    public void returnConnection(LdapNetworkConnection connection) {
                        returned[0]++;
                        connection.close();
                    }
                };
                return new ModifyTimestampSyncStrategy<>(getConfiguration(), manager, getSchemaManager(),
                        getSchemaTranslator(), getErrorHandler(), false);
            }
        };
        bare.init(EDirTestSupport.createConfiguration());
        try {
            try {
                bare.sync(ocUser, token, delta -> {
                    throw new IllegalStateException("handler failed");
                }, new OperationOptionsBuilder().build());
                AssertJUnit.fail("The handler's exception was swallowed");
            } catch (IllegalStateException e) {
                AssertJUnit.assertEquals("handler failed", e.getMessage());
            }
            AssertJUnit.assertEquals("Sync searches started", 1, cursors.size());
            AssertJUnit.assertTrue("Sync search cursor left open after the handler failed",
                    cursors.get(0).isClosed());
            AssertJUnit.assertEquals("Connection returns after the handler failed", 1, returned[0]);
        } finally {
            bare.dispose();
        }
    }

    @Test
    public void test900Delete() {
        Uid uid = createUser("delete");

        connector.delete(ocUser, uid, null);

        AssertJUnit.assertTrue("Account still found after delete",
                search(ocUser, new EqualsFilter(uid)).isEmpty());
    }

    // ----------------------------------------------------------------- helpers

    private Uid createUser(String prefix) {
        return createUserWithCn(uniqueName(prefix));
    }

    private Uid createUserWithCn(String cn) {
        return connector.create(ocUser, userAttributes(cn), null);
    }

    private Set<Attribute> userAttributes(String cn) {
        Set<Attribute> attributes = new HashSet<>();
        attributes.add(AttributeBuilder.build(Name.NAME, "cn=" + cn + "," + usersContainer));
        attributes.add(AttributeBuilder.build("cn", cn));
        // inetOrgPerson inherits the mandatory sn from person.
        attributes.add(AttributeBuilder.build("sn", cn));
        return attributes;
    }

    private Uid createGroup(String prefix, String memberDn) {
        String cn = uniqueName(prefix);
        Set<Attribute> attributes = new HashSet<>();
        attributes.add(AttributeBuilder.build(Name.NAME, "cn=" + cn + "," + groupsContainer));
        attributes.add(AttributeBuilder.build("cn", cn));
        attributes.add(AttributeBuilder.build("member", memberDn));

        return connector.create(ocGroup, attributes, null);
    }

    private String dnOf(ObjectClass objectClass, Uid uid) {
        return connector.getObject(objectClass, uid, null).getName().getNameValue();
    }

    private List<ConnectorObject> search(ObjectClass objectClass, EqualsFilter filter) {
        List<ConnectorObject> results = new ArrayList<>();
        connector.search(objectClass, filter, object -> {
            results.add(object);
            return true;
        }, null);
        return results;
    }

    private String uniqueName(String prefix) {
        return EDirTestSupport.testName(prefix);
    }

    private static ObjectClassInfo findObjectClassInfo(Schema schema, ObjectClass objectClass) {
        return schema.getObjectClassInfo().stream()
                .filter(oci -> objectClass.is(oci.getType()))
                .findFirst()
                .orElse(null);
    }

    private static AttributeInfo findAttributeInfo(ObjectClassInfo oci, String attributeName) {
        return oci.getAttributeInfo().stream()
                .filter(ai -> ai.getName().equalsIgnoreCase(attributeName))
                .findFirst()
                .orElse(null);
    }

    private static void assertSingleValue(ConnectorObject object, String attributeName, Object expected) {
        AssertJUnit.assertNotNull(object);
        Attribute attribute = object.getAttributeByName(attributeName);
        AssertJUnit.assertNotNull("Attribute " + attributeName + " not present on " + object.getName(), attribute);
        AssertJUnit.assertEquals("Wrong value of " + attributeName,
                expected, attribute.getValue().get(0));
    }

    private static boolean containsIgnoreCase(Attribute attribute, String expected) {
        return attribute.getValue().stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .anyMatch(value -> value.equalsIgnoreCase(expected));
    }

    private static boolean hasCause(Throwable throwable, Class<? extends Throwable> type) {
        for (Throwable t = throwable; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

}
