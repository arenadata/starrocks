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

import com.starrocks.authentication.KerberosTestClient;
import com.starrocks.common.Config;
import com.starrocks.common.security.KerberosLoginManager;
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
import okhttp3.Headers;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.hadoop.minikdc.MiniKdc;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Base64;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class KerberosHttpAuthTest extends StarRocksHttpTestCase {
    private static final String REALM = "EXAMPLE.COM";
    private static final String HTTP_SPN = "HTTP/localhost@EXAMPLE.COM";
    private static final String SQL_API = "/api/v1/catalogs/default_catalog/sql";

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
        kdc.createPrincipal(keytabFile, "HTTP/localhost", "alice", "bob", "knox/localhost");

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
        return send(request(pathAndQuery, authorization, cookie)
                // runs on the FE alone, unlike a query that needs a query queue slot and backends
                .post(RequestBody.create(JSON, "{\"query\":\"show authentication\"}")).build());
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
        try (Response response = networkClient.newCall(okRequest).execute()) {
            return new HttpResult(response.code(), Objects.requireNonNull(response.body()).string(), response.headers());
        }
    }

    private KerberosTestClient client(String principal) throws Exception {
        return new KerberosTestClient(principal, REALM, keytabFile, HTTP_SPN, KerberosTestClient.SPNEGO_OID, true);
    }

    private String knoxToken() throws Exception {
        return "Negotiate " + client("knox/localhost").firstTokenBase64();
    }

    @Test
    public void testAnonymousGetsNegotiateChallenge() throws Exception {
        HttpResult result = get("/", null, null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals("Negotiate, Basic realm=\"\"", result.headers().get("WWW-Authenticate"));
    }

    @Test
    public void testPageLoginBySpnego() throws Exception {
        KerberosTestClient alice = client("alice");
        HttpResult result = get("/", "Negotiate " + alice.firstTokenBase64(), null);
        Assertions.assertEquals(200, result.code(), result.body());
        String reply = result.headers().get("WWW-Authenticate");
        Assertions.assertTrue(reply != null && reply.startsWith("Negotiate "), String.valueOf(reply));
        Assertions.assertTrue(alice.finish(Base64.getDecoder().decode(reply.substring("Negotiate ".length()))));
        Assertions.assertTrue(String.join(",", result.headers().values("Set-Cookie")).contains("STARROCKS_SESSION_ID="));
    }

    @Test
    public void testCookieSkipsNegotiate() throws Exception {
        HttpResult login = get("/", "Negotiate " + client("alice").firstTokenBase64(), null);
        Assertions.assertEquals(200, login.code(), login.body());
        String cookie = login.headers().values("Set-Cookie").get(0).split(";", 2)[0];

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
        Assertions.assertEquals("Basic realm=\"\"", result.headers().get("WWW-Authenticate"));
    }

    @Test
    public void testRestLoginBySpnego() throws Exception {
        HttpResult anonymous = postSql(SQL_API, null, null);
        Assertions.assertEquals(401, anonymous.code());
        Assertions.assertEquals("Negotiate, Basic realm=\"\"", anonymous.headers().get("WWW-Authenticate"));

        HttpResult result = postSql(SQL_API, "Negotiate " + client("alice").firstTokenBase64(), null);
        Assertions.assertEquals(200, result.code(), result.body());
        Assertions.assertTrue(result.body().contains("alice"), result.body());
    }

    @Test
    public void testInvalidTokenGetsBasicChallenge() throws Exception {
        HttpResult result = get("/", "Negotiate " + Base64.getEncoder().encodeToString(new byte[32]), null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals("Basic realm=\"\"", result.headers().get("WWW-Authenticate"));
    }

    @Test
    public void testEmptyTokenGetsBasicChallenge() throws Exception {
        HttpResult result = get("/", "Negotiate ", null);
        Assertions.assertEquals(401, result.code());
        Assertions.assertEquals("Basic realm=\"\"", result.headers().get("WWW-Authenticate"));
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
            Assertions.assertEquals("Basic realm=\"\"", anonymous.headers().get("WWW-Authenticate"));
            Assertions.assertEquals(401, get("/", "Negotiate " + token, null).code());
        } finally {
            KerberosLoginManager.loginIfConfigured();
        }
    }

    @Test
    public void testKnoxDoAsLogsInAsTargetUser() throws Exception {
        HttpResult page = get("/?doAs=alice", knoxToken(), null);
        Assertions.assertEquals(200, page.code(), page.body());
        Assertions.assertTrue(String.join(",", page.headers().values("Set-Cookie")).contains("STARROCKS_SESSION_ID="));

        HttpResult sql = postSql(SQL_API + "?doAs=alice", knoxToken(), null);
        Assertions.assertEquals(200, sql.code(), sql.body());
        Assertions.assertTrue(sql.body().contains("alice"), sql.body());
    }

    @Test
    public void testDoAsWithoutProxyIs403() throws Exception {
        Config.http_kerberos_proxyusers = "";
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

    private static void assertTrueStartsWith(String value, String prefix) {
        Assertions.assertTrue(value != null && value.startsWith(prefix), String.valueOf(value));
    }

    @Test
    public void testDoAsIgnoredForBasic() throws Exception {
        HttpResult sql = postSql(SQL_API + "?doAs=alice", rootAuth, null);
        Assertions.assertTrue(sql.body().contains("root"), sql.body());
    }

    @Test
    public void testDoAsIgnoredWithCookie() throws Exception {
        HttpResult login = get("/", "Negotiate " + client("alice").firstTokenBase64(), null);
        String cookie = login.headers().values("Set-Cookie").get(0).split(";", 2)[0];

        HttpResult sql = postSql(SQL_API + "?doAs=bob", rootAuth, null);
        Assertions.assertTrue(sql.body().contains("root"), sql.body());
        Assertions.assertEquals(200, get("/?doAs=bob", null, cookie).code());
    }
}
