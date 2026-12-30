$ErrorActionPreference = "Stop"
$proj = $PSScriptRoot
$out  = "$proj\build_out"

# Resolve Android SDK: ANDROID_HOME -> ANDROID_SDK_ROOT -> default per-user path.
$sdk = $env:ANDROID_HOME
if (-not $sdk) { $sdk = $env:ANDROID_SDK_ROOT }
if (-not $sdk) { $sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$sdk = $sdk.TrimEnd('\')
if (-not (Test-Path "$sdk\platforms\android-37.0\android.jar") -or -not (Test-Path "$sdk\build-tools\37.0.0")) {
    throw "Android SDK not found: set ANDROID_HOME (or ANDROID_SDK_ROOT) to an SDK with platforms\android-37.0 and build-tools\37.0.0."
}
$bt  = "$sdk\build-tools\37.0.0"
$androidJar = "$sdk\platforms\android-37.0\android.jar"

# Resolve JDK: JAVA_HOME -> Android Studio's bundled JBR.
$jdk = $env:JAVA_HOME
if (-not $jdk) { $jdk = Join-Path $env:ProgramFiles "Android\Android Studio\jbr" }
if (-not (Test-Path "$jdk\bin\javac.exe")) {
    throw "JDK not found: set JAVA_HOME to a JDK 17+ (or install Android Studio)."
}
$jbr = "$jdk\bin"

# versionCode / versionName: parse from app/build.gradle.kts, fall back to the old literals.
$versionCode = "10"
$versionName = "4.0.1"
$gradleKts = Get-Content "$proj\app\build.gradle.kts" -Raw -ErrorAction SilentlyContinue
if ($gradleKts -match 'versionCode\s*=\s*(\d+)') { $versionCode = $Matches[1] }
if ($gradleKts -match 'versionName\s*=\s*"([^"]+)"') { $versionName = $Matches[1] }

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
$env:JAVA_HOME = $jdk
& "$bt\d8.bat" --min-api 36 --lib $androidJar --lib $libxposedJar --output "$out\dex" $classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 failed" }

# 3. Compile resources & link APK
$resFiles = Get-ChildItem -Recurse "$proj\app\src\main\res" -Filter *.xml | ForEach-Object { $_.FullName }
foreach ($rf in $resFiles) {
    & "$bt\aapt2.exe" compile -o "$out\res_flat" $rf
    if ($LASTEXITCODE -ne 0) { throw "aapt2 compile failed on $rf" }
}
$flatFiles = Get-ChildItem "$out\res_flat" -Filter *.flat | ForEach-Object { $_.FullName }
& "$bt\aapt2.exe" link -I $androidJar --manifest "$proj\app\src\main\AndroidManifest.xml" --min-sdk-version 36 --target-sdk-version 37 --version-code $versionCode --version-name $versionName -o "$out\unsigned.apk" $flatFiles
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

$apkOut = "$proj\HyperIconRefresh-v$versionName-api102.apk"
& "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android --out $apkOut "$out\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed" }

& "$bt\apksigner.bat" verify --print-certs $apkOut
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed" }

Get-Item $apkOut | Select-Object FullName, Length
