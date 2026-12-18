#!/bin/bash
# Integration test for the membership gate call sites in the real entrypoint scripts.
# Runs fe_entrypoint.sh / cn_entrypoint.sh against a sandbox STARROCKS_ROOT with stub
# start_fe.sh / start_cn.sh / mysql and asserts on exit codes and side effects — catching
# bugs that per-function tests miss (e.g. a lost exit status after command substitution).
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"          # docker/dockerfiles
SRC_FE="$ROOT/fe/fe_entrypoint.sh"
SRC_CN="$ROOT/be/cn_entrypoint.sh"
SRC_COMMON="$ROOT/common/entrypoint_common.sh"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

pass=0; fail=0
ok()   { pass=$((pass+1)); echo "ok   - $1"; }
bad()  { fail=$((fail+1)); echo "FAIL - $1${2:+: $2}"; }

setup_fe() { # <provider-value-or-empty>
    mkdir -p "$TMP/starrocks/fe/bin" "$TMP/starrocks/fe/conf" "$TMP/starrocks/fe/meta/image" "$TMP/starrocks/fe/log"
    # mirror the image layout: the entrypoints and entrypoint_common.sh sit together in one dir
    cp "$SRC_COMMON" "$TMP/starrocks/entrypoint_common.sh"
    cp "$SRC_FE" "$TMP/starrocks/fe_entrypoint.sh"
    printf '#!/bin/bash\necho "STARTED_FE" >> "%s/started.log"\nexit 0\n' "$TMP" > "$TMP/starrocks/fe/bin/start_fe.sh"
    chmod +x "$TMP/starrocks/fe/bin/start_fe.sh"
    if [[ -n "$1" ]] ; then
        printf 'run_mode = shared_data\nfe_membership_provider = %s\nfe_cluster_initial_state = new\n' "$1" \
            > "$TMP/starrocks/fe/conf/fe.conf"
    else
        printf 'run_mode = shared_data\n' > "$TMP/starrocks/fe/conf/fe.conf"
    fi
    touch "$TMP/starrocks/fe/meta/image/ROLE" "$TMP/starrocks/fe/meta/image/VERSION"
}

setup_cn() { # <extra-env... handled by caller>
    mkdir -p "$TMP/starrocks/cn/bin" "$TMP/starrocks/cn/conf" "$TMP/starrocks/cn/log"
    cp "$SRC_COMMON" "$TMP/starrocks/entrypoint_common.sh"
    cp "$SRC_CN" "$TMP/starrocks/cn_entrypoint.sh"
    printf '#!/bin/bash\necho "STARTED_CN" >> "%s/started.log"\nexit 0\n' "$TMP" > "$TMP/starrocks/cn/bin/start_cn.sh"
    chmod +x "$TMP/starrocks/cn/bin/start_cn.sh"
    printf 'run_mode = shared_data\nheartbeat_service_port = 9050\n' > "$TMP/starrocks/cn/conf/cn.conf"
    mkdir -p "$TMP/bin"
    printf '#!/bin/bash\necho "MYSQL_CALLED" >> "%s/mysql.log"\nexit 0\n' "$TMP" > "$TMP/bin/mysql"
    chmod +x "$TMP/bin/mysql"
}

run_fe() { # extra env via caller; args after
    ( cd "$TMP" && STARROCKS_ROOT="$TMP/starrocks" PATH="$TMP/bin:$PATH" \
        bash "$TMP/starrocks/fe_entrypoint.sh" "$@" >/dev/null 2>"$TMP/fe.err" )
}

run_cn() {
    ( cd "$TMP" && STARROCKS_ROOT="$TMP/starrocks" PATH="$TMP/bin:$PATH" \
        bash "$TMP/starrocks/cn_entrypoint.sh" "$@" >/dev/null 2>"$TMP/cn.err" )
}

# --- FE: fail-fast actually aborts (the lost-exit-status bug) ---
setup_fe "none"
rm -f "$TMP/started.log"
MEMBERSHIP_ENABLED=true run_fe "fe-svc"
rc=$?
if [[ $rc -ne 0 ]] && [[ ! -f "$TMP/started.log" ]] ; then
    ok "FE MEMBERSHIP_ENABLED=true + provider=none exits nonzero and does not start FE"
else
    bad "FE MEMBERSHIP_ENABLED=true + provider=none exits nonzero and does not start FE" "rc=$rc started=$(cat "$TMP/started.log" 2>/dev/null)"
fi

# --- FE: happy path with provider set starts the JVM ---
setup_fe "kubernetes"
rm -f "$TMP/started.log"
run_fe "fe-svc"
rc=$?
if [[ $rc -eq 0 && -f "$TMP/started.log" ]] ; then
    ok "FE provider=kubernetes with ROLE starts FE"
else
    bad "FE provider=kubernetes with ROLE starts FE" "rc=$rc"
fi

# --- FE: no ROLE, membership on, starts directly without --helper/mysql ---
rm -rf "$TMP/starrocks/fe/meta/image"
setup_fe "kubernetes"
rm -f "$TMP/started.log" "$TMP/mysql.log"
run_fe "fe-svc"
rc=$?
if [[ $rc -eq 0 && -f "$TMP/started.log" ]] ; then
    ok "FE no-meta membership start execs start_fe.sh"
else
    bad "FE no-meta membership start execs start_fe.sh" "rc=$rc"
fi
if [[ ! -f "$TMP/mysql.log" ]] ; then
    ok "FE membership start never invokes mysql"
else
    bad "FE membership start never invokes mysql"
fi

# --- CN: membership enabled without MYSQL_PWD, skips add_self, starts CN ---
setup_cn
rm -f "$TMP/started.log" "$TMP/mysql.log"
MEMBERSHIP_ENABLED=true run_cn "fe-svc"
rc=$?
if [[ $rc -eq 0 && -f "$TMP/started.log" && ! -f "$TMP/mysql.log" ]] ; then
    ok "CN MEMBERSHIP_ENABLED=true skips add_self and starts CN"
else
    bad "CN MEMBERSHIP_ENABLED=true skips add_self and starts CN" "rc=$rc"
fi

# --- CN: custom warehouse + membership fails fast ---
rm -f "$TMP/started.log"
MEMBERSHIP_ENABLED=true KUBE_STARROCKS_MULTI_WAREHOUSE=wh1 run_cn "fe-svc"
rc=$?
if [[ $rc -ne 0 && ! -f "$TMP/started.log" ]] ; then
    ok "CN custom warehouse + membership fails fast"
else
    bad "CN custom warehouse + membership fails fast" "rc=$rc"
fi

echo
echo "passed=$pass failed=$fail"
[[ "$fail" -eq 0 ]]
