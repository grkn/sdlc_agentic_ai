$ErrorActionPreference = 'Stop'
$java = if ($env:JAVA_HOME) { Join-Path $env:JAVA_HOME 'bin\java.exe' } else { 'java.exe' }
$target = Join-Path (Split-Path -Parent $PSScriptRoot) 'target'
$jar = Join-Path $target 'agent-runtime-0.1.0-SNAPSHOT.jar'
if (-not (Test-Path -LiteralPath $jar)) { throw 'Run mvn clean verify first' }
$db = Join-Path $target ('restart-postgres-' + [guid]::NewGuid().ToString('N'))
function Invoke-WorkflowProcess([string[]]$Arguments) {
    $result = & $java "-Dagent.db=$db" -jar $jar @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Child process failed" }
    return $result
}
Invoke-WorkflowProcess @('create','restart-check','90','10','--demo-defect')
$step = Invoke-WorkflowProcess @('step','restart-check')
if ($step[-1] -notmatch 'status=DEFINING_REQUIREMENTS version=2 retryCount=0 currentAgent=Product Owner') { throw 'expected active Product Owner' }
foreach ($n in 2..8) { $step = Invoke-WorkflowProcess @('step','restart-check') }
$failed = Invoke-WorkflowProcess @('show','restart-check')
$failed[-1]
if ($failed[-1] -notmatch 'status=FAILED version=9 retryCount=0 currentAgent=Tester expected=100 actual=90') { throw 'expected failed assertion after restart' }
$scheduled = Invoke-WorkflowProcess @('step','restart-check')
$scheduled[-2]
if ($scheduled[-1] -notmatch 'status=RETRY_PENDING version=11 retryCount=1 currentAgent=Developer') { throw 'expected a pending retry' }
if ($scheduled[-2] -notmatch 'RETRY_REQUESTED.*Developer.*REWORK') { throw 'expected a queued rework' }
$complete = Invoke-WorkflowProcess @('run','restart-check')
$complete
$readback = Invoke-WorkflowProcess @('show','restart-check')
$retry = Invoke-WorkflowProcess @('run','restart-check')
if ($complete[-1] -notmatch 'status=COMPLETED version=15 retryCount=1 currentAgent=Tester expected=100 actual=100') { throw 'expected completion' }
if (($complete -join '\n') -ne ($readback -join '\n') -or ($retry -join '\n') -ne ($complete -join '\n')) { throw 'different state after startup' }
Write-Output 'PASS - restart, replay and duplicate prevention'
