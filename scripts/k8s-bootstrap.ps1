#Requires -Version 5.1
<#
.SYNOPSIS
    Bootstraps the FinTech MLOps Platform data layer on a Kubernetes cluster.

.DESCRIPTION
    Windows PowerShell 5.1 compatible. Verifies kubectl connectivity, creates
    the required Kubernetes Secrets from a local .env via k8s-secrets.ps1,
    applies the Kustomize overlay, waits for the data-layer workloads and
    bootstrap Jobs (including the deterministic MLflow seed Job unless
    -SkipSeed is specified), waits for the platform Deployments (unless
    -DataOnly is specified), then prints a status summary and port-forward
    commands. Secrets are never printed. When -DataOnly is not set, the three
    optional /viz ConfigMaps (ml-viz-pca, ml-viz-tsne, ml-viz-umap) are also
    created/updated idempotently from ml/visualization/data/*.json.

.PARAMETER Overlay
    Kustomize overlay directory (default: k8s/overlays/dev).

.PARAMETER EnvFile
    Path to the .env file used for secret creation (default: .env).

.PARAMETER StartMinikube
    Start a local Minikube cluster before bootstrapping (default: false).

.PARAMETER Cpus
    Minikube CPU count when -StartMinikube is used (default: 4).

.PARAMETER MemoryMb
    Minikube memory in MiB when -StartMinikube is used (default: 6144).

.PARAMETER SkipSeed
    Skip waiting for the mlflow-seed Job (default: false).

.PARAMETER DataOnly
    Only bootstrap the data layer: skip the /viz ConfigMaps and do not wait for
    the platform Deployments (default: false).
#>
[CmdletBinding()]
param(
    [string]$Overlay = 'k8s/overlays/dev',
    [string]$EnvFile = '.env',
    [switch]$StartMinikube,
    [int]$Cpus = 4,
    [int]$MemoryMb = 6144,
    [switch]$SkipSeed,
    [switch]$DataOnly
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

function Resolve-RepoPath {
    param([string]$Path)
    $repoRoot = Split-Path -Parent $PSScriptRoot
    if ([System.IO.Path]::IsPathRooted($Path)) {
        return $Path
    }
    return (Join-Path $repoRoot $Path)
}

function Invoke-KubectlChecked {
    param(
        [string[]]$Arguments,
        [string]$FailureMessage
    )
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & kubectl @Arguments
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($exitCode -ne 0) {
        throw "$FailureMessage (exit code $exitCode)."
    }
}

function Set-VizConfigMap {
    param(
        [string]$Name,
        [string]$FileKey,
        [string]$FilePath
    )
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $yamlLines = & kubectl --namespace platform create configmap $Name "--from-file=$FileKey=$FilePath" --dry-run=client -o yaml
        $createExitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($createExitCode -ne 0) {
        throw "kubectl create configmap failed for $Name (exit code $createExitCode)."
    }

    $tempFile = Join-Path ([System.IO.Path]::GetTempPath()) ("viz-configmap-" + $Name + "-" + [guid]::NewGuid().ToString('N') + '.yaml')
    try {
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        [System.IO.File]::WriteAllLines($tempFile, [string[]]$yamlLines, $utf8NoBom)
        # Server-side apply avoids the 256 KiB limit on the client-side
        # last-applied-configuration annotation: the /viz/* JSON files are ~370 KiB each.
        Invoke-KubectlChecked -Arguments @('apply', '--server-side', '--force-conflicts', '-f', $tempFile) -FailureMessage ("kubectl apply --server-side failed for ConfigMap {0}" -f $Name)
    }
    finally {
        Remove-Item -LiteralPath $tempFile -Force -ErrorAction SilentlyContinue
    }
}

$overlayPath = Resolve-RepoPath -Path $Overlay
$envPath = Resolve-RepoPath -Path $EnvFile
$secretsScript = Join-Path $PSScriptRoot 'k8s-secrets.ps1'

if (-not (Test-Path -LiteralPath $overlayPath)) {
    throw "Kustomize overlay not found: $overlayPath"
}
if (-not (Test-Path -LiteralPath $envPath)) {
    throw "Environment file not found: $envPath"
}
if (-not (Test-Path -LiteralPath $secretsScript)) {
    throw "Secret script not found: $secretsScript"
}

$kubectlCommand = Get-Command kubectl -ErrorAction SilentlyContinue
if ($null -eq $kubectlCommand) {
    throw 'kubectl was not found in PATH.'
}

if ($StartMinikube) {
    $minikubeCommand = Get-Command minikube -ErrorAction SilentlyContinue
    if ($null -eq $minikubeCommand) {
        throw 'minikube was not found in PATH.'
    }
    Write-Host "Starting Minikube (cpus=$Cpus, memory=${MemoryMb}MB)..."
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & minikube start --cpus $Cpus --memory "${MemoryMb}mb" --addons=ingress,metrics-server
        $minikubeExitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($minikubeExitCode -ne 0) {
        throw "minikube start failed (exit code $minikubeExitCode)."
    }
}

$previousPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $contextLines = & kubectl config current-context 2>$null
    $contextExitCode = $LASTEXITCODE
}
finally {
    $ErrorActionPreference = $previousPreference
}
if ($contextExitCode -ne 0 -or [string]::IsNullOrWhiteSpace((@($contextLines) -join ''))) {
    throw 'No kubectl context is configured. Configure a cluster context or pass -StartMinikube.'
}
Write-Host ("Using kubectl context: {0}" -f ((@($contextLines) -join ' ').Trim()))

Write-Host 'Creating/updating Kubernetes secrets from the .env file...'
& $secretsScript -EnvFile $envPath

if (-not $DataOnly) {
    $vizDataDir = Resolve-RepoPath -Path 'ml/visualization/data'
    $vizConfigMaps = @(
        @{ Name = 'ml-viz-pca'; File = 'pca.json' }
        @{ Name = 'ml-viz-tsne'; File = 'tsne.json' }
        @{ Name = 'ml-viz-umap'; File = 'umap.json' }
    )
    if (Test-Path -LiteralPath $vizDataDir) {
        foreach ($viz in $vizConfigMaps) {
            $vizFile = Join-Path $vizDataDir $viz.File
            if (Test-Path -LiteralPath $vizFile) {
                Write-Host ("Applying visualization ConfigMap {0} from {1}..." -f $viz.Name, $viz.File)
                Set-VizConfigMap -Name $viz.Name -FileKey $viz.File -FilePath $vizFile
            }
            else {
                Write-Host ("Skipping ConfigMap {0}: {1} not found." -f $viz.Name, $vizFile)
            }
        }
    }
    else {
        Write-Host ("Visualization data directory not found ({0}); skipping /viz ConfigMaps." -f $vizDataDir)
    }
}

Write-Host "Applying Kustomize overlay: $overlayPath"
Invoke-KubectlChecked -Arguments @('apply', '-k', $overlayPath) -FailureMessage 'kubectl apply -k failed'

$waitSteps = @(
    @{ Description = 'StatefulSet postgres'; Args = @('-n', 'data', 'rollout', 'status', 'statefulset/postgres', '--timeout=240s') }
    @{ Description = 'Job postgres-init'; Args = @('-n', 'data', 'wait', '--for=condition=complete', 'job/postgres-init', '--timeout=240s') }
    @{ Description = 'StatefulSet minio'; Args = @('-n', 'data', 'rollout', 'status', 'statefulset/minio', '--timeout=240s') }
    @{ Description = 'Job minio-init'; Args = @('-n', 'data', 'wait', '--for=condition=complete', 'job/minio-init', '--timeout=240s') }
    @{ Description = 'StatefulSet rabbitmq'; Args = @('-n', 'data', 'rollout', 'status', 'statefulset/rabbitmq', '--timeout=300s') }
    @{ Description = 'Deployment mailpit'; Args = @('-n', 'data', 'rollout', 'status', 'deployment/mailpit', '--timeout=180s') }
    @{ Description = 'Deployment mlflow'; Args = @('-n', 'data', 'rollout', 'status', 'deployment/mlflow', '--timeout=300s') }
)

if (-not $SkipSeed) {
    $waitSteps += @{ Description = 'Job mlflow-seed'; Args = @('-n', 'data', 'wait', '--for=condition=complete', 'job/mlflow-seed', '--timeout=900s') }
}

foreach ($step in $waitSteps) {
    Write-Host ("Waiting for {0}..." -f $step.Description)
    Invoke-KubectlChecked -Arguments $step.Args -FailureMessage ("Timed out or failed waiting for {0}" -f $step.Description)
}

Write-Host ''
Write-Host '=== Data layer status (namespace: data) ==='
Invoke-KubectlChecked -Arguments @('-n', 'data', 'get', 'pods,pvc,svc') -FailureMessage 'kubectl get status failed'

if (-not $DataOnly) {
    $platformDeployments = @(
        'api-gateway',
        'auth-service',
        'customer-service',
        'transaction-service',
        'risk-service',
        'notification-service',
        'audit-service',
        'ml-serving'
    )
    foreach ($deployment in $platformDeployments) {
        Write-Host ("Waiting for Deployment {0}..." -f $deployment)
        Invoke-KubectlChecked -Arguments @('-n', 'platform', 'rollout', 'status', ("deployment/{0}" -f $deployment), '--timeout=300s') -FailureMessage ("Timed out or failed waiting for Deployment {0}" -f $deployment)
    }

    Write-Host ''
    Write-Host '=== Platform status (namespace: platform) ==='
    Invoke-KubectlChecked -Arguments @('-n', 'platform', 'get', 'pods,svc,hpa,ingress') -FailureMessage 'kubectl get platform status failed'
}

Write-Host ''
Write-Host '=== Port-forward commands (run in separate terminals) ==='
Write-Host '  kubectl -n data port-forward svc/postgres 5433:5432'
Write-Host '  kubectl -n data port-forward svc/minio 9000:9000 9001:9001'
Write-Host '  kubectl -n data port-forward svc/rabbitmq 5672:5672 15672:15672'
Write-Host '  kubectl -n data port-forward svc/mailpit 1025:1025 8025:8025'
Write-Host '  kubectl -n data port-forward svc/mlflow 5000:5000'
Write-Host '  kubectl -n platform port-forward svc/api-gateway 8080:8080'
if ($StartMinikube) {
    Write-Host ''
    Write-Host 'Remember to stop Minikube when done: minikube stop'
}
