param(
    [Parameter(Mandatory = $true)]
    [string]$PhoneIp,
    [Parameter(Mandatory = $true)]
    [string]$Token,
    [int]$Port = 7450
)

$url = "http://${PhoneIp}:${Port}/?token=${Token}"
$browsers = @(
    "${env:ProgramFiles}\Google\Chrome\Application\chrome.exe",
    "${env:ProgramFiles(x86)}\Google\Chrome\Application\chrome.exe",
    "${env:LocalAppData}\Google\Chrome\Application\chrome.exe",
    "${env:ProgramFiles(x86)}\Microsoft\Edge\Application\msedge.exe",
    "${env:ProgramFiles}\Microsoft\Edge\Application\msedge.exe"
)

$browser = $browsers | Where-Object { Test-Path $_ } | Select-Object -First 1
if ($browser) {
    Start-Process -FilePath $browser -ArgumentList "--app=$url", "--window-size=480,920"
} else {
    Start-Process $url
}
