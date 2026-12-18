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
import com.starrocks.membership.MemberInfo;
import com.starrocks.membership.MembershipContext;
import com.starrocks.membership.MembershipException;
import com.starrocks.membership.MembershipProvider;
import com.starrocks.membership.MembershipProviders;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerPort;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetList;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** Fabric8-backed, read-only Kubernetes desired-membership provider. */
public final class KubernetesMembershipProvider implements MembershipProvider {
    private static final Logger LOG = LogManager.getLogger(KubernetesMembershipProvider.class);
    private static final Path SERVICE_ACCOUNT_DIRECTORY =
            Paths.get("/var/run/secrets/kubernetes.io/serviceaccount");

    private final Path serviceAccountDirectory;
    private final List<SharedIndexInformer<?>> watches = new ArrayList<>();
    private MembershipContext ctx;
    private KubernetesClient client;
    private volatile Runnable changeListener;
    private String namespace;
    private volatile boolean started;
    private boolean closed;

    public KubernetesMembershipProvider() {
        this(null, SERVICE_ACCOUNT_DIRECTORY);
    }

    KubernetesMembershipProvider(KubernetesClient client, Path serviceAccountDirectory) {
        this.client = client;
        this.serviceAccountDirectory = serviceAccountDirectory;
    }

    @Override
    public String name() {
        return "kubernetes";
    }

    @Override
    public synchronized void start(MembershipContext ctx) throws MembershipException {
        if (closed) {
            throw new MembershipException("Kubernetes membership provider is closed");
        }
        if (started) {
            return;
        }
        if (ctx == null) {
            throw new MembershipException("Kubernetes membership provider requires a membership context");
        }
        validateConfig();
        validateContext(ctx);
        String resolvedNamespace = resolveNamespace();
        if (client == null) {
            client = createInClusterClient(resolvedNamespace);
        }
        this.ctx = ctx;
        this.namespace = resolvedNamespace;
        started = true;
        startWatches();
    }

    @Override
    public List<HostPort> seeds() throws MembershipException {
        if (Config.fe_membership_k8s_fe_sts.isBlank()) {
            return List.of();
        }
        return frontendHosts(readFrontendStatefulSet());
    }

    @Override
    public Optional<String> existingClusterId() throws MembershipException {
        if (Config.fe_membership_k8s_fe_sts.isBlank()) {
            return Optional.empty();
        }
        StatefulSet statefulSet = readFrontendStatefulSet();
        statefulSetName(statefulSet);
        ObjectMeta metadata = statefulSet.getMetadata();
        Map<String, String> annotations = metadata.getAnnotations();
        if (annotations == null) {
            return Optional.empty();
        }
        String clusterId = annotations.get(Config.fe_membership_k8s_cluster_id_annotation);
        if (clusterId == null) {
            return Optional.empty();
        }
        return Optional.of(requiredText(clusterId, "cluster id annotation"));
    }

    @Override
    public boolean isBootstrapCandidate() throws MembershipException {
        if (Config.fe_membership_k8s_fe_sts.isBlank()) {
            return false;
        }
        List<HostPort> seeds = seeds();
        return !seeds.isEmpty() && seeds.get(0).sameNode(requireContext().self());
    }

    @Override
    public void recordClusterId(String clusterId) {
        // The operator owns the FE StatefulSet annotation; this provider never mutates Kubernetes objects.
    }

    @Override
    public void announce(MemberInfo self) {
        // StatefulSet ordinals already describe the membership; there is no separate presence registration.
    }

    @Override
    public Optional<Set<FrontendSpec>> expectedFrontends() throws MembershipException {
        if (Config.fe_membership_k8s_fe_sts.isBlank()) {
            return Optional.empty();
        }
        Set<FrontendSpec> desired = new LinkedHashSet<>();
        for (HostPort host : frontendHosts(readFrontendStatefulSet())) {
            desired.add(new FrontendSpec(host, FrontendNodeType.FOLLOWER));
        }
        return Optional.of(desired);
    }

    @Override
    public boolean gatesFrontendJoins() {
        return !Config.fe_membership_k8s_fe_sts.isBlank();
    }

    @Override
    public Optional<Set<ComputeNodeSpec>> expectedComputeNodes() throws MembershipException {
        String selector = Config.fe_membership_k8s_cn_selector.trim();
        if (selector.isEmpty()) {
            return Optional.empty();
        }
        Map<String, StatefulSet> statefulSets = readComputeStatefulSets(selector);
        if (requireContext().useFqdn()) {
            return Optional.of(fqdnComputeNodes(statefulSets.values()));
        }
        PodList podList = call("list compute-node Pods",
                () -> client.pods().inNamespace(namespace).withLabelSelector(selector).list());
        if (podList == null || podList.getItems() == null) {
            throw malformed("Pod list items must not be null");
        }
        List<Pod> pods = podList.getItems();
        Set<ComputeNodeSpec> desired = ipComputeNodes(statefulSets, pods);
        if (desired.isEmpty() && !allSuspended(statefulSets.values())) {
            throw new MembershipException(
                    "Kubernetes returned no usable CN Pods although StatefulSet replicas are non-zero");
        }
        return Optional.of(desired);
    }

    @Override
    public synchronized void addChangeListener(Runnable onChange) {
        changeListener = onChange;
        if (started) {
            startWatches();
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        started = false;
        changeListener = null;
        closeWatches();
        if (client != null) {
            client.close();
        }
    }

    private void closeWatches() {
        for (SharedIndexInformer<?> watch : watches) {
            try {
                watch.close();
            } catch (RuntimeException e) {
                LOG.warn("cannot close Kubernetes membership informer", e);
            }
        }
        watches.clear();
    }

    private List<HostPort> frontendHosts(StatefulSet statefulSet) throws MembershipException {
        String name = statefulSetName(statefulSet);
        int replicas = replicas(statefulSet);
        int firstOrdinal = firstOrdinal(statefulSet, replicas);
        String serviceName = requiredText(statefulSet.getSpec().getServiceName(), "StatefulSet spec.serviceName");
        List<HostPort> hosts = new ArrayList<>(replicas);
        for (int index = 0; index < replicas; index++) {
            hosts.add(new HostPort(fqdn(name, firstOrdinal + index, serviceName), Config.edit_log_port));
        }
        return hosts;
    }

    private Set<ComputeNodeSpec> fqdnComputeNodes(Iterable<StatefulSet> statefulSets) throws MembershipException {
        Set<ComputeNodeSpec> desired = new LinkedHashSet<>();
        for (StatefulSet statefulSet : statefulSets) {
            String name = statefulSetName(statefulSet);
            int replicas = replicas(statefulSet);
            int firstOrdinal = firstOrdinal(statefulSet, replicas);
            String serviceName = requiredText(statefulSet.getSpec().getServiceName(), "StatefulSet spec.serviceName");
            int heartbeatPort = heartbeatPort(statefulSet);
            for (int index = 0; index < replicas; index++) {
                desired.add(new ComputeNodeSpec(
                        new HostPort(fqdn(name, firstOrdinal + index, serviceName), heartbeatPort)));
            }
        }
        return desired;
    }

    private Set<ComputeNodeSpec> ipComputeNodes(Map<String, StatefulSet> statefulSets, List<Pod> pods)
            throws MembershipException {
        Set<ComputeNodeSpec> desired = new LinkedHashSet<>();
        for (Pod pod : pods) {
            if (pod == null || pod.getMetadata() == null) {
                throw malformed("Pod list contains an item without metadata");
            }
            ObjectMeta metadata = pod.getMetadata();
            if (metadata.getDeletionTimestamp() != null) {
                continue;
            }
            OwnerReference owner = statefulSetOwner(pod);
            if (owner == null) {
                continue;
            }
            String ownerName = requiredText(owner.getName(), "StatefulSet owner name");
            StatefulSet statefulSet = statefulSets.get(ownerName);
            if (statefulSet == null) {
                continue;
            }
            String ownerUid = requiredText(owner.getUid(), "StatefulSet owner UID");
            String statefulSetUid = requiredText(statefulSet.getMetadata().getUid(), "StatefulSet metadata.uid");
            if (!ownerUid.equals(statefulSetUid)) {
                continue;
            }
            String ip = pod.getStatus() == null ? null : pod.getStatus().getPodIP();
            if (ip != null && !ip.trim().isEmpty()) {
                desired.add(new ComputeNodeSpec(new HostPort(ip.trim(), heartbeatPort(statefulSet))));
            }
        }
        return desired;
    }

    private Map<String, StatefulSet> readComputeStatefulSets(String selector) throws MembershipException {
        StatefulSetList statefulSetList = call("list compute-node StatefulSets",
                () -> client.apps().statefulSets().inNamespace(namespace).withLabelSelector(selector).list());
        if (statefulSetList == null || statefulSetList.getItems() == null || statefulSetList.getItems().isEmpty()) {
            throw malformed("no StatefulSets matched the CN selector");
        }
        List<StatefulSet> items = statefulSetList.getItems();
        Map<String, StatefulSet> result = new LinkedHashMap<>();
        for (StatefulSet statefulSet : items) {
            if (statefulSet == null) {
                throw malformed("StatefulSet list contains a null item");
            }
            String name = statefulSetName(statefulSet);
            replicas(statefulSet);
            if (result.put(name, statefulSet) != null) {
                throw malformed("duplicate StatefulSet in API response: " + name);
            }
        }
        return result;
    }

    private StatefulSet readFrontendStatefulSet() throws MembershipException {
        StatefulSet statefulSet = call("get the frontend StatefulSet",
                () -> client.apps().statefulSets().inNamespace(namespace)
                        .withName(Config.fe_membership_k8s_fe_sts.trim()).get());
        if (statefulSet == null) {
            throw new MembershipException("frontend StatefulSet not found: " + Config.fe_membership_k8s_fe_sts.trim());
        }
        return statefulSet;
    }

    private int heartbeatPort(StatefulSet statefulSet) throws MembershipException {
        if (statefulSet.getSpec() == null || statefulSet.getSpec().getTemplate() == null
                || statefulSet.getSpec().getTemplate().getSpec() == null
                || statefulSet.getSpec().getTemplate().getSpec().getContainers() == null
                || statefulSet.getSpec().getTemplate().getSpec().getContainers().isEmpty()) {
            throw malformed("StatefulSet pod template must contain containers");
        }
        for (Container container : statefulSet.getSpec().getTemplate().getSpec().getContainers()) {
            if (container == null) {
                throw malformed("StatefulSet pod template contains a null container");
            }
            List<ContainerPort> ports = container.getPorts();
            if (ports == null) {
                continue;
            }
            for (ContainerPort port : ports) {
                if (port == null) {
                    throw malformed("container ports contain a null item");
                }
                if ("heartbeat-port".equals(port.getName())) {
                    Integer value = port.getContainerPort();
                    if (value == null || value < 1 || value > 65535) {
                        throw malformed("heartbeat-port containerPort must be in 1..65535");
                    }
                    return value;
                }
            }
        }
        return Config.fe_membership_k8s_cn_heartbeat_port;
    }

    private static OwnerReference statefulSetOwner(Pod pod) throws MembershipException {
        if (pod.getMetadata().getOwnerReferences() == null) {
            return null;
        }
        for (OwnerReference owner : pod.getMetadata().getOwnerReferences()) {
            if (owner == null) {
                throw malformed("Pod metadata.ownerReferences contains a null item");
            }
            if (Boolean.TRUE.equals(owner.getController()) && "StatefulSet".equals(owner.getKind())) {
                return owner;
            }
        }
        return null;
    }

    private static int replicas(StatefulSet statefulSet) throws MembershipException {
        if (statefulSet.getSpec() == null || statefulSet.getSpec().getReplicas() == null
                || statefulSet.getSpec().getReplicas() < 0) {
            throw malformed("StatefulSet spec.replicas must be a non-negative integer");
        }
        return statefulSet.getSpec().getReplicas();
    }

    private static int firstOrdinal(StatefulSet statefulSet, int replicas) throws MembershipException {
        if (statefulSet.getSpec().getOrdinals() == null || statefulSet.getSpec().getOrdinals().getStart() == null) {
            return 0;
        }
        int start = statefulSet.getSpec().getOrdinals().getStart();
        if (start < 0) {
            throw malformed("StatefulSet spec.ordinals.start must be non-negative");
        }
        if (replicas > 0 && (long) start + replicas - 1 > Integer.MAX_VALUE) {
            throw malformed("StatefulSet ordinal range exceeds the integer limit");
        }
        return start;
    }

    private static String statefulSetName(StatefulSet statefulSet) throws MembershipException {
        if (statefulSet.getMetadata() == null) {
            throw malformed("StatefulSet metadata must be present");
        }
        return requiredText(statefulSet.getMetadata().getName(), "StatefulSet metadata.name");
    }

    private static String requiredText(String value, String description) throws MembershipException {
        if (value == null || value.trim().isEmpty()) {
            throw malformed(description + " must be a non-empty string");
        }
        return value.trim();
    }

    private static boolean allSuspended(Iterable<StatefulSet> statefulSets) throws MembershipException {
        for (StatefulSet statefulSet : statefulSets) {
            if (replicas(statefulSet) != 0) {
                return false;
            }
        }
        return true;
    }

    private KubernetesClient createInClusterClient(String namespace) throws MembershipException {
        io.fabric8.kubernetes.client.Config config = inClusterConfig(System.getenv(), serviceAccountDirectory,
                namespace, Config.fe_membership_k8s_api_timeout_ms);
        try {
            return new KubernetesClientBuilder().withConfig(config).build();
        } catch (KubernetesClientException | IllegalArgumentException e) {
            throw new MembershipException("cannot initialize the Fabric8 Kubernetes client", e);
        }
    }

    static io.fabric8.kubernetes.client.Config inClusterConfig(Map<String, String> environment,
            Path serviceAccountDirectory, String namespace, int timeoutMs) throws MembershipException {
        String host = requiredEnvironment(environment, "KUBERNETES_SERVICE_HOST");
        String portValue = requiredEnvironment(environment, "KUBERNETES_SERVICE_PORT");
        int port;
        try {
            port = Integer.parseInt(portValue);
        } catch (NumberFormatException e) {
            throw new MembershipException("KUBERNETES_SERVICE_PORT is not a number: " + portValue, e);
        }
        if (port < 1 || port > 65535) {
            throw new MembershipException("KUBERNETES_SERVICE_PORT is outside 1..65535: " + port);
        }
        Path tokenFile = serviceAccountDirectory.resolve("token");
        Path caFile = serviceAccountDirectory.resolve("ca.crt");
        requireReadableFile(tokenFile, "token");
        requireReadableFile(caFile, "CA");
        try {
            readToken(tokenFile);
            URI masterUrl = new URI("https", null, host, port, null, null, null);
            return new ConfigBuilder(io.fabric8.kubernetes.client.Config.empty())
                    .withMasterUrl(masterUrl.toString())
                    .withNamespace(namespace)
                    .withCaCertFile(caFile.toString())
                    .withOauthTokenProvider(() -> readToken(tokenFile))
                    .withNoProxy(host)
                    .withConnectionTimeout(timeoutMs)
                    .withRequestTimeout(timeoutMs)
                    .build();
        } catch (URISyntaxException | UncheckedIOException | IllegalArgumentException e) {
            throw new MembershipException("invalid in-cluster Kubernetes service account configuration", e);
        }
    }

    private static String readToken(Path tokenFile) {
        try {
            String token = Files.readString(tokenFile).trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("Kubernetes service account token is empty: " + tokenFile);
            }
            return token;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read Kubernetes service account token: " + tokenFile, e);
        }
    }

    private static void requireReadableFile(Path path, String kind) throws MembershipException {
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new MembershipException("Kubernetes service account " + kind + " file is not readable: " + path);
        }
    }

    private static String requiredEnvironment(Map<String, String> environment, String name)
            throws MembershipException {
        String value = environment.getOrDefault(name, "").trim();
        if (value.isEmpty()) {
            throw new MembershipException(name + " is required for the Fabric8 Kubernetes membership provider");
        }
        return value;
    }

    private String resolveNamespace() throws MembershipException {
        String configured = Config.fe_membership_k8s_namespace.trim();
        if (!configured.isEmpty()) {
            return configured;
        }
        Path namespaceFile = serviceAccountDirectory.resolve("namespace");
        if (!Files.isRegularFile(namespaceFile) || !Files.isReadable(namespaceFile)) {
            throw new MembershipException("Kubernetes service account namespace file is not readable: " + namespaceFile);
        }
        try {
            return requiredText(Files.readString(namespaceFile), "Kubernetes service account namespace");
        } catch (IOException e) {
            throw new MembershipException("cannot read Kubernetes service account namespace: " + namespaceFile, e);
        }
    }

    private void startWatches() {
        if (!started || !Config.fe_membership_k8s_watch_enabled || changeListener == null || !watches.isEmpty()) {
            return;
        }
        boolean podWatch = false;
        try {
            String frontend = Config.fe_membership_k8s_fe_sts.trim();
            if (!frontend.isEmpty()) {
                watches.add(client.apps().statefulSets().inNamespace(namespace).withName(frontend)
                        .inform(triggeringHandler()));
            }
            String selector = Config.fe_membership_k8s_cn_selector.trim();
            if (!selector.isEmpty()) {
                watches.add(client.apps().statefulSets().inNamespace(namespace).withLabelSelector(selector)
                        .inform(triggeringHandler()));
                if (!ctx.useFqdn()) {
                    watches.add(client.pods().inNamespace(namespace).withLabelSelector(selector)
                            .inform(triggeringHandler()));
                    podWatch = true;
                }
            }
        } catch (RuntimeException e) {
            closeWatches();
            LOG.warn("cannot start Kubernetes membership informers; continuing with polling only", e);
            return;
        }
        if (!watches.isEmpty()) {
            LOG.info("Kubernetes membership informers started namespace={} feSts={} cnSelector={} mode={} "
                            + "watches={} pods={} pollingIntervalSeconds={}",
                    namespace, Config.fe_membership_k8s_fe_sts.trim(), Config.fe_membership_k8s_cn_selector.trim(),
                    ctx.useFqdn() ? "FQDN" : "IP", watches.size(), podWatch,
                    Config.fe_membership_reconcile_interval_seconds);
        }
    }

    private <T> ResourceEventHandler<T> triggeringHandler() {
        return new ResourceEventHandler<>() {
            @Override
            public void onAdd(T resource) {
                notifyChangeListener();
            }

            @Override
            public void onUpdate(T oldResource, T newResource) {
                notifyChangeListener();
            }

            @Override
            public void onDelete(T resource, boolean deletedFinalStateUnknown) {
                notifyChangeListener();
            }
        };
    }

    private void notifyChangeListener() {
        Runnable listener = changeListener;
        if (listener == null) {
            return;
        }
        try {
            listener.run();
        } catch (RuntimeException e) {
            LOG.warn("Kubernetes membership change listener failed", e);
        }
    }

    private <T> T call(String operation, Supplier<T> call) throws MembershipException {
        ensureStarted();
        try {
            return call.get();
        } catch (KubernetesClientException | IllegalArgumentException | UncheckedIOException e) {
            throw new MembershipException("Kubernetes API failed to " + operation, e);
        }
    }

    private MembershipContext requireContext() throws MembershipException {
        ensureStarted();
        return ctx;
    }

    private void ensureStarted() throws MembershipException {
        if (!started) {
            throw new MembershipException("Kubernetes membership provider is not started");
        }
    }

    private static void validateContext(MembershipContext ctx) throws MembershipException {
        if (Config.fe_membership_k8s_fe_sts.isBlank()) {
            if (MembershipProviders.isInitialStateNew()) {
                throw new MembershipException("fe_membership_k8s_fe_sts is required when fe_cluster_initial_state=new");
            }
            return;
        }
        if (ctx.desiredRole() != FrontendNodeType.FOLLOWER) {
            throw new MembershipException("Kubernetes FE StatefulSet membership supports only FOLLOWER, got "
                    + ctx.desiredRole());
        }
    }

    private static void validateConfig() throws MembershipException {
        if (Config.fe_membership_k8s_cluster_domain.isBlank()) {
            throw new MembershipException("fe_membership_k8s_cluster_domain must not be blank");
        }
        if (Config.fe_membership_k8s_cn_heartbeat_port < 1 || Config.fe_membership_k8s_cn_heartbeat_port > 65535) {
            throw new MembershipException("fe_membership_k8s_cn_heartbeat_port must be in 1..65535");
        }
        if (Config.fe_membership_k8s_cluster_id_annotation.isBlank()) {
            throw new MembershipException("fe_membership_k8s_cluster_id_annotation must not be blank");
        }
        if (Config.fe_membership_k8s_api_timeout_ms <= 0) {
            throw new MembershipException("fe_membership_k8s_api_timeout_ms must be positive");
        }
    }

    private String fqdn(String statefulSet, int ordinal, String serviceName) {
        return statefulSet + "-" + ordinal + "." + serviceName + "." + namespace + ".svc."
                + Config.fe_membership_k8s_cluster_domain.trim();
    }

    private static MembershipException malformed(String message) {
        return new MembershipException("malformed Kubernetes API response: " + message);
    }
}
