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

import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.persist.EditLog;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.analyzer.Analyzer;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.sql.parser.SqlParser;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosLoginTest {
    private static final String HOST = "127.0.0.1";

    private String[] savedChain;

    @BeforeEach
    public void setUp() throws Exception {
        savedChain = Config.authentication_chain;
        Config.authentication_chain = new String[] {"native"};

        EditLog editLog = spy(new EditLog(null));
        doNothing().when(editLog).logEdit(anyShort(), any());
        GlobalStateMgr.getCurrentState().setEditLog(editLog);
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);

        // the file group provider of testGroupProvidersOfTheLogin reads its groups from here
        new MockUp<FileGroupProvider>() {
            @Mock
            public InputStream getPath(String groupFileUrl) {
                return new ByteArrayInputStream("acct: alice".getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    @AfterEach
    public void tearDown() {
        Config.authentication_chain = savedChain;
    }

    private static AuthenticationMgr authenticationMgr() {
        return GlobalStateMgr.getCurrentState().getAuthenticationMgr();
    }

    private static void createUser(String sql) throws Exception {
        CreateUserStmt stmt = (CreateUserStmt) SqlParser.parse(sql, 32).get(0);
        Analyzer.analyze(stmt, new ConnectContext());
        authenticationMgr().createUser(stmt);
    }

    /** The integration {@code krb} of type kerberos, first in the chain before {@code native} or left out of it. */
    private static void kerberosIntegration(boolean inChain, String... keysAndValues) throws DdlException {
        Map<String, String> properties = new HashMap<>();
        properties.put(SecurityIntegration.SECURITY_INTEGRATION_PROPERTY_TYPE_KEY, "kerberos");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            properties.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        authenticationMgr().createSecurityIntegration("krb", properties, true);
        if (inChain) {
            Config.authentication_chain = new String[] {"krb", "native"};
        }
    }

    @Test
    public void testNameOfThePrincipal() {
        Assertions.assertEquals("alice", KerberosLogin.userNameOf("alice@EXAMPLE.COM"));
        Assertions.assertEquals("alice/admin", KerberosLogin.userNameOf("alice/admin@EXAMPLE.COM"));
        Assertions.assertEquals("alice", KerberosLogin.userNameOf("alice"));
    }

    @Test
    public void testAccountBoundByItsNameWins() throws Exception {
        createUser("create user alice identified with kerberos");
        kerberosIntegration(true);
        KerberosLogin login = KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST);
        Assertions.assertEquals(new UserIdentity("alice", "%"), login.user());
        Assertions.assertFalse(login.user().isEphemeral());
        Assertions.assertNull(login.integration());
    }

    @Test
    public void testAccountPinnedToThePrincipalIsFound() throws Exception {
        createUser("create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM'");
        kerberosIntegration(true);
        Assertions.assertEquals("sr_alice",
                KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST).user().getUser());
    }

    @Test
    public void testPrincipalPinnedToSeveralUsersIsRejected() throws Exception {
        createUser("create user u1 identified with kerberos as 'alice@EXAMPLE.COM'");
        createUser("create user u2 identified with kerberos as 'alice@EXAMPLE.COM'");
        AuthenticationException e = Assertions.assertThrows(AuthenticationException.class,
                () -> KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
        // the set of the pinned users has no order of its own
        Assertions.assertTrue(e.getMessage().startsWith("principal alice@EXAMPLE.COM is pinned to several StarRocks users"),
                e.getMessage());
        Assertions.assertTrue(e.getMessage().contains("u1") && e.getMessage().contains("u2"), e.getMessage());
    }

    @Test
    public void testAccountOfAnotherTypeKeepsItsName() throws Exception {
        createUser("create user alice identified by 'pwd'");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
    }

    @Test
    public void testKerberosAccountOfAnotherPrincipalKeepsItsName() throws Exception {
        createUser("create user alice identified with kerberos as 'bob@EXAMPLE.COM'");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
    }

    @Test
    public void testWildcardAccountIsNotBoundToAnotherPrincipal() throws Exception {
        // `_` matches any one character when the account of a name is looked up
        createUser("create user svc_proxy@'%' identified with kerberos");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("svcXproxy@EXAMPLE.COM", HOST));
    }

    @Test
    public void testAccountOfAnotherHostKeepsItsName() throws Exception {
        createUser("create user alice@'10.%' identified with kerberos");
        kerberosIntegration(true);
        // the account decides for its name, from whichever host the request comes
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
        Assertions.assertNull(KerberosLogin.ofUserName("alice", HOST));
    }

    @Test
    public void testAccountOfAnotherHostAndTypeKeepsItsName() throws Exception {
        createUser("create user alice@'10.%' identified by 'pwd'");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
        Assertions.assertNull(KerberosLogin.ofUserName("alice", HOST));
    }

    @Test
    public void testPrincipalPinnedToAnAccountOfAnotherHostIsRefused() throws Exception {
        createUser("create user sr_alice@'10.%' identified with kerberos as 'alice@EXAMPLE.COM'");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
    }

    @Test
    public void testNamelessPrincipalBecomesAUserOfTheIntegration() throws Exception {
        kerberosIntegration(true);
        KerberosLogin login = KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST);
        Assertions.assertEquals(UserIdentity.createEphemeralUserIdent("alice", HOST), login.user());
        Assertions.assertEquals("krb", login.integration().getName());
    }

    @Test
    public void testWithoutAPlaceInTheChainTheIntegrationAdmitsNobody() throws Exception {
        kerberosIntegration(false);
        Assertions.assertNull(KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST));
    }

    @Test
    public void testIntegrationOfTypeInAnyCaseIsFoundLaterInTheChain() throws Exception {
        authenticationMgr().createSecurityIntegration("ldap",
                Map.of("type", "authentication_ldap_simple"), true);
        authenticationMgr().createSecurityIntegration("krb", Map.of("type", "KERBEROS"), true);
        Config.authentication_chain = new String[] {"ghost", "ldap", "krb", "native"};
        Assertions.assertEquals("ldap", authenticationMgr().getIntegrationInChain(
                integration -> "authentication_ldap_simple".equalsIgnoreCase(integration.getType())).getName());
        Assertions.assertEquals("krb", authenticationMgr().getKerberosIntegrationInChain().getName());
    }

    @Test
    public void testNameThatIsNoUserNameHasNoUser() throws Exception {
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("host/a/b@EXAMPLE.COM", HOST));
        Assertions.assertNull(KerberosLogin.ofUserName("carol@EXAMPLE.COM", HOST));
    }

    @Test
    public void testLongNameOfThePrincipalHasNoUser() throws Exception {
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofPrincipal("a".repeat(65) + "@EXAMPLE.COM", HOST));
    }

    @Test
    public void testGroupProvidersOfTheLogin() throws Exception {
        // FileGroupProvider mocked by groupFileUrl: "unused" gives "acct: alice"
        authenticationMgr().replayCreateGroupProvider("acct",
                Map.of("type", "file", "group_file_url", "unused"));
        createUser("create user alice identified with kerberos properties (\"group_provider\" = \"acct\")");
        createUser("create user bob identified with kerberos");
        kerberosIntegration(true, "group_provider", "eng, corp", "permitted_groups", "analysts");
        KerberosLogin account = KerberosLogin.ofPrincipal("alice@EXAMPLE.COM", HOST);
        KerberosLogin plain = KerberosLogin.ofPrincipal("bob@EXAMPLE.COM", HOST);
        KerberosLogin nameless = KerberosLogin.ofPrincipal("carol@EXAMPLE.COM", HOST);
        Assertions.assertEquals(List.of("acct"), account.groupProviderNames());
        Assertions.assertTrue(account.permittedGroups().isEmpty());
        Assertions.assertTrue(plain.groupProviderNames().isEmpty());
        Assertions.assertEquals(List.of("eng", "corp"), nameless.groupProviderNames());
        Assertions.assertEquals(List.of("analysts"), nameless.permittedGroups());
    }

    @Test
    public void testGatewayNameOfAKerberosAccountIsTheAccount() throws Exception {
        createUser("create user alice identified with kerberos");
        KerberosLogin login = KerberosLogin.ofUserName("alice", HOST);
        Assertions.assertEquals(new UserIdentity("alice", "%"), login.user());
        Assertions.assertNull(login.integration());
    }

    @Test
    public void testGatewayNameOfAnotherTypeOfAccountIsRefused() throws Exception {
        createUser("create user carol identified by 'pwd'");
        kerberosIntegration(true);
        Assertions.assertNull(KerberosLogin.ofUserName("carol", HOST));
    }

    @Test
    public void testGatewayNameWithoutAnAccountIsAUserOfTheIntegration() throws Exception {
        kerberosIntegration(true);
        KerberosLogin login = KerberosLogin.ofUserName("carol", HOST);
        Assertions.assertEquals(UserIdentity.createEphemeralUserIdent("carol", HOST), login.user());
    }

    @Test
    public void testGatewayNameIsRefusedWithoutTheIntegration() {
        Assertions.assertNull(KerberosLogin.ofUserName("carol", HOST));
    }
}
