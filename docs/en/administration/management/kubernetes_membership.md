---
displayed_sidebar: docs
---

# Kubernetes membership

The `kubernetes` membership provider lets an FE discover frontend and compute-node membership from Kubernetes StatefulSets. It uses the Kubernetes API read-only: the provider does not create, update, or delete Kubernetes objects.

Set the provider in `fe.conf`:

```properties
fe_membership_provider = kubernetes
fe_membership_k8s_namespace = starrocks
fe_membership_k8s_fe_sts = starrocks-fe
fe_membership_k8s_cn_selector = app=starrocks,component=cn
fe_membership_k8s_watch_enabled = false
auth_token = <shared-cluster-token>
```

`auth_token` is mandatory for the Kubernetes provider. Set the same non-empty value on every FE before the first start.

If `fe_membership_k8s_namespace` is empty, the namespace is read from the in-cluster service account. The provider requires the in-cluster service host, CA certificate, and service account token. It does not fall back to a local kubeconfig.

The service account needs `get` and `list` access to StatefulSets. FE discovery also needs `get` for the FE StatefulSet. IP-mode CN discovery needs `get` and `list` for Pods. If watches are enabled, the corresponding `watch` permissions are also required.

## Frontend discovery and bootstrap

`fe_membership_k8s_fe_sts` selects the FE StatefulSet. The provider constructs FE FQDNs from the StatefulSet name, `spec.serviceName`, namespace, cluster domain, and the ordinal range beginning at `spec.ordinals.start` (zero when omitted). All discovered FEs have the `FOLLOWER` role; an OBSERVER FE cannot use an FE StatefulSet for membership.

The first ordinal is the bootstrap candidate. `fe_cluster_initial_state = new` requires a nonempty `fe_membership_k8s_fe_sts`, and bootstrap is not permitted when provider seed discovery fails. An empty FE StatefulSet name is supported only with `fe_cluster_initial_state = existing`, for example for CN-only reconciliation.

Use `new` only while bootstrapping a new cluster. Change it to `existing` after bootstrap. The provider does not write the cluster ID or change this setting automatically. Keeping `new` across a later loss of the FE data volume can create an independent cluster.

The bootstrap candidate does not decide immediately: with successfully discovered, nonempty seeds it keeps postponing the bootstrap for `fe_membership_bootstrap_wait_seconds` (default 30), giving seeds that are merely still starting time to answer. If any seed ever answers that it has no leader, the candidate treats it as a member of an existing cluster and never bootstraps in this process — it waits for that seed to produce a leader instead. Seeds that do not answer at all (dead or not started) say nothing and do not block the decision. With no seeds at all, for example a single-FE deployment, the bootstrap is immediate. This window does not delay joining a leader that is already present.

An empty FE StatefulSet name disables FE desired-membership reconciliation and frontend join gating; it does not represent an empty desired FE set.

## Compute-node discovery

`fe_membership_k8s_cn_selector` selects the CN StatefulSets. An empty selector disables CN reconciliation rather than requesting an empty desired CN set.

In FQDN mode, the provider constructs every CN address from its StatefulSet ordinal range. In IP mode, the same selector must match both the StatefulSets and their Pods. A Pod contributes its IP only when it is not terminating, has a nonempty IP, and is owned by the current StatefulSet UID. The heartbeat port comes from the container port named `heartbeat-port`, or from `fe_membership_k8s_cn_heartbeat_port` when that port is absent.

A matched StatefulSet with `spec.replicas = 0` represents a valid empty desired set. An empty StatefulSet selector result, an API failure, or a nonempty replica count with no usable Pods fails closed instead of dropping all registered CNs.

`fe_membership_auto_add_cn` controls automatic CN registration. `fe_membership_auto_drop_cn` controls automatic removal. Automatic drop examines **all registered CNs**, including manually added CNs and CNs in other warehouses. Enable it only when the desired selector covers every CN that the FE is allowed to remove.

## Reconciliation, grace, and watches

`fe_membership_reconcile_interval_seconds` must be positive. `fe_membership_drop_grace_seconds` may be zero but must not be negative.

Drop grace starts at the leader's first local observation that a registration is both absent from the desired set and dead. It does not start from a replayed heartbeat timestamp. Recovery, replacement by a different registration, or another leader failover starts a new full grace period. Repeated failed heartbeats do not postpone an already running grace period. After a drop failure, only that registration waits one reconcile interval before its next attempt; other ready candidates continue to make progress.

`fe_membership_k8s_watch_enabled` defaults to `false`. Watches only request an earlier reconcile; desired membership always comes from ordinary GET/LIST calls, and polling continues when watches are enabled. If informer startup fails, the provider closes any partially started informers and continues with polling. FQDN mode watches StatefulSets only; IP mode also watches Pods when a CN selector is configured.

`fe_membership_k8s_api_timeout_ms` controls ordinary Kubernetes API requests. Long-lived watch requests do not use that request deadline.

## Container entrypoints

When membership is enabled, the FE and CN entrypoint scripts (`fe_entrypoint.sh`, `cn_entrypoint.sh`) skip their legacy SQL registration paths (leader probing, `ALTER SYSTEM ADD FOLLOWER` on the FE; `ALTER SYSTEM ADD COMPUTE NODE` on the CN) — the membership subsystem performs registration instead. The FE entrypoint detects `fe_membership_provider` in `fe.conf`; `cn.conf` cannot carry that key, so the CN entrypoint is switched by the environment variable only.

Set `MEMBERSHIP_ENABLED=true` in the CN pod environment to enable the membership path; `MEMBERSHIP_ENABLED=false` forces the legacy SQL path on either component (useful for rollback); unset means autodetection from `fe.conf` (FE only). When membership is enabled, the CN pod needs no `MYSQL_PWD` and no Kubernetes service account. A custom `KUBE_STARROCKS_MULTI_WAREHOUSE` combined with `MEMBERSHIP_ENABLED=true` refuses to start: the warehouse must exist before compute nodes join, and the reconciler registers nodes into the default warehouse.

`MEMBERSHIP_ENABLED=true` while `fe_membership_provider` is absent from `fe.conf` refuses to start on the FE: the JVM would not join any cluster and a fresh frontend would bootstrap a separate one. Registering an FE by FQDN still requires `HOST_TYPE=FQDN` (or the operator's equivalent) as before.
