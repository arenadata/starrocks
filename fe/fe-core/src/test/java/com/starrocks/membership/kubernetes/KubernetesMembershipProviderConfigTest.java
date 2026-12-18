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

package com.starrocks.membership.kubernetes;

import com.starrocks.membership.MembershipException;
import io.fabric8.kubernetes.client.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class KubernetesMembershipProviderConfigTest {
    @TempDir
    Path serviceAccount;

    @Test
    public void inClusterRequiresServiceHost() {
        MembershipException exception = assertThrows(MembershipException.class,
                () -> KubernetesMembershipProvider.inClusterConfig(Map.of(), serviceAccount, "analytics", 5000));
        assertTrue(exception.getMessage().contains("KUBERNETES_SERVICE_HOST"));
    }

    @Test
    public void inClusterValidatesServicePort() throws Exception {
        writeServiceAccountFiles();
        for (String port : new String[] {"not-a-number", "0", "65536"}) {
            Map<String, String> environment = Map.of(
                    "KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", port);
            assertThrows(MembershipException.class, () -> KubernetesMembershipProvider.inClusterConfig(
                    environment, serviceAccount, "analytics", 5000));
        }
    }

    @Test
    public void inClusterRequiresTokenAndCaFiles() {
        Map<String, String> environment = Map.of(
                "KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", "443");

        assertThrows(MembershipException.class, () -> KubernetesMembershipProvider.inClusterConfig(
                environment, serviceAccount, "analytics", 5000));
    }

    @Test
    public void inClusterRequiresCaFile() throws Exception {
        Files.writeString(serviceAccount.resolve("token"), "first\n");
        Map<String, String> environment = Map.of(
                "KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", "443");

        assertThrows(MembershipException.class, () -> KubernetesMembershipProvider.inClusterConfig(
                environment, serviceAccount, "analytics", 5000));
    }

    @Test
    public void inClusterRejectsBlankToken() throws Exception {
        writeServiceAccountFiles();
        Files.writeString(serviceAccount.resolve("token"), " \n");
        Map<String, String> environment = Map.of(
                "KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", "443");

        assertThrows(MembershipException.class, () -> KubernetesMembershipProvider.inClusterConfig(
                environment, serviceAccount, "analytics", 5000));
    }

    @Test
    public void inClusterUsesExplicitServiceAccountAndReloadsToken() throws Exception {
        writeServiceAccountFiles();
        Map<String, String> environment = Map.of(
                "KUBERNETES_SERVICE_HOST", "10.96.0.1", "KUBERNETES_SERVICE_PORT", "443");

        Config config = KubernetesMembershipProvider.inClusterConfig(
                environment, serviceAccount, "analytics", 5000);

        assertTrue(config.getMasterUrl().startsWith("https://10.96.0.1:443"));
        assertEquals("analytics", config.getNamespace());
        assertEquals(serviceAccount.resolve("ca.crt").toString(), config.getCaCertFile());
        assertTrue(List.of(config.getNoProxy()).contains("10.96.0.1"));
        assertEquals("first", config.getOauthTokenProvider().getToken());
        Files.writeString(serviceAccount.resolve("token"), "second\n");
        assertEquals("second", config.getOauthTokenProvider().getToken());
    }

    private void writeServiceAccountFiles() throws Exception {
        Files.writeString(serviceAccount.resolve("token"), "first\n");
        Files.writeString(serviceAccount.resolve("ca.crt"), "test-ca");
    }
}
