@echo off
chcp 65001 >nul
cd /d %~dp0
set "JAVA=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -version >nul 2>&1
if errorlevel 1 (
  echo 未找到 Java，请先安装 JDK 17 或更高版本，或设置 JAVA_HOME。
  pause
  exit /b 1
)
"%JAVA%" JarLauncher.java
if errorlevel 1 pause
