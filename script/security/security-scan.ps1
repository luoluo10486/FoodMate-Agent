[CmdletBinding()]
param(
    [switch]$Strict,
    [switch]$RunNpmAudit,
    [switch]$RunMavenDependencyCheck,
    [switch]$MavenDependencyCheckOffline,
    [string]$MavenDependencyCheckDataDirectory = "",
    [ValidateRange(1, 3600)]
    [int]$MavenDependencyCheckTimeoutSeconds = 180
)

$ErrorActionPreference = "Stop"
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "../..")).Path
$failures = [System.Collections.Generic.List[string]]::new()
$skipped = [System.Collections.Generic.List[string]]::new()

function ConvertTo-ProcessArgument([string]$Value) {
    if ($null -eq $Value) { return '""' }
    $builder = [System.Text.StringBuilder]::new()
    [void]$builder.Append('"')
    $backslashCount = 0
    foreach ($character in $Value.ToCharArray()) {
        if ($character -eq '\') {
            $backslashCount++
        } elseif ($character -eq '"') {
            for ($index = 0; $index -lt (2 * $backslashCount + 1); $index++) {
                [void]$builder.Append('\')
            }
            [void]$builder.Append('"')
            $backslashCount = 0
        } else {
            for ($index = 0; $index -lt $backslashCount; $index++) {
                [void]$builder.Append('\')
            }
            [void]$builder.Append($character)
            $backslashCount = 0
        }
    }
    for ($index = 0; $index -lt (2 * $backslashCount); $index++) {
        [void]$builder.Append('\')
    }
    [void]$builder.Append('"')
    return $builder.ToString()
}

function Invoke-ProcessText([string]$FilePath, [string[]]$Arguments) {
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $FilePath
    $startInfo.WorkingDirectory = (Get-Location).Path
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    if ($null -ne $startInfo.PSObject.Properties['ArgumentList']) {
        foreach ($argument in $Arguments) { [void]$startInfo.ArgumentList.Add($argument) }
    } else {
        $startInfo.Arguments = (@($Arguments | ForEach-Object { ConvertTo-ProcessArgument $_ }) -join ' ')
    }
    $process = [System.Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    [void]$process.Start()
    $stdout = $process.StandardOutput.ReadToEnd()
    $stderr = $process.StandardError.ReadToEnd()
    $process.WaitForExit()
    [pscustomobject]@{ ExitCode = $process.ExitCode; Stdout = $stdout; Stderr = $stderr }
}

function Invoke-ProcessTextWithTimeout(
    [string]$FilePath,
    [string[]]$Arguments,
    [int]$TimeoutSeconds
) {
    $startInfo = [System.Diagnostics.ProcessStartInfo]::new()
    $startInfo.FileName = $FilePath
    $startInfo.WorkingDirectory = (Get-Location).Path
    $startInfo.UseShellExecute = $false
    $startInfo.CreateNoWindow = $true
    $startInfo.RedirectStandardOutput = $true
    $startInfo.RedirectStandardError = $true
    if ($null -ne $startInfo.PSObject.Properties['ArgumentList']) {
        foreach ($argument in $Arguments) { [void]$startInfo.ArgumentList.Add($argument) }
    } else {
        $startInfo.Arguments = (@($Arguments | ForEach-Object { ConvertTo-ProcessArgument $_ }) -join ' ')
    }

    $process = [System.Diagnostics.Process]::new()
    $process.StartInfo = $startInfo
    [void]$process.Start()
    $stdoutTask = $process.StandardOutput.ReadToEndAsync()
    $stderrTask = $process.StandardError.ReadToEndAsync()
    if (-not $process.WaitForExit($TimeoutSeconds * 1000)) {
        try {
            $process.Kill($true)
        } catch [System.Management.Automation.MethodException] {
            $process.Kill()
        }
        [void]$process.WaitForExit(5000)
        return [pscustomobject]@{
            ExitCode = $null
            TimedOut = $true
            Stdout = $stdoutTask.GetAwaiter().GetResult()
            Stderr = $stderrTask.GetAwaiter().GetResult()
        }
    }

    [void]$process.WaitForExit()
    [pscustomobject]@{
        ExitCode = $process.ExitCode
        TimedOut = $false
        Stdout = $stdoutTask.GetAwaiter().GetResult()
        Stderr = $stderrTask.GetAwaiter().GetResult()
    }
}

function Get-ScannableWorktreeFiles([string]$Root, [string[]]$TrackedFiles) {
    $extensions = @(
        '.c', '.cc', '.conf', '.config', '.cpp', '.cs', '.env', '.example', '.go', '.h',
        '.html', '.ini', '.java', '.js', '.json', '.md', '.properties', '.ps1', '.py',
        '.sql', '.sh', '.ts', '.tsx', '.txt', '.xml', '.yaml', '.yml'
    )
    $candidatePaths = [System.Collections.Generic.HashSet[string]]::new(
        [System.StringComparer]::OrdinalIgnoreCase
    )
    foreach ($relativePath in $TrackedFiles) { [void]$candidatePaths.Add($relativePath) }

    $untrackedResult = Invoke-ProcessText "git.exe" @("-c", "core.quotePath=false", "ls-files", "-z", "--others", "--exclude-standard")
    if ($untrackedResult.ExitCode -eq 0) {
        foreach ($relativePath in ($untrackedResult.Stdout -split "`0" | Where-Object { $_ })) {
            [void]$candidatePaths.Add($relativePath)
        }
    }

    # Ignored environment files are deliberately added explicitly. They are the most
    # important local files for this check, but must never be added to Git.
    foreach ($relativePath in @('.env', '.env.local', 'docker/.env')) {
        if (Test-Path -LiteralPath (Join-Path $Root $relativePath)) {
            [void]$candidatePaths.Add($relativePath)
        }
    }

    foreach ($relativePath in $candidatePaths) {
        $fullPath = Join-Path $Root $relativePath
        if (-not (Test-Path -LiteralPath $fullPath -PathType Leaf)) { continue }
        if ($fullPath -match '(?i)[\\/](\.git|node_modules|target|dist|__pycache__|\.pytest_cache)[\\/]') {
            continue
        }
        $extension = [System.IO.Path]::GetExtension($fullPath).ToLowerInvariant()
        if ($extensions -contains $extension -or [System.IO.Path]::GetFileName($fullPath) -like '.env*') {
            $relativePath
        }
    }
}

function Test-IgnoredLocalEnvironmentFile([string]$RelativePath) {
    $fileName = [System.IO.Path]::GetFileName($RelativePath)
    return $fileName -eq '.env' -or (
        $fileName.StartsWith('.env.', [System.StringComparison]::OrdinalIgnoreCase) -and
        $fileName -notin @('.env.example', '.env.template')
    )
}

Push-Location $repoRoot
try {
    $trackedResult = Invoke-ProcessText "git.exe" @("-c", "core.quotePath=false", "ls-files", "-z")
    if ($trackedResult.ExitCode -ne 0) {
        throw "unable to enumerate tracked files"
    }
    $trackedFiles = @($trackedResult.Stdout -split "`0" | Where-Object { $_ })

    # These patterns intentionally target high-confidence credential formats only. Generic
    # words such as password/secret are too noisy for an executable repository gate.
    $secretPatterns = @(
        '-----BEGIN (RSA|EC|OPENSSH|DSA|PRIVATE) KEY-----',
        '(?i)\bAKIA[0-9A-Z]{16}\b',
        '(?i)\bsk-[A-Za-z0-9]{24,}\b',
        '(?i)\b(?:ghp|github_pat)_[A-Za-z0-9_]{20,}\b',
        '(?i)\bAIza[0-9A-Za-z_-]{30,}\b'
    )
    $secretHits = @()
    foreach ($pattern in $secretPatterns) {
        $grepResult = Invoke-ProcessText "git.exe" @("grep", "-n", "-I", "-P", $pattern, "--")
        if ($grepResult.ExitCode -eq 0) {
            $secretHits += @($grepResult.Stdout -split "`r?`n" | Where-Object { $_ })
        }
    }
    $workingTreeSecretHits = [System.Collections.Generic.List[string]]::new()
    $ignoredLocalSecretHits = [System.Collections.Generic.List[string]]::new()
    $scanFiles = @(Get-ScannableWorktreeFiles $repoRoot $trackedFiles | Select-Object -Unique)
    foreach ($relativePath in $scanFiles) {
        $fullPath = Join-Path $repoRoot $relativePath
        try {
            $content = [System.IO.File]::ReadAllText($fullPath)
        } catch [System.IO.IOException] {
            continue
        } catch [System.UnauthorizedAccessException] {
            continue
        }
        foreach ($pattern in $secretPatterns) {
            if ([regex]::IsMatch($content, $pattern)) {
                if (Test-IgnoredLocalEnvironmentFile $relativePath) {
                    $ignoredLocalSecretHits.Add($relativePath)
                } else {
                    $workingTreeSecretHits.Add($relativePath)
                }
                break
            }
        }
    }
    if ($secretHits.Count -gt 0) {
        $failures.Add("tracked secret pattern hits: $($secretHits.Count)")
    }
    if ($workingTreeSecretHits.Count -gt 0) {
        $failures.Add("working tree secret pattern hits: $($workingTreeSecretHits.Count)")
    }

    $trackedEnvFiles = @(
        $trackedFiles |
            Where-Object { $_ -match '(^|/)\.env($|\.)' -and $_ -notmatch '(^|/)\.env\.example$' }
    )
    if ($trackedEnvFiles.Count -gt 0) {
        $failures.Add("tracked environment files: $($trackedEnvFiles.Count)")
    }

    $mavenDependencyCheckStatus = "not_requested"
    $mavenDependencyCheckMode = "not_requested"

    if (($MavenDependencyCheckOffline -or
            -not [string]::IsNullOrWhiteSpace($MavenDependencyCheckDataDirectory)) -and
        -not $RunMavenDependencyCheck) {
        throw "Maven dependency-check options require -RunMavenDependencyCheck"
    }

    if ($RunNpmAudit) {
        $npm = Get-Command npm.cmd -ErrorAction SilentlyContinue
        if ($null -eq $npm) {
            $skipped.Add("npm audit: npm.cmd not found")
        } elseif (-not (Test-Path -LiteralPath (Join-Path $repoRoot "foodmate-ui/package-lock.json"))) {
            $skipped.Add("npm audit: package-lock.json not found")
        } else {
            Push-Location (Join-Path $repoRoot "foodmate-ui")
            try {
                # The audit API is provided by the official registry; a developer's
                # package download mirror may not expose npm's advisory endpoint.
                $auditOutput = (& npm.cmd audit --registry https://registry.npmjs.org --omit=dev --audit-level=high --package-lock-only 2>&1 | Out-String)
                $npmExitCode = $LASTEXITCODE
                if ($npmExitCode -ne 0) {
                    if ($auditOutput -match "(?i)(audit endpoint returned an error|not[_ ]implemented|404\s+Not\s+Found.*npm/v1/security|eai_again|enotfound|econnrefused|etimedout|network request failed)") {
                        $skipped.Add("npm audit: registry advisory endpoint unavailable")
                    } else {
                        $failures.Add("npm audit reported high-or-critical findings")
                    }
                }
            } finally {
                Pop-Location
            }
        }
    }

    if ($RunMavenDependencyCheck) {
        $mavenDependencyCheckMode = if ($MavenDependencyCheckOffline) { "offline" } else { "online" }
        $maven = Join-Path $repoRoot "mvnw.cmd"
        if (-not (Test-Path -LiteralPath $maven)) {
            $mavenDependencyCheckStatus = "skipped"
            $skipped.Add("OWASP dependency check: mvnw.cmd not found")
        } else {
            $dependencyCheckArguments = [System.Collections.Generic.List[string]]::new()
            foreach ($argument in @(
                "-B",
                "-ntp",
                "org.owasp:dependency-check-maven:12.1.0:check",
                "-DfailBuildOnCVSS=7",
                "-DskipTests=true"
            )) {
                $dependencyCheckArguments.Add($argument)
            }
            $autoUpdateArgument = if ($MavenDependencyCheckOffline) {
                "-DautoUpdate=false"
            } else {
                "-DautoUpdate=true"
            }
            $dependencyCheckArguments.Add($autoUpdateArgument)
            if (-not [string]::IsNullOrWhiteSpace($MavenDependencyCheckDataDirectory)) {
                $dependencyCheckArguments.Add(
                    "-Ddata.directory=$MavenDependencyCheckDataDirectory"
                )
            }
            $dependencyCheck = Invoke-ProcessTextWithTimeout $maven @($dependencyCheckArguments) `
                $MavenDependencyCheckTimeoutSeconds
            if ($dependencyCheck.TimedOut) {
                $mavenDependencyCheckStatus = "timed_out"
                $failures.Add(
                    "OWASP dependency-check timed out after $MavenDependencyCheckTimeoutSeconds seconds"
                )
            } elseif ($dependencyCheck.ExitCode -ne 0) {
                $mavenDependencyCheckStatus = "failed"
                $failures.Add("OWASP dependency-check reported findings or could not complete")
            } else {
                $mavenDependencyCheckStatus = "passed"
            }
        }
    }

    if ($Strict -and $skipped.Count -gt 0) {
        foreach ($item in $skipped) { $failures.Add("strict mode: $item") }
    }

    Write-Output "tracked_secret_scan_hits=$($secretHits.Count)"
    Write-Output "working_tree_secret_scan_hits=$($workingTreeSecretHits.Count)"
    Write-Output "ignored_local_secret_files=$($ignoredLocalSecretHits.Count)"
    Write-Output "tracked_env_files=$($trackedEnvFiles.Count)"
    Write-Output "maven_dependency_check_mode=$mavenDependencyCheckMode"
    Write-Output "maven_dependency_check_status=$mavenDependencyCheckStatus"
    Write-Output "skipped_checks=$($skipped.Count)"
    foreach ($item in $skipped) { Write-Warning $item }
    if ($failures.Count -gt 0) {
        foreach ($item in $failures) { Write-Error $item }
        exit 1
    }
    Write-Output "security_scan_status=passed"
    exit 0
} finally {
    Pop-Location
}
