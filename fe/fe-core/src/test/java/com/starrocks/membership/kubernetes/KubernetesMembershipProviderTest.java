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
import com.starrocks.membership.FrontendSpec;
import com.starrocks.membership.HostPort;
import com.starrocks.membership.MembershipContext;
import com.starrocks.membership.MembershipException;
import com.starrocks.membership.MembershipProvider;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetOrdinals;
import io.fabric8.kubernetes.api.model.apps.StatefulSetSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnableKubernetesMockClient(https = false, crud = true)
public class KubernetesMembershipProviderTest {
    @TempDir
    Path tempDir;

    private KubernetesMockServer server;
    private KubernetesClient client;
    private KubernetesClient admin;
    private KubernetesMembershipProvider provider;

    @BeforeEach
    public void setUp() throws Exception {
        resetConfig();
        Config.fe_membership_k8s_fe_sts = "sr-fe";
        Config.fe_membership_k8s_cn_selector = "app=starrocks,component=cn";
        Files.writeString(tempDir.resolve("namespace"), "analytics\n");
        admin = server.createClient();
    }

    @AfterEach
    public void tearDown() {
        if (provider != null) {
            provider.close();
        }
        admin.close();
        resetConfig();
    }

    @Test
    public void serviceLoaderFindsKubernetesProvider() {
        List<String> names = new ArrayList<>();
        for (MembershipProvider candidate : ServiceLoader.load(MembershipProvider.class)) {
            names.add(candidate.name());
        }
        assertTrue(names.contains("kubernetes"), names.toString());
    }

    @Test
    public void frontendSeedsUseNumericOrdinalOrderAndGateJoins() throws Exception {
        create(statefulSet("sr-fe", "sr-fe-headless", 11, null, null));
        startProvider(true, fqdn("sr-fe", 0, "sr-fe-headless"));

        List<HostPort> expected = IntStream.range(0, 11)
                .mapToObj(ordinal -> new HostPort(fqdn("sr-fe", ordinal, "sr-fe-headless"), Config.edit_log_port))
                .toList();
        assertEquals(expected, provider.seeds());
        assertTrue(provider.isBootstrapCandidate());
        assertTrue(provider.gatesFrontendJoins());
        assertTrue(provider.requiresToken());
        assertEquals(11, provider.expectedFrontends().orElseThrow().size());

        KubernetesClient thirdClient = server.createClient();
        KubernetesMembershipProvider third = new KubernetesMembershipProvider(thirdClient, tempDir);
        try {
            third.start(context(true, fqdn("sr-fe", 2, "sr-fe-headless")));
            assertFalse(third.isBootstrapCandidate());
        } finally {
            third.close();
        }
    }

    @Test
    public void blankSelectorsDisableReconciliationAndFrontendGate() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_membership_k8s_cn_selector = "";
        startProvider(false, "127.0.0.1");

        assertEquals(List.of(), provider.seeds());
        assertFalse(provider.isBootstrapCandidate());
        assertEquals(Optional.empty(), provider.expectedFrontends());
        assertEquals(Optional.empty(), provider.expectedComputeNodes());
        assertFalse(provider.gatesFrontendJoins());
        assertEquals(0, server.getRequestCount());
    }

    @Test
    public void zeroReplicasIsPresentEmptyDesiredSet() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        create(statefulSet("cn", "cn-headless", 0, null, null));
        startProvider(true, "fe-0.fe.svc");
        int requests = server.getRequestCount();

        Optional<Set<ComputeNodeSpec>> desired = provider.expectedComputeNodes();

        assertTrue(desired.isPresent());
        assertEquals(Set.of(), desired.orElseThrow());
        assertEquals(1, server.getRequestCount() - requests);
    }

    @Test
    public void fqdnComputeNodesUseAllStatefulSetsAndNeverListPods() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_membership_k8s_cluster_domain = "corp.local";
        create(statefulSet("cn-a", "cn-a-headless", 2, 19050, null));
        create(statefulSet("cn-b", "cn-b-headless", 1, null, null));
        create(pod("cn-a-0", "cn-a", "uid-cn-a", "StatefulSet", "10.1.0.1", null));
        startProvider(true, "fe-0.fe.svc");
        int requests = server.getRequestCount();

        Set<ComputeNodeSpec> desired = provider.expectedComputeNodes().orElseThrow();

        assertEquals(Set.of(
                new ComputeNodeSpec(new HostPort("cn-a-0.cn-a-headless.analytics.svc.corp.local", 19050)),
                new ComputeNodeSpec(new HostPort("cn-a-1.cn-a-headless.analytics.svc.corp.local", 19050)),
                new ComputeNodeSpec(new HostPort("cn-b-0.cn-b-headless.analytics.svc.corp.local", 9050))), desired);
        assertEquals(1, server.getRequestCount() - requests);
    }

    @Test
    public void ipModeFiltersPodsAndUsesOwningStatefulSetPort() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        String cnUid = create(statefulSet("cn-a", "cn-a-headless", 3, 19050, null));
        create(pod("cn-a-0", "cn-a", cnUid, "StatefulSet", "10.1.0.1", null));
        create(pod("cn-a-2", "cn-a", cnUid, "StatefulSet", "", null));
        create(pod("other", "other", "uid-other", "Deployment", "10.1.0.3", null));
        startProvider(false, "127.0.0.1");
        int requests = server.getRequestCount();

        Set<ComputeNodeSpec> desired = provider.expectedComputeNodes().orElseThrow();

        assertEquals(Set.of(new ComputeNodeSpec(new HostPort("10.1.0.1", 19050))), desired);
        assertEquals(2, server.getRequestCount() - requests);
    }

    @Test
    public void ipModeRejectsNegativeReplicasEvenWithUsablePod() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        String cnUid = create(statefulSet("cn-a", "cn-a-headless", 1, 19050, null));
        create(statefulSet("cn-b", "cn-b-headless", -1, null, null));
        create(pod("cn-a-0", "cn-a", cnUid, "StatefulSet", "10.1.0.1", null));
        startProvider(false, "127.0.0.1");

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void ipModeExcludesPodFromPreviousStatefulSetIncarnation() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        String currentUid = create(statefulSetWithUid("cn-a", "cn-a-headless", 2, 19050, null, "uid-new"));
        create(pod("cn-a-0", "cn-a", currentUid, "StatefulSet", "10.1.0.1", null));
        create(pod("cn-a-1", "cn-a", "uid-old", "StatefulSet", "10.1.0.2", null));
        startProvider(false, "127.0.0.1");

        assertEquals(Set.of(new ComputeNodeSpec(new HostPort("10.1.0.1", 19050))),
                provider.expectedComputeNodes().orElseThrow());
    }

    @Test
    public void clusterIdComesFromAnnotationAndNoopMethodsDoNotMutate() throws Exception {
        create(statefulSet("sr-fe", "sr-fe-headless", 1, null,
                Map.of("starrocks.arenadata.io/cluster-id", "cluster-123")));
        startProvider(true, fqdn("sr-fe", 0, "sr-fe-headless"));

        assertEquals(Optional.of("cluster-123"), provider.existingClusterId());
        int requests = server.getRequestCount();
        provider.recordClusterId("different");
        provider.announce(null);
        assertEquals(requests, server.getRequestCount());
    }

    @Test
    public void customClusterIdAnnotationIsHonored() throws Exception {
        Config.fe_membership_k8s_cluster_id_annotation = "example.io/cluster";
        create(statefulSet("sr-fe", "sr-fe-headless", 1, null, Map.of(
                "starrocks.arenadata.io/cluster-id", "wrong", "example.io/cluster", "right")));
        startProvider(true, fqdn("sr-fe", 0, "sr-fe-headless"));

        assertEquals(Optional.of("right"), provider.existingClusterId());
    }

    @Test
    public void missingClusterIdAnnotationReturnsEmpty() throws Exception {
        create(statefulSet("sr-fe", "sr-fe-headless", 1, null, null));
        startProvider(true, fqdn("sr-fe", 0, "sr-fe-headless"));

        assertEquals(Optional.empty(), provider.existingClusterId());
    }

    @Test
    public void malformedNamedHeartbeatPortDoesNotUseFallback() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        create(statefulSet("cn", "cn-headless", 1, 0, null));
        startProvider(true, "fe-0.fe.svc");

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void emptyStatefulSetSelectorResultFailsClosed() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        startProvider(true, "fe-0.fe.svc");

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void emptyIpPodSetWithPositiveReplicasFailsClosed() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        create(statefulSet("cn", "cn-headless", 1, null, null));
        startProvider(false, "127.0.0.1");

        assertThrows(MembershipException.class, provider::expectedComputeNodes);
    }

    @Test
    public void emptyIpPodSetWithZeroReplicasIsValid() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        create(statefulSet("cn", "cn-headless", 0, null, null));
        startProvider(false, "127.0.0.1");

        Optional<Set<ComputeNodeSpec>> desired = provider.expectedComputeNodes();
        assertTrue(desired.isPresent());
        assertEquals(Set.of(), desired.orElseThrow());
    }

    @Test
    public void blankServiceAccountNamespaceFailsStartup() throws Exception {
        Files.writeString(tempDir.resolve("namespace"), " \n");

        MembershipException exception = assertThrows(MembershipException.class,
                () -> startProvider(true, "fe-0.fe.svc"));
        assertTrue(exception.getMessage().contains("namespace"), exception.getMessage());
    }

    @Test
    public void missingServiceAccountNamespaceFailsStartup() throws Exception {
        Files.deleteIfExists(tempDir.resolve("namespace"));

        MembershipException exception = assertThrows(MembershipException.class,
                () -> startProvider(true, "fe-0.fe.svc"));
        assertTrue(exception.getMessage().contains("namespace"), exception.getMessage());
    }

    @Test
    public void blankFrontendStsIsRejectedForInitialBootstrap() {
        Config.fe_membership_k8s_fe_sts = "";
        Config.fe_cluster_initial_state = "new";

        MembershipException exception = assertThrows(MembershipException.class,
                () -> startProvider(true, "fe-0.fe.svc"));
        assertTrue(exception.getMessage().contains("fe_membership_k8s_fe_sts"), exception.getMessage());
    }

    @Test
    public void observerFrontendStsIsRejectedDuringStartup() {
        provider = new KubernetesMembershipProvider(client, tempDir);
        MembershipContext observer = new MembershipContext(
                new HostPort("fe-0.fe.svc", Config.edit_log_port), FrontendNodeType.OBSERVER, true);

        MembershipException exception = assertThrows(MembershipException.class, () -> provider.start(observer));
        assertTrue(exception.getMessage().contains("FOLLOWER"), exception.getMessage());
    }

    @Test
    public void frontendSeedsHonorStatefulSetStartOrdinal() throws Exception {
        create(withStartOrdinal(statefulSet("sr-fe", "sr-fe-headless", 2, null, null), 5));
        startProvider(true, fqdn("sr-fe", 5, "sr-fe-headless"));

        HostPort fifth = new HostPort(fqdn("sr-fe", 5, "sr-fe-headless"), Config.edit_log_port);
        HostPort sixth = new HostPort(fqdn("sr-fe", 6, "sr-fe-headless"), Config.edit_log_port);
        assertEquals(List.of(fifth, sixth), provider.seeds());
        assertTrue(provider.isBootstrapCandidate());
        assertEquals(Set.of(new FrontendSpec(fifth, FrontendNodeType.FOLLOWER),
                new FrontendSpec(sixth, FrontendNodeType.FOLLOWER)), provider.expectedFrontends().orElseThrow());
    }

    @Test
    public void fqdnComputeNodesHonorStatefulSetStartOrdinal() throws Exception {
        Config.fe_membership_k8s_fe_sts = "";
        create(withStartOrdinal(statefulSet("cn", "cn-headless", 2, null, null), 5));
        startProvider(true, "fe-0.fe.svc");

        assertEquals(Set.of(
                new ComputeNodeSpec(new HostPort(fqdn("cn", 5, "cn-headless"), 9050)),
                new ComputeNodeSpec(new HostPort(fqdn("cn", 6, "cn-headless"), 9050))),
                provider.expectedComputeNodes().orElseThrow());
    }

    @Test
    public void negativeStatefulSetStartOrdinalFailsClosed() throws Exception {
        create(withStartOrdinal(statefulSet("sr-fe", "sr-fe-headless", 2, null, null), -1));
        startProvider(true, fqdn("sr-fe", 0, "sr-fe-headless"));

        assertThrows(MembershipException.class, provider::seeds);
    }

    private void startProvider(boolean useFqdn, String self) throws MembershipException {
        provider = new KubernetesMembershipProvider(client, tempDir);
        provider.start(context(useFqdn, self));
    }

    private String create(StatefulSet statefulSet) {
        return admin.apps().statefulSets().inNamespace("analytics").resource(statefulSet)
                .create().getMetadata().getUid();
    }

    private void create(Pod pod) {
        admin.pods().inNamespace("analytics").resource(pod).create();
    }

    private static MembershipContext context(boolean useFqdn, String self) {
        return new MembershipContext(new HostPort(self, Config.edit_log_port), FrontendNodeType.FOLLOWER, useFqdn);
    }

    private static String fqdn(String sts, int ordinal, String service) {
        return sts + "-" + ordinal + "." + service + ".analytics.svc.cluster.local";
    }

    private static StatefulSet withStartOrdinal(StatefulSet statefulSet, int start) {
        StatefulSetOrdinals ordinals = new StatefulSetOrdinals();
        ordinals.setStart(start);
        statefulSet.getSpec().setOrdinals(ordinals);
        return statefulSet;
    }

    private static StatefulSet statefulSet(String name, String serviceName, Integer replicas,
            Integer heartbeatPort, Map<String, String> annotations) {
        return statefulSetWithUid(name, serviceName, replicas, heartbeatPort, annotations, "uid-" + name);
    }

    private static StatefulSet statefulSetWithUid(String name, String serviceName, Integer replicas,
            Integer heartbeatPort, Map<String, String> annotations, String uid) {
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setUid(uid);
        metadata.setAnnotations(annotations);
        metadata.setLabels(Map.of("app", "starrocks", "component", "cn"));

        List<ContainerPort> ports = new ArrayList<>();
        ContainerPort http = new ContainerPort();
        http.setName("http");
        http.setContainerPort(8080);
        ports.add(http);
        if (heartbeatPort != null) {
            ContainerPort heartbeat = new ContainerPort();
            heartbeat.setName("heartbeat-port");
            heartbeat.setContainerPort(heartbeatPort);
            ports.add(heartbeat);
        }
        Container starrocks = new Container();
        starrocks.setName("starrocks");
        starrocks.setPorts(ports);
        Container sidecar = new Container();
        sidecar.setName("sidecar");
        PodSpec podSpec = new PodSpec();
        podSpec.setContainers(List.of(sidecar, starrocks));
        PodTemplateSpec template = new PodTemplateSpec();
        template.setSpec(podSpec);

        StatefulSetSpec spec = new StatefulSetSpec();
        spec.setServiceName(serviceName);
        spec.setReplicas(replicas);
        spec.setTemplate(template);
        StatefulSet statefulSet = new StatefulSet();
        statefulSet.setMetadata(metadata);
        statefulSet.setSpec(spec);
        return statefulSet;
    }

    private static Pod pod(String name, String ownerName, String ownerUid, String ownerKind,
            String ip, String deletionTimestamp) {
        OwnerReference owner = new OwnerReference();
        owner.setController(true);
        owner.setKind(ownerKind);
        owner.setName(ownerName);
        owner.setUid(ownerUid);
        ObjectMeta metadata = new ObjectMeta();
        metadata.setName(name);
        metadata.setOwnerReferences(List.of(owner));
        metadata.setDeletionTimestamp(deletionTimestamp);
        metadata.setLabels(Map.of("app", "starrocks", "component", "cn"));
        PodStatus status = new PodStatus();
        status.setPodIP(ip);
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
