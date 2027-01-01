#Requires -Version 5.1
<#
.SYNOPSIS
    Installs Argo CD and applies the FinTech GitOps App-of-Apps manifests.

.DESCRIPTION
    Windows PowerShell 5.1 compatible. Ensures the argocd namespace exists,
    installs a pinned Argo CD release with server-side apply (unless
    -SkipInstall), applies k8s/argocd (AppProject + root Application) with
    server-side apply, waits for argocd-server, then prints port-forward and
    password retrieval commands. Never prints secret values.

.PARAMETER ArgoCdVersion
    Argo CD release tag to install (default: v3.6.7).

.PARAMETER Namespace
    Argo CD namespace (default: argocd).

.PARAMETER SkipInstall
    Skip downloading/applying the Argo CD install manifest and only apply
    k8s/argocd (useful when Argo CD is already installed).

.PARAMETER SkipWait
    Do not wait for the argocd-server rollout to complete.
#>
[CmdletBinding()]
param(
    [string]$ArgoCdVersion = 'v3.6.7',
    [string]$Namespace = 'argocd',
    [switch]$SkipInstall,
    [switch]$SkipWait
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

$argocdPath = Resolve-RepoPath -Path 'k8s/argocd'
if (-not (Test-Path -LiteralPath $argocdPath)) {
    throw "Argo CD manifests directory not found: $argocdPath"
}
if (-not (Get-Command kubectl -ErrorAction SilentlyContinue)) {
    throw 'kubectl was not found in PATH.'
}
if ($ArgoCdVersion -notmatch '^v[0-9]+\.[0-9]+\.[0-9]+$') {
    throw "ArgoCdVersion must look like vX.Y.Z (got '$ArgoCdVersion')."
}

# Ensure namespace exists before installing Argo CD.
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

if (-not $SkipInstall) {
    $installUrl = "https://raw.githubusercontent.com/argoproj/argo-cd/$ArgoCdVersion/manifests/install.yaml"
    Write-Host "Installing Argo CD $ArgoCdVersion from manifests (server-side apply)..."
    Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
        'apply', '--namespace', $Namespace, '--server-side', '--force-conflicts', '-f', $installUrl
    ) -FailureMessage "Failed to apply Argo CD $ArgoCdVersion install manifest"

    # Argo CD v3.6 enables server-side diff by default; its dry-run apply fails
    # on immutable batch/v1 Jobs with server-injected labels. Use client-side
    # diff while keeping ServerSideApply=true at sync time (Jobs override via
    # the per-resource ServerSideApply=false annotation in overlays/brev/data).
    Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
        '--namespace', $Namespace, 'patch', 'configmap', 'argocd-cmd-params-cm', '--type=merge',
        '-p', '{"data":{"controller.diff.server.side":"false"}}'
    ) -FailureMessage 'Failed to disable Argo CD server-side diff'

    if (-not $SkipWait) {
        Write-Host 'Waiting for deployment/argocd-server...'
        Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
            '--namespace', $Namespace, 'rollout', 'status', 'deployment/argocd-server', '--timeout=420s'
        ) -FailureMessage 'Timed out waiting for argocd-server rollout'

        Write-Host 'Waiting for statefulset/argocd-application-controller...'
        Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
            '--namespace', $Namespace, 'rollout', 'restart', 'statefulset/argocd-application-controller'
        ) -FailureMessage 'Failed to restart argocd-application-controller'
        Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
            '--namespace', $Namespace, 'rollout', 'status', 'statefulset/argocd-application-controller', '--timeout=240s'
        ) -FailureMessage 'Timed out waiting for argocd-application-controller rollout'
    }
}

Write-Host 'Applying FinTech AppProject and root Application (k8s/argocd)...'
Invoke-CommandChecked -Executable 'kubectl' -Arguments @(
    'apply', '--server-side', '--force-conflicts', '-k', $argocdPath
) -FailureMessage 'kubectl apply --server-side -k k8s/argocd failed'

Write-Host ''
Write-Host '=== Argo CD deployed ==='
Write-Host 'Port-forward (separate terminal):'
Write-Host ("  kubectl -n {0} port-forward svc/argocd-server 8443:443" -f $Namespace)
Write-Host 'Initial admin password (retrieve locally; never printed by this script):'
Write-Host ("  kubectl -n {0} get secret argocd-initial-admin-secret -o jsonpath='{{.data.password}}' | base64 -d" -f $Namespace)
Write-Host 'Optional Argo CD CLI login:'
Write-Host '  argocd login localhost:8443 --username admin --password "<password-from-secret>" --insecure'
Write-Host 'Check application sync status:'
Write-Host ("  kubectl -n {0} get applications" -f $Namespace)
