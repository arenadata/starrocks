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

import com.starrocks.common.ErrorCode;
import com.starrocks.common.security.KerberosLoginManager;
import com.starrocks.mysql.MysqlCodec;
import com.starrocks.qe.ConnectContext;
import com.starrocks.sql.ast.UserIdentity;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * MariaDB auth_gssapi dialect: the switch packet names the client plugin
 * "auth_gssapi_client" and carries "SPN NUL mech" as plugin data; the auth response
 * holds the first raw GSS token, and further tokens are exchanged over the mysql
 * channel until the context is established.
 * A client that announced the client plugin "auth_gssapi_client" itself gets the SPN in an AuthMoreData
 * packet instead.
 * The provider of a kerberos account checks the source principal against the account; the provider
 * of a security integration of type kerberos takes the user from the principal by {@link KerberosLogin}.
 */
public class KerberosAuthenticationProvider implements AuthenticationProvider {
    private static final int MAX_GSS_ROUNDS = 10;

    private final String authString;
    private final boolean integration;

    public KerberosAuthenticationProvider(String authString) {
        this(authString, false);
    }

    private KerberosAuthenticationProvider(String authString, boolean integration) {
        this.authString = authString;
        this.integration = integration;
    }

    /** The provider of a security integration of type kerberos. */
    public static KerberosAuthenticationProvider forIntegration() {
        return new KerberosAuthenticationProvider(null, true);
    }

    @Override
    public byte[] authSwitchRequestPacket(ConnectContext context, String user, String host)
            throws AuthenticationException {
        String spn;
        try {
            spn = KerberosLoginManager.servicePrincipal();
        } catch (IOException e) {
            throw new AuthenticationException(
                    "failed to resolve the kerberos service principal: " + e.getMessage());
        }
        if (spn.isEmpty()) {
            throw new AuthenticationException("kerberos_principal is not configured on this FE");
        }
        return GssWireCodec.authSwitchData(spn, "");
    }

    @Override
    public byte[] authMoreDataPacket(ConnectContext context, String user, String host) throws AuthenticationException {
        // a client that announced auth_gssapi_client itself waits for the SPN in an AuthMoreData packet
        return authSwitchRequestPacket(context, user, host);
    }

    @Override
    public void authenticate(ConnectContext context, UserIdentity userIdentity, byte[] authResponse)
            throws AuthenticationException {
        if (integration) {
            UserIdentity user = authenticateAndGetUser(context, userIdentity.getUser(), userIdentity.getHost(),
                    authResponse);
            // a ticket that belongs to an account of this cluster does not authenticate the ephemeral user asked for
            if (!user.isEphemeral()) {
                throw new AuthenticationException(ErrorCode.ERR_AUTHENTICATION_FAIL, userIdentity.getUser(), "YES");
            }
            return;
        }
        String srcPrincipal = acceptGssTokens(context, authResponse);
        String requestedUser = userIdentity.getUser();
        if (!matchesRequestedUser(requestedUser, authString, srcPrincipal)) {
            throw new AuthenticationException(ErrorCode.ERR_AUTHENTICATION_FAIL, requestedUser, "YES");
        }
    }

    /**
     * The provider of a security integration takes the user from the source principal by the rule of
     * {@link KerberosLogin}; the principal has to carry the requested user name. The provider of an
     * account answers as the default does.
     */
    @Override
    public UserIdentity authenticateAndGetUser(ConnectContext context, String user, String remoteHost,
                                               byte[] authResponse) throws AuthenticationException {
        if (!integration) {
            return AuthenticationProvider.super.authenticateAndGetUser(context, user, remoteHost, authResponse);
        }
        String principal = acceptGssTokens(context, authResponse);
        if (principal == null || !user.equals(KerberosLogin.userNameOf(principal))) {
            throw new AuthenticationException(ErrorCode.ERR_AUTHENTICATION_FAIL, user, "YES");
        }
        KerberosLogin login = KerberosLogin.ofPrincipal(principal, remoteHost);
        if (login == null) {
            throw new AuthenticationException(ErrorCode.ERR_AUTHENTICATION_FAIL, user, "YES");
        }
        return login.user();
    }

    /**
     * MariaDB auth_gssapi semantics: a non-empty authString pins the full principal;
     * otherwise the requested user matches the GSS source name exactly or up to the
     * realm separator.
     */
    public static boolean matchesRequestedUser(String requestedUser, String authString, String srcPrincipal) {
        if (srcPrincipal == null) {
            return false;
        }
        if (authString != null && !authString.isEmpty()) {
            return srcPrincipal.equals(authString);
        }
        return srcPrincipal.equals(requestedUser) || srcPrincipal.startsWith(requestedUser + "@");
    }

    /** The source principal of the GSS handshake over the mysql channel. */
    private String acceptGssTokens(ConnectContext context, byte[] firstToken)
            throws AuthenticationException {
        if (!KerberosLoginManager.isLoggedIn()) {
            throw new AuthenticationException("kerberos login is not enabled on this FE");
        }
        if (firstToken == null || firstToken.length == 0) {
            throw new AuthenticationException("empty kerberos token");
        }
        try (GssAcceptor gss = new GssAcceptor(KerberosLoginManager.acceptorCredential())) {
            byte[] token = firstToken;
            for (int round = 0; ; round++) {
                if (round >= MAX_GSS_ROUNDS) {
                    throw new AuthenticationException(
                            "kerberos handshake did not complete in " + MAX_GSS_ROUNDS + " rounds");
                }
                GssAcceptor.GssAcceptResult result = gss.accept(token);
                if (result.outputToken() != null && result.outputToken().length > 0) {
                    // tokens whose first byte collides with OK/ERR/AuthSwitch headers are 0x01-escaped
                    context.getMysqlChannel()
                            .sendAndFlush(ByteBuffer.wrap(GssWireCodec.escapeServerToken(result.outputToken())));
                }
                if (result.established()) {
                    return result.sourcePrincipal();
                }
                ByteBuffer next = context.getMysqlChannel().fetchOnePacket();
                if (next == null) {
                    throw new AuthenticationException(
                            "client closed the connection during the kerberos handshake");
                }
                token = MysqlCodec.readEofString(next);
            }
        } catch (IOException e) {
            throw new AuthenticationException("kerberos handshake IO failed: " + e.getMessage());
        }
    }
}
