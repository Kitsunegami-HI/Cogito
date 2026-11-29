<#
.SYNOPSIS
  P0 measurements for the planned WebSocket link, taken from a game started by a real launcher.

.DESCRIPTION
  Start the game from your launcher with Cogito installed and open a world. You can stay in control: nothing here moves
  the player. The script then
    1. checks the Java runtime the game runs on for the modules the link and the MCP server need;
    2. times get_state and measures tools/list through the local MCP server;
    3. measures screenshots at max_edge 768 and 1280: PNG bytes, base64 length, the whole JSON-RPC reply, and the same
       frame as a JPEG for comparison.
  Every request goes to 127.0.0.1. The token is read from <GameDir>\cogito\mcp_token.txt and is not printed.

.EXAMPLE
  .\measure-mcp.ps1 -GameDir "D:\Games\.minecraft\versions\NeoForge-26.1.2"
#>
param(
    [Parameter(Mandatory = $true)][string]$GameDir,
    [int]$Port = 25599,
    [int]$Rounds = 3
)
$ErrorActionPreference = 'Stop'

$tokenFile = Join-Path $GameDir 'cogito\mcp_token.txt'
if (-not (Test-Path $tokenFile)) {
    throw "No $tokenFile. Start the game once with Cogito installed, or check -GameDir (the folder that holds mods\)."
}
$token = (Get-Content -Raw $tokenFile).Trim()
$uri = "http://127.0.0.1:$Port/mcp"
$headers = @{ Authorization = "Bearer $token" }

function Invoke-Mcp([string]$method, [hashtable]$params) {
    $body = @{ jsonrpc = '2.0'; id = 1; method = $method; params = $params } | ConvertTo-Json -Depth 6 -Compress
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $response = Invoke-WebRequest -Uri $uri -Method Post -Headers $headers -ContentType 'application/json' -Body $body -UseBasicParsing
    $watch.Stop()
    [pscustomobject]@{ Millis = $watch.ElapsedMilliseconds; Raw = $response.Content }
}

function Get-JpegSize([byte[]]$png, [int]$quality) {
    $in = New-Object IO.MemoryStream(, $png)
    $image = [Drawing.Image]::FromStream($in)
    try {
        $codec = [Drawing.Imaging.ImageCodecInfo]::GetImageEncoders() | Where-Object { $_.MimeType -eq 'image/jpeg' }
        $settings = New-Object Drawing.Imaging.EncoderParameters(1)
        $settings.Param[0] = New-Object Drawing.Imaging.EncoderParameter([Drawing.Imaging.Encoder]::Quality, [long]$quality)
        $out = New-Object IO.MemoryStream
        $image.Save($out, $codec, $settings)
        return $out.Length
    } finally {
        $image.Dispose()
        $in.Dispose()
    }
}

# 1. The Java runtime behind the running game.
Write-Host '== Java runtime of the running game'
$game = Get-CimInstance Win32_Process -Filter "Name = 'javaw.exe' OR Name = 'java.exe'" |
    Where-Object { $_.CommandLine -match 'neoforge' } | Select-Object -First 1
if ($game) {
    Write-Host "  process: $($game.ExecutablePath)"
    $java = Join-Path (Split-Path $game.ExecutablePath) 'java.exe'
    if (Test-Path $java) {
        & { $ErrorActionPreference = 'Continue'; & $java -version 2>&1 } | Select-Object -First 1 | ForEach-Object { Write-Host "  $_" }
        $modules = & $java --list-modules 2>$null
        foreach ($name in 'java.net.http', 'jdk.httpserver', 'jdk.crypto.mscapi') {
            $found = $modules | Where-Object { $_ -like "$name@*" }
            Write-Host ('  {0,-18} {1}' -f $name, $(if ($found) { 'present' } else { 'MISSING' }))
        }
    } else {
        Write-Host "  no java.exe beside it, so the module list could not be read"
    }
} else {
    Write-Host '  no running NeoForge game found; start it from the launcher first'
}

# 2. get_state goes through several client-thread hops; tools/list is what a remote agent reads on connect.
Write-Host ''
Write-Host '== get_state and tools/list'
foreach ($i in 1..3) {
    $r = Invoke-Mcp 'tools/call' @{ name = 'get_state'; arguments = @{} }
    Write-Host ('  get_state: {0} ms, reply {1:N0} B' -f $r.Millis, [Text.Encoding]::UTF8.GetByteCount($r.Raw))
}
$list = Invoke-Mcp 'tools/list' @{}
Write-Host ('  tools/list: {0} ms, reply {1:N0} B' -f $list.Millis, [Text.Encoding]::UTF8.GetByteCount($list.Raw))

# 3. Screenshots. The image is cut out with a regex because Windows PowerShell's JSON parser stops at about 2 MB.
Write-Host ''
Write-Host '== Screenshots'
Add-Type -AssemblyName System.Drawing
foreach ($round in 1..$Rounds) {
    foreach ($edge in 768, 1280) {
        $r = Invoke-Mcp 'tools/call' @{ name = 'get_screenshot'; arguments = @{ max_edge = $edge } }
        $match = [regex]::Match($r.Raw, '"data":"([^"]+)"')
        if (-not $match.Success) {
            Write-Host ("  edge {0}: no image in the reply: {1}" -f $edge, $r.Raw.Substring(0, [Math]::Min(300, $r.Raw.Length)))
            continue
        }
        $base64 = $match.Groups[1].Value
        $png = [Convert]::FromBase64String($base64)
        # PNG IHDR: width and height as big-endian integers at bytes 16-23.
        $width = ([int]$png[16] -shl 24) -bor ([int]$png[17] -shl 16) -bor ([int]$png[18] -shl 8) -bor [int]$png[19]
        $height = ([int]$png[20] -shl 24) -bor ([int]$png[21] -shl 16) -bor ([int]$png[22] -shl 8) -bor [int]$png[23]
        $jpeg = Get-JpegSize $png 85
        Write-Host ('  round {0}, edge {1,4}: {2}x{3}, PNG {4:N0} B, base64 {5:N0} chars, reply {6:N0} B, as JPEG q85 {7:N0} B, {8} ms' -f `
            $round, $edge, $width, $height, $png.Length, $base64.Length, [Text.Encoding]::UTF8.GetByteCount($r.Raw), $jpeg, $r.Millis)
    }
    if ($round -lt $Rounds) {
        Read-Host 'Change the scene (walk somewhere busier, open the inventory or a chest), then press Enter'
    }
}
Write-Host ''
Write-Host 'Done. Paste the output back to compare with the 1 MiB default frame limit of the Python websockets server.'

