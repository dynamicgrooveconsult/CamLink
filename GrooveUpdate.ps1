# Groove CamLink - one-command update: push to GitHub, wait for the builds, download the phone app + Hub installer.
$repo = 'dynamicgrooveconsult/CamLink'
Set-Location $PSScriptRoot
Write-Host "1/4  Preparing files..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force .github\workflows | Out-Null
Copy-Item _github-workflows-copy\*.yml .github\workflows\ -Force
if (-not (Test-Path .git)) { git init -b main | Out-Null }
git remote remove origin 2>&1 | Out-Null
git remote add origin "https://github.com/$repo.git"
git config user.email "dynamicgrooveconsult@gmail.com"
git config user.name "Dynamic Groove"
gh auth setup-git 2>&1 | Out-Null
git add -A
git commit -m "Groove CamLink 0.12.1 - landscape preview" 2>&1 | Out-Null
Write-Host "2/4  Uploading to GitHub..." -ForegroundColor Cyan
git push -u origin main --force
if ($LASTEXITCODE -ne 0) { Write-Host "Upload failed. Run:  gh auth login   (choose GitHub.com, HTTPS, browser) then run this script again." -ForegroundColor Red; exit 1 }
$sha = (git rev-parse HEAD).Trim()
Write-Host "3/4  Building on GitHub (about 8-12 minutes). Please wait..." -ForegroundColor Cyan
Start-Sleep -Seconds 15
$out = Join-Path $env:USERPROFILE 'Downloads\GrooveCamLink-latest'
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Force $out | Out-Null
$runs = $null
for ($i = 0; $i -lt 10 -and -not $runs; $i++) {
    $runs = gh run list -R $repo -L 12 --json databaseId,workflowName,headSha | ConvertFrom-Json | Where-Object { $_.headSha -eq $sha -and $_.workflowName -notmatch 'iOS|iPhone' }
    if (-not $runs) { Start-Sleep -Seconds 6 }
}
foreach ($r in $runs) {
    Write-Host "   waiting for: $($r.workflowName)"
    gh run watch $r.databaseId -R $repo --exit-status | Out-Null
    if ($LASTEXITCODE -ne 0) { Write-Host "   BUILD FAILED: $($r.workflowName). Send me this link: https://github.com/$repo/actions/runs/$($r.databaseId)" -ForegroundColor Red; continue }
    gh run download $r.databaseId -R $repo -D $out
}
Get-ChildItem $out -Recurse -File | Unblock-File
Write-Host "4/4  Done. Your files:" -ForegroundColor Green
Get-ChildItem $out -Recurse -File | ForEach-Object { Write-Host "   $($_.FullName)" }
Start-Process explorer.exe $out
Write-Host ""
Write-Host "NEXT:" -ForegroundColor Yellow
Write-Host " 1. Send the .apk file from the folder above to your phone and tap it to INSTALL (choose Update)."
Write-Host " 2. On the phone open Groove CamLink > About and check it says Version 0.12.1."
Write-Host " 3. You do NOT need the Hub. On Home, copy the address under 'Connect OBS directly' and paste it in OBS (Media Source)."
