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

import com.google.common.base.Strings;
import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.http.BaseRequest;
import com.starrocks.mysql.privilege.AuthPlugin;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.UserIdentity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * Kerberos SPNEGO login of HTTP requests: takes the Negotiate token of a request and resolves the
 * StarRocks user behind it.
 */
public final class KerberosHttpAuthenticator {
    private static final Logger LOG = LogManager.getLogger(KerberosHttpAuthenticator.class);

    private static final String NEGOTIATE_SCHEME = "Negotiate";
    private static final String BASIC_CHALLENGE = "Basic realm=\"\"";
    private static final String NEGOTIATE_CHALLENGE = NEGOTIATE_SCHEME + ", " + BASIC_CHALLENGE;

    /** Authenticated request: the user and the reply token for the WWW-Authenticate header. */
    public record Result(UserIdentity user, byte[] replyToken) {
    }

    /** The authenticated principal is not allowed to act for the user named by {@code doAs}. */
    public static final class ProxyDeniedException extends AccessDeniedException {
        public ProxyDeniedException(String message) {
            super(message);
        }
    }

    private KerberosHttpAuthenticator() {
    }

    /** True when the request carries an {@code Authorization: Negotiate} header. */
    public static boolean isNegotiate(BaseRequest request) {
        return schemeOf(request.getAuthorizationHeader()).equalsIgnoreCase(NEGOTIATE_SCHEME);
    }

    /**
     * Value of the WWW-Authenticate header of a 401. Negotiate is offered to a request that has
     * not tried it yet and is not repeated to one that failed with it.
     */
    public static String challengeFor(BaseRequest request) {
        boolean offerNegotiate = KerberosLoginManager.isHttpSpnegoEnabled() && !isNegotiate(request);
        return offerNegotiate ? NEGOTIATE_CHALLENGE : BASIC_CHALLENGE;
    }

    /**
     * Authenticates the request by its Negotiate token; any failure is an {@link AccessDeniedException}.
     * A request with {@code doAs} is answered as that user, once the principal is a listed proxy.
     */
    public static Result authenticate(BaseRequest request) throws AccessDeniedException {
        byte[] token = negotiateToken(request);
        if (!KerberosLoginManager.isHttpSpnegoEnabled()) {
            throw new AccessDeniedException("kerberos http login is not enabled on this FE");
        }

        GssAcceptor.GssAcceptResult accepted;
        try {
            accepted = GssAcceptor.acceptSingle(token, KerberosLoginManager.httpAcceptorCredential());
        } catch (AuthenticationException e) {
            LOG.warn("negotiate token rejected, remote ip {}: {}", request.getHostString(), e.getMessage());
            throw new AccessDeniedException(e.getMessage());
        }
        String sourcePrincipal = accepted.sourcePrincipal();
        if (sourcePrincipal == null) {
            throw new AccessDeniedException("kerberos handshake completed without a source principal");
        }

        String userName = shortName(sourcePrincipal);
        String doAs = Strings.nullToEmpty(request.getSingleParameter("doAs")).trim();
        if (!doAs.isEmpty()) {
            if (!isProxy(sourcePrincipal)) {
                LOG.warn("principal {} is not allowed to act for user {}, remote ip {}",
                        sourcePrincipal, doAs, request.getHostString());
                throw new ProxyDeniedException(
                        sourcePrincipal + " is not allowed to act for other users (doAs=" + doAs + ")");
            }
            userName = doAs;
        }

        Map.Entry<UserIdentity, UserAuthenticationInfo> account = resolveAccount(userName, request);
        if (account == null) {
            LOG.warn("no StarRocks user identified with kerberos for principal {}, user name '{}', remote ip {}",
                    sourcePrincipal, userName, request.getHostString());
            throw new AccessDeniedException(
                    "no StarRocks user '" + userName + "' identified with kerberos for principal " + sourcePrincipal);
        }
        // A proxied request names its user by doAs, so its account is not matched against the principal.
        if (doAs.isEmpty() && !KerberosAuthenticationProvider.matchesRequestedUser(account.getKey().getUser(),
                account.getValue().getAuthString(), sourcePrincipal)) {
            throw new AccessDeniedException("principal " + sourcePrincipal + " does not match user " + userName);
        }
        return new Result(account.getKey(), accepted.outputToken());
    }

    /**
     * True when the principal is listed in {@code http_kerberos_proxyusers}: an entry with a realm is
     * compared with the whole principal, one without with its first component only.
     */
    public static boolean isProxy(String sourcePrincipal) {
        int serviceSeparator = sourcePrincipal.indexOf('/');
        String firstComponent = shortName(serviceSeparator < 0 ? sourcePrincipal
                : sourcePrincipal.substring(0, serviceSeparator));
        for (String entry : KerberosLoginManager.httpProxyUsers()) {
            if (entry.contains("@") ? entry.equals(sourcePrincipal) : entry.equals(firstComponent)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the Authorization header of the request may be sent to another FE: a Negotiate token
     * is accepted there only when all FEs share the HTTP principal.
     */
    public static boolean isAuthorizationForwardable(BaseRequest request) {
        return !isNegotiate(request) || KerberosLoginManager.isHttpPrincipalShared();
    }

    /** The path of a request forwarded to another FE: it keeps the {@code doAs} of the original one. */
    public static String withDoAs(String queryPath, BaseRequest request) {
        String doAs = Strings.nullToEmpty(request.getSingleParameter("doAs")).trim();
        if (doAs.isEmpty()) {
            return queryPath;
        }
        String separator = queryPath.contains("?") ? "&" : "?";
        return queryPath + separator + "doAs=" + URLEncoder.encode(doAs, StandardCharsets.UTF_8);
    }

    /** The decoded token of a Negotiate header. */
    private static byte[] negotiateToken(BaseRequest request) throws AccessDeniedException {
        String header = Strings.nullToEmpty(request.getAuthorizationHeader()).trim();
        if (!schemeOf(header).equalsIgnoreCase(NEGOTIATE_SCHEME)) {
            throw new AccessDeniedException("not a negotiate request");
        }
        String token = header.substring(NEGOTIATE_SCHEME.length()).trim();
        if (token.isEmpty()) {
            throw new AccessDeniedException("invalid negotiate token");
        }
        try {
            return Base64.getDecoder().decode(token);
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("invalid negotiate token");
        }
    }

    private static String schemeOf(String header) {
        String trimmed = Strings.nullToEmpty(header).trim();
        int space = trimmed.indexOf(' ');
        return space < 0 ? trimmed : trimmed.substring(0, space);
    }

    /**
     * The kerberos account of a user name, or null when there is none identified with kerberos.
     * User names cannot contain '@', so a realm-qualified principal maps to its user part only.
     */
    private static Map.Entry<UserIdentity, UserAuthenticationInfo> resolveAccount(String userName,
            BaseRequest request) {
        Map.Entry<UserIdentity, UserAuthenticationInfo> account = GlobalStateMgr.getCurrentState()
                .getAuthenticationMgr().getBestMatchedUserIdentity(userName, request.getHostString());
        if (account == null || !AuthPlugin.Server.KERBEROS.name().equalsIgnoreCase(
                account.getValue().getAuthPlugin())) {
            return null;
        }
        return account;
    }

    private static String shortName(String principal) {
        int realmSeparator = principal.indexOf('@');
        return realmSeparator < 0 ? principal : principal.substring(0, realmSeparator);
    }
}
