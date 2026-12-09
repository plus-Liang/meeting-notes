# verify-p1.ps1 - one-shot P1 verification (K-63: the coder does not self-accept)
#
# Usage:
#   powershell -File scripts\verify-p1.ps1
#   powershell -File scripts\verify-p1.ps1 -Container mn-p1c4x-postgres-1 -Database meetingnotes -User mn
#
# Checks, all from the real DB (no local json/cache):
#   1) flyway: max(version::int) with success = 22, and V20/V21/V22 all have success=t
#      (K-302: cast version to int, never rely on max(version) on text)
#   2) tables: model_catalog, scene_template, usage_record exist (user_model_key is optional)
#   3) seeds: model_catalog = 4 rows, scene_template = 4 rows
#   4) columns: the exact P1-C3 card SQL returns 12
#   5) usage: for every usage_record row amount_cny == units_in*unit_price_in +
#      units_out*unit_price_out within 1e-6 (same rule as check-usage.ps1);
#      0 rows prints "0 rows" and still passes
#   6) last line "P1 OK" + exit 0 when everything passes; otherwise
#      "P1 FAIL: <which check>" + exit 1
#
# ASCII only on purpose: Windows PowerShell 5.1 may decode BOM-less UTF-8 as ANSI.

param(
    [string]$Container = 'meeting-notes-postgres-1',
    [string]$Database = 'meetingnotes',
    [string]$User = 'mn'
)

$ErrorActionPreference = 'Stop'
$Tolerance = 1e-6
$script:Failures = New-Object System.Collections.Generic.List[string]

function Add-Failure([string]$message) {
    Write-Host ("  FAIL: " + $message)
    [void]$script:Failures.Add($message)
}

function ToDouble([string]$value) {
    return [double]::Parse($value.Trim(), [System.Globalization.CultureInfo]::InvariantCulture)
}

function Invoke-Sql([string]$sql) {
    $dockerArgs = @('exec', $Container, 'psql', '-U', $User, '-d', $Database,
        '-tA', '-F', '|', '-v', 'ON_ERROR_STOP=1', '-c', $sql)
    $output = & docker @dockerArgs 2>&1
    if ($LASTEXITCODE -ne 0) {
        $text = (@($output | ForEach-Object { [string]$_ }) -join ' ')
        throw ("docker exec/psql failed (exit " + $LASTEXITCODE + "): " + $text)
    }
    return @($output | ForEach-Object { [string]$_ })
}

function Get-Scalar([string]$sql) {
    $lines = @(Invoke-Sql $sql | Where-Object { $_.Trim().Length -gt 0 })
    if ($lines.Count -eq 0) {
        return ''
    }
    return $lines[$lines.Count - 1].Trim()
}

Write-Host ("verify-p1: container=" + $Container + " database=" + $Database + " user=" + $User)

# ---------------------------------------------------------------------------
# 1) Flyway: max successful version = 22, and V20/V21/V22 succeeded
# ---------------------------------------------------------------------------
Write-Host "[1/5] flyway version"
try {
    $maxVersion = Get-Scalar "SELECT max(version::int) FROM flyway_schema_history WHERE success"
    if ($maxVersion -ne '22') {
        Add-Failure ("flyway max successful version = '" + $maxVersion + "' (expected 22)")
    } else {
        Write-Host "  OK: flyway max successful version = 22"
    }

    $versionRows = @(Invoke-Sql "SELECT version::int FROM flyway_schema_history WHERE success AND version::int IN (20,21,22) ORDER BY version::int" |
        Where-Object { $_.Trim().Length -gt 0 } | ForEach-Object { $_.Trim() })
    Write-Host ("  INFO: successful P1 versions = [" + ($versionRows -join ',') + "]")
    $allVersions = $true
    foreach ($expectedVersion in @('20', '21', '22')) {
        if ($versionRows -notcontains $expectedVersion) {
            Add-Failure ("flyway V" + $expectedVersion + " not marked success=t")
            $allVersions = $false
        }
    }
    if ($allVersions) {
        Write-Host "  OK: V20, V21, V22 all success=t"
    }

    $flywayTail = @(Invoke-Sql "SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 4" |
        Where-Object { $_.Trim().Length -gt 0 })
    foreach ($row in $flywayTail) {
        Write-Host ("  INFO: flyway " + $row.Trim())
    }
} catch {
    Add-Failure ("flyway check error: " + $_.Exception.Message)
}

# ---------------------------------------------------------------------------
# 2) Tables exist
# ---------------------------------------------------------------------------
Write-Host "[2/5] tables exist"
try {
    $tableRow = Get-Scalar ("SELECT to_regclass('public.model_catalog') IS NOT NULL, " +
        "to_regclass('public.scene_template') IS NOT NULL, " +
        "to_regclass('public.usage_record') IS NOT NULL, " +
        "to_regclass('public.user_model_key') IS NOT NULL")
    $tableFields = $tableRow.Split('|')
    if ($tableFields.Count -ne 4) {
        Add-Failure ("unexpected table-check output: '" + $tableRow + "'")
    } else {
        $tableNames = @('model_catalog', 'scene_template', 'usage_record')
        for ($i = 0; $i -lt 3; $i++) {
            if ($tableFields[$i].Trim() -eq 't') {
                Write-Host ("  OK: table " + $tableNames[$i] + " exists")
            } else {
                Add-Failure ("table " + $tableNames[$i] + " is missing")
            }
        }
        if ($tableFields[3].Trim() -eq 't') {
            Write-Host "  INFO: optional table user_model_key exists"
        } else {
            Write-Host "  INFO: optional table user_model_key absent (not required)"
        }
    }
} catch {
    Add-Failure ("table check error: " + $_.Exception.Message)
}

# ---------------------------------------------------------------------------
# 3) Seed rows: 4 model_catalog + 4 scene_template
# ---------------------------------------------------------------------------
Write-Host "[3/5] seed rows"
try {
    $seedRow = Get-Scalar "SELECT (SELECT count(*) FROM model_catalog), (SELECT count(*) FROM scene_template)"
    $seedFields = $seedRow.Split('|')
    if ($seedFields.Count -ne 2) {
        Add-Failure ("unexpected seed-count output: '" + $seedRow + "'")
    } else {
        $modelCount = $seedFields[0].Trim()
        $sceneCount = $seedFields[1].Trim()
        if ($modelCount -eq '4') {
            Write-Host "  OK: model_catalog = 4"
        } else {
            Add-Failure ("model_catalog = " + $modelCount + " (expected 4)")
        }
        if ($sceneCount -eq '4') {
            Write-Host "  OK: scene_template = 4"
        } else {
            Add-Failure ("scene_template = " + $sceneCount + " (expected 4)")
        }
    }
} catch {
    Add-Failure ("seed-row check error: " + $_.Exception.Message)
}

# ---------------------------------------------------------------------------
# 4) The 12 new columns (exact SQL from the P1-C3 card)
# ---------------------------------------------------------------------------
Write-Host "[4/5] 12 new columns"
try {
    $columnCount = Get-Scalar ("SELECT count(*) FROM information_schema.columns WHERE " +
        "(table_name='task' AND column_name IN ('scene','scene_confidence','asr_model','llm_model','model_selection_snapshot')) OR " +
        "(table_name='app_user' AND column_name IN ('plan','invite_code','budget_cny')) OR " +
        "(table_name='user_model_key' AND column_name IN ('key_cipher','key_mask','status','verified_at'))")
    if ($columnCount -eq '12') {
        Write-Host "  OK: new-column count = 12"
    } else {
        Add-Failure ("new-column count = " + $columnCount + " (expected 12)")
    }
} catch {
    Add-Failure ("column check error: " + $_.Exception.Message)
}

# ---------------------------------------------------------------------------
# 5) usage_record: recompute amount_cny on every row
# ---------------------------------------------------------------------------
Write-Host "[5/5] usage_record amount recompute"
try {
    $rows = @(Invoke-Sql ("SELECT id, kind, provider, model, units_in, units_out, unit_price_in, unit_price_out, amount_cny " +
        "FROM usage_record ORDER BY id") | Where-Object { $_.Trim().Length -gt 0 })
    if ($rows.Count -eq 0) {
        Write-Host "  0 rows, skip amount recompute (pass)"
    } else {
        $badRows = 0
        foreach ($row in $rows) {
            $fields = $row.Split('|')
            if ($fields.Count -ne 9) {
                Add-Failure ("unexpected usage_row output (expected 9 columns): " + $row)
                $badRows++
                continue
            }
            $id = $fields[0].Trim()
            $kind = $fields[1].Trim()
            $model = $fields[2].Trim() + "/" + $fields[3].Trim()
            $unitsIn = ToDouble $fields[4]
            $unitsOut = ToDouble $fields[5]
            $priceIn = ToDouble $fields[6]
            $priceOut = ToDouble $fields[7]
            $amount = ToDouble $fields[8]
            $recomputed = ($unitsIn * $priceIn) + ($unitsOut * $priceOut)
            $diff = [math]::Abs($amount - $recomputed)
            if ($diff -ge $Tolerance) {
                Add-Failure ("usage id=" + $id + " kind=" + $kind + " model=" + $model +
                    " amount_cny=" + $amount + " != units*price=" + $recomputed +
                    " (diff=" + $diff + " >= " + $Tolerance + ")")
                $badRows++
            }
        }
        if ($badRows -eq 0) {
            Write-Host ("  OK: " + $rows.Count + " rows, amount recompute within " + $Tolerance)
        }
    }
} catch {
    Add-Failure ("usage check error: " + $_.Exception.Message)
}

# ---------------------------------------------------------------------------
# Verdict
# ---------------------------------------------------------------------------
if ($script:Failures.Count -eq 0) {
    Write-Host "P1 OK"
    exit 0
}

Write-Host ("P1 FAIL: " + ($script:Failures -join '; '))
exit 1