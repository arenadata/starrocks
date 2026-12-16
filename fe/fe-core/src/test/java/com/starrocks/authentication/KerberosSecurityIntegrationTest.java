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
import com.starrocks.common.ErrorCode;
import com.starrocks.common.jmockit.Deencapsulation;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.mysql.MysqlAuthPacket;
import com.starrocks.mysql.MysqlCapability;
import com.starrocks.mysql.MysqlChannel;
import com.starrocks.mysql.MysqlProto;
import com.starrocks.mysql.MysqlSerializer;
import com.starrocks.mysql.NegotiateState;
import com.starrocks.mysql.privilege.AuthPlugin;
import com.starrocks.persist.EditLog;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.ConnectScheduler;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.sql.analyzer.Analyzer;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.sql.parser.SqlParser;
import com.sun.security.auth.module.Krb5LoginModule;
import mockit.Mock;
import mockit.MockUp;
import org.apache.hadoop.minikdc.MiniKdc;
import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.GSSName;
import org.ietf.jgss.Oid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.PrivilegedExceptionAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.security.auth.Subject;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosSecurityIntegrationTest {
    private static final String REALM = "EXAMPLE.COM";
    private static final String SERVICE_PRINCIPAL = "starrocks/localhost@EXAMPLE.COM";

    private static MiniKdc kdc;
    private static File keytabFile;
    private static String savedPrincipal;
    private static String savedKeytab;
    /** group_file_url of a file group provider -> the content of its file */
    private static final Map<String, String> GROUP_FILES = new HashMap<>();

    private final List<byte[]> serverSent = new ArrayList<>();

    /** The scheduler ExecuteEnv answers in the current test; a fresh one, as a running FE holds one */
    private ConnectScheduler scheduler;

    private String[] savedChain;
    private String[] savedGroupProvider;

    @BeforeAll
    public static void startKdcAndLogin() throws Exception {
        File workDir = Files.createTempDirectory(Paths.get("target"), "minikdc").toFile();
        System.setProperty("java.security.krb5.conf", new File(workDir, "krb5.conf").getAbsolutePath());
        Properties conf = MiniKdc.createConf();
        conf.setProperty(MiniKdc.ORG_NAME, "EXAMPLE");
        conf.setProperty(MiniKdc.ORG_DOMAIN, "COM");
        kdc = new MiniKdc(conf, workDir);
        kdc.start();

        keytabFile = new File(workDir, "kerberos.keytab");
        kdc.createPrincipal(keytabFile, "starrocks/localhost", "alice", "bob", "alice/admin");

        savedPrincipal = Config.kerberos_principal;
        savedKeytab = Config.kerberos_keytab;
        Config.kerberos_principal = SERVICE_PRINCIPAL;
        Config.kerberos_keytab = keytabFile.getAbsolutePath();
        KerberosLoginManager.loginIfConfigured();
    }

    @AfterAll
    public static void stopKdcAndRestore() throws Exception {
        Config.kerberos_principal = savedPrincipal;
        Config.kerberos_keytab = savedKeytab;
        KerberosLoginManager.resetForTest();
        if (kdc != null) {
            kdc.stop();
        }
    }

    @BeforeEach
    public void setUp() {
        savedChain = Config.authentication_chain;
        savedGroupProvider = Config.group_provider;
        Config.authentication_chain = new String[] {"krb", "native"};
        GROUP_FILES.clear();

        new MockUp<FileGroupProvider>() {
            @Mock
            public InputStream getPath(String groupFileUrl) throws IOException {
                return new ByteArrayInputStream(GROUP_FILES.get(groupFileUrl).getBytes(StandardCharsets.UTF_8));
            }
        };
    }

    @AfterEach
    public void tearDown() {
        Config.authentication_chain = savedChain;
        Config.group_provider = savedGroupProvider;
    }

    @Test
    public void testTicketOfANamelessPrincipalLogsInAsAUserOfTheIntegration() throws Exception {
        fileGroupProvider("engroups", "eng: alice");
        fileGroupProvider("corp", "corp: alice");
        Config.group_provider = new String[] {"corp"};
        ConnectContext ctx = new ConnectContext();
        MysqlProto.NegotiateResult result = drive(null, "alice", new GssClient("alice", false).firstToken(), ctx,
                integrationProperties("group_provider", "engroups"));
        Assertions.assertEquals(NegotiateState.OK, result.state(), ctx.getState().getErrorMessage());
        Assertions.assertTrue(ctx.getCurrentUserIdentity().isEphemeral());
        Assertions.assertEquals("alice", ctx.getCurrentUserIdentity().getUser());
        Assertions.assertEquals("krb", ctx.getSecurityIntegration());
        Assertions.assertEquals(Set.of("eng"), ctx.getGroups());
    }

    @Test
    public void testTypedNameMustBeTheNameOfThePrincipal() throws Exception {
        // bob's ticket typed as alice
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(null, "alice",
                new GssClient("bob", false).firstToken(), new ConnectContext(), integrationProperties()).state());
        // the principal with its realm is not a user name
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(null, "alice@EXAMPLE.COM",
                new GssClient("alice", false).firstToken(), new ConnectContext(), integrationProperties()).state());
    }

    @Test
    public void testPermittedGroupsOfTheIntegrationAreChecked() throws Exception {
        fileGroupProvider("engroups", "eng: alice");
        ConnectContext denied = new ConnectContext();
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(null, "alice",
                new GssClient("alice", false).firstToken(), denied,
                integrationProperties("group_provider", "engroups", "permitted_groups", "managers")).state());
        Assertions.assertEquals(ErrorCode.ERR_GROUP_ACCESS_DENY, denied.getState().getErrorCode());

        ConnectContext admitted = new ConnectContext();
        Assertions.assertEquals(NegotiateState.OK, drive(null, "alice",
                new GssClient("alice", false).firstToken(), admitted,
                integrationProperties("group_provider", "engroups", "permitted_groups", "eng, managers")).state());
        // an empty list permits everybody
        Assertions.assertEquals(NegotiateState.OK, drive(null, "alice",
                new GssClient("alice", false).firstToken(), new ConnectContext(),
                integrationProperties("group_provider", "engroups", "permitted_groups", "")).state());
    }

    @Test
    public void testTheIntegrationMustStandInTheChain() throws Exception {
        Config.authentication_chain = new String[] {"native"};
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(null, "alice",
                new GssClient("alice", false).firstToken(), new ConnectContext(), integrationProperties()).state());
    }

    @Test
    public void testAccountPinnedToThePrincipalIsEnteredByTheNameOfThePrincipal() throws Exception {
        fileGroupProvider("engroups", "eng: alice");
        fileGroupProvider("acct", "acctgroup: sr_alice");
        Config.group_provider = new String[] {};
        freshScheduler();
        ConnectContext ctx = registeredConnection(1, "alice");
        MysqlProto.NegotiateResult result = drive("create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM' "
                + "properties (\"group_provider\" = \"acct\")", "alice", new GssClient("alice", false).firstToken(), ctx,
                integrationProperties("group_provider", "engroups", "permitted_groups", "managers"));
        Assertions.assertEquals(NegotiateState.OK, result.state(), ctx.getState().getErrorMessage());
        Assertions.assertEquals(new UserIdentity("sr_alice", "%"), ctx.getCurrentUserIdentity());
        Assertions.assertEquals("native", ctx.getSecurityIntegration());
        Assertions.assertEquals(Set.of("acctgroup"), ctx.getGroups());
        scheduler.unregisterConnection(ctx);

        // the principal pinned to several accounts names none of them
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(
                "create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM'; "
                        + "create user sr_alice2 identified with kerberos as 'alice@EXAMPLE.COM'",
                "alice", new GssClient("alice", false).firstToken(), new ConnectContext(),
                integrationProperties()).state());

        // without the integration in the chain the name of the principal is refused, as before
        Config.authentication_chain = new String[] {"native"};
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(
                "create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM'",
                "alice", new GssClient("alice", false).firstToken(), new ConnectContext(), null).state());
    }

    @Test
    public void testAccountEnteredByTheNameOfThePrincipalIsCountedForTheAccount() throws Exception {
        freshScheduler();
        String account = "create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM' "
                + "properties (\"max_user_connections\" = \"1\")";

        // the connection is registered under the typed name before the authentication, as AcceptListener does
        ConnectContext first = registeredConnection(1, "alice");
        MysqlProto.NegotiateResult result = drive(account, "alice", new GssClient("alice", false).firstToken(), first,
                integrationProperties());
        Assertions.assertEquals(NegotiateState.OK, result.state(), first.getState().getErrorMessage());
        Assertions.assertEquals(1, connectionsOf("sr_alice"));
        Assertions.assertEquals(0, connectionsOf("alice"));

        // the limit of the account holds for a login that enters it by the name of its principal
        ConnectContext second = registeredConnection(2, "alice");
        result = drive(account, "alice", new GssClient("alice", false).firstToken(), second, integrationProperties());
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, result.state());
        Assertions.assertEquals(ErrorCode.ERR_TOO_MANY_USER_CONNECTIONS, second.getState().getErrorCode());
        Assertions.assertEquals(1, connectionsOf("sr_alice"));
        // the refused connection is counted under the typed name until it closes
        Assertions.assertEquals(1, connectionsOf("alice"));

        scheduler.unregisterConnection(second);
        Assertions.assertEquals(0, connectionsOf("alice"));
        Assertions.assertEquals(1, connectionsOf("sr_alice"));
        scheduler.unregisterConnection(first);
        Assertions.assertEquals(0, connectionsOf("sr_alice"));
    }

    @Test
    public void testAccountOfAnotherTypeKeepsItsName() throws Exception {
        Assertions.assertEquals(NegotiateState.AUTHENTICATION_FAILED, drive(
                "create user alice identified by 'pwd'", "alice",
                new GssClient("alice", false).firstToken(), new ConnectContext(), integrationProperties()).state());
    }

    @Test
    public void testPrincipalWithAnInstanceKeepsItInTheName() throws Exception {
        ConnectContext ctx = new ConnectContext();
        MysqlProto.NegotiateResult result = drive(null, "alice/admin",
                new GssClient("alice/admin", false).firstToken(), ctx, integrationProperties());
        Assertions.assertEquals(NegotiateState.OK, result.state(), ctx.getState().getErrorMessage());
        Assertions.assertEquals("alice/admin", ctx.getCurrentUserIdentity().getUser());
    }

    @Test
    public void testClientAnnouncingThePluginGetsTheSpnAndLogsIn() throws Exception {
        Config.authentication_chain = new String[] {"ldap", "krb", "native"};
        List<byte[]> sent = new ArrayList<>();
        AtomicReference<byte[]> token = new AtomicReference<>();
        new MockUp<MysqlChannel>() {
            @Mock
            public void sendAndFlush(ByteBuffer packet) {
                byte[] copy = new byte[packet.remaining()];
                packet.get(copy);
                sent.add(copy);
            }

            @Mock
            public ByteBuffer fetchOnePacket() throws Exception {
                // the first token is answered once
                if (token.get() != null) {
                    return null;
                }
                // AuthMoreData: 0x01, then the SPN up to its NUL
                byte[] packet = sent.get(0);
                int spnEnd = 1;
                while (packet[spnEnd] != 0) {
                    spnEnd++;
                }
                byte[] firstToken = new GssClient("alice", false,
                        new String(packet, 1, spnEnd - 1, StandardCharsets.UTF_8)).firstToken();
                token.set(firstToken);
                return ByteBuffer.wrap(firstToken);
            }
        };
        // a spied EditLog and a fresh AuthenticationMgr, as in drive
        freshAuthenticationManager();
        createIntegration("ldap", "authentication_ldap_simple");
        createIntegration("krb", "kerberos");

        MysqlAuthPacket authPacket = buildGssPacket("alice", new byte[0]);
        ConnectContext ctx = new ConnectContext();
        MysqlProto.switchAuthPlugin(authPacket, ctx);

        Assertions.assertEquals((byte) 0x01, sent.get(0)[0]);
        Assertions.assertEquals("auth_gssapi_client", authPacket.getPluginName());
        Assertions.assertArrayEquals(token.get(), authPacket.getAuthResponse());

        // as MysqlProto.negotiate does: an integration is tried only for the plugin the context announces
        ctx.setAuthPlugin(authPacket.getPluginName());
        AuthenticationHandler.authenticate(ctx, "alice", null, authPacket.getAuthResponse());
        Assertions.assertTrue(ctx.getCurrentUserIdentity().isEphemeral());
        Assertions.assertEquals("alice", ctx.getCurrentUserIdentity().getUser());
    }

    /** The properties of a security integration of type kerberos plus the given key-value pairs. */
    private static Map<String, String> integrationProperties(String... keysAndValues) {
        Map<String, String> properties = new HashMap<>();
        properties.put(SecurityIntegration.SECURITY_INTEGRATION_PROPERTY_TYPE_KEY, "kerberos");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            properties.put(keysAndValues[i], keysAndValues[i + 1]);
        }
        return properties;
    }

    /** Registers the file of a file group provider; drive creates the provider and reads it through the mock. */
    private static void fileGroupProvider(String name, String content) {
        GROUP_FILES.put(name, content);
    }

    private static void freshAuthenticationManager() {
        EditLog editLog = spy(new EditLog(null));
        doNothing().when(editLog).logEdit(anyShort(), any());
        GlobalStateMgr.getCurrentState().setEditLog(editLog);
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);
    }

    /** A fresh connection scheduler for the current test, the one ExecuteEnv hands out in a running FE. */
    private void freshScheduler() {
        scheduler = new ConnectScheduler(1000);
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return scheduler;
            }
        };
    }

    /** A connection registered under a user name, as AcceptListener registers it before the authentication. */
    private ConnectContext registeredConnection(int connectionId, String user) {
        ConnectContext ctx = new ConnectContext();
        ctx.setGlobalStateMgr(GlobalStateMgr.getCurrentState());
        ctx.setConnectionId(connectionId);
        ctx.setQualifiedUser(user);
        Assertions.assertTrue(scheduler.registerConnection(ctx).first);
        return ctx;
    }

    /** Connections the scheduler counts for the user name. */
    private int connectionsOf(String user) {
        Map<String, AtomicInteger> counts = Deencapsulation.getField(scheduler, "connCountByUser");
        AtomicInteger count = counts.get(user);
        return count == null ? 0 : count.get();
    }

    private static void createIntegration(String name, String type) throws DdlException {
        GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                .createSecurityIntegration(name, Map.of("type", type), true);
    }

    /**
     * Runs every statement of setupSql, creates the integration krb unless properties is null, and
     * calls MysqlProto.authenticate with a packet that announces auth_gssapi_client.
     */
    private MysqlProto.NegotiateResult drive(String setupSql, String typedUser, byte[] token, ConnectContext ctx,
            Map<String, String> properties) throws Exception {
        serverSent.clear();
        new MockUp<MysqlChannel>() {
            @Mock
            public void sendAndFlush(ByteBuffer packet) throws IOException {
                byte[] copy = new byte[packet.remaining()];
                packet.get(copy);
                serverSent.add(copy);
            }

            @Mock
            public ByteBuffer fetchOnePacket() throws IOException {
                return null;
            }
        };

        freshAuthenticationManager();
        AuthenticationMgr authenticationMgr = GlobalStateMgr.getCurrentState().getAuthenticationMgr();
        for (String groupFileUrl : GROUP_FILES.keySet()) {
            authenticationMgr.replayCreateGroupProvider(groupFileUrl,
                    Map.of("type", "file", "group_file_url", groupFileUrl));
        }
        if (setupSql != null) {
            for (StatementBase statement : SqlParser.parse(setupSql, 32)) {
                CreateUserStmt createUserStmt = (CreateUserStmt) statement;
                Analyzer.analyze(createUserStmt, new ConnectContext());
                authenticationMgr.createUser(createUserStmt);
            }
        }
        if (properties != null) {
            authenticationMgr.createSecurityIntegration("krb", properties, true);
        }

        MysqlAuthPacket packet = buildGssPacket(typedUser, token);
        // as MysqlProto.negotiate does: an integration is tried only for the plugin the context announces
        ctx.setAuthPlugin(packet.getPluginName());
        return MysqlProto.authenticate(ctx, packet);
    }

    /** Same shape as MysqlAuthPacketTest.buildPacket but with a length-encoded auth response. */
    private static MysqlAuthPacket buildGssPacket(String user, byte[] token) {
        MysqlSerializer serializer = MysqlSerializer.newInstance();
        serializer.writeInt4(MysqlCapability.DEFAULT_CAPABILITY.getFlags());
        serializer.writeInt4(1024000);
        serializer.writeInt1(33);
        serializer.writeBytes(new byte[23]);
        serializer.writeNulTerminateString(user);
        serializer.writeVInt(token.length);
        serializer.writeBytes(token);
        serializer.writeNulTerminateString("");
        serializer.writeNulTerminateString(AuthPlugin.Client.AUTH_GSSAPI_CLIENT.toString());

        MysqlAuthPacket packet = new MysqlAuthPacket();
        Assertions.assertTrue(packet.readFrom(serializer.toByteBuffer()));
        return packet;
    }

    /** Real JGSS initiator logged in from the same keytab as the acceptor's clients. */
    private static final class GssClient {
        private final Subject subject;
        private final GSSContext context;

        GssClient(String principal, boolean mutual) throws Exception {
            this(principal, mutual, SERVICE_PRINCIPAL);
        }

        GssClient(String principal, boolean mutual, String servicePrincipal) throws Exception {
            Krb5LoginModule krb5 = new Krb5LoginModule();
            subject = new Subject();
            Map<String, Object> options = new HashMap<>();
            options.put("principal", principal + "@" + REALM);
            options.put("useKeyTab", "true");
            options.put("keyTab", keytabFile.getAbsolutePath());
            options.put("storeKey", "true");
            options.put("doNotPrompt", "true");
            options.put("refreshKrb5Config", "true");
            options.put("isInitiator", "true");
            krb5.initialize(subject, null, null, options);
            Assertions.assertTrue(krb5.login() && krb5.commit(), "client login failed for " + principal);

            context = Subject.doAs(subject, (PrivilegedExceptionAction<GSSContext>) () -> {
                GSSContext gss = GSSManager.getInstance().createContext(
                        GSSManager.getInstance().createName(servicePrincipal, GSSName.NT_USER_NAME),
                        new Oid("1.2.840.113554.1.2.2"), null, GSSContext.DEFAULT_LIFETIME);
                gss.requestMutualAuth(mutual);
                return gss;
            });
        }

        byte[] firstToken() throws Exception {
            return Subject.doAs(subject,
                    (PrivilegedExceptionAction<byte[]>) () -> context.initSecContext(new byte[0], 0, 0));
        }
    }
}
