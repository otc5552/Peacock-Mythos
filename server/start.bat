@echo off
chcp 65001 >nul
title Peacock Mythos - Agent Server
cd /d "%~dp0"

echo.
echo ==============================================================
echo   Peacock Mythos  -  سيرفر الوكيل
echo ==============================================================
echo.

where node >nul 2>nul
if errorlevel 1 (
  echo [X] Node.js مش متسطّب.
  echo     نزّله من https://nodejs.org  ^(اختار LTS^) وبعدين شغّل الملف ده تاني.
  echo.
  pause
  exit /b 1
)

for /f "tokens=*" %%v in ('node -v') do set NODEV=%%v
echo [OK] Node.js %NODEV%

if not exist "config.json" (
  echo [..] أول تشغيل: بعمل config.json
)

if not exist "node_modules" (
  echo.
  echo [..] أول تشغيل: بنزّل مكتبات الإيميل ^(مرة واحدة بس^)...
  call npm install --no-audit --no-fund
  if errorlevel 1 (
    echo.
    echo [X] تنزيل المكتبات فشل. اتأكد إن فيه نت، وبعدين شغّل الملف تاني.
    echo     ولو النت شغال والخطأ في npm، جرّب: npm cache clean --force
    echo.
    pause
    exit /b 1
  )
  echo [OK] المكتبات اتسطّبت.
)

echo.
echo [..] بشغّل السيرفر...
echo.

node server.js
set CODE=%errorlevel%

echo.
if not "%CODE%"=="0" (
  echo [X] السيرفر وقف بكود %CODE%. اقرا الرسالة اللي فوق.
) else (
  echo [OK] السيرفر اتقفل.
)
echo.
pause
