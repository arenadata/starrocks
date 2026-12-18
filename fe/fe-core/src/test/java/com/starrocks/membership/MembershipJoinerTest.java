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
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.membership.MembershipJoiner.Decision;
import com.starrocks.membership.MembershipJoiner.JoinOutcome;
import com.starrocks.membership.MembershipJoiner.LeaderClient;
import com.starrocks.membership.MembershipJoiner.LeaderInfo;
import com.starrocks.server.RunMode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public class MembershipJoinerTest {
    private static final HostPort SELF = new HostPort("10.0.0.3", 9010);
    private static final HostPort SEED1 = new HostPort("10.0.0.1", 9010);
    private static final HostPort SEED2 = new HostPort("10.0.0.2", 9010);
    private static final HostPort LEADER = SEED1;
    private static final int LEADER_HTTP_PORT = 8030;

    private static final MembershipContext CTX = new MembershipContext(SELF, FrontendNodeType.FOLLOWER, false);

    private static class FakeClient implements LeaderClient {
        final Map<HostPort, LeaderInfo> leaders = new HashMap<>();
        final Set<HostPort> unreachable = new HashSet<>();
        final List<HostPort> leaderCalls = new ArrayList<>();
        final List<HostPort> joinCalls = new ArrayList<>();
        final List<String> joinTokens = new ArrayList<>();
        JoinOutcome joinOutcome;
        boolean joinUnreachable = false;

        @Override
        public Optional<LeaderInfo> leader(HostPort seed) throws IOException {
            leaderCalls.add(seed);
            if (unreachable.contains(seed)) {
                throw new IOException("connection refused");
            }
            return Optional.ofNullable(leaders.get(seed));
        }

        @Override
        public JoinOutcome join(HostPort leaderHttp, HostPort self, FrontendNodeType role, String token)
                throws IOException {
            joinCalls.add(leaderHttp);
            joinTokens.add(token);
            if (joinUnreachable) {
                throw new IOException("connection reset");
            }
            return joinOutcome;
        }
    }

    private static class ClosableClient extends FakeClient implements AutoCloseable {
        boolean closed = false;

        @Override
        public void close() {
            closed = true;
        }
    }

    private static class CountingSleeper implements MembershipJoiner.Sleeper {
        int sleeps = 0;
        Runnable onSleep = () -> { };

        @Override
        public void sleep(long millis) {
            sleeps++;
            onSleep.run();
        }
    }

    private static LeaderInfo leaderInfo() {
        return new LeaderInfo(LEADER, LEADER_HTTP_PORT, "42", RunMode.name());
    }

    private static JoinOutcome joined(HostPort helper) {
        return new JoinOutcome(200, "", FrontendNodeType.FOLLOWER, "10.0.0.3_9010_1", helper);
    }

    private static MembershipJoiner joiner(FakeMembershipProvider provider, FakeClient client, CountingSleeper sleeper,
                                           boolean stateNew, List<HostPort> extraSeeds) {
        return joiner(provider, client, sleeper, stateNew, extraSeeds, () -> 0L);
    }

    private static MembershipJoiner joiner(FakeMembershipProvider provider, FakeClient client, CountingSleeper sleeper,
                                           boolean stateNew, List<HostPort> extraSeeds,
                                           java.util.function.LongSupplier clock) {
        return new MembershipJoiner(provider, CTX, extraSeeds, client, sleeper, () -> stateNew, clock);
    }

    @Test
    public void testCloseClosesTheClient() {
        ClosableClient client = new ClosableClient();
        MembershipJoiner joiner = joiner(new FakeMembershipProvider(), client, new CountingSleeper(), false,
                List.of());
        joiner.close();
        Assertions.assertTrue(client.closed);
    }

    @Test
    public void testJoinsThroughFirstAnsweringSeed() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1, SEED2);
        FakeClient client = new FakeClient();
        client.unreachable.add(SEED1);
        client.leaders.put(SEED2, leaderInfo());
        client.joinOutcome = joined(LEADER);
        CountingSleeper sleeper = new CountingSleeper();

        Decision decision = joiner(provider, client, sleeper, false, List.of()).resolve();

        Assertions.assertEquals(Decision.ofJoin(LEADER), decision);
        Assertions.assertEquals(List.of(SEED1, SEED2), client.leaderCalls);
        Assertions.assertEquals(List.of(new HostPort(LEADER.host(), LEADER_HTTP_PORT)), client.joinCalls);
        Assertions.assertEquals(0, sleeper.sleeps);
    }

    @Test
    public void testWaitsUntilLeaderAppearsWhenStateIsExisting() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.candidate = true;
        FakeClient client = new FakeClient();
        client.joinOutcome = joined(LEADER);
        CountingSleeper sleeper = new CountingSleeper();
        sleeper.onSleep = () -> client.leaders.put(SEED1, leaderInfo());

        Decision decision = joiner(provider, client, sleeper, false, List.of()).resolve();

        Assertions.assertEquals(Decision.ofJoin(LEADER), decision);
        Assertions.assertEquals(1, sleeper.sleeps);
    }

    @Test
    public void testBootstrapsWhenCandidateAndStateIsNew() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.candidate = true;
        CountingSleeper sleeper = new CountingSleeper();

        Decision decision = joiner(provider, new FakeClient(), sleeper, true, List.of()).resolve();

        Assertions.assertEquals(Decision.ofBootstrap(), decision);
        Assertions.assertEquals(0, sleeper.sleeps);
    }

    @Test
    public void testNonCandidateWaitsForBootstrap() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.candidate = false;
        FakeClient client = new FakeClient();
        client.unreachable.add(SEED1);

        Assertions.assertNull(joiner(provider, client, new CountingSleeper(), true, List.of()).attempt(1));
    }

    @Test
    public void testRecordedClusterForbidsBootstrap() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.candidate = true;
        provider.recordedClusterId = Optional.of("42");

        Assertions.assertNull(joiner(provider, new FakeClient(), new CountingSleeper(), true, List.of()).attempt(1));
    }

    @Test
    public void testRejectedJoinIsFatal() {
        Config.auth_token = "secret";
        try {
            FakeMembershipProvider provider = new FakeMembershipProvider();
            provider.seeds = List.of(SEED1);
            FakeClient client = new FakeClient();
            client.leaders.put(SEED1, leaderInfo());
            client.joinOutcome = JoinOutcome.failed(401, "token mismatch");

            MembershipException e = Assertions.assertThrows(MembershipException.class,
                    () -> joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
            Assertions.assertTrue(e.getMessage().contains("401 token mismatch"), e.getMessage());
        } finally {
            Config.auth_token = "";
        }
    }

    @Test
    public void testRejectedTokenlessJoinIsRetried() throws Exception {
        // no auth_token configured: the joiner sent no token, so a rejection cannot be fixed in
        // fe.conf — the membership proof may simply not have reached the leader yet
        Config.auth_token = "";
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = JoinOutcome.failed(401, "no token and no membership proof");
        Assertions.assertNull(joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
    }

    @Test
    public void testJoinUsesTheProviderTokenWhenConfigHasNone() throws Exception {
        // acl=none without a configured secret: the joiner takes the token from the provider
        Config.auth_token = "";
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.providesToken = true;
        provider.tokenToRead = "zk-token";
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = joined(LEADER);

        Assertions.assertEquals(Decision.ofJoin(LEADER),
                joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
        Assertions.assertEquals(List.of("zk-token"), client.joinTokens);
    }

    @Test
    public void testEmptyProviderTokenJoinsWithoutTheHeader() throws Exception {
        // an empty record is no token: nothing is sent and a rejection stays retryable
        Config.auth_token = "";
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.providesToken = true;
        provider.tokenToRead = "";
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = joined(LEADER);

        Assertions.assertEquals(Decision.ofJoin(LEADER),
                joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
        Assertions.assertEquals(java.util.Arrays.asList((String) null), client.joinTokens);
    }

    @Test
    public void testRejectedJoinIsRetriedUntilTheProviderHasARecord() throws Exception {
        // the provider serves tokens but has none yet: the tokenless rejection is retried
        Config.auth_token = "";
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.providesToken = true;
        provider.tokenToRead = null;
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = JoinOutcome.failed(401, "no token and no membership proof");
        Assertions.assertNull(joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
    }

    @Test
    public void testRejectedProviderTokenIsFatal() {
        // the token was read from the provider and still rejected: nothing in fe.conf can fix
        // this, the record in the provider backend is wrong
        Config.auth_token = "";
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.providesToken = true;
        provider.tokenToRead = "zk-token";
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = JoinOutcome.failed(401, "token mismatch");

        MembershipException e = Assertions.assertThrows(MembershipException.class,
                () -> joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
        Assertions.assertTrue(e.getMessage().contains("401"), e.getMessage());
    }

    @Test
    public void testLeaderWithoutMembershipApiBecomesPlainHelper() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = JoinOutcome.failed(404, "");

        Assertions.assertEquals(Decision.ofJoin(LEADER),
                joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
    }

    @Test
    public void testUnavailableLeaderIsRetried() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = JoinOutcome.failed(503, "lock");
        MembershipJoiner joiner = joiner(provider, client, new CountingSleeper(), false, List.of());
        Assertions.assertNull(joiner.attempt(1));

        client.joinUnreachable = true;
        Assertions.assertNull(joiner.attempt(2));
    }

    @Test
    public void testRunModeMismatchIsFatal() {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, new LeaderInfo(LEADER, LEADER_HTTP_PORT, "42", "some_other_mode"));

        Assertions.assertThrows(MembershipException.class,
                () -> joiner(provider, client, new CountingSleeper(), false, List.of()).attempt(1));
    }

    @Test
    public void testSelfIsSkippedAndExtraSeedsAreUsed() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SELF);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED2, leaderInfo());
        client.joinOutcome = joined(LEADER);

        Decision decision = joiner(provider, client, new CountingSleeper(), false, List.of(SEED2, SELF)).attempt(1);

        Assertions.assertEquals(Decision.ofJoin(LEADER), decision);
        Assertions.assertEquals(List.of(SEED2), client.leaderCalls);
    }

    @Test
    public void testProviderDiscoveryFailureDelaysBootstrapUntilRecovery() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seedsFail = true;
        provider.candidate = true;
        MembershipJoiner joiner = joiner(provider, new FakeClient(), new CountingSleeper(), true, List.of());

        Assertions.assertNull(joiner.attempt(1));
        provider.seedsFail = false;
        Assertions.assertEquals(Decision.ofBootstrap(), joiner.attempt(2));
    }

    @Test
    public void testClusterIdReadFailureIsRetriedAfterSeedFailure() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seedsFail = true;
        provider.recordedClusterIdFail = true;
        provider.candidate = true;
        CountingSleeper sleeper = new CountingSleeper();
        sleeper.onSleep = () -> {
            provider.seedsFail = false;
            provider.recordedClusterIdFail = false;
        };

        Decision decision = joiner(provider, new FakeClient(), sleeper, true, List.of()).resolve();

        Assertions.assertEquals(Decision.ofBootstrap(), decision);
        Assertions.assertEquals(1, sleeper.sleeps);
    }

    @Test
    public void testBootstrapCandidateReadFailureIsRetried() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.candidate = true;
        provider.candidateFail = true;
        CountingSleeper sleeper = new CountingSleeper();
        sleeper.onSleep = () -> provider.candidateFail = false;

        Decision decision = joiner(provider, new FakeClient(), sleeper, true, List.of()).resolve();

        Assertions.assertEquals(Decision.ofBootstrap(), decision);
        Assertions.assertEquals(1, sleeper.sleeps);
    }

    @Test
    public void testProviderSeedFailureFallsBackToExtraSeeds() throws Exception {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seedsFail = true;
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = joined(LEADER);

        Assertions.assertEquals(Decision.ofJoin(LEADER),
                joiner(provider, client, new CountingSleeper(), false, List.of(SEED1)).attempt(1));
    }

    @Test
    public void testBootstrapWaitsTheObservationWindowWhenSeedsExist() throws Exception {
        // parity with the legacy entrypoint probe window: seeds that are merely still starting
        // (unreachable: journal replay, waitForReady, no HTTP yet) get
        // fe_membership_bootstrap_wait_seconds to answer before an empty-meta candidate decides
        // it is the first node of a new cluster
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.candidate = true;
        FakeClient client = new FakeClient();
        client.unreachable.add(SEED1);
        long[] now = {0};
        MembershipJoiner joiner = joiner(provider, client, new CountingSleeper(), true, List.of(), () -> now[0]);

        Assertions.assertNull(joiner.attempt(1));
        now[0] = 29_999;
        Assertions.assertNull(joiner.attempt(2));
        now[0] = 30_000;
        Assertions.assertEquals(Decision.ofBootstrap(), joiner.attempt(3));
    }

    @Test
    public void testBootstrapWithoutSeedsDoesNotWait() throws Exception {
        // an honest single-FE deployment has nobody to observe; the window must not delay it
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.candidate = true;
        long[] now = {0};

        Assertions.assertEquals(Decision.ofBootstrap(),
                joiner(provider, new FakeClient(), new CountingSleeper(), true, List.of(), () -> now[0]).attempt(1));
    }

    @Test
    public void testObservationWindowDoesNotDelayJoining() throws Exception {
        // the window guards only the bootstrap decision; a live leader is joined immediately
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        FakeClient client = new FakeClient();
        client.leaders.put(SEED1, leaderInfo());
        client.joinOutcome = joined(LEADER);
        long[] now = {0};

        Assertions.assertEquals(Decision.ofJoin(LEADER),
                joiner(provider, client, new CountingSleeper(), true, List.of(), () -> now[0]).attempt(1));
    }

    @Test
    public void testMemberWithoutLeaderForbidsBootstrapEvenAfterTheWindow() throws Exception {
        // a seed that answers without a leader belongs to an existing cluster: bootstrapping a
        // second group is forbidden, and the observation is sticky — the ban holds in later
        // rounds where the same seeds no longer answer at all
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1, SEED2);
        provider.candidate = true;
        FakeClient client = new FakeClient();
        long[] now = {0};
        MembershipJoiner joiner = joiner(provider, client, new CountingSleeper(), true, List.of(), () -> now[0]);

        Assertions.assertNull(joiner.attempt(1));   // both seeds answer with no leader: members
        client.unreachable.add(SEED1);
        client.unreachable.add(SEED2);
        now[0] = 60_000;
        Assertions.assertNull(joiner.attempt(2));   // silent now, yet still forbidden
    }

    @Test
    public void testObservationWindowStartsOnlyAfterSeedDiscoverySucceeds() throws Exception {
        // time while the provider cannot list seeds must not count toward the window: the
        // candidate has not seen the topology yet, so the window starts on the first successful
        // discovery instead (a clock started at construction would bootstrap here)
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.seedsFail = true;
        provider.candidate = true;
        FakeClient client = new FakeClient();
        client.unreachable.add(SEED1);
        long[] now = {35_000};

        MembershipJoiner joiner = joiner(provider, client, new CountingSleeper(), true, List.of(), () -> now[0]);
        Assertions.assertNull(joiner.attempt(1));   // discovery failed: window not running

        provider.seedsFail = false;
        Assertions.assertNull(joiner.attempt(2));   // discovery succeeds; the window starts now

        now[0] = 65_000;
        Assertions.assertEquals(Decision.ofBootstrap(), joiner.attempt(3));
    }

    @Test
    public void testNegativeMonotonicClockStillElapsesTheWindow() throws Exception {
        // System.nanoTime may return negative values (JVM spec); the window must still elapse
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.candidate = true;
        FakeClient client = new FakeClient();
        client.unreachable.add(SEED1);
        long[] now = {-60_000};

        MembershipJoiner joiner = joiner(provider, client, new CountingSleeper(), true, List.of(), () -> now[0]);
        Assertions.assertNull(joiner.attempt(1));
        now[0] = -31_000;
        Assertions.assertNull(joiner.attempt(2));
        now[0] = -30_000;
        Assertions.assertEquals(Decision.ofBootstrap(), joiner.attempt(3));
    }

    @Test
    public void testMemberWithoutLeaderStillJoinsWhenLeaderAppears() throws Exception {
        // the sticky observation forbids only the bootstrap; a leader appearing on that same
        // seed is joined as usual
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.seeds = List.of(SEED1);
        provider.candidate = true;
        FakeClient client = new FakeClient();
        client.joinOutcome = joined(LEADER);
        CountingSleeper sleeper = new CountingSleeper();
        sleeper.onSleep = () -> client.leaders.put(SEED1, leaderInfo());
        long[] now = {0};

        Decision decision = joiner(provider, client, sleeper, true, List.of(), () -> now[0]).resolve();

        Assertions.assertEquals(Decision.ofJoin(LEADER), decision);
    }
}
