# ADR 0008: Minikube deployment, discovery and configuration

Status: accepted (issue #18).

## Context

In Docker Compose the gateway routes with `lb://<service>` and finds instances in Eureka; every other call between services already uses a plain URL taken from the environment. No service reads from the Config Server. The case study asks for Minikube manifests (or Helm), journey-service with two replicas, and no lost committed events through a pod restart and a rolling update (AT-22).

A Eureka client works from a cached copy of the registry. During a rolling update the gateway can keep sending requests to an instance that has already stopped, until its cache catches up.

## Decision

1. **Kubernetes Services and DNS are the discovery in Minikube. Eureka is not deployed.** The Eureka client is switched off (`EUREKA_CLIENT_ENABLED=false`). The gateway keeps its `lb://` routes: Spring Cloud's simple discovery client, configured in the `api-gateway-routing` ConfigMap, resolves each name to the Service of the same name. This is configuration only. Kubernetes takes a terminating pod out of the Service as soon as it starts to terminate; the `preStop` sleep covers the time that change needs to spread before the application shuts down.
2. **Configuration comes from ConfigMaps and Secrets. The Config Server is not deployed.** No service reads from it, so it would only use memory. If services start to use it, it is added then; its `k8s` profile is already in its repository.
3. **Kustomize, not Helm.** `kubectl apply -k k8s/base` needs no extra tool, and there is one environment. What all application Deployments share (probes, resources, security context, graceful shutdown) is one patch, `k8s/base/app-defaults.yaml`.
4. **The Secret is not in the repository.** The manifests only refer to `aerotrace-secrets`; it is created from a git-ignored env file (see `k8s/README.md`).
5. **Infrastructure runs as single instances.** PostgreSQL, Kafka and Elasticsearch are StatefulSets with a PersistentVolumeClaim; Redis holds only rebuildable data and has none.

## Consequences

- Compose and Minikube differ in discovery. The gateway routes themselves are the same, but a new routed service also needs an entry in the `api-gateway-routing` ConfigMap.
- Eureka's dashboard and the Config Server are available in Compose only.
- Topic settings are written twice (`docker-compose.yml` and `k8s/base/kafka-init.yaml`) and must be kept the same.
- One broker, one database and one Elasticsearch node: a restart of any of them is an outage of that part. "No lost committed state" is about data surviving, not about availability of the infrastructure.
- The observability stack (#19) is not deployed to Minikube, so telemetry export is switched off there.
