#Requires -Version 5.1
<#
.SYNOPSIS
    Creates or updates the Kubernetes Secrets required by the FinTech MLOps
    Platform data and platform namespaces from a local .env file.

.DESCRIPTION
    Windows PowerShell 5.1 compatible. Never prints secret values or PEM keys.
    Secrets are generated client-side and applied idempotently with
    `kubectl create ... --dry-run=client -o yaml` followed by `kubectl apply`.
    Temporary files are removed in a finally block.

    JWT keys are taken from APP_JWT_PRIVATE_KEY_PEM / APP_JWT_PUBLIC_KEY_PEM
    (or the matching *_FILE variables / -Jwt*KeyFile parameters) when present;
    otherwise an RSA 2048 key pair is generated (PKCS#8 private key + X.509
    SubjectPublicKeyInfo public key) using openssl when available, with a
    built-in .NET fallback.

.PARAMETER EnvFile
    Path to the .env file to read (default: .env).

.PARAMETER DryRun
    Validate inputs and key generation without calling kubectl or writing
    anything to the cluster.

.PARAMETER NamespaceData
    Namespace for the data-layer secrets (default: data).

.PARAMETER NamespacePlatform
    Namespace for the platform secrets (default: platform).

.PARAMETER JwtPrivateKeyFile
    Optional path to a PKCS#8 private key PEM file.

.PARAMETER JwtPublicKeyFile
    Optional path to an X.509 public key PEM file.

.PARAMETER AllowGuestRabbitMq
    Allow RABBITMQ_USER=guest in the Kubernetes Secret. Disabled by default
    because RabbitMQ rejects the built-in `guest` user on remote (network)
    connections in Kubernetes.
#>
[CmdletBinding()]
param(
    [string]$EnvFile = '.env',
    [switch]$DryRun,
    [string]$NamespaceData = 'data',
    [string]$NamespacePlatform = 'platform',
    [string]$JwtPrivateKeyFile = '',
    [string]$JwtPublicKeyFile = '',
    [switch]$AllowGuestRabbitMq
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
function Get-RepoFilePath {
    param([string]$Path)
    if ([System.IO.Path]::IsPathRooted($Path)) {
        return $Path
    }
    return (Join-Path (Get-Location).Path $Path)
}

function Write-Utf8NoBom {
    param(
        [string]$Path,
        [string]$Content
    )
    $encoding = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($Path, $Content, $encoding)
}

function ConvertTo-DerLength {
    param([int]$Length)
    if ($Length -lt 0x80) {
        return ,([byte[]]@([byte]$Length))
    }
    $bytes = New-Object System.Collections.Generic.List[byte]
    $remaining = $Length
    while ($remaining -gt 0) {
        $bytes.Insert(0, [byte]($remaining -band 0xFF))
        $remaining = $remaining -shr 8
    }
    $result = New-Object System.Collections.Generic.List[byte]
    $result.Add([byte](0x80 -bor $bytes.Count))
    $result.AddRange($bytes)
    return ,($result.ToArray())
}

function New-DerTlv {
    param(
        [byte]$Tag,
        [byte[]]$Value
    )
    $lengthBytes = ConvertTo-DerLength -Length $Value.Length
    $result = New-Object byte[] (1 + $lengthBytes.Length + $Value.Length)
    $result[0] = $Tag
    [Array]::Copy($lengthBytes, 0, $result, 1, $lengthBytes.Length)
    [Array]::Copy($Value, 0, $result, 1 + $lengthBytes.Length, $Value.Length)
    return ,$result
}

function New-DerInteger {
    param([byte[]]$Bytes)
    $start = 0
    while ($start -lt ($Bytes.Length - 1) -and $Bytes[$start] -eq 0) {
        $start++
    }
    $trimmed = New-Object byte[] ($Bytes.Length - $start)
    [Array]::Copy($Bytes, $start, $trimmed, 0, $trimmed.Length)
    if (($trimmed[0] -band 0x80) -ne 0) {
        $padded = New-Object byte[] ($trimmed.Length + 1)
        [Array]::Copy($trimmed, 0, $padded, 1, $trimmed.Length)
        $trimmed = $padded
    }
    return ,(New-DerTlv -Tag 0x02 -Value $trimmed)
}

function Join-DerItems {
    param([object[]]$Items)
    $stream = New-Object System.IO.MemoryStream
    try {
        foreach ($item in $Items) {
            $part = [byte[]]$item
            $stream.Write($part, 0, $part.Length)
        }
        return ,($stream.ToArray())
    }
    finally {
        $stream.Dispose()
    }
}

function New-DerSequence {
    param([object[]]$Items)
    $content = Join-DerItems -Items $Items
    return ,(New-DerTlv -Tag 0x30 -Value $content)
}

function ConvertTo-Pem {
    param(
        [string]$Label,
        [byte[]]$Der
    )
    $base64 = [Convert]::ToBase64String($Der)
    $lines = New-Object System.Collections.Generic.List[string]
    for ($offset = 0; $offset -lt $base64.Length; $offset += 64) {
        $count = [Math]::Min(64, $base64.Length - $offset)
        $lines.Add($base64.Substring($offset, $count))
    }
    $body = ($lines.ToArray() -join "`n")
    return ("-----BEGIN $Label-----`n" + $body + "`n-----END $Label-----`n")
}

function New-RsaPemKeyPair {
    # RSA 2048 key pair generated without external tools. The private key is
    # exported as PKCS#8 PrivateKeyInfo and the public key as X.509
    # SubjectPublicKeyInfo (both PEM), matching auth-service expectations.
    $rsa = New-Object System.Security.Cryptography.RSACryptoServiceProvider(2048)
    try {
        $rsa.PersistKeyInCsp = $false
        $parameters = $rsa.ExportParameters($true)
    }
    finally {
        $rsa.Dispose()
    }

    # AlgorithmIdentifier for rsaEncryption (1.2.840.113549.1.1.1) + NULL.
    $algorithmIdentifier = [byte[]]@(
        0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86, 0x48, 0x86, 0xF7,
        0x0D, 0x01, 0x01, 0x01, 0x05, 0x00
    )

    $publicKeyPkcs1 = New-DerSequence -Items @(
        (New-DerInteger -Bytes $parameters.Modulus),
        (New-DerInteger -Bytes $parameters.Exponent)
    )
    $bitStringValue = [byte[]](@([byte]0x00) + $publicKeyPkcs1)
    $bitString = New-DerTlv -Tag 0x03 -Value $bitStringValue
    $subjectPublicKeyInfo = New-DerSequence -Items @($algorithmIdentifier, $bitString)
    $publicPem = ConvertTo-Pem -Label 'PUBLIC KEY' -Der $subjectPublicKeyInfo

    $privateKeyPkcs1 = New-DerSequence -Items @(
        (New-DerInteger -Bytes ([byte[]]@(0x00))),
        (New-DerInteger -Bytes $parameters.Modulus),
        (New-DerInteger -Bytes $parameters.Exponent),
        (New-DerInteger -Bytes $parameters.D),
        (New-DerInteger -Bytes $parameters.P),
        (New-DerInteger -Bytes $parameters.Q),
        (New-DerInteger -Bytes $parameters.DP),
        (New-DerInteger -Bytes $parameters.DQ),
        (New-DerInteger -Bytes $parameters.InverseQ)
    )
    $privateKeyOctet = New-DerTlv -Tag 0x04 -Value $privateKeyPkcs1
    $versionZero = [byte[]]@(0x02, 0x01, 0x00)
    $privateKeyInfo = New-DerSequence -Items @($versionZero, $algorithmIdentifier, $privateKeyOctet)
    $privatePem = ConvertTo-Pem -Label 'PRIVATE KEY' -Der $privateKeyInfo

    return @{
        Private = $privatePem
        Public  = $publicPem
    }
}

function Find-OpenSsl {
    $command = Get-Command openssl -ErrorAction SilentlyContinue
    if ($null -ne $command) {
        return $command.Source
    }
    $candidates = @()
    if ($env:ProgramFiles) {
        $candidates += (Join-Path $env:ProgramFiles 'Git\usr\bin\openssl.exe')
        $candidates += (Join-Path $env:ProgramFiles 'Git\mingw64\bin\openssl.exe')
        $candidates += (Join-Path $env:ProgramFiles 'OpenSSL-Win64\bin\openssl.exe')
    }
    if (${env:ProgramFiles(x86)}) {
        $candidates += (Join-Path ${env:ProgramFiles(x86)} 'Git\usr\bin\openssl.exe')
    }
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) {
            return $candidate
        }
    }
    return $null
}

function New-OpenSslPemKeyPair {
    param(
        [string]$OpenSslPath,
        [string]$TempRoot
    )
    $privatePath = Join-Path $TempRoot 'jwt-private.pem'
    $publicPath = Join-Path $TempRoot 'jwt-public.pem'
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        & $OpenSslPath genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out $privatePath 2>&1 | Out-Null
        $generateExitCode = $LASTEXITCODE
        if ($generateExitCode -ne 0) {
            throw 'openssl failed to generate the RSA private key.'
        }
        & $OpenSslPath pkey -in $privatePath -pubout -out $publicPath 2>&1 | Out-Null
        $deriveExitCode = $LASTEXITCODE
        if ($deriveExitCode -ne 0) {
            throw 'openssl failed to derive the RSA public key.'
        }
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    $privatePem = ([System.IO.File]::ReadAllText($privatePath)).Replace("`r`n", "`n").Trim() + "`n"
    $publicPem = ([System.IO.File]::ReadAllText($publicPath)).Replace("`r`n", "`n").Trim() + "`n"
    return @{
        Private = $privatePem
        Public  = $publicPem
    }
}

function Read-PemValue {
    param(
        [string]$EnvName,
        [string]$ExplicitFile,
        [hashtable]$Values
    )
    if ($Values.ContainsKey($EnvName)) {
        $raw = [string]$Values[$EnvName]
        if ($raw.Length -gt 0) {
            $normalized = $raw.Replace('\n', "`n").Replace("`r`n", "`n")
            return $normalized.Trim() + "`n"
        }
    }
    $filePath = $ExplicitFile
    $fileEnvName = $EnvName + '_FILE'
    if ((-not $filePath) -and $Values.ContainsKey($fileEnvName)) {
        $filePath = [string]$Values[$fileEnvName]
    }
    if ($filePath) {
        $resolved = Get-RepoFilePath -Path $filePath
        if (-not (Test-Path -LiteralPath $resolved)) {
            throw "PEM file for $EnvName not found: $resolved"
        }
        $content = ([System.IO.File]::ReadAllText($resolved)).Replace("`r`n", "`n")
        return $content.Trim() + "`n"
    }
    return ''
}

function Ensure-KubernetesNamespace {
    param([string]$Namespace)
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $existing = & kubectl get namespace $Namespace --ignore-not-found -o name 2>$null
        $lookupExitCode = $LASTEXITCODE
        if ($lookupExitCode -eq 0 -and -not [string]::IsNullOrWhiteSpace((@($existing) -join ''))) {
            return
        }
        & kubectl create namespace $Namespace 2>$null | Out-Null
        $createExitCode = $LASTEXITCODE
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    if ($createExitCode -ne 0) {
        throw "Unable to ensure namespace $Namespace (exit code $createExitCode)."
    }
    Write-Host "Created namespace $Namespace"
}

function Apply-KubernetesSecret {
    param(
        [string]$Namespace,
        [string]$Name,
        [System.Collections.Specialized.OrderedDictionary]$Values,
        [string]$TempRoot
    )
    $secretDir = Join-Path $TempRoot ($Namespace + '-' + $Name)
    New-Item -ItemType Directory -Path $secretDir -Force | Out-Null
    $createArguments = @(
        'create', 'secret', 'generic', $Name,
        '--namespace', $Namespace,
        '--dry-run=client', '-o', 'yaml'
    )
    foreach ($key in $Values.Keys) {
        $valueFile = Join-Path $secretDir $key
        Write-Utf8NoBom -Path $valueFile -Content ([string]$Values[$key])
        $createArguments += "--from-file=$key=$valueFile"
    }
    $previousPreference = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $yamlLines = & kubectl @createArguments 2>$null
        $createExitCode = $LASTEXITCODE
        if ($createExitCode -ne 0) {
            throw "kubectl create secret failed for $Namespace/$Name (exit code $createExitCode)."
        }
        $yamlPath = Join-Path $secretDir 'secret.yaml'
        Write-Utf8NoBom -Path $yamlPath -Content ((@($yamlLines) -join "`n") + "`n")
        & kubectl apply -f $yamlPath 2>$null | Out-Null
        $applyExitCode = $LASTEXITCODE
        if ($applyExitCode -ne 0) {
            throw "kubectl apply failed for $Namespace/$Name (exit code $applyExitCode)."
        }
    }
    finally {
        $ErrorActionPreference = $previousPreference
    }
    Write-Host "Applied secret $Namespace/$Name"
}

# ---------------------------------------------------------------------------
# Parse .env
# ---------------------------------------------------------------------------
$envPath = Get-RepoFilePath -Path $EnvFile
if (-not (Test-Path -LiteralPath $envPath)) {
    throw "Environment file not found: $envPath"
}

$envValues = @{}
foreach ($rawLine in (Get-Content -LiteralPath $envPath -Encoding UTF8)) {
    $line = ([string]$rawLine).Trim()
    if ($line.Length -eq 0 -or $line.StartsWith('#')) {
        continue
    }
    if ($line.StartsWith('export ')) {
        $line = $line.Substring(7).TrimStart()
    }
    $separatorIndex = $line.IndexOf('=')
    if ($separatorIndex -lt 1) {
        continue
    }
    $key = $line.Substring(0, $separatorIndex).Trim()
    $value = $line.Substring($separatorIndex + 1).Trim()
    if ($value.Length -ge 2) {
        $firstChar = $value[0]
        $lastChar = $value[$value.Length - 1]
        if (($firstChar -eq '"' -and $lastChar -eq '"') -or ($firstChar -eq "'" -and $lastChar -eq "'")) {
            $value = $value.Substring(1, $value.Length - 2)
        }
    }
    $envValues[$key] = $value
}

function Get-ConfigValue {
    param(
        [string]$Name,
        [string]$Default = ''
    )
    if ($envValues.ContainsKey($Name)) {
        $value = [string]$envValues[$Name]
        if ($value.Length -gt 0) {
            return $value
        }
    }
    return $Default
}

$postgresDb = Get-ConfigValue -Name 'POSTGRES_DB' -Default 'fintech'
if ($postgresDb -eq 'mlflow') {
    throw "POSTGRES_DB must differ from the isolated MLflow database name 'mlflow'."
}
if ($postgresDb -ne 'fintech') {
    Write-Warning "POSTGRES_DB is '$postgresDb' in the environment file, but the ConfigMap data-config (k8s/base/data/configmap.yaml) keeps 'fintech' for the PostgreSQL StatefulSet. Update data-config if another database name is intended."
}

$rabbitmqUser = Get-ConfigValue -Name 'RABBITMQ_USER' -Default 'fintech'
$rabbitmqPassword = Get-ConfigValue -Name 'RABBITMQ_PASSWORD' -Default 'changeme_rabbitmq'
if ($rabbitmqUser -eq 'guest' -and -not $AllowGuestRabbitMq) {
    throw "RABBITMQ_USER=guest is rejected: RabbitMQ forbids the built-in 'guest' user on remote (network) connections in Kubernetes. Set a non-guest user in .env (e.g. RABBITMQ_USER=fintech with RABBITMQ_PASSWORD=<secret>), or pass -AllowGuestRabbitMq explicitly for local-only clusters if you really need it."
}

if (-not $DryRun) {
    $kubectlCommand = Get-Command kubectl -ErrorAction SilentlyContinue
    if ($null -eq $kubectlCommand) {
        throw 'kubectl was not found in PATH. Install kubectl or use -DryRun to validate only.'
    }
}

# ---------------------------------------------------------------------------
# Resolve or generate JWT PEM keys
# ---------------------------------------------------------------------------
$jwtPrivatePem = Read-PemValue -EnvName 'APP_JWT_PRIVATE_KEY_PEM' -ExplicitFile $JwtPrivateKeyFile -Values $envValues
$jwtPublicPem = Read-PemValue -EnvName 'APP_JWT_PUBLIC_KEY_PEM' -ExplicitFile $JwtPublicKeyFile -Values $envValues

if (($jwtPrivatePem -and -not $jwtPublicPem) -or (-not $jwtPrivatePem -and $jwtPublicPem)) {
    throw 'Provide both APP_JWT_PRIVATE_KEY_PEM and APP_JWT_PUBLIC_KEY_PEM (or neither to generate a pair).'
}

$tempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ('k8s-secrets-' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $tempRoot -Force | Out-Null

try {
    if (-not $jwtPrivatePem) {
        $opensslPath = Find-OpenSsl
        if ($opensslPath) {
            $pair = New-OpenSslPemKeyPair -OpenSslPath $opensslPath -TempRoot $tempRoot
        }
        else {
            $pair = New-RsaPemKeyPair
        }
        $jwtPrivatePem = $pair.Private
        $jwtPublicPem = $pair.Public
    }

    # -----------------------------------------------------------------------
    # Build secret definitions
    # -----------------------------------------------------------------------
    $postgresSecret = [ordered]@{
        POSTGRES_USER             = Get-ConfigValue -Name 'POSTGRES_USER' -Default 'fintech_user'
        POSTGRES_PASSWORD         = Get-ConfigValue -Name 'POSTGRES_PASSWORD' -Default 'changeme_postgres'
        AUTH_DB_PASSWORD          = Get-ConfigValue -Name 'AUTH_DB_PASSWORD' -Default 'changeme_auth'
        CUSTOMER_DB_PASSWORD      = Get-ConfigValue -Name 'CUSTOMER_DB_PASSWORD' -Default 'changeme_customer'
        TRANSACTION_DB_PASSWORD   = Get-ConfigValue -Name 'TRANSACTION_DB_PASSWORD' -Default 'changeme_transaction'
        RISK_DB_PASSWORD          = Get-ConfigValue -Name 'RISK_DB_PASSWORD' -Default 'changeme_risk'
        NOTIFICATION_DB_PASSWORD  = Get-ConfigValue -Name 'NOTIFICATION_DB_PASSWORD' -Default 'changeme_notification'
        AUDIT_DB_PASSWORD         = Get-ConfigValue -Name 'AUDIT_DB_PASSWORD' -Default 'changeme_audit'
        MLFLOW_DB_PASSWORD        = Get-ConfigValue -Name 'MLFLOW_DB_PASSWORD' -Default 'changeme_mlflow'
    }

    $minioSecret = [ordered]@{
        MINIO_ROOT_USER     = Get-ConfigValue -Name 'MINIO_ROOT_USER' -Default 'minioadmin'
        MINIO_ROOT_PASSWORD = Get-ConfigValue -Name 'MINIO_ROOT_PASSWORD' -Default 'changeme_minio'
    }

    $rabbitmqSecret = [ordered]@{
        RABBITMQ_DEFAULT_USER = $rabbitmqUser
        RABBITMQ_DEFAULT_PASS = $rabbitmqPassword
    }

    $platformDbSecret = [ordered]@{
        AUTH_DB_PASSWORD         = Get-ConfigValue -Name 'AUTH_DB_PASSWORD' -Default 'changeme_auth'
        CUSTOMER_DB_PASSWORD     = Get-ConfigValue -Name 'CUSTOMER_DB_PASSWORD' -Default 'changeme_customer'
        TRANSACTION_DB_PASSWORD  = Get-ConfigValue -Name 'TRANSACTION_DB_PASSWORD' -Default 'changeme_transaction'
        RISK_DB_PASSWORD         = Get-ConfigValue -Name 'RISK_DB_PASSWORD' -Default 'changeme_risk'
        NOTIFICATION_DB_PASSWORD = Get-ConfigValue -Name 'NOTIFICATION_DB_PASSWORD' -Default 'changeme_notification'
        AUDIT_DB_PASSWORD        = Get-ConfigValue -Name 'AUDIT_DB_PASSWORD' -Default 'changeme_audit'
    }

    $platformServiceSecret = [ordered]@{
        INTERNAL_API_KEY                                  = Get-ConfigValue -Name 'INTERNAL_API_KEY' -Default 'changeme_ml_internal_key'
        APP_SERVICE_CLIENT_TRANSACTION_SERVICE_SECRET     = Get-ConfigValue -Name 'APP_SERVICE_CLIENT_TRANSACTION_SERVICE_SECRET' -Default 'changeme_transaction_service_secret'
        APP_SERVICE_CLIENT_RISK_SERVICE_SECRET            = Get-ConfigValue -Name 'APP_SERVICE_CLIENT_RISK_SERVICE_SECRET' -Default 'changeme_risk_service_secret'
        RABBITMQ_USER                                     = $rabbitmqUser
        RABBITMQ_PASSWORD                                 = $rabbitmqPassword
        AWS_ACCESS_KEY_ID                                 = Get-ConfigValue -Name 'AWS_ACCESS_KEY_ID' -Default (Get-ConfigValue -Name 'MINIO_ROOT_USER' -Default 'minioadmin')
        AWS_SECRET_ACCESS_KEY                             = Get-ConfigValue -Name 'AWS_SECRET_ACCESS_KEY' -Default (Get-ConfigValue -Name 'MINIO_ROOT_PASSWORD' -Default 'changeme_minio')
    }

    $platformJwtSecret = [ordered]@{
        APP_JWT_PRIVATE_KEY_PEM = $jwtPrivatePem
        APP_JWT_PUBLIC_KEY_PEM  = $jwtPublicPem
    }

    $secrets = @(
        @{ Namespace = $NamespaceData; Name = 'postgres-credentials'; Values = $postgresSecret }
        @{ Namespace = $NamespaceData; Name = 'minio-credentials'; Values = $minioSecret }
        @{ Namespace = $NamespaceData; Name = 'rabbitmq-credentials'; Values = $rabbitmqSecret }
        @{ Namespace = $NamespacePlatform; Name = 'platform-db-credentials'; Values = $platformDbSecret }
        @{ Namespace = $NamespacePlatform; Name = 'platform-service-secrets'; Values = $platformServiceSecret }
        @{ Namespace = $NamespacePlatform; Name = 'platform-auth-jwt'; Values = $platformJwtSecret }
    )

    $githubToken = Get-ConfigValue -Name 'GITHUB_TOKEN' -Default ''
    if ($githubToken.Length -gt 0) {
        $githubSecret = [ordered]@{
            GITHUB_TOKEN = $githubToken
        }
        $secrets += @{ Namespace = $NamespaceData; Name = 'github-credentials'; Values = $githubSecret }
    }

    if ($DryRun) {
        Write-Host ("Dry run: validated {0} secrets ({1})." -f $secrets.Count, (($secrets | ForEach-Object { $_.Namespace + '/' + $_.Name }) -join ', '))
        Write-Host "Dry run: no cluster resources were modified."
    }
    else {
        $targetNamespaces = @($NamespaceData, $NamespacePlatform) | Select-Object -Unique
        foreach ($targetNamespace in $targetNamespaces) {
            Ensure-KubernetesNamespace -Namespace $targetNamespace
        }
        foreach ($secret in $secrets) {
            Apply-KubernetesSecret -Namespace $secret.Namespace -Name $secret.Name -Values $secret.Values -TempRoot $tempRoot
        }
        Write-Host ("Applied {0} secrets." -f $secrets.Count)
    }
}
finally {
    if (Test-Path -LiteralPath $tempRoot) {
        Remove-Item -LiteralPath $tempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
