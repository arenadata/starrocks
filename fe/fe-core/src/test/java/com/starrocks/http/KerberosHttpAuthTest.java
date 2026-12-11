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

package com.starrocks.http;

import com.starrocks.authentication.FileGroupProvider;
import com.starrocks.authentication.KerberosTestClient;
import com.starrocks.common.Config;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.http.rest.RestBaseAction;
import com.starrocks.metric.MetricRepo;
import com.starrocks.persist.EditLog;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.DDLStmtExecutor;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.sql.ast.StatementBase;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.utframe.UtFrameUtils;
import mockit.Expectations;
import mockit.Mock;
import mockit.MockUp;
import okhttp3.Call;
import okhttp3.Connection;
import okhttp3.EventListener;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.hadoop.minikdc.MiniKdc;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.awaitility.Awaitility;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosHttpAuthTest extends StarRocksHttpTestCase {
    private static final String REALM = "EXAMPLE.COM";
    private static final String HTTP_SPN = "HTTP/localhost@EXAMPLE.COM";
    private static final String SQL_API = "/api/v1/catalogs/default_catalog/sql";
    private static final String STREAM_LOAD_API = "/api/" + DB_NAME + "/" + TABLE_NAME + "/_stream_load";

    // one header field per scheme: clients read the scheme as the first word of a field
    private static final List<String> NEGOTIATE_CHALLENGE = List.of("Negotiate", "Basic realm=\"\"");
    private static final List<String> BASIC_CHALLENGE = List.of("Basic realm=\"\"");

    private static MiniKdc kdc;
    private static File keytabFile;
    private static String savedPrincipal;
    private static String savedKeytab;
    private static String savedHttpPrincipal;
    private static String savedHttpKeytab;
    private static String savedProxyUsers;

    @BeforeAll
    public static void startKdcAndLogin() throws Exception {
        File workDir = Files.createTempDirectory(Paths.get("target"), "minikdc").toFile();
        System.setProperty("java.security.krb5.conf", new File(workDir, "krb5.conf").getAbsolutePath());
        Properties conf = MiniKdc.createConf();
        conf.setProperty(MiniKdc.ORG_NAME, "EXAMPLE");
        conf.setProperty(MiniKdc.ORG_DOMAIN, "COM");
        kdc = new MiniKdc(conf, workDir);
        kdc.start();

        keytabFile = new File(workDir, "http.keytab");
        kdc.createPrincipal(keytabFile, "HTTP/localhost", "alice", "bob", "carol", "knox/localhost");

        savedPrincipal = Config.kerberos_principal;
        savedKeytab = Config.kerberos_keytab;
        savedHttpPrincipal = Config.http_kerberos_principal;
        savedHttpKeytab = Config.http_kerberos_keytab;
        savedProxyUsers = Config.http_kerberos_proxyusers;
        KerberosLoginManager.resetForTest();
        Config.kerberos_principal = "";
        Config.kerberos_keytab = "";
        Config.http_kerberos_principal = HTTP_SPN;
        Config.http_kerberos_keytab = keytabFile.getAbsolutePath();
        KerberosLoginManager.loginIfConfigured();
    }

    @AfterAll
    public static void stopKdcAndRestore() throws Exception {
        Config.kerberos_principal = savedPrincipal;
        Config.kerberos_keytab = savedKeytab;
        Config.http_kerberos_principal = savedHttpPrincipal;
        Config.http_kerberos_keytab = savedHttpKeytab;
        Config.http_kerberos_proxyusers = savedProxyUsers;
        KerberosLoginManager.resetForTest();
        if (kdc != null) {
            kdc.stop();
        }
    }

    @BeforeEach
    @Override
    public void setUp() throws Exception {
        setUpWithCatalog();
        Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .until(() -> GlobalStateMgr.getCurrentState().getMetadataMgr()
                        .getDb(new ConnectContext(), "default_catalog", DB_NAME) != null);
        // the catalog fixture records getEditLog() as null, while CREATE USER writes to it
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        EditLog editLog = spy(new EditLog(null));
        doNothing().when(editLog).logEdit(anyShort(), any());
        new Expectations(globalStateMgr) {
            {
                globalStateMgr.getEditLog();
                minTimes = 0;
                result = editLog;
                // the metric journal_max_journal_id is read on every scrape, and the fixture has no journal
                globalStateMgr.getMaxJournalId();
                minTimes = 0;
                result = 0L;
            }
        };
        // pages need an admin, and a granted role is only active on login when it is a default role
        executeAsRoot("create user alice identified with kerberos default role cluster_admin");
        executeAsRoot("create user bob identified with kerberos");
        Config.http_kerberos_proxyusers = "knox";
    }

    @Override
    protected void doSetUp() throws Exception {
        MetricRepo.init();
        ExecuteEnv.setup();
    }

    private static void executeAsRoot(String sql) throws Exception {
        ConnectContext ctx = UtFrameUtils.initCtxForNewPrivilege(UserIdentity.ROOT);
        StatementBase stmt = UtFrameUtils.parseStmtWithNewParser(sql, ctx);
        DDLStmtExecutor.execute(stmt, ctx);
    }

    private record HttpResult(int code, String body, Headers headers) {
    }

    private HttpResult get(String pathAndQuery, String authorization, String cookie) throws IOException {
        return send(request(pathAndQuery, authorization, cookie).get().build());
    }

    private HttpResult postSql(String pathAndQuery, String authorization, String cookie) throws IOException {
        return postSql(pathAndQuery, authorization, cookie, "show authentication");
    }

    private HttpResult postSql(String pathAndQuery, String authorization, String cookie, String query)
            throws IOException {
        return send(networkClient, sqlRequest(pathAndQuery, authorization, cookie, query).build());
    }

    private static Request.Builder sqlRequest(String pathAndQuery, String authorization, String cookie, String query) {
        return request(pathAndQuery, authorization, cookie)
                // runs on the FE alone, unlike a query that needs a query queue slot and backends
                .post(RequestBody.create(JSON, "{\"query\":\"" + query + "\"}"));
    }

    private HttpResult putStreamLoad(String authorization) throws IOException {
        return send(request(STREAM_LOAD_API, authorization, null)
                .put(RequestBody.create(JSON, "{}")).build());
    }

    private static Request.Builder request(String pathAndQuery, String authorization, String cookie) {
        Request.Builder builder = new Request.Builder().url("http://localhost:" + HTTP_PORT + pathAndQuery);
        if (authorization != null) {
            builder.addHeader("Authorization", authorization);
        }
        if (cookie != null) {
            builder.addHeader("Cookie", cookie);
        }
        return builder;
    }

    private HttpResult send(Request okRequest) throws IOException {
        return send(networkClient, okRequest);
    }

    private HttpResult send(OkHttpClient client, Request okRequest) throws IOException {
        try (Response response = client.newCall(okRequest).execute()) {
            return new HttpResult(response.code(), Objects.requireNonNull(response.body()).string(), response.headers());
        }
    }

    private static List<String> challenges(HttpResult result) {
        return result.headers().values("WWW-Authenticate");
    }

    private static String sessionCookie(HttpResult login) {
        return login.headers().values("Set-Cookie").get(0).split(";", 2)[0];
    }

    /** The message of a JSON body of the REST API, decoded: its serializer writes a single quote as an escape. */
    private static String restMessage(String body) {
        return new JSONObject(body).getString("msg");
    }

    private KerberosTestClient client(String principal) throws Exception {
        return new KerberosTestClient(principal, REALM, keytabFile, HTTP_SPN, KerberosTestClient.SPNEGO_OID, true);
    }

    private String knoxToken() throws Exception {
        return "Negotiate " + client("knox/localhost").firstTokenBase64();
    }

    /** A fresh ticket of bob for each call: a ticket is accepted once, the acceptor keeps a replay cache. */
    private String bobToken() throws Exception {
        return "Negotiate " + client("bob").firstTokenBase64();
    }

    /** The reply of the server to the ticket of a client that asked for mutual authentication. */
    private static byte[] replyToken(HttpResult result) {
        for (String challenge : challenges(result)) {
            if (challenge.startsWith("Negotiate ")) {
                return Base64.getDecoder().decode(challenge.substring("Negotiate ".length()));
            }
        }
        throw new AssertionError(String.valueOf(challenges(result)));
    }

    private static String base64(byte[] token) {
        return Base64.getEncoder().encodeToString(token);
    }

    /** A DER tag-length-value element. */
    private static byte[] der(int tag, byte[] content) {
        ByteBuffer out = ByteBuffer.allocate(6 + content.length);
        out.put((byte) tag);
        if (content.length < 128) {
            out.put((byte) content.length);
        } else {
            out.put((byte) 0x82);
            out.putShort((short) content.length);
        }
        out.put(content);
        byte[] encoded = new byte[out.position()];
        out.flip();
        out.get(encoded);
        return encoded;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    /** The content of the element with the tag on one level of a DER structure. */
    private static byte[] derContent(byte[] level, int tag) {
        int pos = 0;
        while (pos < level.length) {
            int current = level[pos++] & 0xFF;
            int length = level[pos++] & 0xFF;
            if (length > 127) {
                int bytes = length & 0x7F;
                length = 0;
                for (int i = 0; i < bytes; i++) {
                    length = (length << 8) | (level[pos++] & 0xFF);
                }
            }
            if (current == tag) {
                return Arrays.copyOfRange(level, pos, pos + length);
            }
            pos += length;
        }
        throw new AssertionError("no element with tag " + tag);
    }

    private static final byte[] SPNEGO_OID = {0x06, 0x06, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x02};
    private static final byte[] KRB5_OID = {0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x12,
            0x01, 0x02, 0x02};
    private static final byte[] NTLM_OID = {0x06, 0x0A, 0x2B, 0x06, 0x01, 0x04, 0x01, (byte) 0x82, 0x37, 0x02, 0x02,
            0x0A};

    /**
     * A NegTokenInit of SPNEGO that offers NTLM first, with a token for it, and Kerberos second: the
     * server picks Kerberos, and the handshake takes a second round.
     */
    private static byte[] negotiationOffer() {
        byte[] fields = concat(der(0xA0, der(0x30, concat(NTLM_OID, KRB5_OID))),
                der(0xA2, der(0x04, "ntlm negotiate".getBytes(StandardCharsets.US_ASCII))));
        return der(0x60, concat(SPNEGO_OID, der(0xA0, der(0x30, fields))));
    }

    /** The NegTokenResp of RFC 4178 that carries the token for the mechanism the server chose. */
    private static byte[] negotiationResponse(byte[] token) {
        return der(0xA1, der(0x30, der(0xA2, der(0x04, token))));
    }

    private static byte[] responseToken(byte[] negotiationReply) {
        return derContent(derContent(derContent(derContent(negotiationReply, 0xA1), 0x30), 0xA2), 0x04);
    }

    private static void assertTrueStartsWith(String value, String prefix) {
        Assertions.assertTrue(value != null && value.startsWith(prefix), String.valueOf(value));
    }

    /** The messages the logger of the class writes while the code runs. */
    private static List<String> logMessagesOf(Class<?> loggerClass, Callable<Object> code) throws Exception {
        List<String> messages = new ArrayList<>();
        Logger logger = (Logger) LogManager.getLogger(loggerClass);
        AbstractAppender appender = new AbstractAppender("captured", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(LogEvent event) {
                messages.add(event.getMessage().getFormattedMessage());
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            code.call();
        } finally {
            logger.removeAppender(appender);
        }
        return messages;
    }

    @Test
    public void testAnonymousGetsNegotiateChallenge() throws Exception {
        HttpResult result = get("/", null, null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals(NEGOTIATE_CHALLENGE, challenges(result));
    }

    @Test
    public void testPageLoginBySpnego() throws Exception {
        KerberosTestClient alice = client("alice");
        HttpResult result = get("/", "Negotiate " + alice.firstTokenBase64(), null);
        Assertions.assertEquals(200, result.code(), result.body());
        Assertions.assertTrue(alice.finish(replyToken(result)));
        Assertions.assertTrue(String.join(",", result.headers().values("Set-Cookie")).contains("STARROCKS_SESSION_ID="));
    }

    @Test
    public void testCookieSkipsNegotiate() throws Exception {
        HttpResult login = get("/", "Negotiate " + client("alice").firstTokenBase64(), null);
        Assertions.assertEquals(200, login.code(), login.body());
        String cookie = sessionCookie(login);

        HttpResult withCookie = get("/", null, cookie);
        Assertions.assertEquals(200, withCookie.code());
        Assertions.assertNull(withCookie.headers().get("WWW-Authenticate"));

        String token = client("alice").firstTokenBase64();
        Assertions.assertEquals(200, get("/", "Negotiate " + token, cookie).code());
        Assertions.assertEquals(200, get("/", "Negotiate " + token, null).code());
    }

    @Test
    public void testNonAdminKerberosUserGets401() throws Exception {
        HttpResult result = get("/", "Negotiate " + client("bob").firstTokenBase64(), null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals(BASIC_CHALLENGE, challenges(result));
        // the message carries names, so the page is not HTML
        assertTrueStartsWith(result.headers().get("Content-Type"), "text/plain");
    }

    @Test
    public void testRestLoginBySpnego() throws Exception {
        HttpResult anonymous = postSql(SQL_API, null, null);
        Assertions.assertEquals(401, anonymous.code());
        Assertions.assertEquals(NEGOTIATE_CHALLENGE, challenges(anonymous));
        assertTrueStartsWith(anonymous.headers().get("Content-Type"), "application/json");

        KerberosTestClient alice = client("alice");
        HttpResult result = postSql(SQL_API, "Negotiate " + alice.firstTokenBase64(), null);
        Assertions.assertEquals(200, result.code(), result.body());
        Assertions.assertTrue(result.body().contains("alice"), result.body());
        // the SQL API streams its result past the common response head and still carries the reply
        Assertions.assertTrue(alice.finish(replyToken(result)));
    }

    @Test
    public void testDetailedMetricsCarryTheReplyToken() throws Exception {
        KerberosTestClient alice = client("alice");
        HttpResult result = get("/metrics?with_table_metrics=all", "Negotiate " + alice.firstTokenBase64(), null);
        Assertions.assertEquals(200, result.code(), result.body());
        Assertions.assertTrue(alice.finish(replyToken(result)));
    }

    @Test
    public void testHandshakeNeedingASecondRoundIsContinued() throws Exception {
        HttpResult offer = get("/", "Negotiate " + base64(negotiationOffer()), null);
        Assertions.assertEquals(401, offer.code(), offer.body());
        List<String> continuation = challenges(offer);
        Assertions.assertEquals(2, continuation.size(), String.valueOf(continuation));
        assertTrueStartsWith(continuation.get(0), "Negotiate ");
        Assertions.assertEquals("Basic realm=\"\"", continuation.get(1));
        // accept-incomplete: the server chose a mechanism and waits for the client's token for it
        byte[] negResult = derContent(derContent(derContent(replyToken(offer), 0xA1), 0x30), 0xA0);
        Assertions.assertArrayEquals(new byte[] {0x0A, 0x01, 0x01}, negResult);

        // the client answers with its Kerberos token for the chosen mechanism
        KerberosTestClient alice = new KerberosTestClient("alice", REALM, keytabFile, HTTP_SPN,
                KerberosTestClient.KRB5_OID, true);
        HttpResult answer = get("/", "Negotiate " + base64(negotiationResponse(alice.firstToken())), null);
        Assertions.assertEquals(200, answer.code(), answer.body());
        Assertions.assertTrue(String.join(",", answer.headers().values("Set-Cookie")).contains("STARROCKS_SESSION_ID="));
        // the mutual authentication completes with the reply, wrapped for SPNEGO
        Assertions.assertTrue(alice.finish(responseToken(replyToken(answer))));
    }

    @Test
    public void testPinnedPrincipalLogsIntoItsUser() throws Exception {
        executeAsRoot("drop user alice");
        executeAsRoot("create user sr_alice identified with kerberos as 'alice@EXAMPLE.COM'");

        HttpResult sql = postSql(SQL_API, "Negotiate " + client("alice").firstTokenBase64(), null);
        Assertions.assertEquals(200, sql.code(), sql.body());
        Assertions.assertTrue(sql.body().contains("sr_alice"), sql.body());
    }

    /** A file group provider engroups that puts bob into the group eng. */
    private static void engroupsPutBobInEng() throws Exception {
        new MockUp<FileGroupProvider>() {
            @Mock
            public InputStream getPath(String groupFileUrl) {
                return new ByteArrayInputStream("eng: bob".getBytes(StandardCharsets.UTF_8));
            }
        };
        GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                .replayCreateGroupProvider("engroups", Map.of("type", "file", "group_file_url", "unused"));
    }

    /** The integration krb with the properties, first in the authentication chain; returns the chain to restore. */
    private static String[] kerberosIntegrationInChain(String properties) throws Exception {
        executeAsRoot("create security integration krb properties (\"type\" = \"kerberos\"" + properties + ")");
        String[] savedChain = Config.authentication_chain;
        Config.authentication_chain = new String[] {"krb", "native"};
        return savedChain;
    }

    /** Puts bob into the group eng through a file group provider; returns the provider setting to restore. */
    private static String[] bobIsInGroupEng() throws Exception {
        engroupsPutBobInEng();
        String[] savedGroupProvider = Config.group_provider;
        Config.group_provider = new String[] {"engroups"};
        return savedGroupProvider;
    }

    @Test
    public void testRolesOfTheUsersGroupsApply() throws Exception {
        // bob holds no role of his own: the admin role reaches him through a role bound to his group
        String[] savedGroupProvider = bobIsInGroupEng();
        try {
            executeAsRoot("grant cluster_admin to external group eng");
            // the page needs NODE, as does show broker
            HttpResult page = get("/", "Negotiate " + client("bob").firstTokenBase64(), null);
            Assertions.assertEquals(200, page.code(), page.body());
            HttpResult sql = postSql(SQL_API, "Negotiate " + client("bob").firstTokenBase64(), null, "show broker");
            Assertions.assertEquals(200, sql.code(), sql.body());
            Assertions.assertFalse(sql.body().contains("\"status\":\"FAILED\""), sql.body());
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    @Test
    public void testGroupsOfAPreviousUserDoNotReachTheNextOneOnTheConnection() throws Exception {
        String[] savedGroupProvider = bobIsInGroupEng();
        executeAsRoot("create user carol identified by 'pwd'");
        executeAsRoot("grant cluster_admin to external group eng");
        // the connection is identified by its local port: the requests below must share one
        List<Integer> localPorts = new ArrayList<>();
        OkHttpClient oneConnection = networkClient.newBuilder().eventListener(new EventListener() {
            @Override
            public void connectionAcquired(Call call, Connection connection) {
                localPorts.add(connection.socket().getLocalPort());
            }
        }).build();
        try {
            HttpResult asBob = send(oneConnection,
                    sqlRequest(SQL_API, "Negotiate " + client("bob").firstTokenBase64(), null, "show broker").build());
            Assertions.assertEquals(200, asBob.code(), asBob.body());
            Assertions.assertFalse(asBob.body().contains("\"status\":\"FAILED\""), asBob.body());

            // another user of the same connection: bob's group must not count for her
            String carolAuth = "Basic " + base64("carol:pwd".getBytes(StandardCharsets.UTF_8));
            HttpResult asCarol = send(oneConnection, sqlRequest(SQL_API, carolAuth, null, "show broker").build());

            Assertions.assertEquals(2, localPorts.size(), String.valueOf(localPorts));
            Assertions.assertEquals(localPorts.get(0), localPorts.get(1), "the requests used two connections");
            Assertions.assertTrue(asCarol.body().contains("\"status\":\"FAILED\""), asCarol.body());
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    @Test
    public void testCookieKeepsTheRolesOfTheUsersGroups() throws Exception {
        String[] savedGroupProvider = bobIsInGroupEng();
        try {
            executeAsRoot("grant cluster_admin to external group eng");
            HttpResult page = get("/", "Negotiate " + client("bob").firstTokenBase64(), null);
            Assertions.assertEquals(200, page.code(), page.body());
            String cookie = sessionCookie(page);

            // the session was granted with the group: a page needs NODE, which bob has through it
            HttpResult byCookie = get("/", null, cookie);
            Assertions.assertEquals(200, byCookie.code(), byCookie.body());
            Assertions.assertNull(byCookie.headers().get("WWW-Authenticate"));
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    /** Puts bob into the group eng through a file group provider that only his own property names. */
    private static String[] bobNamesHisGroupProvider() throws Exception {
        new MockUp<FileGroupProvider>() {
            @Mock
            public InputStream getPath(String groupFileUrl) {
                return new ByteArrayInputStream("eng: bob".getBytes(StandardCharsets.UTF_8));
            }
        };
        GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                .replayCreateGroupProvider("engroups", Map.of("type", "file", "group_file_url", "unused"));
        executeAsRoot("alter user bob set properties (\"group_provider\" = \"engroups\")");
        String[] savedGroupProvider = Config.group_provider;
        Config.group_provider = new String[] {};
        return savedGroupProvider;
    }

    @Test
    public void testRolesOfTheUsersOwnGroupProviderApply() throws Exception {
        // the FE default names no provider: the admin role reaches bob through his own
        String[] savedGroupProvider = bobNamesHisGroupProvider();
        try {
            executeAsRoot("grant cluster_admin to external group eng");
            HttpResult page = get("/", "Negotiate " + client("bob").firstTokenBase64(), null);
            Assertions.assertEquals(200, page.code(), page.body());
            HttpResult sql = postSql(SQL_API, "Negotiate " + client("bob").firstTokenBase64(), null, "show broker");
            Assertions.assertEquals(200, sql.code(), sql.body());
            Assertions.assertFalse(sql.body().contains("\"status\":\"FAILED\""), sql.body());

            // the session of the login keeps them
            HttpResult byCookie = get("/", null, sessionCookie(page));
            Assertions.assertEquals(200, byCookie.code(), byCookie.body());

            // a gateway asking for bob changes the account only, so his providers apply as well
            HttpResult asBob = postSql(SQL_API + "?doAs=bob", knoxToken(), null, "show broker");
            Assertions.assertEquals(200, asBob.code(), asBob.body());
            Assertions.assertFalse(asBob.body().contains("\"status\":\"FAILED\""), asBob.body());
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    @Test
    public void testNoRoleOfAGroupWithoutAProviderOfTheUser() throws Exception {
        String[] savedGroupProvider = Config.group_provider;
        try {
            new MockUp<FileGroupProvider>() {
                @Mock
                public InputStream getPath(String groupFileUrl) {
                    return new ByteArrayInputStream("eng: bob".getBytes(StandardCharsets.UTF_8));
                }
            };
            GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                    .replayCreateGroupProvider("engroups", Map.of("type", "file", "group_file_url", "unused"));
            executeAsRoot("grant cluster_admin to external group eng");
            // nobody names the provider: bob stays without the role and cannot open the page
            Config.group_provider = new String[] {};
            HttpResult page = get("/", "Negotiate " + client("bob").firstTokenBase64(), null);
            Assertions.assertEquals(401, page.code(), page.body());
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    @Test
    public void testInvalidTokenGetsBasicChallenge() throws Exception {
        HttpResult result = get("/", "Negotiate " + Base64.getEncoder().encodeToString(new byte[32]), null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals(BASIC_CHALLENGE, challenges(result));
    }

    @Test
    public void testBareNegotiateGetsTheNegotiateChallenge() throws Exception {
        // the first move of a client that asks for the challenge before it gets a ticket, as the hadoop one
        HttpResult probe = get("/", "Negotiate", null);
        Assertions.assertEquals(401, probe.code());
        Assertions.assertEquals(NEGOTIATE_CHALLENGE, challenges(probe));

        HttpResult restProbe = get("/api/show_proc", "Negotiate", null);
        Assertions.assertEquals(401, restProbe.code());
        Assertions.assertEquals(NEGOTIATE_CHALLENGE, challenges(restProbe));

        HttpResult malformed = get("/", "Negotiate %%%", null);
        Assertions.assertEquals(401, malformed.code());
        Assertions.assertEquals(BASIC_CHALLENGE, challenges(malformed));
    }

    @Test
    public void testTicketlessNegotiateIsNotLoggedAsAFailure() throws Exception {
        // a Negotiate client without a ticket asks for the challenge: the first move of its login, no failure
        List<String> probeLog = logMessagesOf(RestBaseAction.class,
                () -> get("/api/show_proc", "Negotiate", null));
        Assertions.assertTrue(probeLog.isEmpty(), probeLog.toString());

        // a token the server cannot take is a failure
        List<String> malformedLog = logMessagesOf(RestBaseAction.class,
                () -> get("/api/show_proc", "Negotiate %%%", null));
        Assertions.assertFalse(malformedLog.isEmpty());
    }

    @Test
    public void testBasicStillWorks() throws Exception {
        HttpResult result = get("/", rootAuth, null);
        Assertions.assertEquals(200, result.code());
        Assertions.assertNull(result.headers().get("WWW-Authenticate"));
    }

    @Test
    public void testDisabledDoesNotAdvertiseNegotiate() throws Exception {
        String token = client("alice").firstTokenBase64();
        KerberosLoginManager.resetForTest();
        try {
            HttpResult anonymous = get("/", null, null);
            Assertions.assertEquals(401, anonymous.code());
            Assertions.assertEquals(BASIC_CHALLENGE, challenges(anonymous));
            Assertions.assertEquals(401, get("/", "Negotiate " + token, null).code());
        } finally {
            KerberosLoginManager.loginIfConfigured();
        }
    }

    @Test
    public void testStreamLoadDoesNotOfferNegotiate() throws Exception {
        // the load is redirected to a backend, which only authenticates with Basic
        HttpResult anonymous = putStreamLoad(null);
        Assertions.assertEquals(401, anonymous.code(), anonymous.body());
        Assertions.assertEquals(BASIC_CHALLENGE, challenges(anonymous));

        HttpResult byTicket = putStreamLoad("Negotiate " + client("alice").firstTokenBase64());
        Assertions.assertEquals(401, byTicket.code(), byTicket.body());
        Assertions.assertEquals(BASIC_CHALLENGE, challenges(byTicket));
        Assertions.assertTrue(byTicket.body().contains("use basic authentication"), byTicket.body());
    }

    @Test
    public void testKnoxDoAsLogsInAsTargetUser() throws Exception {
        HttpResult page = get("/?doAs=alice", knoxToken(), null);
        Assertions.assertEquals(200, page.code(), page.body());
        // a gateway speaks for a user for one request: it gets no session of that user to reuse
        Assertions.assertTrue(page.headers().values("Set-Cookie").isEmpty(), page.headers().toString());

        HttpResult sql = postSql(SQL_API + "?doAs=alice", knoxToken(), null);
        Assertions.assertEquals(200, sql.code(), sql.body());
        Assertions.assertTrue(sql.body().contains("alice"), sql.body());
    }

    @Test
    public void testKnoxAssertedUserNameLogsInAsTargetUser() throws Exception {
        // stock Knox removes doAs as a spoofing attempt and names the user it authenticated as user.name
        HttpResult page = get("/?user.name=alice", knoxToken(), null);
        Assertions.assertEquals(200, page.code(), page.body());
        Assertions.assertTrue(page.headers().values("Set-Cookie").isEmpty(), page.headers().toString());

        HttpResult sql = postSql(SQL_API + "?user.name=alice", knoxToken(), null);
        Assertions.assertEquals(200, sql.code(), sql.body());
        Assertions.assertTrue(sql.body().contains("alice"), sql.body());
    }

    @Test
    public void testDoAsWithoutProxyIs403() throws Exception {
        Config.http_kerberos_proxyusers = "";
        // the name of a gateway-authenticated user counts only for a listed proxy
        Assertions.assertEquals(403, get("/?user.name=alice", knoxToken(), null).code());
        HttpResult page = get("/?doAs=%3Cb%3Ealice%3C%2Fb%3E", knoxToken(), null);
        Assertions.assertEquals(403, page.code(), page.body());
        Assertions.assertTrue(page.body().contains("knox/localhost@EXAMPLE.COM") && page.body().contains("<b>alice</b>"),
                page.body());
        // the message echoes doAs, so a browser must not render it as HTML
        assertTrueStartsWith(page.headers().get("Content-Type"), "text/plain");

        HttpResult sql = postSql(SQL_API + "?doAs=alice", knoxToken(), null);
        Assertions.assertEquals(403, sql.code(), sql.body());
        Assertions.assertTrue(sql.body().contains("knox/localhost@EXAMPLE.COM"), sql.body());
        assertTrueStartsWith(sql.headers().get("Content-Type"), "application/json");
    }

    @Test
    public void testUnknownDoAsUserGets401AsText() throws Exception {
        HttpResult page = get("/?doAs=%3Cb%3Enobody%3C%2Fb%3E", knoxToken(), null);
        Assertions.assertEquals(401, page.code(), page.body());
        assertTrueStartsWith(page.headers().get("Content-Type"), "text/plain");
        Assertions.assertTrue(page.body().contains("<b>nobody</b>"), page.body());

        HttpResult sql = postSql(SQL_API + "?doAs=%3Cb%3Enobody%3C%2Fb%3E", knoxToken(), null);
        Assertions.assertEquals(401, sql.code(), sql.body());
        assertTrueStartsWith(sql.headers().get("Content-Type"), "application/json");
    }

    @Test
    public void testDoAsIgnoredForBasic() throws Exception {
        HttpResult sql = postSql(SQL_API + "?doAs=alice", rootAuth, null);
        Assertions.assertTrue(sql.body().contains("root"), sql.body());

        HttpResult byUserName = postSql(SQL_API + "?user.name=alice", rootAuth, null);
        Assertions.assertTrue(byUserName.body().contains("root"), byUserName.body());
    }

    @Test
    public void testDoAsIsNotServedFromAnotherUsersSession() throws Exception {
        // alice is an admin: her session must not stand in for the user a gateway asks for
        String cookie = sessionCookie(get("/", "Negotiate " + client("alice").firstTokenBase64(), null));

        HttpResult asBob = get("/?doAs=bob", knoxToken(), cookie);
        Assertions.assertEquals(401, asBob.code(), asBob.body());

        HttpResult asAlice = get("/?doAs=alice", knoxToken(), cookie);
        Assertions.assertEquals(200, asAlice.code(), asAlice.body());

        // nor does the session stand in when the ticket is missing altogether
        Assertions.assertEquals(401, get("/?doAs=bob", null, cookie).code());
    }

    @Test
    public void testUserOfTheIntegrationLogsInBySpnego() throws Exception {
        executeAsRoot("drop user bob");
        engroupsPutBobInEng();
        executeAsRoot("grant cluster_admin to external group eng");
        String[] savedChain = kerberosIntegrationInChain(
                ", \"group_provider\" = \"engroups\", \"permitted_groups\" = \"eng, managers\"");
        try {
            String[] savedGroupProvider = Config.group_provider;
            Config.group_provider = new String[] {};
            try {
                // the fixture registers no local frontend, so a select gets no query queue slot
                HttpResult sql = postSql(SQL_API, bobToken(), null, "show user");
                Assertions.assertEquals(200, sql.code(), sql.body());
                Assertions.assertTrue(sql.body().contains("bob"), sql.body());

                // the session was granted with the group: a page needs NODE, which bob has through it
                HttpResult page = get("/", bobToken(), null);
                Assertions.assertEquals(200, page.code(), page.body());
                HttpResult byCookie = get("/", null, sessionCookie(page));
                Assertions.assertEquals(200, byCookie.code(), byCookie.body());
            } finally {
                Config.group_provider = savedGroupProvider;
            }
        } finally {
            Config.authentication_chain = savedChain;
        }
    }

    @Test
    public void testUserOutsideThePermittedGroupsIsRefusedWith403() throws Exception {
        executeAsRoot("drop user bob");
        engroupsPutBobInEng();
        String[] savedChain = kerberosIntegrationInChain(
                ", \"group_provider\" = \"engroups\", \"permitted_groups\" = \"managers\"");
        try {
            HttpResult sql = postSql(SQL_API, bobToken(), null);
            Assertions.assertEquals(403, sql.code(), sql.body());
            Assertions.assertTrue(restMessage(sql.body()).contains(
                    "user 'bob' is not in a group permitted by security integration 'krb' (groups: eng)"), sql.body());

            HttpResult page = get("/", bobToken(), null);
            Assertions.assertEquals(403, page.code(), page.body());
            Assertions.assertTrue(page.headers().get("Set-Cookie") == null, "no session for a refused user");
            // the message carries names, so the page is not HTML
            assertTrueStartsWith(page.headers().get("Content-Type"), "text/plain");
            Assertions.assertTrue(page.body().contains(
                    "user 'bob' is not in a group permitted by security integration 'krb' (groups: eng)"), page.body());
        } finally {
            Config.authentication_chain = savedChain;
        }
    }

    @Test
    public void testAccountOfAnotherTypeKeepsItsNameFromTheIntegration() throws Exception {
        executeAsRoot("create user carol identified by 'pwd'");
        String[] savedChain = kerberosIntegrationInChain("");
        try {
            HttpResult sql = postSql(SQL_API, "Negotiate " + client("carol").firstTokenBase64(), null);
            Assertions.assertEquals(401, sql.code(), sql.body());
            Assertions.assertTrue(sql.body().contains("carol"), sql.body());
        } finally {
            Config.authentication_chain = savedChain;
        }
    }

    @Test
    public void testKnoxActsForAUserWithoutAnAccount() throws Exception {
        executeAsRoot("drop user bob");
        engroupsPutBobInEng();
        executeAsRoot("grant cluster_admin to external group eng");
        String[] savedChain = kerberosIntegrationInChain(", \"group_provider\" = \"engroups\"");
        try {
            HttpResult sql = postSql(SQL_API + "?doAs=bob", knoxToken(), null, "show user");
            Assertions.assertEquals(200, sql.code(), sql.body());
            Assertions.assertTrue(sql.body().contains("bob"), sql.body());
            // the gateway that removed doAs names the user the hadoop way
            HttpResult byName = postSql(SQL_API + "?user.name=bob", knoxToken(), null, "show user");
            Assertions.assertEquals(200, byName.code(), byName.body());
            Assertions.assertTrue(byName.body().contains("bob"), byName.body());
        } finally {
            Config.authentication_chain = savedChain;
        }
    }

    @Test
    public void testGatewayUserOutsideThePermittedGroupsGets403() throws Exception {
        executeAsRoot("drop user bob");
        engroupsPutBobInEng();
        String[] savedChain = kerberosIntegrationInChain(
                ", \"group_provider\" = \"engroups\", \"permitted_groups\" = \"managers\"");
        try {
            HttpResult sql = postSql(SQL_API + "?doAs=bob", knoxToken(), null);
            Assertions.assertEquals(403, sql.code(), sql.body());
        } finally {
            Config.authentication_chain = savedChain;
        }
    }

    @Test
    public void testUserWithoutTheIntegrationInTheChainIsRefusedAsBefore() throws Exception {
        executeAsRoot("drop user bob");
        String[] savedChain = Config.authentication_chain;
        Config.authentication_chain = new String[] {"native"};
        try {
            HttpResult sql = postSql(SQL_API, "Negotiate " + client("bob").firstTokenBase64(), null);
            Assertions.assertEquals(401, sql.code(), sql.body());
            Assertions.assertTrue(restMessage(sql.body()).contains("no StarRocks user 'bob' identified with kerberos"),
                    sql.body());
        } finally {
            Config.authentication_chain = savedChain;
        }
    }
}
