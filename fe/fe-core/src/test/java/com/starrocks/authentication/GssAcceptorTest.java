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
import com.starrocks.common.security.KerberosLoginManager;
import mockit.Mock;
import mockit.MockUp;
import org.apache.hadoop.minikdc.MiniKdc;
import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSCredential;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.Oid;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Properties;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GssAcceptorTest {
    private static final String REALM = "EXAMPLE.COM";
    private static final String HTTP_SPN = "HTTP/localhost@EXAMPLE.COM";

    private static MiniKdc kdc;
    private static File keytabFile;
    private static String savedPrincipal;
    private static String savedKeytab;
    private static String savedHttpPrincipal;
    private static String savedHttpKeytab;
    private static String savedProxyUsers;
    private static GSSCredential acceptor;
    private static GSSManager fakeManager;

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
        kdc.createPrincipal(keytabFile, "HTTP/localhost", "starrocks/localhost", "alice");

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
        acceptor = KerberosLoginManager.httpAcceptorCredential();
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

    private KerberosTestClient aliceToHttp(Oid mech, boolean mutual) throws Exception {
        return new KerberosTestClient("alice", REALM, keytabFile, HTTP_SPN, mech, mutual);
    }

    /** Feeds one token to a fresh acceptor context and disposes it afterwards. */
    private static GssAcceptor.GssAcceptResult acceptOnce(byte[] token) throws Exception {
        try (GssAcceptor gss = new GssAcceptor(acceptor)) {
            return gss.accept(token);
        }
    }

    @Test
    public void testAcceptsSpnegoWrappedToken() throws Exception {
        KerberosTestClient alice = aliceToHttp(KerberosTestClient.SPNEGO_OID, true);
        GssAcceptor.GssAcceptResult result = acceptOnce(alice.firstToken());
        Assertions.assertEquals("alice@EXAMPLE.COM", result.sourcePrincipal());
        Assertions.assertNotNull(result.outputToken());
        Assertions.assertTrue(alice.finish(result.outputToken()));
    }

    @Test
    public void testAcceptsRawKerberosToken() throws Exception {
        KerberosTestClient alice = aliceToHttp(KerberosTestClient.KRB5_OID, true);
        GssAcceptor.GssAcceptResult result = acceptOnce(alice.firstToken());
        Assertions.assertEquals("alice@EXAMPLE.COM", result.sourcePrincipal());
        Assertions.assertTrue(alice.finish(result.outputToken()));
    }

    @Test
    public void testRejectsTokenForAnotherService() throws Exception {
        KerberosTestClient alice = new KerberosTestClient("alice", REALM, keytabFile,
                "starrocks/localhost@EXAMPLE.COM", KerberosTestClient.KRB5_OID, false);
        Assertions.assertThrows(AuthenticationException.class, () -> acceptOnce(alice.firstToken()));
    }

    @Test
    public void testRejectsGarbage() {
        Assertions.assertThrows(AuthenticationException.class, () -> acceptOnce(new byte[32]));
    }

    @Test
    public void testRejectsReplay() throws Exception {
        KerberosTestClient alice = aliceToHttp(KerberosTestClient.KRB5_OID, false);
        byte[] token = alice.firstToken();
        acceptOnce(token);
        Assertions.assertThrows(AuthenticationException.class, () -> acceptOnce(token));
    }

    @Test
    public void testReportsHandshakeThatNeedsAnotherRound() throws Exception {
        GSSContext gss = mock(GSSContext.class);
        when(gss.acceptSecContext(any(byte[].class), anyInt(), anyInt())).thenReturn(new byte[] {1});
        when(gss.isEstablished()).thenReturn(false);
        fakeManager = mock(GSSManager.class);
        when(fakeManager.createContext(any(GSSCredential.class))).thenReturn(gss);
        new MockUp<GSSManager>() {
            @Mock
            public static GSSManager getInstance() {
                return fakeManager;
            }
        };
        GssAcceptor.GssAcceptResult result = acceptOnce(new byte[] {1});
        Assertions.assertFalse(result.established());
        Assertions.assertNull(result.sourcePrincipal());
        Assertions.assertArrayEquals(new byte[] {1}, result.outputToken());
    }
}
