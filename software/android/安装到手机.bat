@echo off
chcp 65001 >nul
setlocal
set ADB=C:\dev\android\sdk\platform-tools\adb.exe
set APK=%~dp0app\build\outputs\apk\debug\app-debug.apk

echo.
echo   正在检查手机连接...
echo.
"%ADB%" devices
echo.
echo   ------------------------------------------------------------
echo   如果上面"List of devices attached"下面没有一行设备号，
echo   说明手机没连上。检查：
echo     1. 数据线插好了吗（有些线只能充电，不能传数据）
echo     2. 手机上弹的"允许USB调试"点了吗
echo     3. 开发者选项里 USB调试 打开了吗
echo   小米/红米还要开"USB调试（安全设置）"
echo   ------------------------------------------------------------
echo.
if not exist "%APK%" (
    echo   找不到 APK：%APK%
    echo   请先编译，或者告诉我。
    pause
    exit /b 1
)

echo   正在安装...
"%ADB%" install -r "%APK%"
echo.
echo   安装结束。如果显示 Success，去手机桌面上找「车控」。
echo.
pause
