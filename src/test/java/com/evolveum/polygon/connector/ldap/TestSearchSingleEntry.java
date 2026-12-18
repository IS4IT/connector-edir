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

import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.directory.api.ldap.model.entry.DefaultEntry;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.message.Response;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.message.SearchResultDoneImpl;
import org.apache.directory.api.ldap.model.message.SearchResultEntryImpl;
import org.apache.directory.api.ldap.model.message.SearchScope;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.apache.directory.ldap.client.api.SearchCursorImpl;
import org.apache.directory.api.ldap.model.cursor.SearchCursor;
import org.apache.directory.ldap.client.api.future.SearchFuture;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConnector;

/**
 * How {@code searchSingleEntry} reads a search that returns no entry. Needs no server: the
 * connection hands back a real cursor fed with canned responses.
 *
 * <p>{@code resolveDn}, read-after-create and the attribute pre-reads all turn a {@code null}
 * from it into {@link UnknownUidException}, which midPoint takes as the account being gone: it
 * marks the shadow dead and reconciliation re-creates the account. So {@code null} must mean the
 * entry is not there, and nothing else.
 */
public class TestSearchSingleEntry {

    private static final Dn ENTRY_DN = dn("cn=jdoe,ou=users,o=data");

    private EDirectoryLdapConnector connector;

    @BeforeMethod
    public void initConnector() {
        EDirectoryLdapConfiguration configuration = new EDirectoryLdapConfiguration();
        configuration.setHost("localhost");
        configuration.setPort(636);
        configuration.setBaseContext("o=data");
        connector = new EDirectoryLdapConnector();
        // init() does not connect; nothing here reaches a server.
        connector.init(configuration);
    }

    @AfterMethod
    public void disposeConnector() {
        connector.dispose();
    }

    @Test
    public void testSuccessWithoutEntryIsNotFound() {
        AssertJUnit.assertNull(search(done(ResultCodeEnum.SUCCESS)));
    }

    /** The search base does not exist — for a base-scope search, the entry itself. */
    @Test
    public void testNoSuchObjectIsNotFound() {
        AssertJUnit.assertNull(search(done(ResultCodeEnum.NO_SUCH_OBJECT)));
    }

    @Test
    public void testEntryIsReturned() throws LdapException {
        Entry entry = search(entry(ENTRY_DN), done(ResultCodeEnum.SUCCESS));

        AssertJUnit.assertNotNull(entry);
        AssertJUnit.assertEquals(ENTRY_DN, entry.getDn());
    }

    @DataProvider
    public Object[][] failedSearches() {
        return new Object[][] {
                { ResultCodeEnum.INSUFFICIENT_ACCESS_RIGHTS },
                { ResultCodeEnum.BUSY },
                { ResultCodeEnum.UNAVAILABLE },
                { ResultCodeEnum.TIME_LIMIT_EXCEEDED },
                { ResultCodeEnum.ADMIN_LIMIT_EXCEEDED },
                { ResultCodeEnum.OTHER },
        };
    }

    /** A search that failed says nothing about whether the entry exists. */
    @Test(dataProvider = "failedSearches")
    public void testFailedSearchIsNotNotFound(ResultCodeEnum resultCode) {
        try {
            Entry entry = search(done(resultCode));
            AssertJUnit.fail(resultCode + " was read as a result, entry=" + entry);
        } catch (UnknownUidException e) {
            AssertJUnit.fail(resultCode + " was reported as a missing entry: " + e.getMessage());
        } catch (RuntimeException expected) {
            AssertJUnit.assertTrue("The message should name the result code, was: " + expected.getMessage(),
                    expected.getMessage().contains(String.valueOf(resultCode.getResultCode())));
        }
    }

    /** Spot-check that the result code reaches the error handler's usual classification. */
    @Test
    public void testFailedSearchIsClassified() {
        try {
            search(done(ResultCodeEnum.INSUFFICIENT_ACCESS_RIGHTS));
            AssertJUnit.fail("expected PermissionDeniedException");
        } catch (PermissionDeniedException expected) {
            // as ErrorHandler maps it
        }
        try {
            search(done(ResultCodeEnum.BUSY));
            AssertJUnit.fail("expected ConnectorIOException");
        } catch (ConnectorIOException expected) {
            // retryable, as ErrorHandler maps unlisted codes
        }
    }

    /**
     * The server does not answer in time. The cursor is left not DONE, and closing it in the
     * finally block used to throw "Closing search cursor that is not DONE", which replaced the
     * timeout and skipped returning the connection.
     */
    @Test
    public void testTimeoutIsReportedAndConnectionReturned() {
        CannedConnection connection = new CannedConnection(50);
        try {
            search(connection);
            AssertJUnit.fail("expected the timeout to be reported");
        } catch (ConnectorIOException expected) {
            AssertJUnit.assertFalse("The timeout was replaced: " + expected.getMessage(),
                    expected.getMessage().contains("not DONE"));
        }
        AssertJUnit.assertEquals("The search that timed out should be abandoned", 1, connection.abandoned);
        AssertJUnit.assertTrue("The connection should go back to the connection manager", connection.closed);
    }

    /**
     * A second entry for what should be a single one. The search is abandoned on purpose and the
     * first entry kept; closing the abandoned cursor must not turn that into a failure.
     */
    @Test
    public void testUnexpectedSecondEntryKeepsTheFirst() throws LdapException {
        CannedConnection connection = new CannedConnection(
                entry(ENTRY_DN), entry(dn("cn=other,ou=users,o=data")), done(ResultCodeEnum.SUCCESS));

        Entry entry = search(connection);

        AssertJUnit.assertNotNull(entry);
        AssertJUnit.assertEquals(ENTRY_DN, entry.getDn());
        AssertJUnit.assertEquals("The rest of the search should be abandoned", 1, connection.abandoned);
        AssertJUnit.assertTrue("The connection should go back to the connection manager", connection.closed);
    }

    /** The normal case: the cursor is DONE, so nothing may be abandoned. */
    @Test
    public void testDoneSearchIsNotAbandoned() throws LdapException {
        CannedConnection connection = new CannedConnection(entry(ENTRY_DN), done(ResultCodeEnum.SUCCESS));

        search(connection);

        AssertJUnit.assertEquals("A finished search must not be abandoned (MID-7091)", 0, connection.abandoned);
        AssertJUnit.assertTrue("The connection should go back to the connection manager", connection.closed);
    }

    private Entry search(Response... responses) {
        return search(new CannedConnection(responses));
    }

    private Entry search(CannedConnection connection) {
        return connector.searchSingleEntry(connector.getConnectionManager(), connection,
                ENTRY_DN, null, SearchScope.OBJECT, null, "test entry", null, null);
    }

    private static SearchResultEntryImpl entry(Dn dn) throws LdapException {
        SearchResultEntryImpl found = new SearchResultEntryImpl(0);
        found.setEntry(new DefaultEntry(dn, "cn: " + dn.getRdn().getValue()));
        return found;
    }

    /** As the decoder builds it: a server's empty diagnostic message arrives as "", never null. */
    private static SearchResultDoneImpl done(ResultCodeEnum resultCode) {
        SearchResultDoneImpl done = new SearchResultDoneImpl(0);
        done.getLdapResult().setResultCode(resultCode);
        done.getLdapResult().setDiagnosticMessage("");
        return done;
    }

    private static Dn dn(String dn) {
        try {
            return new Dn(dn);
        } catch (LdapException e) {
            throw new IllegalArgumentException(dn, e);
        }
    }

    /**
     * Answers every search with the same canned responses; never opens a socket. Records what
     * happens to it, so a test can tell whether the search was abandoned and whether the connection
     * made it back to the connection manager (which closes a connection that is not a pool's own).
     */
    private static final class CannedConnection extends LdapNetworkConnection {

        private final List<Response> responses;
        private final long cursorTimeoutMillis;
        private int abandoned;
        private boolean closed;

        CannedConnection(Response... responses) {
            this(5000, responses);
        }

        CannedConnection(long cursorTimeoutMillis, Response... responses) {
            super("localhost", 1);
            this.responses = List.of(responses);
            this.cursorTimeoutMillis = cursorTimeoutMillis;
        }

        @Override
        public SearchCursor search(SearchRequest searchRequest) {
            SearchFuture future = new SearchFuture(this, searchRequest.getMessageId());
            try {
                for (Response response : responses) {
                    future.set(response);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return new SearchCursorImpl(future, cursorTimeoutMillis, TimeUnit.MILLISECONDS);
        }

        @Override
        public boolean isRequestCompleted(int messageId) {
            return false;
        }

        @Override
        public void abandon(int messageId) {
            abandoned++;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
