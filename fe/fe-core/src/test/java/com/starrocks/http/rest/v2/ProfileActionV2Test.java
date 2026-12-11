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

package com.starrocks.http.rest.v2;

import com.google.common.reflect.TypeToken;
import com.google.gson.JsonElement;
import com.google.gson.JsonSyntaxException;
import com.starrocks.authentication.KerberosHttpAuthenticator;
import com.starrocks.authentication.KerberosLogin;
import com.starrocks.common.Pair;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.common.util.ProfileManager;
import com.starrocks.ha.FrontendNodeType;
import com.starrocks.http.BaseRequest;
import com.starrocks.http.StarRocksHttpTestCase;
import com.starrocks.http.rest.ActionStatus;
import com.starrocks.http.rest.RestBaseAction;
import com.starrocks.persist.gson.GsonUtils;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.system.Frontend;
import io.netty.handler.codec.http.HttpMethod;
import mockit.Expectations;
import mockit.Mock;
import mockit.MockUp;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class ProfileActionV2Test extends StarRocksHttpTestCase {

    private static final String QUERY_PLAN_URI = "/api/v2/profile";
    private static final String NEGOTIATED_QUERY_ID = "6f3d7f11-36ca-4d36-92f0-39e15c3d84de";

    // read and written by the fakes of fakeNegotiateLogin; static because a static fake sees no instance state
    private static boolean httpPrincipalShared;
    private static final List<String> FORWARDED = new ArrayList<>();

    @Test
    public void testQueryProfile() throws IOException {
        Request request = new Request.Builder()
                .get()
                .addHeader("Authorization", rootAuth)
                .url("http://localhost:" + HTTP_PORT + QUERY_PLAN_URI + "?query_id=eaff21d2-3734-11ee-909f-8e20563011de")
                .build();
        Response response = networkClient.newCall(request).execute();
        String respStr = response.body().string();
        Assertions.assertEquals(response.code(), 404);
        Assertions.assertTrue(respStr.contains("Query id eaff21d2-3734-11ee-909f-8e20563011de not found."));
    }

    @Test
    public void testNegotiateRequestIsNotForwardedWithPerHostPrincipal() throws Exception {
        fakeNegotiateLogin(false);

        Response response = getProfileFromAllFrontends();

        Assertions.assertEquals(404, response.code());
        Assertions.assertTrue(FORWARDED.isEmpty(), FORWARDED.toString());
    }

    @Test
    public void testNegotiateRequestIsForwardedWithSharedPrincipal() throws Exception {
        fakeNegotiateLogin(true);

        getProfileFromAllFrontends();

        // the other FE gets the same ticket and doAs, so it resolves the same user
        Assertions.assertEquals(List.of("Negotiate AAAA /api/v2/profile?query_id=" + NEGOTIATED_QUERY_ID + "&doAs=alice"),
                FORWARDED);
    }

    /**
     * Lets Negotiate requests log in as root without a ticket and records the forwarded requests
     * in {@link #FORWARDED} as "authorization path".
     */
    private static void fakeNegotiateLogin(boolean principalShared) {
        httpPrincipalShared = principalShared;
        FORWARDED.clear();
        new MockUp<KerberosLoginManager>() {
            @Mock
            public static boolean isHttpPrincipalShared() {
                return httpPrincipalShared;
            }
        };
        new MockUp<KerberosHttpAuthenticator>() {
            @Mock
            public static KerberosHttpAuthenticator.Result authenticate(BaseRequest request) {
                return new KerberosHttpAuthenticator.Result(new KerberosLogin(UserIdentity.ROOT, null), new byte[0]);
            }
        };
        new MockUp<RestBaseAction>() {
            @Mock
            public static List<String> fetchResultFromOtherFrontendNodes(String queryPath, String authorization,
                    HttpMethod method, Boolean returnMultipleResults) {
                FORWARDED.add(authorization + " " + queryPath);
                return List.of();
            }
        };
    }

    private Response getProfileFromAllFrontends() throws IOException {
        Request request = new Request.Builder()
                .get()
                .addHeader("Authorization", "Negotiate AAAA")
                .url("http://localhost:" + HTTP_PORT + QUERY_PLAN_URI + "?query_id=" + NEGOTIATED_QUERY_ID
                        + "&is_request_all_frontend=true&doAs=alice")
                .build();
        return networkClient.newCall(request).execute();
    }

    @Test
    public void testQueryProfileFromLeaderFront() throws Exception {

        new MockUp<ProfileManager>() {
            @Mock
            public String getProfile(String queryId) {
                if (queryId.equalsIgnoreCase("eaff21d2-3734-11ee-909f-8e20563011de")) {
                    String queryProfileStr = "Query:\n" +
                            "  Summary:\n" +
                            "     - Query ID: eaff21d2-3734-11ee-909f-8e20563011de\n" +
                            "     - Start Time: 2023-08-10 12:18:11\n" +
                            "     - End Time: 2023-08-10 12:18:11\n" +
                            "     - Total: 150ms\n" +
                            "     - Query Type: Query\n" +
                            "     - Query State: Finished\n" +
                            "     - StarRocks Version: bugfix2-0da335ff34\n" +
                            "     - User: root\n" +
                            "     - Test: a<b<c\n" +
                            "     - Default Db: ssb\n" +
                            "     - Sql Statement: select count(s_suppkey), count(s_name), count(s_address), count(s_city), " +
                            "count(s_nation), count(s_region), count(s_phone), count(lo_revenue), count(lo_shipmode), " +
                            "count(lo_quantity), count(lo_partkey), count(lo_discount) from lineorder join supplier on " +
                            "lo_suppkey=s_suppkey and lo_partkey<s_suppkey and lo_quantity>100\n" +
                            "     - Variables: parallel_fragment_exec_instance_num=1,max_parallel_scan_instance_num=-1," +
                            "pipeline_dop=0,enable_adaptive_sink_dop=true,enable_runtime_adaptive_dop=false," +
                            "runtime_profile_report_interval=10\n" +
                            "     - Collect Profile Time: 41ms";
                    return queryProfileStr;
                }
                return null;
            }
        };

        Request request = new Request.Builder()
                .get()
                .addHeader("Authorization", rootAuth)
                .url("http://localhost:" + HTTP_PORT + QUERY_PLAN_URI + "?query_id=eaff21d2-3734-11ee-909f-8e20563011de"
                 + "&is_request_all_frontend=true")
                .build();
        Response response = networkClient.newCall(request).execute();
        String respStr = response.body().string();
        Assertions.assertEquals(response.code(), 200);
        Assertions.assertTrue(respStr.contains("Query ID: eaff21d2-3734-11ee-909f-8e20563011de"));
    }

    @Test
    public void testQueryProfileFromFronts() throws Exception {

        Frontend frontend = new Frontend(0, FrontendNodeType.LEADER, "", "localhost", 0);

        new Expectations(GlobalStateMgr.getCurrentState().getNodeMgr()) {
            {

                GlobalStateMgr.getCurrentState().getNodeMgr().getSelfNode();
                minTimes = 1;
                result = new Pair<>(frontend.getHost(), HTTP_PORT);
            }
        };

        new MockUp<RestBaseAction>() {
            @Mock
            public static List<Pair<String, Integer>> getOtherAliveFe() {
                Pair<String, Integer> frontNode = GlobalStateMgr.getCurrentState()
                        .getNodeMgr()
                        .getSelfNode();
                List<Pair<String, Integer>> frontNodes = new ArrayList<>();
                frontNodes.add(frontNode);
                return frontNodes;
            }
        };

        new MockUp<ProfileManager>() {
            int callCount = 0;
            @Mock
            public String getProfile(String queryId) {

                if (callCount <= 0) {
                    callCount++;
                    // Simulate that the profile is not found in the local ProfileManager
                    return null;
                }

                    String queryProfileStr = "Query:\n" +
                            "  Summary:\n" +
                            "     - Query ID: eaff21d2-3734-11ee-909f-8e20563011de\n" +
                            "     - Start Time: 2023-08-10 12:18:11\n" +
                            "     - End Time: 2023-08-10 12:18:11\n" +
                            "     - Total: 150ms\n" +
                            "     - Query Type: Query\n" +
                            "     - Query State: Finished\n" +
                            "     - StarRocks Version: bugfix2-0da335ff34\n" +
                            "     - User: root\n" +
                            "     - Test: a<b<c\n" +
                            "     - Default Db: ssb\n" +
                            "     - Sql Statement: select count(s_suppkey), count(s_name), count(s_address), count(s_city), " +
                            "count(s_nation), count(s_region), count(s_phone), count(lo_revenue), count(lo_shipmode), " +
                            "count(lo_quantity), count(lo_partkey), count(lo_discount) from lineorder join supplier on " +
                            "lo_suppkey=s_suppkey and lo_partkey<s_suppkey and lo_quantity>100\n" +
                            "     - Variables: parallel_fragment_exec_instance_num=1,max_parallel_scan_instance_num=-1," +
                            "pipeline_dop=0,enable_adaptive_sink_dop=true,enable_runtime_adaptive_dop=false," +
                            "runtime_profile_report_interval=10\n" +
                            "     - Collect Profile Time: 41ms";
                    return queryProfileStr;
            }
        };

        Request request = new Request.Builder()
                .get()
                .addHeader("Authorization", rootAuth)
                .url("http://localhost:" + HTTP_PORT + QUERY_PLAN_URI + "?query_id=eaff21d2-3734-11ee-909f-8e20563011de"
                        + "&is_request_all_frontend=true")
                .build();
        Response response = networkClient.newCall(request).execute();
        String respStr = response.body().string();
        RestBaseResultV2<String> queryProfileResult = GsonUtils.GSON.fromJson(
                respStr,
                new TypeToken<RestBaseResultV2<String>>() {
                }.getType());
        Assertions.assertEquals(queryProfileResult.getStatus(), ActionStatus.OK);
        Assertions.assertTrue(queryProfileResult.getResult().contains("Query ID: eaff21d2-3734-11ee-909f-8e20563011de"));
        Assertions.assertThrows(
                JsonSyntaxException.class,
                () -> GsonUtils.GSON.fromJson(queryProfileResult.getResult(), JsonElement.class),
                "Query profile should be plain text, not a JSON object");
    }
}
