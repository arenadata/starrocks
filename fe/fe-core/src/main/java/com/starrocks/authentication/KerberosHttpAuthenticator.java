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
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalCause;
import com.google.common.cache.RemovalListener;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Kerberos SPNEGO login of HTTP requests: takes the Negotiate token of a request and resolves the
 * StarRocks user behind it.
 */
public final class KerberosHttpAuthenticator {
    private static final Logger LOG = LogManager.getLogger(KerberosHttpAuthenticator.class);

    private static final String NEGOTIATE_SCHEME = "Negotiate";
    private static final String DO_AS_PARAMETER = "doAs";
    /** The user of a request as a gateway that removed its {@code doAs} asserts it, as Knox does. */
    private static final String GATEWAY_USER_PARAMETER = "user.name";
    private static final List<String> IMPERSONATION_PARAMETERS = List.of(DO_AS_PARAMETER, GATEWAY_USER_PARAMETER);
    private static final String BASIC_CHALLENGE = "Basic realm=\"\"";
    private static final List<String> BASIC_CHALLENGES = List.of(BASIC_CHALLENGE);
    private static final List<String> NEGOTIATE_CHALLENGES = List.of(NEGOTIATE_SCHEME, BASIC_CHALLENGE);

    private static final long PENDING_HANDSHAKE_SECONDS = 30;
    private static final long PENDING_HANDSHAKES_MAX = 1000;

    /**
     * Handshakes waiting for the next token of their client, by client address. HTTP carries one
     * token per request, so a handshake that needs a second round lives here until that request.
     */
    private static final Cache<String, GssAcceptor> PENDING_HANDSHAKES = CacheBuilder.newBuilder()
            .maximumSize(PENDING_HANDSHAKES_MAX)
            .expireAfterWrite(PENDING_HANDSHAKE_SECONDS, TimeUnit.SECONDS)
            .removalListener((RemovalListener<String, GssAcceptor>) notification -> {
                // whatever leaves the cache without its client is dropped; an explicit removal hands it over
                if (notification.getCause() != RemovalCause.EXPLICIT) {
                    notification.getValue().close();
                }
            })
            .build();

    /** Authenticated request: the user and the reply token for the WWW-Authenticate header. */
    public record Result(UserIdentity user, byte[] replyToken) {
    }

    /** The authenticated principal is not allowed to act for the user named by {@code doAs}. */
    public static final class ProxyDeniedException extends AccessDeniedException {
        public ProxyDeniedException(String message) {
            super(message);
        }
    }

    /** The handshake is not finished: the client has to answer with the carried token. */
    public static final class ContinueNegotiate extends AccessDeniedException {
        private final byte[] token;

        public ContinueNegotiate(byte[] token) {
            super("kerberos handshake needs another round");
            this.token = token;
        }

        public byte[] token() {
            return token;
        }
    }

    private KerberosHttpAuthenticator() {
    }

    /** True when the request carries an {@code Authorization: Negotiate} header. */
    public static boolean isNegotiate(BaseRequest request) {
        return schemeOf(request.getAuthorizationHeader()).equalsIgnoreCase(NEGOTIATE_SCHEME);
    }

    /**
     * True when the Negotiate header carries no token: the client asks whether the scheme is offered
     * before it gets a ticket for it, as the Hadoop one does.
     */
    public static boolean isNegotiateProbe(BaseRequest request) {
        return isNegotiate(request) && negotiateTokenOf(request).isEmpty();
    }

    /**
     * The user a request asks to act for: with {@code doAs}, or else with {@code user.name} as a
     * gateway that removed the {@code doAs} of the client asserts the user it authenticated.
     * Empty when the request names none.
     */
    public static String doAsUser(BaseRequest request) {
        for (String parameter : IMPERSONATION_PARAMETERS) {
            String user = Strings.nullToEmpty(request.getSingleParameter(parameter)).trim();
            if (!user.isEmpty()) {
                return user;
            }
        }
        return "";
    }

    /** The parameter that names the user to act for: {@code doAs}, or else {@code user.name}. */
    private static String impersonationParameter(BaseRequest request) {
        for (String parameter : IMPERSONATION_PARAMETERS) {
            if (!Strings.nullToEmpty(request.getSingleParameter(parameter)).trim().isEmpty()) {
                return parameter;
            }
        }
        return DO_AS_PARAMETER;
    }

    /** True when the request names the user to act for more than once with one parameter. */
    private static boolean namesSeveralUsers(BaseRequest request) {
        for (String parameter : IMPERSONATION_PARAMETERS) {
            List<String> values = request.getArrayParameter(parameter);
            if (values != null && values.size() > 1) {
                return true;
            }
        }
        return false;
    }

    /**
     * Values of the WWW-Authenticate header of a 401, one field per scheme: clients take the scheme
     * from the first word of a field, so two schemes must not share one. Negotiate is offered to a
     * request that has not tried it with a token and is not repeated to one that failed with it;
     * a bare {@code Authorization: Negotiate} only asks whether the scheme is offered (RFC 4559).
     */
    public static List<String> challengeFor(BaseRequest request, boolean negotiateAllowed) {
        boolean offerNegotiate = negotiateAllowed && KerberosLoginManager.isHttpSpnegoEnabled()
                && !(isNegotiate(request) && !isNegotiateProbe(request));
        return offerNegotiate ? NEGOTIATE_CHALLENGES : BASIC_CHALLENGES;
    }

    /** The WWW-Authenticate field that carries a token to the client, for its mutual authentication or to continue. */
    public static String negotiateHeader(byte[] token) {
        return NEGOTIATE_SCHEME + " " + Base64.getEncoder().encodeToString(token);
    }

    /**
     * Values of the WWW-Authenticate header of the 401 that continues a handshake: the token for the
     * client, and Basic for a client that cannot continue.
     */
    public static List<String> continuationChallenges(byte[] token) {
        return List.of(negotiateHeader(token), BASIC_CHALLENGE);
    }

    /**
     * Authenticates the request by its Negotiate token; any failure is an {@link AccessDeniedException}.
     * A request that names a user with {@code doAs} or {@code user.name} is answered as that user,
     * once the principal is a listed proxy.
     */
    public static Result authenticate(BaseRequest request) throws AccessDeniedException {
        byte[] token = negotiateToken(request);
        if (!KerberosLoginManager.isHttpSpnegoEnabled()) {
            throw new AccessDeniedException("kerberos http login is not enabled on this FE");
        }

        GssAcceptor.GssAcceptResult accepted;
        try {
            accepted = acceptToken(token, request.getHostString());
        } catch (AuthenticationException e) {
            LOG.warn("negotiate token rejected, remote ip {}: {}", request.getHostString(), e.getMessage());
            throw new AccessDeniedException(e.getMessage());
        }
        String sourcePrincipal = accepted.sourcePrincipal();
        if (sourcePrincipal == null) {
            throw new AccessDeniedException("kerberos handshake completed without a source principal");
        }

        // a proxy that appends its own parameter to the one of the client: neither of them is taken
        if (namesSeveralUsers(request)) {
            LOG.warn("principal {} named the user to act for more than once, remote ip {}",
                    sourcePrincipal, request.getHostString());
            throw new ProxyDeniedException("more than one " + DO_AS_PARAMETER + " or " + GATEWAY_USER_PARAMETER
                    + " parameter in the request");
        }

        String doAs = doAsUser(request);
        if (!doAs.isEmpty() && !isProxy(sourcePrincipal)) {
            LOG.warn("principal {} is not allowed to act for user {}, remote ip {}",
                    sourcePrincipal, doAs, request.getHostString());
            throw new ProxyDeniedException(sourcePrincipal + " is not allowed to act for other users ("
                    + impersonationParameter(request) + "=" + doAs + ")");
        }
        String userName = doAs.isEmpty() ? shortName(sourcePrincipal) : doAs;

        Map.Entry<UserIdentity, UserAuthenticationInfo> account = doAs.isEmpty()
                ? accountForPrincipal(sourcePrincipal, request) : resolveAccount(doAs, request);
        if (account == null) {
            LOG.warn("no StarRocks user identified with kerberos for principal {}, user name '{}', remote ip {}",
                    sourcePrincipal, userName, request.getHostString());
            throw new AccessDeniedException(
                    "no StarRocks user '" + userName + "' identified with kerberos for principal " + sourcePrincipal);
        }
        return new Result(account.getKey(), accepted.outputToken());
    }

    /**
     * Feeds the token to the handshake of the client. A handshake that its first token leaves
     * unfinished, as SPNEGO mechanism negotiation does, is kept for the next request of the client.
     */
    private static GssAcceptor.GssAcceptResult acceptToken(byte[] token, String client)
            throws AuthenticationException, AccessDeniedException {
        // taken out of the cache in one step, so concurrent requests of one client never share it;
        // it is disposed here and not by a removal
        GssAcceptor pending = PENDING_HANDSHAKES.asMap().remove(client);

        GssAcceptor acceptor;
        if (pending != null && isContinuation(token)) {
            acceptor = pending;
        } else {
            if (pending != null) {
                pending.close();
            }
            acceptor = new GssAcceptor(KerberosLoginManager.httpAcceptorCredential());
        }

        GssAcceptor.GssAcceptResult result;
        try {
            result = acceptor.accept(token);
            if (result.established()) {
                acceptor.close();
                return result;
            }
            if (result.outputToken() == null || result.outputToken().length == 0) {
                throw new AuthenticationException(
                        "kerberos handshake did not complete and has no token for the client");
            }
        } catch (AuthenticationException | RuntimeException e) {
            acceptor.close();
            throw e;
        }
        PENDING_HANDSHAKES.put(client, acceptor);
        throw new ContinueNegotiate(result.outputToken());
    }

    /** True for a NegTokenResp of SPNEGO, the token that answers an earlier one; no first token starts so. */
    private static boolean isContinuation(byte[] token) {
        return token.length > 0 && (token[0] == (byte) 0xA1 || token[0] == 0x61);
    }

    /** Test-only: closes and forgets the handshakes that wait for their clients. */
    static void resetForTest() {
        PENDING_HANDSHAKES.asMap().values().forEach(GssAcceptor::close);
        PENDING_HANDSHAKES.invalidateAll();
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

    /** The path of a request forwarded to another FE: it keeps the user to act for of the original one. */
    public static String withDoAs(String queryPath, BaseRequest request) {
        String doAs = doAsUser(request);
        if (doAs.isEmpty()) {
            return queryPath;
        }
        String separator = queryPath.contains("?") ? "&" : "?";
        return queryPath + separator + "doAs=" + URLEncoder.encode(doAs, StandardCharsets.UTF_8);
    }

    /** The decoded token of a Negotiate header that carries one. */
    private static byte[] negotiateToken(BaseRequest request) throws AccessDeniedException {
        if (isNegotiateProbe(request)) {
            throw new AccessDeniedException("no kerberos ticket in the negotiate header");
        }
        if (!isNegotiate(request)) {
            throw new AccessDeniedException("not a negotiate request");
        }
        try {
            return Base64.getDecoder().decode(negotiateTokenOf(request));
        } catch (IllegalArgumentException e) {
            throw new AccessDeniedException("invalid negotiate token");
        }
    }

    /** The text after the scheme word of a Negotiate header, empty for any other header. */
    private static String negotiateTokenOf(BaseRequest request) {
        String header = Strings.nullToEmpty(request.getAuthorizationHeader()).trim();
        if (!schemeOf(header).equalsIgnoreCase(NEGOTIATE_SCHEME)) {
            return "";
        }
        return header.substring(NEGOTIATE_SCHEME.length()).trim();
    }

    private static String schemeOf(String header) {
        String trimmed = Strings.nullToEmpty(header).trim();
        int space = trimmed.indexOf(' ');
        return space < 0 ? trimmed : trimmed.substring(0, space);
    }

    /**
     * The kerberos account of a principal: the account named by its user part when that matches the
     * principal, or else the account pinned to the principal with AS. A principal pinned to several
     * users maps to none of them, and a user name that resolves to another account of that user
     * does not take the principal.
     */
    private static Map.Entry<UserIdentity, UserAuthenticationInfo> accountForPrincipal(String principal,
            BaseRequest request) throws AccessDeniedException {
        Map.Entry<UserIdentity, UserAuthenticationInfo> account = resolveAccount(shortName(principal), request);
        if (account != null && isBoundTo(account, principal)) {
            return account;
        }

        Set<String> pinnedUsers = GlobalStateMgr.getCurrentState().getAuthenticationMgr()
                .getUsersPinnedToPrincipal(principal, request.getHostString());
        if (pinnedUsers.size() > 1) {
            throw new AccessDeniedException(
                    "principal " + principal + " is pinned to several StarRocks users " + pinnedUsers);
        }
        if (pinnedUsers.isEmpty()) {
            return null;
        }
        account = resolveAccount(pinnedUsers.iterator().next(), request);
        return account != null && isBoundTo(account, principal) ? account : null;
    }

    /** True when the account is the one the principal belongs to: by its name, or by the AS it is pinned with. */
    private static boolean isBoundTo(Map.Entry<UserIdentity, UserAuthenticationInfo> account, String principal) {
        return KerberosAuthenticationProvider.matchesRequestedUser(account.getKey().getUser(),
                account.getValue().getAuthString(), principal);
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
