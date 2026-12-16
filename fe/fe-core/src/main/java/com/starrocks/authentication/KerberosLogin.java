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

import com.starrocks.mysql.privilege.AuthPlugin;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.analyzer.FeNameFormat;
import com.starrocks.sql.ast.UserIdentity;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The user a kerberos principal logs in as: the account bound to the principal, or an ephemeral user of
 * the security integration of type kerberos that has a place in the authentication chain. A login under
 * an account has no integration. The integration takes only a name that no account has: an account
 * decides for its name from whichever host the request comes.
 */
public record KerberosLogin(UserIdentity user, SecurityIntegration integration) {

    /** The user name of the principal: everything before the realm, the instance after the slash included. */
    public static String userNameOf(String principal) {
        int realmSeparator = principal.indexOf('@');
        return realmSeparator < 0 ? principal : principal.substring(0, realmSeparator);
    }

    /**
     * The login of the principal from the remote host, or null when it has none: no account bound to the
     * principal accepts logins from the host, the name of the principal belongs to an account it is not
     * bound to, or no integration of the chain takes the name.
     */
    public static KerberosLogin ofPrincipal(String principal, String remoteHost) throws AuthenticationException {
        AuthenticationMgr authenticationMgr = GlobalStateMgr.getCurrentState().getAuthenticationMgr();
        String userName = userNameOf(principal);

        Map.Entry<UserIdentity, UserAuthenticationInfo> account = resolveAccount(userName, remoteHost);
        if (account != null && isBoundTo(account, principal)) {
            return new KerberosLogin(account.getKey(), null);
        }

        Set<String> pinnedUsers = authenticationMgr.getUsersPinnedToPrincipal(principal);
        if (pinnedUsers.size() > 1) {
            throw new AuthenticationException(
                    "principal " + principal + " is pinned to several StarRocks users " + pinnedUsers);
        }
        if (pinnedUsers.size() == 1) {
            // the pinned account is entered by its name, and only from a host it accepts
            account = resolveAccount(pinnedUsers.iterator().next(), remoteHost);
            return account != null && isBoundTo(account, principal)
                    ? new KerberosLogin(account.getKey(), null) : null;
        }

        // a name that belongs to an account keeps its name from the integration, whichever host the
        // account accepts
        if (authenticationMgr.doesUserNameExist(userName) || !FeNameFormat.isUserName(userName)) {
            return null;
        }
        SecurityIntegration integration = authenticationMgr.getKerberosIntegrationInChain();
        if (integration == null) {
            return null;
        }
        return new KerberosLogin(UserIdentity.createEphemeralUserIdent(userName, remoteHost), integration);
    }

    /**
     * The login of the user name a gateway asserts for an authenticated principal: the kerberos account
     * of the name that accepts logins from the host, or a user of the integration when no account has
     * the name; null when an account of the name refuses the host or is of another type, and when
     * nothing takes the name.
     */
    public static KerberosLogin ofUserName(String userName, String remoteHost) {
        AuthenticationMgr authenticationMgr = GlobalStateMgr.getCurrentState().getAuthenticationMgr();
        Map.Entry<UserIdentity, UserAuthenticationInfo> account =
                authenticationMgr.getBestMatchedUserIdentity(userName, remoteHost);
        if (account != null) {
            return isKerberosAccount(account) ? new KerberosLogin(account.getKey(), null) : null;
        }
        SecurityIntegration integration = authenticationMgr.getKerberosIntegrationInChain();
        if (integration == null || !FeNameFormat.isUserName(userName)
                || authenticationMgr.doesUserNameExist(userName)) {
            return null;
        }
        return new KerberosLogin(UserIdentity.createEphemeralUserIdent(userName, remoteHost), integration);
    }

    /** Names of the group providers whose groups the user carries: those of the account, or of the integration. */
    public List<String> groupProviderNames() {
        return integration == null
                ? GlobalStateMgr.getCurrentState().getAuthenticationMgr().getGroupProviderNamesForUser(user)
                : integration.getGroupProviderName();
    }

    /** The groups the integration admits; empty for a login under an account. */
    public List<String> permittedGroups() {
        return integration == null ? List.of() : integration.getGroupAllowedLoginList();
    }

    /**
     * The kerberos account of a user name, or null when there is none identified with kerberos.
     */
    private static Map.Entry<UserIdentity, UserAuthenticationInfo> resolveAccount(String userName,
                                                                                   String remoteHost) {
        Map.Entry<UserIdentity, UserAuthenticationInfo> account = GlobalStateMgr.getCurrentState()
                .getAuthenticationMgr().getBestMatchedUserIdentity(userName, remoteHost);
        return isKerberosAccount(account) ? account : null;
    }

    private static boolean isKerberosAccount(Map.Entry<UserIdentity, UserAuthenticationInfo> account) {
        return account != null && AuthPlugin.Server.KERBEROS.name().equalsIgnoreCase(
                account.getValue().getAuthPlugin());
    }

    /** True when the account is the one the principal belongs to: by its name, or by the AS it is pinned with. */
    private static boolean isBoundTo(Map.Entry<UserIdentity, UserAuthenticationInfo> account, String principal) {
        return KerberosAuthenticationProvider.matchesRequestedUser(account.getKey().getUser(),
                account.getValue().getAuthString(), principal);
    }
}
