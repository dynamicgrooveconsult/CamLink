# Groove CamLink - build the Google Play bundle (.aab) on GitHub and download it.
# Run GrooveUpdate.ps1 first (it uploads the latest code), then run this.
$repo = 'dynamicgrooveconsult/CamLink'
Write-Host "1/3  Starting the Play Store build on GitHub..." -ForegroundColor Cyan
gh workflow run build-aab.yml -R $repo
if ($LASTEXITCODE -ne 0) { Write-Host "Could not start the build. Run GrooveUpdate.ps1 first, then try again." -ForegroundColor Red; exit 1 }
Start-Sleep -Seconds 15
$run = (gh run list -R $repo -w build-aab.yml -L 1 --json databaseId | ConvertFrom-Json)[0]
Write-Host "2/3  Building (about 8-12 minutes). Please wait..." -ForegroundColor Cyan
gh run watch $run.databaseId -R $repo --exit-status | Out-Null
if ($LASTEXITCODE -ne 0) { Write-Host "BUILD FAILED. Send me this link: https://github.com/$repo/actions/runs/$($run.databaseId)" -ForegroundColor Red; exit 1 }
$out = Join-Path $env:USERPROFILE 'Downloads\GrooveCamLink-PlayStore'
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Force $out | Out-Null
gh run download $run.databaseId -R $repo -D $out
Get-ChildItem $out -Recurse -File | Unblock-File
Write-Host "3/3  Done. Your Play Store file (.aab):" -ForegroundColor Green
Get-ChildItem $out -Recurse -File | ForEach-Object { Write-Host "   $($_.FullName)" }
Write-Host "Also open this page and read the line 'native libraries 16 KB' in the build log; send me a screenshot if it shows a warning:" 
Write-Host "   https://github.com/$repo/actions/runs/$($run.databaseId)"
Start-Process explorer.exe $out
