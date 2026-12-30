# 日本語版フロントエンドの保守

この手順はフォークのルートで実行します。例では上流のリリースを
`v0.8.6`、日本語版の初回ビルドを `ja-v0.8.6-r1` とします。
`origin` は自分のフォーク、`upstream` は `tdferreira/inboxbridge` です。

## 上流の更新を取り込む

作業ツリーをクリーンにし、パッチ用ブランチに切り替えます。
初回のみ `git remote add upstream https://github.com/tdferreira/inboxbridge.git`
を実行します。履歴を書き換える前に作業ブランチのバックアップを作成してください。

```sh
git fetch upstream tag v0.8.6
git rebase v0.8.6
python3 scripts/ja-patch/ja_catalog.py status
python3 scripts/ja-patch/ja_catalog.py missing > /tmp/ja-missing.json
```

競合が発生した場合は上流の英語カタログを基準に解決し、
該当ファイルを `git add` で登録してから `git rebase --continue` を実行します。

## 翻訳と検証

JSON のキーは変更せず、値だけを日本語に翻訳します。未訳の項目は
ファイルから除外できます。`{count}` などの変数は順序を変えても構いませんが、
名前と出現回数を維持してください。製品名、URL、設定名、言語の自称も保持します。
削除されたキーは差分を確認した上で `prune` で取り除きます。

```sh
python3 scripts/ja-patch/ja_catalog.py prune
python3 scripts/ja-patch/ja_catalog.py merge /tmp/ja-missing.json
python3 scripts/ja-patch/ja_catalog.py check
python3 scripts/ja-patch/test_ja_patch.py
./scripts/dev test-frontend
./scripts/dev build
./scripts/dev up
```

`merge` は英語のキー順で `admin-ui/src/lib/i18n/locales/ja.js` を再生成します。
不明なキー、空の訳文、変数の不一致がある場合、ファイルは変更されません。
同じキーの英語原文だけが変わった場合は手動で見直してください。
ログイン画面、設定、`/admin`、`/remote` で表示と切り替えを確認します。

ローカルでビルド用のファイルを確認するには、`admin-ui/dist` の生成後に
`python3 scripts/ja-patch/frontend_image.py prepare` を引数なしで実行します。
リポジトリ直下に `.locale-frontend-context/` が作成されます。ワークフローでは
動作確認用と公開用の両方のビルドにこのディレクトリを使います。
既存のパスは上書きしないため、再実行前に前回の出力を確認して削除してください。

## 公開

フォークで GitHub Actions を有効にし、GHCR へのパッケージ書き込みを許可します。
テスト済みの変更をコミットしてから次を実行します。

```sh
git tag -a ja-v0.8.6-r1 -m '日本語版 v0.8.6 r1'
git push origin refs/tags/ja-v0.8.6-r1
```

バージョンは `admin-ui/package.json` と一致させます。修正版は `r2`、`r3` と増やし、
既存のタグは再利用しません。先頭が `v` のタグは上流のリリース処理を起動します。
共通の [ワークフロー](../.github/workflows/ja-frontend-image.yml) は
上流の同一バージョンのバックエンドと組み合わせて動作確認を行い、
成功した場合だけ amd64 と arm64 のフロントエンドを公開します。

同じイメージに `v0.8.6-ja.1` と `sha-<コミットの完全な SHA>` も付与します。
これらはコンテナ用のタグです。Git のタグには必ず `ja-` を付けてください。
手動で再実行する場合は既存のパッチタグを指定します。
例として `gh workflow run ja-frontend-image.yml --ref ja-v0.8.6-r1` が使えます。
安定版のみを対象とし、プレリリースには対応していません。

## 導入と制限

[コンテナの手順](CONTAINERS.md) に従い、同じリリースの Compose ファイルと
既存の TLS 設定を使います。`owner/repo` をフォークの小文字の名前に置き換えます。
非公開パッケージを使う場合は先に GHCR にログインします。

```sh
export INBOXBRIDGE_BACKEND_IMAGE=ghcr.io/tdferreira/inboxbridge-backend:v0.8.6
export INBOXBRIDGE_FRONTEND_IMAGE=ghcr.io/owner/repo-frontend-ja:ja-v0.8.6-r1
docker compose -f docker-compose.yml -f docker-compose.images.yml pull inboxbridge inboxbridge-admin
docker compose -f docker-compose.yml -f docker-compose.images.yml up -d --no-build
```

問題があれば同じ上流バージョンの前のフロントエンドタグに戻し、再度実行します。
データベースの更新は別途 [アップグレード手順](UPGRADE.md) に従ってください。
このイメージには全言語が含まれます。バックエンド、拡張機能、公開サイトは更新されません。
上流バックエンドが日本語を認識しない場合、Google と Microsoft の OAuth コールバックは
英語で表示されることがあります。外部サービスのエラー文も原文のままです。
