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

import com.google.common.util.concurrent.Uninterruptibles;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosHttpAuthenticatorTest {
    private static final String TOKEN = "Negotiate AAAA";

    // read by the fakes below; static because a fake outlives the test instance that created it
    private static boolean spnegoEnabled;
    private static boolean principalShared;
    private static boolean established;
    private static boolean emptyOutput;
    private static String srcPrincipal;
    private static AuthenticationException tokenFailure;
    private static int contextsCreated;
    private static int contextsClosed;
    // read by the accept fake: when set, the next handshake waits for the latch; counted down when it does
    private static final AtomicReference<CountDownLatch> HANDSHAKE_GATE = new AtomicReference<>();
    private static CountDownLatch handshakeWaiting;
    private static final List<byte[]> ACCEPTED_TOKENS = new ArrayList<>();

    private String savedProxyUsers;
    private String[] savedChain;

    @BeforeEach
    public void setUp() throws Exception {
        savedChain = Config.authentication_chain;
        spnegoEnabled = true;
        principalShared = false;
        established = true;
        emptyOutput = false;
        srcPrincipal = null;
        tokenFailure = null;
        contextsCreated = 0;
        contextsClosed = 0;
        HANDSHAKE_GATE.set(null);
        handshakeWaiting = null;
        ACCEPTED_TOKENS.clear();
        savedProxyUsers = Config.http_kerberos_proxyusers;
        Config.http_kerberos_proxyusers = "";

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
            public static boolean isHttpPrincipalShared() {
                return principalShared;
            }

            @Mock
            public static GSSCredential httpAcceptorCredential() {
                return null;
            }
        };
        new MockUp<GssAcceptor>() {
            @Mock
            private void $init(GSSCredential acceptorCredential) {
                contextsCreated++;
            }

            @Mock
            public GssAcceptor.GssAcceptResult accept(byte[] token) throws AuthenticationException {
                CountDownLatch gate = HANDSHAKE_GATE.getAndSet(null);
                if (gate != null) {
                    handshakeWaiting.countDown();
                    Uninterruptibles.awaitUninterruptibly(gate);
                }
                if (tokenFailure != null) {
                    throw tokenFailure;
                }
                ACCEPTED_TOKENS.add(token.clone());
                byte[] outputToken = emptyOutput ? new byte[0] : new byte[] {7};
                return new GssAcceptor.GssAcceptResult(established, established ? srcPrincipal : null, outputToken);
            }

            @Mock
            public void close() {
                contextsClosed++;
            }
        };
        new MockUp<BaseRequest>() {
            @Mock
            public String getHostString() {
                return "127.0.0.1";
            }
        };
    }

    @AfterEach
    public void tearDown() {
        Config.http_kerberos_proxyusers = savedProxyUsers;
        Config.authentication_chain = savedChain;
        KerberosHttpAuthenticator.resetForTest();
    }

    private static void createUser(String sql) throws Exception {
        CreateUserStmt stmt = (CreateUserStmt) SqlParser.parse(sql, 32).get(0);
        Analyzer.analyze(stmt, new ConnectContext());
        GlobalStateMgr.getCurrentState().getAuthenticationMgr().createUser(stmt);
    }

    /** The integration krb of type kerberos, first in the chain before native or left out of it. */
    private static void kerberosIntegration(boolean inChain) throws Exception {
        GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                .createSecurityIntegration("krb", Map.of("type", "kerberos"), true);
        Config.authentication_chain = new String[] {inChain ? "krb" : "native"};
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

    /** A request whose token is a NegTokenResp, the answer to the token of an earlier request. */
    private static BaseRequest continuationRequest() {
        return negotiateRequest("/", "Negotiate " + Base64.getEncoder().encodeToString(new byte[] {(byte) 0xA1, 1}));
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
    public void testBareNegotiateAsksForTheTicket() {
        for (String header : List.of("Negotiate", "Negotiate ", "Negotiate   ")) {
            BaseRequest probe = negotiateRequest("/", header);
            AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                    () -> KerberosHttpAuthenticator.authenticate(probe));
            Assertions.assertTrue(e.getMessage().contains("no kerberos ticket"), e.getMessage());
            // a client such as the hadoop one starts by asking whether Negotiate is offered at all
            Assertions.assertEquals(List.of("Negotiate", "Basic realm=\"\""),
                    KerberosHttpAuthenticator.challengeFor(probe, true));
        }
    }

    @Test
    public void testRejectsMalformedToken() {
        BaseRequest malformed = negotiateRequest("/", "Negotiate %%%");
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> KerberosHttpAuthenticator.authenticate(malformed));
        Assertions.assertTrue(e.getMessage().contains("invalid negotiate token"), e.getMessage());
        Assertions.assertEquals(List.of("Basic realm=\"\""), KerberosHttpAuthenticator.challengeFor(malformed, true));
    }

    @Test
    public void testDisabledFailsClosed() {
        spnegoEnabled = false;
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> KerberosHttpAuthenticator.authenticate(negotiateRequest("/system", TOKEN)));
        Assertions.assertTrue(e.getMessage().contains("not enabled"), e.getMessage());
        Assertions.assertEquals(List.of("Basic realm=\"\""),
                KerberosHttpAuthenticator.challengeFor(negotiateRequest("/", TOKEN), true));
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
    public void testPinnedPrincipalFindsUserOfAnotherName() throws Exception {
        createUser("create user alice2 identified with kerberos as 'alice@EXAMPLE.COM'");
        srcPrincipal = "alice@EXAMPLE.COM";
        Assertions.assertEquals("alice2", authenticate("/").getUser());
    }

    @Test
    public void testAccountNamedByThePrincipalWinsOverPinnedOne() throws Exception {
        createUser("create user alice identified with kerberos");
        createUser("create user alice2 identified with kerberos as 'alice@EXAMPLE.COM'");
        srcPrincipal = "alice@EXAMPLE.COM";
        Assertions.assertEquals("alice", authenticate("/").getUser());
    }

    @Test
    public void testPinnedPrincipalOfSeveralUsersIsRejected() throws Exception {
        createUser("create user alice2 identified with kerberos as 'alice@EXAMPLE.COM'");
        createUser("create user alice3 identified with kerberos as 'alice@EXAMPLE.COM'");
        srcPrincipal = "alice@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("several StarRocks users"), e.getMessage());
    }

    @Test
    public void testPinnedPrincipalHonorsAccountHost() throws Exception {
        createUser("create user alice2@'10.0.0.1' identified with kerberos as 'alice@EXAMPLE.COM'");
        srcPrincipal = "alice@EXAMPLE.COM";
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
    public void testSecondRoundContinuesTheHandshakeOfTheClient() throws Exception {
        createUser("create user alice identified with kerberos");
        established = false;
        int created = contextsCreated;
        int closed = contextsClosed;
        KerberosHttpAuthenticator.ContinueNegotiate pending = Assertions.assertThrows(
                KerberosHttpAuthenticator.ContinueNegotiate.class, () -> authenticate("/"));
        Assertions.assertArrayEquals(new byte[] {7}, pending.token());
        Assertions.assertEquals(closed, contextsClosed);

        established = true;
        srcPrincipal = "alice@EXAMPLE.COM";
        Assertions.assertEquals("alice", KerberosHttpAuthenticator.authenticate(continuationRequest()).user().getUser());
        Assertions.assertEquals(created + 1, contextsCreated);
        Assertions.assertEquals(closed + 1, contextsClosed);
    }

    @Test
    public void testNewFirstTokenStartsTheHandshakeOver() throws Exception {
        createUser("create user alice identified with kerberos");
        established = false;
        int created = contextsCreated;
        int closed = contextsClosed;
        Assertions.assertThrows(KerberosHttpAuthenticator.ContinueNegotiate.class, () -> authenticate("/"));

        established = true;
        srcPrincipal = "alice@EXAMPLE.COM";
        Assertions.assertEquals("alice", authenticate("/").getUser());
        Assertions.assertEquals(created + 2, contextsCreated);
        Assertions.assertEquals(closed + 2, contextsClosed);
    }

    @Test
    public void testContinuationWithoutAPendingHandshakeFails() {
        tokenFailure = new AuthenticationException("kerberos handshake failed: Defective token");
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> KerberosHttpAuthenticator.authenticate(continuationRequest()));
        Assertions.assertTrue(e.getMessage().contains("Defective token"), e.getMessage());
    }

    @Test
    public void testUnfinishedHandshakeWithoutATokenFails() {
        established = false;
        emptyOutput = true;
        int closed = contextsClosed;
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("no token for the client"), e.getMessage());
        Assertions.assertEquals(closed + 1, contextsClosed);
    }

    @Test
    public void testPinnedPrincipalDoesNotReachAnotherAccountOfItsUser() throws Exception {
        // from 127.0.0.1 the name u resolves to the account pinned to b
        createUser("create user u@'%' identified with kerberos as 'a@EXAMPLE.COM'");
        createUser("create user u@'127.0.0.1' identified with kerberos as 'b@EXAMPLE.COM'");
        srcPrincipal = "a@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("a@EXAMPLE.COM"), e.getMessage());

        // the account the principal is pinned to still takes it
        srcPrincipal = "b@EXAMPLE.COM";
        Assertions.assertEquals("127.0.0.1", authenticate("/").getHost());
    }

    @Test
    public void testReplacedPendingHandshakeIsClosed() throws Exception {
        createUser("create user alice identified with kerberos");
        established = false;
        CountDownLatch gate = new CountDownLatch(1);
        handshakeWaiting = new CountDownLatch(1);
        HANDSHAKE_GATE.set(gate);
        int created = contextsCreated;
        int closed = contextsClosed;

        // the first request of the client waits inside its unfinished handshake...
        AtomicReference<Throwable> firstFailed = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                Assertions.assertThrows(KerberosHttpAuthenticator.ContinueNegotiate.class, () -> authenticate("/"));
            } catch (Throwable t) {
                firstFailed.set(t);
            }
        });
        first.start();
        Assertions.assertTrue(handshakeWaiting.await(10, TimeUnit.SECONDS));

        // ...while a second request of the same client leaves its own handshake waiting
        Assertions.assertThrows(KerberosHttpAuthenticator.ContinueNegotiate.class, () -> authenticate("/"));

        // the first one replaces it: the replaced handshake is closed, not left behind
        gate.countDown();
        first.join(10_000);
        Assertions.assertNull(firstFailed.get());
        Assertions.assertFalse(first.isAlive());
        Assertions.assertEquals(created + 2, contextsCreated);
        Assertions.assertEquals(closed + 1, contextsClosed);
    }

    @Test
    public void testProxyEntryWithoutRealmMatchesUserPart() {
        Config.http_kerberos_proxyusers = "knox";
        Assertions.assertTrue(KerberosHttpAuthenticator.isProxy("knox/gw.example.com@EXAMPLE.COM"));
        Assertions.assertFalse(KerberosHttpAuthenticator.isProxy("knox2/gw.example.com@EXAMPLE.COM"));
        Assertions.assertFalse(KerberosHttpAuthenticator.isProxy("alice@EXAMPLE.COM"));
    }

    @Test
    public void testProxyEntryWithRealmMatchesFullPrincipal() {
        Config.http_kerberos_proxyusers = "knox/gw.example.com@EXAMPLE.COM";
        Assertions.assertTrue(KerberosHttpAuthenticator.isProxy("knox/gw.example.com@EXAMPLE.COM"));
        Assertions.assertFalse(KerberosHttpAuthenticator.isProxy("knox/other.example.com@EXAMPLE.COM"));
    }

    @Test
    public void testDoAsByProxyResolvesTargetUser() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        createUser("create user alice identified with kerberos");
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        Assertions.assertEquals("alice", authenticate("/system?doAs=alice").getUser());
        // a gateway that removes doAs names the user it authenticated the hadoop way
        Assertions.assertEquals("alice", authenticate("/system?user.name=alice").getUser());
    }

    @Test
    public void testDuplicatedDoAsIsRefused() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        createUser("create user alice identified with kerberos");
        createUser("create user root2 identified with kerberos");
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        // the first value is the client's when a proxy appends its own: neither of them is taken
        for (String uri : List.of("/system?doAs=root2&doAs=alice", "/system?doAs=alice&doAs=root2",
                "/system?user.name=root2&user.name=alice")) {
            KerberosHttpAuthenticator.ProxyDeniedException e = Assertions.assertThrows(
                    KerberosHttpAuthenticator.ProxyDeniedException.class, () -> authenticate(uri));
            Assertions.assertTrue(e.getMessage().contains("more than one"), e.getMessage());
        }
    }

    @Test
    public void testDoAsTargetMustBeKerberosUser() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        createUser("create user carol identified by 'pwd'");
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> authenticate("/system?doAs=carol"));
        Assertions.assertTrue(e.getMessage().contains("carol"), e.getMessage());
    }

    @Test
    public void testDoAsByNonProxyIsForbidden() throws Exception {
        createUser("create user alice identified with kerberos");
        createUser("create user bob identified with kerberos");
        srcPrincipal = "alice@EXAMPLE.COM";
        KerberosHttpAuthenticator.ProxyDeniedException e = Assertions.assertThrows(
                KerberosHttpAuthenticator.ProxyDeniedException.class,
                () -> authenticate("/system?doAs=bob"));
        Assertions.assertTrue(e.getMessage().contains("alice@EXAMPLE.COM") && e.getMessage().contains("bob"),
                e.getMessage());
        // the message names the parameter the request carried, not the one it did not
        KerberosHttpAuthenticator.ProxyDeniedException byUserName = Assertions.assertThrows(
                KerberosHttpAuthenticator.ProxyDeniedException.class,
                () -> authenticate("/system?user.name=bob"));
        Assertions.assertTrue(byUserName.getMessage().contains("user.name=bob"), byUserName.getMessage());
    }

    @Test
    public void testBlankDoAsIsIgnored() throws Exception {
        createUser("create user alice identified with kerberos");
        srcPrincipal = "alice@EXAMPLE.COM";
        for (String uri : List.of("/system?doAs=", "/system?doAs=%20", "/system")) {
            Assertions.assertEquals("alice", authenticate(uri).getUser(), uri);
        }
    }

    @Test
    public void testDoAsUser() {
        Assertions.assertEquals("", KerberosHttpAuthenticator.doAsUser(plainRequest("/system")));
        Assertions.assertEquals("", KerberosHttpAuthenticator.doAsUser(plainRequest("/system?doAs=%20")));
        Assertions.assertEquals("al ice", KerberosHttpAuthenticator.doAsUser(plainRequest("/system?doAs=al%20ice")));
        Assertions.assertEquals("", KerberosHttpAuthenticator.doAsUser(plainRequest("/system?user.name=%20")));
        Assertions.assertEquals("alice", KerberosHttpAuthenticator.doAsUser(plainRequest("/system?user.name=alice")));
        Assertions.assertEquals("bob", KerberosHttpAuthenticator.doAsUser(plainRequest("/system?doAs=bob&user.name=alice")));
    }

    @Test
    public void testAuthorizationForwardable() {
        Assertions.assertTrue(KerberosHttpAuthenticator.isAuthorizationForwardable(plainRequest("/")));
        principalShared = false;
        Assertions.assertFalse(KerberosHttpAuthenticator.isAuthorizationForwardable(negotiateRequest("/", TOKEN)));
        principalShared = true;
        Assertions.assertTrue(KerberosHttpAuthenticator.isAuthorizationForwardable(negotiateRequest("/", TOKEN)));
    }

    @Test
    public void testWithDoAs() {
        BaseRequest doAsIce = negotiateRequest("/x?doAs=al%20ice", TOKEN);
        Assertions.assertEquals("/api/v2/profile?query_id=q&doAs=al+ice",
                KerberosHttpAuthenticator.withDoAs("/api/v2/profile?query_id=q", doAsIce));
        Assertions.assertEquals("/api/v2/profile?doAs=al+ice",
                KerberosHttpAuthenticator.withDoAs("/api/v2/profile", doAsIce));
        Assertions.assertEquals("/api/v2/profile?query_id=q",
                KerberosHttpAuthenticator.withDoAs("/api/v2/profile?query_id=q", negotiateRequest("/x", TOKEN)));
    }

    @Test
    public void testChallenge() {
        Assertions.assertEquals(List.of("Negotiate", "Basic realm=\"\""),
                KerberosHttpAuthenticator.challengeFor(plainRequest("/"), true));
        Assertions.assertEquals(List.of("Basic realm=\"\""),
                KerberosHttpAuthenticator.challengeFor(negotiateRequest("/", TOKEN), true));
        Assertions.assertEquals(List.of("Negotiate", "Basic realm=\"\""),
                KerberosHttpAuthenticator.challengeFor(negotiateRequest("/", "Negotiate"), true));
        Assertions.assertEquals(List.of("Basic realm=\"\""),
                KerberosHttpAuthenticator.challengeFor(plainRequest("/"), false));
    }

    @Test
    public void testContinuationChallenge() {
        Assertions.assertEquals(List.of("Negotiate Bw==", "Basic realm=\"\""),
                KerberosHttpAuthenticator.continuationChallenges(new byte[] {7}));
    }

    @Test
    public void testNamelessPrincipalBecomesAUserOfTheIntegration() throws Exception {
        kerberosIntegration(true);
        srcPrincipal = "carol@EXAMPLE.COM";
        KerberosHttpAuthenticator.Result result = KerberosHttpAuthenticator.authenticate(negotiateRequest("/", TOKEN));
        Assertions.assertTrue(result.user().isEphemeral());
        Assertions.assertEquals("carol", result.user().getUser());
        Assertions.assertEquals("krb", result.login().integration().getName());
    }

    @Test
    public void testAccountOfAnotherTypeKeepsItsName() throws Exception {
        createUser("create user carol identified by 'pwd'");
        kerberosIntegration(true);
        srcPrincipal = "carol@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
        Assertions.assertTrue(e.getMessage().contains("carol"), e.getMessage());
    }

    @Test
    public void testGatewayActsForAUserWithoutAnAccount() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        kerberosIntegration(true);
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        Assertions.assertEquals("carol", authenticate("/system?doAs=carol").getUser());
        Assertions.assertEquals("carol", authenticate("/system?user.name=carol").getUser());
    }

    @Test
    public void testGatewayNameOfAnotherTypeOfAccountIsStillRefused() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        createUser("create user carol identified by 'pwd'");
        kerberosIntegration(true);
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> authenticate("/system?doAs=carol"));
        Assertions.assertTrue(e.getMessage().contains(
                "no StarRocks user 'carol' identified with kerberos for principal knox/gw.example.com@EXAMPLE.COM"),
                e.getMessage());
    }

    @Test
    public void testGatewayNameIsRefusedWithoutTheIntegration() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        kerberosIntegration(false);
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> authenticate("/system?doAs=carol"));
        Assertions.assertTrue(e.getMessage().contains(
                "no StarRocks user 'carol' identified with kerberos for principal knox/gw.example.com@EXAMPLE.COM"),
                e.getMessage());
    }

    @Test
    public void testGatewayNameThatIsNoUserNameIsRefused() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        kerberosIntegration(true);
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> authenticate("/system?doAs=carol@EXAMPLE.COM"));
        Assertions.assertTrue(e.getMessage().contains("no StarRocks user 'carol@EXAMPLE.COM' identified with kerberos "
                + "for principal knox/gw.example.com@EXAMPLE.COM"), e.getMessage());
    }

    @Test
    public void testTicketOfAnAccountThatRejectsTheClientHostIsRefused() throws Exception {
        // the account decides for its name from any host; the integration does not take the name over
        createUser("create user carol@'10.%' identified with kerberos");
        kerberosIntegration(true);
        srcPrincipal = "carol@EXAMPLE.COM";
        Assertions.assertThrows(AccessDeniedException.class, () -> authenticate("/"));
    }

    @Test
    public void testGatewayNameOfAnAccountThatRejectsTheGatewayHostIsRefused() throws Exception {
        Config.http_kerberos_proxyusers = "knox";
        createUser("create user carol@'10.%' identified with kerberos");
        kerberosIntegration(true);
        srcPrincipal = "knox/gw.example.com@EXAMPLE.COM";
        AccessDeniedException e = Assertions.assertThrows(AccessDeniedException.class,
                () -> authenticate("/system?doAs=carol"));
        Assertions.assertTrue(e.getMessage().contains("no StarRocks user 'carol' identified with kerberos"), e.getMessage());
    }

    @Test
    public void testGatewayItselfWithoutAnAccountIsAUserOfTheIntegration() throws Exception {
        kerberosIntegration(true);
        srcPrincipal = "knox/localhost@EXAMPLE.COM";
        Assertions.assertEquals("knox/localhost", authenticate("/").getUser());
    }
}
