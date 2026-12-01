<#
.SYNOPSIS
  Deploys AeroTrace to a running Minikube cluster (see k8s/README.md).

.DESCRIPTION
  Run "minikube start" first. The script checks the cluster, builds the images, loads them into
  Minikube, creates the Secret if it is missing, applies k8s/base and waits until everything is
  ready. It is safe to run again: that is also how you deploy a code change.

.PARAMETER ClusterName
  The Minikube profile, which is also the kubectl context. Default: minikube.

.PARAMETER Resize
  If the cluster has less than 6 GB of memory or 6 CPUs, raise what is too low in place with
  "docker update". What is in the cluster is kept. Without this switch a small cluster stops the script.

.PARAMETER SkipBuild
  Use the images already on this machine.

.EXAMPLE
  minikube start
  powershell -ExecutionPolicy Bypass -File k8s/deploy.ps1 -Resize
#>
param(
  [string]$ClusterName = 'minikube',
  [switch]$Resize,
  [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path -Parent $PSScriptRoot
$Namespace = 'aerotrace'
$Services = 'identity-service', 'journey-service', 'risk-streams-service', 'recovery-service',
  'capacity-service', 'search-service', 'notification-service', 'api-gateway'
$InfraImages = 'postgres:latest', 'redis:latest', 'apache/kafka:latest',
  'docker.elastic.co/elasticsearch/elasticsearch:9.5.6'
# The image names in k8s/base.
$ImageRegistry = 'ghcr.io/rapter1990'
$ImageTag = 'latest'
$NeededCpus = 6
$NeededMemoryMb = 6144

function Write-Step($text) { Write-Host "`n==> $text" -ForegroundColor Cyan }

# The "docker update" options that enlarge a cluster; none when it is large enough. Only a limit
# that is too low is changed, so the other one is never made smaller. 0 means no limit.
function Get-ResizeArguments([long]$MemoryBytes, [long]$NanoCpus) {
  if ($MemoryBytes -gt 0 -and $MemoryBytes -lt $NeededMemoryMb * 1MB) {
    '--memory', "${NeededMemoryMb}m", '--memory-swap', "${NeededMemoryMb}m"
  }
  if ($NanoCpus -gt 0 -and $NanoCpus -lt $NeededCpus * 1e9) {
    '--cpus', "$NeededCpus"
  }
}

# Native tools report progress on stderr, so only their exit code says whether they failed.
function Invoke-Tool([string]$Tool, [string[]]$Arguments) {
  $previous = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try { & $Tool @Arguments } finally { $ErrorActionPreference = $previous }
  if ($LASTEXITCODE -ne 0) { throw "$Tool $($Arguments -join ' ') failed (exit code $LASTEXITCODE)" }
}

# True when the command succeeds; its output is thrown away.
function Test-Tool([string]$Tool, [string[]]$Arguments) {
  $previous = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try { & $Tool @Arguments *> $null } finally { $ErrorActionPreference = $previous }
  return $LASTEXITCODE -eq 0
}

function Invoke-Kubectl { Invoke-Tool 'kubectl' (@('--context', $ClusterName) + $args) }

Push-Location $RepoRoot
try {
  Write-Step 'Checking the tools and the cluster'
  foreach ($tool in 'docker', 'minikube', 'kubectl') {
    if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { throw "$tool is not on the PATH" }
  }
  if (-not (Test-Tool 'docker' @('info'))) { throw 'Docker is not running. Start Docker Desktop.' }
  if (-not (Test-Tool 'minikube' @('status', '-p', $ClusterName))) {
    throw "The Minikube cluster '$ClusterName' is not running. Run: minikube start -p $ClusterName"
  }
  $composeRunning = docker ps -q --filter 'label=com.docker.compose.project=aero-baggage-tracer'
  if ($composeRunning) {
    throw 'The Compose stack is running and Docker cannot hold both. Run: docker compose -p aero-baggage-tracer stop'
  }

  # With the docker driver the cluster is one container with the profile's name. Its limits are what
  # the pods really get, although Kubernetes reports the size of the whole Docker machine.
  $limits = (docker inspect $ClusterName --format '{{.HostConfig.Memory}} {{.HostConfig.NanoCpus}}') -split ' '
  if ($LASTEXITCODE -ne 0) { throw "No container '$ClusterName': this script needs the docker driver" }
  $resizeArguments = @(Get-ResizeArguments $limits[0] $limits[1])
  if ($resizeArguments) {
    $size = "{0:0} MB and {1} CPUs" -f ([long]$limits[0] / 1MB), ([long]$limits[1] / 1e9)
    if (-not $Resize) {
      throw "The cluster has $size; AeroTrace needs $NeededMemoryMb MB and $NeededCpus CPUs. Run this script with -Resize."
    }
    Write-Host "The cluster has $size. Raising what is too low to $NeededMemoryMb MB and $NeededCpus CPUs."
    Invoke-Tool 'docker' (@('update') + $resizeArguments + @($ClusterName))
  } else {
    Write-Host 'The cluster is large enough.'
  }

  if (-not $SkipBuild) {
    Write-Step 'Building the service images (the first build takes several minutes)'
    # The manifests and the loading below use these names. REGISTRY or TAG from .env or the shell
    # would make Compose build others, and old images would be deployed without a word. A shell
    # variable outranks .env; the previous values are put back afterwards.
    $previousRegistry = $env:REGISTRY
    $previousTag = $env:TAG
    $env:REGISTRY = $ImageRegistry
    $env:TAG = $ImageTag
    try {
      Invoke-Tool 'docker' (@('compose', 'build') + $Services)
    } finally {
      $env:REGISTRY = $previousRegistry
      $env:TAG = $previousTag
    }
  }

  Write-Step "Loading the images into '$ClusterName'"
  foreach ($service in $Services) {
    Write-Host "  $service"
    Invoke-Tool 'minikube' @('-p', $ClusterName, 'image', 'load', "$ImageRegistry/aerotrace-${service}:$ImageTag")
  }
  # Copied from Docker too: the cluster itself often cannot reach a registry.
  foreach ($image in $InfraImages) {
    if (-not (Test-Tool 'docker' @('image', 'inspect', $image))) {
      Invoke-Tool 'docker' @('pull', $image)
    }
    Write-Host "  $image"
    Invoke-Tool 'minikube' @('-p', $ClusterName, 'image', 'load', $image)
  }

  Write-Step 'Namespace and Secret'
  Invoke-Kubectl apply -f k8s/base/namespace.yaml
  if (Test-Tool 'kubectl' @('--context', $ClusterName, '-n', $Namespace, 'get', 'secret', 'aerotrace-secrets')) {
    Write-Host 'The Secret aerotrace-secrets exists and is left as it is.'
  } else {
    if (-not (Test-Path 'k8s/secrets.env')) {
      Copy-Item 'k8s/secrets.example.env' 'k8s/secrets.env'
      Write-Host 'Created k8s/secrets.env with the DEVELOPMENT values of the example (git-ignored).'
    }
    Invoke-Kubectl -n $Namespace create secret generic aerotrace-secrets --from-env-file=k8s/secrets.env
  }

  Write-Step 'Applying the manifests'
  $running = @()
  if (Test-Tool 'kubectl' @('--context', $ClusterName, '-n', $Namespace, 'get', 'deployment', 'api-gateway')) {
    $running = $Services
  }
  # A Job cannot be changed once it has run; creating the topics again is harmless.
  Invoke-Kubectl -n $Namespace delete job kafka-init --ignore-not-found
  Invoke-Kubectl apply -k k8s/base
  # The image tag stays "latest", so running Deployments must be restarted to use a new image.
  # Also with -SkipBuild: the images may have been built by hand.
  if ($running) {
    # One at a time: a rolling restart starts the new pod before it stops the old one, and all
    # services doing that at once need more memory and CPU than the cluster has.
    Write-Step 'Restarting the services one at a time, so that they use the new images'
    foreach ($service in $running) {
      Invoke-Kubectl -n $Namespace rollout restart "deployment/$service"
      Invoke-Kubectl -n $Namespace rollout status "deployment/$service" --timeout=900s
    }
  }

  Write-Step 'Waiting until everything is ready (the first start takes several minutes)'
  foreach ($name in 'postgres', 'kafka', 'elasticsearch') {
    Invoke-Kubectl -n $Namespace rollout status "statefulset/$name" --timeout=600s
  }
  Invoke-Kubectl -n $Namespace wait --for=condition=Complete job/kafka-init --timeout=600s
  foreach ($name in @('redis') + $Services) {
    Invoke-Kubectl -n $Namespace rollout status "deployment/$name" --timeout=900s
  }

  Write-Step 'Deployed'
  Invoke-Kubectl -n $Namespace get pods
  Write-Host @"

Next steps:
  Dashboard:  minikube dashboard -p $ClusterName      (then choose the namespace "aerotrace")
  Gateway:    kubectl --context $ClusterName -n aerotrace port-forward service/api-gateway 8080:8080
              http://localhost:8080/swagger-ui.html
  AT-22:      `$env:KUBE_CONTEXT = '$ClusterName'; python k8s/tools/at22.py
  Stop:       minikube stop -p $ClusterName
"@
} catch {
  Write-Host "`nDeployment failed: $_" -ForegroundColor Red
  exit 1
} finally {
  Pop-Location
}
