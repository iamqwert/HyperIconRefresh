$ErrorActionPreference = "Stop"
$jbr = "C:\Program Files\Android\Android Studio\jbr\bin"
$sdk = "C:\Users\Shaw\AppData\Local\Android\Sdk"
$bt  = "$sdk\build-tools\37.0.0"
$androidJar = "$sdk\platforms\android-37.0\android.jar"
$proj = $PSScriptRoot
$out  = "$proj\build_out"

# Locate cached io.github.libxposed:api:102.0.0 compileOnly jar
$libxposedJar = Get-ChildItem -Recurse "$env:USERPROFILE\.gradle\caches" -Filter "api-102.0.0-api.jar" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty FullName
if (-not $libxposedJar) {
    throw "Could not find cached api-102.0.0-api.jar under $env:USERPROFILE\.gradle\caches"
}
Write-Host "Using libxposed API 102 jar: $libxposedJar"

Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$out\app_cls", "$out\res_flat", "$out\dex" | Out-Null

# 1. Compile module sources against android.jar + libxposed api-102.0.0 (compileOnly)
$appFiles = Get-ChildItem -Recurse "$proj\app\src\main\java" -Filter *.java | ForEach-Object { $_.FullName }
& "$jbr\javac.exe" --release 17 -encoding UTF-8 -cp "$androidJar;$libxposedJar" -d "$out\app_cls" $appFiles
if ($LASTEXITCODE -ne 0) { throw "App compile failed" }

# 2. Dex ONLY app_cls (libxposed api is compileOnly)
$classFiles = Get-ChildItem -Recurse "$out\app_cls" -Filter *.class | ForEach-Object { $_.FullName }
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
& "$bt\d8.bat" --min-api 35 --lib $androidJar --lib $libxposedJar --output "$out\dex" $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 3. Compile resources & link APK
$resFiles = Get-ChildItem -Recurse "$proj\app\src\main\res" -Filter *.xml | ForEach-Object { $_.FullName }
foreach ($rf in $resFiles) {
    & "$bt\aapt2.exe" compile -o "$out\res_flat" $rf
    if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed on $rf" }
}
$flatFiles = Get-ChildItem "$out\res_flat" -Filter *.flat | ForEach-Object { $_.FullName }
& "$bt\aapt2.exe" link -I $androidJar --manifest "$proj\app\src\main\AndroidManifest.xml" --min-sdk-version 35 --target-sdk-version 37 --version-code 10 --version-name "4.0.1" -o "$out\unsigned.apk" $flatFiles
if ($LASTEXITCODE -ne 0) { throw "aapt2 link failed" }

# 4. Insert classes.dex + META-INF/xposed/* into APK
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$out\unsigned.apk", "Update")
[System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, "$out\dex\classes.dex", "classes.dex", [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null

$xposedResDir = "$proj\app\src\main\resources\META-INF\xposed"
foreach ($f in (Get-ChildItem -File $xposedResDir)) {
    $entryName = "META-INF/xposed/$($f.Name)"
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $f.FullName, $entryName, [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
}
$zip.Dispose()

# 5. Zipalign & sign
& "$bt\zipalign.exe" -f -p 4 "$out\unsigned.apk" "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign failed" }

$ks = "$env:USERPROFILE\.android\debug.keystore"
if (-not (Test-Path $ks)) {
    New-Item -ItemType Directory -Force "$env:USERPROFILE\.android" | Out-Null
    & "$jbr\keytool.exe" -genkey -v -keystore $ks -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
}

$apkOut = "$proj\HyperIconRefresh-v4.0.1-api102.apk"
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android --out $apkOut "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$bt\apksigner.bat" verify --print-certs $apkOut
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Get-Item $apkOut | Select-Object FullName, Length
