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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class KerberosLoginManagerTest {
    @TempDir
    private Path tempDir;

    private final String savedPrincipal = Config.kerberos_principal;
    private final String savedKeytab = Config.kerberos_keytab;
    private final String savedHttpPrincipal = Config.http_kerberos_principal;
    private final String savedHttpKeytab = Config.http_kerberos_keytab;
    private final String savedProxyUsers = Config.http_kerberos_proxyusers;

    @AfterEach
    public void restoreConfig() {
        Config.kerberos_principal = savedPrincipal;
        Config.kerberos_keytab = savedKeytab;
        Config.http_kerberos_principal = savedHttpPrincipal;
        Config.http_kerberos_keytab = savedHttpKeytab;
        Config.http_kerberos_proxyusers = savedProxyUsers;
    }

    private void clearHttpConfig() {
        Config.http_kerberos_principal = "";
        Config.http_kerberos_keytab = "";
        Config.http_kerberos_proxyusers = "";
        KerberosLoginManager.resetForTest();
    }

    @Test
    public void testDisabledByDefault() throws Exception {
        Config.kerberos_principal = "";
        Config.kerberos_keytab = "";

        KerberosLoginManager.loginIfConfigured();

        Assertions.assertFalse(KerberosLoginManager.isLoggedIn());
    }

    @Test
    public void testPrincipalWithoutKeytab() {
        Config.kerberos_principal = "starrocks/_HOST@EXAMPLE.COM";
        Config.kerberos_keytab = "";

        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testKeytabWithoutPrincipal() throws Exception {
        Config.kerberos_principal = "";
        Config.kerberos_keytab = Files.createFile(tempDir.resolve("starrocks.keytab")).toString();

        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testMissingKeytabFile() {
        Config.kerberos_principal = "starrocks/_HOST@EXAMPLE.COM";
        Config.kerberos_keytab = tempDir.resolve("absent.keytab").toString();

        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testDirectoryAsKeytab() throws Exception {
        File directory = Files.createDirectory(tempDir.resolve("keytabs")).toFile();
        Config.kerberos_principal = "starrocks/_HOST@EXAMPLE.COM";
        Config.kerberos_keytab = directory.getAbsolutePath();

        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testHttpDisabledByDefault() throws Exception {
        clearHttpConfig();
        KerberosLoginManager.loginIfConfigured();
        Assertions.assertFalse(KerberosLoginManager.isHttpSpnegoEnabled());
        Assertions.assertThrows(AuthenticationException.class, KerberosLoginManager::httpAcceptorCredential);
    }

    @Test
    public void testHttpPrincipalWithoutKeytab() {
        clearHttpConfig();
        Config.http_kerberos_principal = "HTTP/_HOST@EXAMPLE.COM";
        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testHttpKeytabWithoutPrincipal() throws Exception {
        clearHttpConfig();
        Config.http_kerberos_keytab = Files.createFile(tempDir.resolve("http.keytab")).toString();
        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testHttpMissingKeytabFile() {
        clearHttpConfig();
        Config.http_kerberos_principal = "HTTP/_HOST@EXAMPLE.COM";
        Config.http_kerberos_keytab = tempDir.resolve("absent.keytab").toString();
        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testHttpProxyUsersWithoutLogin() {
        clearHttpConfig();
        Config.http_kerberos_proxyusers = "knox";
        Assertions.assertThrows(InvalidConfException.class, KerberosLoginManager::loginIfConfigured);
    }

    @Test
    public void testHttpProxyUsersParsing() {
        Config.http_kerberos_proxyusers = " knx_a , knx_b@EXAMPLE.COM,,";
        Assertions.assertEquals(List.of("knx_a", "knx_b@EXAMPLE.COM"), KerberosLoginManager.httpProxyUsers());
    }
}
