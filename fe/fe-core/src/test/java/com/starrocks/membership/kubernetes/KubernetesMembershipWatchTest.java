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
import com.starrocks.membership.HostPort;
import com.starrocks.membership.MembershipContext;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnableKubernetesMockClient(https = false, crud = true)
public class KubernetesMembershipWatchTest {
    @TempDir
    Path tempDir;

    private KubernetesMockServer server;
    private KubernetesClient client;
    private KubernetesClient admin;
    private KubernetesMembershipProvider provider;

    @BeforeEach
    public void setUp() throws Exception {
        resetConfig();
        Config.fe_membership_k8s_namespace = "analytics";
        Config.fe_membership_k8s_fe_sts = "sr-fe";
        Config.fe_membership_k8s_watch_enabled = true;
        admin = createAdminClient();
    }

    @AfterEach
    public void tearDown() {
        if (provider != null) {
            provider.close();
        }
        if (admin != null) {
            admin.close();
        }
        resetConfig();
    }

    @Test
    public void disabledWatchPerformsNoRequests() throws Exception {
        Config.fe_membership_k8s_watch_enabled = false;
        AtomicInteger callbacks = new AtomicInteger();
        startProvider(true);

        provider.addChangeListener(callbacks::incrementAndGet);
        Thread.sleep(200);

        assertEquals(0, callbacks.get());
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void eventTriggersListenerRegisteredAfterStart() throws Exception {
        CountDownLatch callback = new CountDownLatch(1);
        startProvider(true);
        provider.addChangeListener(callback::countDown);

        create(statefulSet("sr-fe", 1));

        assertTrue(callback.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void listenerRegisteredBeforeStartReceivesInitialList() throws Exception {
        CountDownLatch callback = new CountDownLatch(1);
        create(statefulSet("sr-fe", 1));
        provider = new KubernetesMembershipProvider(client, tempDir);
        provider.addChangeListener(callback::countDown);

        provider.start(context(true));

        assertTrue(callback.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void ipModeWatchesCnStatefulSetsAndPods() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_membership_k8s_cn_selector = "app=starrocks,component=cn";
        AtomicInteger callbacks = new AtomicInteger();
        startProvider(false);
        provider.addChangeListener(callbacks::incrementAndGet);

        create(statefulSet("cn-a", 1));
        await().until(() -> callbacks.get() >= 1);
        int afterStatefulSet = callbacks.get();
        create(pod("cn-a-0"));

        await().until(() -> callbacks.get() > afterStatefulSet);
    }

    @Test
    public void fqdnModeNeverWatchesPods() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_membership_k8s_cn_selector = "app=starrocks,component=cn";
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch statefulSetCallback = new CountDownLatch(1);
        startProvider(true);
        provider.addChangeListener(() -> {
            callbacks.incrementAndGet();
            statefulSetCallback.countDown();
        });
        create(statefulSet("cn-a", 1));
        assertTrue(statefulSetCallback.await(5, TimeUnit.SECONDS));
        int afterStatefulSet = callbacks.get();

        create(pod("cn-a-0"));
        Thread.sleep(250);

        assertEquals(afterStatefulSet, callbacks.get());
    }

    @Test
    public void updateAndDeleteTriggerListener() throws Exception {
        CountDownLatch callbacks = new CountDownLatch(3);
        startProvider(true);
        provider.addChangeListener(callbacks::countDown);

        create(statefulSet("sr-fe", 1));
        admin.apps().statefulSets().inNamespace("analytics").withName("sr-fe")
                .edit(statefulSet -> statefulSet("sr-fe", 2));
        admin.apps().statefulSets().inNamespace("analytics").withName("sr-fe").delete();

        assertTrue(callbacks.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void closePreventsFurtherCallbacks() throws Exception {
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch firstCallback = new CountDownLatch(1);
        startProvider(true);
        provider.addChangeListener(() -> {
            callbacks.incrementAndGet();
            firstCallback.countDown();
        });
        create(statefulSet("sr-fe", 1));
        assertTrue(firstCallback.await(5, TimeUnit.SECONDS));

        provider.close();
        int afterClose = callbacks.get();
        admin.apps().statefulSets().inNamespace("analytics").withName("sr-fe").delete();
        Thread.sleep(250);

        assertEquals(afterClose, callbacks.get());
    }

    @Test
    public void runtimeInformerStartupFailureAllowsPollingReads() throws Exception {
        create(statefulSet("sr-fe", 1));
        AtomicInteger appsCalls = new AtomicInteger();
        KubernetesClient failingClient = failingAppsClient(client, 0, appsCalls, () -> { });
        provider = new KubernetesMembershipProvider(failingClient, tempDir);
        provider.addChangeListener(() -> { });

        provider.start(context(true));

        assertEquals(1, provider.seeds().size());
        assertTrue(appsCalls.get() >= 2);
    }

    @Test
    public void secondInformerStartupFailureClosesTheFirstInformer() throws Exception {
        Config.fe_membership_k8s_cn_selector = "app=starrocks,component=cn";
        create(statefulSet("sr-fe", 1));
        AtomicInteger appsCalls = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        CountDownLatch initialCallback = new CountDownLatch(1);
        KubernetesClient failingClient = failingAppsClient(client, 1, appsCalls, () -> {
            try {
                assertTrue(initialCallback.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        provider = new KubernetesMembershipProvider(failingClient, tempDir);
        provider.addChangeListener(() -> {
            callbacks.incrementAndGet();
            initialCallback.countDown();
        });

        provider.start(context(true));
        int afterStart = callbacks.get();
        admin.apps().statefulSets().inNamespace("analytics").withName("sr-fe").delete();
        Thread.sleep(250);

        assertEquals(afterStart, callbacks.get());
    }

    private static KubernetesClient failingAppsClient(KubernetesClient delegate, int failingCall,
            AtomicInteger appsCalls, Runnable beforeFailure) {
        AppsAPIGroupDSL realApps = delegate.apps();
        return (KubernetesClient) Proxy.newProxyInstance(KubernetesClient.class.getClassLoader(),
                new Class<?>[] {KubernetesClient.class}, (proxy, method, args) -> {
                    if (method.getName().equals("apps") && method.getParameterCount() == 0) {
                        if (appsCalls.getAndIncrement() == failingCall) {
                            beforeFailure.run();
                            throw new UncheckedIOException("informer startup failed", new IOException("token read"));
                        }
                        return realApps;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private KubernetesClient createAdminClient() {
        io.fabric8.kubernetes.client.Config config = client.getConfiguration();
        return new io.fabric8.kubernetes.client.KubernetesClientBuilder().withConfig(config).build();
    }

    private void startProvider(boolean useFqdn) throws Exception {
        provider = new KubernetesMembershipProvider(client, tempDir);
        provider.start(context(useFqdn));
    }

    private void create(StatefulSet statefulSet) {
        admin.apps().statefulSets().inNamespace("analytics").resource(statefulSet).create();
    }

    private void create(Pod pod) {
        admin.pods().inNamespace("analytics").resource(pod).create();
    }

    private static MembershipContext context(boolean useFqdn) {
        String self = useFqdn ? "sr-fe-0.sr-fe-headless.analytics.svc.cluster.local" : "127.0.0.1";
        return new MembershipContext(new HostPort(self, Config.edit_log_port), FrontendNodeType.FOLLOWER, useFqdn);
    }

    private static StatefulSet statefulSet(String name, int replicas) {
        return statefulSetBuilder(name, replicas).build();
    }

    private static io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder statefulSetBuilder(
            String name, int replicas) {
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setUid("uid-" + name);
        metadata.setLabels(Map.of("app", "starrocks", "component", "cn"));
        PodSpec podSpec = new PodSpec();
        podSpec.setContainers(List.of(new Container()));
        PodTemplateSpec template = new PodTemplateSpec();
        template.setSpec(podSpec);
        StatefulSetSpec spec = new StatefulSetSpec();
        spec.setServiceName(name + "-headless");
        spec.setReplicas(replicas);
        spec.setTemplate(template);
        StatefulSet statefulSet = new StatefulSet();
        statefulSet.setMetadata(metadata);
        statefulSet.setSpec(spec);
        return new io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder(statefulSet);
    }

    private static Pod pod(String name) {
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setLabels(Map.of("app", "starrocks", "component", "cn"));
        PodStatus status = new PodStatus();
        status.setPodIP("10.1.0.1");
        Pod pod = new Pod();
        pod.setMetadata(metadata);
        pod.setStatus(status);
        return pod;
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
        Config.fe_cluster_initial_state = "existing";
    }
}
