#!/bin/bash

# Helpers shared by the FE/BE/CN container entrypoint scripts.
#
# The file is copied next to the *_entrypoint.sh scripts in the image and sourced by them, it must not
# start anything on its own.
#
# NOTE: the entrypoint scripts never write to $STARROCKS_HOME/conf. The configuration is expected to be
# mounted over that directory (ConfigMap/Secret volume, `docker run -v`), so the container can run with a
# read-only root filesystem.

# `mysql` writes its history file into $HOME, which is not writable in the images (the starrocks user is
# created with --no-create-home) and even less so with a read-only root filesystem.
export MYSQL_HISTFILE=${MYSQL_HISTFILE:-/dev/null}

# start_{fe,be,cn}.sh write <component>.pid into $PID_DIR, which defaults to the bin/ directory of the
# installation, i.e. into the image itself. /tmp is writable in every supported deployment, and both
# FE (createAndLockPidFile) and BE (starrocks_main.cpp) abort when the pid file cannot be created.
export PID_DIR=${PID_DIR:-/tmp}

# Time limits of the `mysql` calls below. `show frontends/backends/compute nodes` hangs as long as the
# cluster has no leader, so every call has to be bounded.
SR_MYSQL_TIMEOUT=${SR_MYSQL_TIMEOUT:-15}
SR_MYSQL_CONNECT_TIMEOUT=${SR_MYSQL_CONNECT_TIMEOUT:-2}

# TLS of the `mysql` calls below. The client shipped with the images negotiates TLS on its own as soon as
# the FE offers it (its default is --ssl-mode=PREFERRED), which is enough for a FE that refuses
# unencrypted connections (ssl_force_secure_transport), but it does not verify the certificate. Set
# SR_MYSQL_SSL_MODE=VERIFY_CA (or VERIFY_IDENTITY) together with SR_MYSQL_SSL_CA to have the node register
# itself over a verified connection.
SR_MYSQL_SSL_MODE=${SR_MYSQL_SSL_MODE:-}
SR_MYSQL_SSL_CA=${SR_MYSQL_SSL_CA:-}

log_stderr()
{
    echo "[`date`] $@" >&2
}

# parse_confval_from_conf <conf-file> <key>
# A naive helper to grep the given key from a StarRocks conf file.
# Assumes the conf format: ^\s*<key>\s*=\s*<value>\s*$
parse_confval_from_conf()
{
    local conffile=$1
    local confkey=$2
    local confvalue=
    if [[ -f "$conffile" ]] ; then
        # [[:space:]] instead of \s: the latter is a GNU extension and does not work with a BSD grep/sed
        confvalue=`grep "\<$confkey\>" $conffile | grep -v '^[[:space:]]*#' | \
            sed 's|^[[:space:]]*'$confkey'[[:space:]]*=[[:space:]]*\(.*\)[[:space:]]*$|\1|g'`
    else
        log_stderr "conf file $conffile does not exist, can not read '$confkey' from it"
    fi
    echo "$confvalue"
}

# resolve_membership_gate <conf-file> <check-provider>
# Decides whether the membership subsystem owns this node's lifecycle, so that the entrypoint skips
# its legacy SQL registration paths (leader probing, ALTER SYSTEM ADD FOLLOWER/COMPUTE NODE) and the
# JVM joins through the membership provider instead. Prints "true" or "false".
# Resolution order:
#   MEMBERSHIP_ENABLED=true|false  — explicit operator override, wins over the conf file;
#   unset                          — autodetect: the conf file configures a membership provider
#                                    (fe_membership_provider set and not "none").
# When <check-provider> is "true" and MEMBERSHIP_ENABLED=true while the conf file does not configure
# a provider, exits 1: a JVM without a provider would not join any cluster and a freshly started FE
# would bootstrap a separate one. Set it to "false" for components whose conf file cannot carry the
# key (cn.conf) — there the env variable is the only switch.
resolve_membership_gate()
{
    local conffile=$1
    local check_provider=$2
    local enabled=${MEMBERSHIP_ENABLED:-}
    local provider=
    # normalize: first occurrence wins, inline comments cut, whitespace removed, case folded —
    # the JVM side parses this key with trim().toLowerCase()
    provider=`parse_confval_from_conf "$conffile" "fe_membership_provider" \
        | head -n1 | sed 's|#.*||; s|[[:space:]]||g' | tr 'A-Z' 'a-z'`
    case "x$enabled" in
        x)
            if [[ "x$provider" != "x" && "x$provider" != "xnone" ]] ; then
                echo true
            else
                echo false
            fi
            ;;
        xtrue)
            if [[ "x$check_provider" == "xtrue" && ( "x$provider" == "x" || "x$provider" == "xnone" ) ]] ; then
                log_stderr "MEMBERSHIP_ENABLED=true but fe_membership_provider is not configured in $conffile: the JVM would not join any cluster, refusing to start"
                exit 1
            fi
            echo true
            ;;
        xfalse)
            echo false
            ;;
        *)
            log_stderr "MEMBERSHIP_ENABLED must be true, false or unset, got '$enabled'"
            exit 1
            ;;
    esac
}

# collect_host_info
# Sets MY_IP, MY_HOSTNAME and MY_SELF. POD_IP/POD_FQDN are used when provided by the orchestrator,
# HOST_TYPE selects which of them the node registers itself with (FQDN, anything else means IP).
collect_host_info()
{
    if [[ "x$POD_IP" == "x" ]] ; then
        POD_IP=`hostname -i | awk '{print $1}'`
    fi

    if [[ "x$POD_FQDN" == "x" ]] ; then
        POD_FQDN=`hostname -f`
    fi

    MY_IP=$POD_IP
    MY_HOSTNAME=$POD_FQDN

    if [[ "x$HOST_TYPE" == "xFQDN" ]] ; then
        MY_SELF=$MY_HOSTNAME
    else
        MY_SELF=$MY_IP
    fi
}

# sr_mysql <host> <port> <sql>
# Runs a single statement against the FE query port as root.
sr_mysql()
{
    local host=$1
    local port=$2
    local sql=$3
    local ssl_opts=
    if [[ "x$SR_MYSQL_SSL_MODE" != "x" ]] ; then
        ssl_opts+=" --ssl-mode=$SR_MYSQL_SSL_MODE"
    fi
    if [[ "x$SR_MYSQL_SSL_CA" != "x" ]] ; then
        ssl_opts+=" --ssl-ca=$SR_MYSQL_SSL_CA"
    fi
    timeout $SR_MYSQL_TIMEOUT mysql --connect-timeout $SR_MYSQL_CONNECT_TIMEOUT $ssl_opts \
        -h $host -P $port -u root --skip-column-names --batch -e "$sql"
}
