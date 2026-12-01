# AeroTrace on Minikube

Kubernetes manifests (Kustomize) for the AeroTrace services and the infrastructure they need. The decisions behind them are in [ADR 0008](../docs/adr/0008-minikube-deployment-and-discovery.md).

For a local cluster only: the default passwords and the JWT key pair are the development ones.

## What is deployed

| Workload | Kind | Replicas | Persistent data |
|----------|------|----------|-----------------|
| `api-gateway` | Deployment | 1 | |
| `journey-service` | Deployment (+ PodDisruptionBudget) | **2** | |
| `identity-service`, `recovery-service`, `capacity-service`, `search-service`, `notification-service` | Deployment | 1 | |
| `risk-streams-service` | Deployment (`Recreate`) | 1 | PVC for the RocksDB state |
| `postgres`, `kafka`, `elasticsearch` | StatefulSet | 1 | PVC each |
| `redis` | Deployment | 1 | none (cache and rate limits) |
| `kafka-init` | Job | | creates the topics |

Not deployed: `discovery-server` and `config-server` (ADR 0008), and the observability stack and Kafka UI.

| Files | Content |
|-------|---------|
| `base/app-defaults.yaml` | what every service Deployment shares: probes, requests and limits, security context, `preStop` |
| `base/config.yaml` | the ConfigMaps (non-secret settings, gateway routing) |
| `secrets.example.env` | the keys of the Secret `aerotrace-secrets` |
| `tools/at22.py` | the AT-22 and rolling-update check |

## Prerequisites

- Docker, Minikube, `kubectl` (a version close to the cluster's, or use `minikube -p minikube kubectl --`) and Python 3 for the scripts.
- **At least 7 GB of memory for Docker**, 6 CPUs, and about 10 GB of free disk. The cluster takes 6 GB, so stop the Compose stack first: `docker compose stop`.

Every command below runs from the repository root. `--context minikube` makes sure it reaches this cluster and no other one.

## Quick start

A step-by-step walk-through with screenshots is in [DEPLOYMENT.md](DEPLOYMENT.md).

```powershell
minikube start
```

```powershell
powershell -ExecutionPolicy Bypass -File k8s/deploy.ps1 -Resize
```

```powershell
minikube dashboard
```

`deploy.ps1` does steps 2 to 4 below and waits until everything is ready. Run it again to deploy a code change. `-SkipBuild` uses the images already built (running services are still restarted, one at a time, so that images you built yourself are used), and `-ClusterName <profile>` deploys to another profile. The script always builds and loads `ghcr.io/rapter1990/aerotrace-*:latest`, whatever `REGISTRY` and `TAG` say. `-Resize` is only needed once: it raises the limit that is too low (memory, CPUs or both) with `docker update`, which keeps what is in the cluster. The rest of this page explains each step and how to run it by hand.

## 1. Start the cluster

A new cluster gets its size when it is created:

```powershell
minikube start --driver=docker --cpus=6 --memory=6144
```

An existing cluster keeps the size it was created with, whatever flags you pass to `minikube start`. Enlarge it with `deploy.ps1 -Resize`. With the docker driver, Kubernetes reports the size of the whole Docker machine, so a cluster that is too small does not show `Pending` pods: its pods are killed for lack of memory.

## 2. Build the images and load them into the cluster

The images are built on your machine from the working tree. The manifests never pull them (`imagePullPolicy: Never`), so a pod with `ErrImageNeverPull` means an image was not loaded.

```powershell
docker compose build identity-service journey-service risk-streams-service recovery-service capacity-service search-service notification-service api-gateway
```

```powershell
foreach ($s in 'identity-service','journey-service','risk-streams-service','recovery-service','capacity-service','search-service','notification-service','api-gateway') { minikube -p minikube image load "ghcr.io/rapter1990/aerotrace-${s}:latest" }
```

The cluster can pull the infrastructure images itself if it reaches the registries. Otherwise `docker pull` them and `minikube image load` them the same way, as `deploy.ps1` does: `postgres:latest`, `redis:latest`, `apache/kafka:latest` and `docker.elastic.co/elasticsearch/elasticsearch:9.5.6`.

After a code change, build and load the image again, then `kubectl --context minikube -n aerotrace rollout restart deployment/<service>`. **Restart one service at a time** and wait for it (`rollout status`): each new pod starts before the old one stops, and restarting all of them at once overloads the node until the Kubernetes API stops answering. The same happens after a manifest change that touches every service (`app-defaults.yaml`). The tag stays `latest`, and Minikube may keep an image that a running pod uses; if the new code does not show up, give the image a new tag and set it with `kubectl set image`.

## 3. Secrets

The manifests refer to the Secret `aerotrace-secrets` and do not contain it. Copy the example, change the values if you like, and create the Secret **before** you apply the manifests:

```powershell
Copy-Item k8s/secrets.example.env k8s/secrets.env
```

```powershell
kubectl --context minikube apply -f k8s/base/namespace.yaml
```

```powershell
kubectl --context minikube -n aerotrace create secret generic aerotrace-secrets --from-env-file=k8s/secrets.env
```

`k8s/secrets.env` is git-ignored. Keep it that way.

### Secret management in Minikube

- **What a Secret protects.** It keeps values out of the repository, the images and the manifests. It is **not encryption**: the values are base64 in etcd, and anyone who may read Secrets in the namespace may read them. `minikube start --extra-config` can turn on encryption at rest; a shared cluster should use it, or an external secret store (for example the External Secrets Operator or Sealed Secrets).
- **What is limited.** Each Deployment takes only the keys it needs, as single environment variables, and no pod has a service account token.
- **What is not limited** (as in Compose). All database services sign in as `POSTGRES_USER`, the database superuser, and the search-service as the `elastic` superuser: a compromised service could read the data of every other one, personal data included. Kafka has no authentication, and there is no NetworkPolicy, so any pod in the cluster can read and write the topics. `postgres` also starts as root, as its image needs. A shared cluster needs a database role and an Elasticsearch user per service, Kafka authentication and NetworkPolicies.
- **Changing a value.** Replace the Secret, then restart the Deployments that use it, because environment variables are read at start only. Use `replace`, not `apply`: `apply` would keep a second copy of the values in an annotation of the Secret.

  ```powershell
  kubectl --context minikube -n aerotrace create secret generic aerotrace-secrets --from-env-file=k8s/secrets.env --dry-run=client -o yaml | kubectl --context minikube replace -f -
  ```

  PostgreSQL and Elasticsearch store their password in their data volume at the first start. Changing the Secret does **not** change it there: change it inside the database as well, or delete the volume.
- **JWT keys.** With nothing set, the services use the development key pair bundled in the images, whose private key is in the repository. For anything that matters, put your own PEM files in a second Secret, mount it read-only into the pods, and point `IDENTITY_JWT_PRIVATE_KEY_LOCATION` and `IDENTITY_JWT_PUBLIC_KEY_LOCATION` (identity-service), `IDENTITY_JWT_PUBLIC_KEY_LOCATION` (the other services) and `JWT_PUBLIC_KEY_LOCATION` (gateway) at `file:/...`.
- The dev accounts exist because the identity-service runs with `LIQUIBASE_CONTEXTS=dev`. Remove that for anything shared.

## 4. Deploy

```powershell
kubectl --context minikube apply -k k8s/base
```

```powershell
kubectl --context minikube -n aerotrace get pods --watch
```

All services start at once on one node, so the first start takes several minutes. A few restarts of a service while PostgreSQL or Kafka is still starting are normal. On an empty database one of the two `journey-service` replicas can also restart once: both create the `journey` schema at the same moment, one is refused (`pg_namespace_nspname_index`), and it starts cleanly the second time. This waits until everything is ready:

```powershell
kubectl --context minikube -n aerotrace wait --for=condition=Available deployment --all --timeout=900s
```

```powershell
kubectl --context minikube -n aerotrace wait --for=condition=Complete job/kafka-init --timeout=300s
```

`kubectl apply -k` can be run again at any time. A Job cannot be changed after it ran: after a change to `kafka-init.yaml`, delete the Job first (`kubectl --context minikube -n aerotrace delete job kafka-init`).

## 5. Port-forwarding

Every Service is `ClusterIP`: nothing is reachable from outside until you forward a port. Each forward runs until you stop it, in its own terminal.

```powershell
kubectl --context minikube -n aerotrace port-forward service/api-gateway 8080:8080
```

The gateway is the entry point: `http://localhost:8080/swagger-ui.html`, and the API under `/api/v1/**`.

The seed script also reads the journey-service's internal export, which the gateway does not route:

```powershell
kubectl --context minikube -n aerotrace port-forward service/journey-service 1113:1113
```

A forward to a Service picks **one** pod and stays on it. It does not balance between replicas, and it ends when that pod goes away: start it again.

If the Compose stack runs too, its ports collide with these: use other local ports (`8081:8080`) or stop Compose.

### Seed and demo

With both forwards running, in a third terminal:

```powershell
$env:EUREKA_SERVER_URL = 'none'
```

```powershell
python docker/tools/seed.py
```

```powershell
python docker/tools/demo.py
```

`EUREKA_SERVER_URL=none` skips the scripts' wait for Eureka. Remove it (`Remove-Item Env:EUREKA_SERVER_URL`) before you use them with Compose again. If you changed `SEARCH_EXPORT_SERVICE_TOKEN` in the Secret, set the same variable for the scripts.

## 6. Discovery and gateway routing

- **Discovery** is Kubernetes DNS. Inside the namespace, `http://journey-service:1113` reaches the Service, which balances **connections** over the pods that are ready. A client that keeps a connection open stays on one pod.
- **Gateway routing.** The routes are those of `api-gateway/src/main/resources/application.yml` (`lb://<service>`). The ConfigMap `api-gateway-routing` maps each name to its Service. A new routed service needs a route **and** an entry there. The routes under `/internal/**` do not exist on the gateway, as in Compose.
- **Service-to-service calls** use `CAPACITY_SERVICE_URL`, `JOURNEY_SERVICE_URL` and `RECOVERY_SERVICE_URL`, which point at the Services.

Check a route and the endpoints behind a Service:

```powershell
kubectl --context minikube -n aerotrace get endpointslices -l kubernetes.io/service-name=journey-service
```

## 7. Pod restart and rolling update (AT-22)

How the manifests keep committed data through them:

- Committed state is in PostgreSQL and Kafka, both on persistent volumes. Events go through the transactional outbox, so an event that was not yet published when a pod died is published by the next one.
- `journey-service` rolls with `maxSurge: 1`, `maxUnavailable: 0` and `minReadySeconds: 10`: an old pod is removed only after a new one has been ready.
- A terminating pod leaves the Service, waits 10 s (`preStop`), then shuts down gracefully.
- A pod that is **killed** can still drop the requests it was handling. A client must retry them with the same `Idempotency-Key`; the service then answers with the original result instead of applying them twice.

**A release with a contract migration needs two rollouts** ([ADR 0007](../docs/adr/0007-data-migration-strategy.md)). The manifest sets `JOURNEY_LIQUIBASE_CONTEXTS=expand,contract`, which is right for an empty database, or when the new version brings no new contract changeset. If it does bring one, the old pods that are still running would lose the ability to write. Release N: set the value to `expand` and apply. Release N+1, when no old pod is left: set it back to `expand,contract`. Nothing enforces this.

Run the check. It opens its own port-forwards on 18080 and 11113, **stops Kafka for a few minutes**, kills containers from the Minikube node (`SIGKILL`) and restarts `journey-service`:

```powershell
python k8s/tools/at22.py
```

It ends with `AT-22 passed.` or `FAILED: ...`.

To watch a rolling update by hand:

```powershell
kubectl --context minikube -n aerotrace rollout restart deployment/journey-service
```

```powershell
kubectl --context minikube -n aerotrace rollout status deployment/journey-service
```

## Troubleshooting

In these commands, add `--context minikube` after `kubectl`.

| Symptom | Look at |
|---------|---------|
| `Pending` pod | `kubectl -n aerotrace describe pod <pod>`: usually not enough memory or CPU in the cluster |
| `ErrImageNeverPull` | step 2: load the image into the `minikube` profile |
| `CreateContainerConfigError` | step 3: the Secret or one of its keys is missing |
| `CrashLoopBackOff` | `kubectl -n aerotrace logs <pod> --previous` |
| `risk-streams-service` stays in `Init` | the topics are missing: `kubectl -n aerotrace logs job/kafka-init` |
| `503` from the gateway | the Service has no ready pod: check the endpoints (step 6) |

## Stop and remove

Stop the cluster and keep its data:

```powershell
minikube stop -p minikube
```

Remove every workload but keep all volumes (`kubectl delete -k` would delete the namespace, and with it the volume claims):

```powershell
kubectl --context minikube -n aerotrace delete deployment,statefulset,job --all
```

Delete everything, data included:

```powershell
minikube delete -p minikube
```
