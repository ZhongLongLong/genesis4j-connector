# Run on a Windows x64 build machine. The customer needs none of the build tools.
[CmdletBinding()]
param(
    [string]$Iscc,
    [string]$CertificateThumbprint,
    [string]$TimestampUrl
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
if ($env:OS -ne 'Windows_NT' -or ![Environment]::Is64BitOperatingSystem) {
    throw 'Build on Windows x64 with JDK 21 x64.'
}
if (!$env:JAVA_HOME) { throw 'Set JAVA_HOME to a Windows x64 JDK 21.' }
$jdk = $env:JAVA_HOME
$release = Get-Content -LiteralPath (Join-Path $jdk 'release') -Raw
if ($release -notmatch '(?m)^JAVA_VERSION="21[."]' -or $release -notmatch '(?m)^OS_ARCH="(amd64|x86_64)"') {
    throw 'JAVA_HOME must point to a Windows x64 JDK 21.'
}
$jpackage = Join-Path $jdk 'bin\jpackage.exe'
if (!(Test-Path -LiteralPath $jpackage)) { throw 'Missing jpackage.exe in JAVA_HOME.' }
$maven = (Get-Command mvn.cmd -CommandType Application -ErrorAction Stop).Source
if (!$Iscc) {
    $Iscc = @(
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe"
        "$env:ProgramFiles\Inno Setup 6\ISCC.exe"
        "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
    ) | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if (!$Iscc) { $Iscc = (Get-Command ISCC.exe -CommandType Application -ErrorAction Stop).Source }
}
$Iscc = (Resolve-Path -LiteralPath $Iscc).Path
$sign = $PSBoundParameters.ContainsKey('CertificateThumbprint') -or $PSBoundParameters.ContainsKey('TimestampUrl')
if ($sign) {
    if ($CertificateThumbprint -notmatch '^[0-9a-fA-F]{40}$' -or $TimestampUrl -notmatch '^https://[^\s]+$') {
        throw 'Signing requires both a certificate thumbprint and an HTTPS RFC 3161 timestamp URL.'
    }
    $signTool = (Get-Command signtool.exe -CommandType Application -ErrorAction Stop).Source
}
function Set-ConnectorSignature([string]$File) {
    if (!$sign) { return }
    # /sha1 selects a certificate in CurrentUser\My. Both digests use SHA-256.
    & $signTool sign /s My /sha1 $CertificateThumbprint /fd SHA256 /tr $TimestampUrl /td SHA256 $File
    if ($LASTEXITCODE -ne 0) { throw "Signing failed: $File" }
    & $signTool verify /pa /all /tw $File
    if ($LASTEXITCODE -ne 0) { throw "Signature verification failed: $File" }
    $signature = Get-AuthenticodeSignature -LiteralPath $File
    if ($signature.Status -ne 'Valid' -or !$signature.TimeStamperCertificate -or
            $signature.SignerCertificate.Thumbprint -ne $CertificateThumbprint) {
        throw "Unexpected signing identity or missing timestamp: $File"
    }
}

$repo = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$revision = git -C $repo rev-parse --verify HEAD
if ($LASTEXITCODE -ne 0) { throw 'Run this script in the connector Git checkout.' }
$out = Join-Path $repo 'target\windows'
New-Item -ItemType Directory -Force -Path $out | Out-Null
$stage = Join-Path ([IO.Path]::GetTempPath()) ("gc-" + [guid]::NewGuid().ToString('N').Substring(0, 12))
New-Item -ItemType Directory -Path $stage | Out-Null
Push-Location $stage
try {
    # Build committed sources only. Keep local IDE profiles and existing target/work data out of the package.
    Write-Host "Building commit $revision"
    # PanelWriteTest replays this five-board fixture. It stays outside the JAR and app-image.
    git -C $repo archive '--format=zip' "--output=$stage\source.zip" $revision '--' pom.xml src/main/java src/main/resources/application.yml src/test manual-tests/genesis10-panel/example.json packaging/windows/installer.iss
    if ($LASTEXITCODE -ne 0) { throw 'Could not export the committed connector sources.' }
    Expand-Archive -LiteralPath 'source.zip' -DestinationPath $stage
    [xml]$pom = Get-Content -LiteralPath 'pom.xml' -Raw
    $version = $pom.project.version
    if ($version -notmatch '^\d+\.\d+\.\d+$') { throw 'A numeric x.y.z project version is required.' }
    $name = 'GenesisConnector'
    $flavor = if ($sign) { 'signed' } else { 'unsigned-test' }
    $setup = "$name-Setup-$version-win-x64-$flavor"

    & $maven -B -ntp package
    if ($LASTEXITCODE -ne 0) { throw 'Maven tests or build failed.' }
    $inputDir = Join-Path $stage 'input'
    $image = Join-Path $stage $name
    $jar = "genesis4j-connector-$version.jar"
    New-Item -ItemType Directory -Path $inputDir | Out-Null
    Copy-Item -LiteralPath "target\$jar" -Destination $inputDir
    $options = @(
        '--type', 'app-image', '--dest', $stage, '--input', $inputDir,
        '--name', $name, '--app-version', $version, '--vendor', 'Zacye',
        '--main-jar', $jar, '--main-class', 'org.springframework.boot.loader.launch.JarLauncher',
        '--java-options', '-Dgenesis.desktop=true',
        '--add-modules', 'java.se,jdk.crypto.ec,jdk.crypto.mscapi,jdk.unsupported,jdk.charsets,jdk.localedata,jdk.zipfs,jdk.naming.dns,jdk.management'
    )
    & $jpackage @options
    if ($LASTEXITCODE -ne 0) { throw 'jpackage failed.' }
    $launcher = Join-Path $image "$name.exe"
    if (!(Test-Path -LiteralPath (Join-Path $image 'runtime\bin\server\jvm.dll'))) {
        throw 'The application image has no bundled JVM.'
    }
    # Hold the native process handle through exit, including on Windows PowerShell 5.1.
    $check = New-Object System.Diagnostics.ProcessStartInfo
    $check.FileName = $launcher
    $check.WorkingDirectory = $image
    $check.Arguments = '--desktop-check'
    $check.UseShellExecute = $false
    $probe = [System.Diagnostics.Process]::Start($check)
    try {
        if (!$probe.WaitForExit(60000)) { throw 'Packaged JVM self-check timed out.' }
        if ($probe.ExitCode -ne 0) { throw "Packaged JVM self-check failed: $($probe.ExitCode)" }
    } finally {
        $probe.Dispose()
    }
    Set-ConnectorSignature $launcher

    # Inno Setup consumes the complete app-image, including its private runtime.
    $installer = Join-Path $stage 'packaging\windows\installer.iss'
    & $Iscc '/Qp' "/DImageDir=$image" "/DAppVersion=$version" "/DSetupName=$setup" "/O$inputDir" $installer
    if ($LASTEXITCODE -ne 0) { throw 'Inno Setup compilation failed.' }
    $package = Join-Path $inputDir "$setup.exe"
    Set-ConnectorSignature $package
    $final = Join-Path $out "$setup.exe"
    Move-Item -LiteralPath $package -Destination $final -Force
    $hash = (Get-FileHash -LiteralPath $final -Algorithm SHA256).Hash
    Set-Content -LiteralPath "$final.sha256" -Value "$hash  $setup.exe" -Encoding Ascii
    Write-Host "Installer: $final"
    Write-Host "SHA-256:   $hash"
    if (!$sign) { Write-Warning 'Unsigned build for internal verification only.' }
} finally {
    Pop-Location
    Remove-Item -LiteralPath $stage -Recurse -Force -ErrorAction Continue
}
