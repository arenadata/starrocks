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

package com.starrocks.common.security;

import com.google.common.base.Splitter;
import com.starrocks.authentication.AuthenticationException;
import com.starrocks.common.Config;
import com.starrocks.common.InvalidConfException;
import com.starrocks.common.util.Daemon;
import com.sun.security.auth.module.Krb5LoginModule;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.security.SecurityUtil;
import org.apache.hadoop.security.UserGroupInformation;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.ietf.jgss.GSSCredential;
import org.ietf.jgss.GSSManager;
import org.ietf.jgss.Oid;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.UndeclaredThrowableException;
import java.net.InetAddress;
import java.security.PrivilegedActionException;
import java.security.PrivilegedExceptionAction;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.security.auth.Subject;
import javax.security.auth.kerberos.KerberosPrincipal;
import javax.security.auth.kerberos.KeyTab;
import javax.security.auth.login.LoginException;

/**
 * Logs the FE process in to Kerberos from a keytab and keeps the ticket fresh, so that every
 * outgoing Hadoop interaction (HDFS, Hive Metastore, Ranger Admin) authenticates as the service
 * principal without an externally maintained ticket cache.
 * <p>
 * The feature is off unless both {@code kerberos_principal} and {@code kerberos_keytab} are set;
 * when off, nothing here touches the global {@link UserGroupInformation} state.
 * <p>
 * A second, independent login from {@code http_kerberos_principal} and
 * {@code http_kerberos_keytab} holds the acceptor keys of the HTTP SPNEGO service principal. It
 * never touches {@link UserGroupInformation}.
 */
public class KerberosLoginManager {
    private static final Logger LOG = LogManager.getLogger(KerberosLoginManager.class);

    private static final String AUTHENTICATION_KEY = "hadoop.security.authentication";
    private static final String KERBEROS_AUTHENTICATION = "kerberos";
    private static final String RELOGIN_DAEMON_NAME = "kerberos-relogin";

    private static boolean loggedIn = false;
    private static Daemon reloginDaemon = null;
    private static volatile GSSCredential acceptorCredential = null;

    private static volatile boolean httpLoggedIn = false;
    private static HttpLogin httpLogin = null;
    private static volatile GSSCredential httpAcceptorCredential = null;

    private KerberosLoginManager() {
    }

    /**
     * Must be called before anything else touches {@link UserGroupInformation}, otherwise Hadoop
     * caches a login user built from the ambient environment.
     */
    public static synchronized void loginIfConfigured() throws InvalidConfException, IOException {
        boolean jvmLoginNeeded = !loggedIn && (!Config.kerberos_principal.trim().isEmpty()
                || !Config.kerberos_keytab.trim().isEmpty());
        boolean httpLoginNeeded = !httpLoggedIn && (!Config.http_kerberos_principal.trim().isEmpty()
                || !Config.http_kerberos_keytab.trim().isEmpty()
                || !Config.http_kerberos_proxyusers.trim().isEmpty());
        if (!jvmLoginNeeded && !httpLoginNeeded) {
            return;
        }

        if (jvmLoginNeeded) {
            String principal = Config.kerberos_principal.trim();
            String keytab = Config.kerberos_keytab.trim();
            if (principal.isEmpty() || keytab.isEmpty()) {
                throw new InvalidConfException(
                        "kerberos_principal and kerberos_keytab must both be set to enable Kerberos login");
            }
            File keytabFile = new File(keytab);
            if (!keytabFile.isFile() || !keytabFile.canRead()) {
                throw new InvalidConfException("kerberos_keytab is not a readable file: " + keytab);
            }

            String resolvedPrincipal =
                    SecurityUtil.getServerPrincipal(principal, InetAddress.getLocalHost().getCanonicalHostName());

            // Keeps whatever core-site.xml on the classpath provides (auth_to_local rules and such)
            // and only forces the authentication method.
            Configuration conf = new Configuration();
            conf.set(AUTHENTICATION_KEY, KERBEROS_AUTHENTICATION);
            UserGroupInformation.setConfiguration(conf);
            UserGroupInformation.loginUserFromKeytab(resolvedPrincipal, keytab);
            loggedIn = true;

            LOG.info("Kerberos login succeeded, principal: {}, keytab: {}", resolvedPrincipal, keytab);
        }

        if (httpLoginNeeded) {
            httpLogin = loginHttp();
            httpLoggedIn = true;
        }

        if (reloginDaemon == null && (loggedIn || httpLoggedIn)) {
            reloginDaemon = new ReloginDaemon(Config.kerberos_relogin_check_interval_second * 1000L);
            reloginDaemon.start();
        }
    }

    /**
     * Logs in from the HTTP SPNEGO keytab. Independent of the login above: the two pairs may be
     * configured in any combination.
     */
    private static HttpLogin loginHttp() throws InvalidConfException, IOException {
        String principal = Config.http_kerberos_principal.trim();
        String keytab = Config.http_kerberos_keytab.trim();
        if (principal.isEmpty() != keytab.isEmpty()) {
            throw new InvalidConfException(
                    "http_kerberos_principal and http_kerberos_keytab must both be set to enable the HTTP Kerberos login");
        }
        if (principal.isEmpty()) {
            throw new InvalidConfException(
                    "http_kerberos_proxyusers requires http_kerberos_principal and http_kerberos_keytab");
        }
        File keytabFile = new File(keytab);
        if (!keytabFile.isFile() || !keytabFile.canRead()) {
            throw new InvalidConfException("http_kerberos_keytab is not a readable file: " + keytab);
        }
        String resolvedPrincipal =
                SecurityUtil.getServerPrincipal(principal, InetAddress.getLocalHost().getCanonicalHostName());
        HttpLogin login = HttpLogin.perform(resolvedPrincipal, keytab);
        LOG.info("HTTP Kerberos login succeeded, principal: {}, keytab: {}", resolvedPrincipal, keytab);
        return login;
    }

    public static synchronized boolean isLoggedIn() {
        return loggedIn;
    }

    /**
     * Cached ACCEPT_ONLY krb5 credential built from the login Subject, used by the
     * auth_gssapi client authentication plugin.
     */
    public static GSSCredential acceptorCredential() throws AuthenticationException {
        GSSCredential cached = acceptorCredential;
        if (cached != null) {
            return cached;
        }
        synchronized (KerberosLoginManager.class) {
            if (acceptorCredential == null) {
                if (!isLoggedIn()) {
                    throw new AuthenticationException("kerberos login is not enabled on this FE");
                }
                try {
                    acceptorCredential = UserGroupInformation.getLoginUser().doAs(
                            (PrivilegedExceptionAction<GSSCredential>) () -> GSSManager.getInstance().createCredential(
                                    null, GSSCredential.DEFAULT_LIFETIME, new Oid("1.2.840.113554.1.2.2"),
                                    GSSCredential.ACCEPT_ONLY));
                } catch (IOException | InterruptedException | RuntimeException e) {
                    // hadoop doAs rethrows undeclared checked exceptions (e.g. GSSException)
                    // wrapped in UndeclaredThrowableException
                    Throwable cause = (e instanceof UndeclaredThrowableException && e.getCause() != null)
                            ? e.getCause() : e;
                    throw new AuthenticationException(
                            "failed to create the kerberos acceptor credential: " + cause.getMessage());
                }
            }
            return acceptorCredential;
        }
    }

    /**
     * Test-only: drops the credential cache, the login state and the relogin daemon, and
     * resets UserGroupInformation — without the UGI reset the JVM caches the login user
     * across tests.
     */
    public static void resetForTest() {
        synchronized (KerberosLoginManager.class) {
            acceptorCredential = null;
            loggedIn = false;
            httpAcceptorCredential = null;
            httpLoggedIn = false;
            if (httpLogin != null) {
                httpLogin.logout();
                httpLogin = null;
            }
            if (reloginDaemon != null) {
                reloginDaemon.setStop();
                reloginDaemon = null;
            }
            UserGroupInformation.reset();
        }
    }

    /**
     * The SPN this FE accepts GSSAPI clients on: {@code kerberos_principal} with _HOST
     * resolved, the same resolution the login performs. Empty when Kerberos login is
     * not configured.
     */
    public static String servicePrincipal() throws IOException {
        String principal = Config.kerberos_principal.trim();
        if (principal.isEmpty()) {
            return "";
        }
        return SecurityUtil.getServerPrincipal(principal, InetAddress.getLocalHost().getCanonicalHostName());
    }

    /** True once the HTTP SPNEGO login from {@code http_kerberos_principal} succeeded. */
    public static boolean isHttpSpnegoEnabled() {
        return httpLoggedIn;
    }

    /** True when the HTTP SPNEGO principal is the same on every FE, i.e. contains no {@code _HOST}. */
    public static boolean isHttpPrincipalShared() {
        return httpLoggedIn && !Config.http_kerberos_principal.trim().contains("_HOST");
    }

    /**
     * Cached ACCEPT_ONLY krb5 credential of the HTTP SPNEGO login, used to accept Negotiate
     * tokens on the HTTP server.
     */
    public static GSSCredential httpAcceptorCredential() throws AuthenticationException {
        GSSCredential cached = httpAcceptorCredential;
        if (cached != null) {
            return cached;
        }
        synchronized (KerberosLoginManager.class) {
            if (httpAcceptorCredential == null) {
                if (!httpLoggedIn) {
                    throw new AuthenticationException("http kerberos login is not enabled on this FE");
                }
                httpAcceptorCredential = httpLogin.newAcceptorCredential();
            }
            return httpAcceptorCredential;
        }
    }

    /** The entries of {@code http_kerberos_proxyusers}. */
    public static List<String> httpProxyUsers() {
        return Splitter.on(',').trimResults().omitEmptyStrings()
                .splitToList(Config.http_kerberos_proxyusers);
    }

    /**
     * The SPN the HTTP server accepts SPNEGO tokens for: {@code http_kerberos_principal} with
     * _HOST resolved. Empty when the HTTP SPNEGO login is not configured.
     */
    public static String httpServicePrincipal() throws IOException {
        String principal = Config.http_kerberos_principal.trim();
        if (principal.isEmpty()) {
            return "";
        }
        return SecurityUtil.getServerPrincipal(principal, InetAddress.getLocalHost().getCanonicalHostName());
    }

    /**
     * Re-reads the HTTP keytab once its file changed (key rotation). The new credential is built
     * before the old login is dropped, so a failure keeps the current one.
     */
    static synchronized void reloginHttpIfKeytabChanged() {
        HttpLogin current = httpLogin;
        if (current == null || current.keytabUnchanged()) {
            return;
        }
        try {
            HttpLogin fresh = HttpLogin.perform(current.principal, current.keytabPath);
            GSSCredential credential = fresh.newAcceptorCredential();
            httpLogin = fresh;
            httpAcceptorCredential = credential;
            current.logout();
            LOG.info("HTTP Kerberos login refreshed from the changed keytab: {}", current.keytabPath);
        } catch (InvalidConfException | AuthenticationException e) {
            LOG.warn("failed to refresh the HTTP Kerberos login from the changed keytab, keeping the current one", e);
        }
    }

    /** Acceptor-only login from the HTTP keytab, holding the keys of the SPNEGO service principal. */
    private static final class HttpLogin {
        private final Subject subject = new Subject();
        private final Krb5LoginModule module = new Krb5LoginModule();
        private final String principal;
        private final String keytabPath;
        private final long keytabLength;
        private final long keytabModified;

        private HttpLogin(String principal, String keytabPath) {
            this.principal = principal;
            this.keytabPath = keytabPath;
            File keytab = new File(keytabPath);
            this.keytabLength = keytab.length();
            this.keytabModified = keytab.lastModified();
        }

        static HttpLogin perform(String principal, String keytabPath) throws InvalidConfException {
            // An acceptor-only login does not fail when the principal is missing from the keytab:
            // the JDK reads the keys lazily. Check the keytab here so a wrong principal stops the FE.
            KerberosPrincipal kerberosPrincipal = new KerberosPrincipal(principal);
            if (KeyTab.getInstance(kerberosPrincipal, new File(keytabPath)).getKeys(kerberosPrincipal).length == 0) {
                throw new InvalidConfException(
                        "http_kerberos_principal not found in http_kerberos_keytab: " + principal);
            }

            HttpLogin login = new HttpLogin(principal, keytabPath);
            Map<String, Object> options = new HashMap<>();
            options.put("useKeyTab", "true");
            options.put("keyTab", keytabPath);
            options.put("principal", principal);
            options.put("doNotPrompt", "true");
            options.put("isInitiator", "false");
            options.put("storeKey", "true");
            options.put("refreshKrb5Config", "true");
            login.module.initialize(login.subject, null, null, options);
            try {
                if (!login.module.login() || !login.module.commit()) {
                    login.logout();
                    throw new LoginException("login or commit returned false");
                }
            } catch (LoginException e) {
                throw new InvalidConfException(
                        "http_kerberos_keytab login failed for " + principal + ": " + e.getMessage());
            }
            return login;
        }

        GSSCredential newAcceptorCredential() throws AuthenticationException {
            try {
                // All mechanisms: clients either wrap the Kerberos token in SPNEGO or send it raw, and
                // an acceptor credential of a single mechanism accepts only one of the two.
                return Subject.doAs(subject, (PrivilegedExceptionAction<GSSCredential>) () ->
                        GSSManager.getInstance().createCredential(null, GSSCredential.DEFAULT_LIFETIME,
                                (Oid[]) null, GSSCredential.ACCEPT_ONLY));
            } catch (PrivilegedActionException | RuntimeException e) {
                Throwable cause = e instanceof PrivilegedActionException && e.getCause() != null ? e.getCause() : e;
                throw new AuthenticationException(
                        "failed to create the http kerberos acceptor credential: " + cause.getMessage());
            }
        }

        boolean keytabUnchanged() {
            File keytab = new File(keytabPath);
            return keytab.length() == keytabLength && keytab.lastModified() == keytabModified;
        }

        void logout() {
            try {
                module.logout();
            } catch (LoginException e) {
                LOG.warn("failed to log out the previous HTTP Kerberos login", e);
            }
        }
    }

    private static class ReloginDaemon extends Daemon {
        ReloginDaemon(long intervalMs) {
            super(RELOGIN_DAEMON_NAME, intervalMs);
        }

        @Override
        protected void runOneCycle() {
            if (loggedIn) {
                try {
                    UserGroupInformation.getLoginUser().checkTGTAndReloginFromKeytab();
                } catch (IOException e) {
                    LOG.warn("failed to renew the Kerberos ticket, keeping the current one", e);
                }
            }
            reloginHttpIfKeytabChanged();
        }
    }
}
