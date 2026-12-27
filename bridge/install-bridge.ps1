# Install Peacock Bridge: full bundle, auto-start at logon, restart on failure.
# Copies every sibling module + RAG + personality (a bridge-only copy used
# to silently lose Cognitive/Agents37/pairing on a clean install).
# State folders (agent_state, cognitive_state) and token/device files are
# never overwritten. No admin needed. No secrets are printed.
$ErrorActionPreference = 'Stop'
$dst = "$env:USERPROFILE\PeacockBridge"
New-Item -ItemType Directory -Force $dst | Out-Null

$files = @(
  'peacock_bridge.py',
  'peacock_cognitive.py',
  'peacock_cognitive_rag.py',
  'peacock_cognitive_security.py',
  'peacock_cognitive_memory.py',
  'peacock_agents37.py',
  'peacock_pairing.py',
  'rag_tools.jsonl',
  'rag_cognitive.jsonl',
  'PERSONALITY.md',
  'README.md'
)

# Back up what is being replaced, once per install run.
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$backup = Join-Path $dst ".bak-install-$stamp"
foreach ($f in $files) {
  $src = Join-Path $PSScriptRoot $f
  if (-not (Test-Path $src)) { throw "missing bundle file: $f" }
  $old = Join-Path $dst $f
  if (Test-Path $old) {
    New-Item -ItemType Directory -Force $backup | Out-Null
    Copy-Item $old (Join-Path $backup $f) -Force
  }
  Copy-Item $src $dst -Force
}
Write-Host "bundle copied: $($files.Count) files -> $dst"

$py = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $py) {
  $py = Get-ChildItem "$env:APPDATA\uv\python" -Recurse -Filter python.exe -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
}
if (-not $py) { throw 'python.exe not found' }
$pyw = $py -replace 'python\.exe$', 'pythonw.exe'
if (-not (Test-Path $pyw)) { $pyw = $py }

# Syntax-check the whole bundle before touching the running task.
foreach ($f in $files | Where-Object { $_ -like '*.py' }) {
  & $py -m py_compile (Join-Path $dst $f)
  if ($LASTEXITCODE -ne 0) { throw "syntax check failed: $f" }
}

$action  = New-ScheduledTaskAction -Execute $pyw -Argument "`"$dst\peacock_bridge.py`"" -WorkingDirectory $dst
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -RestartCount 10 -RestartInterval (New-TimeSpan -Minutes 1) `
  -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit (New-TimeSpan -Hours 0)
Register-ScheduledTask -TaskName 'PeacockBridge' -Action $action -Trigger $trigger `
  -Settings $settings -Force | Out-Null

# Restart cleanly so the new bundle is what actually runs.
Stop-ScheduledTask -TaskName 'PeacockBridge' -ErrorAction SilentlyContinue
Start-Sleep -Seconds 2
Start-ScheduledTask -TaskName 'PeacockBridge'

$deadline = (Get-Date).AddSeconds(60)
$health = $null
while ((Get-Date) -lt $deadline) {
  try {
    $health = Invoke-RestMethod 'http://127.0.0.1:8080/health' -TimeoutSec 5
    if ($health.ok) { break }
  } catch { Start-Sleep -Seconds 2 }
}
if (-not $health -or -not $health.ok) { throw 'bridge did not become healthy in 60s' }

$discover = Invoke-RestMethod 'http://127.0.0.1:8080/discover' -TimeoutSec 5
$agents37 = Invoke-RestMethod 'http://127.0.0.1:8080/agents37' -TimeoutSec 10
$desktop  = Invoke-WebRequest 'http://127.0.0.1:8080/desktop' -TimeoutSec 10 -UseBasicParsing

[ordered]@{
  ok            = $true
  display_model = $health.display_model
  rag_chunks    = $health.rag_chunks
  pairing       = $discover.pairing
  auth_mode     = $discover.auth_mode
  agents37      = $agents37.agents_count
  desktop_http  = $desktop.StatusCode
  backup        = $backup
} | ConvertTo-Json
