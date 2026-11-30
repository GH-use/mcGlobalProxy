# Git 修复和推送脚本
# 在 PowerShell 中以管理员身份运行

# 1. 进入项目目录
Set-Location "C:\Users\QAQ\OneDrive - ilililililil\文档\deepseek-harness\default-workspace\mcGlobalProxy"

# 2. 清理临时文件
Remove-Item .git-credentials -ErrorAction SilentlyContinue
Remove-Item tree.json -ErrorAction SilentlyContinue
Remove-Item *.b64 -ErrorAction SilentlyContinue

# 3. 设置 Git 换行符处理
git config core.autocrlf true

# 4. 检查状态
git status

# 5. 添加所有更改
git add -A

# 6. 提交
git commit -m "Build: Unified workflow with KCP/QUIC support"

# 7. 推送到 GitHub
git push origin main