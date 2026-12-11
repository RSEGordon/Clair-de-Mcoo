@echo off
chcp 65001 >nul
title DSH 实时监工台 - Mcoo Light Iris Addon
node "%~dp0watch-dsh.mjs" %*
pause
