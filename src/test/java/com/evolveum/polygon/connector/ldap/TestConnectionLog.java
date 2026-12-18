/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap;

import org.apache.directory.api.ldap.model.message.LdapResult;
import org.apache.directory.api.ldap.model.message.LdapResultImpl;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.apache.directory.api.ldap.model.message.SearchRequest;
import org.apache.directory.api.ldap.model.message.SearchRequestImpl;
import org.apache.directory.api.ldap.model.message.SearchScope;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.ldap.client.api.LdapNetworkConnection;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * The connection log's failure records. They are what an operator sees after raising the
 * connector's log level to ERROR to watch for failures, so they must be emitted at ERROR, not
 * merely gated on it.
 *
 * <p>ConnId's default logger writes each record as one line carrying "Level: ...", ERROR to
 * System.err and everything else to System.out; both streams are captured.
 */
public class TestConnectionLog {

    /** Logged as "-"; typed, because ConnectionLog overloads every method on the connection type. */
    private static final LdapNetworkConnection NO_CONNECTION = null;

    private final ConnectionLog connectionLog = new ConnectionLog();

    @Test
    public void testOperationErrorIsLoggedAtError() {
        String log = capture(() -> connectionLog.error(NO_CONNECTION, "add", new Exception("boom"), "cn=x,o=data"));

        assertLine(log, "ERROR", "CONN - add error: boom (cn=x,o=data)");
    }

    @Test
    public void testResultErrorIsLoggedAtError() {
        LdapResult result = new LdapResultImpl();
        result.setResultCode(ResultCodeEnum.NO_SUCH_OBJECT);
        result.setDiagnosticMessage("NDS error: no such entry (-601)");

        String log = capture(() -> connectionLog.error(NO_CONNECTION, "delete", result, "cn=x,o=data"));

        assertLine(log, "ERROR", "CONN - delete error: NDS error: no such entry (-601) ("
                + ResultCodeEnum.NO_SUCH_OBJECT + ") (cn=x,o=data)");
    }

    @Test
    public void testSchemaErrorIsLoggedAtError() {
        String log = capture(() -> connectionLog.schemaError(NO_CONNECTION, new Exception("no subschema entry")));

        assertLine(log, "ERROR", "CONN - schema error: no subschema entry");
    }

    /**
     * Every field in its own place: the exception text, then base, scope, filter and tag, then the
     * number of entries.
     */
    @Test
    public void testSearchErrorRendersEveryField() throws Exception {
        SearchRequest req = new SearchRequestImpl();
        req.setBase(new Dn("ou=people,o=data"));
        req.setScope(SearchScope.SUBTREE);
        req.setFilter("(cn=x)");

        String log = capture(() -> connectionLog.searchError(NO_CONNECTION, new Exception("timed out"), req, 7, "SPR"));

        assertLine(log, "ERROR", "CONN - search error: timed out (ou=people,o=data " + req.getScope() + " "
                + req.getFilter() + " SPR): 7 entries returned");
    }

    /** Close and unbind failures the connector ignores by design are warnings, not errors. */
    @Test
    public void testIgnoredFailureIsLoggedAtWarning() {
        String log = capture(() -> connectionLog.errorTagged(NO_CONNECTION, "close",
                new Exception("connection reset"), "ignored"));

        assertLine(log, "WARN", "CONN - close error: connection reset [ignored]");
    }

    private static void assertLine(String log, String level, String message) {
        String line = log.lines()
                .filter(l -> l.contains("Message: " + message))
                .findFirst()
                .orElse(null);
        Assert.assertNotNull(line, "Expected a record with message <" + message + ">, the log was:\n" + log);
        Assert.assertTrue(line.endsWith("Message: " + message),
                "Unexpected text after the message in: " + line);
        Assert.assertTrue(line.contains("Level: " + level + "\t"),
                "Expected level " + level + " in: " + line);
    }

    private static String capture(Runnable action) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(buffer, true, StandardCharsets.UTF_8);
        System.setOut(capture);
        System.setErr(capture);
        try {
            action.run();
        } finally {
            System.out.flush();
            System.err.flush();
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
