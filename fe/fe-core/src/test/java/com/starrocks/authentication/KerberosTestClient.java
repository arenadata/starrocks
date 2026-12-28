// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.authentication;

import com.sun.security.auth.module.Krb5LoginModule;
import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSException;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.GSSName;
import org.ietf.jgss.Oid;

import java.io.File;
import java.security.PrivilegedExceptionAction;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import javax.security.auth.Subject;

/** Real JGSS initiator logged in from a keytab, for tests of the acceptor side. */
public final class KerberosTestClient {
    public static final Oid KRB5_OID = oid("1.2.840.113554.1.2.2");
    public static final Oid SPNEGO_OID = oid("1.3.6.1.5.5.2");

    private static Oid oid(String value) {
        try {
            return new Oid(value);
        } catch (GSSException e) {
            throw new IllegalStateException(e);
        }
    }

    private final Subject subject;
    private final GSSContext context;

    public KerberosTestClient(String principal, String realm, File keytab, String targetSpn, Oid mech,
            boolean mutualAuth) throws Exception {
        Krb5LoginModule krb5 = new Krb5LoginModule();
        subject = new Subject();
        Map<String, Object> options = new HashMap<>();
        options.put("principal", principal + "@" + realm);
        options.put("useKeyTab", "true");
        options.put("keyTab", keytab.getAbsolutePath());
        options.put("storeKey", "true");
        options.put("doNotPrompt", "true");
        options.put("refreshKrb5Config", "true");
        options.put("isInitiator", "true");
        krb5.initialize(subject, null, null, options);
        if (!krb5.login() || !krb5.commit()) {
            throw new IllegalStateException("client login failed for " + principal);
        }

        context = Subject.doAs(subject, (PrivilegedExceptionAction<GSSContext>) () -> {
            GSSContext gss = GSSManager.getInstance().createContext(
                    GSSManager.getInstance().createName(targetSpn, GSSName.NT_USER_NAME),
                    mech, null, GSSContext.DEFAULT_LIFETIME);
            gss.requestMutualAuth(mutualAuth);
            return gss;
        });
    }

    /** The first token of the handshake, the value of the Authorization header once base64-encoded. */
    public byte[] firstToken() throws Exception {
        return Subject.doAs(subject,
                (PrivilegedExceptionAction<byte[]>) () -> context.initSecContext(new byte[0], 0, 0));
    }

    public String firstTokenBase64() throws Exception {
        return Base64.getEncoder().encodeToString(firstToken());
    }

    /** Feeds the acceptor's reply; true once the initiator context is established. */
    public boolean finish(byte[] replyToken) throws Exception {
        return Subject.doAs(subject, (PrivilegedExceptionAction<Boolean>) () -> {
            context.initSecContext(replyToken, 0, replyToken.length);
            return context.isEstablished();
        });
    }
}
