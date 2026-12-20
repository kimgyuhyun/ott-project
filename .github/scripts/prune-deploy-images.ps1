param(
    [Parameter(Mandatory)][string]$Owner,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string]$DeployedSha,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
function Invoke-Docker {
    # PS 5.1: stderr must not turn into a terminating error before checking the exit code.
    $ErrorActionPreference = 'Continue'
    $result = @(& docker @args 2>&1)
    if ($LASTEXITCODE -ne 0) { throw "docker $($args[0]) failed (exit $LASTEXITCODE)" }
    $result | Where-Object { $_ -is [string] }
}

try {
    $repos = @('ott-backend','ott-frontend','ott-egress-proxy','ott-smtp-proxy','ott-migrate') |
        ForEach-Object { "ghcr.io/$($Owner.ToLower())/$_" }
    $containers = @(Invoke-Docker ps -aq)
    $used = @()
    if ($containers.Count) { $used = @(Invoke-Docker container inspect --format '{{.Image}}' @containers) }
    $images = @(Invoke-Docker image ls --no-trunc --format '{{.Repository}}|{{.Tag}}|{{.ID}}')
    foreach ($repo in $repos) {
        $entries = @(foreach ($line in $images) {
            $name, $tag, $id = $line -split '\|'
            if ($name -ceq $repo -and $tag -cmatch '^[0-9a-f]{40}$') {
                $created = Invoke-Docker image inspect --format '{{.Created}}' $id
                [pscustomobject]@{ Tag=$tag; Id=$id; Created=[datetimeoffset]::Parse($created) }
            }
        })
        foreach ($entry in ($entries | Sort-Object Created -Descending | Select-Object -Skip 5)) {
            if ($entry.Tag -eq $DeployedSha -or $used -contains $entry.Id) { continue }
            $ref = "${repo}:$($entry.Tag)"
            if ($DryRun) { Write-Output $ref; continue }
            try { Invoke-Docker rmi $ref | Out-Null }
            catch { Write-Warning "Image retention: $ref - $($_.Exception.Message)" }
        }
    }
} catch { Write-Warning "Image retention: $($_.Exception.Message)" }
finally { $global:LASTEXITCODE = 0 }
