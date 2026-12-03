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

package com.starrocks.common.security;

import com.starrocks.authentication.AuthenticationException;
import com.starrocks.common.Config;
import com.starrocks.common.InvalidConfException;
import org.apache.hadoop.minikdc.MiniKdc;
import org.apache.hadoop.security.UserGroupInformation;
import org.ietf.jgss.GSSCredential;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.File;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Properties;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class KerberosHttpLoginKdcTest {
    private static final String HTTP_PRINCIPAL = "HTTP/localhost@EXAMPLE.COM";

    private static MiniKdc kdc;
    private static File keytabFile;
    private static String savedPrincipal;
    private static String savedKeytab;
    private static String savedHttpPrincipal;
    private static String savedHttpKeytab;
    private static String savedProxyUsers;

    @BeforeAll
    public static void startKdc() throws Exception {
        File workDir = Files.createTempDirectory(Paths.get("target"), "minikdc").toFile();
        System.setProperty("java.security.krb5.conf", new File(workDir, "krb5.conf").getAbsolutePath());
        Properties conf = MiniKdc.createConf();
        conf.setProperty(MiniKdc.ORG_NAME, "EXAMPLE");
        conf.setProperty(MiniKdc.ORG_DOMAIN, "COM");
        kdc = new MiniKdc(conf, workDir);
        kdc.start();

        keytabFile = new File(workDir, "http.keytab");
        kdc.createPrincipal(keytabFile, "HTTP/localhost", "HTTP/" + canonicalHost(),
                "starrocks/localhost", "alice");

        savedPrincipal = Config.kerberos_principal;
        savedKeytab = Config.kerberos_keytab;
        savedHttpPrincipal = Config.http_kerberos_principal;
        savedHttpKeytab = Config.http_kerberos_keytab;
        savedProxyUsers = Config.http_kerberos_proxyusers;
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

    /** The host the `_HOST` placeholder resolves to: Hadoop lower-cases the canonical hostname. */
    private static String canonicalHost() throws Exception {
        return InetAddress.getLocalHost().getCanonicalHostName().toLowerCase(Locale.ROOT);
    }

    /** Fresh login state with the JVM login switched off and the HTTP keytab wired up. */
    private static void configureHttpLogin(String httpPrincipal) {
        KerberosLoginManager.resetForTest();
        Config.kerberos_principal = "";
        Config.kerberos_keytab = "";
        Config.http_kerberos_proxyusers = "";
        Config.http_kerberos_principal = httpPrincipal;
        Config.http_kerberos_keytab = keytabFile.getAbsolutePath();
    }

    @Test
    @Order(1)
    public void testLoginYieldsAcceptorCredential() throws Exception {
        configureHttpLogin(HTTP_PRINCIPAL);
        KerberosLoginManager.loginIfConfigured();
        Assertions.assertTrue(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertTrue(KerberosLoginManager.isHttpPrincipalShared());
        Assertions.assertEquals(HTTP_PRINCIPAL, KerberosLoginManager.httpServicePrincipal());
        GSSCredential cred = KerberosLoginManager.httpAcceptorCredential();
        Assertions.assertNotNull(cred);
        Assertions.assertTrue((cred.getUsage() & GSSCredential.ACCEPT_ONLY) != 0);
        Assertions.assertSame(cred, KerberosLoginManager.httpAcceptorCredential());
    }

    @Test
    @Order(2)
    public void testFailsWhenPrincipalMissingFromKeytab() {
        configureHttpLogin("HTTP/absent.example.com@EXAMPLE.COM");
        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
        Assertions.assertFalse(KerberosLoginManager.isHttpSpnegoEnabled());
    }

    @Test
    @Order(3)
    public void testHttpOnlyLoginLeavesUgiAlone() throws Exception {
        configureHttpLogin(HTTP_PRINCIPAL);
        KerberosLoginManager.loginIfConfigured();
        Assertions.assertTrue(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertFalse(KerberosLoginManager.isLoggedIn());
        Assertions.assertFalse(UserGroupInformation.isLoginKeytabBased());
    }

    @Test
    @Order(4)
    public void testHostPlaceholderIsNotShared() throws Exception {
        configureHttpLogin("HTTP/_HOST@EXAMPLE.COM");
        KerberosLoginManager.loginIfConfigured();
        Assertions.assertTrue(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertFalse(KerberosLoginManager.isHttpPrincipalShared());
        Assertions.assertEquals("HTTP/" + canonicalHost() + "@EXAMPLE.COM",
                KerberosLoginManager.httpServicePrincipal());
    }

    @Test
    @Order(5)
    public void testBothLoginsActive() throws Exception {
        configureHttpLogin(HTTP_PRINCIPAL);
        Config.kerberos_principal = "starrocks/localhost@EXAMPLE.COM";
        Config.kerberos_keytab = keytabFile.getAbsolutePath();
        KerberosLoginManager.loginIfConfigured();
        Assertions.assertTrue(KerberosLoginManager.isLoggedIn());
        Assertions.assertTrue(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertNotNull(KerberosLoginManager.acceptorCredential());
        Assertions.assertNotSame(KerberosLoginManager.acceptorCredential(),
                KerberosLoginManager.httpAcceptorCredential());
    }

    @Test
    @Order(6)
    public void testRefreshOnlyWhenKeytabChanged() throws Exception {
        configureHttpLogin(HTTP_PRINCIPAL);
        KerberosLoginManager.loginIfConfigured();
        GSSCredential before = KerberosLoginManager.httpAcceptorCredential();
        KerberosLoginManager.reloginHttpIfKeytabChanged();
        Assertions.assertSame(before, KerberosLoginManager.httpAcceptorCredential());

        // the same keytab written again, as a redeploy would do: new modification time
        Files.write(keytabFile.toPath(), Files.readAllBytes(keytabFile.toPath()));
        KerberosLoginManager.reloginHttpIfKeytabChanged();
        GSSCredential after = KerberosLoginManager.httpAcceptorCredential();
        Assertions.assertNotSame(before, after);
        Assertions.assertTrue((after.getUsage() & GSSCredential.ACCEPT_ONLY) != 0);
    }

    @Test
    @Order(7)
    public void testResetClearsHttpLogin() throws Exception {
        configureHttpLogin(HTTP_PRINCIPAL);
        KerberosLoginManager.loginIfConfigured();
        KerberosLoginManager.resetForTest();
        Assertions.assertFalse(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertThrows(AuthenticationException.class, KerberosLoginManager::httpAcceptorCredential);
    }
}
