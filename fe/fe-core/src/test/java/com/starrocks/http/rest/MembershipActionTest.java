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

package com.starrocks.http.rest;

import com.starrocks.common.Pair;
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.http.ActionController;
import com.starrocks.http.BaseRequest;
import com.starrocks.http.BaseResponse;
import com.starrocks.http.IAction;
import com.starrocks.membership.FakeMembershipProvider;
import com.starrocks.membership.FrontendSpec;
import com.starrocks.membership.HostPort;
import com.starrocks.membership.MembershipApi;
import com.starrocks.membership.MembershipException;
import com.starrocks.membership.MembershipProviders;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.server.NodeMgr;
import com.starrocks.server.WarehouseManager;
import com.starrocks.system.ComputeNode;
import com.starrocks.system.Frontend;
import com.starrocks.system.SystemInfoService;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class MembershipActionTest {

    private static final HostPort JOINER = new HostPort("10.0.0.7", 9010);

    private static final String FRONTEND_JOIN_BODY =
            "{\"type\":\"FRONTEND\",\"host\":\"10.0.0.7\",\"port\":9010,\"role\":\"FOLLOWER\"}";

    @AfterEach
    public void tearDown() {
        MembershipProviders.setForTest(null, null);
    }

    @Test
    public void testActionsRegisteredOnlyWithProviderEnabled() throws Exception {
        ActionController controller = new ActionController();
        MembershipProviders.setForTest(null, null);
        MembershipAction.registerAction(controller);
        Assertions.assertNull(handler(controller, HttpMethod.GET, MembershipAction.LEADER_PATH));
        Assertions.assertNull(handler(controller, HttpMethod.POST, MembershipAction.JOIN_PATH));

        MembershipProviders.setForTest(new FakeMembershipProvider(), null);
        MembershipAction.registerAction(controller);
        Assertions.assertNotNull(handler(controller, HttpMethod.GET, MembershipAction.LEADER_PATH));
        Assertions.assertNotNull(handler(controller, HttpMethod.POST, MembershipAction.JOIN_PATH));
    }

    @Test
    public void testTokenMatchAuthorizesWithoutProvider() {
        Assertions.assertEquals(MembershipAction.Authorization.AUTHORIZED,
                MembershipAction.authorize("secret", "secret", null, JOINER, true));
    }

    @Test
    public void testTokenMismatchWithoutVouchingIsUnauthorized() {
        FakeMembershipProvider provider = new FakeMembershipProvider();
        Assertions.assertEquals(MembershipAction.Authorization.UNAUTHORIZED,
                MembershipAction.authorize("wrong", "secret", provider, JOINER, true));
        Assertions.assertEquals(MembershipAction.Authorization.UNAUTHORIZED,
                MembershipAction.authorize(null, "secret", provider, JOINER, true));
    }

    @Test
    public void testVouchingAuthorizesDespiteTokenMismatch() {
        FakeMembershipProvider provider = new FakeMembershipProvider() {
            @Override
            public boolean vouches(HostPort node) {
                return JOINER.sameNode(node);
            }
        };
        Assertions.assertEquals(MembershipAction.Authorization.AUTHORIZED,
                MembershipAction.authorize(null, "secret", provider, JOINER, true));
    }

    @Test
    public void testComputeNodesAreNeverVouched() {
        FakeMembershipProvider provider = new FakeMembershipProvider() {
            @Override
            public boolean vouches(HostPort node) {
                return JOINER.sameNode(node);
            }
        };
        Assertions.assertEquals(MembershipAction.Authorization.UNAUTHORIZED,
                MembershipAction.authorize(null, "secret", provider, JOINER, false));
    }

    @Test
    public void testVouchingFailureIsUnavailableNotUnauthorized() {
        FakeMembershipProvider provider = new FakeMembershipProvider() {
            @Override
            public boolean vouches(HostPort node) throws MembershipException {
                throw new MembershipException("zookeeper is down");
            }
        };
        Assertions.assertEquals(MembershipAction.Authorization.UNAVAILABLE,
                MembershipAction.authorize(null, "secret", provider, JOINER, true));
    }

    @Test
    public void testUnauthorizedJoinIsRejectedWithoutRegistering() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "wrong-token");

        MembershipProviders.setForTest(null, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.UNAUTHORIZED, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("token mismatch"));
    }

    @Test
    public void testUnauthorizedJoinWithoutTokenIsRejected() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, null);

        MembershipProviders.setForTest(null, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.UNAUTHORIZED, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("no token and no membership proof"));
    }

    @Test
    public void testComputeNodeJoinWithWrongTokenIsRejected() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written),
                "{\"type\":\"COMPUTE_NODE\",\"host\":\"10.0.0.7\",\"port\":9050}", "wrong-token");

        MembershipProviders.setForTest(null, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            GlobalStateMgr globalStateMgr = mock(GlobalStateMgr.class);
            NodeMgr nodeMgr = mock(NodeMgr.class);
            SystemInfoService systemInfo = mock(SystemInfoService.class);
            stateMgr.when(GlobalStateMgr::getCurrentState).thenReturn(globalStateMgr);
            when(globalStateMgr.isReady()).thenReturn(true);
            when(globalStateMgr.isLeader()).thenReturn(true);
            when(globalStateMgr.getNodeMgr()).thenReturn(nodeMgr);
            when(nodeMgr.getToken()).thenReturn("secret");
            when(nodeMgr.getClusterInfo()).thenReturn(systemInfo);
            action.execute(request, response);

            verify(systemInfo, never()).addComputeNode(anyString(), anyInt(), anyString(), anyString());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.UNAUTHORIZED, lastStatus(written));
    }

    @Test
    public void testFrontendJoinOutsideExpectedSetIsForbidden() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("192.168.7.1", 9010), FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.FORBIDDEN, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("is not an expected frontend"));
    }

    @Test
    public void testFrontendJoinWithEmptyDesiredSetIsForbidden() throws Exception {
        List<Object> written = new ArrayList<>();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of());
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            mockReadyLeader(stateMgr);
            action.execute(request, new BaseResponse());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.FORBIDDEN, lastStatus(written));
    }

    @Test
    public void testFrontendJoinRoleMismatchIsForbidden() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(JOINER, FrontendNodeType.OBSERVER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.FORBIDDEN, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("is desired as OBSERVER"));
    }

    @Test
    public void testFrontendJoinResolvesAliasWithoutExactEntry() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext("127.0.0.1", written),
                "{\"type\":\"FRONTEND\",\"host\":\"127.0.0.1\",\"port\":9010,\"role\":\"FOLLOWER\"}", "secret");

        // only the FQDN alias of the node is listed, with the matching role
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("localhost", 9010), FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            when(nodeMgr.checkFeExist("127.0.0.1", 9010)).thenReturn(
                    new Frontend(FrontendNodeType.FOLLOWER, "127.0.0.1_9010_x", "127.0.0.1", 9010));
            action.execute(request, response);
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":true"));
    }

    @Test
    public void testFrontendJoinAliasOnlyRoleMismatchIsForbidden() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext("127.0.0.1", written),
                "{\"type\":\"FRONTEND\",\"host\":\"127.0.0.1\",\"port\":9010,\"role\":\"FOLLOWER\"}", "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("localhost", 9010), FrontendNodeType.OBSERVER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            when(nodeMgr.checkFeExist("127.0.0.1", 9010)).thenReturn(
                    new Frontend(FrontendNodeType.OBSERVER, "127.0.0.1_9010_x", "127.0.0.1", 9010));
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.FORBIDDEN, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("is desired as OBSERVER"));
    }

    @Test
    public void testFrontendJoinPrefersExactAddressMatch() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext("127.0.0.1", written),
                "{\"type\":\"FRONTEND\",\"host\":\"127.0.0.1\",\"port\":9010,\"role\":\"FOLLOWER\"}", "secret");

        // the same node listed twice: an FQDN alias first, and the exact address with the real role;
        // the desired entry must be picked the way the reconciler picks it: exact match first
        Set<FrontendSpec> desired = new LinkedHashSet<>();
        desired.add(new FrontendSpec(new HostPort("localhost", 9010), FrontendNodeType.FOLLOWER));
        desired.add(new FrontendSpec(new HostPort("127.0.0.1", 9010), FrontendNodeType.OBSERVER));
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(desired);
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            when(nodeMgr.checkFeExist("127.0.0.1", 9010)).thenReturn(
                    new Frontend(FrontendNodeType.OBSERVER, "127.0.0.1_9010_x", "127.0.0.1", 9010));

            action.execute(request, response);
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.FORBIDDEN, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("is desired as OBSERVER"));
    }

    @Test
    public void testFrontendJoinIsAllowedWhenProviderSetIsPresenceOnly() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        // a presence registry holds only the already ready members, and the joining node is never
        // in it until it is ready, so such a provider must not gate the join
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("192.168.7.1", 9010), FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            mockReadyLeader(stateMgr);
            action.execute(request, response);
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":true"));
    }

    @Test
    public void testExpectedFrontendStillJoins() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("192.168.7.1", 9010), FrontendNodeType.FOLLOWER),
                new FrontendSpec(JOINER, FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            mockReadyLeader(stateMgr);
            action.execute(request, response);
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":true"));
    }

    @Test
    public void testFrontendJoinWithoutProviderKnowledgeStillJoins() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            mockReadyLeader(stateMgr);
            action.execute(request, response);
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":true"));
    }

    @Test
    public void testFrontendJoinWhenDesiredSetCheckFailsIsUnavailable() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        FakeMembershipProvider provider = new FakeMembershipProvider() {
            @Override
            public boolean gatesFrontendJoins() {
                return true;
            }

            @Override
            public Optional<Set<FrontendSpec>> expectedFrontends() throws MembershipException {
                throw new MembershipException("members file is unreadable");
            }
        };
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("cannot verify membership right now"));
    }

    @Test
    public void testComputeNodeJoinWithTokenSucceeds() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written),
                "{\"type\":\"COMPUTE_NODE\",\"host\":\"10.0.0.7\",\"port\":9050}", "secret");

        MembershipProviders.setForTest(null, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            GlobalStateMgr globalStateMgr = mock(GlobalStateMgr.class);
            NodeMgr nodeMgr = mock(NodeMgr.class);
            SystemInfoService systemInfo = mock(SystemInfoService.class);
            stateMgr.when(GlobalStateMgr::getCurrentState).thenReturn(globalStateMgr);
            when(globalStateMgr.isReady()).thenReturn(true);
            when(globalStateMgr.isLeader()).thenReturn(true);
            when(globalStateMgr.getNodeMgr()).thenReturn(nodeMgr);
            when(nodeMgr.getToken()).thenReturn("secret");
            when(nodeMgr.getClusterInfo()).thenReturn(systemInfo);
            when(globalStateMgr.tryLock(anyBoolean())).thenReturn(true);
            when(globalStateMgr.getWarehouseMgr()).thenReturn(mock(WarehouseManager.class));
            when(systemInfo.getComputeNodeWithHeartbeatPort(JOINER.host(), 9050))
                    .thenReturn(null, new ComputeNode(10001, JOINER.host(), 9050));

            action.execute(request, response);

            verify(systemInfo).addComputeNode(JOINER.host(), 9050, WarehouseManager.DEFAULT_WAREHOUSE_NAME, "");
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":false"));
        Assertions.assertTrue(response.getContent().toString().contains("10001"));
    }

    @Test
    public void testComputeNodeJoinIsNotGatedByFrontendDesiredSet() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written),
                "{\"type\":\"COMPUTE_NODE\",\"host\":\"10.0.0.7\",\"port\":9050}", "secret");

        // the desired frontends do not include the CN address, and the CN join must not care
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(
                new FrontendSpec(new HostPort("192.168.7.1", 9010), FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            GlobalStateMgr globalStateMgr = mock(GlobalStateMgr.class);
            NodeMgr nodeMgr = mock(NodeMgr.class);
            SystemInfoService systemInfo = mock(SystemInfoService.class);
            stateMgr.when(GlobalStateMgr::getCurrentState).thenReturn(globalStateMgr);
            when(globalStateMgr.isReady()).thenReturn(true);
            when(globalStateMgr.isLeader()).thenReturn(true);
            when(globalStateMgr.getNodeMgr()).thenReturn(nodeMgr);
            when(nodeMgr.getToken()).thenReturn("secret");
            when(nodeMgr.getClusterInfo()).thenReturn(systemInfo);
            when(globalStateMgr.tryLock(anyBoolean())).thenReturn(true);
            when(globalStateMgr.getWarehouseMgr()).thenReturn(mock(WarehouseManager.class));
            when(systemInfo.getComputeNodeWithHeartbeatPort(JOINER.host(), 9050))
                    .thenReturn(null, new ComputeNode(10002, JOINER.host(), 9050));

            action.execute(request, response);

            verify(systemInfo).addComputeNode(JOINER.host(), 9050, WarehouseManager.DEFAULT_WAREHOUSE_NAME, "");
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":false"));
    }

    @Test
    public void testVouchingFailureAnswersUnavailableWithoutRegistering() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, null);

        FakeMembershipProvider provider = new FakeMembershipProvider() {
            @Override
            public boolean vouches(HostPort node) throws MembershipException {
                throw new MembershipException("zookeeper is down");
            }
        };
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            action.execute(request, response);

            verify(nodeMgr, never()).addFrontend(any(FrontendNodeType.class), anyString(), anyInt());
        }

        Assertions.assertEquals(1, written.size());
        Assertions.assertEquals(HttpResponseStatus.SERVICE_UNAVAILABLE, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("cannot verify membership right now"));
    }

    @Test
    public void testFrontendJoinRegistersNewFrontend() throws Exception {
        List<Object> written = new ArrayList<>();
        BaseResponse response = new BaseResponse();
        MembershipAction.JoinAction action = new MembershipAction.JoinAction(new ActionController());
        BaseRequest request = joinRequest(clientContext(JOINER.host(), written), FRONTEND_JOIN_BODY, "secret");

        // a passing gate with a non-empty desired set, and the registration that follows it
        FakeMembershipProvider provider = new FakeMembershipProvider();
        provider.gatesFrontendJoins = true;
        provider.expectedFrontends = Optional.of(Set.of(new FrontendSpec(JOINER, FrontendNodeType.FOLLOWER)));
        MembershipProviders.setForTest(provider, null);
        try (MockedStatic<GlobalStateMgr> stateMgr = mockStatic(GlobalStateMgr.class)) {
            NodeMgr nodeMgr = mockReadyLeader(stateMgr);
            Frontend fresh = new Frontend(FrontendNodeType.FOLLOWER, "10.0.0.7_9010_new", JOINER.host(), JOINER.port());
            when(nodeMgr.checkFeExist(JOINER.host(), JOINER.port())).thenReturn(null, fresh);

            action.execute(request, response);

            verify(nodeMgr).addFrontend(FrontendNodeType.FOLLOWER, JOINER.host(), JOINER.port());
        }

        Assertions.assertEquals(HttpResponseStatus.OK, lastStatus(written));
        Assertions.assertTrue(response.getContent().toString().contains("\"existed\":false"));
    }

    private static BaseRequest joinRequest(ChannelHandlerContext context, String body, String token) {
        DefaultFullHttpRequest httpRequest = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST,
                MembershipAction.JOIN_PATH, Unpooled.wrappedBuffer(body.getBytes(StandardCharsets.UTF_8)));
        if (token != null) {
            httpRequest.headers().set(MembershipApi.TOKEN_HEADER, token);
        }
        return new BaseRequest(context, httpRequest);
    }

    /** A client channel whose remote address is the given host; every written response lands in the list. */
    private static ChannelHandlerContext clientContext(String clientHost, List<Object> written) {
        ChannelHandlerContext context = mock(ChannelHandlerContext.class);
        Channel channel = mock(Channel.class);
        when(context.channel()).thenReturn(channel);
        when(channel.remoteAddress()).thenReturn(new InetSocketAddress(clientHost, 65500));
        when(context.write(any())).thenAnswer(invocation -> {
            written.add(invocation.getArgument(0));
            return null;
        });
        return context;
    }

    private static HttpResponseStatus lastStatus(List<Object> written) {
        Assertions.assertFalse(written.isEmpty(), "no response was written");
        return ((FullHttpResponse) written.get(written.size() - 1)).status();
    }

    /** A ready leader whose token is "secret" and whose 10.0.0.7:9010 is already a registered follower. */
    private static NodeMgr mockReadyLeader(MockedStatic<GlobalStateMgr> stateMgr) {
        GlobalStateMgr globalStateMgr = mock(GlobalStateMgr.class);
        NodeMgr nodeMgr = mock(NodeMgr.class);
        stateMgr.when(GlobalStateMgr::getCurrentState).thenReturn(globalStateMgr);
        when(globalStateMgr.isReady()).thenReturn(true);
        when(globalStateMgr.isLeader()).thenReturn(true);
        when(globalStateMgr.getNodeMgr()).thenReturn(nodeMgr);
        when(nodeMgr.getToken()).thenReturn("secret");
        when(nodeMgr.getSelfNode()).thenReturn(Pair.create("192.168.7.1", 9010));
        when(nodeMgr.getClusterId()).thenReturn(1);
        when(nodeMgr.checkFeExist(JOINER.host(), JOINER.port()))
                .thenReturn(new Frontend(FrontendNodeType.FOLLOWER, "10.0.0.7_9010_test", JOINER.host(), JOINER.port()));
        return nodeMgr;
    }

    private static IAction handler(ActionController controller, HttpMethod method, String path) {
        BaseRequest request = new BaseRequest(null,
                new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, method, path));
        return controller.getHandler(request);
    }
}
