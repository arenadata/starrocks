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

import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.ha.HAProtocol;
import com.starrocks.leader.CheckpointController;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.NodeMgr;
import com.starrocks.system.BackendHbResponse;
import com.starrocks.system.ComputeNode;
import com.starrocks.system.Frontend;
import com.starrocks.system.FrontendHbResponse;
import com.starrocks.system.SystemInfoService;
import com.starrocks.thrift.TStatusCode;
import com.starrocks.utframe.UtFrameUtils;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public class MembershipReconcilerTest {
    private static final HostPort SELF = new HostPort("192.168.8.1", 9010);
    private static final long GRACE_MS = 600_000L;

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
    private HAProtocol previousHaProtocol;
    private CheckpointController previousController;

    private static class LeaderNodeMgr extends NodeMgr {
        LeaderNodeMgr() {
            super(FrontendNodeType.LEADER, "leader", SELF.toPair());
        }
    }

    private static class OrderedLeaderNodeMgr extends LeaderNodeMgr {
        @Override
        public List<Frontend> getAllFrontends() {
            return super.getAllFrontends().stream()
                    .sorted(Comparator.comparing(Frontend::getHost))
                    .toList();
        }
    }

    private static class FailingDropNodeMgr extends OrderedLeaderNodeMgr {
        private String failingHost;
        private int failingDropCalls;

        @Override
        public void dropFrontend(FrontendNodeType role, String host, int port) throws DdlException {
            if (host.equals(failingHost)) {
                failingDropCalls++;
                throw new DdlException("persistent frontend drop failure");
            }
            super.dropFrontend(role, host, port);
        }
    }

    private static class RelookupNodeMgr extends LeaderNodeMgr {
        private Runnable beforeAddressLookup;

        @Override
        public Frontend unprotectCheckFeExist(String host, int port) {
            Runnable action = beforeAddressLookup;
            beforeAddressLookup = null;
            if (action != null) {
                action.run();
            }
            return super.unprotectCheckFeExist(host, port);
        }
    }

    private static class FailingDropSystemInfo extends RelookupSystemInfo {
        private String failingHost;
        private int failingDropCalls;

        @Override
        public List<ComputeNode> getComputeNodes() {
            return super.getComputeNodes().stream()
                    .sorted(Comparator.comparing(ComputeNode::getHost))
                    .toList();
        }

        @Override
        public void dropComputeNode(String host, int heartbeatPort, String warehouse, String cnGroupName)
                throws DdlException {
            if (host.equals(failingHost)) {
                failingDropCalls++;
                throw new DdlException("persistent compute node drop failure");
            }
            super.dropComputeNode(host, heartbeatPort, warehouse, cnGroupName);
        }
    }

    private static class BlockingDropSystemInfo extends SystemInfoService {
        private final CountDownLatch dropEntered = new CountDownLatch(1);
        private final CountDownLatch releaseDrop = new CountDownLatch(1);

        @Override
        public synchronized void dropComputeNode(String host, int heartbeatPort, String warehouse, String cnGroupName)
                throws DdlException {
            dropEntered.countDown();
            try {
                if (!releaseDrop.await(5, TimeUnit.SECONDS)) {
                    throw new DdlException("timed out waiting for the test drop");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DdlException("interrupted test drop", e);
            }
            super.dropComputeNode(host, heartbeatPort, warehouse, cnGroupName);
        }
    }

    private static class RelookupSystemInfo extends SystemInfoService {
        private Runnable beforeAddressLookup;

        @Override
        public ComputeNode getComputeNodeWithHeartbeatPort(String host, int heartbeatPort) {
            Runnable action = beforeAddressLookup;
            beforeAddressLookup = null;
            if (action != null) {
                action.run();
            }
            return super.getComputeNodeWithHeartbeatPort(host, heartbeatPort);
        }
    }

    private static class SignalingFrontend extends Frontend {
        private CountDownLatch aliveObserved;

        private SignalingFrontend(FrontendNodeType role, String nodeName, String host, int editLogPort) {
            super(role, nodeName, host, editLogPort);
        }

        @Override
        public boolean isAlive() {
            CountDownLatch latch = aliveObserved;
            if (latch != null) {
                latch.countDown();
            }
            return super.isAlive();
        }
    }

    private static class NoopHAProtocol implements HAProtocol {
        @Override
        public boolean fencing() {
            return true;
        }

        @Override
        public InetSocketAddress getLeader() {
            return null;
        }

        @Override
        public String getLeaderNodeName() {
            return null;
        }

        @Override
        public List<InetSocketAddress> getObserverNodes() {
            return List.of();
        }

        @Override
        public List<InetSocketAddress> getElectableNodes(boolean leaderIncluded) {
            return List.of();
        }

        @Override
        public boolean removeElectableNode(String nodeName) {
            return true;
        }

        @Override
        public long getLatestEpoch() {
            return 0;
        }

        @Override
        public void removeUnstableNode(String nodeName, int currentFollowerCnt) {
        }
    }

    @BeforeAll
    public static void setUpClass() {
        UtFrameUtils.setUpForPersistTest();
        GlobalStateMgr.getCurrentState().initDefaultWarehouse();
    }

    @BeforeEach
    public void setUp() {
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        previousHaProtocol = globalStateMgr.getHaProtocol();
        previousController = globalStateMgr.getCheckpointController();
        globalStateMgr.setHaProtocol(new NoopHAProtocol());
        // dropFrontendHook() cancels the checkpoint of the dropped node
        globalStateMgr.setCheckpointController(
                new CheckpointController("membership_test_checkpoint_controller", globalStateMgr.getJournal(), ""));
        Config.fe_membership_auto_drop_fe = true;
        Config.fe_membership_auto_add_cn = true;
        Config.fe_membership_auto_drop_cn = true;
        Config.fe_membership_drop_grace_seconds = (int) (GRACE_MS / 1000);
    }

    @AfterEach
    public void tearDown() {
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        globalStateMgr.setHaProtocol(previousHaProtocol);
        globalStateMgr.setCheckpointController(previousController);
        Config.fe_membership_auto_drop_fe = false;
        Config.fe_membership_auto_add_cn = true;
        Config.fe_membership_auto_drop_cn = false;
        Config.fe_membership_drop_grace_seconds = 600;
    }

    private MembershipReconciler reconciler(FakeMembershipProvider provider, NodeMgr nodeMgr,
                                            SystemInfoService systemInfo) {
        return new MembershipReconciler(provider, nodeMgr, systemInfo, now::get);
    }

    private static NodeMgr clusterOfThree() {
        NodeMgr nodeMgr = new LeaderNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "fe2", "192.168.8.2", 9010));
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.OBSERVER, "fe3", "192.168.8.3", 9010));
        return nodeMgr;
    }

    private static Frontend fe(NodeMgr nodeMgr, String host) {
        return nodeMgr.checkFeExist(host, 9010);
    }

    private static ComputeNode addComputeNode(SystemInfoService systemInfo, HostPort address, long id) {
        ComputeNode cn = new ComputeNode(id, address.host(), address.port());
        systemInfo.addComputeNode(cn);
        return cn;
    }

    private static BackendHbResponse computeHeartbeat(ComputeNode cn, long timestamp) {
        return new BackendHbResponse(cn.getId(), cn.getBePort(), cn.getHttpPort(), cn.getBrpcPort(),
                cn.getStarletPort(), timestamp, cn.getVersion(), cn.getCpuCores(), 0);
    }

    private static FrontendHbResponse frontendHeartbeat(Frontend frontend, long timestamp) {
        return new FrontendHbResponse(frontend.getNodeName(), 9030, 9020, 1, timestamp,
                timestamp, "test", 0.5f, 1, null);
    }

    @Test
    public void testDropsUndesiredDeadFrontendAfterGrace() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("192.168.8.2", 9010), FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        // desired but dead, and undesired but alive: both stay
        fe(nodeMgr, "192.168.8.2").setAlive(false);
        fe(nodeMgr, "192.168.8.3").setAlive(true);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());

        // undesired and dead: dropped once the grace period has passed
        fe(nodeMgr, "192.168.8.3").setAlive(false);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());
        now.addAndGet(GRACE_MS - 1000);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());
        now.addAndGet(2000);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, "192.168.8.3"));
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.2"));
        Assertions.assertNotNull(fe(nodeMgr, SELF.host()));
    }

    @Test
    public void testNothingDroppedWithoutDesiredSetOrFlag() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        fe(nodeMgr, "192.168.8.2").setAlive(false);
        fe(nodeMgr, "192.168.8.3").setAlive(false);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        provider.expectedFrontends = Optional.empty();
        now.addAndGet(2 * GRACE_MS);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());

        provider.expectedFrontends = Optional.of(Set.of());
        Config.fe_membership_auto_drop_fe = false;
        now.addAndGet(2 * GRACE_MS);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());
    }

    @Test
    public void testEmptyDesiredSetDropsNothing() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        fe(nodeMgr, "192.168.8.2").setAlive(false);
        fe(nodeMgr, "192.168.8.3").setAlive(false);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(2 * GRACE_MS);
        reconciler.reconcileFrontends();
        reconciler.reconcileFrontends();
        Assertions.assertEquals(3, nodeMgr.getAllFrontends().size());
    }

    @Test
    public void testSelfIsNeverDroppedAndOneDropPerRound() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        fe(nodeMgr, SELF.host()).setAlive(false);
        fe(nodeMgr, "192.168.8.2").setAlive(false);
        fe(nodeMgr, "192.168.8.3").setAlive(false);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS + 1000);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(2, nodeMgr.getAllFrontends().size());
        reconciler.reconcileFrontends();
        Assertions.assertEquals(1, nodeMgr.getAllFrontends().size());
        Assertions.assertNotNull(fe(nodeMgr, SELF.host()));
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, SELF.host()));
    }

    @Test
    public void testAddsAndDropsComputeNodes() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        FakeMembershipProvider provider = new FakeMembershipProvider();
        HostPort cnAddress = new HostPort("192.168.8.11", 9050);
        provider.expectedComputeNodes = Optional.of(Set.of(new ComputeNodeSpec(cnAddress)));
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        ComputeNode cn = systemInfo.getComputeNodeWithHeartbeatPort(cnAddress.host(), cnAddress.port());
        Assertions.assertNotNull(cn);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());

        // undesired but alive: kept
        provider.expectedComputeNodes = Optional.of(Set.of());
        cn.setAlive(true);
        now.addAndGet(2 * GRACE_MS);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());

        // undesired and dead: dropped after the grace period
        cn.setAlive(false);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(GRACE_MS + 1000);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());

        // auto add switched off: the desired node is not registered again
        provider.expectedComputeNodes = Optional.of(Set.of(new ComputeNodeSpec(cnAddress)));
        Config.fe_membership_auto_add_cn = false;
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testComputeNodeAddProceedsUnderGlobalLock() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of(new ComputeNodeSpec(new HostPort("192.168.8.12", 9050))));
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        long previousTimeoutMs = Config.catalog_try_lock_timeout_ms;
        Config.catalog_try_lock_timeout_ms = 100;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            globalStateMgr.tryLock(true);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                globalStateMgr.unlock();
            }
        });
        holder.setDaemon(true);
        holder.start();
        Assertions.assertTrue(held.await(10, TimeUnit.SECONDS));

        try {
            reconciler.reconcileComputeNodes();
            Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        } finally {
            release.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(10));
            Config.catalog_try_lock_timeout_ms = previousTimeoutMs;
        }
    }

    @Test
    public void testFrontendGraceIgnoresReplayedHeartbeatTimestamp() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        Frontend frontend = fe(nodeMgr, "192.168.8.3");
        frontend.handleHbResponse(frontendHeartbeat(frontend, now.get() - 10 * GRACE_MS), true);
        frontend.setAlive(false);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(new HostPort("192.168.8.2", 9010), FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.3"));
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.3"));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, "192.168.8.3"));
    }

    @Test
    public void testComputeGraceIgnoresReplayedHeartbeatTimestamp() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        HostPort address = new HostPort("192.168.8.21", 9050);
        ComputeNode cn = addComputeNode(systemInfo, address, 101);
        cn.setLastUpdateMs(now.get() - 10 * GRACE_MS);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testComputeGraceRestartsAfterRecoveryBetweenRounds() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        HostPort address = new HostPort("192.168.8.22", 9050);
        ComputeNode cn = addComputeNode(systemInfo, address, 102);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        long started = now.get();

        reconciler.reconcileComputeNodes();
        now.set(started + 60_000);
        BackendHbResponse recovery = new BackendHbResponse(cn.getId(), cn.getBePort(), cn.getHttpPort(),
                cn.getBrpcPort(), cn.getStarletPort(), now.get(), cn.getVersion(), cn.getCpuCores(), 0);
        cn.handleHbResponse(recovery, false);
        cn.setAlive(false);
        now.set(started + 90_000);
        reconciler.reconcileComputeNodes();

        now.set(started + GRACE_MS);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.set(started + 90_000 + GRACE_MS);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testComputeGraceIsBoundToRegistrationId() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        HostPort address = new HostPort("192.168.8.23", 9050);
        addComputeNode(systemInfo, address, 101);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS - 10_000);
        systemInfo.replayDropComputeNode(101);
        addComputeNode(systemInfo, address, 202);
        now.addAndGet(10_000);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(202, systemInfo.getComputeNodes().get(0).getId());

        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(202, systemInfo.getComputeNodes().get(0).getId());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testAllFrontendGraceStatesAreUpdatedBeforeDrop() throws Exception {
        NodeMgr nodeMgr = new OrderedLeaderNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "fe2", "192.168.8.2", 9010));
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "fe3", "192.168.8.3", 9010));
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(new HostPort("192.168.8.3", 9010), FrontendNodeType.FOLLOWER)));
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, "192.168.8.2"));
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.3"));

        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.3"));
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, "192.168.8.3"));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, "192.168.8.3"));
    }

    @Test
    public void testEveryLeaderGetsAFullComputeGracePeriod() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        HostPort address = new HostPort("192.168.8.24", 9050);
        ComputeNode cn = addComputeNode(systemInfo, address, 103);
        cn.setLastUpdateMs(now.get() - 10 * GRACE_MS);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        long started = now.get();

        reconciler(provider, new LeaderNodeMgr(), systemInfo).reconcileComputeNodes();
        now.set(started + 70_000);
        reconciler(provider, new LeaderNodeMgr(), systemInfo).reconcileComputeNodes();
        now.set(started + 150_000);
        MembershipReconciler leaderC = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        leaderC.reconcileComputeNodes();
        now.set(started + 150_000 + GRACE_MS - 1);
        leaderC.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(1);
        leaderC.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testComputeDropRechecksRegistrationId() throws Exception {
        RelookupSystemInfo systemInfo = new RelookupSystemInfo();
        HostPort address = new HostPort("192.168.8.31", 9050);
        addComputeNode(systemInfo, address, 101);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        systemInfo.beforeAddressLookup = () -> {
            systemInfo.replayDropComputeNode(101);
            addComputeNode(systemInfo, address, 202);
        };
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(202, systemInfo.getComputeNodes().get(0).getId());

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(202, systemInfo.getComputeNodes().get(0).getId());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testComputeDropRechecksLiveness() throws Exception {
        RelookupSystemInfo systemInfo = new RelookupSystemInfo();
        HostPort address = new HostPort("192.168.8.32", 9050);
        ComputeNode cn = addComputeNode(systemInfo, address, 102);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        systemInfo.beforeAddressLookup = () -> cn.setAlive(true);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(cn.isAlive());
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());

        cn.setAlive(false);
        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testFrontendDropRechecksNodeName() throws Exception {
        RelookupNodeMgr nodeMgr = new RelookupNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        HostPort address = new HostPort("192.168.8.33", 9010);
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "old", address.host(), address.port()));
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);
        nodeMgr.beforeAddressLookup = () -> {
            Frontend current = nodeMgr.unprotectCheckFeExist(address.host(), address.port());
            nodeMgr.replayDropFrontend(current);
            nodeMgr.replayAddFrontend(
                    new Frontend(FrontendNodeType.FOLLOWER, "replacement", address.host(), address.port()));
        };
        reconciler.reconcileFrontends();
        Assertions.assertEquals("replacement", fe(nodeMgr, address.host()).getNodeName());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, address.host()));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, address.host()));
    }

    @Test
    public void testFrontendDropRechecksLiveness() throws Exception {
        RelookupNodeMgr nodeMgr = new RelookupNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        HostPort address = new HostPort("192.168.8.34", 9010);
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "fe2", address.host(), address.port()));
        Frontend frontend = fe(nodeMgr, address.host());
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);
        nodeMgr.beforeAddressLookup = () -> frontend.setAlive(true);
        reconciler.reconcileFrontends();
        Assertions.assertTrue(frontend.isAlive());
        Assertions.assertNotNull(fe(nodeMgr, address.host()));

        frontend.setAlive(false);
        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, address.host()));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, address.host()));
    }

    @Test
    public void testComputeDropDoesNotRemoveReplacementDuringStarMgrCall() throws Exception {
        BlockingDropSystemInfo systemInfo = new BlockingDropSystemInfo();
        HostPort address = new HostPort("192.168.8.45", 9050);
        addComputeNode(systemInfo, address, 301);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        CountDownLatch replacementDone = new CountDownLatch(1);
        ComputeNode original = systemInfo.getComputeNodeWithHeartbeatPort(address.host(), address.port());

        Thread round = new Thread(() -> {
            try {
                reconciler.reconcileComputeNodes();
            } catch (Exception e) {
                failure.set(e);
            }
        });
        Thread replacement = new Thread(() -> {
            try {
                systemInfo.dropComputeNode(original);
                addComputeNode(systemInfo, address, 302);
            } catch (Exception e) {
                failure.set(e);
            } finally {
                replacementDone.countDown();
            }
        });
        round.setDaemon(true);
        replacement.setDaemon(true);
        try {
            round.start();
            Assertions.assertTrue(systemInfo.dropEntered.await(5, TimeUnit.SECONDS));
            replacement.start();
            boolean replacedDuringDrop = replacementDone.await(1, TimeUnit.SECONDS);
            systemInfo.releaseDrop.countDown();
            round.join(TimeUnit.SECONDS.toMillis(5));
            replacement.join(TimeUnit.SECONDS.toMillis(5));

            Assertions.assertFalse(replacedDuringDrop);
            Assertions.assertNull(failure.get());
            Assertions.assertEquals(302,
                    systemInfo.getComputeNodeWithHeartbeatPort(address.host(), address.port()).getId());
        } finally {
            systemInfo.releaseDrop.countDown();
            round.join(TimeUnit.SECONDS.toMillis(5));
            replacement.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    public void testComputeDropProceedsUnderGlobalLock() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        addComputeNode(systemInfo, new HostPort("192.168.8.35", 9050), 103);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);

        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        long previousTimeoutMs = Config.catalog_try_lock_timeout_ms;
        Config.catalog_try_lock_timeout_ms = 100;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            globalStateMgr.tryLock(true);
            held.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                globalStateMgr.unlock();
            }
        });
        holder.setDaemon(true);
        holder.start();
        Assertions.assertTrue(held.await(10, TimeUnit.SECONDS));
        try {
            reconciler.reconcileComputeNodes();
            Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
        } finally {
            release.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(10));
            Config.catalog_try_lock_timeout_ms = previousTimeoutMs;
        }
    }

    @Test
    public void testComputeDropRechecksAliveGeneration() throws Exception {
        RelookupSystemInfo systemInfo = new RelookupSystemInfo();
        HostPort address = new HostPort("192.168.8.36", 9050);
        ComputeNode cn = addComputeNode(systemInfo, address, 104);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        systemInfo.beforeAddressLookup = () -> {
            cn.handleHbResponse(computeHeartbeat(cn, now.get()), false);
            cn.handleHbResponse(new BackendHbResponse(cn.getId(), TStatusCode.SHUTDOWN, "draining"), false);
        };
        reconciler.reconcileComputeNodes();
        Assertions.assertFalse(cn.isAlive());
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testFrontendDropRechecksAliveGeneration() throws Exception {
        RelookupNodeMgr nodeMgr = new RelookupNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        HostPort address = new HostPort("192.168.8.37", 9010);
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "fe2", address.host(), address.port()));
        Frontend frontend = fe(nodeMgr, address.host());
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);
        nodeMgr.beforeAddressLookup = () -> {
            frontend.handleHbResponse(frontendHeartbeat(frontend, now.get()), false);
            for (int i = 0; i <= Config.heartbeat_retry_times; i++) {
                frontend.handleHbResponse(new FrontendHbResponse(frontend.getNodeName(), "unreachable"), false);
            }
        };
        reconciler.reconcileFrontends();
        Assertions.assertFalse(frontend.isAlive());
        Assertions.assertNotNull(fe(nodeMgr, address.host()));

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, address.host()));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, address.host()));
    }

    @Test
    public void testFrontendDropUsesOriginalAddress() throws Exception {
        RelookupNodeMgr nodeMgr = new RelookupNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        HostPort oldAddress = new HostPort("192.168.8.38", 9010);
        HostPort desiredAddress = new HostPort("192.168.8.39", 9010);
        SignalingFrontend frontend = new SignalingFrontend(
                FrontendNodeType.FOLLOWER, "fe2", oldAddress.host(), oldAddress.port());
        nodeMgr.replayAddFrontend(frontend);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(desiredAddress, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());
        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);

        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        long previousTimeout = Config.catalog_try_lock_timeout_ms;
        Config.catalog_try_lock_timeout_ms = 1000;
        CountDownLatch lockHeld = new CountDownLatch(1);
        CountDownLatch aliveObserved = new CountDownLatch(1);
        CountDownLatch mutate = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        frontend.aliveObserved = aliveObserved;
        Thread holder = new Thread(() -> {
            globalStateMgr.tryLock(true);
            lockHeld.countDown();
            try {
                if (!mutate.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("timed out waiting for host mutation");
                }
                frontend.updateHostAndEditLogPort(desiredAddress.host(), desiredAddress.port());
            } catch (Exception e) {
                failure.set(e);
            } finally {
                globalStateMgr.unlock();
            }
        });
        Thread round = new Thread(() -> {
            try {
                reconciler.reconcileFrontends();
            } catch (Exception e) {
                failure.set(e);
            }
        });
        holder.setDaemon(true);
        round.setDaemon(true);
        try {
            holder.start();
            Assertions.assertTrue(lockHeld.await(5, TimeUnit.SECONDS));
            round.start();
            Assertions.assertTrue(aliveObserved.await(5, TimeUnit.SECONDS));
            mutate.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(5));
            round.join(TimeUnit.SECONDS.toMillis(5));
            Assertions.assertNull(failure.get());
            Assertions.assertNotNull(fe(nodeMgr, desiredAddress.host()));
            Assertions.assertNull(fe(nodeMgr, oldAddress.host()));
        } finally {
            mutate.countDown();
            holder.join(TimeUnit.SECONDS.toMillis(5));
            round.join(TimeUnit.SECONDS.toMillis(5));
            Config.catalog_try_lock_timeout_ms = previousTimeout;
        }
    }

    @Test
    public void testFrontendGraceClearsWhenAutoDropDisabled() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        HostPort address = new HostPort("192.168.8.3", 9010);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(new HostPort("192.168.8.2", 9010), FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());
        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);

        Config.fe_membership_auto_drop_fe = false;
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(new HostPort("192.168.8.2", 9010), FrontendNodeType.FOLLOWER),
                new FrontendSpec(address, FrontendNodeType.OBSERVER)));
        reconciler.reconcileFrontends();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER),
                new FrontendSpec(new HostPort("192.168.8.2", 9010), FrontendNodeType.FOLLOWER)));
        reconciler.reconcileFrontends();

        Config.fe_membership_auto_drop_fe = true;
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, address.host()));
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileFrontends();
        Assertions.assertNotNull(fe(nodeMgr, address.host()));
        now.addAndGet(1);
        reconciler.reconcileFrontends();
        Assertions.assertNull(fe(nodeMgr, address.host()));
    }

    @Test
    public void testComputeGraceClearsWhenAutoDropDisabled() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        HostPort address = new HostPort("192.168.8.40", 9050);
        addComputeNode(systemInfo, address, 105);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);

        Config.fe_membership_auto_drop_cn = false;
        provider.expectedComputeNodes = Optional.of(Set.of(new ComputeNodeSpec(address)));
        reconciler.reconcileComputeNodes();
        provider.expectedComputeNodes = Optional.of(Set.of());
        reconciler.reconcileComputeNodes();
        Config.fe_membership_auto_drop_cn = true;
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(GRACE_MS);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());

        addComputeNode(systemInfo, address, 106);
        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        Config.fe_membership_auto_add_cn = false;
        Config.fe_membership_auto_drop_cn = false;
        reconciler.reconcileComputeNodes();
        Config.fe_membership_auto_drop_cn = true;
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(GRACE_MS - 1);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.getComputeNodes().size());
        now.addAndGet(1);
        reconciler.reconcileComputeNodes();
        Assertions.assertTrue(systemInfo.getComputeNodes().isEmpty());
    }

    @Test
    public void testFailedComputeDropDoesNotBlockOthersAndUsesBackoff() throws Exception {
        FailingDropSystemInfo systemInfo = new FailingDropSystemInfo();
        HostPort failingAddress = new HostPort("192.168.8.41", 9050);
        HostPort otherAddress = new HostPort("192.168.8.42", 9050);
        addComputeNode(systemInfo, failingAddress, 201);
        addComputeNode(systemInfo, otherAddress, 202);
        systemInfo.failingHost = failingAddress.host();
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of());
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);
        long retryMs = Config.fe_membership_reconcile_interval_seconds * 1000L;

        reconciler.reconcileComputeNodes();
        now.addAndGet(GRACE_MS);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.failingDropCalls);
        Assertions.assertEquals(2, systemInfo.getComputeNodes().size());

        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.failingDropCalls);
        Assertions.assertNull(systemInfo.getComputeNodeWithHeartbeatPort(otherAddress.host(), otherAddress.port()));
        Assertions.assertNotNull(
                systemInfo.getComputeNodeWithHeartbeatPort(failingAddress.host(), failingAddress.port()));

        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(1, systemInfo.failingDropCalls);
        now.addAndGet(retryMs);
        reconciler.reconcileComputeNodes();
        Assertions.assertEquals(2, systemInfo.failingDropCalls);
    }

    @Test
    public void testFailedFrontendDropDoesNotBlockOthersAndUsesBackoff() throws Exception {
        FailingDropNodeMgr nodeMgr = new FailingDropNodeMgr();
        nodeMgr.replayAddFrontend(new Frontend(FrontendNodeType.FOLLOWER, "leader", SELF.host(), SELF.port()));
        HostPort failingAddress = new HostPort("192.168.8.43", 9010);
        HostPort otherAddress = new HostPort("192.168.8.44", 9010);
        nodeMgr.replayAddFrontend(
                new Frontend(FrontendNodeType.FOLLOWER, "fe2", failingAddress.host(), failingAddress.port()));
        nodeMgr.replayAddFrontend(
                new Frontend(FrontendNodeType.FOLLOWER, "fe3", otherAddress.host(), otherAddress.port()));
        nodeMgr.failingHost = failingAddress.host();
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(SELF, FrontendNodeType.FOLLOWER)));
        MembershipReconciler reconciler = reconciler(provider, nodeMgr, new SystemInfoService());
        long retryMs = Config.fe_membership_reconcile_interval_seconds * 1000L;

        reconciler.reconcileFrontends();
        now.addAndGet(GRACE_MS);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(1, nodeMgr.failingDropCalls);
        Assertions.assertNotNull(fe(nodeMgr, otherAddress.host()));

        reconciler.reconcileFrontends();
        Assertions.assertEquals(1, nodeMgr.failingDropCalls);
        Assertions.assertNull(fe(nodeMgr, otherAddress.host()));
        Assertions.assertNotNull(fe(nodeMgr, failingAddress.host()));

        reconciler.reconcileFrontends();
        Assertions.assertEquals(1, nodeMgr.failingDropCalls);
        now.addAndGet(retryMs);
        reconciler.reconcileFrontends();
        Assertions.assertEquals(2, nodeMgr.failingDropCalls);
    }

    @Test
    public void testComputeNodeAddSkipsInvalidRegisteredHeartbeatPort() throws Exception {
        SystemInfoService systemInfo = new SystemInfoService();
        ComputeNode invalid = new ComputeNode();
        invalid.setId(401);
        invalid.setHost("192.168.8.46");
        systemInfo.addComputeNode(invalid);
        HostPort desiredAddress = new HostPort("192.168.8.47", 9050);
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedComputeNodes = Optional.of(Set.of(new ComputeNodeSpec(desiredAddress)));
        MembershipReconciler reconciler = reconciler(provider, new LeaderNodeMgr(), systemInfo);

        Assertions.assertDoesNotThrow(reconciler::reconcileComputeNodes);
        Assertions.assertNotNull(
                systemInfo.getComputeNodeWithHeartbeatPort(desiredAddress.host(), desiredAddress.port()));
    }

    @Test
    public void testZeroIntervalDoesNotBlockReconciler() throws Exception {
        AtomicInteger cycles = new AtomicInteger();
        MembershipReconciler reconciler = new MembershipReconciler(new FakeMembershipProvider(), clusterOfThree(),
                new SystemInfoService(), now::get) {
            @Override
            protected void runOneCycle() {
                cycles.incrementAndGet();
            }
        };
        reconciler.setInterval(0);
        try {
            reconciler.start();
            Awaitility.await().atMost(1, TimeUnit.SECONDS).until(() -> cycles.get() >= 2);
        } finally {
            reconciler.setStop();
            reconciler.trigger();
            reconciler.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    public void testProviderChangesDuringCycleDoNotInterruptAndCoalesce() throws Exception {
        AtomicInteger cycles = new AtomicInteger();
        AtomicBoolean interrupted = new AtomicBoolean();
        CountDownLatch firstCycle = new CountDownLatch(1);
        CountDownLatch secondCycle = new CountDownLatch(1);
        CountDownLatch releaseFirstCycle = new CountDownLatch(1);
        MembershipReconciler reconciler = new MembershipReconciler(new FakeMembershipProvider(), clusterOfThree(),
                new SystemInfoService(), now::get) {
            @Override
            protected void runOneCycle() {
                int cycle = cycles.incrementAndGet();
                if (cycle == 1) {
                    firstCycle.countDown();
                    do {
                        try {
                            Thread.sleep(10);
                        } catch (InterruptedException e) {
                            interrupted.set(true);
                            Thread.currentThread().interrupt();
                        }
                    } while (releaseFirstCycle.getCount() > 0);
                } else {
                    secondCycle.countDown();
                }
            }
        };
        reconciler.setInterval(3_600_000L);
        try {
            reconciler.start();
            Assertions.assertTrue(firstCycle.await(5, TimeUnit.SECONDS));

            reconciler.trigger();
            reconciler.trigger();
            reconciler.trigger();
            releaseFirstCycle.countDown();

            Assertions.assertTrue(secondCycle.await(5, TimeUnit.SECONDS));
            Assertions.assertFalse(interrupted.get());
            Assertions.assertEquals(2, cycles.get());
        } finally {
            releaseFirstCycle.countDown();
            reconciler.setStop();
            reconciler.trigger();
            reconciler.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    @Test
    public void testProviderChangeWakesTheReconcilerBeforeTheInterval() throws Exception {
        NodeMgr nodeMgr = clusterOfThree();
        AtomicInteger cycles = new AtomicInteger();
        MembershipReconciler reconciler = new MembershipReconciler(new FakeMembershipProvider(), nodeMgr,
                new SystemInfoService(), now::get) {
            @Override
            protected void runOneCycle() {
                cycles.incrementAndGet();
            }
        };
        reconciler.setInterval(3_600_000L);
        try {
            reconciler.start();
            Awaitility.await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> cycles.get() >= 1);
            int afterStart = cycles.get();

            reconciler.trigger();

            Awaitility.await().atMost(5, TimeUnit.SECONDS)
                    .until(() -> cycles.get() > afterStart);
        } finally {
            reconciler.setStop();
            reconciler.trigger();
            reconciler.join(TimeUnit.SECONDS.toMillis(5));
        }
    }
}
