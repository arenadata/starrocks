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

package com.starrocks.membership;

import com.google.common.annotations.VisibleForTesting;
import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.common.util.FrontendDaemon;
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.NodeMgr;
import com.starrocks.system.ComputeNode;
import com.starrocks.system.Frontend;
import com.starrocks.system.SystemInfoService;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Leader-side daemon that converges the registered membership towards what the provider desires:
 * registers desired CNs that are missing, and drops FEs and CNs that are not desired once they have been
 * dead for the grace period. Live nodes are never dropped, and at most one frontend and one compute node
 * are dropped per round.
 */
public class MembershipReconciler extends FrontendDaemon {
    private static final Logger LOG = LogManager.getLogger(MembershipReconciler.class);

    private final MembershipProvider provider;
    private final NodeMgr nodeMgr;
    private final SystemInfoService systemInfo;
    private final LongSupplier clock;
    private final Object reconcileMonitor = new Object();
    private final Map<HostPort, DropGrace> frontendDeadSince = new HashMap<>();
    private final Map<HostPort, DropGrace> computeNodeDeadSince = new HashMap<>();
    private boolean reconcilePending;

    private record DropGrace(String registrationId, long aliveGeneration, long since, long retryAfter) {
    }

    private record FrontendDropCandidate(HostPort node, String nodeName, FrontendNodeType role,
                                         long aliveGeneration) {
    }

    private record ComputeNodeDropCandidate(HostPort node, long id, long aliveGeneration) {
    }

    public MembershipReconciler(MembershipProvider provider, NodeMgr nodeMgr, SystemInfoService systemInfo,
                                LongSupplier clock) {
        super("membership reconciler", Config.fe_membership_reconcile_interval_seconds * 1000L);
        this.provider = provider;
        this.nodeMgr = nodeMgr;
        this.systemInfo = systemInfo;
        this.clock = clock;
    }

    public static MembershipReconciler forCurrentState(MembershipProvider provider) {
        NodeMgr nodeMgr = GlobalStateMgr.getCurrentState().getNodeMgr();
        return new MembershipReconciler(provider, nodeMgr, nodeMgr.getClusterInfo(),
                () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }

    @Override
    protected void runAfterCatalogReady() {
        setInterval(Config.fe_membership_reconcile_interval_seconds * 1000L);
        if (!GlobalStateMgr.getCurrentState().isLeader()) {
            return;
        }
        reconcile();
    }

    @VisibleForTesting
    void reconcile() {
        try {
            reconcileFrontends();
        } catch (Exception e) {
            LOG.warn("frontend membership reconciliation failed", e);
        }
        try {
            reconcileComputeNodes();
        } catch (Exception e) {
            LOG.warn("compute node membership reconciliation failed", e);
        }
    }

    /**
     * Requests one additional reconcile without interrupting a cycle that is already running. Notifications
     * received while a request is pending coalesce into that request.
     */
    void trigger() {
        synchronized (reconcileMonitor) {
            reconcilePending = true;
            reconcileMonitor.notifyAll();
        }
    }

    @Override
    protected void waitForNextCycle(long intervalMs) throws InterruptedException {
        synchronized (reconcileMonitor) {
            if (!reconcilePending && intervalMs > 0) {
                reconcileMonitor.wait(intervalMs);
            }
            reconcilePending = false;
        }
    }

    @VisibleForTesting
    void reconcileFrontends() throws MembershipException {
        if (!Config.fe_membership_auto_drop_fe) {
            frontendDeadSince.clear();
            return;
        }
        Optional<Set<FrontendSpec>> expected = provider.expectedFrontends();
        if (expected.isEmpty()) {
            return;
        }
        if (expected.get().isEmpty()) {
            LOG.warn("desired frontend set is empty, no frontend is dropped until the provider lists any");
            return;
        }
        Map<HostPort, FrontendSpec> desired = new HashMap<>();
        expected.get().forEach(spec -> desired.put(spec.hostPort(), spec));
        HostPort self = HostPort.of(nodeMgr.getSelfNode());
        Set<HostPort> present = new HashSet<>();
        FrontendDropCandidate dropCandidate = null;

        for (Frontend fe : nodeMgr.getAllFrontends()) {
            if (fe.getEditLogPort() <= 0) {
                continue;
            }
            HostPort node = new HostPort(fe.getHost(), fe.getEditLogPort());
            present.add(node);
            if (node.sameNode(self)) {
                continue;
            }
            FrontendSpec spec = find(desired, node);
            if (spec != null) {
                frontendDeadSince.remove(node);
                if (spec.role() != fe.getRole()) {
                    LOG.warn("frontend {} is registered as {} but desired as {}; change the role by dropping "
                            + "and re-adding it", node, fe.getRole(), spec.role());
                }
                continue;
            }
            FrontendDropCandidate candidate = new FrontendDropCandidate(
                    node, fe.getNodeName(), fe.getRole(), fe.getAliveGeneration());
            boolean ready = readyToDrop(frontendDeadSince, node, candidate.nodeName(),
                    candidate.aliveGeneration(), fe.isAlive(), "frontend");
            if (dropCandidate == null && ready) {
                dropCandidate = candidate;
            }
        }
        frontendDeadSince.keySet().retainAll(present);
        if (dropCandidate == null) {
            return;
        }

        dropFrontendGuarded(dropCandidate);
    }

    @VisibleForTesting
    void reconcileComputeNodes() throws MembershipException {
        if (!Config.fe_membership_auto_drop_cn) {
            computeNodeDeadSince.clear();
        }
        if (!Config.fe_membership_auto_add_cn && !Config.fe_membership_auto_drop_cn) {
            return;
        }
        Optional<Set<ComputeNodeSpec>> expected = provider.expectedComputeNodes();
        if (expected.isEmpty()) {
            return;
        }
        Map<HostPort, ComputeNodeSpec> desired = new HashMap<>();
        expected.get().forEach(spec -> desired.put(spec.hostPort(), spec));
        List<ComputeNode> current = systemInfo.getComputeNodes();

        if (Config.fe_membership_auto_add_cn) {
            synchronized (systemInfo) {
                for (ComputeNodeSpec spec : expected.get()) {
                    boolean registered = current.stream()
                            .filter(cn -> cn.getHeartbeatPort() > 0)
                            .anyMatch(cn -> new HostPort(cn.getHost(), cn.getHeartbeatPort()).sameNode(spec.hostPort()));
                    if (registered) {
                        continue;
                    }
                    try {
                        systemInfo.checkSameNodeExist(spec.hostPort().host(), spec.hostPort().port());
                        systemInfo.addComputeNode(spec.hostPort().host(), spec.hostPort().port(), spec.warehouse(),
                                spec.cnGroup());
                        LOG.info("added compute node {} from the desired membership", spec);
                    } catch (DdlException e) {
                        LOG.warn("failed to add compute node {}: {}", spec, e.getMessage());
                    }
                }
            }
        }

        if (!Config.fe_membership_auto_drop_cn) {
            return;
        }
        Set<HostPort> present = new HashSet<>();
        ComputeNodeDropCandidate dropCandidate = null;
        for (ComputeNode cn : current) {
            if (cn.getHeartbeatPort() <= 0) {
                continue;
            }
            HostPort node = new HostPort(cn.getHost(), cn.getHeartbeatPort());
            present.add(node);
            if (find(desired, node) != null) {
                computeNodeDeadSince.remove(node);
                continue;
            }
            ComputeNodeDropCandidate candidate =
                    new ComputeNodeDropCandidate(node, cn.getId(), cn.getAliveGeneration());
            boolean ready = readyToDrop(computeNodeDeadSince, node, Long.toString(candidate.id()),
                    candidate.aliveGeneration(), cn.isAlive(), "compute node");
            if (dropCandidate == null && ready) {
                dropCandidate = candidate;
            }
        }
        computeNodeDeadSince.keySet().retainAll(present);
        if (dropCandidate == null) {
            return;
        }

        dropComputeNodeGuarded(dropCandidate);
    }

    private void dropFrontendGuarded(FrontendDropCandidate candidate) {
        HostPort node = candidate.node();
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        if (!globalStateMgr.tryLock(false)) {
            LOG.warn("globalStateMgr lock is busy, dropping frontend {} is postponed to the next round", node);
            return;
        }
        try {
            Frontend current = nodeMgr.unprotectCheckFeExist(node.host(), node.port());
            if (current == null || !current.getNodeName().equals(candidate.nodeName())) {
                frontendDeadSince.remove(node);
                LOG.info("frontend {} registration changed before drop, resetting its grace period", node);
                return;
            }
            if (current.isAlive() || current.getAliveGeneration() != candidate.aliveGeneration()) {
                frontendDeadSince.remove(node);
                LOG.info("frontend {} liveness changed before drop, resetting its grace period", node);
                return;
            }
            nodeMgr.dropFrontend(candidate.role(), node.host(), node.port());
            frontendDeadSince.remove(node);
            LOG.info("dropped frontend {} ({}): not desired and dead beyond the grace period",
                    node, candidate.role());
        } catch (DdlException e) {
            backoffDrop(frontendDeadSince, node, candidate.nodeName(), candidate.aliveGeneration());
            LOG.warn("failed to drop frontend {}: {}", node, e.getMessage());
        } finally {
            globalStateMgr.unlock();
        }
    }

    private void dropComputeNodeGuarded(ComputeNodeDropCandidate candidate) {
        HostPort node = candidate.node();
        try {
            boolean dropped = systemInfo.dropComputeNodeIfMatches(
                    candidate.id(), candidate.aliveGeneration(), node.host(), node.port());
            if (!dropped) {
                computeNodeDeadSince.remove(node);
                LOG.info("compute node {} registration or liveness changed before drop, resetting its grace period",
                        node);
                return;
            }
            computeNodeDeadSince.remove(node);
            LOG.info("dropped compute node {}: not desired and dead beyond the grace period", node);
        } catch (DdlException e) {
            backoffDrop(computeNodeDeadSince, node, Long.toString(candidate.id()), candidate.aliveGeneration());
            LOG.warn("failed to drop compute node {}: {}", node, e.getMessage());
        }
    }

    private void backoffDrop(Map<HostPort, DropGrace> deadSince, HostPort node,
                             String registrationId, long aliveGeneration) {
        DropGrace grace = deadSince.get(node);
        if (grace == null || !grace.registrationId().equals(registrationId)
                || grace.aliveGeneration() != aliveGeneration) {
            return;
        }
        long delayMs = Math.max(1000L, Config.fe_membership_reconcile_interval_seconds * 1000L);
        deadSince.put(node, new DropGrace(registrationId, aliveGeneration, grace.since(),
                clock.getAsLong() + delayMs));
    }

    /**
     * Tracks the first local observation of an undesired dead registration. A local recovery between
     * reconcile rounds changes the alive generation and starts a fresh grace period.
     */
    private boolean readyToDrop(Map<HostPort, DropGrace> deadSince, HostPort node, String registrationId,
                                long aliveGeneration, boolean alive, String kind) {
        long now = clock.getAsLong();
        if (alive) {
            deadSince.remove(node);
            LOG.info("{} {} is not desired but alive, keeping it", kind, node);
            return false;
        }
        DropGrace grace = deadSince.get(node);
        if (grace == null || !grace.registrationId().equals(registrationId)
                || grace.aliveGeneration() != aliveGeneration) {
            grace = new DropGrace(registrationId, aliveGeneration, now, 0);
            deadSince.put(node, grace);
            LOG.info("{} {} registration {} is not desired and dead; starting {} ms drop grace",
                    kind, node, registrationId, Config.fe_membership_drop_grace_seconds * 1000L);
        }
        long graceMs = Config.fe_membership_drop_grace_seconds * 1000L;
        long elapsedMs = now - grace.since();
        if (elapsedMs < graceMs) {
            LOG.debug("{} {} is not desired and dead for {} ms, dropping after {} ms",
                    kind, node, elapsedMs, graceMs);
            return false;
        }
        if (now < grace.retryAfter()) {
            LOG.debug("{} {} drop is in per-node backoff for another {} ms",
                    kind, node, grace.retryAfter() - now);
            return false;
        }
        return true;
    }

    private static <T> T find(Map<HostPort, T> desired, HostPort node) {
        T exact = desired.get(node);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<HostPort, T> entry : desired.entrySet()) {
            if (entry.getKey().sameNode(node)) {
                return entry.getValue();
            }
        }
        return null;
    }
}
