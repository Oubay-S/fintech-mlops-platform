#Requires -Version 5.1
<#
.SYNOPSIS
    Installs kube-prometheus-stack and applies the FinTech monitoring manifests.

.DESCRIPTION
    Windows PowerShell 5.1 compatible. Installs/upgrades the kube-prometheus-stack
    Helm release with the selected values file, ensures the Grafana admin Secret
    exists (never stored in Git), applies k8s/monitoring server-side and prints
    port-forward commands. The script never prints secret values.

.PARAMETER ReleaseName
    Helm release name (default: kube-prometheus-stack).

.PARAMETER Namespace
    Monitoring namespace (default: monitoring).

.PARAMETER ValuesFile
    Helm values file relative to the repo root (default: k8s/monitoring/values-dev.yaml).

.PARAMETER SkipHelm
    Skip the Helm install/upgrade and only apply k8s/monitoring.

.PARAMETER GrafanaAdminPassword
    Optional password used to create monitoring/grafana-admin-credentials when
    it does not exist yet. Ignored if the Secret already exists.
#>
[CmdletBinding()]
param(
    [string]$ReleaseName = 'kube-prometheus-stack',
    [string]$Namespace = 'monitoring',
    [string]$ValuesFile = 'k8s/monitoring/values-dev.yaml',
    [switch]$SkipHelm,
    [string]$GrafanaAdminPassword = ''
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

function Invoke-CommandChecked {
    param(
        [string]$Executable,
        [string[]]$Arguments,
        [string]$FailureMessage
    )
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $Executable @Arguments
        $exitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($exitCode -ne 0) {
        throw "$FailureMessage (exit code $exitCode)."
    }
}

$valuesPath = Resolve-RepoPath -Path $ValuesFile
$monitoringPath = Resolve-RepoPath -Path 'k8s/monitoring'

if (-not (Test-Path -LiteralPath $valuesPath)) {
    throw "Values file not found: $valuesPath"
}
if (-not (Test-Path -LiteralPath $monitoringPath)) {
    throw "Monitoring manifests directory not found: $monitoringPath"
}
if (-not (Get-Command kubectl -ErrorAction SilentlyContinue)) {
    throw 'kubectl was not found in PATH.'
}

# Ensure the namespace and Grafana admin Secret exist BEFORE Helm: values files
# reference grafana.admin.existingSecret, so `helm --wait` would time out with
# CreateContainerConfigError on a fresh cluster if the Secret is missing.
$previousPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    $namespaceLines = & kubectl get namespace $Namespace --ignore-not-found -o name 2>$null
    $namespaceExitCode = $LASTEXITCODE
}
finally {
    $ErrorActionPreference = $previousPreference
}
if ($namespaceExitCode -ne 0) {
    throw "Unable to query namespace $Namespace (exit code $namespaceExitCode)."
}
if ([string]::IsNullOrWhiteSpace((@($namespaceLines) -join ''))) {
    Invoke-CommandChecked -Executable 'kubectl' -Arguments @('create', 'namespace', $Namespace) -FailureMessage "Failed to create namespace $Namespace"
    Write-Host "Created namespace $Namespace"
}

$previousPreference = $ErrorActionPreference
$ErrorActionPreference = 'Continue'
try {
    & kubectl --namespace $Namespace get secret grafana-admin-credentials 2>$null | Out-Null
    $secretExitCode = $LASTEXITCODE
}
finally {
    $ErrorActionPreference = $previousPreference
}

if ($secretExitCode -ne 0) {
    if ([string]::IsNullOrWhiteSpace($GrafanaAdminPassword)) {
        throw "Secret $Namespace/grafana-admin-credentials not found. Create it out of band (kubectl create secret generic grafana-admin-credentials -n $Namespace --from-literal=admin-user=admin --from-literal=admin-password=<password>) or pass -GrafanaAdminPassword."
    }
    Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
        '--namespace', $Namespace, 'create', 'secret', 'generic', 'grafana-admin-credentials',
        '--from-literal=admin-user=admin',
        "--from-literal=admin-password=$GrafanaAdminPassword"
    ) -FailureMessage 'Failed to create grafana-admin-credentials Secret'
    Write-Host "Created Secret $Namespace/grafana-admin-credentials"
}

if (-not $SkipHelm) {
    if (-not (Get-Command helm -ErrorAction SilentlyContinue)) {
        throw 'helm was not found in PATH. Install helm or pass -SkipHelm.'
    }
    Invoke-CommandChecked -Executable 'helm' -Arguments @('repo', 'add', 'prometheus-community', 'https://prometheus-community.github.io/helm-charts') -FailureMessage 'helm repo add failed'
    Invoke-CommandChecked -Executable 'helm' -Arguments @('repo', 'update', 'prometheus-community') -FailureMessage 'helm repo update failed'
    Invoke-CommandChecked -Executable 'helm' -Arguments @(
        'upgrade', '--install', $ReleaseName, 'prometheus-community/kube-prometheus-stack',
        '--namespace', $Namespace, '--create-namespace',
        '--values', $valuesPath,
        '--wait', '--timeout', '10m'
    ) -FailureMessage 'helm upgrade --install kube-prometheus-stack failed'
}

# Server-side apply avoids the 262144-byte annotation limit on generated
# dashboard ConfigMaps (client-side apply); all manifests remain well under 1 MiB.
Invoke-CommandChecked -Executable 'kubectl' -Arguments @('apply', '--server-side', '-k', $monitoringPath) -FailureMessage 'kubectl apply --server-side -k k8s/monitoring failed'

Write-Host ''
Write-Host '=== Monitoring stack deployed ==='
Write-Host 'Port-forward commands (run in separate terminals):'
Write-Host ("  kubectl -n {0} port-forward svc/{1}-prometheus 9090:9090" -f $Namespace, $ReleaseName)
Write-Host ("  kubectl -n {0} port-forward svc/{1}-alertmanager 9093:9093" -f $Namespace, $ReleaseName)
Write-Host ("  kubectl -n {0} port-forward svc/{1}-grafana 3000:80" -f $Namespace, $ReleaseName)
Write-Host '  kubectl -n data port-forward svc/mailpit 8025:8025'
