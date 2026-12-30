param(
    [Alias('Left')][int]$Dividend = 84,
    [Alias('Right')][int]$Divisor = 2,
    [switch]$Rebuild,
    [ValidateSet('divide', 'add', 'greet', 'sequence')][string]$Operation = 'divide',
    [string]$Name = 'SpanRPC'
)

$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/..").Path
Push-Location $root
$provider = $null
try {
    $target = 'span-rpc-examples/target'
    $socketOption = "-Djdk.net.unixdomain.tmpdir=$root"
    if ($Rebuild -or !(Test-Path "$target/dependency/span-rpc-core-*.jar") -or
            !(Test-Path "$target/classes/edu/swu/fcj/spanrpc/examples/direct/GreetingService.class")) {
        mvn -B -ntp clean verify org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies "-DincludeScope=runtime" $socketOption
        if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
    }

    $cp = "$target/classes$([IO.Path]::PathSeparator)$target/dependency/*"
    $package = 'edu.swu.fcj.spanrpc.examples.direct'
    $start = [System.Diagnostics.ProcessStartInfo]::new()
    $start.FileName = 'java'
    $start.WorkingDirectory = $root
    $requestCount = if ($Operation -eq 'sequence') { 3 } else { 1 }
    $start.Arguments = "`"$socketOption`" -cp `"$cp`" $package.DirectProvider 0 $requestCount"
    $start.UseShellExecute = $false
    $start.CreateNoWindow = $true
    $start.RedirectStandardOutput = $true
    $provider = [System.Diagnostics.Process]::Start($start)
    $ready = $provider.StandardOutput.ReadLineAsync()
    if (!$ready.Wait(15000) -or $ready.Result -notmatch '^READY 127\.0\.0\.1:(\d+)$') {
        throw 'Provider did not report a listening port'
    }
    $port = $Matches[1]
    Write-Output $ready.Result
    $callArguments = @(switch ($Operation) {
        'sequence' { 'sequence' }
        'greet' { 'greet', $Name }
        'add' { 'add', $Dividend, $Divisor }
        'divide' { $Dividend, $Divisor }
    })
    java $socketOption -cp $cp "$package.DirectConsumer" $port @callArguments
    $consumerExit = $LASTEXITCODE
    if (!$provider.WaitForExit(10000) -or $provider.ExitCode -ne 0) { throw 'Provider did not exit cleanly' }
    exit $consumerExit
} finally {
    if ($provider) {
        if (!$provider.HasExited) { $provider.Kill() }
        $provider.Dispose()
    }
    Pop-Location
}
