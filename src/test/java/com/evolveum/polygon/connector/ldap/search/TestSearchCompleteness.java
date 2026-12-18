/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap.search;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.directory.api.ldap.model.cursor.SearchCursor;
import org.apache.directory.api.ldap.model.entry.DefaultEntry;
import org.apache.directory.api.ldap.model.entry.Entry;
import org.apache.directory.api.ldap.model.exception.LdapException;
import org.apache.directory.api.ldap.model.filter.PresenceNode;
import org.apache.directory.api.ldap.model.message.ReferralImpl;
import org.apache.directory.api.ldap.model.message.Response;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.message.SearchResultDoneImpl;
import org.apache.directory.api.ldap.model.message.SearchResultEntryImpl;
import org.apache.directory.api.ldap.model.message.SearchScope;
import org.apache.directory.api.ldap.model.message.controls.PagedResults;
import org.apache.directory.api.ldap.model.message.controls.PagedResultsImpl;
import org.apache.directory.api.ldap.model.message.controls.SortRequest;
import org.apache.directory.api.ldap.model.message.controls.SortRequestImpl;
import org.apache.directory.api.ldap.extras.controls.vlv.VirtualListViewResponseImpl;
import org.apache.directory.api.ldap.extras.controls.vlv.VirtualListViewResultCode;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.apache.directory.ldap.client.api.SearchCursorImpl;
import org.apache.directory.ldap.client.api.future.SearchFuture;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.SortKey;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import com.evolveum.polygon.connector.ldap.ConnectionLog;
import com.evolveum.polygon.connector.ldap.ErrorHandler;
import com.evolveum.polygon.connector.ldap.connection.ConnectionManager;
import com.evolveum.polygon.connector.ldap.edirectory.EDirectoryLdapConfiguration;

/**
 * A search strategy may only report a search as complete when it is. midPoint's reconciliation
 * takes every account missing from a complete result as deleted, so a search that stops early
 * while saying it finished makes midPoint delete or deprovision live accounts.
 *
 * <p>The strategies run against a connection that answers each search request with the next
 * scripted page, so this needs no server.
 */
public class TestSearchCompleteness {

    private static final Dn BASE = dn("ou=users,o=data");

    private EDirectoryLdapConfiguration configuration;
    private CountingConnectionManager connectionManager;

    @BeforeMethod
    public void setUp() {
        configuration = new EDirectoryLdapConfiguration();
        configuration.setHost("localhost");
        configuration.setPort(636);
        configuration.setBaseContext("o=data");
        configuration.recompute();
        connectionManager = new CountingConnectionManager(configuration);
    }

    // --- Simple paged results

    @Test
    public void testPagedSearchReturnsEverything() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")),
                page(entry("cn=c"), pagedDone(null)));
        RecordingPaged search = paged(connection);

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(search.handled, List.of("cn=a", "cn=b", "cn=c"));
        Assert.assertTrue(search.isCompleteResultSet());
    }

    /** RFC 2696 lets a server return an empty page while more remain; the cookie says so. */
    @Test
    public void testPagedSearchContinuesPastEmptyPage() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")),
                page(pagedDone("c2")),
                page(entry("cn=c"), pagedDone(null)));
        RecordingPaged search = paged(connection);

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(search.handled, List.of("cn=a", "cn=b", "cn=c"),
                "An empty page with a live cookie ended the search early");
        Assert.assertTrue(search.isCompleteResultSet());
    }

    /** An empty page that does not advance the cookie can only repeat: fail, do not end quietly. */
    @Test
    public void testPagedSearchFailsWhenStuck() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), pagedDone("c1")),
                page(pagedDone("c1")));
        RecordingPaged search = paged(connection);

        ConnectorException e = Assert.expectThrows(ConnectorException.class,
                () -> search.search(BASE, all(), SearchScope.SUBTREE, null));

        Assert.assertTrue(e.getMessage().contains("empty page"), e.getMessage());
    }

    /**
     * A paged search that ran to its end is closed by the server (empty cookie). Finishing it
     * anyway with size 0 and no cookie was a new search: eDirectory returned the whole result a
     * second time, and each entry was logged at WARN and thrown away.
     */
    @Test
    public void testCompletedPagedSearchIsNotSentAgain() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")),
                page(entry("cn=c"), pagedDone(null)));
        RecordingPaged search = paged(connection);

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(connection.requests, List.of("size=2 cookie=-", "size=2 cookie=c1"),
                "Requests sent for a paged search that ran to its end");
    }

    /** Stopped on the first page: the cursor's ABANDON ends it, and nothing is left to finish. */
    @Test
    public void testPagedSearchStoppedOnFirstPageIsNotSentAgain() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")));
        RecordingPaged search = paged(connection);
        search.stopAt = "cn=a";

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(search.handled, List.of("cn=a"));
        Assert.assertEquals(connection.requests, List.of("size=2 cookie=-"),
                "Requests sent for a paged search stopped on its first page");
    }

    /** Stopped on a later page: RFC 2696 abandons with size 0 and the last cookie returned. */
    @Test
    public void testPagedSearchStoppedLaterIsAbandonedWithItsCookie() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")),
                page(entry("cn=c"), entry("cn=d"), pagedDone("c2")));
        RecordingPaged search = paged(connection);
        search.stopAt = "cn=c";

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(search.handled, List.of("cn=a", "cn=b", "cn=c"));
        Assert.assertEquals(connection.requests, List.of("size=2 cookie=-", "size=2 cookie=c1", "size=0 cookie=c1"));
    }

    @Test
    public void testPagedSearchFailsOnReferral() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(page(referralDone()));
        RecordingPaged search = paged(connection);

        ConnectorException e = Assert.expectThrows(ConnectorException.class,
                () -> search.search(BASE, all(), SearchScope.SUBTREE, null));

        Assert.assertTrue(e.getMessage().contains("ldap://other.example"), e.getMessage());
    }

    // --- A handler that throws

    /**
     * When the handler throws, its exception has to come through unchanged, and the search must not
     * be left running: without the ABANDON the server keeps sending the rest of the result, and the
     * connection stays out of the pool (a runAs connection is never closed).
     */
    @Test
    public void testPagedSearchIsAbandonedWhenHandlerThrows() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), pagedDone("c1")),
                page(entry("cn=c"), pagedDone(null)));
        RecordingPaged search = paged(connection);
        search.failAt = "cn=b";

        assertAbandonedAfterHandlerFailure(connection, () -> search.search(BASE, all(), SearchScope.SUBTREE, null));
    }

    @Test
    public void testDefaultSearchIsAbandonedWhenHandlerThrows() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), entry("cn=c"), done(ResultCodeEnum.SUCCESS)));
        RecordingDefault search = new RecordingDefault(connectionManager, configuration, null);
        search.setExplicitConnection(connection);
        search.failAt = "cn=b";

        assertAbandonedAfterHandlerFailure(connection, () -> search.search(BASE, all(), SearchScope.SUBTREE, null));
    }

    @Test
    public void testVlvSearchIsAbandonedWhenHandlerThrows() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), vlvDone(3)),
                page(entry("cn=c"), vlvDone(3)));
        RecordingVlv search = vlv(connection);
        search.failAt = "cn=b";

        assertAbandonedAfterHandlerFailure(connection, () -> search.search(BASE, all(), SearchScope.SUBTREE, null));
    }

    private void assertAbandonedAfterHandlerFailure(ScriptedConnection connection, Assert.ThrowingRunnable search) {
        // The server is still sending the result when the handler throws.
        connection.requestsCompleted = false;

        IllegalStateException e = Assert.expectThrows(IllegalStateException.class, search);

        Assert.assertEquals(e.getMessage(), HANDLER_FAILURE, "The handler's exception did not come through");
        Assert.assertEquals(connection.abandoned, 1, "Searches abandoned after the handler threw");
        Assert.assertEquals(connectionManager.returned, 1, "Times the connection was returned");
    }

    // --- No paging

    /**
     * Ignoring the referral re-sent the identical search until the attempt limit, delivering
     * the same entries to midPoint on every round.
     */
    @Test
    public void testDefaultSearchFailsOnReferralWithoutRepeating() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), referralDone()),
                page(entry("cn=a"), referralDone()),
                page(entry("cn=a"), referralDone()));
        RecordingDefault search = new RecordingDefault(connectionManager, configuration, null);
        search.setExplicitConnection(connection);

        ConnectorException e = Assert.expectThrows(ConnectorException.class,
                () -> search.search(BASE, all(), SearchScope.SUBTREE, null));

        Assert.assertTrue(e.getMessage().contains("ldap://other.example"), e.getMessage());
        Assert.assertEquals(connection.searches, 1, "The referred search was sent again");
        Assert.assertEquals(search.handled, List.of("cn=a"));
    }

    // --- Virtual list view

    @Test
    public void testVlvSearchReturnsEverything() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), vlvDone(3)),
                page(entry("cn=c"), vlvDone(3)));
        RecordingVlv search = vlv(connection);

        search.search(BASE, all(), SearchScope.SUBTREE, null);

        Assert.assertEquals(search.handled, List.of("cn=a", "cn=b", "cn=c"));
        Assert.assertTrue(search.isCompleteResultSet());
    }

    /** The server said there are three entries; an empty page after two means one is missing. */
    @Test
    public void testVlvSearchFailsOnEmptyPageShortOfListSize() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(
                page(entry("cn=a"), entry("cn=b"), vlvDone(3)),
                page(vlvDone(3)));
        RecordingVlv search = vlv(connection);

        ConnectorException e = Assert.expectThrows(ConnectorException.class,
                () -> search.search(BASE, all(), SearchScope.SUBTREE, null));

        Assert.assertTrue(e.getMessage().contains("index 3 of 3"), e.getMessage());
    }

    @Test
    public void testVlvSearchFailsOnReferral() throws Exception {
        ScriptedConnection connection = new ScriptedConnection(page(referralDone()));
        RecordingVlv search = vlv(connection);

        ConnectorException e = Assert.expectThrows(ConnectorException.class,
                () -> search.search(BASE, all(), SearchScope.SUBTREE, null));

        Assert.assertTrue(e.getMessage().contains("ldap://other.example"), e.getMessage());
    }

    // --- helpers

    private static final String HANDLER_FAILURE = "handler failed";

    private static void failIfAsked(String rdn, String failAt) {
        if (rdn.equals(failAt)) {
            throw new IllegalStateException(HANDLER_FAILURE);
        }
    }

    /** Counts the connections handed back; the scripted connection belongs to no pool. */
    private static final class CountingConnectionManager extends ConnectionManager<EDirectoryLdapConfiguration> {
        int returned;

        CountingConnectionManager(EDirectoryLdapConfiguration configuration) {
            super(configuration, new ErrorHandler(), new ConnectionLog());
        }

        @Override
        public void returnConnection(org.apache.directory.ldap.client.api.LdapNetworkConnection connection) {
            returned++;
        }
    }

    private RecordingPaged paged(ScriptedConnection connection) {
        configuration.setPagingBlockSize(2);
        RecordingPaged search = new RecordingPaged(connectionManager, configuration, null);
        search.setExplicitConnection(connection);
        return search;
    }

    private RecordingVlv vlv(ScriptedConnection connection) {
        configuration.setPagingBlockSize(2);
        // An explicit sort key keeps VLV from asking the schema for a sort attribute.
        OperationOptions options = new OperationOptionsBuilder().setSortKeys(new SortKey("cn", true)).build();
        RecordingVlv search = new RecordingVlv(connectionManager, configuration, options);
        search.setExplicitConnection(connection);
        return search;
    }

    private static PresenceNode all() {
        return new PresenceNode("objectClass");
    }

    private static List<Response> page(Response... responses) {
        return Arrays.asList(responses);
    }

    private static Response entry(String rdn) throws LdapException {
        SearchResultEntryImpl entry = new SearchResultEntryImpl(1);
        entry.setEntry(new DefaultEntry(rdn + "," + BASE, rdn.replace('=', ':').replaceFirst(":", ": ")));
        return entry;
    }

    private static SearchResultDoneImpl done(ResultCodeEnum resultCode) {
        SearchResultDoneImpl done = new SearchResultDoneImpl(1);
        done.getLdapResult().setResultCode(resultCode);
        done.getLdapResult().setDiagnosticMessage("");
        return done;
    }

    private static Response pagedDone(String cookie) {
        SearchResultDoneImpl done = done(ResultCodeEnum.SUCCESS);
        PagedResults control = new PagedResultsImpl();
        control.setCookie(cookie == null ? new byte[0] : cookie.getBytes(StandardCharsets.UTF_8));
        control.setSize(0);
        done.addControl(control);
        return done;
    }

    private static Response vlvDone(int contentCount) {
        SearchResultDoneImpl done = done(ResultCodeEnum.SUCCESS);
        VirtualListViewResponseImpl control = new VirtualListViewResponseImpl();
        control.setContentCount(contentCount);
        control.setTargetPosition(1);
        control.setVirtualListViewResult(VirtualListViewResultCode.SUCCESS);
        done.addControl(control);
        return done;
    }

    private static Response referralDone() {
        SearchResultDoneImpl done = done(ResultCodeEnum.REFERRAL);
        ReferralImpl referral = new ReferralImpl();
        referral.addLdapUrl("ldap://other.example:389/ou=users,o=data");
        done.getLdapResult().setReferral(referral);
        return done;
    }

    private static Dn dn(String dn) {
        try {
            return new Dn(dn);
        } catch (LdapException e) {
            throw new IllegalArgumentException(dn, e);
        }
    }

    private static final class RecordingPaged extends SimplePagedResultsSearchStrategy<EDirectoryLdapConfiguration> {
        final List<String> handled = new ArrayList<>();
        /** The handler returns false at this entry, as midPoint's does when it has enough. */
        String stopAt;
        /** The handler throws at this entry, as midPoint's or the entry conversion may. */
        String failAt;

        RecordingPaged(ConnectionManager<EDirectoryLdapConfiguration> manager, EDirectoryLdapConfiguration configuration,
                OperationOptions options) {
            super(manager, configuration, null, ObjectClass.ACCOUNT, null, null, new ErrorHandler(), new ConnectionLog(), options);
        }

        @Override
        protected boolean handleResult(Entry entry) {
            String rdn = entry.getDn().getRdn().getName();
            failIfAsked(rdn, failAt);
            handled.add(rdn);
            return !rdn.equals(stopAt);
        }
    }

    private static final class RecordingDefault extends DefaultSearchStrategy<EDirectoryLdapConfiguration> {
        final List<String> handled = new ArrayList<>();

        RecordingDefault(ConnectionManager<EDirectoryLdapConfiguration> manager, EDirectoryLdapConfiguration configuration,
                OperationOptions options) {
            super(manager, configuration, null, ObjectClass.ACCOUNT, null, null, new ErrorHandler(), new ConnectionLog(), options);
        }

        /** The handler throws at this entry, as midPoint's or the entry conversion may. */
        String failAt;

        @Override
        protected boolean handleResult(Entry entry) {
            String rdn = entry.getDn().getRdn().getName();
            failIfAsked(rdn, failAt);
            handled.add(rdn);
            return true;
        }
    }

    private static final class RecordingVlv extends VlvSearchStrategy<EDirectoryLdapConfiguration> {
        final List<String> handled = new ArrayList<>();

        RecordingVlv(ConnectionManager<EDirectoryLdapConfiguration> manager, EDirectoryLdapConfiguration configuration,
                OperationOptions options) {
            super(manager, configuration, null, ObjectClass.ACCOUNT, null, null, new ErrorHandler(), new ConnectionLog(), options);
        }

        /** The handler throws at this entry, as midPoint's or the entry conversion may. */
        String failAt;

        @Override
        protected boolean handleResult(Entry entry) {
            String rdn = entry.getDn().getRdn().getName();
            failIfAsked(rdn, failAt);
            handled.add(rdn);
            return true;
        }

        @Override
        protected SortRequest createSortControl(String defaultSortLdapAttribute, String defaultSortOrderingRule) {
            SortRequest sort = new SortRequestImpl();
            sort.addSortKey(new org.apache.directory.api.ldap.model.message.controls.SortKey("cn"));
            return sort;
        }
    }

    /**
     * Answers each search request with the next scripted page; once the script runs out, with an
     * empty successful result (which is what finishing a paged search receives). Never opens a socket.
     */
    private static final class ScriptedConnection extends LdapNetworkConnection {

        private final Deque<List<Response>> pages;
        int searches;
        /** Each request's paged results control, as "size=N cookie=C" ("-" for none). */
        final List<String> requests = new ArrayList<>();

        @SafeVarargs
        ScriptedConnection(List<Response>... pages) {
            super("localhost", 1);
            this.pages = new ArrayDeque<>(Arrays.asList(pages));
        }

        @Override
        public SearchCursor search(SearchRequest searchRequest) {
            searches++;
            PagedResults paging = (PagedResults) searchRequest.getControl(PagedResults.OID);
            if (paging != null) {
                byte[] cookie = paging.getCookie();
                requests.add("size=" + paging.getSize() + " cookie="
                        + (cookie == null || cookie.length == 0 ? "-" : new String(cookie, StandardCharsets.UTF_8)));
            }
            List<Response> page = pages.isEmpty() ? List.of(done(ResultCodeEnum.SUCCESS)) : pages.poll();
            SearchFuture future = new SearchFuture(this, searchRequest.getMessageId());
            try {
                for (Response response : page) {
                    future.set(response);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return new SearchCursorImpl(future, 5, TimeUnit.SECONDS);
        }

        /** False makes the client treat each search as still running, so closing early abandons it. */
        boolean requestsCompleted = true;

        @Override
        public boolean isRequestCompleted(int messageId) {
            return requestsCompleted;
        }

        int abandoned;

        @Override
        public void abandon(int messageId) {
            abandoned++;
        }

        @Override
        public void close() {
        }
    }
}
