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

import org.ietf.jgss.GSSContext;
import org.ietf.jgss.GSSCredential;
import org.ietf.jgss.GSSException;
import org.ietf.jgss.GSSManager;

/**
 * Acceptor side of a GSS (Kerberos) handshake, independent of the transport: {@link #accept} takes
 * one client token and returns the token for the client, if any. The mysql auth_gssapi plugin
 * exchanges the tokens over the mysql channel, the HTTP SPNEGO login carries a single token.
 */
public final class GssAcceptor implements AutoCloseable {
    /**
     * Outcome of one round: whether the context got established, the client principal once it
     * did, and the token to send back to the client.
     */
    public record GssAcceptResult(boolean established, String sourcePrincipal, byte[] outputToken) {
    }

    private final GSSContext context;

    public GssAcceptor(GSSCredential acceptorCredential) throws AuthenticationException {
        try {
            context = GSSManager.getInstance().createContext(acceptorCredential);
        } catch (GSSException e) {
            throw new AuthenticationException("failed to create the gss acceptor context: " + e.getMessage());
        }
    }

    /** Feeds one client token. */
    public GssAcceptResult accept(byte[] token) throws AuthenticationException {
        try {
            byte[] outputToken = context.acceptSecContext(token, 0, token.length);
            boolean established = context.isEstablished();
            String sourcePrincipal = established && context.getSrcName() != null
                    ? context.getSrcName().toString() : null;
            return new GssAcceptResult(established, sourcePrincipal, outputToken);
        } catch (GSSException e) {
            throw new AuthenticationException("kerberos handshake failed: " + e.getMessage());
        }
    }

    /**
     * Accepts a handshake that completes within a single token, as HTTP SPNEGO does, and returns
     * its result.
     */
    public static GssAcceptResult acceptSingle(byte[] token, GSSCredential acceptorCredential)
            throws AuthenticationException {
        try (GssAcceptor acceptor = new GssAcceptor(acceptorCredential)) {
            GssAcceptResult result = acceptor.accept(token);
            if (!result.established()) {
                throw new AuthenticationException("kerberos handshake did not complete in one round");
            }
            return result;
        }
    }

    @Override
    public void close() {
        try {
            context.dispose();
        } catch (GSSException ignored) {
            // the context belongs to one handshake; nothing to salvage
        }
    }
}
