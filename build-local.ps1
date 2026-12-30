param(
  [string]$Kit=(Join-Path $env:LOCALAPPDATA 'VideoTimerBuild'),
  [string]$JavaHome=(Join-Path $Kit 'jdk\jdk17.0.21_1'),
  [string]$BuildTools=(Join-Path $Kit 'build\android-15'),
  [string]$AndroidJar=(Join-Path $Kit 'platform\android-35\android.jar'),
  [switch]$ResourcesOnly
)
$ErrorActionPreference='Stop'
$out=Join-Path $Kit 'out'
$main=Join-Path $PSScriptRoot 'app\src\main'
$stage=Join-Path $out ([guid]::NewGuid().ToString('N'))
$gen=Join-Path $stage 'gen'
$classes=Join-Path $stage 'classes'
$dex=Join-Path $stage 'dex'
foreach($d in @($gen,$classes,$dex)) { $null=New-Item -ItemType Directory -Path $d -Force }
function Invoke-BuildTool([string]$Program,[string[]]$Parameters) {
  & $Program @Parameters
  if ($LASTEXITCODE -ne 0) {throw "$Program returned $LASTEXITCODE"}
}
$java=Join-Path $JavaHome 'bin\java.exe'
$manifest=Join-Path $stage 'AndroidManifest.xml'
[xml]$xml=Get-Content -LiteralPath (Join-Path $main 'AndroidManifest.xml') -Raw -Encoding utf8
$xml.manifest.SetAttribute('package','cn.orca.vtimer')
$xml.Save($manifest)
$res=Join-Path $stage 'res.zip'
$base=Join-Path $out 'resources.apk'
$aapt=Join-Path $BuildTools 'aapt2.exe'
Invoke-BuildTool $aapt @('compile','--dir',"$main\res",'-o',$res)
$qr=Join-Path $PSScriptRoot 'app\libs\core-3.5.3.jar'
Invoke-BuildTool $aapt @('link','--manifest',$manifest,'--min-sdk-version','26','--target-sdk-version','35','--version-code','25','--version-name','1.24','--java',$gen,'-I',$AndroidJar,'-A',"$main\assets",'-o',$base,$res)
if($ResourcesOnly){return}
$sources = @(Get-ChildItem -LiteralPath "$main\java",$gen -Filter '*.java' -File -Recurse | Select-Object -ExpandProperty FullName)
Invoke-BuildTool "$JavaHome\bin\javac.exe" (@('-J-Xmx256m','--release','8','-encoding','UTF-8','-classpath',"$AndroidJar;$qr",'-d',$classes)+$sources)
$jar=Join-Path $out 'program.jar'
Invoke-BuildTool "$JavaHome\bin\jar.exe" @('cf',$jar,'-C',$classes,'.')
Invoke-BuildTool $java @('-Xmx384m','-cp',"$BuildTools\lib\d8.jar",'com.android.tools.r8.D8','--release','--min-api','26','--lib',$AndroidJar,'--output',$dex,$jar,$qr)
$raw=Join-Path $stage 'raw.apk'
$unsigned=Join-Path $stage 'unsigned.apk'
Copy-Item -LiteralPath $base -Destination $raw
Add-Type -AssemblyName System.IO.Compression.FileSystem
$archive=[IO.Compression.ZipFile]::Open($raw,'Update')
try { $null=[IO.Compression.ZipFileExtensions]::CreateEntryFromFile($archive,"$dex\classes.dex",'classes.dex','Optimal') }
finally { $archive.Dispose() }
Invoke-BuildTool "$BuildTools\zipalign.exe" @('-p','4',$raw,$unsigned)
$keys=Join-Path $Kit 'signing'
if (!(Test-Path -LiteralPath $keys)){ $null=New-Item -ItemType Directory -Path $keys }
$key=Join-Path $keys 'vtimer.p12'
$pass=Join-Path $keys 'keypass.txt'
if(!(Test-Path -LiteralPath $key)) {
  $rng=[Security.Cryptography.RandomNumberGenerator]::Create()
  $bytes=New-Object byte[] 32
  $rng.GetBytes($bytes)
  $rng.Dispose()
  [IO.File]::WriteAllText($pass,[Convert]::ToBase64String($bytes))
  Invoke-BuildTool "$JavaHome\bin\keytool.exe" @('-genkeypair','-keystore',$key,'-storetype','PKCS12','-storepass:file',$pass,'-alias','vtimer','-keyalg','RSA','-keysize','3072','-validity','10000','-dname','CN=VideoTimer Personal')
}
$apk=Join-Path $out 'VideoTimer.apk'
$signer=Join-Path $BuildTools 'lib\apksigner.jar'
Invoke-BuildTool $java @('-Xmx128m','-jar',$signer,'sign','--ks',$key,'--ks-pass',"file:$pass",'--ks-key-alias','vtimer','--v4-signing-enabled','false','--out',$apk,$unsigned)
Invoke-BuildTool $java @('-Xmx128m','-jar',$signer,'verify','--verbose',$apk)
Invoke-BuildTool "$BuildTools\zipalign.exe" @('-c','-p','4',$apk)
Get-Item -LiteralPath $apk | Select-Object FullName,Length

