# check-usage.ps1 - P1-C2 usage_record acceptance check (K-63: coder does not self-accept)
#
# Usage:
#   powershell -File scripts\check-usage.ps1 -TaskId <id>
#   powershell -File scripts\check-usage.ps1 -TaskId <id> -Container mn-postgres-1 -Database meetingnotes -User mn
#
# Checks (all from the real DB, no local json/cache):
#   1) at least 2 rows for the task
#   2) both kind='asr' and kind='llm' exist
#   3) funded_by is not empty on every row
#   4) per row: amount_cny == units_in*unit_price_in (+ units_out*unit_price_out for llm)
#      within 1e-6; ASR rows must have units_out=0 and unit_price_out=0
# Output: PASS + exit 0 when everything passes; FAIL: <reason> + exit 1 otherwise.
#
# ASCII only on purpose: Windows PowerShell 5.1 may decode BOM-less UTF-8 as ANSI.

param(
    [Parameter(Mandatory = $true)][long]$TaskId,
    [string]$Container = 'meeting-notes-postgres-1',
    [string]$Database = 'meetingnotes',
    [string]$User = 'mn'
)

$ErrorActionPreference = 'Stop'
$Tolerance = 1e-6

function Fail([string]$message) {
    Write-Host ("FAIL: " + $message)
    exit 1
}

function ToDouble([string]$value) {
    return [double]::Parse($value.Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
}

$sql = "SELECT id, kind, provider, model, units_in, units_out, unit_price_in, unit_price_out, amount_cny, funded_by, estimated FROM usage_record WHERE task_id = $TaskId ORDER BY id"
$dockerArgs = @('exec', $Container, 'psql', '-U', $User, '-d', $Database,
    '-tA', '-F', '|', '-v', 'ON_ERROR_STOP=1', '-c', $sql)

try {
    $output = & docker @dockerArgs 2>&1
} catch {
    Fail ("docker exec failed: " + $_.Exception.Message)
}
if ($LASTEXITCODE -ne 0) {
    Fail ("psql exit " + $LASTEXITCODE + " -> " + ($output -join ' '))
}

$lines = @($output | ForEach-Object { [string]$_ } | Where-Object { $_.Trim().Length -gt 0 })
if ($lines.Count -lt 2) {
    Fail ("usage rows = " + $lines.Count + " (< 2) for task " + $TaskId)
}

$kinds = @{}
foreach ($line in $lines) {
    $fields = $line.Split('|')
    if ($fields.Count -ne 11) {
        Fail ("unexpected psql output (expected 11 columns): " + $line)
    }
    $id = $fields[0].Trim()
    $kind = $fields[1].Trim()
    $provider = $fields[2].Trim()
    $model = $fields[3].Trim()
    $unitsIn = ToDouble $fields[4]
    $unitsOut = ToDouble $fields[5]
    $priceIn = ToDouble $fields[6]
    $priceOut = ToDouble $fields[7]
    $amount = ToDouble $fields[8]
    $fundedBy = $fields[9].Trim()
    $estimated = $fields[10].Trim()

    if ([string]::IsNullOrWhiteSpace($fundedBy)) {
        Fail ("row id=" + $id + " funded_by is empty")
    }
    if ($kind -ne 'asr' -and $kind -ne 'llm' -and $kind -ne 'embed') {
        Fail ("row id=" + $id + " has unknown kind: " + $kind)
    }
    if ($kind -eq 'asr' -and ([math]::Abs($unitsOut) -gt $Tolerance -or [math]::Abs($priceOut) -gt $Tolerance)) {
        Fail ("asr row id=" + $id + " must have units_out=0 and unit_price_out=0 (got " + $unitsOut + "/" + $priceOut + ")")
    }

    $recomputed = ($unitsIn * $priceIn) + ($unitsOut * $priceOut)
    $diff = [math]::Abs($amount - $recomputed)
    Write-Host ("row id={0} task_id={1} kind={2} model={3}/{4} units_in={5} units_out={6} price_in={7} price_out={8} amount={9} recomputed={10} funded_by={11} estimated={12}" -f `
        $id, $TaskId, $kind, $provider, $model, $unitsIn, $unitsOut, $priceIn, $priceOut, $amount, $recomputed, $fundedBy, $estimated)

    if ($diff -ge $Tolerance) {
        Fail ("row id=" + $id + " amount_cny=" + $amount + " != units*price=" + $recomputed + " (diff=" + $diff + " >= " + $Tolerance + ")")
    }
    $kinds[$kind] = $true
}

if (-not $kinds.ContainsKey('asr')) {
    Fail ("missing kind='asr' row for task " + $TaskId)
}
if (-not $kinds.ContainsKey('llm')) {
    Fail ("missing kind='llm' row for task " + $TaskId)
}

Write-Host ("PASS (" + $lines.Count + " rows, asr + llm, amount re-check within " + $Tolerance + ")")
exit 0