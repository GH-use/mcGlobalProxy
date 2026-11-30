@echo off
cd /d "C:\Users\QAQ\OneDrive - ilililililil\文档\deepseek-harness\default-workspace\mcGlobalProxy"

echo === Git 修复和推送脚本 ===

echo [1/6] 清理临时文件...
del /q .git-credentials 2>nul
del /q tree.json 2>nul
del /q *.b64 2>nul
del /q *.b64 2>nul

echo [2/6] 设置 Git 换行符处理...
git config core.autocrlf true

echo [3/6] 检查 Git 状态...
git status

echo [4/6] 添加所有更改...
git add -A

echo [5/6] 提交更改...
git commit -m "Build: Unified workflow with KCP/QUIC support"

echo [6/6] 推送到 GitHub...
git push origin main

echo.
echo === 完成 ===
pause