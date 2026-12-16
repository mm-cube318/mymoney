$ErrorActionPreference = 'Stop'

$root      = $PSScriptRoot
$app       = Join-Path $root "app"
$build     = Join-Path $root "build"
$jdk       = $env:JAVA_HOME
$bt        = $env:ANDROID_BUILD_TOOLS
if (-not $jdk -or -not $bt) {
    $sourceRoot = (Get-ChildItem "E:\Software" -Directory | Where-Object { Test-Path (Join-Path $_.FullName "apk-build\toolchain\android-15\aapt2.exe") } | Select-Object -First 1).FullName
    if ($sourceRoot) {
        $sourceRoot = Join-Path $sourceRoot "apk-build"
        if (-not $jdk) { $jdk = Join-Path $sourceRoot "toolchain\jdk-17.0.21+9" }
        if (-not $bt) { $bt = Join-Path $sourceRoot "toolchain\android-15" }
    }
}
if (-not $jdk -or -not (Test-Path (Join-Path $jdk "bin\javac.exe"))) { throw "请设置 JAVA_HOME，或配置 apk-build 工具链" }
if (-not $bt -or -not (Test-Path (Join-Path $bt "aapt2.exe"))) { throw "请设置 ANDROID_BUILD_TOOLS 到 Android build-tools 目录" }
$androidJar= Join-Path $root "android.jar"
$java      = Join-Path $jdk "bin\java.exe"
$javac     = Join-Path $jdk "bin\javac.exe"
$jarTool   = Join-Path $jdk "bin\jar.exe"
$keytool   = Join-Path $jdk "bin\keytool.exe"
$python    = "C:\Users\mmcube\.dsh\dsh-runtimes\dsh-primary-runtime\dependencies\python\python.exe"
$ksPass    = $env:MYMONEY_KEYSTORE_PASS
if (-not $ksPass) { throw "请先设置环境变量 MYMONEY_KEYSTORE_PASS（签名密钥密码）" }

function Step($msg) { Write-Host "`n=== $msg ===" -ForegroundColor Cyan }
function Check($code, $what) { if ($code -ne 0) { throw "$what failed with exit code $code" } }

Step "0. Prepare workspace"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Force -Path $build, "$build\gen", "$build\classes", "$build\dex" | Out-Null
# HTML asset is prepared in the workspace copy
Copy-Item "$root\app\icon_512.png" "$app\assets\www\icon_512.png" -Force -ErrorAction SilentlyContinue
Write-Host "assets:"; Get-ChildItem "$app\assets\www" | Select-Object Name, Length | Format-Table -AutoSize

Step "1. aapt2 compile resources"
& "$bt\aapt2.exe" compile --dir "$app\res" -o "$build\res.zip"
Check $LASTEXITCODE "aapt2 compile"

Step "2. aapt2 link"
& "$bt\aapt2.exe" link `
    -o "$build\base.apk" `
    -I $androidJar `
    --manifest "$app\AndroidManifest.xml" `
    -R "$build\res.zip" `
    -A "$app\assets" `
    --java "$build\gen" `
    --auto-add-overlay `
    --min-sdk-version 24 `
    --target-sdk-version 34 `
    --version-code 212 `
    --version-name "0.2.12"
Check $LASTEXITCODE "aapt2 link"

Step "3. javac"
$sources = @(Get-ChildItem "$app\src" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
$sources += @(Get-ChildItem "$build\gen" -Recurse -Filter *.java | ForEach-Object { $_.FullName })
Write-Host ("sources: " + $sources.Count)
& $javac -source 8 -target 8 -encoding UTF-8 -Xlint:-options -classpath $androidJar -d "$build\classes" $sources
Check $LASTEXITCODE "javac"

Step "4. d8"
& $jarTool cf "$build\classes.jar" -C "$build\classes" .
Check $LASTEXITCODE "jar"
& $java -cp "$bt\lib\d8.jar" com.android.tools.r8.D8 --release --min-api 24 --lib $androidJar --output "$build\dex" "$build\classes.jar"
Check $LASTEXITCODE "d8"
Get-ChildItem "$build\dex" | Select-Object Name, Length | Format-Table -AutoSize

Step "5. package dex into apk"
& $python "$root\add_dex.py" "$build\base.apk" "$build\dex\classes.dex" "$build\unsigned.apk"
Check $LASTEXITCODE "add dex"

Step "6. zipalign"
& "$bt\zipalign.exe" -f -p 4 "$build\unsigned.apk" "$build\aligned.apk"
Check $LASTEXITCODE "zipalign"

Step "7. keystore"
$ks = "$app\mymoney.jks"
if (-not (Test-Path $ks)) {
    & $keytool -genkeypair -keystore $ks -storepass $ksPass -keypass $ksPass `
        -alias mymoney -keyalg RSA -keysize 2048 -validity 10000 `
        -dname "CN=My Money, OU=Mobile, O=Local, L=Local, ST=Local, C=CN"
    Check $LASTEXITCODE "keytool"
}

Step "8. apksigner"
$apkOut = Join-Path (Split-Path $root -Parent) "outputs\我的记账.apk"
New-Item -ItemType Directory -Force -Path (Split-Path $apkOut -Parent) | Out-Null
if (Test-Path $apkOut) { Remove-Item $apkOut -Force }
& $java -jar "$bt\lib\apksigner.jar" sign `
    --ks $ks --ks-pass "pass:$ksPass" --key-pass "pass:$ksPass" `
    --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true `
    --out $apkOut "$build\aligned.apk"
Check $LASTEXITCODE "apksigner sign"

Step "9. verify"
& $java -jar "$bt\lib\apksigner.jar" verify --print-certs $apkOut
Check $LASTEXITCODE "apksigner verify"
$badging = & "$bt\aapt2.exe" dump badging $apkOut
$badging | Select-Object -First 8 | ForEach-Object { Write-Host $_ }

Write-Host "`nAPK: $apkOut" -ForegroundColor Green
Get-Item $apkOut | Select-Object Name, Length, LastWriteTime | Format-List
exit 0



