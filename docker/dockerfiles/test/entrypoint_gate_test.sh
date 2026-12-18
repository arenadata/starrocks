#!/bin/bash
# Unit test for resolve_membership_gate (docker/dockerfiles/common/entrypoint_common.sh).
# Runs without Docker or a JVM: sources entrypoint_common.sh from this repository and drives the
# gate over temporary conf files and the MEMBERSHIP_ENABLED environment variable.
#
# Usage: bash entrypoint_gate_test.sh
set -u
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../common/entrypoint_common.sh
source "$HERE/../common/entrypoint_common.sh"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
CONF="$TMP/fe.conf"

pass=0; fail=0
check() { # <name> <expected> <actual>
    if [[ "$2" == "$3" ]] ; then
        pass=$((pass+1)); echo "ok   - $1"
    else
        fail=$((fail+1)); echo "FAIL - $1: expected '$2', got '$3'"
    fi
}
check_exit() { # <name> <expected-rc> <command...>
    local name=$1 expected=$2; shift 2
    ( "$@" ) >/dev/null 2>&1
    check "$name (exit)" "$expected" "$?"
}

write_conf() { printf '%s\n' "$@" > "$CONF"; }

# --- autodetect from fe.conf ---
write_conf "fe_membership_provider = kubernetes"
check "conf provider set, env unset" "true" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider = none"
check "conf provider none, env unset" "false" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "# only comments"
check "conf without the key, env unset" "false" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider = None"
check "conf provider None (case folded)" "false" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider = KUBERNETES  # prod cluster"
check "conf provider with case and inline comment" "true" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider = zookeeper" "fe_membership_provider = embedded"
check "duplicate keys, first wins" "true" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider=embedded"
check "no spaces around =" "true" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" true)"

check "conf file missing, env unset" "false" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$TMP/absent.conf" true)"

# --- env override ---
write_conf "fe_membership_provider = kubernetes"
check "env=false overrides conf" "false" "$(MEMBERSHIP_ENABLED=false resolve_membership_gate "$CONF" true)"
check "env=true matches conf" "true" "$(MEMBERSHIP_ENABLED=true resolve_membership_gate "$CONF" true)"

write_conf "fe_membership_provider = none"
check_exit "env=true without provider fails fast" 1 bash -c \
    "MEMBERSHIP_ENABLED=true; source '$HERE/../common/entrypoint_common.sh'; resolve_membership_gate '$CONF' true"
check "env=false without provider stays legacy" "false" "$(MEMBERSHIP_ENABLED=false resolve_membership_gate "$CONF" true)"

: > "$CONF"
check_exit "env=true with empty conf fails fast" 1 bash -c \
    "MEMBERSHIP_ENABLED=true; source '$HERE/../common/entrypoint_common.sh'; resolve_membership_gate '$CONF' true"

# --- CN mode: check-provider=false (cn.conf cannot carry the key) ---
: > "$CONF"
check "CN env=true without provider key passes" "true" "$(MEMBERSHIP_ENABLED=true resolve_membership_gate "$CONF" false)"
check "CN env=false stays legacy" "false" "$(MEMBERSHIP_ENABLED=false resolve_membership_gate "$CONF" false)"
check "CN env unset stays legacy" "false" "$(MEMBERSHIP_ENABLED= resolve_membership_gate "$CONF" false)"

# --- invalid values ---
write_conf "fe_membership_provider = kubernetes"
check_exit "env=garbage fails" 1 bash -c \
    "MEMBERSHIP_ENABLED=yes; source '$HERE/../common/entrypoint_common.sh'; resolve_membership_gate '$CONF' true"

echo
echo "passed=$pass failed=$fail"
[[ "$fail" -eq 0 ]]
