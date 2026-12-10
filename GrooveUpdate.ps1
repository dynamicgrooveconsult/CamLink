# Groove CamLink - one-command update: push to GitHub, wait for the builds, download the phone app + Hub installer.
$repo = 'dynamicgrooveconsult/CamLink'
Set-Location $PSScriptRoot
Write-Host "1/4  Preparing files..." -ForegroundColor Cyan
New-Item -ItemType Directory -Force .github\workflows | Out-Null
Copy-Item _github-workflows-copy\*.yml .github\workflows\ -Force
# Your own Google / Facebook keys (kept in one small file in your user folder, so every update bakes them into the app and nobody has to paste them).
$keyFile = Join-Path $env:USERPROFILE 'GrooveKeys.txt'
if (Test-Path $keyFile) {
    $k = @{}
    foreach ($raw in (Get-Content $keyFile -ErrorAction SilentlyContinue)) {
        $line = ($raw -replace "[\uFEFF\u200B]", '').Trim()
        if (-not $line -or $line.StartsWith('#')) { continue }
        $val = $line; $label = ''
        if ($line -match '^\s*([A-Za-z_ ]+?)\s*[=:]\s*(.+?)\s*$') { $label = $matches[1].ToLower() -replace '[ _]', ''; $val = $matches[2] }
        $val = $val.Trim().Trim('"').Trim("'").Trim()
        # recognise each key by its label OR by what it looks like, so a small typo in the label cannot break it
        if ($val -match '\.apps\.googleusercontent\.com$' -or $label -in @('yt','youtube','google','googleclientid','clientid')) { if ($val -match 'googleusercontent') { $k['yt'] = $val } }
        elseif ($val -match '^\d{10,20}$') { $k['fbid'] = $val }
        elseif ($val -match '^[0-9a-fA-F]{32}$') { $k['fbtoken'] = $val }
        elseif ($label -in @('fbid','facebookappid','appid')) { $k['fbid'] = $val }
        elseif ($label -in @('fbtoken','clienttoken','facebooktoken','token')) { $k['fbtoken'] = $val }
    }
    $esc = { param($s) [System.Security.SecurityElement]::Escape([string]$s) }
    $xml = "<?xml version=`"1.0`" encoding=`"utf-8`"?>`n<resources>`n" +
           "    <string name=`"yt_client_id`" translatable=`"false`">$(& $esc $k['yt'])</string>`n" +
           "    <string name=`"fb_app_id`" translatable=`"false`">$(& $esc $k['fbid'])</string>`n" +
           "    <string name=`"fb_client_token`" translatable=`"false`">$(& $esc $k['fbtoken'])</string>`n</resources>`n"
    [System.IO.File]::WriteAllText((Join-Path $PSScriptRoot "android\app\src\main\res\values\config.xml"), $xml, (New-Object System.Text.UTF8Encoding($false)))
    function Show-Key($name, $v) { if ($v) { Write-Host ("     {0,-18} OK   ({1}...)" -f $name, $v.Substring(0, [Math]::Min(8, $v.Length))) -ForegroundColor Green } else { Write-Host ("     {0,-18} not found in GrooveKeys.txt (you can still type it in the app)" -f $name) -ForegroundColor Yellow } }
    Show-Key 'YouTube client ID' $k['yt']
    Show-Key 'Facebook App ID' $k['fbid']
    Show-Key 'Facebook token' $k['fbtoken']
} else {
    Write-Host "     (No GrooveKeys.txt found - the app will ask for the keys once.)" -ForegroundColor Yellow
}
if (-not (Test-Path .git)) { git init -b main | Out-Null }
git remote remove origin 2>&1 | Out-Null
git remote add origin "https://github.com/$repo.git"
git config user.email "dynamicgrooveconsult@gmail.com"
git config user.name "Dynamic Groove"
gh auth setup-git 2>&1 | Out-Null
git add -A
git commit -m "Groove CamLink 0.18.2 - audio and picture sync fix, no slow drift" 2>&1 | Out-Null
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
Write-Host " 2. On the phone open Groove CamLink > About and check it says Version 0.18.2."
Write-Host " 3. You do NOT need the Hub. On Home, copy the address under 'Connect OBS directly' and paste it in OBS (Media Source)."
