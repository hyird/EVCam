@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0" || exit /b 1
set "REPO=hyird/EVCam"
set "OUT=app\build\outputs\apk\release"
set "GH_HOST=github.com"

echo EVCam 发布助手 - %REPO%
where git >nul 2>&1 || goto tools
where gh >nul 2>&1 || goto tools
where powershell.exe >nul 2>&1 || goto tools
gh auth status --hostname github.com >nul 2>&1 || goto tools

rem 仅允许推送至本项目，且不输出可能含有凭据的远程地址。
powershell.exe -NoProfile -NonInteractive -Command "$urls = @(git remote get-url --push --all origin); if ($LASTEXITCODE -ne 0 -or $urls.Count -ne 1 -or $urls[0] -notmatch '^(https://github\.com/|git@github\.com:|ssh://git@github\.com/)hyird/EVCam(\.git)?/?$') { exit 1 }"
if errorlevel 1 (
    echo [错误] 请将 origin 推送地址设为 https://github.com/%REPO%.git 或对应 SSH 地址。
    goto failed
)
set "REVISION="
for /f %%R in ('git rev-parse --verify HEAD') do set "REVISION=%%R"
if not defined REVISION goto failed
call :clean_tree || goto failed

if not defined JAVA_HOME if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=%ProgramFiles%\Android\Android Studio\jbr"
if not defined JAVA_HOME for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-21*" "%ProgramFiles%\Java\jdk-21*" "%ProgramFiles%\Eclipse Adoptium\jdk-17*" "%ProgramFiles%\Java\jdk-17*") do if not defined JAVA_HOME set "JAVA_HOME=%%D"

echo [构建] 正在构建 Release APK...
call gradlew.bat :app:clean :app:assembleRelease
if errorlevel 1 goto failed

rem 从实际构建产物读取版本，拒绝其他包名、未签名输出和非正式版本。
set "VERSION="
for /f "delims=" %%V in ('powershell.exe -NoProfile -NonInteractive -Command "$ErrorActionPreference = 'Stop'; $m = Get-Content -Raw -Encoding UTF8 '%OUT%\output-metadata.json' | ConvertFrom-Json; $apk = $m.elements[0]; if ($m.applicationId -cne 'io.github.hyird.evcam' -or $m.variantName -cne 'release' -or $m.elements.Count -ne 1 -or $apk.outputFile -cne 'app-release.apk' -or $apk.versionCode -lt 1 -or $apk.versionName -notmatch '\A(0|[1-9][0-9]*)(\.(0|[1-9][0-9]*)){2}\z') { exit 1 }; foreach ($n in $apk.versionName.Split('.')) { [void][int]$n }; $apk.versionName"') do set "VERSION=%%V"
if not defined VERSION goto invalid_apk
if not exist "%OUT%\app-release.apk" goto invalid_apk
set "TAG=evcam-%VERSION%"
set "ASSET=%OUT%\%TAG%.apk"

git show-ref --verify --quiet "refs/tags/%TAG%"
if not "%ERRORLEVEL%"=="1" goto tag_conflict
git ls-remote --exit-code --tags origin "refs/tags/%TAG%" >nul
if not "%ERRORLEVEL%"=="2" goto tag_conflict

echo 仓库: %REPO%
echo 提交: %REVISION%
echo 标签: %TAG%
echo 文件: %ASSET%
choice /c YN /m "确认推送标签并创建 GitHub Release?"
if errorlevel 2 goto cancelled
if not errorlevel 1 goto cancelled
call :clean_tree || goto failed
copy /y "%OUT%\app-release.apk" "%ASSET%" >nul || goto failed
git tag -a "%TAG%" -m "EVCam %VERSION%" "%REVISION%" || goto failed
git push origin "refs/tags/%TAG%" || goto failed
gh release create "%TAG%" "%ASSET%" --repo "%REPO%" --verify-tag --title "EVCam %VERSION%" --generate-notes
if errorlevel 1 (
    echo [错误] 标签已推送，请检查 GitHub 并使用现有标签和上述 APK 完成发布。
    goto failed
)
echo [成功] https://github.com/%REPO%/releases/tag/%TAG%
goto done

:clean_tree
powershell.exe -NoProfile -NonInteractive -Command "$changes = git status --porcelain; if ($LASTEXITCODE -ne 0 -or $changes) { exit 1 }; $head = git rev-parse --verify HEAD; if ($head -ne $env:REVISION) { exit 1 }"
if errorlevel 1 (
    echo [错误] 工作目录不干净或提交已更改，请提交代码后重新发布。
    exit /b 1
)
exit /b 0

:tools
echo [错误] 需要 Git、Windows PowerShell 和已登录 github.com 的 GitHub CLI。
goto failed
:invalid_apk
echo [错误] 请检查签名、包名、版本号和 Release APK 输出。
goto failed
:tag_conflict
echo [错误] 标签 %TAG% 已存在或无法检查，不会覆盖任何标签。
:failed
echo 发布失败。
popd
pause
exit /b 1

:cancelled
echo 已取消发布。
:done
popd
pause
exit /b 0
