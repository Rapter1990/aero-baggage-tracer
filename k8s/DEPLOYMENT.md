# Deploying AeroTrace to Minikube, step by step

The reference for every part is [README.md](README.md). This page is the walk-through.

Everything shown was run on Windows 10 with Docker Desktop (7.7 GB, 12 CPUs), Minikube 1.34.0 and Kubernetes 1.31.0, on the default `minikube` profile. The pictures are screenshots of that run; the text blocks are its terminal output, shortened. Pod names, ids and ages differ on every run.

All commands run from the repository root, in PowerShell.

## Step 0. Free the memory

Docker cannot hold the Compose stack and the cluster together. If Compose runs, stop it (its data is kept):

```powershell
docker compose -p aero-baggage-tracer stop
```

## Step 1. Start Minikube

```powershell
minikube start
```

```text
* Using the docker driver based on existing profile
* Starting "minikube" primary control-plane node in "minikube" cluster
* Restarting existing docker container for "minikube" ...
! Failing to connect to https://registry.k8s.io/ from inside the minikube container
* Preparing Kubernetes v1.31.0 on Docker 27.2.0 ...
* Enabled addons: storage-provisioner, default-storageclass, dashboard
* Done! kubectl is now configured to use "minikube" cluster and "default" namespace by default
```

The registry warning does not stop the deployment: the script copies every image from Docker into the cluster.

## Step 2. Deploy

The first time, with `-Resize`:

```powershell
powershell -ExecutionPolicy Bypass -File k8s/deploy.ps1 -Resize
```

A cluster keeps the size it was created with. If it has less than 6 GB or 6 CPUs, the script raises what is too low, in place, with `docker update`, and leaves the other limit alone; what is in the cluster is kept, and the new size survives `minikube stop` and `minikube start`. Without `-Resize` the script stops and says so:

```text
==> Checking the tools and the cluster

Deployment failed: The cluster has 4000 MB and 2 CPUs; AeroTrace needs 6144 MB and 6 CPUs. Run this script with -Resize.
```

With it, the script goes through these stages:

```text
==> Checking the tools and the cluster
The cluster has 4000 MB and 2 CPUs. Raising what is too low to 6144 MB and 6 CPUs.
==> Building the service images (the first build takes several minutes)
==> Loading the images into 'minikube'
==> Namespace and Secret
==> Applying the manifests
==> Waiting until everything is ready (the first start takes several minutes)
job.batch/kafka-init condition met
deployment "redis" successfully rolled out
deployment "identity-service" successfully rolled out
deployment "journey-service" successfully rolled out
deployment "risk-streams-service" successfully rolled out
deployment "recovery-service" successfully rolled out
deployment "capacity-service" successfully rolled out
deployment "search-service" successfully rolled out
deployment "notification-service" successfully rolled out
deployment "api-gateway" successfully rolled out
==> Deployed
```

If there is no Secret yet, the script creates `k8s/secrets.env` (git-ignored) from the example, which holds **development passwords**, and makes the Secret from it. To use your own values, create that file before the first run ([secret management](README.md#secret-management-in-minikube)).

On an empty database one `journey-service` replica can show one restart: both replicas create the schema at the same moment.

## Step 3. Open the dashboard

```powershell
minikube dashboard
```

It opens your browser and keeps running; leave that terminal open. **Choose the namespace `aerotrace`** in the box at the top: the dashboard starts in `default`, which is empty.

### Workloads

All Deployments, StatefulSets and the `kafka-init` Job are green.

![Workloads of the aerotrace namespace](images/dashboard-workloads.png)

### Pods

Two `journey-service` pods. (This picture was taken after the AT-22 check of step 6, which is why one of them shows a restart: the check killed it.)

![Pods](images/dashboard-pods.png)

### journey-service

2 of 2 pods available, `RollingUpdate` with max surge 1, max unavailable 0 and 10 minimum ready seconds: an old pod goes only after a new one is ready.

![The journey-service Deployment](images/dashboard-journey-service.png)

### Services

Every Service is `ClusterIP`, reachable inside the cluster only. Their names are the discovery: there is no Eureka here.

![Services](images/dashboard-services.png)

### Persistent volume claims

The data of PostgreSQL, Kafka, Elasticsearch and the risk-streams state.

![Persistent volume claims](images/dashboard-volumes.png)

### Config maps

The non-secret settings and the gateway's routing. (`kube-root-ca.crt` is Kubernetes' own.)

![Config maps](images/dashboard-configmaps.png)

## Step 4. Reach the API

In a new terminal, and leave it running:

```powershell
kubectl --context minikube -n aerotrace port-forward service/api-gateway 8080:8080
```

Open <http://localhost:8080/swagger-ui.html>. The list at the top right selects the service.

![Swagger UI through the gateway](images/swagger-ui.png)

The "Servers" box shows an address inside the cluster. "Try it out" was not tested here; the scripts below call the API through the forwarded gateway.

## Step 5. Sample data and demo

The seed script also needs the journey-service, in one more terminal:

```powershell
kubectl --context minikube -n aerotrace port-forward service/journey-service 1113:1113
```

Then:

```powershell
$env:EUREKA_SERVER_URL = 'none'
```

```powershell
python docker/tools/seed.py
```

```text
  skipped: no Eureka (EUREKA_SERVER_URL=none)
  ok: the gateway routes to the journey- and capacity-service
Bag 9900000001: registered
  ok: bag 9900000001 has its two legs (IST-FRA-LHR)
  ok: leg 9883ef73-b577-4afd-8fc6-89620fb8f66a has 5 recovery slots
  ok: leg 45ef7f83-ae70-430c-9e46-0af6392b0606 has 5 recovery slots
Seed done. Journey: GET http://localhost:8080/api/v1/bags/9900000001/journey
```

```powershell
python docker/tools/demo.py
```

```text
1. A scan, then the same scan again with the same Idempotency-Key (duplicate)
  ok: the first send is not a duplicate
  ok: the second send is answered 202 with duplicate: true
  ok: both answers name the same scan
  ok: the audit history has one row
  ok: the journey changed once
2. A scan whose event time is 30 minutes old (late)
  ok: it is accepted and flagged late (lateEvent: true)
  ok: it is kept in the audit history
  ok: its audit row is flagged late
  ok: it was not applied to the journey
  ok: the journey state is unchanged
Demo passed.
```

## Step 6. Pod restart and rolling update (AT-22)

It opens its own port-forwards. It **stops Kafka for a few minutes** and kills containers, so run it on a local cluster only.

```powershell
python k8s/tools/at22.py
```

```text
AT-22 restart the recovery-service pod without losing committed recovery state
  ok: the journey export has the new bag
  stopping Kafka, so that no event of the case can be published
  ok: the case is committed as RESERVED
  ok: its 4 events are committed but not published
  killing recovery-service-757f57855d-xhdmg (SIGKILL)
  ok: recovery-service-757f57855d-xhdmg runs on the docker runtime
  ok: the case is unchanged
  ok: all 4 history rows are there
  ok: all 4 events are stored
  ok: and they are still waiting for Kafka
  ok: a retried move gets the original answer
  ok: the case carries on to IN_TRANSIT
  starting Kafka again
  ok: Kafka has an event for every version 1..5
journey-service: rolling update and pod restart under scan load
  ok: the journey-service has 2 pods
  rolling update (kubectl rollout restart)
  ok: both pods were replaced
  ok: 81 scans were accepted during the update
  killing journey-service-7db8646b4f-m8qwd (SIGKILL)
  ok: journey-service-7db8646b4f-m8qwd runs on the docker runtime
  ok: the scan load has ended
  146 scans accepted; retries: 0 during the rolling update, 1 afterwards ['502']
  ok: the audit has each of the 146 accepted scans exactly once and nothing else
  ok: zero lost events: Kafka has the event of all 146 accepted scans
AT-22 passed.
```

The one `502` is a request that the killed replica was handling. The client sent it again with the same `Idempotency-Key`.

## Every day after that

Stop the cluster. The data and the new size are kept:

```powershell
minikube stop
```

Start it again. The application comes back by itself, with no new deployment (the port-forwards must be started again):

```powershell
minikube start
```

```powershell
minikube dashboard
```

After a code change, run the script again, without `-Resize`. It builds the images and restarts the services **one at a time**, so it takes a while: about 11 minutes on the machine above. Do not restart all of them at once yourself: on this cluster size that overloads the node until the Kubernetes API stops answering.

```powershell
powershell -ExecutionPolicy Bypass -File k8s/deploy.ps1
```

## When something is wrong

```powershell
kubectl --context minikube -n aerotrace get pods
```

See [Troubleshooting](README.md#troubleshooting). If `kubectl` answers only with `TLS handshake timeout` for many minutes, the node is overloaded. Run `minikube stop`, `minikube start`, then at once `kubectl --context minikube -n aerotrace delete deployment --all` (the volumes and their data stay), and deploy again with `k8s/deploy.ps1 -SkipBuild`.
