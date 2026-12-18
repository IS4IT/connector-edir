/* SPDX-License-Identifier: Apache-2.0 */
package com.evolveum.polygon.connector.ldap;

import org.apache.directory.api.ldap.model.message.LdapResult;
import org.apache.directory.api.ldap.model.message.LdapResultImpl;
import org.apache.directory.api.ldap.model.message.ResultCodeEnum;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.OperationTimeoutException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;
import org.testng.Assert;
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

/**
 * Which ConnId exception a failed LDAP result becomes. midPoint decides from the class what kind
 * of failure it is (midPoint 4.10 ConnIdUtil): PermissionDeniedException is a security violation,
 * ConfigurationException a misconfigured resource, OperationTimeoutException and
 * ConnectorIOException a communication error it may retry, and a plain ConnectorException a
 * generic error of that one operation. The class is asserted exactly, since several are subclasses
 * of others.
 */
public class TestErrorHandler {

    @DataProvider
    public Object[][] classification() {
        return new Object[][] {
                // A server-side limit is not an access problem.
                { ResultCodeEnum.TIME_LIMIT_EXCEEDED, OperationTimeoutException.class },
                { ResultCodeEnum.SIZE_LIMIT_EXCEEDED, ConnectorException.class },
                // eDirectory reports many per-object NDS errors as "other"; not a resource misconfiguration.
                { ResultCodeEnum.OTHER, ConnectorException.class },
                // Unchanged.
                { ResultCodeEnum.INSUFFICIENT_ACCESS_RIGHTS, PermissionDeniedException.class },
                { ResultCodeEnum.UNWILLING_TO_PERFORM, PermissionDeniedException.class },
                { ResultCodeEnum.LOOP_DETECT, ConfigurationException.class },
                { ResultCodeEnum.NO_SUCH_OBJECT, UnknownUidException.class },
        };
    }

    @Test(dataProvider = "classification")
    public void testResultCodeClassification(ResultCodeEnum resultCode, Class<? extends RuntimeException> expected) {
        LdapResult result = new LdapResultImpl();
        result.setResultCode(resultCode);
        result.setDiagnosticMessage("");

        RuntimeException exception = new ErrorHandler().processLdapResult("Test operation", result);

        Assert.assertEquals(exception.getClass(), expected, resultCode + " became " + exception);
        Assert.assertTrue(exception.getMessage().contains(String.valueOf(resultCode.getResultCode())),
                "The message should name the result code: " + exception.getMessage());
    }
}
