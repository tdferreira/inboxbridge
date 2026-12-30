# 维护中文前端补丁

以下命令在分支仓库根目录执行。示例使用上游版本 `v0.8.6` 和第一个中文补丁
`zh-v0.8.6-r1`。`origin` 指向自己的仓库，`upstream` 指向
`tdferreira/inboxbridge`。

## 同步上游版本

确保工作区干净，切换到补丁分支并备份分支。首次使用时运行
`git remote add upstream https://github.com/tdferreira/inboxbridge.git`。

```sh
git fetch upstream tag v0.8.6
git rebase v0.8.6
python3 scripts/ja-patch/ja_catalog.py --locale zh status
python3 scripts/ja-patch/ja_catalog.py --locale zh missing > /tmp/zh-missing.json
```

遇到冲突时，以上游英文词条为准，解决冲突后用 `git add` 暂存相关文件，
再运行 `git rebase --continue`。

## 翻译和验证

在 JSON 文件中只翻译值，保留键名。暂时不翻译的词条可以从文件中移除。
可调整 `{count}` 等占位符的顺序，但名称和出现次数必须完全一致。
保留产品名、网址、配置名称和各语言的原生名称。确认废弃词条后再运行 `prune`。

```sh
python3 scripts/ja-patch/ja_catalog.py --locale zh prune
python3 scripts/ja-patch/ja_catalog.py --locale zh merge /tmp/zh-missing.json
python3 scripts/ja-patch/ja_catalog.py --locale zh check
python3 scripts/ja-patch/test_ja_patch.py
./scripts/dev test-frontend
./scripts/dev build
./scripts/dev up
```

`merge` 按英文词条顺序重新生成 `admin-ui/src/lib/i18n/locales/zh.js`。
出现未知键、空译文或占位符不匹配时不会写入。若键名不变而英文原文有改动，
需要人工核对译文。在登录页、偏好设置、`/admin` 和 `/remote` 测试语言切换。

如需在本地检查构建上下文，请在生成 `admin-ui/dist` 后运行
`python3 scripts/ja-patch/frontend_image.py prepare`，无需指定输出路径。
该命令在仓库根目录新建 `.locale-frontend-context/`，工作流在冒烟测试和发布时
都使用此目录构建镜像。如果该路径已存在，命令会停止。再次运行前请检查并删除上次的输出。

## 发布

在自己的仓库中启用 GitHub Actions 并允许写入 GHCR 软件包。
提交已通过测试的修改后运行以下命令。

```sh
git tag -a zh-v0.8.6-r1 -m '中文前端 v0.8.6 r1'
git push origin refs/tags/zh-v0.8.6-r1
```

版本号必须与 `admin-ui/package.json` 一致。后续修订依次使用 `r2`、`r3`，
不要覆盖旧标签。以 `v` 开头的标签会触发上游的完整发布流程。
[共享工作流](../.github/workflows/ja-frontend-image.yml) 使用同版本的上游后端镜像
进行冒烟测试，通过后只发布 amd64 和 arm64 前端镜像。

同一个镜像还会获得 `v0.8.6-zh.1` 和 `sha-<完整提交 SHA>` 两个镜像标签。
Git 标签仍须以 `zh-` 开头。手动重跑时请指定现有的补丁标签，
例如 `gh workflow run ja-frontend-image.yml --ref zh-v0.8.6-r1`。
此流程只支持正式版本，不支持预发布版本。

## 部署及限制

参照[容器部署指南](CONTAINERS.md)，使用对应版本的 Compose 文件和已有的 TLS 配置。
将 `owner/repo` 替换为自己的小写仓库路径。若镜像为私有，请先登录 GHCR。

```sh
export INBOXBRIDGE_BACKEND_IMAGE=ghcr.io/tdferreira/inboxbridge-backend:v0.8.6
export INBOXBRIDGE_FRONTEND_IMAGE=ghcr.io/owner/repo-frontend-zh:zh-v0.8.6-r1
docker compose -f docker-compose.yml -f docker-compose.images.yml pull inboxbridge inboxbridge-admin
docker compose -f docker-compose.yml -f docker-compose.images.yml up -d --no-build
```

若需回退，选择同一上游版本的上一个前端标签并重新执行上述命令。
数据库升级请另行参照[升级指南](UPGRADE.md)。前端镜像包含所有语言。
`zh-CN`、`zh-SG`、`zh-MO`、`zh-Hans`、`zh-TW`、`zh-Hant` 和 `yue`
等均使用简体中文，暂未提供独立的繁体或粤语译文。此流程不会更新后端、
浏览器扩展或公共网站。若上游后端尚未识别中文，Google 和 Microsoft OAuth
回调页面可能仍以英文显示。第三方服务返回的错误详情也可能保留原文。
