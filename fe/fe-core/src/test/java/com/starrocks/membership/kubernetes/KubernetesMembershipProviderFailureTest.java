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

import com.starrocks.common.Config;
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.membership.ComputeNodeSpec;
import com.starrocks.membership.HostPort;
import com.starrocks.membership.MembershipContext;
import com.starrocks.membership.MembershipException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class KubernetesMembershipProviderFailureTest {
    @TempDir
    Path tempDir;

    private HttpServer server;
    private KubernetesClient client;
    private KubernetesMembershipProvider provider;
    private final AtomicReference<HttpHandler> handler = new AtomicReference<>();
    private final List<String> exchanges = new CopyOnWriteArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        resetConfig();
        Config.fe_membership_k8s_namespace = "analytics";
        Config.fe_membership_k8s_fe_sts = "sr-fe";
        Config.fe_membership_k8s_cn_selector = "app=starrocks,component=cn";
        Config.fe_membership_k8s_api_timeout_ms = 200;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchanges.add("request " + exchange.getRequestMethod() + " " + exchange.getRequestURI());
            try {
                HttpHandler current = handler.get();
                if (current == null) {
                    respond(exchange, 404, "{}");
                } else {
                    current.handle(exchange);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        String masterUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl(masterUrl)
                .withNamespace("analytics")
                .withOauthToken("test-token")
                .withNoProxy("127.0.0.1", "localhost")
                .withConnectionTimeout(200)
                .withRequestTimeout(200)
                .build()).build();
        provider = new KubernetesMembershipProvider(client, tempDir);
        provider.start(new MembershipContext(new HostPort("127.0.0.1", Config.edit_log_port),
                FrontendNodeType.FOLLOWER, false));
    }

    @AfterEach
    public void tearDown() {
        if (provider != null) {
            provider.close();
        }
        server.stop(0);
        resetConfig();
    }

    @Test
    public void httpFailuresBecomeMembershipExceptions() {
        AtomicInteger status = new AtomicInteger(403);
        handler.set(exchange -> respond(exchange, status.get(), "denied"));

        assertThrows(MembershipException.class, provider::expectedFrontends);
        status.set(500);
        assertThrows(MembershipException.class, provider::expectedFrontends);
    }

    @Test
    public void timeoutAndMalformedJsonBecomeMembershipExceptions() {
        AtomicInteger requests = new AtomicInteger();
        handler.set(exchange -> {
            if (requests.getAndIncrement() == 0) {
                respond(exchange, 200, "not-json");
            } else {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                respond(exchange, 200, "{}");
            }
        });

        assertThrows(MembershipException.class, provider::expectedFrontends);
        assertThrows(MembershipException.class, provider::expectedFrontends);
    }

    @Test
    public void invalidReplicaPayloadsFailClosed() {
        AtomicReference<String> replicas = new AtomicReference<>();
        handler.set(exchange -> respond(exchange, 200, statefulSet(replicas.get())));

        for (String invalid : new String[] {"-1", "\"two\"", "null"}) {
            replicas.set(invalid);
            assertThrows(MembershipException.class, provider::expectedFrontends);
        }
    }

    @Test
    public void existingClusterIdRejectsInvalidDocuments() {
        AtomicReference<String> body = new AtomicReference<>();
        handler.set(exchange -> respond(exchange, 200, body.get()));

        for (String invalid : new String[] {"", "null", "[]", "{}"}) {
            body.set(invalid);
            assertThrows(MembershipException.class, provider::existingClusterId);
        }
    }

    @Test
    public void missingServiceNameFailsClosed() {
        handler.set(exchange -> respond(exchange, 200,
                "{\"metadata\":{\"name\":\"sr-fe\",\"uid\":\"u\"},\"spec\":{\"replicas\":1}}"));

        assertThrows(MembershipException.class, provider::expectedFrontends);
    }

    @Test
    public void missingSpecFailsClosed() {
        handler.set(exchange -> respond(exchange, 200,
                "{\"metadata\":{\"name\":\"sr-fe\",\"uid\":\"u\"}}"));

        assertThrows(MembershipException.class, provider::expectedFrontends);
    }

    @Test
    public void emptyStatefulSetListResponseFailsClosed() {
        Config.fe_membership_k8s_fe_sts = "";
        handler.set(exchange -> respond(exchange, 200, ""));

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void nullPodItemFailsClosed() {
        Config.fe_membership_k8s_fe_sts = "";
        handler.set(exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/statefulsets")) {
                respond(exchange, 200, """
                        {"items":[{"metadata":{"name":"cn-a","uid":"u",
                          "labels":{"app":"starrocks","component":"cn"}},
                          "spec":{"serviceName":"cn-a-headless","replicas":1,
                          "template":{"spec":{"containers":[{"name":"starrocks"}]}}}}]}
                        """);
            } else if (exchange.getRequestURI().getPath().endsWith("/pods")) {
                respond(exchange, 200, "{\"items\":[null]}");
            } else {
                respond(exchange, 404, "{}");
            }
        });

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void podListFailureDoesNotReturnPartialIpResult() {
        Config.fe_membership_k8s_fe_sts = "";
        handler.set(exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/statefulsets")) {
                respond(exchange, 200, """
                        {"items":[{"metadata":{"name":"cn-a","uid":"u",
                          "labels":{"app":"starrocks","component":"cn"}},
                          "spec":{"serviceName":"cn-a-headless","replicas":1,
                          "template":{"spec":{"containers":[{"name":"starrocks"}]}}}}]}
                        """);
            } else if (exchange.getRequestURI().getPath().endsWith("/pods")) {
                respond(exchange, 500, "unavailable");
            } else {
                respond(exchange, 404, "{}");
            }
        });

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
        assertTrue(exchanges.size() >= 2 && exchanges.stream().anyMatch(request -> request.contains("/pods")),
                exchanges.toString());
    }

    @Test
    public void loopbackClientBypassesProxy() {
        handler.set(exchange -> respond(exchange, 200, "{\"items\":[]}"));

        client.apps().statefulSets().inNamespace("analytics").list();

        assertEquals(1, exchanges.size());
    }

    @Test
    public void deletingPodIsExcludedInIpMode() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        handler.set(exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/statefulsets")) {
                respond(exchange, 200, """
                        {"items":[{"metadata":{"name":"cn-a","uid":"u",
                          "labels":{"app":"starrocks","component":"cn"}},
                          "spec":{"serviceName":"cn-a-headless","replicas":1,
                          "template":{"spec":{"containers":[{"name":"starrocks","ports":[
                          {"name":"heartbeat-port","containerPort":19050}]}]}}}}]}
                        """);
            } else if (exchange.getRequestURI().getPath().endsWith("/pods")) {
                respond(exchange, 200, """
                        {"items":[
                          {"metadata":{"name":"cn-a-0","deletionTimestamp":"2026-12-16T00:00:00Z",
                            "labels":{"app":"starrocks","component":"cn"},"ownerReferences":[
                            {"kind":"StatefulSet","name":"cn-a","uid":"u","controller":true}]},
                            "status":{"podIP":"10.1.0.2"}},
                          {"metadata":{"name":"cn-a-1","labels":{"app":"starrocks","component":"cn"},
                            "ownerReferences":[{"kind":"StatefulSet","name":"cn-a","uid":"u",
                            "controller":true}]},"status":{"podIP":"10.1.0.1"}}
                        ]}
                        """);
            } else {
                respond(exchange, 404, "{}");
            }
        });

        assertEquals(Set.of(new ComputeNodeSpec(new HostPort("10.1.0.1", 19050))),
                provider.expectedComputeNodes().orElseThrow());
    }

    private static String statefulSet(String replicas) {
        return "{\"metadata\":{\"name\":\"sr-fe\",\"uid\":\"u\"},"
                + "\"spec\":{\"serviceName\":\"sr-fe-headless\",\"replicas\":" + replicas + "}}";
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private static void resetConfig() {
        Config.fe_membership_k8s_namespace = "";
        Config.fe_membership_k8s_cluster_domain = "cluster.local";
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_membership_k8s_cn_selector = "";
        Config.fe_membership_k8s_cn_heartbeat_port = 9050;
        Config.fe_membership_k8s_cluster_id_annotation = "starrocks.arenadata.io/cluster-id";
        Config.fe_membership_k8s_watch_enabled = false;
        Config.fe_membership_k8s_api_timeout_ms = 5000;
    }
}
