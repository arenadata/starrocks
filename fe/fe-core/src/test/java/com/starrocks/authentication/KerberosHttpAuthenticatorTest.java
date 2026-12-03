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

import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.common.Config;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.http.BaseRequest;
import com.starrocks.persist.EditLog;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.analyzer.Analyzer;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.sql.parser.SqlParser;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import mockit.Mock;
import mockit.MockUp;
import org.ietf.jgss.GSSCredential;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosHttpAuthenticatorTest {
    private static final String TOKEN = "Negotiate AAAA";

    // read by the fakes below; static because a fake outlives the test instance that created it
    private static boolean spnegoEnabled;
    private static String srcPrincipal;
    private static AuthenticationException tokenFailure;

    @BeforeEach
    public void setUp() throws Exception {
        spnegoEnabled = true;
        srcPrincipal = null;
        tokenFailure = null;

        EditLog editLog = spy(new EditLog(null));
        doNothing().when(editLog).logEdit(anyShort(), any());
        GlobalStateMgr.getCurrentState().setEditLog(editLog);
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);

        new MockUp<KerberosLoginManager>() {
            @Mock
            public static boolean isHttpSpnegoEnabled() {
                return spnegoEnabled;
            }

            @Mock
            public static GSSCredential httpAcceptorCredential() {
                return null;
            }
        };
        new MockUp<GssAcceptor>() {
            @Mock
            public static GssAcceptor.GssAcceptResult acceptSingle(byte[] token, GSSCredential acceptor)
                    throws AuthenticationException {
                if (tokenFailure != null) {
                    throw tokenFailure;
                }
                return new GssAcceptor.GssAcceptResult(true, srcPrincipal, new byte[] {7});
            }
        };
        new MockUp<BaseRequest>() {
            @Mock
            public String getHostString() {
                return "127.0.0.1";
            }
        };
    }

    private static void createUser(String sql) throws Exception {
        CreateUserStmt stmt = (CreateUserStmt) SqlParser.parse(sql, 32).get(0);
        Analyzer.analyze(stmt, new ConnectContext());
        GlobalStateMgr.getCurrentState().getAuthenticationMgr().createUser(stmt);
    }

    private static BaseRequest request(String uri, String authorization) {
        FullHttpRequest httpRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        if (authorization != null) {
            httpRequest.headers().set("Authorization", authorization);
        }
        return new BaseRequest(null, httpRequest);
    }

    private static BaseRequest negotiateRequest(String uri, String headerValue) {
        return request(uri, headerValue);
    }

    private static BaseRequest plainRequest(String uri) {
        return request(uri, null);
    }

    private static UserIdentity authenticate(String uri) throws AccessDeniedException {
        return KerberosHttpAuthenticator.authenticate(negotiateRequest(uri, TOKEN)).user();
    }

    @Test
    public void testNotNegotiateWithoutHeader() {
        Assertions.assertFalse(KerberosHttpAuthenticator.isNegotiate(plainRequest("/")));
    }

    @Test
    public void testNotNegotiateForBasic() {
        Assertions.assertFalse(KerberosHttpAuthenticator.isNegotiate(negotiateRequest("/", "Basic cm9vdDo=")));
    }

    @Test
    public void testSchemeIsCaseInsensitive() {
        Assertions.assertTrue(KerberosHttpAuthenticator.isNegotiate(negotiateRequest("/", "negotiate AAAA")));
        Assertions.assertTrue(KerberosHttpAuthenticator.isNegotiate(negotiateRequest("/", "NEGOTIATE AAAA")));
    }

    @Test
    public void testRejectsEmptyToken() {
        for (String header : List.of("Negotiate ", "Negotiate   ", "Negotiate %%%")) {
            AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                    () -> KerberosHttpAuthenticator.authenticate(negotiateRequest("/", header)));
            Assertions.assertTrue(e.getMessage().contains("invalid negotiate token"), e.getMessage());
        }
    }

    @Test
    public void testDisabledFailsClosed() {
        spnegoEnabled = false;
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> KerberosHttpAuthenticator.authenticate(negotiateRequest("/system", TOKEN)));
        Assertions.assertTrue(e.getMessage().contains("not enabled"), e.getMessage());
        Assertions.assertEquals("Basic realm=\"\"",
                KerberosHttpAuthenticator.challengeFor(negotiateRequest("/", TOKEN)));
    }

    @Test
    public void testMapsShortNameToKerberosUser() throws Exception {
        createUser("create user alice identified with kerberos");
        srcPrincipal = "alice@EXAMPLE.COM";
        UserIdentity user = authenticate("/system");
        Assertions.assertEquals("alice", user.getUser());
        Assertions.assertEquals("%", user.getHost());
    }

    @Test
    public void testHonorsPinnedAuthString() throws Exception {
        createUser("create user alice identified with kerberos as 'alice@EXAMPLE.COM'");
        srcPrincipal = "alice@EXAMPLE.COM";
        Assertions.assertEquals("alice", authenticate("/").getUser());

        createUser("create user bob identified with kerberos as 'bob@OTHERREALM.COM'");
        srcPrincipal = "bob@EXAMPLE.COM";
        Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
    }

    @Test
    public void testRejectsUserWithOtherPlugin() throws Exception {
        createUser("create user carol identified by 'pwd'");
        srcPrincipal = "carol@EXAMPLE.COM";
        Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
    }

    @Test
    public void testRejectsUnknownPrincipal() {
        srcPrincipal = "dave@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("dave"), e.getMessage());
    }

    @Test
    public void testPropagatesTokenFailure() {
        tokenFailure = new AuthenticationException("kerberos handshake failed: x");
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("x"), e.getMessage());
    }

    @Test
    public void testStrictWhenAuthCheckDisabled() {
        boolean saved = Config.enable_auth_check;
        Config.enable_auth_check = false;
        try {
            srcPrincipal = "dave@EXAMPLE.COM";
            Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        } finally {
            Config.enable_auth_check = saved;
        }
    }

    @Test
    public void testChallenge() {
        Assertions.assertEquals("Negotiate, Basic realm=\"\"",
                KerberosHttpAuthenticator.challengeFor(plainRequest("/")));
        Assertions.assertEquals("Basic realm=\"\"", KerberosHttpAuthenticator.challengeFor(negotiateRequest("/", TOKEN)));
    }
}
