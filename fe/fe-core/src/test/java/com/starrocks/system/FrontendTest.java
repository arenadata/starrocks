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


package com.starrocks.system;

import com.starrocks.ha.FrontendNodeType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class FrontendTest {
    
    @Test
    public void testFeUpdate() {
        Frontend fe = new Frontend(FrontendNodeType.FOLLOWER, "name", "testHost", 1110);
        fe.updateHostAndEditLogPort("modifiedHost", 2110);
        Assertions.assertEquals("modifiedHost", fe.getHost());
        Assertions.assertTrue(fe.getEditLogPort() == 2110);
    }

    @Test
    public void testHbStatusBadNeedSync() {
        FrontendHbResponse hbResponse = new FrontendHbResponse("BAD", "");
        
        Frontend fe = new Frontend(FrontendNodeType.FOLLOWER, "name", "testHost", 1110);
        boolean needSync = fe.handleHbResponse(hbResponse, true);
        Assertions.assertTrue(needSync);
    }

    @Test
    public void testAliveGenerationTracksOnlyLocalRecovery() {
        Frontend fe = new Frontend(FrontendNodeType.FOLLOWER, "name", "testHost", 1110);
        Assertions.assertEquals(0, fe.getAliveGeneration());

        fe.handleHbResponse(okHeartbeat(fe), true);
        Assertions.assertTrue(fe.isAlive());
        Assertions.assertEquals(0, fe.getAliveGeneration());

        fe.setAlive(false);
        fe.handleHbResponse(okHeartbeat(fe), false);
        Assertions.assertEquals(1, fe.getAliveGeneration());
        fe.handleHbResponse(okHeartbeat(fe), false);
        Assertions.assertEquals(1, fe.getAliveGeneration());
    }

    private static FrontendHbResponse okHeartbeat(Frontend fe) {
        return new FrontendHbResponse(fe.getNodeName(), 9030, 9020, 1, System.currentTimeMillis(),
                1, "test", 0.5f, 1, null);
    }
}
