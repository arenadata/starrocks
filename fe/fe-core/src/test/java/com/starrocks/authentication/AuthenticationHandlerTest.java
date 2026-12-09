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

package com.starrocks.authentication;

import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.common.Pair;
import com.starrocks.mysql.MysqlPassword;
import com.starrocks.persist.EditLog;
import com.starrocks.qe.ConnectContext;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.analyzer.Analyzer;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.ast.UserAuthOption;
import com.starrocks.sql.ast.UserIdentity;
import com.starrocks.sql.parser.NodePosition;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.spy;

public class AuthenticationHandlerTest {
    @BeforeEach
    public void setUp() throws Exception {
        // Mock EditLog
        EditLog editLog = spy(new EditLog(null));
        doNothing().when(editLog).logEdit(anyShort(), any());
        GlobalStateMgr.getCurrentState().setEditLog(editLog);

        new MockUp<LDAPGroupProvider>() {
            @Mock
            public void init() throws DdlException {
                // do nothing
            }

            @Mock
            public void destroy() {
            }
        };
    }

    @Test
    public void testLdapDNMappingGroup() throws Exception {
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);
        CreateUserStmt stmt = new CreateUserStmt(
                new UserIdentity("ldap_user", "%"),
                true,
                new UserAuthOption("AUTHENTICATION_LDAP_SIMPLE",
                        "uid=ldap_user,ou=company,dc=example,dc=com",
                        false, NodePosition.ZERO),
                List.of(), Map.of(), NodePosition.ZERO);
        Analyzer.analyze(stmt, new ConnectContext());

        authenticationMgr.createUser(stmt);

        new MockUp<LDAPAuthProvider>() {
            @Mock
            private void checkPassword(String dn, String password) throws Exception {
                // mock: always success
            }

            @Mock
            private String findUserDNByRoot(String user) throws Exception {
                return "uid=test,ou=People,dc=starrocks,dc=com";
            }
        };

        Map<String, String> properties = new HashMap<>();
        properties.put(GroupProvider.GROUP_PROVIDER_PROPERTY_TYPE_KEY, "ldap");
        properties.put(LDAPGroupProvider.LDAP_USER_SEARCH_ATTR, "uid");

        String groupName = "ldap_group_provider";
        authenticationMgr.replayCreateGroupProvider(groupName, properties);
        Config.group_provider = new String[] {groupName};
        LDAPGroupProvider ldapGroupProvider = (LDAPGroupProvider) authenticationMgr.getGroupProvider(groupName);

        Map<String, Set<String>> groups = new HashMap<>();
        groups.put("ldap_user", Set.of("group1", "group2"));
        groups.put("uid=ldap_user,ou=company,dc=example,dc=com", Set.of("group3", "group4"));
        groups.put("u1", Set.of("group5"));
        groups.put("u2", Set.of("group6"));
        ldapGroupProvider.setUserToGroupCache(groups);

        ConnectContext context = new ConnectContext();
        AuthenticationHandler.authenticate(context, "ldap_user", "%", "\0".getBytes(StandardCharsets.UTF_8));

        Assertions.assertEquals("ldap_user", context.getQualifiedUser());
        Assertions.assertEquals("uid=ldap_user,ou=company,dc=example,dc=com", context.getDistinguishedName());

        Assertions.assertEquals(Set.of("group1", "group2"),
                ldapGroupProvider.getGroup(context.getCurrentUserIdentity(), context.getDistinguishedName()));

        properties = new HashMap<>();
        properties.put(GroupProvider.GROUP_PROVIDER_PROPERTY_TYPE_KEY, "ldap");

        groupName = "ldap_group_provider2";
        authenticationMgr.replayCreateGroupProvider(groupName, properties);
        Config.group_provider = new String[] {groupName};
        LDAPGroupProvider ldapGroupProvider2 = (LDAPGroupProvider) authenticationMgr.getGroupProvider(groupName);

        Map<String, Set<String>> groups2 = new HashMap<>();
        groups2.put("ldap_user", Set.of("group1", "group2"));
        groups2.put("uid=ldap_user,ou=company,dc=example,dc=com", Set.of("group3", "group4"));
        groups2.put("u1", Set.of("group5"));
        groups2.put("u2", Set.of("group6"));
        ldapGroupProvider2.setUserToGroupCache(groups2);
        Assertions.assertEquals(Set.of("group3", "group4"),
                ldapGroupProvider2.getGroup(context.getCurrentUserIdentity(), context.getDistinguishedName()));
    }

    @Test
    public void testNativeLoginTakesTheGroupProvidersOfTheUser() throws Exception {
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);
        String[] savedGroupProvider = Config.group_provider;
        Config.group_provider = new String[] {"default_groups"};
        try {
            ldapGroupProvider(authenticationMgr, "own_groups", Map.of("u1", Set.of("own")));
            ldapGroupProvider(authenticationMgr, "default_groups",
                    Map.of("u1", Set.of("default"), "u2", Set.of("default")));

            createUser(authenticationMgr, "u1", Map.of("group_provider", "own_groups"));
            createUser(authenticationMgr, "u2", Map.of());

            ConnectContext asU1 = new ConnectContext();
            AuthenticationHandler.authenticate(asU1, "u1", "%", MysqlPassword.EMPTY_PASSWORD);
            Assertions.assertEquals(Set.of("own"), asU1.getGroups());

            // a user without the property keeps the FE default list
            ConnectContext asU2 = new ConnectContext();
            AuthenticationHandler.authenticate(asU2, "u2", "%", MysqlPassword.EMPTY_PASSWORD);
            Assertions.assertEquals(Set.of("default"), asU2.getGroups());

            // the property belongs to the user name, whatever host the account accepts
            Assertions.assertEquals(List.of("own_groups"),
                    authenticationMgr.getGroupProviderNamesForUser(new UserIdentity("u1", "10.0.0.1")));
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    @Test
    public void testAGoneProviderOfTheUserIsNotReplacedByTheDefaultList() throws Exception {
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);
        String[] savedGroupProvider = Config.group_provider;
        Config.group_provider = new String[] {"default_groups"};
        try {
            ldapGroupProvider(authenticationMgr, "own_groups", Map.of("u1", Set.of("own")));
            ldapGroupProvider(authenticationMgr, "kept_groups", Map.of("u1", Set.of("kept")));
            ldapGroupProvider(authenticationMgr, "default_groups", Map.of("u1", Set.of("default")));
            createUser(authenticationMgr, "u1", Map.of("group_provider", "own_groups,kept_groups"));

            // the provider that is gone costs its groups; the rest of the list stands and the FE default stays out
            authenticationMgr.replayDropGroupProvider("own_groups");
            ConnectContext context = new ConnectContext();
            AuthenticationHandler.authenticate(context, "u1", "%", MysqlPassword.EMPTY_PASSWORD);
            Assertions.assertEquals(Set.of("kept"), context.getGroups());

            // an empty value puts the account back on the FE default list
            authenticationMgr.updateUserProperty("u1",
                    List.of(new Pair<>(UserProperty.PROP_GROUP_PROVIDER, "")));
            context = new ConnectContext();
            AuthenticationHandler.authenticate(context, "u1", "%", MysqlPassword.EMPTY_PASSWORD);
            Assertions.assertEquals(Set.of("default"), context.getGroups());
        } finally {
            Config.group_provider = savedGroupProvider;
        }
    }

    private static void ldapGroupProvider(AuthenticationMgr authenticationMgr, String name,
                                          Map<String, Set<String>> groups) {
        authenticationMgr.replayCreateGroupProvider(name,
                Map.of("type", "ldap", LDAPGroupProvider.LDAP_USER_SEARCH_ATTR, "uid"));
        ((LDAPGroupProvider) authenticationMgr.getGroupProvider(name)).setUserToGroupCache(new HashMap<>(groups));
    }

    private static void createUser(AuthenticationMgr authenticationMgr, String name, Map<String, String> properties)
            throws Exception {
        CreateUserStmt stmt = new CreateUserStmt(new UserIdentity(name, "%"), true, null, List.of(), properties,
                NodePosition.ZERO);
        Analyzer.analyze(stmt, new ConnectContext());
        authenticationMgr.createUser(stmt);
    }
}
